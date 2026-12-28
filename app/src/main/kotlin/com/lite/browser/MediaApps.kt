package com.lite.browser

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap

/** Recognises media links and hands them to VLC, MX Player or the built-in player. */
object MediaApps {

    const val VLC = "org.videolan.vlc"
    val MX = listOf("com.mxtech.videoplayer.pro", "com.mxtech.videoplayer.ad")

    private val VIDEO_EXT = setOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "3gp", "3g2", "ts", "m2ts", "mts",
        "flv", "wmv", "mpg", "mpeg", "ogv", "m3u8", "mpd", "vob",
    )
    private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "oga", "opus", "wma", "amr", "mka", "m4b")

    /** "video", "audio", or null when the file isn't media. */
    fun kind(name: String, mime: String?): String? {
        val m = mime.orEmpty().lowercase()
        if (m.startsWith("video/") || m == "application/x-mpegurl" || m == "application/vnd.apple.mpegurl") return "video"
        if (m.startsWith("audio/")) return "audio"
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in VIDEO_EXT -> "video"
            in AUDIO_EXT -> "audio"
            else -> null
        }
    }

    fun mimeFor(name: String, mime: String?, kind: String): String {
        val m = mime.orEmpty().lowercase()
        if (m.startsWith("video/") || m.startsWith("audio/")) return m
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?.takeIf { it.startsWith("video/") || it.startsWith("audio/") }
            ?: "$kind/*"
    }

    fun installed(ctx: Context, pkg: String) =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    /** The installed MX Player (Pro preferred), or the free one's package when neither is installed. */
    fun mxPackage(ctx: Context) = MX.firstOrNull { installed(ctx, it) } ?: MX.last()

    /** Opens the stream in another player app. Returns false when that app isn't installed. */
    fun play(
        ctx: Context, pkg: String, uri: Uri, mime: String, title: String,
        ua: String?, cookie: String?, referer: String?,
        onOpened: () -> Unit = {},
    ): Boolean {
        if (pkg.startsWith("com.mxtech") && (!cookie.isNullOrBlank() || !referer.isNullOrBlank())) {
            if (!installed(ctx, pkg) || ctx !is android.app.Activity || ctx.isFinishing || ctx.isDestroyed) return false
            android.app.AlertDialog.Builder(ctx)
                .setTitle("Open in MX Player?")
                .setMessage("MX Player will receive the media link. Some sites also need cookies and the referring page. Sharing these can give MX Player access to your signed-in session.")
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Link only") { _, _ -> if (launch(ctx, pkg, uri, mime, title, ua, null, null)) onOpened() }
                .setPositiveButton("Share session") { _, _ -> if (launch(ctx, pkg, uri, mime, title, ua, cookie, referer)) onOpened() }
                .show()
            return true
        }
        return launch(ctx, pkg, uri, mime, title, ua, cookie, referer).also { if (it) onOpened() }
    }

    private fun launch(
        ctx: Context, pkg: String, uri: Uri, mime: String, title: String,
        ua: String?, cookie: String?, referer: String?,
    ): Boolean {
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .setPackage(pkg)
            .putExtra("title", title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (pkg.startsWith("com.mxtech")) {
            // MX Player sends these headers with its requests, so sites that need cookies still work.
            val headers = mutableListOf<String>()
            if (!ua.isNullOrBlank()) headers += listOf("User-Agent", ua)
            if (!cookie.isNullOrBlank()) headers += listOf("Cookie", cookie)
            if (!referer.isNullOrBlank()) headers += listOf("Referer", referer)
            if (headers.isNotEmpty()) i.putExtra("headers", headers.toTypedArray())
            i.putExtra("secure_uri", true)
        }
        return try {
            ctx.startActivity(i); true
        } catch (e: android.content.ActivityNotFoundException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    fun openStore(ctx: Context, pkg: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")))
        } catch (e: ActivityNotFoundException) {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
        }
    }
}
