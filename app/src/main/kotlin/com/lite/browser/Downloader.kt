package com.lite.browser

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object DlState {
    const val QUEUED = 0
    const val RUNNING = 1
    const val PAUSED = 2
    const val DONE = 3
    const val FAILED = 4
    const val MISSING = 5
    const val WAITING_NET = 6
    const val METADATA = 7 // torrent: finding the file list from peers
    const val CHECKING = 8 // torrent: checking pieces already on disk
}

object DlKind {
    const val SYSTEM = 0  // Android's DownloadManager (downloads from older versions of the app)
    const val LOCAL = 1   // a file the page generated (blob:/data:)
    const val FAST = 2    // multi-connection HTTP download
    const val TORRENT = 3 // magnet link or .torrent file
    const val HLS = 4     // streamed video (.m3u8) saved as one file
}

/** A download in the app's list. */
class DlItem(
    val id: Long, var name: String, val url: String, val mime: String,
    val uri: String?, val size: Long, val time: Long, val kind: Int,
)

class DlStatus(
    val state: Int, val done: Long, val total: Long,
    val speed: Double = 0.0,           // bytes per second, down
    val up: Double = 0.0,              // torrent: bytes per second, up
    val conns: Int = 0,                // connections in use (HTTP) or peers (torrent)
    val seeds: Int = 0,
    val segs: List<LongArray>? = null, // HTTP parts: [start, pos, end]
    val resumable: Boolean = true,
    val error: String? = null,
) {
    val active get() = state == DlState.QUEUED || state == DlState.RUNNING || state == DlState.WAITING_NET ||
        state == DlState.METADATA || state == DlState.CHECKING
    val canPause get() = state == DlState.QUEUED || state == DlState.RUNNING || state == DlState.WAITING_NET ||
        state == DlState.METADATA || state == DlState.CHECKING
    val canResume get() = state == DlState.PAUSED || state == DlState.FAILED
}

/** Shared by the service (notification) and the activity. */
object Downloads {
    fun anyActive() = HttpEngine.active() || TorrentEngine.active() || HlsEngine.active()

    fun pauseAll(keepQueued: Boolean = false) {
        if (keepQueued) return // the engines keep their progress; they continue next time the app opens
        Downloader.instance?.items?.toList()?.forEach { Downloader.instance?.pause(it) }
    }

    class Summary(val title: String, val text: String, val permille: Int)

    fun summary(): Summary {
        val d = Downloader.instance
        val st = d?.statusAll().orEmpty()
        val act = d?.items.orEmpty().filter { st[it.id]?.active == true }
        val speed = HttpEngine.totalSpeed() + TorrentEngine.totalSpeed() + HlsEngine.totalSpeed()
        val done = act.sumOf { st[it.id]?.done ?: 0 }
        val total = act.sumOf { maxOf(0L, st[it.id]?.total ?: 0) }
        val title = when (act.size) {
            0 -> "Downloading"
            1 -> act[0].name
            else -> "Downloading ${act.size} files"
        }
        val pm = if (total > 0) (done * 1000 / total).toInt() else -1
        val text = buildString {
            append(fmtSpeed(speed))
            if (total > 0) append("  ·  ${done * 100 / total}%  ·  ${fmtSize(done)} of ${fmtSize(total)}")
            if (speed > 1 && total > done) append("  ·  ${fmtEta(((total - done) / speed).toLong())} left")
        }
        return Summary(title, text, pm)
    }

    fun fmtSize(b: Long): String = when {
        b >= 1L shl 30 -> String.format("%.2f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format("%.1f MB", b / 1048576.0)
        b >= 1L shl 10 -> String.format("%.0f KB", b / 1024.0)
        else -> "$b B"
    }

    fun fmtSpeed(bps: Double): String = when {
        bps >= 1048576 -> String.format("%.1f MB/s", bps / 1048576)
        bps >= 1024 -> String.format("%.0f KB/s", bps / 1024)
        else -> "${bps.toLong()} B/s"
    }

    fun fmtEta(s: Long): String = when {
        s >= 3600 -> "${s / 3600} h ${s % 3600 / 60} min"
        s >= 60 -> "${s / 60} min ${s % 60} s"
        else -> "$s s"
    }
}

/**
 * The browser's downloads list. Web downloads use the fast multi-connection engine ([HttpEngine]),
 * torrents use [TorrentEngine]; both keep running in [DownloadService] when the app is in the background.
 */
class Downloader(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val dm = app.getSystemService(DownloadManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    val items = mutableListOf<DlItem>()

    init {
        instance = this
        runCatching {
            val arr = JSONArray(prefs.getString("items", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.getLong("id")
                items.add(
                    DlItem(
                        id, o.getString("name"), o.optString("url"), o.optString("mime"),
                        o.optString("uri").ifEmpty { null }, o.optLong("size"), o.optLong("time"),
                        o.optInt("kind", if (id > 0) DlKind.SYSTEM else DlKind.LOCAL),
                    )
                )
            }
        }
        HttpEngine.init(app)
        TorrentEngine.init(app)
        HlsEngine.init(app)
        HlsEngine.onChange = { main.post { listener?.invoke(it.id) } }
        HttpEngine.onChange = { main.post { listener?.invoke(it.id) } }
        TorrentEngine.onChange = { main.post { listener?.invoke(it.id) } }
    }

    /** Told when a download finishes or fails (on the main thread). */
    var listener: ((Long) -> Unit)? = null

    private fun save() {
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject().put("id", it.id).put("name", it.name).put("url", it.url).put("mime", it.mime)
                    .put("uri", it.uri ?: "").put("size", it.size).put("time", it.time).put("kind", it.kind)
            )
        }
        prefs.edit().putString("items", arr.toString()).apply()
    }

    fun find(id: Long) = items.firstOrNull { it.id == id }

    private var lastId = 0L
    private fun newId(): Long { lastId = maxOf(System.currentTimeMillis(), lastId + 1); return lastId }

    /** Starts a web download with the fast engine. */
    fun enqueue(url: String, ua: String, cookies: String?, referer: String?, name: String, mime: String?, allowHttp: Boolean = false): DlItem {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = ua
        if (!cookies.isNullOrBlank()) headers["Cookie"] = cookies
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        val id = newId()
        val job = HttpEngine.add(id, url, headers, name, mime.orEmpty(), allowHttp)
        val item = DlItem(id, job.name, url, mime.orEmpty(), null, 0, System.currentTimeMillis(), DlKind.FAST)
        items.add(0, item)
        save()
        DownloadService.kick(app)
        return item
    }

    /** A streamed (.m3u8) video, saved as one .mp4 / .ts file. */
    fun addHls(url: String, ua: String, cookies: String?, referer: String?, name: String): DlItem {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = ua
        if (!cookies.isNullOrBlank()) headers["Cookie"] = cookies
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        val id = newId()
        HlsEngine.add(id, url, headers, name)
        val item = DlItem(id, name, url, "video/mp4", null, 0, System.currentTimeMillis(), DlKind.HLS)
        items.add(0, item)
        save()
        DownloadService.kick(app)
        return item
    }

    fun addMagnet(magnet: String): DlItem? {
        val id = newId()
        val job = TorrentEngine.addMagnet(id, magnet, HttpEngine.folder(app)) ?: return null
        val item = DlItem(id, job.name, magnet, "", null, 0, System.currentTimeMillis(), DlKind.TORRENT)
        items.add(0, item)
        save()
        DownloadService.kick(app)
        return item
    }

    fun addTorrentFile(bytes: ByteArray, source: String): DlItem? {
        val id = newId()
        val job = TorrentEngine.addTorrent(id, bytes, HttpEngine.folder(app)) ?: return null
        val item = DlItem(id, job.name, source, "", null, 0, System.currentTimeMillis(), DlKind.TORRENT)
        items.add(0, item)
        save()
        DownloadService.kick(app)
        return item
    }

    fun pause(item: DlItem) {
        when (item.kind) {
            DlKind.FAST -> HttpEngine.pause(item.id)
            DlKind.TORRENT -> TorrentEngine.pause(item.id)
            DlKind.HLS -> HlsEngine.pause(item.id)
        }
    }

    fun resume(item: DlItem) {
        when (item.kind) {
            DlKind.FAST -> HttpEngine.resume(item.id)
            DlKind.TORRENT -> TorrentEngine.resume(item.id)
            DlKind.HLS -> HlsEngine.resume(item.id)
        }
        DownloadService.kick(app)
    }

    /** Starts an old-style or page download again (fast and torrent downloads use [resume]). */
    fun retry(item: DlItem, ua: String, cookies: String?): DlItem {
        if (item.kind == DlKind.FAST || item.kind == DlKind.TORRENT || item.kind == DlKind.HLS) { resume(item); return item }
        val pos = items.indexOf(item).coerceAtLeast(0)
        if (item.kind == DlKind.SYSTEM) runCatching { dm.remove(item.id) }
        items.remove(item)
        val fresh = enqueue(item.url, ua, cookies, null, item.name, item.mime)
        items.remove(fresh)
        items.add(pos, fresh)
        save()
        return fresh
    }

    /** Saves bytes a page produced (blob: or data: links) into Downloads. Call off the main thread. */
    fun saveBytes(bytes: ByteArray, name: String, mime: String, done: (DlItem?) -> Unit) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri == null) {
                    main.post { done(null) }; return
                }
                app.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                main.post { done(addLocal(name, mime, uri.toString(), bytes.size.toLong())) }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                val file = HttpEngine.freeName(dir, name)
                file.writeBytes(bytes)
                MediaScannerConnection.scanFile(app, arrayOf(file.path), arrayOf(mime)) { _, uri ->
                    main.post { done(addLocal(file.name, mime, uri?.toString(), bytes.size.toLong())) }
                }
            }
        } catch (e: Exception) {
            main.post { done(null) }
        }
    }

    private fun addLocal(name: String, mime: String, uri: String?, size: Long): DlItem {
        val item = DlItem(-System.currentTimeMillis(), name, "", mime, uri, size, System.currentTimeMillis(), DlKind.LOCAL)
        items.add(0, item)
        save()
        return item
    }

    /** Current state of every item. */
    fun statusAll(): Map<Long, DlStatus> {
        val res = HashMap<Long, DlStatus>()
        items.forEach { item ->
            when (item.kind) {
                DlKind.LOCAL -> res[item.id] = DlStatus(if (item.uri != null) DlState.DONE else DlState.MISSING, item.size, item.size)
                DlKind.FAST -> {
                    val j = HttpEngine.get(item.id)
                    res[item.id] = if (j == null) DlStatus(DlState.MISSING, 0, 0)
                    else DlStatus(j.state, j.done.get(), j.total, j.speed, 0.0, j.connections(), 0,
                        if (j.resumable) j.segments() else null, j.resumable || !j.probed, j.error)
                }
                DlKind.HLS -> {
                    val j = HlsEngine.get(item.id)
                    if (j != null && j.name != item.name) { item.name = j.name; save() }
                    // size isn't known until every part is in: estimate it from the parts so far
                    res[item.id] = if (j == null) DlStatus(DlState.MISSING, 0, 0) else {
                        val b = j.bytes.get(); val d = j.done.get()
                        val est = if (j.state == DlState.DONE) b else if (d > 0 && j.total > 0) b * j.total / d else -1
                        DlStatus(j.state, b, est, j.speed, 0.0, j.workers, 0, null, true, j.error)
                    }
                }
                DlKind.TORRENT -> {
                    val j = TorrentEngine.get(item.id)
                    if (j != null && j.name != item.name) { item.name = j.name; save() }
                    res[item.id] = if (j == null) DlStatus(DlState.MISSING, 0, 0)
                    else DlStatus(j.state, j.done, j.total, j.down.toDouble(), j.up.toDouble(), j.peers, j.seeds, null, true, j.error)
                }
            }
        }
        val ids = items.filter { it.kind == DlKind.SYSTEM }.map { it.id }.toLongArray()
        if (ids.isNotEmpty()) {
            runCatching {
                dm.query(DownloadManager.Query().setFilterById(*ids))?.use { c ->
                    val iId = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                    val iStatus = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                    val iDone = c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val iTotal = c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    while (c.moveToNext()) {
                        val state = when (c.getInt(iStatus)) {
                            DownloadManager.STATUS_PENDING -> DlState.QUEUED
                            DownloadManager.STATUS_RUNNING -> DlState.RUNNING
                            DownloadManager.STATUS_PAUSED -> DlState.WAITING_NET
                            DownloadManager.STATUS_SUCCESSFUL -> DlState.DONE
                            else -> DlState.FAILED
                        }
                        res[c.getLong(iId)] = DlStatus(state, c.getLong(iDone), c.getLong(iTotal))
                    }
                }
            }
            items.filter { it.kind == DlKind.SYSTEM && it.id !in res }.forEach { res[it.id] = DlStatus(DlState.MISSING, 0, 0) }
        }
        return res
    }

    fun openIntent(item: DlItem): Intent? {
        var type = item.mime
        val uri: Uri = when (item.kind) {
            DlKind.SYSTEM -> {
                dm.getMimeTypeForDownloadedFile(item.id)?.let { type = it }
                dm.getUriForDownloadedFile(item.id) ?: return null
            }
            DlKind.FAST -> Uri.parse(HttpEngine.get(item.id)?.uri ?: return null)
            DlKind.HLS -> {
                val j = HlsEngine.get(item.id) ?: return null
                type = if (j.name.endsWith(".ts")) "video/mp2t" else "video/mp4"
                Uri.parse(j.uri ?: return null)
            }
            DlKind.TORRENT -> {
                val j = TorrentEngine.get(item.id) ?: return null
                type = j.mime
                Uri.parse(j.uri ?: return null)
            }
            else -> Uri.parse(item.uri ?: return null)
        }
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, type.ifBlank { "*/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Cancels a download, deletes its file(s), and removes it from the list. */
    fun delete(item: DlItem) {
        when (item.kind) {
            DlKind.SYSTEM -> runCatching { dm.remove(item.id) }
            DlKind.FAST -> {
                HttpEngine.get(item.id)?.uri?.let { u ->
                    if (Build.VERSION.SDK_INT == 29) runCatching { app.contentResolver.delete(Uri.parse(u), null, null) }
                }
                HttpEngine.remove(item.id, deleteFile = true)
            }
            DlKind.TORRENT -> TorrentEngine.remove(item.id, deleteFiles = true)
            DlKind.HLS -> HlsEngine.remove(item.id, deleteFile = true)
            else -> item.uri?.let { runCatching { app.contentResolver.delete(Uri.parse(it), null, null) } }
        }
        items.remove(item)
        save()
    }

    /** Removes finished and failed entries from the list. Files stay in the Downloads folder. */
    fun clearFinished() {
        val st = statusAll()
        val gone = items.filter { st[it.id]?.state.let { s -> s == DlState.DONE || s == DlState.FAILED || s == DlState.MISSING } }
        gone.forEach {
            when (it.kind) {
                DlKind.FAST -> if (st[it.id]?.state == DlState.FAILED) HttpEngine.remove(it.id, deleteFile = false)
                    else HttpEngine.forget(it.id)
                DlKind.TORRENT -> TorrentEngine.remove(it.id, deleteFiles = false)
                DlKind.HLS -> HlsEngine.remove(it.id, deleteFile = false)
            }
        }
        items.removeAll(gone)
        save()
    }

    companion object {
        @Volatile var instance: Downloader? = null
    }
}
