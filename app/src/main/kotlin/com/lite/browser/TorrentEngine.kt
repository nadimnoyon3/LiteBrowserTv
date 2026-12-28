package com.lite.browser

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import java.io.File

/** One torrent in the downloads list. */
class TJob(val id: Long, var name: String, val magnet: String?, val torrentFile: String?, val saveDir: File) {
    @Volatile var state = DlState.QUEUED
    @Volatile var handle: TorrentHandle? = null
    var hash: String = ""
    var total = 0L
    var done = 0L
    var down = 0
    var up = 0
    var peers = 0
    var seeds = 0
    var error: String? = null
    var uri: String? = null
    var mime: String = ""
    var progress = 0f
    var userPaused = false
}

/**
 * BitTorrent downloads (magnet links and .torrent files) using libtorrent.
 * Files go to the Downloads folder. Progress is saved so torrents continue after the app restarts,
 * without checking everything again. Seeding stops when a torrent finishes, to save data and battery.
 */
object TorrentEngine {
    private lateinit var app: Context
    private var session: SessionManager? = null
    private val jobs = LinkedHashMap<Long, TJob>()
    private var started = false
    var onChange: ((TJob) -> Unit)? = null

    private val dir get() = File(app.filesDir, "torrents").apply { mkdirs() }
    private val stateFile get() = File(dir, "list.json")

    @Synchronized
    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        load()
        if (jobs.isNotEmpty()) ensureSession()
        Thread({
            while (true) {
                Thread.sleep(1000)
                runCatching { poll() }
            }
        }, "torrent-poll").apply { isDaemon = true }.start()
    }

    @Synchronized fun get(id: Long) = jobs[id]
    @Synchronized fun active() = jobs.values.any { it.state in ACTIVE }
    @Synchronized fun totalSpeed() = jobs.values.filter { it.state in ACTIVE }.sumOf { it.down.toDouble() }

    private val ACTIVE = setOf(DlState.RUNNING, DlState.QUEUED, DlState.METADATA, DlState.CHECKING)

    @Synchronized
    private fun ensureSession(): SessionManager {
        session?.let { return it }
        val s = SessionManager(false)
        s.addListener(object : AlertListener {
            override fun types() = intArrayOf(AlertType.SAVE_RESUME_DATA.swig(), AlertType.METADATA_RECEIVED.swig())
            override fun alert(alert: Alert<*>) {
                if (alert is SaveResumeDataAlert) {
                    val h = alert.handle()
                    val job = synchronized(this@TorrentEngine) { jobs.values.firstOrNull { it.handle == h } } ?: return
                    runCatching { File(dir, "${job.id}.resume").writeBytes(AddTorrentParams.writeResumeDataBuf(alert.params())) }
                } else {
                    saveAllResume() // file list arrived: remember it so it isn't fetched again
                }
            }
        })
        val sp = SettingsPack().apply {
            activeDownloads(4)
            connectionsLimit(200)
            setEnableDht(true)
            setEnableLsd(true)
        }
        val params = SessionParams(sp)
        params.setPosixDiskIO() // plain file writes: works with Android's shared storage
        s.start(params)
        session = s
        return s
    }

    /**
     * The name in a magnet link (dn=…). Magnet links aren't web addresses, so Android's Uri can't read
     * their parameters (it throws); read them by hand.
     */
    fun magnetName(magnet: String): String? =
        magnet.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("dn=", ignoreCase = true) }
            ?.let { runCatching { java.net.URLDecoder.decode(it.substring(3), "UTF-8") }.getOrNull() }
            ?.trim()?.takeIf { it.isNotEmpty() }

    /** Starts a magnet link. Returns null if the link isn't a valid magnet. */
    fun addMagnet(id: Long, magnet: String, saveDir: File): TJob? {
        val p = runCatching { AddTorrentParams.parseMagnetUri(magnet) }.getOrNull() ?: return null
        val job = TJob(id, magnetName(magnet) ?: "Torrent", magnet, null, saveDir)
        job.state = DlState.METADATA
        synchronized(this) { jobs[id] = job }
        start(job, p)
        save()
        return job
    }

    /** Starts a .torrent file's contents. Returns null if the bytes aren't a valid torrent. */
    fun addTorrent(id: Long, bytes: ByteArray, saveDir: File): TJob? {
        val ti = runCatching { TorrentInfo(bytes) }.getOrNull() ?: return null
        val f = File(dir, "$id.torrent").apply { writeBytes(bytes) }
        val job = TJob(id, ti.name(), null, f.path, saveDir)
        job.total = ti.totalSize()
        synchronized(this) { jobs[id] = job }
        val p = AddTorrentParams()
        p.setTorrentInfo(ti)
        start(job, p)
        save()
        return job
    }

    private fun start(job: TJob, p: AddTorrentParams) {
        val s = ensureSession()
        job.saveDir.mkdirs()
        p.setSavePath(job.saveDir.path)
        val sw = p.swig()
        // we decide when it runs: not auto-managed, and paused only if the person paused it
        // (libtorrent adds torrents paused and lets its auto-manager start them)
        var flags = sw.flags.and_(TorrentFlags.AUTO_MANAGED.inv())
        flags = if (job.userPaused) flags.or_(TorrentFlags.PAUSED) else flags.and_(TorrentFlags.PAUSED.inv())
        sw.flags = flags
        val ec = error_code()
        val th = s.swig().add_torrent(sw, ec)
        if (ec.value() != 0 || !th.is_valid()) {
            job.state = DlState.FAILED
            job.error = ec.message().ifBlank { "Couldn't start the torrent" }
            return
        }
        job.handle = TorrentHandle(th)
        job.hash = job.handle!!.infoHash().toHex()
        if (job.userPaused) job.state = DlState.PAUSED
        DownloadService.kick(app)
    }

    fun pause(id: Long) {
        val j = get(id) ?: return
        j.userPaused = true
        j.handle?.pause()
        j.handle?.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
        j.state = DlState.PAUSED
        save()
    }

    fun resume(id: Long) {
        val j = get(id) ?: return
        if (j.state == DlState.DONE) return
        j.userPaused = false
        j.error = null
        val h = j.handle
        if (h == null || !h.isValid) restore(j) else h.resume()
        j.state = DlState.QUEUED
        save()
        DownloadService.kick(app)
    }

    fun remove(id: Long, deleteFiles: Boolean) {
        val j = synchronized(this) { jobs.remove(id) } ?: return
        val h = j.handle
        if (h != null && h.isValid) {
            if (deleteFiles) session?.remove(h, SessionHandle.DELETE_FILES) else session?.remove(h)
        }
        File(dir, "$id.resume").delete()
        File(dir, "$id.torrent").delete()
        save()
    }

    /** Re-adds a torrent after the app restarted: from its saved progress, else from the link or file. */
    private fun restore(j: TJob) {
        val resume = File(dir, "${j.id}.resume")
        if (resume.exists()) {
            val ec = error_code()
            val p = runCatching { libtorrent.read_resume_data_ex(org.libtorrent4j.Vectors.bytes2byte_vector(resume.readBytes()), ec) }.getOrNull()
            if (p != null && ec.value() == 0) {
                start(j, AddTorrentParams(p)); return
            }
        }
        when {
            j.torrentFile != null -> runCatching { TorrentInfo(File(j.torrentFile)) }.getOrNull()?.let { ti ->
                start(j, AddTorrentParams().apply { setTorrentInfo(ti) })
            }
            j.magnet != null -> runCatching { AddTorrentParams.parseMagnetUri(j.magnet) }.getOrNull()?.let { start(j, it) }
        }
    }

    private fun saveAllResume() {
        synchronized(this) { jobs.values.toList() }.forEach { j ->
            j.handle?.takeIf { it.isValid }?.let { runCatching { it.saveResumeData(TorrentHandle.SAVE_INFO_DICT) } }
        }
    }

    private var ticks = 0

    private fun poll() {
        val list = synchronized(this) { jobs.values.toList() }
        if (list.isEmpty()) return
        var changed = false
        for (j in list) {
            val h = j.handle ?: continue
            if (!h.isValid) continue
            val st = h.status()
            j.down = st.downloadPayloadRate()
            j.up = st.uploadPayloadRate()
            j.peers = st.numPeers()
            j.seeds = st.numSeeds()
            j.progress = st.progress()
            if (st.hasMetadata()) {
                j.total = st.totalWanted()
                j.done = st.totalWantedDone()
                val n = st.name()
                if (!n.isNullOrBlank() && n != j.name) { j.name = n; changed = true }
            }
            val err = st.errorCode()
            if (err != null && err.isError) {
                j.state = DlState.FAILED; j.error = err.message; changed = true; continue
            }
            if (j.state == DlState.DONE || j.userPaused) continue
            val newState = when (st.state()) {
                TorrentStatus.State.DOWNLOADING_METADATA -> DlState.METADATA
                TorrentStatus.State.CHECKING_FILES, TorrentStatus.State.CHECKING_RESUME_DATA -> DlState.CHECKING
                TorrentStatus.State.FINISHED, TorrentStatus.State.SEEDING -> DlState.DONE
                else -> DlState.RUNNING
            }
            if (newState != j.state) {
                j.state = newState
                changed = true
                if (newState == DlState.DONE) finished(j, h)
            }
        }
        // keep the saved progress fresh, about every 30 s
        if (++ticks % 30 == 0) saveAllResume()
        if (changed) save()
    }

    /** Stops seeding, then makes the files visible to gallery / file apps and remembers the main file to open. */
    private fun finished(j: TJob, h: TorrentHandle) {
        j.down = 0
        h.pause()
        h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
        val ti = h.torrentFile() ?: return
        val fs = ti.files()
        val paths = (0 until fs.numFiles()).map { fs.filePath(it, j.saveDir.path) }
        val biggest = (0 until fs.numFiles()).maxByOrNull { fs.fileSize(it) }?.let { fs.filePath(it, j.saveDir.path) }
        MediaScannerConnection.scanFile(app, paths.toTypedArray(), null) { path, uri ->
            if (path == biggest && uri != null) {
                j.uri = uri.toString()
                j.mime = android.webkit.MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(path.substringAfterLast('.', "").lowercase()) ?: ""
                save()
            }
        }
        onChange?.invoke(j)
    }

    // ---------------------------------------------------------------- list on disk

    @Synchronized
    private fun save() {
        val arr = JSONArray()
        jobs.values.forEach { j ->
            arr.put(JSONObject().put("id", j.id).put("name", j.name).put("magnet", j.magnet ?: "")
                .put("file", j.torrentFile ?: "").put("dir", j.saveDir.path).put("state", j.state)
                .put("paused", j.userPaused).put("total", j.total).put("done", j.done)
                .put("uri", j.uri ?: "").put("mime", j.mime).put("err", j.error ?: ""))
        }
        runCatching { stateFile.writeText(arr.toString()) }
    }

    private fun load() {
        val arr = runCatching { JSONArray(stateFile.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val j = TJob(o.getLong("id"), o.getString("name"), o.optString("magnet").ifEmpty { null },
                o.optString("file").ifEmpty { null }, File(o.getString("dir")))
            j.state = o.optInt("state")
            j.userPaused = o.optBoolean("paused")
            j.total = o.optLong("total"); j.done = o.optLong("done")
            j.uri = o.optString("uri").ifEmpty { null }
            j.mime = o.optString("mime")
            j.error = o.optString("err").ifEmpty { null }
            jobs[j.id] = j
        }
        // carry on with torrents that weren't finished or paused
        Thread {
            synchronized(this) { jobs.values.toList() }.forEach { j ->
                if (j.state != DlState.DONE && j.state != DlState.FAILED) {
                    if (j.userPaused) j.state = DlState.PAUSED
                    restore(j)
                }
            }
        }.start()
    }
}
