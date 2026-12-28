package com.lite.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * A saved site. [icon] is a PNG data URL, or "builtin:<name>" for the start page's own
 * line-art icons (mail, notes, music, read), or null while no icon is known.
 */
class SavedSite(val url: String, var title: String, var icon: String?)

/** A list of saved sites kept in app storage: used for bookmarks and for the start page row. */
class SiteStore(context: Context, private val key: String, defaults: List<SavedSite> = emptyList()) {

    private val prefs = context.applicationContext.getSharedPreferences("sites", Context.MODE_PRIVATE)
    val items = mutableListOf<SavedSite>()

    init {
        val raw = prefs.getString(key, null)
        if (raw == null) {
            items += defaults
        } else runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items += SavedSite(o.getString("u"), o.optString("t"), o.optString("i").ifEmpty { null })
            }
        }
    }

    fun save() {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("u", it.url).put("t", it.title).put("i", it.icon ?: "")) }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    fun find(url: String) = items.firstOrNull { same(it.url, url) }
    fun contains(url: String) = find(url) != null

    fun add(site: SavedSite) {
        if (contains(site.url)) return
        items += site
        save()
    }

    fun remove(url: String): SavedSite? {
        val s = find(url) ?: return null
        items.remove(s)
        save()
        return s
    }

    /** Puts a removed site back where it was (for Undo). */
    fun restore(site: SavedSite, index: Int) {
        if (contains(site.url)) return
        items.add(index.coerceIn(0, items.size), site)
        save()
    }

    fun indexOf(url: String) = items.indexOfFirst { same(it.url, url) }

    /** Moves a site to another position in the row. */
    fun move(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices || from == to) return
        items.add(to, items.removeAt(from))
        save()
    }

    /** Replaces a site in place (same position in the row). */
    fun update(oldUrl: String, site: SavedSite) {
        val i = indexOf(oldUrl)
        if (i < 0) return
        items[i] = site
        save()
    }

    companion object {
        fun same(a: String, b: String) = a.trimEnd('/') == b.trimEnd('/')

        /** The start page used to come with Mail, Notes, Music and Read; it now starts empty. */
        private val OLD_DEFAULTS = setOf(
            "https://mail.google.com/", "https://keep.google.com/", "https://music.youtube.com/", "https://news.google.com/",
        )

        /** Removes the old built-in shortcuts once, keeping everything the person added. */
        fun dropOldDefaults(store: SiteStore, prefs: android.content.SharedPreferences) {
            if (prefs.getBoolean("defaults_removed", false)) return
            store.items.removeAll { it.icon?.startsWith("builtin:") == true && it.url in OLD_DEFAULTS }
            store.save()
            prefs.edit().putBoolean("defaults_removed", true).apply()
        }

        private val main = Handler(Looper.getMainLooper())

        /**
         * Finds the best icon for a page, off the main thread: the site's large touch icon if it
         * has one, else the favicon the page showed, else the site's /apple-touch-icon.png or
         * /favicon.ico. [done] gets a 96 px PNG data URL, or null (main thread).
         */
        fun fetchIcon(pageUrl: String, touchIconUrl: String?, favicon: Bitmap?, done: (String?) -> Unit) {
            Thread {
                val host = Uri.parse(pageUrl).let { "${it.scheme}://${it.authority}" }
                var bmp: Bitmap? = touchIconUrl?.let { download(it) }
                if (bmp == null && favicon != null && favicon.width >= 32) bmp = favicon
                if (bmp == null) bmp = download("$host/apple-touch-icon.png")
                if (bmp == null) bmp = favicon ?: download("$host/favicon.ico")
                val result = bmp?.let { toDataUrl(it) }
                main.post { done(result) }
            }.start()
        }

        /** Icons are only fetched over https (http:// addresses are upgraded), never in the clear. */
        private fun download(url: String): Bitmap? = runCatching {
            val bytes = Net.bytes(Net.upgrade(url), mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android) LiteBrowser"), 2_000_000)
            bytes?.takeIf { it.isNotEmpty() }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }.getOrNull()

        /** A picture from the phone as an icon: centre square crop, 128 px. Call off the main thread. */
        fun iconFromImage(ctx: Context, uri: Uri): String? = runCatching {
            val cr = ctx.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 256 && bounds.outHeight / (sample * 2) >= 256) sample *= 2
            val full = cr.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return@runCatching null
            val s = minOf(full.width, full.height)
            val square = Bitmap.createBitmap(full, (full.width - s) / 2, (full.height - s) / 2, s, s)
            val bmp = Bitmap.createScaledBitmap(square, 128, 128, true)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()

        private fun toDataUrl(src: Bitmap): String {
            val bmp = Bitmap.createScaledBitmap(src, 96, 96, true)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }

        /** Decodes a saved icon for the app's own lists (bookmarks sheet). */
        fun decode(icon: String?): Bitmap? {
            if (icon == null || !icon.startsWith("data:")) return null
            return runCatching {
                val b = Base64.decode(icon.substringAfter(","), Base64.DEFAULT)
                BitmapFactory.decodeByteArray(b, 0, b.size)
            }.getOrNull()
        }
    }
}
