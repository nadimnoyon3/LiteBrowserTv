package com.lite.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.webkit.WebResourceResponse
import java.io.File
import java.util.UUID

/** One app-private, sampled JPEG. Only a local WebView resource URL is sent to Home. */
object CinemaWallpaper {
    private const val PREFIX = "https://cinema-wallpaper.invalid/"
    private const val LIMIT = 1280
    private fun file(ctx: Context, drive: Boolean) = File(ctx.filesDir, if (drive) "daily.jpg" else "cinema.jpg")
    @Volatile var generation = 0L
    @Volatile private var showingDrive = false
    @Synchronized fun select(ctx: Context, drive: Boolean) {
        val p = ctx.getSharedPreferences("lite", 0)
        p.edit().putBoolean("show_drive", drive).apply()
        showingDrive = drive
        localUrl = if (drive || p.getBoolean("custom_wallpaper", false)) PREFIX + UUID.randomUUID() else ""
    }
    @Volatile private var localUrl = ""
    fun url(ctx: Context): String {
        val p = ctx.getSharedPreferences("lite", 0)
        if (localUrl.isEmpty() && (p.getBoolean("show_drive", false) || p.getBoolean("custom_wallpaper", false)))
            select(ctx, p.getBoolean("show_drive", false))
        return localUrl
    }
    fun response(ctx: Context, url: String): WebResourceResponse? {
        if (!url.startsWith(PREFIX)) return null
        val stream = if (url == localUrl) runCatching { file(ctx, showingDrive).inputStream() }.getOrNull() else null
        return WebResourceResponse("image/jpeg", null, if (stream == null) 404 else 200,
            if (stream == null) "Missing" else "OK", mapOf("Cache-Control" to "no-store"), stream)
    }
    @Synchronized fun update(ctx: Context, uri: Uri?, drive: Boolean = false) {
        val dest = file(ctx, drive)
        if (uri == null) {
            if (dest.exists()) check(dest.delete())
        } else {
            require(uri.scheme == "content" || uri.scheme == "file")
            val resolver = ctx.contentResolver
            val image = if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                    val w = info.size.width
                    val h = info.size.height
                    val longest = maxOf(w, h)
                    if (longest > LIMIT) decoder.setTargetSize(
                        maxOf(1, (w.toLong() * LIMIT / longest).toInt()),
                        maxOf(1, (h.toLong() * LIMIT / longest).toInt()))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                }
            } else {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                require(opts.outWidth > 0 && opts.outHeight > 0)
                opts.inJustDecodeBounds = false
                opts.inSampleSize = 1
                opts.inPreferredConfig = Bitmap.Config.RGB_565
                while (maxOf(opts.outWidth, opts.outHeight).toLong() > LIMIT.toLong() * opts.inSampleSize)
                    opts.inSampleSize *= 2
                requireNotNull(resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) })
            }
            val temp = File(ctx.filesDir, "cinema.tmp")
            try {
                temp.outputStream().buffered().use { check(image.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
                android.system.Os.rename(temp.path, dest.path)
            } finally {
                image.recycle()
                temp.delete()
            }
        }
        if (!drive) ctx.getSharedPreferences("lite", 0).edit().putBoolean("custom_wallpaper", uri != null)
            .putBoolean("daily_wallpaper", false).apply()
        select(ctx, drive)
    }
}
