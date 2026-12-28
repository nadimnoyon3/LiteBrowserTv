package com.lite.browser

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceResponse
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Network ad and tracker blocking.
 *
 * Domains come from two lists merged into one set:
 *  - assets/adblock.txt, built into the app
 *  - Peter Lowe's ad server list, downloaded on first launch and refreshed weekly
 * A rule for "example.com" also blocks every subdomain such as "ads.example.com".
 * Third-party requests whose path looks like an ad (e.g. /pagead/, /prebid) are blocked too.
 */
object AdBlocker {

    private const val REMOTE_URL =
        "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=nohtml&showintro=0&mimetype=plaintext"
    private const val REMOTE_FILE = "remote_hosts.txt"
    private const val WEEK = 7L * 24 * 60 * 60 * 1000

    private val domainRe = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")
    private val main = Handler(Looper.getMainLooper())

    private val AD_PATHS = arrayOf(
        "/pagead/", "/adserver", "/adframe", "/adsbygoogle", "/gampad/", "/prebid", "/ad_banner",
        "/banner_ad", "/advertisement", "/popunder", "/pop-under", "/ads/", "/adview", "/admanager",
        "/vast/", "/vpaid", "/adunit", "/ad-unit", "/sponsored-ads",
    )

    /** Well-known ad script file names, blocked even when a site serves them itself (as EasyList does). */
    private val AD_FILES = arrayOf(
        "/pagead.js", "/ads.js", "/widget/ads.", "/show_ads.js", "/show_ads_impl", "/adsbygoogle.js",
        "/advertisement.js", "/prebid.js", "/ads.min.js", "/adframe.js", "/popunder.js",
    )

    @Volatile private var hosts: Set<String> = emptySet()
    @Volatile private var started = false
    @Volatile private var updating = false

    val size get() = hosts.size

    fun init(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        Thread {
            reload(app)
            if (System.currentTimeMillis() - lastUpdate(app) > WEEK) update(app, null)
        }.start()
    }

    fun lastUpdate(context: Context) =
        context.getSharedPreferences("lite", Context.MODE_PRIVATE).getLong("list_updated", 0)

    private fun reload(app: Context) {
        val set = HashSet<String>(8192)
        app.assets.open("adblock.txt").bufferedReader().useLines { addAll(set, it) }
        val f = File(app.filesDir, REMOTE_FILE)
        if (f.exists()) f.bufferedReader().useLines { addAll(set, it) }
        hosts = set
    }

    private fun addAll(set: MutableSet<String>, lines: Sequence<String>) {
        lines.forEach {
            val d = it.substringBefore('#').trim().lowercase()
            if (d.isNotEmpty() && domainRe.matches(d)) set.add(d)
        }
    }

    /** Downloads the latest ad server list. [done] gets the new total, or null on failure (main thread). */
    fun update(context: Context, done: ((Int?) -> Unit)?) {
        if (updating) return
        updating = true
        val app = context.applicationContext
        Thread {
            var result: Int? = null
            try {
                Net.init(app)
                val body = Net.bytes(REMOTE_URL) // pinned, HTTPS-only, DNS-over-HTTPS
                if (body != null) {
                    val lines = body.toString(Charsets.UTF_8).lines()
                        .map { it.trim().lowercase() }
                        .filter { domainRe.matches(it) }
                    if (lines.size > 500) { // sanity check: don't replace a good list with an error page
                        val tmp = File(app.filesDir, "$REMOTE_FILE.tmp")
                        tmp.writeText(lines.joinToString("\n"))
                        tmp.renameTo(File(app.filesDir, REMOTE_FILE))
                        app.getSharedPreferences("lite", Context.MODE_PRIVATE).edit()
                            .putLong("list_updated", System.currentTimeMillis()).apply()
                        reload(app)
                        result = hosts.size
                    }
                }
            } catch (_: Exception) {
            }
            updating = false
            done?.let { cb -> main.post { cb(result) } }
        }.start()
    }

    fun isBlocked(host: String): Boolean {
        val set = hosts
        if (set.isEmpty() || host.isEmpty()) return false
        var h = host.lowercase()
        while (true) {
            if (h in set) return true
            val dot = h.indexOf('.')
            if (dot < 0 || dot == h.lastIndexOf('.')) return false // stop at the bare TLD
            h = h.substring(dot + 1)
        }
    }

    fun isAdPath(uri: Uri): Boolean {
        val p = (uri.encodedPath ?: return false).lowercase()
        return AD_PATHS.any { p.contains(it) }
    }

    /** Ad script files that are blocked on any site, first-party included. */
    fun isAdFile(uri: Uri): Boolean {
        val p = (uri.encodedPath ?: return false).lowercase()
        return AD_FILES.any { p.contains(it) }
    }

    /** Rough "same site" check: compares the last two labels (three for names like bbc.co.uk). */
    fun sameSite(a: String, b: String): Boolean = site(a) == site(b)

    private fun site(host: String): String {
        val parts = host.lowercase().split('.')
        if (parts.size <= 2) return host.lowercase()
        val n = if (parts[parts.size - 1].length == 2 && parts[parts.size - 2].length <= 3) 3 else 2
        return parts.takeLast(n).joinToString(".")
    }

    /**
     * The answer for a blocked request: a stream that fails on first read, so the page sees a
     * network error (like uBlock Origin) instead of an empty "successful" reply. Ad scripts can't
     * tell a blocked request from a loaded one otherwise, and neither can ad-block tests.
     */
    fun empty() = WebResourceResponse("text/plain", "utf-8", BlockedStream)

    private object BlockedStream : InputStream() {
        // WebView asks for the size before it sends any headers: failing here turns the request
        // into a real network error (net::ERR_FAILED) instead of a 200 with a broken body.
        override fun available(): Int = throw IOException("Blocked by Lite Browser")
        override fun skip(n: Long): Long = throw IOException("Blocked by Lite Browser")
        override fun read(): Int = throw IOException("Blocked by Lite Browser")
        override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("Blocked by Lite Browser")
    }

    /** Hides leftover ad boxes that network blocking leaves empty. Kept to well-known ad markers so sites don't break. */
    const val COSMETIC_JS = """(function(){if(document.getElementById('__lite_css'))return;var s=document.createElement('style');s.id='__lite_css';s.textContent='.textads,.adsbox,.adbox,.AdBox,.ADBox,.adbox-wrapper,.adSocial,.banner_ads,.banner-ads,.ad-unit,.afs_ads,.ad-zone,.ad-space,.ad-placement,.ad-wrapper,.ad-container,.adsbygoogle-noablate,.sponsored-ad,ins.adsbygoogle,.adsbygoogle,[id^="google_ads_"],[id^="div-gpt-ad"],[data-google-query-id],iframe[src*="doubleclick.net"],iframe[src*="googlesyndication.com"],iframe[id^="google_ads_iframe"],[data-ad-slot],[data-ad-unit],[data-adunit],[aria-label="Advertisement"],[aria-label="Sponsored"],.ad-slot,.adslot,.ad-banner,.banner-ad,.adBanner,#ad_banner,.ad-leaderboard,.leaderboard-ad,.sticky-ad,.ad-sticky,.adsense,[id^="taboola-"],.trc_rbox_container,.OUTBRAIN,.ob-widget,[id^="mgid_"],.mgbox,[id^="rcjsload"],amp-ad,amp-embed[type="taboola"],amp-sticky-ad{display:none!important}';(document.head||document.documentElement).appendChild(s);})();"""

    /** YouTube: skips and fast-forwards video ads, hides promoted cards and banners. */
    const val YOUTUBE_JS = """(function(){if(window.__liteYt)return;window.__liteYt=1;var s=document.createElement('style');s.textContent='ytd-ad-slot-renderer,ytd-in-feed-ad-layout-renderer,ytd-promoted-sparkles-web-renderer,ytd-display-ad-renderer,ytd-companion-slot-renderer,ytd-action-companion-ad-renderer,ytd-banner-promo-renderer,ytd-statement-banner-renderer,ytd-player-legacy-desktop-watch-ads-renderer,#player-ads,#masthead-ad,ytm-promoted-sparkles-web-renderer,ytm-companion-ad-renderer,ytm-promoted-video-renderer,ytm-ad-slot-renderer,ad-slot-renderer,.ytp-ad-overlay-container,.ytp-ad-message-container,.ytp-ad-image-overlay{display:none!important}';document.documentElement.appendChild(s);var m=0;setInterval(function(){var p=document.querySelector('.ad-showing');var v=document.querySelector('video');if(!p){if(m&&v){v.muted=false;}m=0;return;}if(v){v.muted=true;m=1;if(isFinite(v.duration)&&v.duration>0)v.currentTime=v.duration;}var b=document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,.ytp-ad-skip-button-slot button');if(b)b.click();},300);})();"""
}
