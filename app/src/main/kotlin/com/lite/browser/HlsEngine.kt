package com.lite.browser

import android.content.Context
import android.media.MediaScannerConnection
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One streamed video (HLS, .m3u8) being saved as a single file. */
class HJob(val id: Long, val url: String, val headers: Map<String, String>, var name: String) {
    @Volatile var state = DlState.QUEUED
    @Volatile var total = 0            // parts in the stream
    val done = AtomicInteger(0)        // parts saved
    val bytes = AtomicLong(0)
    @Volatile var speed = 0.0
    var lastBytes = 0L
    var error: String? = null
    var uri: String? = null
    var dest: String? = null
    @Volatile var gen = 0
    @Volatile var workers = 0
}

/**
 * Saves HLS streams (the .m3u8 format many sites use for video) as one file you can play anywhere:
 * picks the best quality, downloads its parts 4 at a time, then joins them (.mp4 for fragmented-MP4
 * streams, .ts otherwise). Pause / continue keeps the parts already saved. Encrypted (DRM or
 * key-protected) streams are refused rather than broken open.
 */
object HlsEngine {
    private const val CONN = 4
    private lateinit var app: Context
    private val jobs = LinkedHashMap<Long, HJob>()
    private var started = false
    var onChange: ((HJob) -> Unit)? = null

    private val dir get() = File(app.filesDir, "hls").apply { mkdirs() }
    private val stateFile get() = File(dir, "list.json")

    @Synchronized
    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        Net.init(app)
        load()
        Thread({
            while (true) {
                Thread.sleep(500)
                synchronized(this) { jobs.values.toList() }.forEach { j ->
                    val b = j.bytes.get()
                    j.speed = if (j.state == DlState.RUNNING) j.speed * 0.6 + (b - j.lastBytes) * 2.0 * 0.4 else 0.0
                    j.lastBytes = b
                }
            }
        }, "hls-speed").apply { isDaemon = true }.start()
        schedule()
    }

    @Synchronized fun get(id: Long) = jobs[id]
    @Synchronized fun active() = jobs.values.any { it.state == DlState.RUNNING || it.state == DlState.QUEUED }
    @Synchronized fun totalSpeed() = jobs.values.sumOf { it.speed }

    fun add(id: Long, url: String, headers: Map<String, String>, name: String): HJob {
        val j = HJob(id, url, headers, name)
        synchronized(this) { jobs[id] = j }
        save(); schedule()
        return j
    }

    fun pause(id: Long) { get(id)?.let { it.state = DlState.PAUSED; it.gen++ }; save() }

    fun resume(id: Long) {
        val j = get(id) ?: return
        if (j.state == DlState.DONE || j.state == DlState.RUNNING) return
        j.error = null; j.state = DlState.QUEUED
        save(); schedule()
    }

    fun remove(id: Long, deleteFile: Boolean) {
        val j = synchronized(this) { jobs.remove(id) } ?: return
        j.gen++; j.state = DlState.PAUSED
        File(dir, id.toString()).deleteRecursively()
        if (deleteFile) j.dest?.let { File(it).delete() }
        save()
    }

    @Synchronized
    fun schedule() {
        if (!started) return
        jobs.values.filter { it.state == DlState.QUEUED }.forEach { j ->
            j.state = DlState.RUNNING
            val gen = ++j.gen
            Thread({ run(j, gen) }, "hls-${j.id}").start()
        }
        DownloadService.kick(app)
    }

    private fun text(url: String, h: Map<String, String>) =
        Net.bytes(url, h, 5_000_000)?.toString(Charsets.UTF_8) ?: throw IOException("Couldn't read the video stream")

    private fun attr(line: String, key: String): String? =
        Regex("$key=(\"[^\"]*\"|[^,]*)").find(line)?.groupValues?.get(1)?.trim('"')

    private fun run(j: HJob, gen: Int) {
        try {
            // 1. the playlist; a master playlist lists qualities: take the highest
            var listUrl = j.url
            var pl = text(listUrl, j.headers)
            if (!pl.trimStart().startsWith("#EXTM3U")) throw IOException("This isn't a video stream")
            if (pl.contains("#EXT-X-STREAM-INF")) {
                val lines = pl.lines()
                var best = -1L; var bestUri: String? = null
                lines.forEachIndexed { i, l ->
                    if (l.startsWith("#EXT-X-STREAM-INF")) {
                        val bw = attr(l, "BANDWIDTH")?.toLongOrNull() ?: 0
                        val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                        if (next != null && bw >= best) { best = bw; bestUri = next.trim() }
                    }
                }
                listUrl = URL(URL(listUrl), bestUri ?: throw IOException("No video in this stream")).toString()
                if (j.url.startsWith("https:", true) && !listUrl.startsWith("https:", true)) throw IOException("Insecure playlist")
                pl = text(listUrl, RequestPrivacy.headers(j.url, listUrl, j.headers))
            }
            // 2. protected streams are left alone
            Regex("#EXT-X-KEY:[^\\n]*").findAll(pl).forEach {
                if (attr(it.value, "METHOD")?.uppercase() != "NONE") throw IOException("This video is protected (encrypted), so it can't be saved")
            }
            if (!pl.contains("#EXT-X-ENDLIST")) throw IOException("This is a live stream, which can't be saved")
            val base = URL(listUrl)
            val init = Regex("#EXT-X-MAP:[^\\n]*").find(pl)?.let { m -> attr(m.value, "URI")?.let { URL(base, it).toString() } }
            val parts = pl.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { URL(base, it).toString() }
            if (parts.isEmpty()) throw IOException("No video in this stream")
            j.total = parts.size
            val folder = File(dir, j.id.toString()).apply { mkdirs() }

            // 3. parts, 4 at a time; parts already saved (before a pause) are kept
            val all = (if (init != null) listOf(init) else emptyList()) + parts
            val offset = if (init != null) 1 else 0
            j.done.set(parts.indices.count { File(folder, "%05d".format(it + offset)).exists() })
            j.bytes.set(folder.listFiles()?.sumOf { it.length() } ?: 0)
            val next = AtomicInteger(0)
            var failure: Exception? = null
            val threads = (0 until CONN).map {
                Thread {
                    while (failure == null && j.gen == gen) {
                        val i = next.getAndIncrement()
                        if (i >= all.size) break
                        val f = File(folder, "%05d".format(i))
                        if (f.exists()) continue
                        var tries = 0
                        while (true) {
                            if (j.gen != gen) return@Thread
                            val tmp = File(folder, "%05d.tmp".format(i))
                            val saved = runCatching {
                                val part = all[i]
                                if (listUrl.startsWith("https:", true) && !part.startsWith("https:", true)) throw IOException("Insecure segment")
                                val c = Net.open(part, RequestPrivacy.headers(j.url, part, j.headers))
                                try {
                                    check(c.responseCode == 200)
                                    c.inputStream.use { input -> tmp.outputStream().use { output ->
                                        val buffer = ByteArray(32768)
                                        var total = 0L
                                        while (true) {
                                            if (j.gen != gen) throw IOException("Paused")
                                            val count = input.read(buffer)
                                            if (count < 0) break
                                            total += count
                                            check(total <= 64L * 1024 * 1024)
                                            output.write(buffer, 0, count)
                                        }
                                        check(total > 0)
                                    } }
                                    check(tmp.renameTo(f))
                                } finally { c.disconnect() }
                            }.isSuccess
                            if (saved) {
                                j.bytes.addAndGet(f.length())
                                if (i >= offset) j.done.incrementAndGet()
                                break
                            }
                            if (++tries > 5) { failure = IOException("Part ${i + 1} couldn't be downloaded"); break }
                            Thread.sleep(1000L * tries)
                        }
                    }
                }.apply { start() }
            }
            j.workers = CONN
            threads.forEach { it.join() }
            j.workers = 0
            if (j.gen != gen) { save(); return }
            failure?.let { throw it }

            // 4. join into one file in Downloads
            val ext = if (init != null) "mp4" else "ts"
            val out = HttpEngine.freeName(HttpEngine.folder(app), j.name.substringBeforeLast('.') + "." + ext)
            out.outputStream().buffered().use { o -> all.indices.forEach { i -> File(folder, "%05d".format(i)).inputStream().use { it.copyTo(o) } } }
            folder.deleteRecursively()
            j.dest = out.path
            j.name = out.name
            j.state = DlState.DONE
            save()
            MediaScannerConnection.scanFile(app, arrayOf(out.path), arrayOf(if (ext == "mp4") "video/mp4" else "video/mp2t")) { _, uri ->
                j.uri = uri?.toString(); save(); onChange?.invoke(j)
            }
            onChange?.invoke(j)
        } catch (e: Exception) {
            if (j.gen != gen) return
            j.state = DlState.FAILED
            j.error = e.message ?: "Couldn't save this video"
            save()
            onChange?.invoke(j)
        }
    }

    @Synchronized
    private fun save() {
        val arr = JSONArray()
        jobs.values.forEach { j ->
            val h = JSONObject(); j.headers.filterKeys { it.equals("User-Agent", true) }.forEach { (k, v) -> h.put(k, v) }
            arr.put(JSONObject().put("id", j.id).put("url", j.url).put("h", h).put("name", j.name)
                .put("state", j.state).put("err", j.error ?: "").put("uri", j.uri ?: "").put("dest", j.dest ?: "")
                .put("total", j.total).put("done", j.done.get()).put("bytes", j.bytes.get()))
        }
        runCatching { stateFile.writeText(arr.toString()) }
    }

    private fun load() {
        val arr = runCatching { JSONArray(stateFile.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val h = HashMap<String, String>()
            o.optJSONObject("h")?.let { hj -> hj.keys().forEach { k -> if (k.equals("User-Agent", true)) h[k] = hj.getString(k) } }
            val j = HJob(o.getLong("id"), o.getString("url"), h, o.getString("name"))
            val st = o.optInt("state")
            j.state = if (st == DlState.RUNNING || st == DlState.QUEUED) DlState.QUEUED else st // carry on after a restart
            j.error = o.optString("err").ifEmpty { null }
            j.uri = o.optString("uri").ifEmpty { null }
            j.dest = o.optString("dest").ifEmpty { null }
            j.total = o.optInt("total"); j.done.set(o.optInt("done")); j.bytes.set(o.optLong("bytes"))
            jobs[j.id] = j
        }
    }
}
