package com.lite.browser

import android.content.Context
import android.net.Uri
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.time.LocalDate
import java.util.concurrent.TimeUnit

object DailyWallpaper {
    private const val SOURCE = "https://drive.google.com/uc?export=download&id=1_J18QCtmwCPm7jQR-vNzxTMbu58ey7VU"
    private val client by lazy {
        Net.client.newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(18, TimeUnit.SECONDS).build()
    }
    private fun fetch(address: String, output: OutputStream, limit: Int, image: Boolean) {
        var request = Request.Builder().url(address).build()
        repeat(5) {
            val host = request.url.host
            require(request.url.isHttps && request.url.port == 443 &&
                (host == "drive.google.com" || host == "drive.usercontent.google.com" || host.endsWith(".googleusercontent.com")))
            client.newCall(request).execute().use { response ->
                if (response.isRedirect) {
                    val next = requireNotNull(request.url.resolve(requireNotNull(response.header("Location"))))
                    request = Request.Builder().url(next).build()
                } else {
                    check(response.isSuccessful)
                    val body = requireNotNull(response.body)
                    if (image) require(body.contentType()?.type == "image")
                    require(body.contentLength() <= limit)
                    val input = body.byteStream()
                    val buffer = ByteArray(16384)
                    var total = 0
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= limit)
                        output.write(buffer, 0, n)
                    }
                    return
                }
            }
        }
        error("Too many redirects")
    }
    private fun text(url: String, limit: Int) = ByteArrayOutputStream().also { fetch(url, it, limit, false) }.toString("UTF-8")
    fun today() = LocalDate.now().toString()
    @Synchronized fun refresh(ctx: Context, generation: Long) {
        val prefs = ctx.getSharedPreferences("lite", 0)
        val source = text(SOURCE, 65536)
        val folder = DriveList.folder(source)
        val ids = if (folder == null) DriveList.images(source, false) else
            DriveList.images(text("https://drive.google.com/embeddedfolderview?id=$folder", 1048576), true)
        val first = DriveList.next(ids, prefs.getString("last_drive_image", ""))
        val temp = File.createTempFile("drive-wall", ".img", ctx.cacheDir)
        try {
            for (offset in 0 until minOf(3, ids.size)) {
                val id = ids[(first + offset) % ids.size]
                if (ids.size > 1 && id == prefs.getString("last_drive_image", "")) continue
                try {
                    temp.outputStream().use { fetch("https://drive.google.com/thumbnail?id=$id&sz=w1280", it, 4194304, true) }
                    synchronized(CinemaWallpaper) {
                        if (generation != CinemaWallpaper.generation) return
                        CinemaWallpaper.update(ctx, Uri.fromFile(temp), true)
                        prefs.edit().putString("last_drive_image", id).putString("drive_day", today()).apply()
                    }
                    return
                } catch (_: Exception) { /* A missing or unsupported image should not block the next one. */ }
            }
            error("No usable image")
        } finally { temp.delete() }
    }
}
