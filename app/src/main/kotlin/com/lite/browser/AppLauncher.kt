package com.lite.browser

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.Collator

/** An app on the phone that has a launcher icon. [key] is "package/activity". */
class LaunchApp(val pkg: String, val cls: String, val label: String) {
    val key get() = "$pkg/$cls"
}

/**
 * The phone's apps for the start page: the favourite apps row (up to [MAX]) and the app drawer.
 * Listing apps and drawing icons is slow-ish, so call [all], [icon] and [homeJson] off the main thread.
 */
object AppLauncher {
    val settingsTile = LaunchApp("lite.shortcut", "settings", "System settings")
    const val MAX = 5
    fun trimMemory() { icons.evictAll(); synchronized(dataUrls) { dataUrls.clear() }; cache = null }

    @Volatile private var cache: List<LaunchApp>? = null
    private val icons = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val dataUrls = HashMap<String, String>()

    /** Common apps used for the row until the person picks their own. */
    private val DEFAULTS = listOf(
        listOf("com.google.android.dialer", "com.android.dialer", "com.samsung.android.dialer"),
        listOf("com.google.android.apps.messaging", "com.android.mms", "com.samsung.android.messaging"),
        listOf("com.google.android.GoogleCamera", "com.android.camera2", "com.android.camera", "com.sec.android.app.camera"),
        listOf("com.google.android.apps.photos", "com.android.gallery3d", "com.sec.android.gallery3d", "com.miui.gallery"),
        listOf("com.whatsapp", "com.google.android.youtube", "com.android.settings"),
        listOf("com.google.android.youtube", "com.android.settings"),
        listOf("com.android.settings"),
    )

    /** Every app with a launcher icon, sorted by name (not this browser). */
    fun all(ctx: Context, refresh: Boolean = false): List<LaunchApp> {
        cache?.takeIf { !refresh }?.let { return it }
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val collator = Collator.getInstance()
        val tv = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        val list = (pm.queryIntentActivities(tv, 0) + pm.queryIntentActivities(main, 0))
            .filter { it.activityInfo.packageName != ctx.packageName }
            .map { LaunchApp(it.activityInfo.packageName, it.activityInfo.name, it.loadLabel(pm).toString().trim()) }
            .distinctBy { it.key }
            .sortedWith { a, b -> collator.compare(a.label, b.label) }
        // Some TV firmware exposes Settings only through the system action.
        val drawer = listOf(settingsTile) + list
        cache = drawer
        return drawer
    }

    fun find(ctx: Context, key: String) = all(ctx).firstOrNull { it.key == key }

    // ------------------------------------------------------------ favourites

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("apps", Context.MODE_PRIVATE)

    /** The chosen apps' keys in order. Until the person chooses, a few common apps. */
    fun favorites(ctx: Context): List<String> {
        val p = prefs(ctx)
        val installed = all(ctx)
        if (p.contains("fav")) {
            val arr = runCatching { JSONArray(p.getString("fav", "[]")) }.getOrElse { JSONArray() }
            return (0 until arr.length()).map { arr.optString(it) }.filter { k -> installed.any { it.key == k } }
        }
        val picked = mutableListOf<String>()
        for (choices in DEFAULTS) {
            if (picked.size >= MAX) break
            val app = choices.firstNotNullOfOrNull { pkg -> installed.firstOrNull { it.pkg == pkg && it.key !in picked } }
            if (app != null) picked += app.key
        }
        return picked
    }

    fun setFavorites(ctx: Context, keys: List<String>) {
        prefs(ctx).edit().putString("fav", JSONArray(keys.take(MAX)).toString()).apply()
    }

    // ------------------------------------------------------------ icons

    /** The icon if it's already drawn (main thread safe). */
    fun cachedIcon(app: LaunchApp, px: Int): Bitmap? = icons.get("${app.key}@$px")

    /** The app's icon drawn at [px] pixels square (cached). */
    fun icon(ctx: Context, app: LaunchApp, px: Int): Bitmap? {
        val id = "${app.key}@$px"
        icons.get(id)?.let { return it }
        val pm = ctx.packageManager
        val d = if (app === settingsTile) requireNotNull(ctx.getDrawable(android.R.drawable.ic_menu_preferences))
            else runCatching { pm.getActivityIcon(ComponentName(app.pkg, app.cls)) }
            .recoverCatching { pm.getApplicationIcon(app.pkg) }.getOrNull() ?: return null
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, px, px)
        d.draw(Canvas(bmp))
        icons.put(id, bmp)
        return bmp
    }

    private fun dataUrl(ctx: Context, app: LaunchApp): String? {
        synchronized(dataUrls) { dataUrls[app.key]?.let { return it } }
        val bmp = icon(ctx, app, 144) ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        val url = "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        synchronized(dataUrls) { dataUrls[app.key] = url }
        return url
    }

    /** The favourites row for the start page: [{k, n, i}] */
    fun homeJson(ctx: Context): String {
        all(ctx, refresh = true) // pick up apps installed or removed since last time
        val arr = JSONArray()
        favorites(ctx).forEach { k ->
            val app = find(ctx, k) ?: return@forEach
            arr.put(JSONObject().put("k", app.key).put("n", app.label).put("i", dataUrl(ctx, app) ?: ""))
        }
        return arr.toString()
    }

    // ------------------------------------------------------------ opening

    /** Opens an app. Returns false if it's gone. */
    fun launch(ctx: Context, key: String): Boolean {
        val pkg = key.substringBefore('/')
        val cls = key.substringAfter('/', "")
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(pkg, cls))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { ctx.startActivity(i); true }.getOrElse {
            val alt = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            runCatching { ctx.startActivity(alt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)
        }
    }
}
