package com.lite.browser

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicLong

/**
 * One piece of a file: bytes [start..end] (end inclusive). [pos] is the next byte to write.
 * A segment is done when pos > end. Splitting moves [end] down and hands the rest to a new segment.
 */
class Seg(val start: Long, var pos: Long, var end: Long) {
    @Volatile var busy = false
    fun left() = end - pos + 1
}

/** One HTTP(S) download, split into segments that download at the same time. */
class HttpJob(
    val id: Long,
    var url: String,
    val headers: Map<String, String>,
    val name: String,
    val mime: String,
    val part: File,       // file being written
    val dest: File,       // final name once finished
) {
    val lock = Any()
    val segs = mutableListOf<Seg>()
    @Volatile var state = DlState.QUEUED
    var total = -1L
    var resumable = false
    var probed = false
    var etag: String? = null
    var lastModified: String? = null
    var error: String? = null
    var uri: String? = null
    val done = AtomicLong(0)
    @Volatile var speed = 0.0
    var lastDone = 0L
    val conns = HashSet<Net.Conn>()
    var workers = 0
    var channel: FileChannel? = null
    var raf: RandomAccessFile? = null
    var gen = 0 // bumps on each start/stop, so old workers know to quit
    var allowHttp = false          // the person agreed to download this file without encryption
    var httpFallback: String? = null // HTTPS-Only: the original http:// address, while the https:// one is tried

    fun connections() = synchronized(lock) { workers }
    fun segments(): List<LongArray> = synchronized(lock) { segs.map { longArrayOf(it.start, it.pos, it.end) } }
}

/**
 * The fast downloader, like ADM or IDM on a PC.
 * - Each file is split into up to [MAX_CONN] parts that download over separate connections at once.
 * - When a connection finishes its part, the biggest part still left is split in half and the free
 *   connection takes the second half, so every connection keeps working until the very end.
 * - Pause / continue at any time; progress is saved so downloads also continue after the app was closed.
 * - Servers that don't allow ranges get one plain connection (and can't continue after a pause).
 */
object HttpEngine {
    const val MAX_CONN = 8
    const val MAX_JOBS = 3
    private const val MIN_PART = 512L * 1024 // never split below this
    private const val BUF = 64 * 1024

    private lateinit var app: Context
    private val jobs = LinkedHashMap<Long, HttpJob>()
    private var started = false
    var onChange: ((HttpJob) -> Unit)? = null // called on a worker thread when a job finishes or fails

    @Synchronized
    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        Net.init(app)
        load()
        // speed meter
        Thread({
            while (true) {
                Thread.sleep(500)
                val list = synchronized(this) { jobs.values.toList() }
                list.forEach { j ->
                    val d = j.done.get()
                    val inst = (d - j.lastDone) * 2.0
                    j.lastDone = d
                    j.speed = if (j.state == DlState.RUNNING) j.speed * 0.6 + inst * 0.4 else 0.0
                }
            }
        }, "dl-speed").apply { isDaemon = true }.start()
        // progress saver
        Thread({
            while (true) {
                Thread.sleep(2000)
                if (active()) save()
            }
        }, "dl-save").apply { isDaemon = true }.start()
        // when the network comes back, carry on with downloads that stopped for lack of it
        app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(this@HttpEngine) {
                    jobs.values.filter { it.state == DlState.WAITING_NET }.forEach { it.state = DlState.QUEUED }
                }
                schedule()
            }
        })
        schedule()
    }

    @Synchronized fun get(id: Long) = jobs[id]
    @Synchronized fun active() = jobs.values.any { it.state == DlState.RUNNING || it.state == DlState.QUEUED }
    @Synchronized fun totalSpeed() = jobs.values.sumOf { it.speed }

    /** Where finished downloads go. Android 10 can't write there directly, so it uses the app's own folder first. */
    fun folder(ctx: Context): File {
        @Suppress("DEPRECATION")
        val dir = if (Build.VERSION.SDK_INT == 29) File(ctx.getExternalFilesDir(null), "Download")
        else Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        return dir
    }

    /** A file name that isn't taken yet: "a.zip", "a (1).zip", … */
    fun freeName(dir: File, requestedName: String): File {
        val name = requestedName.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() }.trim().trim('.').ifBlank { "download" }
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var f = File(dir, name)
        var n = 1
        while (f.exists() || File(dir, f.name + ".part").exists()) f = File(dir, "$base (${n++})$ext")
        return f
    }

    /**
     * Queues a download. An http:// link is tried as https:// first (HTTPS-Only); it falls back to
     * http:// only when [allowHttp] (the person agreed to an unencrypted download).
     */
    fun add(id: Long, url: String, headers: Map<String, String>, name: String, mime: String, allowHttp: Boolean = false): HttpJob {
        val dir = folder(app)
        val dest = freeName(dir, name)
        val local = runCatching { Net.isLocal(URL(url).host) }.getOrDefault(false)
        val secure = if (local) url else Net.upgrade(url)
        val job = HttpJob(id, secure, headers, dest.name, mime, File(dir, dest.name + ".part"), dest)
        job.allowHttp = allowHttp
        if (secure != url) job.httpFallback = url
        synchronized(this) { jobs[id] = job }
        save()
        schedule()
        return job
    }

    fun pause(id: Long) {
        val j = get(id) ?: return
        stop(j, DlState.PAUSED)
        save()
        schedule()
    }

    fun resume(id: Long) {
        val j = get(id) ?: return
        if (j.state == DlState.DONE || j.state == DlState.RUNNING) return
        if (!j.resumable && j.probed) restartFromZero(j)
        j.error = null
        j.state = DlState.QUEUED
        save()
        schedule()
    }

    fun remove(id: Long, deleteFile: Boolean) {
        val j = synchronized(this) { jobs.remove(id) } ?: return
        stop(j, DlState.PAUSED)
        runCatching { j.part.delete() }
        if (deleteFile) runCatching { j.dest.delete() }
        save()
        schedule()
    }

    /** Drops a finished download from the engine's list; the file stays. */
    fun forget(id: Long) {
        synchronized(this) { jobs.remove(id) }
        save()
    }

    private fun restartFromZero(j: HttpJob) = synchronized(j.lock) {
        closeFile(j)
        j.segs.clear(); j.done.set(0); j.lastDone = 0; j.probed = false; j.total = -1
        runCatching { j.part.delete() }
    }

    private fun stop(j: HttpJob, newState: Int) {
        val toClose: List<Net.Conn>
        synchronized(j.lock) {
            j.state = newState
            j.gen++
            toClose = j.conns.toList()
            j.conns.clear()
        }
        // disconnect off the calling thread (it can block on slow networks)
        if (toClose.isNotEmpty()) Thread { toClose.forEach { runCatching { it.disconnect() } } }.start()
    }

    /** Starts queued downloads, up to [MAX_JOBS] at once. */
    @Synchronized
    fun schedule() {
        if (!started) return
        var running = jobs.values.count { it.state == DlState.RUNNING }
        for (j in jobs.values) {
            if (running >= MAX_JOBS) break
            if (j.state != DlState.QUEUED) continue
            j.state = DlState.RUNNING
            running++
            val gen = synchronized(j.lock) { ++j.gen }
            Thread({ begin(j, gen) }, "dl-${j.id}").start()
        }
        DownloadService.kick(app)
    }

    // ---------------------------------------------------------------- the work

    private fun begin(j: HttpJob, gen: Int) {
        try {
            // a server that ignores ranges can only send the file from the start
            if (j.probed && !j.resumable) restartFromZero(j)
            openFile(j)
            if (!j.probed) {
                // First contact: ask for the whole file as a range to learn its size and whether it can be split.
                // A few tries with a fresh connection: phones' HTTP stacks sometimes drop the first one.
                var c: Net.Conn? = null
                var code = 0
                var attempt = 0
                while (true) {
                    try {
                        c = connect(j, 0, -1, fresh = attempt > 0)
                        code = c.responseCode
                        // HTTPS-Only: an upgraded http:// link that the secure address doesn't serve
                        if (code !in 200..299 && j.httpFallback != null) throw IOException("HTTP $code over https")
                        break
                    } catch (e: IOException) {
                        android.util.Log.w("LiteDl", "first connection, try ${attempt + 1}: $e")
                        c?.disconnect(); c = null
                        if (j.gen != gen) return
                        if (e is Insecure) throw e
                        val fb = j.httpFallback
                        if (fb != null) {
                            // the https version didn't work: use http only if the person agreed to it
                            j.httpFallback = null
                            if (!j.allowHttp) throw Insecure("This file isn't available over a secure (https) connection")
                            j.url = fb
                            continue
                        }
                        if (++attempt >= 4) throw e
                        Thread.sleep(1000L shl attempt)
                    }
                }
                val probe = c!!
                if (code !in 200..299) throw HttpFail(code)
                j.etag = probe.getHeaderField("ETag")?.takeIf { !it.startsWith("W/") } // weak tags can't guard ranges
                j.lastModified = probe.getHeaderField("Last-Modified")
                val range = probe.getHeaderField("Content-Range") // bytes 0-999/1000
                val total = range?.substringAfter('/')?.toLongOrNull()
                synchronized(j.lock) {
                    if (code == 206 && total != null && total > 0) {
                        j.resumable = true
                        j.total = total
                        // split into equal parts, one per connection (big parts only)
                        val n = minOf(MAX_CONN.toLong(), maxOf(1L, total / MIN_PART)).toInt()
                        val size = total / n
                        for (i in 0 until n) {
                            val s = i * size
                            val e = if (i == n - 1) total - 1 else s + size - 1
                            j.segs += Seg(s, s, e)
                        }
                    } else {
                        j.resumable = false
                        j.total = probe.contentLengthLong
                        j.segs += Seg(0, 0, if (j.total > 0) j.total - 1 else Long.MAX_VALUE)
                    }
                    j.probed = true
                }
                save()
                // this first connection carries on with the first part
                val first = synchronized(j.lock) { j.segs[0].also { it.busy = true; j.workers++ } }
                Thread({ work(j, gen, first, probe) }, "dl-${j.id}-0").start()
            }
            // every free part gets its own connection
            while (true) {
                val seg = synchronized(j.lock) {
                    if (j.gen != gen || j.workers >= MAX_CONN) null
                    else j.segs.firstOrNull { !it.busy && it.left() > 0 }?.also { it.busy = true; j.workers++ }
                } ?: break
                Thread({ work(j, gen, seg, null) }, "dl-${j.id}").start()
            }
            // a resumed download with fewer parts than connections: split to fill the free connections
            if (j.resumable) while (true) {
                val seg = synchronized(j.lock) { if (j.gen != gen || j.workers >= MAX_CONN) null else split(j)?.also { j.workers++ } } ?: break
                Thread({ work(j, gen, seg, null) }, "dl-${j.id}").start()
            }
            checkFinished(j, gen)
        } catch (e: Exception) {
            fail(j, gen, e)
        }
    }

    /**
     * Takes the part with the most bytes left and cuts it in half; returns the new second half (marked busy).
     * Null when nothing is big enough to be worth splitting.
     */
    private fun split(j: HttpJob): Seg? {
        val big = j.segs.filter { it.left() >= MIN_PART * 2 }.maxByOrNull { it.left() } ?: return null
        val mid = big.pos + big.left() / 2
        val half = Seg(mid, mid, big.end)
        big.end = mid - 1
        half.busy = true
        j.segs.add(j.segs.indexOf(big) + 1, half)
        return half
    }

    /** One connection: downloads its part, then takes over half of the biggest remaining part, until none is left. */
    private fun work(j: HttpJob, gen: Int, first: Seg, firstConn: Net.Conn?) {
        var seg: Seg? = first
        var conn = firstConn
        var tries = 0
        val buf = ByteArray(BUF)
        while (seg != null) {
            if (j.gen != gen) break
            try {
                if (seg.left() <= 0) {
                    seg.busy = false
                    // first a part nobody is working on, else half of the biggest part still going
                    seg = synchronized(j.lock) {
                        j.segs.firstOrNull { !it.busy && it.left() > 0 }?.also { it.busy = true }
                            ?: if (j.resumable) split(j) else null
                    }
                    conn?.let { c -> synchronized(j.lock) { j.conns.remove(c) }; runCatching { c.disconnect() } }
                    conn = null
                    continue
                }
                val c = conn ?: connect(j, seg.pos, seg.end, fresh = tries > 0).also { c ->
                    val code = c.responseCode
                    if (j.resumable && code == 200) throw Changed()
                    if (code !in 200..299) throw HttpFail(code)
                }
                conn = c
                synchronized(j.lock) { if (j.gen == gen) j.conns.add(c) else throw Stopped() }
                val input: InputStream = c.inputStream
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) {
                        // end of stream: a plain download is finished; a range one that ends early is retried
                        if (!j.resumable && j.total <= 0) synchronized(j.lock) { seg!!.end = seg!!.pos - 1 }
                        else if (seg!!.left() > 0) throw IOException("connection ended early")
                        break
                    }
                    var stop = false
                    synchronized(j.lock) {
                        if (j.gen != gen) throw Stopped()
                        val s = seg!!
                        val take = minOf(n.toLong(), s.left()).toInt() // the part may have been split meanwhile
                        if (take > 0) {
                            j.channel!!.write(ByteBuffer.wrap(buf, 0, take), s.pos)
                            s.pos += take
                            j.done.addAndGet(take.toLong())
                        }
                        if (s.left() <= 0) stop = true
                    }
                    tries = 0
                    if (stop) break
                }
            } catch (e: Stopped) {
                break
            } catch (e: Changed) {
                fail(j, gen, IOException("The file changed on the server. Start it again."))
                break
            } catch (e: Exception) {
                android.util.Log.w("LiteDl", "part ${seg?.start}-${seg?.end} at ${seg?.pos}: $e")
                conn?.let { c -> synchronized(j.lock) { j.conns.remove(c) }; runCatching { c.disconnect() } }
                conn = null
                if (j.gen != gen) break
                if (!hasNetwork()) {
                    synchronized(j.lock) { if (j.gen == gen) { j.state = DlState.WAITING_NET; j.gen++ } }
                    break
                }
                if (e is Insecure || e is javax.net.ssl.SSLHandshakeException || e is javax.net.ssl.SSLPeerUnverifiedException) {
                    fail(j, gen, e); break // never retry around a security problem
                }
                if (e is HttpFail && e.code in 400..499 && e.code != 408 && e.code != 429) {
                    fail(j, gen, e); break
                }
                if (!j.resumable) { fail(j, gen, e); break } // can't pick up where it left off
                // The server limits connections (busy / too many requests / refused) while others still work:
                // give this part back and close this connection; the remaining connections take it over.
                val othersWorking = synchronized(j.lock) { j.workers > 1 }
                if (othersWorking && (e is HttpFail && (e.code == 503 || e.code == 429) || e is java.net.ConnectException || ++tries > 2)) {
                    synchronized(j.lock) { seg?.busy = false }
                    seg = null
                    break
                }

                if (++tries > 6) { fail(j, gen, e); break }
                Thread.sleep(minOf(1000L shl tries, 15000L))
            }
        }
        conn?.let { c -> synchronized(j.lock) { j.conns.remove(c) }; runCatching { c.disconnect() } }
        synchronized(j.lock) {
            seg?.busy = false
            j.workers--
        }
        checkFinished(j, gen)
    }

    private fun checkFinished(j: HttpJob, gen: Int) {
        val finished = synchronized(j.lock) {
            j.gen == gen && j.state == DlState.RUNNING && j.workers == 0 && j.probed && j.segs.all { it.left() <= 0 }
        }
        if (finished) {
            try {
                complete(j)
            } catch (e: Exception) {
                fail(j, gen, e)
            }
            return
        }
        // nothing left to do but some parts were dropped (e.g. too many errors): let schedule() retry later
        val stalled = synchronized(j.lock) { j.gen == gen && j.state == DlState.RUNNING && j.workers == 0 }
        if (stalled) fail(j, gen, IOException("Download stopped"))
        if (synchronized(j.lock) { j.state != DlState.RUNNING }) {
            closeFile(j); save(); schedule()
        }
    }

    private fun complete(j: HttpJob) {
        closeFile(j)
        if (j.total > 0) RandomAccessFile(j.part, "rw").use { it.setLength(j.total) }
        if (!j.part.renameTo(j.dest)) throw IOException("Couldn't save the file")
        if (Build.VERSION.SDK_INT == 29) {
            // Android 10: copy into the public Downloads through MediaStore
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, j.name)
                put(MediaStore.MediaColumns.MIME_TYPE, j.mime.ifBlank { "application/octet-stream" })
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Couldn't save the file")
            app.contentResolver.openOutputStream(uri)?.use { out -> j.dest.inputStream().use { it.copyTo(out) } }
            j.dest.delete()
            j.uri = uri.toString()
            finish(j)
        } else {
            MediaScannerConnection.scanFile(app, arrayOf(j.dest.path), arrayOf(j.mime.ifBlank { null })) { _, uri ->
                j.uri = uri?.toString()
                save()
                onChange?.invoke(j)
            }
            finish(j)
        }
    }

    private fun finish(j: HttpJob) {
        synchronized(j.lock) { j.state = DlState.DONE; j.speed = 0.0; if (j.total <= 0) j.total = j.done.get() }
        save()
        onChange?.invoke(j)
        schedule()
    }

    private fun fail(j: HttpJob, gen: Int, e: Exception) {
        val stopped = synchronized(j.lock) {
            if (j.gen != gen || j.state != DlState.RUNNING) false
            else {
                j.state = DlState.FAILED
                j.error = when (e) {
                    is HttpFail -> when (e.code) {
                        403, 401 -> "The site refused the download (link may have expired)"
                        404, 410 -> "File not found on the server"
                        else -> "Server error ${e.code}"
                    }
                    is javax.net.ssl.SSLHandshakeException, is javax.net.ssl.SSLPeerUnverifiedException ->
                        "The site's security certificate isn't valid, so the download was stopped"
                    is java.net.UnknownHostException -> "Couldn't find the site (check the address or Secure DNS)"
                    else -> e.message ?: "Download failed"
                }
                j.gen++
                true
            }
        }
        if (stopped) {
            val toClose = synchronized(j.lock) { j.conns.toList().also { j.conns.clear() } }
            toClose.forEach { runCatching { it.disconnect() } }
            closeFile(j)
            save()
            onChange?.invoke(j)
            schedule()
        }
    }

    private class HttpFail(val code: Int) : IOException("HTTP $code")
    private class Changed : IOException()
    private class Stopped : IOException()

    private fun hasNetwork(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return true
        return cm.activeNetwork != null
    }

    /**
     * Opens a connection for bytes [from..to] (to < 0: to the end). Uses the app's client: DNS-over-HTTPS,
     * strict certificate checks. Follows redirects, but never from https to http unless the person
     * agreed to download this file without encryption.
     */
    private fun connect(j: HttpJob, from: Long, to: Long, fresh: Boolean = false): Net.Conn {
        var url = j.url
        repeat(10) {
            val b = okhttp3.Request.Builder().url(url)
            RequestPrivacy.headers(j.httpFallback ?: j.url, url, j.headers).forEach { (k, v) -> b.header(k, v) }
            if (fresh) b.header("Connection", "close")
            b.header("Accept-Encoding", "identity") // byte ranges must match the real file
            if (from > 0 || to >= 0 || !j.probed) b.header("Range", "bytes=$from-" + (if (to in 0 until Long.MAX_VALUE) to.toString() else ""))
            if (j.probed && j.resumable) (j.etag ?: j.lastModified)?.let { b.header("If-Range", it) }
            val call = Net.client.newCall(b.build())
            val c = Net.Conn(call, call.execute())
            val code = c.responseCode
            if (code in 300..399 && code != 304) {
                val loc = c.getHeaderField("Location") ?: return c
                val next = URL(URL(url), loc).toString()
                c.disconnect()
                if (next.startsWith("http:", true) && !j.allowHttp && !Net.isLocal(URL(next).host)) {
                    throw Insecure("The site sent this file to an unencrypted (http) address")
                }
                url = next
                // Keep the original origin for subsequent range requests and retries.
                return@repeat
            }
            return c
        }
        throw IOException("Too many redirects")
    }

    /** HTTPS-Only: the file isn't available over an encrypted connection. */
    class Insecure(msg: String) : IOException(msg)

    private fun openFile(j: HttpJob) = synchronized(j.lock) {
        if (j.channel == null) {
            j.part.parentFile?.mkdirs()
            val raf = RandomAccessFile(j.part, "rw")
            j.raf = raf
            j.channel = raf.channel
        }
    }

    private fun closeFile(j: HttpJob) = synchronized(j.lock) {
        runCatching { j.channel?.force(false) }
        runCatching { j.raf?.close() }
        j.channel = null; j.raf = null
    }

    // ---------------------------------------------------------------- saving progress

    private val stateFile get() = File(app.filesDir, "fast-downloads.json")

    @Synchronized
    fun save() {
        val arr = JSONArray()
        jobs.values.forEach { j ->
            synchronized(j.lock) {
                val segs = JSONArray()
                j.segs.forEach { segs.put(JSONArray().put(it.start).put(it.pos).put(it.end)) }
                val h = JSONObject(); j.headers.filterKeys { it.equals("User-Agent", true) }.forEach { (k, v) -> h.put(k, v) }
                arr.put(JSONObject()
                    .put("id", j.id).put("url", j.url).put("h", h).put("name", j.name).put("mime", j.mime)
                    .put("part", j.part.path).put("dest", j.dest.path).put("state", j.state)
                    .put("total", j.total).put("res", j.resumable).put("probed", j.probed)
                    .put("etag", j.etag ?: "").put("lm", j.lastModified ?: "").put("err", j.error ?: "")
                    .put("uri", j.uri ?: "").put("done", j.done.get()).put("segs", segs)
                    .put("http", j.allowHttp).put("fb", j.httpFallback ?: ""))
            }
        }
        val text = arr.toString()
        runCatching {
            val tmp = File(stateFile.path + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(stateFile)
        }
    }

    private fun load() {
        val arr = runCatching { JSONArray(stateFile.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val h = HashMap<String, String>()
            o.optJSONObject("h")?.let { hj -> hj.keys().forEach { k -> if (k.equals("User-Agent", true)) h[k] = hj.getString(k) } }
            val j = HttpJob(o.getLong("id"), o.getString("url"), h, o.getString("name"), o.optString("mime"),
                File(o.getString("part")), File(o.getString("dest")))
            j.total = o.optLong("total", -1)
            j.resumable = o.optBoolean("res")
            j.probed = o.optBoolean("probed")
            j.etag = o.optString("etag").ifEmpty { null }
            j.lastModified = o.optString("lm").ifEmpty { null }
            j.error = o.optString("err").ifEmpty { null }
            j.uri = o.optString("uri").ifEmpty { null }
            j.allowHttp = o.optBoolean("http")
            j.httpFallback = o.optString("fb").ifEmpty { null }
            o.optJSONArray("segs")?.let { s ->
                for (k in 0 until s.length()) { val a = s.getJSONArray(k); j.segs += Seg(a.getLong(0), a.getLong(1), a.getLong(2)) }
            }
            j.done.set(if (j.resumable) j.segs.sumOf { it.pos - it.start } else 0)
            j.lastDone = j.done.get()
            val st = o.optInt("state")
            j.state = when (st) {
                // downloads that were going when the app closed carry on by themselves
                DlState.RUNNING, DlState.QUEUED, DlState.WAITING_NET -> DlState.QUEUED
                else -> st
            }
            if (j.state == DlState.QUEUED && !j.resumable && j.probed) restartFromZero(j)
            jobs[j.id] = j
        }
    }
}
