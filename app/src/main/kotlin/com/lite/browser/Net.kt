package com.lite.browser

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The app's own network connections (downloads, dictionary, list updates, icons).
 * - Names are looked up with DNS-over-HTTPS when it's on, so DNS queries are encrypted.
 * - Certificates are always checked: there is no way to skip or ignore a certificate error.
 * - The network security config applies: system authorities only, pinned backend APIs.
 * - Redirects are followed by the callers, so an https → http downgrade can be refused.
 */
object Net {
    /** DNS-over-HTTPS providers. The bootstrap IPs reach the resolver itself without plain DNS. */
    enum class Doh(val label: String, val url: String?, val boot: List<String>) {
        QUAD9("Quad9 (9.9.9.9) · private, and blocks malware sites", "https://dns.quad9.net/dns-query",
            listOf("9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9")),
        CLOUDFLARE("Cloudflare (1.1.1.1)", "https://cloudflare-dns.com/dns-query",
            listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001")),
        GOOGLE("Google (8.8.8.8)", "https://dns.google/dns-query",
            listOf("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844")),
        OFF("Off · use the phone's DNS", null, emptyList()),
    }

    private lateinit var app: Context
    @Volatile var doh = Doh.QUAD9; private set
    @Volatile lateinit var client: OkHttpClient; private set
    private var started = false

    /** Sites the person agreed to open without encryption (this session only, like other browsers). */
    private val insecureOk = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        val saved = app.getSharedPreferences("lite", Context.MODE_PRIVATE).getString("doh", Doh.QUAD9.name)
        doh = runCatching { Doh.valueOf(saved!!) }.getOrDefault(Doh.QUAD9)
        client = build(doh)
    }

    @Synchronized
    fun setDoh(p: Doh) {
        doh = p
        app.getSharedPreferences("lite", Context.MODE_PRIVATE).edit().putString("doh", p.name).apply()
        client = build(p)
    }

    private fun build(p: Doh): OkHttpClient {
        val base = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
        if (p.url == null) return base
        val dns = DnsOverHttps.Builder()
            .client(base)
            .url(p.url.toHttpUrl())
            .bootstrapDnsHosts(p.boot.map { InetAddress.getByName(it) }) // IP literals: no lookup needed
            .includeIPv6(true)
            .build()
        return base.newBuilder().dns(dns).build()
    }

    /** Whether Android's own Private DNS (encrypted DNS for the whole phone, including web pages) is on. */
    fun privateDnsActive(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val lp: LinkProperties = cm.getLinkProperties(cm.activeNetwork) ?: return false
        return android.os.Build.VERSION.SDK_INT >= 28 && lp.isPrivateDnsActive
    }

    // ---------------------------------------------------------------- HTTPS-Only

    /** Remembers the site (without "www.") so its own subdomains are covered too, like other browsers. */
    fun allowInsecure(host: String) { insecureOk += host.lowercase().removePrefix("www.") }
    fun insecureAllowed(host: String?): Boolean {
        if (host == null) return false
        if (isLocal(host)) return true
        val h = host.lowercase()
        return insecureOk.any { h == it || h.endsWith(".$it") }
    }

    /** localhost and the phone itself never leave the device, so they don't need https. */
    fun isLocal(host: String) = host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host == "::1" || host.endsWith(".localhost")

    /** http://x → https://x */
    fun upgrade(url: String) = if (url.startsWith("http://", true)) "https://" + url.substring(7) else url

    // ---------------------------------------------------------------- simple requests

    /** GET with the shared client. Follows up to 5 redirects but never from https to http. */
    fun open(url: String, headers: Map<String, String> = emptyMap()): Conn {
        var u = url
        repeat(6) {
            val b = Request.Builder().url(u)
            RequestPrivacy.headers(url, u, headers).forEach { (k, v) -> b.header(k, v) }
            val call = client.newCall(b.build())
            val c = Conn(call, call.execute())
            if (c.responseCode in 300..399 && c.responseCode != 304) {
                val loc = c.getHeaderField("Location") ?: return c
                val next = java.net.URL(java.net.URL(u), loc).toString()
                c.disconnect()
                if (u.startsWith("https:", true) && next.startsWith("http:", true)) throw IOException("Refused a redirect to an insecure (http) address")
                u = next
                return@repeat
            }
            return c
        }
        throw IOException("Too many redirects")
    }

    /** Small download into memory (icons, lists, API replies). Null on any failure. */
    fun bytes(url: String, headers: Map<String, String> = emptyMap(), max: Int = 20 * 1024 * 1024): ByteArray? = runCatching {
        val c = open(url, headers)
        try {
            if (c.responseCode != 200) return null
            c.inputStream.use { inp ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) throw IOException("too big")
                }
                out.toByteArray()
            }
        } finally { c.disconnect() }
    }.getOrNull()

    /** One response, with the names HttpURLConnection used so the download engine reads naturally. */
    class Conn(private val call: Call, private val resp: Response) {
        val responseCode get() = resp.code
        fun getHeaderField(name: String): String? = resp.header(name)
        val inputStream: InputStream get() = resp.body?.byteStream() ?: throw IOException("empty response")
        val contentLengthLong get() = resp.body?.contentLength() ?: -1L
        fun disconnect() {
            runCatching { call.cancel() }
            runCatching { resp.close() }
        }
    }

}
