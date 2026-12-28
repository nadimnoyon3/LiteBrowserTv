package com.lite.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.Base64
import android.util.Patterns
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.net.http.SslError
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

private const val HOME = "file:///android_asset/home.html"
private const val REQ_FILE = 7
private const val REQ_ICON = 21
private const val REQ_NOTIFY = 22

/** Tells the browser when a video starts playing on a page (for the "Video found" popup). */
private const val VIDEO_JS = """(function(){if(window.__liteV)return;window.__liteV=1;
function rep(v){try{var s=v.currentSrc||v.src||'';if(!s){var o=v.querySelector('source');if(o)s=o.src;}
LiteVideo.played(String(s),document.title||'');}catch(e){}}
document.addEventListener('play',function(e){var t=e.target;if(t&&t.tagName==='VIDEO')rep(t);},true);
var vs=document.getElementsByTagName('video');for(var i=0;i<vs.length;i++){if(!vs[i].paused)rep(vs[i]);}})();"""
private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** One browser tab. A restored tab keeps its URL in [pending] and loads only when opened. */
class Tab(private val context: Context, private val configure: (Tab) -> Unit) {
    var liveWeb: WebView? = null
    var savedState: Bundle? = null
    var savedUrl: String? = null
    var savedTitle: String? = null
    val web: WebView get() {
        liveWeb?.let { return it }
        val created = WebView(context)
        liveWeb = created
        try { configure(this) } catch (e: Exception) { liveWeb = null; created.destroy(); throw e }
        return created
    }
    fun release(save: Boolean = true) {
        val view = liveWeb ?: return
        savedUrl = view.url ?: savedUrl
        savedTitle = view.title ?: savedTitle
        if (save) savedState = Bundle().also { view.saveState(it) }
        (view.parent as? ViewGroup)?.removeView(view)
        liveWeb = null
        view.stopLoading()
        view.destroy()
        favicon = null
        videos.clear()
    }
    val blocked = AtomicInteger(0)
    var pending: String? = null
    @Volatile var pageHost: String = ""
    var popup = false          // opened by a page with window.open / target=_blank
    var opener: Tab? = null
    var loadFailed = false
    var favicon: Bitmap? = null       // icon the page showed, for bookmarks / home page
    var touchIconUrl: String? = null  // the site's larger app icon, if it declares one
    var httpsTry: String? = null // HTTPS-Only: the http:// address while its https:// version is being tried
    // Video download popup: videos this page played or loaded, newest last (filled from a background thread)
    val videos: MutableMap<String, VideoHit> = java.util.Collections.synchronizedMap(LinkedHashMap())
    @Volatile var videoHidden = false   // the person closed the popup on this page
    @Volatile var videoTitle = ""
}

/** A video file or stream a page used. [hls]: an .m3u8 stream rather than one file. */
class VideoHit(val url: String, val hls: Boolean, val ext: String)

private class PendingBlob(val token: String, val name: String, val mime: String)

/** Views of one row in the Downloads sheet, updated in place while it is open. */
private class DlRow(val item: DlItem, val state: Int, val sub: TextView, val info: TextView, val bar: SegBar)

class MainActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(TvPreferences.wrap(base)) }

    companion object {
        const val ACTION_SHOW_DOWNLOADS = "com.lite.browser.SHOW_DOWNLOADS"
    }

    private val engines = listOf(
        "DuckDuckGo" to "https://duckduckgo.com/?q=",
        "Google" to "https://www.google.com/search?q=",
        "Brave Search" to "https://search.brave.com/search?q=",
        "Startpage" to "https://www.startpage.com/do/search?q=",
        "Bing" to "https://www.bing.com/search?q=",
    )

    private val tabs = mutableListOf<Tab>()
    private var current = 0
    private lateinit var prefs: SharedPreferences
    private lateinit var downloader: Downloader
    private lateinit var history: HistoryStore
    private lateinit var bookmarks: SiteStore
    private lateinit var homeSites: SiteStore
    private lateinit var root: FrameLayout
    private lateinit var webHolder: FrameLayout
    private lateinit var snackHost: FrameLayout
    private lateinit var progress: ProgressBar
    private lateinit var urlBar: EditText
    private lateinit var secureIcon: ImageView
    private lateinit var actionBtn: ImageButton
    private lateinit var backBtn: ImageButton
    private lateinit var tabCount: TextView
    private lateinit var dlDot: View
    private lateinit var overlay: FrameLayout

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var loading = false
    private var desktop = false
    private var fullscreen = false // page full screen: no toolbar, no system bars
    private lateinit var fsExit: ImageButton
    private val fadeExit = Runnable { fsExit.animate().alpha(0.35f).setDuration(400).start() }
    private var defaultUa = ""
    @Volatile private var adblock = true
    @Volatile private var pendingBlob: PendingBlob? = null

    private var downloadsOpen = false
    private val dlRows = mutableListOf<DlRow>()
    private var dlSpeed: TextView? = null
    private var tickerOn = false
    private var snackSeq = 0
    private var browserReady = false
    private var startupFailed = false
    private var pageNotice: View? = null
    private var pointerMode = false
    private var pointerX = 240f
    private var pointerY = 180f
    private var pointerDot: View? = null
    private val pageTimeout = Runnable {
        val tab = cur()
        if (loading && !isFinishing && tab != null && !tab.loadFailed) {
            val attemptedHttp = tab.httpsTry
            if (attemptedHttp != null && tab.liveWeb?.url?.let {
                    val active = Uri.parse(it)
                    active.scheme == "https" && active.host == Uri.parse(attemptedHttp).host
                } == true) {
                tab.httpsTry = null
                tab.liveWeb?.stopLoading()
                insecureWarning(tab, attemptedHttp)
            } else {
                // A slow page is not a load failure. Never cover its content with a modal card.
                snack("Still loading. Use Menu to retry, open Home, or check Tv Toggle.")
            }
        }
    }

    private fun restartCurrentPage() {
        clearPageNotice()
        runCatching { cur()?.let {
            val retryUrl = it.pending ?: it.savedUrl ?: it.liveWeb?.url ?: HOME
            it.release(save = false)
            it.savedState = null
            it.httpsTry = null
            it.loadFailed = false
            it.pending = retryUrl
            switchTo(current)
        } }.onFailure { showPageNotice("Retry failed: ${it.message}") }
    }

    private fun clearPageNotice() {
        handler.removeCallbacks(pageTimeout)
        pageNotice?.let { root.removeView(it) }
        pageNotice = null
    }

    private fun showPageNotice(message: String, actions: Boolean = true) {
        clearPageNotice()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(24), dp(32), dp(24))
            background = rounded(getColor(R.color.surface), 16)
            addView(label("Lite Browser TV", 26f, R.color.text, true))
            addView(label(message, 19f, R.color.text).apply { maxLines = 6 })
            if (actions) {
                addView(pillButton("Retry", true) {
                    if (startupFailed || !browserReady) recreate() else {
                        restartCurrentPage()
                    }
                })
                addView(pillButton("Open Home", false) {
                    clearPageNotice()
                    if (browserReady) { cur()?.liveWeb?.stopLoading(); cur()?.web?.loadUrl(HOME) } else recreate()
                })
                addView(pillButton("Tv Toggle / compatibility rendering", false) { clearPageNotice(); showTvSettings() })
                addView(pillButton("Android settings", false) { openTvSystemSettings() })
            }
        }
        root.addView(card, FrameLayout.LayoutParams(minOf(dp(700), resources.displayMetrics.widthPixels - dp(48)), WRAP, Gravity.CENTER))
        pageNotice = card
        TvUi.prepare(card)
        if (actions) card.post { card.getFocusables(View.FOCUS_FORWARD).firstOrNull()?.requestFocus() }
    }

    private fun openTvSystemSettings() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
            .onFailure { snack("System settings could not be opened") }
    }

    private fun showTvSettings() {
        val memory = android.app.ActivityManager.MemoryInfo()
        getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
        val provider = runCatching { WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } }.getOrNull()
        showSheet { card ->
            card.addView(label("Tv Toggle", 25f, R.color.text, true))
            addTvToggles(card)
            card.addView(row(R.drawable.ic_delete, "Clear browser memory",
                "TV available RAM: ${Formatter.formatShortFileSize(this, memory.availMem)} / ${Formatter.formatShortFileSize(this, memory.totalMem)}") {
                AlertDialog.Builder(this).setTitle("Release browser memory?")
                    .setMessage("Unload inactive tabs and release browser image/page caches. Tabs remain listed and reload when opened; unsent forms and page playback in inactive tabs may reset. Bookmarks, cookies, history and downloads are kept. This does not force-stop other TV apps.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Clear memory") { _, _ ->
                        val count = tabs.count { it !== cur() && it.liveWeb != null }
                        tabs.filter { it !== cur() }.forEach { it.release() }
                        cur()?.liveWeb?.clearCache(false)
                        AppLauncher.trimMemory()
                        homeAppsJson = null
                        hideSheet()
                        snack("Released browser caches and unloaded $count inactive tabs")
                    }.show()
            })
            val software = prefs.getBoolean("tv_software", false)
            card.addView(row(R.drawable.ic_desktop, "Compatibility rendering", "Software rendering for blank pages; may be slower", trailing = toggle(software)) {
                prefs.edit().putBoolean("tv_software", !software).apply()
                tabs.forEach { it.liveWeb?.setLayerType(if (!software) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_NONE, null) }
                hideSheet()
                if (browserReady) cur()?.liveWeb?.reload() else recreate()
            })
            card.addView(row(R.drawable.ic_search, "Remote pointer", "For websites that do not support D-pad focus", trailing = toggle(pointerMode)) {
                pointerMode = !pointerMode
                hideSheet()
                if (pointerMode) { cur()?.liveWeb?.requestFocus(); drawPointer() } else {
                    pointerDot?.let { (it.parent as? ViewGroup)?.removeView(it) }; pointerDot = null
                }
            })
            card.addView(row(R.drawable.ic_menu, "Remote help", "D-pad: move • OK: activate • Menu: browser menu • channel keys: scroll") {
                AlertDialog.Builder(this).setTitle("TV remote")
                    .setMessage("Use D-pad and OK for controls. Hold OK for shortcut/app options. Menu opens the browser menu; Back closes panels or goes back. In pointer mode, arrows move the cursor and OK clicks a webpage. Channel up/down scroll pages. In the player, OK reveals controls; Back hides them before exiting. With controls hidden, left/right seek and Up/Down adjust video brightness when enabled in Tv Toggle. Media keys control playback.")
                    .setPositiveButton("OK", null).show()
            })
            card.addView(row(R.drawable.ic_globe, "WebView provider", provider ?: "No usable provider detected") { openTvSystemSettings() })
            card.addView(row(R.drawable.ic_menu, "TV system settings", "Manage other apps and device storage") { openTvSystemSettings() })
        }
    }

    private fun cinema() = prefs.getBoolean("tv_cinema", true)

    private var wallpaperBusy = false
    private var fetchingWallpaper = false
    private val dailyCheck = Runnable { checkDailyWallpaper() }
    private fun checkDailyWallpaper() {
        handler.removeCallbacks(dailyCheck)
        if (!browserReady || !cinema() || !prefs.getBoolean("daily_wallpaper", false) || isFinishing || isDestroyed) return
        val now = java.time.ZonedDateTime.now()
        val tomorrow = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
        val due = prefs.getString("drive_day", "") != DailyWallpaper.today()
        val delay = java.time.Duration.between(now, tomorrow).toMillis().coerceAtLeast(1000L)
        handler.postDelayed(dailyCheck, if (due) minOf(delay, 1800000L) else delay)
        if (due && System.currentTimeMillis() >= prefs.getLong("drive_retry_after", 0)) nextWallpaper(false)
    }
    private fun nextWallpaper(manual: Boolean) {
        if (fetchingWallpaper || wallpaperBusy) {
            if (manual) snack("Wallpaper update already in progress")
            return
        }
        fetchingWallpaper = true
        val generation = CinemaWallpaper.generation
        val ctx = applicationContext
        if (manual) snack("Getting next wallpaper…")
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val result = runCatching { DailyWallpaper.refresh(ctx, generation) }
            runOnUiThread {
                fetchingWallpaper = false
                if (!isFinishing && !isDestroyed && generation == CinemaWallpaper.generation) {
                    if (result.isSuccess) {
                        prefs.edit().remove("drive_retry_after").apply()
                        refreshHomePages()
                        if (manual) snack("Wallpaper updated")
                    } else {
                        prefs.edit().putLong("drive_retry_after", System.currentTimeMillis() + 1800000L).apply()
                        if (manual) snack("Could not load a public Drive image. Your wallpaper was kept.")
                    }
                }
            }
        }.start()
    }
    private fun updateWallpaper(uri: Uri?) {
        if (wallpaperBusy) return
        CinemaWallpaper.generation++
        wallpaperBusy = true
        val ctx = applicationContext
        Thread {
            val result = runCatching { CinemaWallpaper.update(ctx, uri) }
            runOnUiThread {
                wallpaperBusy = false
                if (!isDestroyed && !isFinishing) {
                    if (result.isSuccess) {
                        refreshHomePages()
                        snack(if (uri == null) "Original wallpaper restored" else "Cinema wallpaper saved")
                    } else snack("Could not change wallpaper. Try a local JPEG or PNG.")
                }
            }
        }.start()
    }

    private fun pickWallpaper() {
        for (action in listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT)) {
            val pick = Intent(action).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
            if (runCatching { startActivityForResult(pick, 715) }.isSuccess) return
        }
        snack("No image picker available. Install a TV file manager to choose a picture.")
    }

    private fun addTvToggles(card: LinearLayout) {
        card.addView(row(R.drawable.ic_desktop, "Interface style", if (cinema()) "Cinema" else "Classic · previous layout") {
            AlertDialog.Builder(this).setTitle("Interface style")
                .setSingleChoiceItems(arrayOf("Cinema", "Classic · previous layout"), if (cinema()) 0 else 1) { dialog, index ->
                    prefs.edit().putBoolean("tv_cinema", index == 0).apply()
                    dialog.dismiss()
                    hideSheet()
                    refreshHomePages()
                    applyChrome()
                    checkDailyWallpaper()
                }.setNegativeButton("Cancel", null).show()
        })
        if (cinema()) {
            card.addView(row(R.drawable.ic_desktop, "Cinema wallpaper", "Choose a picture from TV storage or restore the original") {
                AlertDialog.Builder(this).setTitle("Cinema wallpaper")
                    .setItems(arrayOf("Choose image from TV storage", "Restore original landscape", "Use saved local picture")) { _, choice ->
                        hideSheet()
                        when (choice) {
                            0 -> pickWallpaper()
                            1 -> updateWallpaper(null)
                            else -> if (prefs.getBoolean("custom_wallpaper", false)) {
                                CinemaWallpaper.generation++
                                prefs.edit().putBoolean("daily_wallpaper", false).apply()
                                CinemaWallpaper.select(this, false)
                                refreshHomePages()
                            } else snack("Choose an image from TV storage first")
                        }
                    }.setNegativeButton("Cancel", null).show()
            })
            val full = prefs.getBoolean("full_wallpaper", false)
            card.addView(row(R.drawable.ic_desktop, "Full-screen wallpaper",
                if (full) "Covers Home · turn off for the top banner" else "Top banner · turn on to cover Home", trailing = toggle(full)) {
                prefs.edit().putBoolean("full_wallpaper", !full).apply()
                hideSheet(); refreshHomePages()
            })
            val daily = prefs.getBoolean("daily_wallpaper", false)
            card.addView(row(R.drawable.ic_reload, "Daily wallpaper",
                "Use a new Drive picture each day. Turn off to keep the current picture.", trailing = toggle(daily)) {
                CinemaWallpaper.generation++
                prefs.edit().putBoolean("daily_wallpaper", !daily).remove("drive_retry_after").apply()
                hideSheet()
                if (!daily && !prefs.getBoolean("show_drive", false)) prefs.edit().remove("drive_day").apply()
                checkDailyWallpaper()
            })
            card.addView(row(R.drawable.ic_reload, "Next wallpaper", "Get the next picture from Drive now") {
                hideSheet(); nextWallpaper(true)
            })
            val keepToolbar = prefs.getBoolean("cinema_home_toolbar", false)
            card.addView(row(R.drawable.ic_menu, "Show toolbar on Home", "Keep the top address bar above the Cinema layout", trailing = toggle(keepToolbar)) {
                prefs.edit().putBoolean("cinema_home_toolbar", !keepToolbar).apply()
                hideSheet()
                applyChrome()
            })
        }
        card.addView(row(R.drawable.ic_desktop, "Browser theme", if (isLight()) "Light" else "Dark") {
            AlertDialog.Builder(this).setTitle("Browser theme")
                .setSingleChoiceItems(arrayOf("Light", "Dark"), if (isLight()) 0 else 1) { dialog, which ->
                    prefs.edit().putString("tv_theme", if (which == 0) "light" else "dark").commit()
                    dialog.dismiss(); recreate()
                }.setNegativeButton("Cancel", null).show()
        })
        val brightness = prefs.getBoolean("tv_dpad_brightness", true)
        card.addView(row(R.drawable.ic_brightness, "Player Up / Down brightness",
            "With controls hidden: adjust video brightness by 5%. Does not change TV backlight.", trailing = toggle(brightness)) {
            prefs.edit().putBoolean("tv_dpad_brightness", !brightness).apply(); showTvSettings()
        })
        card.addView(row(R.drawable.ic_home, "Change default launcher",
            "Choose the Home app for startup and the remote Home button") { changeLauncher() })
        card.addView(row(R.drawable.ic_shield, "HTTP site exceptions", "Skip Continue to site only for saved HTTP addresses and ports") { showHttpExceptions() })
    }

    private fun isDefaultTvHome(): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == packageName
    }

    private fun currentHomeApp(): android.content.pm.ResolveInfo? {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = packageManager.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY) ?: return null
        return resolved.takeIf { it.activityInfo.packageName != "android" }
    }

    private var previousLauncher: String? = null
    private fun changeLauncher(returned: Boolean = false) {
        val current = currentHomeApp()
        val pkg = current?.activityInfo?.packageName
        val name = current?.loadLabel(packageManager)?.toString() ?: "No default detected"
        val choices = mutableListOf<Pair<String, () -> Unit>>()
        fun launch(intent: Intent) {
            previousLauncher = pkg
            runCatching { startActivityForResult(intent, 410) }.onFailure {
                launcherHelp()
            }
        }
        if (pkg != packageName && Build.VERSION.SDK_INT >= 29) {
            val roles = getSystemService(android.app.role.RoleManager::class.java)
            if (roles != null && roles.isRoleAvailable(android.app.role.RoleManager.ROLE_HOME) &&
                !roles.isRoleHeld(android.app.role.RoleManager.ROLE_HOME)) {
                choices.add("Use Lite Browser TV as Home" to {
                    launch(roles.createRequestRoleIntent(android.app.role.RoleManager.ROLE_HOME))
                })
            }
        }
        choices.add("Choose Home app in Android" to { launch(Intent(android.provider.Settings.ACTION_HOME_SETTINGS)) })
        choices.add("Open Default apps settings" to { launch(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) })
        if (pkg != null) choices.add("Open current launcher info" to {
            launch(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)))
        })
        choices.add("TV system settings" to { openTvSystemSettings() })
        choices.add("Help changing Home on this TV" to { launcherHelp() })
        val status = if (returned && pkg == previousLauncher) "Home unchanged · try another option" else "Change default launcher"
        AlertDialog.Builder(this).setTitle("$status\nCurrent Home · $name")
            .setItems(choices.map { it.first }.toTypedArray()) { _, index -> choices[index].second() }
            .setNegativeButton("Close", null).show()
    }

    private fun launcherHelp() {
        AlertDialog.Builder(this).setTitle("Choose a Home app")
            .setMessage("In TV settings, open Apps → Default apps → Home app. If missing, open the current launcher's App info → Open by default → Clear defaults, then press Home and select Always. Some Q5 firmware locks the Home app.")
            .setPositiveButton("TV settings") { _, _ -> openTvSystemSettings() }
            .setNegativeButton("Back") { _, _ -> changeLauncher() }.show()
    }

    private fun openTvHome() {
        if (!browserReady) return
        hideSheet(); closeDrawer(animate = false)
        if (customView != null) hideCustomView()
        val index = tabs.indexOfFirst { isHome(it) }
        if (index >= 0) switchTo(index) else addTab(HOME)
    }

    private fun showHttpExceptions() {
        showSheet { card ->
            card.addView(label("HTTP site exceptions", 24f, R.color.text, true))
            card.addView(label("Saved HTTP addresses skip the Continue to site warning. HTTP traffic is unencrypted. HTTPS certificate checks and server passwords still apply. Exceptions cover one exact host and port, not subdomains.", 14f, R.color.text2).apply { maxLines = 8 })
            card.addView(row(R.drawable.ic_add, "Add site", "Example: http://172.16.50.4 or http://172.16.50.4:8080") {
                val input = EditText(this).apply { setSingleLine(); hint = "http://172.16.50.4"; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI }
                val dialog = AlertDialog.Builder(this).setTitle("Allow this HTTP site").setView(input)
                    .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val origin = HttpExceptionRules.canonicalOrigin(input.text.toString())
                        if (origin == null) input.error = "Enter an HTTP host with an optional valid port; no passwords or wildcards"
                        else { TvPreferences.save(this, TvPreferences.exceptions(this) + origin); dialog.dismiss(); showHttpExceptions() }
                    }
                }
                dialog.show()
            })
            TvPreferences.exceptions(this).sorted().forEach { origin ->
                card.addView(row(R.drawable.ic_delete, origin, "Select to remove this exception") {
                    TvPreferences.save(this, TvPreferences.exceptions(this) - origin); showHttpExceptions()
                })
            }
            card.addView(row(R.drawable.ic_back, "Back to Tv Toggle", "") { showTvSettings() })
        }
    }

    private fun drawPointer() {
        val w = cur()?.liveWeb ?: return
        pointerX = pointerX.coerceIn(0f, maxOf(0, w.width - 1).toFloat())
        pointerY = pointerY.coerceIn(0f, maxOf(0, w.height - 1).toFloat())
        val dot = pointerDot ?: TextView(this).apply {
            text = "+"; textSize = 28f; setTextColor(Color.CYAN); isFocusable = false
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
        }.also { pointerDot = it }
        if (dot.parent == null) webHolder.addView(dot, FrameLayout.LayoutParams(dp(28), dp(36)))
        dot.x = pointerX - dp(10); dot.y = pointerY - dp(18)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU && drawer != null && overlay.visibility != View.VISIBLE && drawerOptions != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) drawerOptions?.invoke()
            return true
        }
        val focusGroup = (pageNotice as? ViewGroup) ?: overlay.takeIf { it.visibility == View.VISIBLE } ?: drawer
        if (focusGroup != null && TvUi.moveWithin(focusGroup, event)) return true
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                clearPageNotice()
                if (browserReady && cur()?.liveWeb != null) showMenu() else showTvSettings()
            }
            return true
        }
        val w = cur()?.liveWeb
        if (w != null && w.hasFocus() && overlay.visibility != View.VISIBLE && pageNotice == null) {
            if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -> { w.pageUp(false); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN -> { w.pageDown(false); return true }
            }
            if (pointerMode && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val step = dp(if (event.repeatCount > 4) 24 else 12)
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> pointerX -= step
                        KeyEvent.KEYCODE_DPAD_RIGHT -> pointerX += step
                        KeyEvent.KEYCODE_DPAD_UP -> pointerY -= step
                        KeyEvent.KEYCODE_DPAD_DOWN -> pointerY += step
                        else -> if (event.repeatCount == 0) {
                            val now = android.os.SystemClock.uptimeMillis()
                            for (action in intArrayOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                                val touch = android.view.MotionEvent.obtain(now, now, action, pointerX, pointerY, 0)
                                w.dispatchTouchEvent(touch); touch.recycle()
                            }
                        }
                    }
                    drawPointer()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) AppLauncher.trimMemory()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("lite", MODE_PRIVATE)
        if (!prefs.contains("daily_wallpaper")) {
            val fresh = !prefs.contains("tabs") && !prefs.contains("custom_wallpaper") &&
                !prefs.contains("tv_cinema") && !prefs.contains("tv_theme")
            prefs.edit().putBoolean("daily_wallpaper", fresh)
                .putBoolean("full_wallpaper", prefs.getBoolean("full_wallpaper", fresh)).apply()
        }

        adblock = prefs.getBoolean("adblock", true)
        AdBlocker.init(this)

        history = HistoryStore(this)
        bookmarks = SiteStore(this, "bookmarks")
        homeSites = SiteStore(this, "home")
        SiteStore.dropOldDefaults(homeSites, prefs)

        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        webHolder = findViewById(R.id.web_holder)
        snackHost = findViewById(R.id.snack_host)
        progress = findViewById(R.id.progress)
        urlBar = findViewById(R.id.url)
        urlGhost = findViewById(R.id.url_ghost)
        suggestScroll = findViewById(R.id.suggest_scroll)
        suggestList = findViewById(R.id.suggest_list)
        secureIcon = findViewById(R.id.secure)
        actionBtn = findViewById(R.id.btn_action)
        backBtn = findViewById(R.id.btn_back)
        tabCount = findViewById(R.id.tab_count)
        dlDot = findViewById(R.id.dl_dot)
        overlay = findViewById(R.id.overlay)
        fsExit = findViewById(R.id.fs_exit)
        fsExit.setOnClickListener { setFullscreen(false) }
        makeDraggable(fsExit)

        setupWindow()
        setupBar()
        TvUi.prepare(root)
        root.viewTreeObserver.addOnGlobalLayoutListener { TvUi.prepare(root) }
        showPageNotice("Starting Lite Browser TV…", actions = false)
        root.post {
            try { startBrowser() } catch (e: Exception) {
                startupFailed = true
                android.util.Log.e("LiteBrowserTV", "Browser startup failed", e)
                showPageNotice("Browser could not start: ${e.javaClass.simpleName}: ${e.message}\nCheck that Android System WebView is enabled and up to date.")
            } catch (e: LinkageError) {
                startupFailed = true
                android.util.Log.e("LiteBrowserTV", "Native initialization failed", e)
                showPageNotice("A required system or native library could not load: ${e.message}")
            }
        }
    }

    private fun startBrowser() {
        Net.init(this)
        downloader = Downloader.instance ?: Downloader(this)
        downloader.listener = { id -> onDownloadChanged(id) }
        // Safe Browsing is optional on OEM WebView providers. Do not block the native UI on it.
        if (Build.VERSION.SDK_INT >= 27) runCatching { WebView.startSafeBrowsing(this) { } }
        if (prefs.getBoolean("fullscreen", false)) setFullscreen(true, announce = false)

        // Restore last session's tabs (lazily) and open any link we were launched with.
        prefs.getString("tabs", null)?.split('\n')?.filter { it.isNotBlank() }?.forEach { addTab(it, select = false) }
        val incoming = intentUrl(intent)
        when {
            intent.hasCategory(Intent.CATEGORY_HOME) -> {
                val homeIndex = tabs.indexOfFirst { isHome(it) }
                if (homeIndex >= 0) switchTo(homeIndex) else addTab(HOME)
            }
            incoming != null -> addTab(incoming)
            tabs.isEmpty() -> addTab(HOME)
            else -> switchTo(prefs.getInt("cur", 0).coerceIn(0, tabs.lastIndex))
        }

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
        browserReady = true
        handler.postDelayed(dailyCheck, 2500L)
        registerDownloadReceiver()
        if (browserReady) startTicker()
        handleDownloadIntent(intent)
    }

    /** The download notification, magnet links and .torrent files opened from other apps. */
    private fun handleDownloadIntent(i: Intent?): Boolean {
        if (i == null) return false
        if (i.action == ACTION_SHOW_DOWNLOADS) { root.post { showDownloads() }; return true }
        if (i.action != Intent.ACTION_VIEW) return false
        val data = i.data ?: return false
        if (data.scheme == "magnet") { root.post { askTorrent(data.toString()) }; return true }
        val isTorrent = i.type == "application/x-bittorrent" || data.lastPathSegment?.endsWith(".torrent", true) == true
        if (isTorrent && (data.scheme == "content" || data.scheme == "file")) {
            Thread {
                val bytes = runCatching { contentResolver.openInputStream(data)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16384)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(out.size() + count <= 8 * 1024 * 1024)
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                } }.getOrNull()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (bytes == null) snack("Couldn't open this torrent")
                    else android.app.AlertDialog.Builder(this)
                        .setTitle("Start torrent download?")
                        .setMessage("Another app opened a torrent. Peers and trackers can see your IP address and file information.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Start download") { _, _ -> addTorrentBytes(bytes, data.toString()) }
                        .show()
                }
            }.start()
            return true
        }
        return false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasCategory(Intent.CATEGORY_HOME)) { setIntent(intent); openTvHome(); return }
        if (handleDownloadIntent(intent)) { setIntent(intent); return }
        intentUrl(intent)?.let {
            if (overlay.visibility == View.VISIBLE) hideSheet()
            closeDrawer(animate = false)
            addTab(it)
        }
    }

    override fun onResume() {
        super.onResume()
        if (browserReady) {
            handler.removeCallbacks(dailyCheck)
            handler.postDelayed(dailyCheck, 2500L)
            refreshHomePages()
        }
        cur()?.liveWeb?.onResume()
        if (browserReady) startTicker()
        loadHomeApps() // apps may have been installed or removed meanwhile
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && browserReady) restoreHomeSelection()
        // Dialogs and other apps can bring the system bars back: hide them again
        if (hasFocus && (fullscreen || customView != null)) applyBarStyle(fullscreen = true)
    }

    /** Full screen browsing: hides the toolbar and the system bars. A small corner button exits. */
    private fun setFullscreen(on: Boolean, announce: Boolean = true) {
        fullscreen = on
        prefs.edit().putBoolean("fullscreen", on).apply()
        if (on) urlBar.clearFocus()
        applyBarStyle(fullscreen = on || customView != null)
        root.requestApplyInsets()
        handler.removeCallbacks(fadeExit)
        fsExit.alpha = 1f
        applyChrome()
        if (on) {
            handler.postDelayed(fadeExit, 2500) // fade so it doesn't cover the page
            if (announce) snack("Full screen on · tap the corner button to exit")
        }
    }

    private fun isHome(t: Tab?): Boolean {
        val u = t?.pending ?: t?.liveWeb?.url ?: t?.savedUrl
        return u == null || u == HOME
    }

    /**
     * The start page brings its own bottom bar (back, forward, new tab, tabs, menu), so the
     * toolbar hides there and the window takes the page's paper colour. Full screen hides it too.
     */
    private fun applyChrome() {
        val home = isHome(cur())
        val vis = if (fullscreen || (home && cinema() && !prefs.getBoolean("cinema_home_toolbar", false) && cur()?.liveWeb?.url == HOME)) View.GONE else View.VISIBLE
        findViewById<View>(R.id.toolbar).visibility = vis
        findViewById<View>(R.id.toolbar_divider).visibility = vis
        fsExit.visibility = if (fullscreen && !home) View.VISIBLE else View.GONE
        root.setBackgroundColor(getColor(if (home) R.color.home_bg else R.color.surface))
        if (home) {
            urlBar.clearFocus()
            cur()?.web?.let { sendHomeState(it) }
        }
    }

    /** Tells the start page the clock format, tab count and whether back/forward are possible. */
    private fun restoreHomeSelection() {
        val w = cur()?.liveWeb ?: return
        if (w.url != HOME || !browserReady) return
        w.post {
            if (isDestroyed || isFinishing || cur()?.liveWeb !== w || w.url != HOME ||
                !w.isAttachedToWindow || !hasWindowFocus() || overlay.visibility == View.VISIBLE ||
                drawer != null || pageNotice != null || customView != null || pointerMode ||
                urlBar.hasFocus() || findViewById<View>(R.id.toolbar).hasFocus()) return@post
            w.requestFocus()
            w.evaluateJavascript("window.restoreTvFocus && window.restoreTvFocus()", null)
        }
    }

    private fun sendHomeState(w: WebView) {
        if (w.url != HOME) return
        val sites = org.json.JSONArray()
        homeSites.items.forEach { sites.put(JSONObject().put("u", it.url).put("t", it.title).put("i", it.icon ?: "")) }
        val wallpaper = if (cinema()) CinemaWallpaper.url(this) else ""
        val js = "window.liteConfig&&liteConfig({fullWallpaper:${prefs.getBoolean("full_wallpaper", false)},wallpaper:${JSONObject.quote(wallpaper)},h24:${android.text.format.DateFormat.is24HourFormat(this)}," +
            "cinema:${cinema()},theme:\"${if (isLight()) "light" else "dark"}\",tabs:${tabs.size},back:${w.canGoBack()},fwd:${w.canGoForward()},quote:${prefs.getInt("quote_skip", 0)},sites:$sites" +
            (homeAppsJson?.let { ",apps:$it" } ?: "") + "})"
        w.evaluateJavascript(js, null)
    }

    /** Re-sends the site row to every tab showing the start page. */
    private fun refreshHomePages() {
        tabs.filter { isHome(it) && it.pending == null }.forEach { it.liveWeb?.let { w -> sendHomeState(w) } }
    }

    // ---------------------------------------------------------------- bookmarks & start page sites

    private fun pageTitle(t: Tab): String {
        val url = t.web.url.orEmpty()
        return t.web.title?.takeIf { it.isNotBlank() && it != url } ?: displayUrl(url)
    }

    /** Adds the page to a list and fills in its icon in the background. */
    private fun savePage(store: SiteStore, t: Tab) {
        val url = t.web.url ?: return
        // Keep a short name: "GitHub · Change is constant…" becomes "GitHub"
        val short = pageTitle(t).split(" · ", " - ", " – ", " — ", " | ", ": ").first().trim().take(40)
        val site = SavedSite(url, short.ifBlank { displayUrl(url) }, null)
        store.add(site)
        SiteStore.fetchIcon(url, t.touchIconUrl, t.favicon) { icon ->
            if (icon != null) {
                listOf(bookmarks, homeSites).forEach { s -> s.find(url)?.let { if (it.icon == null) { it.icon = icon; s.save() } } }
                refreshHomePages()
            }
        }
        refreshHomePages()
    }

    /** "Save page": switches for Bookmarks and Home page, either or both. */
    private fun showSaveSheet(animate: Boolean = true) {
        val t = cur() ?: return
        val url = t.web.url ?: return
        val inBookmarks = bookmarks.contains(url)
        val onHome = homeSites.contains(url)
        showSheet(animate) { c ->
            c.addView(label("Save page", 17f, R.color.text, bold = true).apply { setPadding(dp(14), dp(6), dp(14), dp(2)) })
            c.addView(label("${pageTitle(t)}  ·  ${displayUrl(url)}", 13f, R.color.text2).apply { setPadding(dp(14), 0, dp(14), dp(8)) })
            c.addView(divider())
            c.addView(row(R.drawable.ic_bookmark, "Bookmarks", "Find it later in Menu → Bookmarks", trailing = toggle(inBookmarks)) {
                if (inBookmarks) bookmarks.remove(url) else savePage(bookmarks, t)
                showSaveSheet(animate = false)
            })
            c.addView(row(R.drawable.ic_home, "Home page", "Shows under the search box on the start page", trailing = toggle(onHome)) {
                if (onHome) { homeSites.remove(url); refreshHomePages() } else savePage(homeSites, t)
                showSaveSheet(animate = false)
            })
            c.addView(LinearLayout(this).apply {
                gravity = Gravity.END
                setPadding(dp(8), dp(8), dp(8), dp(2))
                addView(pillButton("Done", filled = true) { hideSheet() })
            })
        }
    }

    private fun iconView(site: SavedSite): ImageView = ImageView(this).apply {
        val bmp = SiteStore.decode(site.icon)
        if (bmp != null) {
            setImageBitmap(bmp)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(6).toFloat())
            }
        } else {
            setImageResource(R.drawable.ic_globe)
        }
    }

    // ---------------------------------------------------------------- edit / delete a start page site

    private var editIcon: String? = null
    private var editPreview: ImageView? = null
    private var editPreviewNote: TextView? = null

    /** Long-press on a start page site: Edit or Delete. */
    private fun showSiteOptions(url: String) {
        val site = homeSites.find(url) ?: return
        showSheet { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(4), dp(14), dp(10))
                addView(iconView(site), LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(14) })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(site.title.ifBlank { displayUrl(site.url) }, 17f, R.color.text, bold = true))
                    addView(label(displayUrl(site.url), 13f, R.color.text2))
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
            })
            c.addView(divider())
            c.addView(row(R.drawable.ic_edit, "Edit", "Change the name, address or icon") { showEditSite(site.url) })
            if (homeSites.items.size > 1) {
                c.addView(row(R.drawable.ic_reorder, "Reorder", "Change the order of your shortcuts") { showReorder(animate = false) })
            }
            c.addView(row(R.drawable.ic_delete, "Delete", "Remove it from the home page") {
                hideSheet()
                val i = homeSites.indexOf(site.url)
                val removed = homeSites.remove(site.url) ?: return@row
                refreshHomePages()
                snack("Deleted ${removed.title}", "Undo") { homeSites.restore(removed, i); refreshHomePages() }
            })
        }
    }

    /** Reorder the start page shortcuts with up/down buttons. Changes apply straight away. */
    private fun showReorder(animate: Boolean = true) {
        showSheet(animate) { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(4), dp(6), dp(4))
                addView(label("Home page shortcuts", 17f, R.color.text, bold = true), LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(pillButton("Done", filled = true) { hideSheet() })
            })
            c.addView(label("The first four show without scrolling.", 12.5f, R.color.text2).apply { setPadding(dp(14), 0, dp(14), dp(8)) })
            if (homeSites.items.isEmpty()) {
                c.addView(label("No shortcuts yet. Open a site, then Menu → Save → Home page.", 14f, R.color.text2).apply {
                    gravity = Gravity.CENTER; maxLines = 3; setPadding(dp(14), dp(24), dp(14), dp(28))
                }, LinearLayout.LayoutParams(MATCH, WRAP))
            }
            val last = homeSites.items.lastIndex
            homeSites.items.toList().forEachIndexed { i, s ->
                fun arrow(icon: Int, desc: String, enabled: Boolean, to: Int) = ImageButton(this).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.text))
                    background = ripple()
                    contentDescription = desc
                    isEnabled = enabled
                    alpha = if (enabled) 1f else 0.25f
                    setOnClickListener {
                        homeSites.move(i, to)
                        refreshHomePages()
                        showReorder(animate = false)
                    }
                }
                c.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(dp(14), dp(4), dp(4), dp(4))
                    addView(label("${i + 1}", 13f, R.color.text2).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(22), WRAP).apply { marginEnd = dp(8) })
                    addView(iconView(s), LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(14) })
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(label(s.title.ifBlank { displayUrl(s.url) }, 15f, R.color.text))
                        addView(label(displayUrl(s.url), 12.5f, R.color.text2))
                    }, LinearLayout.LayoutParams(0, WRAP, 1f))
                    addView(arrow(R.drawable.ic_up, "Move up", i > 0, i - 1), LinearLayout.LayoutParams(dp(44), dp(44)))
                    addView(arrow(R.drawable.ic_down, "Move down", i < last, i + 1), LinearLayout.LayoutParams(dp(44), dp(44)))
                })
            }
        }
    }

    private fun field(hintText: String, value: String, type: Int) = EditText(this).apply {
        hint = hintText
        setText(value)
        textSize = 15f
        setSingleLine()
        inputType = type
        setTextColor(getColor(R.color.text))
        setHintTextColor(getColor(R.color.text2))
        background = rounded(getColor(R.color.pill), 14)
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    private fun updateEditPreview() {
        val p = editPreview ?: return
        val bmp = SiteStore.decode(editIcon)
        if (bmp != null) {
            p.setImageBitmap(bmp); p.imageTintList = null
        } else {
            p.setImageResource(R.drawable.ic_globe)
            p.imageTintList = ColorStateList.valueOf(getColor(R.color.text2))
        }
        editPreviewNote?.text = when {
            editIcon == null -> "Letter tile"
            editIcon!!.startsWith("builtin:") -> "Built-in line icon"
            else -> "Custom icon"
        }
    }

    /** Edit a start page site: name, address and icon (picture from the phone, the site's own icon, or a letter). */
    private fun showEditSite(url: String) {
        val site = homeSites.find(url) ?: return
        editIcon = site.icon
        showSheet(animate = false) { c ->
            c.addView(label("Edit shortcut", 17f, R.color.text, bold = true).apply { setPadding(dp(14), dp(4), dp(14), dp(10)) })

            // Icon preview + choices
            editPreview = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat())
                }
                background = rounded(getColor(R.color.pill), 14)
            }
            editPreviewNote = label("", 12.5f, R.color.text2)
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), 0, dp(14), dp(8))
                addView(editPreview, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(14) })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label("Icon", 15f, R.color.text))
                    addView(editPreviewNote)
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
            })
            updateEditPreview()
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(10), 0, dp(10), dp(10))
                addView(pillButton("Choose image", filled = false) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), REQ_ICON)
                })
                addView(pillButton("Site icon", filled = false) {
                    editPreviewNote?.text = "Getting the site's icon…"
                    SiteStore.fetchIcon(site.url, null, null) { icon ->
                        if (icon != null) editIcon = icon else snack("This site has no icon")
                        updateEditPreview()
                    }
                })
                addView(pillButton("Letter", filled = false) { editIcon = null; updateEditPreview() })
            })

            val nameField = field("Name", site.title, android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS)
            val urlField = field("Site address", site.url, android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
            c.addView(label("Name", 12.5f, R.color.text2).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) })
            c.addView(nameField, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(10), 0, dp(10), dp(8)) })
            c.addView(label("Site address", 12.5f, R.color.text2).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) })
            c.addView(urlField, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(10), 0, dp(10), dp(8)) })

            c.addView(LinearLayout(this).apply {
                gravity = Gravity.END
                setPadding(dp(8), dp(8), dp(8), dp(2))
                addView(pillButton("Cancel", filled = false) { hideKeyboardFor(nameField); hideSheet() })
                addView(pillButton("Save", filled = true) {
                    var addr = urlField.text.toString().trim()
                    if (addr.isEmpty()) { snack("Enter the site address"); return@pillButton }
                    if (!Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(addr)) addr = "https://$addr"
                    val host = Uri.parse(addr).host
                    if (host.isNullOrBlank() || (!host.contains('.') && host != "localhost")) {
                        snack("That doesn't look like a site address"); return@pillButton
                    }
                    if (!SiteStore.same(addr, site.url) && homeSites.contains(addr)) {
                        snack("That site is already on the home page"); return@pillButton
                    }
                    val name = nameField.text.toString().trim().ifEmpty { host.removePrefix("www.") }
                    homeSites.update(site.url, SavedSite(addr, name, editIcon))
                    hideKeyboardFor(nameField)
                    hideSheet()
                    refreshHomePages()
                    snack("Shortcut saved")
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
            })
        }
    }

    private fun hideKeyboardFor(v: View) {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun showBookmarks(animate: Boolean = true) {
        showSheet(animate) { c ->
            c.addView(label("Bookmarks", 17f, R.color.text, bold = true).apply { setPadding(dp(14), dp(4), dp(14), dp(8)) })
            if (bookmarks.items.isEmpty()) {
                c.addView(label("No bookmarks yet. Open a site, then Menu → Save.", 14f, R.color.text2).apply {
                    gravity = Gravity.CENTER; maxLines = 3; setPadding(dp(14), dp(24), dp(14), dp(28))
                }, LinearLayout.LayoutParams(MATCH, WRAP))
            }
            bookmarks.items.toList().forEach { b ->
                val close = ImageButton(this).apply {
                    setImageResource(R.drawable.ic_close)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.text2))
                    background = ripple()
                    contentDescription = "Remove bookmark"
                    setOnClickListener { bookmarks.remove(b.url); showBookmarks(animate = false) }
                }
                val r = row(R.drawable.ic_globe, b.title.ifBlank { displayUrl(b.url) }, displayUrl(b.url), trailing = close) {
                    hideSheet(); navigate(b.url)
                } as LinearLayout
                // Swap the generic icon for the site's own
                val old = r.getChildAt(0)
                r.removeViewAt(0)
                r.addView(iconView(b), 0, old.layoutParams)
                c.addView(r)
            }
        }
    }

    private val handler by lazy { android.os.Handler(mainLooper) }

    /** Lets the exit button be dragged out of the way of page buttons; a plain tap still clicks it. */
    @SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(v: View) {
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startTx = 0f; var startTy = 0f; var dragging = false
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startTx = view.translationX; startTy = view.translationY
                    dragging = false
                    handler.removeCallbacks(fadeExit)
                    view.animate().cancel(); view.alpha = 1f
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val parent = view.parent as View
                        // Keep the button inside the screen
                        view.translationX = (startTx + dx).coerceIn(-(view.left.toFloat()), (parent.width - view.right).toFloat())
                        view.translationY = (startTy + dy).coerceIn(-(view.top.toFloat()), (parent.height - view.bottom).toFloat())
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (!dragging) view.performClick()
                    handler.postDelayed(fadeExit, 2500)
                }
                android.view.MotionEvent.ACTION_CANCEL -> handler.postDelayed(fadeExit, 2500)
            }
            true
        }
    }

    override fun onPause() {
        super.onPause()
        cancelDrawerHold?.invoke()
        handler.removeCallbacks(dailyCheck)
        cur()?.liveWeb?.onPause()
        if (browserReady) runCatching { CookieManager.getInstance().flush() }
    }

    override fun onStop() {
        super.onStop()
        root.removeCallbacks(ticker)
        tickerOn = false
        if (!browserReady) return
        val urls = tabs.joinToString("\n") { t ->
            val u = t.pending ?: t.liveWeb?.url ?: t.savedUrl
            if (u != null && (u.startsWith("http://") || u.startsWith("https://"))) u else HOME
        }
        prefs.edit().putString("tabs", urls).putInt("cur", current).apply()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(downloadReceiver) }
        if (::downloader.isInitialized) downloader.listener = null
        root.removeCallbacks(ticker)
        iconPool.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        tabs.forEach { it.release(false) }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    @SuppressLint("GestureBackNavigation") // API 33+ uses the registered OnBackInvokedDispatcher.
    override fun onBackPressed() = handleBack()

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 410) {
            root.post { if (!isFinishing && !isDestroyed) changeLauncher(returned = true) }
            return
        }
        if (requestCode == 715) {
            if (resultCode == RESULT_OK) data?.data?.let { updateWallpaper(it) }
            return
        }
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        } else if (requestCode == REQ_ICON) {
            // A picture chosen as a shortcut icon
            val picked = data?.data
            if (resultCode == RESULT_OK && picked != null) {
                editPreviewNote?.text = "Loading picture…"
                Thread {
                    val icon = SiteStore.iconFromImage(this, picked)
                    runOnUiThread {
                        if (icon != null) editIcon = icon else snack("Couldn't use that picture")
                        updateEditPreview()
                    }
                }.start()
            }
        } else {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun handleBack() {
        val t = cur()
        val w = t?.liveWeb
        when {
            startupFailed -> finish()
            overlay.visibility == View.VISIBLE -> hideSheet()
            drawer != null -> closeDrawer()
            customView != null -> hideCustomView()
            urlBar.hasFocus() -> { urlBar.clearFocus(); hideKeyboard() }
            w != null && w.canGoBack() -> w.goBack()
            t != null && t.popup || t?.opener != null && tabs.size > 1 -> closeTab(current)
            isDefaultTvHome() -> openTvHome()
            else -> finish()
        }
    }

    // ---------------------------------------------------------------- window / edge-to-edge

    private fun isLight() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES

    @Suppress("DEPRECATION")
    private fun setupWindow() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        // Let the window draw behind the camera cut-out too, so full screen really is the whole screen
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        applyBarStyle(fullscreen = false)

        root.setOnApplyWindowInsetsListener { v, insets ->
            if (fullscreen && Build.VERSION.SDK_INT >= 30) {
                // Real full screen: the page covers everything, status bar and camera area included.
                // Only the keyboard pushes it up. Bars swiped in briefly float over the page.
                val i = insets.getInsets(WindowInsets.Type.ime())
                v.setPadding(0, 0, 0, i.bottom)
            } else if (fullscreen) {
                v.setPadding(0, 0, 0, 0)
            } else if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else {
                v.setPadding(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom
                )
            }
            insets
        }
    }

    /** Light/dark system bar icons, and hiding the bars for fullscreen video. */
    @Suppress("DEPRECATION")
    private fun applyBarStyle(fullscreen: Boolean) {
        val light = isLight() && !fullscreen
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            c.setSystemBarsAppearance(if (light) flags else 0, flags)
            if (fullscreen) {
                c.hide(WindowInsets.Type.systemBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                c.show(WindowInsets.Type.systemBars())
            }
        } else {
            var f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            if (light) f = f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            if (fullscreen) f = f or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            window.decorView.systemUiVisibility = f
        }
    }

    // ---------------------------------------------------------------- toolbar

    private fun setupBar() {
        // Top-left button: tap = back one page (or the start page if there is nothing to go back to),
        // hold for 1.5 s = straight to the start page. The arrow turns into a house when it fires.
        var homeFired = false
        val goHome = Runnable {
            homeFired = true
            backBtn.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            backBtn.setImageResource(R.drawable.ic_home)
            backBtn.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            cur()?.web?.loadUrl(HOME)
            handler.postDelayed({ backBtn.setImageResource(R.drawable.ic_back) }, 700)
        }
        backBtn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    homeFired = false
                    v.isPressed = true
                    // Slowly shrink while holding, so you can feel the hold counting
                    v.animate().scaleX(0.82f).scaleY(0.82f).setDuration(1500).start()
                    handler.postDelayed(goHome, 1500)
                }
                android.view.MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(goHome)
                    v.isPressed = false
                    if (!homeFired) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        val inside = e.x >= 0 && e.y >= 0 && e.x <= v.width && e.y <= v.height
                        if (inside) v.performClick()
                    }
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(goHome)
                    v.isPressed = false
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }
            }
            true
        }
        backBtn.setOnClickListener {
            val w = cur()?.web ?: return@setOnClickListener
            if (w.canGoBack()) w.goBack() else if (!isHome(cur())) w.loadUrl(HOME)
        }
        actionBtn.setOnClickListener {
            val w = cur()?.web ?: return@setOnClickListener
            when {
                urlBar.hasFocus() -> urlBar.setText("")
                loading -> w.stopLoading()
                else -> w.reload()
            }
        }
        findViewById<View>(R.id.btn_tabs).setOnClickListener { showTabs() }
        findViewById<View>(R.id.btn_menu).setOnClickListener { showMenu() }
        overlay.setOnClickListener { hideSheet() }
        // Backdrop clicks dismiss the panel; the backdrop must never take remote focus.
        overlay.setTag(R.id.tv_focus_prepared, true)
        overlay.isFocusable = false
        overlay.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS

        urlBar.showSoftInputOnFocus = false
        var editingAddress = false
        fun openAddressKeyboard() {
            urlBar.requestFocus()
            editingAddress = true
            getSystemService(InputMethodManager::class.java)?.showSoftInput(urlBar, InputMethodManager.SHOW_IMPLICIT)
        }
        urlBar.setOnClickListener { openAddressKeyboard() }
        urlBar.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_DPAD_CENTER || (key == KeyEvent.KEYCODE_ENTER && !editingAddress)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) openAddressKeyboard()
                true
            } else false
        }
        urlBar.setOnFocusChangeListener { _, focused ->
            editingAddress = false
            if (focused) {
                val u = cur()?.web?.url
                quietText(if (u == null || u == HOME) "" else u)
                urlBar.post { urlBar.selectAll() }
            } else {
                hideKeyboard()
                hideSuggestions()
            }
            updateUi()
        }
        urlBar.setOnEditorActionListener { _, id, ev ->
            val enter = ev != null && ev.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN
            if (id == EditorInfo.IME_ACTION_GO || enter) {
                navigate(completion ?: urlBar.text.toString()); true
            } else false
        }
        urlBar.addTextChangedListener(object : android.text.TextWatcher {
            private var before = 0
            override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) { before = s.length }
            override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable) {
                if (quiet || !urlBar.hasFocus()) return
                // Only complete while typing forward at the end, so backspace removes the completion
                val forward = s.length > before && urlBar.selectionEnd == s.length
                showSuggestions(s.toString(), forward)
            }
        })
    }

    // ---------------------------------------------------------------- address bar suggestions

    private lateinit var urlGhost: TextView
    private lateinit var suggestScroll: View
    private lateinit var suggestList: LinearLayout
    private var completion: String? = null
    private var quiet = false

    /** Sets the bar's text without treating it as typing. */
    private fun quietText(t: String) {
        quiet = true; urlBar.setText(t); quiet = false
        completion = null; urlGhost.visibility = View.INVISIBLE
    }

    private fun hideSuggestions() {
        completion = null
        urlGhost.visibility = View.INVISIBLE
        suggestScroll.visibility = View.GONE
        suggestList.removeAllViews()
    }

    /** Like Chrome: the rest of a visited address shown highlighted after the cursor, and a list of matches below. */
    private fun showSuggestions(text: String, complete: Boolean) {
        if (text.isBlank()) { hideSuggestions(); return }
        val s = history.suggest(text)
        completion = s.completion?.takeIf { complete && it.startsWith(text) && it.length > text.length }

        // highlighted completion, drawn behind the typed text
        val c = completion
        val avail = urlGhost.width - urlGhost.paddingStart - urlGhost.paddingEnd
        if (c != null && urlBar.paint.measureText(c) < avail) {
            val sp = android.text.SpannableString(c)
            sp.setSpan(android.text.style.ForegroundColorSpan(Color.TRANSPARENT), 0, text.length, 0)
            sp.setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.text)), text.length, c.length, 0)
            sp.setSpan(android.text.style.BackgroundColorSpan((getColor(R.color.accent) and 0xFFFFFF) or 0x40000000), text.length, c.length, 0)
            urlGhost.text = sp
            urlGhost.visibility = View.VISIBLE
        } else {
            completion = null
            urlGhost.visibility = View.INVISIBLE
        }

        suggestList.removeAllViews()
        val typed = text.trim()
        val looksLikeUrl = !typed.contains(' ') && (typed.contains('.') || typed.startsWith("localhost"))
        // first row: what was typed (or its completion)
        val first = completion ?: typed
        suggestList.addView(row(if (completion != null || looksLikeUrl) R.drawable.ic_globe else R.drawable.ic_search,
            first, if (completion != null || looksLikeUrl) "Open site" else "Search the web") { navigate(first) })
        s.items.filter { completion == null || displayAddr(it.url) != completion?.lowercase() }.forEach { e ->
            val fill = ImageButton(this).apply {
                setImageResource(R.drawable.ic_fill)
                background = ripple(null)
                contentDescription = "Edit this address"
                setOnClickListener {
                    val u = displayAddr(e.url)
                    quietText(u); urlBar.setSelection(u.length); showSuggestions(u, false)
                }
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }
            suggestList.addView(row(R.drawable.ic_history, e.title.ifBlank { displayAddr(e.url) }, displayAddr(e.url), trailing = fill) {
                navigate(e.url)
            })
        }
        suggestScroll.visibility = View.VISIBLE
    }

    /** "https://www.example.com/a/" → "example.com/a" */
    private fun displayAddr(url: String) =
        url.removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')

    private fun updateUi() {
        val t = cur() ?: return
        val w = t.liveWeb ?: return
        tabCount.text = if (tabs.size > 99) ":)" else tabs.size.toString()

        val url = t.pending ?: w.url
        if (!urlBar.hasFocus()) urlBar.setText(displayUrl(url))
        // lock: encrypted · red shield: unencrypted http page the person chose to open · magnifier: start page
        val insecure = url?.startsWith("http://") == true
        secureIcon.setImageResource(when {
            url?.startsWith("https://") == true -> R.drawable.ic_lock
            insecure -> R.drawable.ic_shield
            else -> R.drawable.ic_search
        })
        secureIcon.imageTintList = if (insecure) ColorStateList.valueOf(0xFFD14B3C.toInt()) else null
        secureIcon.contentDescription = if (insecure) "Not secure" else null
        actionBtn.setImageResource(if (urlBar.hasFocus() || loading) R.drawable.ic_close else R.drawable.ic_reload)
        applyChrome()
    }

    private fun displayUrl(url: String?): String {
        if (url == null || url == HOME) return ""
        val host = Uri.parse(url).host ?: return url
        return host.removePrefix("www.")
    }

    private fun navigate(input: String, target: WebView? = cur()?.web) {
        val q = input.trim()
        if (q.isEmpty() || target == null) return
        val url = toUrl(q)
        val tab = tabs.firstOrNull { it.liveWeb === target }
        if (url.startsWith("https://") && !q.lowercase().startsWith("https://") && !isSearch(url)) {
            val http = "http://" + url.removePrefix("https://")
            if (TvPreferences.allows(this, http)) {
                tab?.httpsTry = null; target.loadUrl(http); urlBar.clearFocus(); hideKeyboard(); return
            }
            // a bare address goes over https; if the site has no https, warn before trying http
            tab?.httpsTry = "http://" + url.removePrefix("https://")
            target.loadUrl(url)
        } else {
            secureLoad(tab, target, url)
        }
        urlBar.clearFocus()
        hideKeyboard()
    }

    /**
     * HTTPS-Only mode: an http:// address is loaded as https:// first. The unencrypted http:// page is
     * only opened after the person agrees on the warning (or for the phone itself, localhost).
     */
    private fun secureLoad(tab: Tab?, w: WebView, url: String) {
        val u = Uri.parse(url)
        if (u.scheme.equals("http", true) && !Net.insecureAllowed(u.host) && !TvPreferences.allows(this, url)) {
            tab?.httpsTry = url
            w.loadUrl(Net.upgrade(url))
        } else {
            tab?.httpsTry = null
            w.loadUrl(url)
        }
    }

    /** The https:// version didn't work: explain the risk, and open http:// only if the person chooses to. */
    private fun insecureWarning(tab: Tab, httpUrl: String) {
        val host = Uri.parse(httpUrl).host ?: return
        if (tab !== cur()) return
        clearPageNotice()
        if (TvPreferences.allows(this, httpUrl)) { tab.httpsTry = null; tab.web.loadUrl(httpUrl); return }
        showSheet { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(6), dp(14), dp(10))
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_shield)
                    imageTintList = ColorStateList.valueOf(0xFFD14B3C.toInt())
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
                addView(label("Not secure: $host", 17f, R.color.text, bold = true))
            })
            c.addView(label(
                "This site has no encrypted (https) version. If you continue, anything you see or send on it " +
                    "— including passwords and card numbers — can be read or changed by others on the network.",
                14f, R.color.text2).apply { maxLines = 6; setPadding(dp(14), 0, dp(14), dp(6)) })
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(dp(8), dp(10), dp(8), dp(4))
                addView(pillButton("Continue to site", filled = false) {
                    hideSheet()
                    Net.allowInsecure(host)
                    tab.web.loadUrl(httpUrl)
                })
                addView(pillButton("Go back", filled = true) {
                    hideSheet()
                    if (tab.web.canGoBack()) tab.web.goBack() else tab.web.loadUrl(HOME)
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
            })
        }
    }

    private fun isSearch(url: String) = engines.any { url.startsWith(it.second) }

    private fun toUrl(q: String): String {
        val lower = q.lowercase()
        if (listOf("http://", "https://", "about:", "data:", "javascript:").any { lower.startsWith(it) }) return q
        if (!q.contains(' ')) {
            if (lower.startsWith("localhost") || lower.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$"))) return "http://$q"
            if (q.contains('.') && Patterns.WEB_URL.matcher(q).matches()) return "https://$q"
        }
        return engines[engineIndex()].second + URLEncoder.encode(q, "UTF-8")
    }

    private fun engineIndex() = prefs.getInt("engine", 0).coerceIn(0, engines.lastIndex)

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(urlBar.windowToken, 0)
    }

    private fun focusUrlBar() {
        if (cinema() && !prefs.getBoolean("cinema_home_toolbar", false) && isHome(cur())) {
            cur()?.liveWeb?.requestFocus()
            return
        }
        urlBar.post {
            urlBar.requestFocus()
            // New tab selects the field; remote OK opens the keyboard.
        }
    }

    // ---------------------------------------------------------------- tabs

    private fun cur(): Tab? = tabs.getOrNull(current)

    private fun addTab(url: String?, select: Boolean = true, popup: Boolean = false, opener: Tab? = null): Tab {
        val tab = Tab(this, ::configure)
        tab.popup = popup
        tab.opener = opener
        tab.pending = url
        tabs.add(tab)
        if (select) {

            switchTo(tabs.lastIndex)
        } else {
            tab.pending = url
        }
        return tab
    }

    private fun switchTo(i: Int) {
        current = i
        val t = tabs[i]
        val needsLoad = t.liveWeb == null || t.pending != null || t.savedState != null
        hideVideoPopup()
        if (!t.videoHidden && t.videos.isNotEmpty()) root.post { onVideoFound(t) }
        webHolder.removeAllViews()
        clearPageNotice()
        webHolder.addView(t.web, FrameLayout.LayoutParams(MATCH, MATCH))
        tabs.forEach { if (it === t) it.liveWeb?.onResume() else it.liveWeb?.onPause() }
        t.savedState?.let { state ->
            t.savedState = null
            if (t.web.restoreState(state) == null) t.pending = t.savedUrl ?: HOME
        }
        t.pending?.let { t.pending = null; secureLoad(t, t.web, it) }
        loading = needsLoad || t.web.progress in 1..99
        if (needsLoad) {
            handler.postDelayed(pageTimeout, 20000)
        }
        progress.visibility = View.GONE
        urlBar.clearFocus()
        updateUi()
        t.liveWeb?.requestFocus()
        restoreHomeSelection()
        if (pointerMode) drawPointer()
    }

    private fun closeTab(i: Int) {
        if (i !in tabs.indices) return
        val t = tabs.removeAt(i)
        t.liveWeb?.let { webHolder.removeView(it) }
        t.release(false)
        tabs.forEach { if (it.opener === t) it.opener = null }
        if (tabs.isEmpty()) {
            addTab(HOME); return
        }
        val openerIndex = t.opener?.let { tabs.indexOf(it) } ?: -1
        val next = when {
            i == current && openerIndex >= 0 -> openerIndex
            i < current -> current - 1
            i == current -> minOf(i, tabs.lastIndex)
            else -> current
        }
        switchTo(next)
    }

    /** Closes a tab a page opened, when it turns out to lead to an ad site. */
    private fun closePopup(tab: Tab, message: String? = "Pop-up ad blocked") {
        root.post {
            val i = tabs.indexOf(tab)
            if (i >= 0) closeTab(i)
            message?.let { snack(it) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun configure(tab: Tab) {
        val w = tab.web
        w.setBackgroundColor(getColor(R.color.bg))
        if (prefs.getBoolean("tv_software", false)) w.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        w.isFocusable = true
        w.isFocusableInTouchMode = true
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)          // target=_blank and window.open open new tabs...
            javaScriptCanOpenWindowsAutomatically = false // ...but only after a tap, so ad pop-ups are stopped
            mediaPlaybackRequiresUserGesture = true
            allowFileAccess = false // home.html in assets still loads
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW // https pages never load http parts
            if (Build.VERSION.SDK_INT >= 26) runCatching { safeBrowsingEnabled = true } // Google Safe Browsing: phishing and malware pages are blocked
            setGeolocationEnabled(true) // only the start page is ever given location (see onGeolocationPermissionsShowPrompt)
        }
        if (defaultUa.isEmpty()) defaultUa = w.settings.userAgentString
        if (desktop) w.settings.userAgentString = desktopUa()
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, false)
        w.webViewClient = Client(tab)
        w.webChromeClient = Chrome(tab)
        w.addJavascriptInterface(BlobBridge(), "LiteDl")
        w.addJavascriptInterface(VideoBridge(tab), "LiteVideo")
        w.setDownloadListener { url, ua, cd, mime, length -> onDownload(tab, url, ua, cd, mime, length) }
    }

    private fun desktopUa() =
        defaultUa.replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64)").replace(" Mobile", "")

    // ---------------------------------------------------------------- WebView callbacks

    private inner class Client(val tab: Tab) : WebViewClient() {

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            CinemaWallpaper.response(applicationContext, request.url.toString())?.let { return it }
            noteVideo(tab, request.url)
            if (!adblock || request.isForMainFrame) return null
            val url = request.url
            val host = url.host ?: return null
            val block = AdBlocker.isBlocked(host) || AdBlocker.isAdFile(url) ||
                (AdBlocker.isAdPath(url) && tab.pageHost.isNotEmpty() && !AdBlocker.sameSite(host, tab.pageHost))
            if (!block) return null
            tab.blocked.incrementAndGet()
            return AdBlocker.empty()
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            return when (uri.scheme?.lowercase()) {
                "http", "https" -> {
                    if (adblock && request.isForMainFrame && AdBlocker.isBlocked(uri.host.orEmpty())) {
                        when {
                            tab.popup -> { closePopup(tab); return true }
                            !request.hasGesture() -> { snack("Blocked a redirect to an ad site"); return true }
                        }
                    }
                    // HTTPS-Only: links and redirects to http:// go to the https:// version first
                    if (request.isForMainFrame && uri.scheme.equals("http", true) && !Net.insecureAllowed(uri.host) && !TvPreferences.allows(this@MainActivity, uri.toString())) {
                        secureLoad(tab, view, uri.toString())
                        return true
                    }
                    // A tapped link straight to a video/audio file: offer download / VLC / MX / built-in player.
                    val file = uri.lastPathSegment.orEmpty()
                    if (request.isForMainFrame && request.hasGesture() && MediaApps.kind(file, null) != null) {
                        val name = URLUtil.guessFileName(uri.toString(), null, null)
                        val referer = view.url?.takeIf { it.startsWith("http") }
                        askDownload(tab, uri.toString(), view.settings.userAgentString, null, -1, name, referer)
                        return true
                    }
                    false
                }
                "about", "data", "blob", "javascript", "file" -> false
                "lite" -> {
                    if (!request.isForMainFrame || view.url != HOME || tab !== cur() || tab.liveWeb !== view) return true
                    // Buttons on the start page
                    when (uri.host) {
                        "search" -> navigate(uri.getQueryParameter("q").orEmpty(), view)
                        "back" -> if (view.canGoBack()) view.goBack()
                        "forward" -> if (view.canGoForward()) view.goForward()
                        "newtab" -> addTab(HOME)
                        "tabs" -> showTabs()
                        "menu" -> showMenu()
                        "home-options" -> uri.getQueryParameter("u")?.let { showSiteOptions(it) }
                        // Phone apps row: only the start page itself may open apps, and only on a tap
                        "app-open" -> if (request.hasGesture()) uri.getQueryParameter("k")?.let { key ->
                            if (AppLauncher.find(this@MainActivity, key) != null) openApp(key)
                        }
                        "dict" -> if (view.url == HOME) uri.getQueryParameter("q")?.takeIf { it.isNotBlank() }?.let { q ->
                            // Dictionary mode on the start page: look the word up and hand the answer back
                            Thread {
                                val json = Dictionary.lookup(q)
                                runOnUiThread { if (view.url == HOME) view.evaluateJavascript("window.dictResult&&dictResult($json)", null) }
                            }.start()
                        }
                        "suggest" -> if (view.url == HOME) {
                            // Start page search box: matches from history, and the address to complete to
                            val q = uri.getQueryParameter("q").orEmpty()
                            val s = history.suggest(q)
                            val arr = org.json.JSONArray()
                            s.items.forEach { arr.put(org.json.JSONObject().put("u", it.url).put("t", it.title).put("d", displayAddr(it.url))) }
                            val o = org.json.JSONObject().put("q", q).put("items", arr)
                            if (uri.getQueryParameter("c") == "1") s.completion?.let { o.put("c", it) }
                            view.evaluateJavascript("window.suggestResult&&suggestResult($o)", null)
                        }
                        "apps-drawer" -> if (view.url == HOME) showAppDrawer()
                        "apps-pick" -> if (view.url == HOME) showAppDrawer(pick = true)
                        "apps-order" -> if (view.url == HOME) uri.getQueryParameter("o")?.let { o ->
                            // Drag-and-drop in the apps row: keep the same apps, in the new order
                            val arr = runCatching { org.json.JSONArray(o) }.getOrNull() ?: return@let
                            val current = AppLauncher.favorites(this@MainActivity)
                            val moved = (0 until arr.length()).map { arr.optString(it) }.filter { it in current }.distinct()
                            AppLauncher.setFavorites(this@MainActivity, moved + current.filter { it !in moved })
                            loadHomeApps()
                        }
                        "home-order" -> uri.getQueryParameter("o")?.let { o ->
                            // Drag-and-drop on the start page: save the new order
                            val urls = runCatching { org.json.JSONArray(o) }.getOrNull() ?: return@let
                            val ordered = (0 until urls.length()).mapNotNull { homeSites.find(urls.optString(it)) }
                            val rest = homeSites.items.filter { it !in ordered }
                            homeSites.items.clear()
                            homeSites.items += ordered.distinct() + rest
                            homeSites.save()
                            refreshHomePages()
                        }
                        "home-remove" -> uri.getQueryParameter("u")?.let { u ->
                            // Long-press on a start page site
                            val i = homeSites.indexOf(u)
                            val removed = homeSites.remove(u) ?: return@let
                            refreshHomePages()
                            snack("Removed ${removed.title}", "Undo") { homeSites.restore(removed, i); refreshHomePages() }
                        }
                    }
                    true
                }
                "magnet" -> {
                    // Torrent link: download it here instead of handing it to another app
                    if (request.hasGesture() || tab === cur()) askTorrent(uri.toString())
                    true
                }
                else -> {
                    // Other apps (intent://, market://, tel: ...) open only after a tap, like in Chrome.
                    // Otherwise sites could throw you into the Play Store or an app on their own.
                    val link = uri.toString()
                    if (request.hasGesture()) openExternal(view, link)
                    else if (tab === cur()) snack("This site wants to open another app", "Open") { openExternal(view, link) }
                    true
                }
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            val host = url?.let { Uri.parse(it).host }.orEmpty()
            if (adblock && tab.popup && host.isNotEmpty() && AdBlocker.isBlocked(host)) {
                view.stopLoading(); closePopup(tab); return
            }
            if (url != null && tab.httpsTry != null &&
                (Uri.parse(url).scheme != "https" || host != Uri.parse(tab.httpsTry).host)) tab.httpsTry = null
            tab.pageHost = host
            tab.blocked.set(0)
            tab.loadFailed = false
            tab.savedUrl = url
            if (tab === cur()) {
                clearPageNotice()
                handler.postDelayed(pageTimeout, 20000)
            }
            tab.favicon = null
            // a new page: forget its videos and the "hide" choice
            tab.videos.clear(); tab.videoHidden = false; tab.videoTitle = ""
            if (tab === cur()) hideVideoPopup()
            tab.touchIconUrl = null
            if (tab === cur()) {
                loading = true; updateUi()
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (tab === cur()) clearPageNotice()
            injectBlockers(view, url)
            if (url == HOME) sendHomeState(view)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (url == HOME && tab === cur()) restoreHomeSelection()
            if (tab === cur() && !tab.loadFailed) clearPageNotice()
            tab.savedUrl = url
            tab.savedTitle = view.title
            if (url == HOME) sendHomeState(view)
            // the https:// version worked: no HTTPS-Only warning needed for this address any more
            if (!tab.loadFailed && url?.startsWith("https://") == true &&
                tab.httpsTry?.let { Uri.parse(it).host } == Uri.parse(url).host
            ) tab.httpsTry = null
            if (url?.startsWith("http") == true) {
                tab.popup = false
                if (!tab.loadFailed) history.add(url, view.title?.takeIf { it != url })
            }
            injectBlockers(view, url)
            if (tab === cur()) {
                loading = false
                progress.visibility = View.GONE
                updateUi()
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (tab === cur()) updateUi()
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            if (tab.liveWeb === view) {
                (view.parent as? ViewGroup)?.removeView(view)
                tab.liveWeb = null
                tab.savedState = null
                tab.pending = tab.savedUrl ?: HOME
                view.destroy()
                if (tab === cur()) showPageNotice("The page renderer stopped, possibly because memory was low. Choose Retry to reopen this tab.")
            }
            return true
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            if (tab === cur()) {
                loading = false
                progress.visibility = View.GONE
                showPageNotice("Page could not load (${error.errorCode}): ${error.description}\n${request.url}")
            }
            tab.loadFailed = true // don't put error pages in history
            if (error.description?.contains("LOCAL_NETWORK_PERMISSION") == true) {
                askLocalNetwork(view); return
            }
            val failed = request.url
            // An https:// page that fails the secure handshake or refuses the connection is often an
            // http-only site (local / BDIX servers): offer its http:// version behind the HTTPS-Only warning.
            if (tab.httpsTry == null && failed.scheme == "https" &&
                (error.errorCode == ERROR_FAILED_SSL_HANDSHAKE || error.errorCode == ERROR_CONNECT)
            ) {
                view.stopLoading()
                insecureWarning(tab, "http://" + failed.toString().removePrefix("https://"))
                return
            }
            val tried = tab.httpsTry ?: return
            // HTTPS-Only: the https:// version of an http:// address didn't load. Warn before any http.
            if (failed.scheme == "https" && failed.host == Uri.parse(tried).host) {
                tab.httpsTry = null
                if (error.errorCode == ERROR_HOST_LOOKUP) return // the site doesn't exist at all
                view.stopLoading()
                insecureWarning(tab, tried)
            }
        }

        /**
         * Certificate problems (expired, self-signed, wrong name, interception). Never ignored: the page
         * is always refused. If it was only the https:// try of an http:// address, the HTTPS-Only warning
         * explains the choice instead.
         */
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            val host = Uri.parse(error.url).host ?: error.url
            val tried = tab.httpsTry
            if (tried != null && Uri.parse(tried).host == host) {
                tab.httpsTry = null
                insecureWarning(tab, tried); return
            }
            if (tab !== cur()) return
            val reason = when (error.primaryError) {
                SslError.SSL_EXPIRED -> "Its security certificate has expired."
                SslError.SSL_IDMISMATCH -> "Its security certificate is for a different site."
                SslError.SSL_UNTRUSTED -> "Its security certificate isn't trusted. It may be self-signed, or someone may be intercepting the connection."
                SslError.SSL_NOTYETVALID -> "Its security certificate isn't valid yet."
                SslError.SSL_DATE_INVALID -> "Its security certificate has an invalid date."
                else -> "Its security certificate has a problem."
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Can't open $host securely")
                .setMessage("$reason\n\nLite Browser never ignores certificate errors, so this page was blocked to protect your passwords and data.")
                .setPositiveButton("OK", null)
                .show()
        }

        /** Google Safe Browsing found a phishing or malware page: it's blocked, with no way past it. */
        @android.annotation.TargetApi(27) override fun onSafeBrowsingHit(view: WebView, request: WebResourceRequest, threatType: Int, callback: SafeBrowsingResponse) {
            callback.backToSafety(false) // false: don't send an extra report to Google
            if (!request.isForMainFrame || tab !== cur()) return
            val what = when (threatType) {
                WebViewClient.SAFE_BROWSING_THREAT_PHISHING -> "a phishing site, made to steal passwords or payment details"
                WebViewClient.SAFE_BROWSING_THREAT_MALWARE -> "known to spread malware"
                WebViewClient.SAFE_BROWSING_THREAT_UNWANTED_SOFTWARE -> "known to push harmful or unwanted software"
                WebViewClient.SAFE_BROWSING_THREAT_BILLING -> "known to trick people into paying"
                else -> "known to be dangerous"
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Dangerous site blocked")
                .setMessage("${request.url.host} is $what, according to Google Safe Browsing. Lite Browser blocked it to keep you safe.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    // ---------------------------------------------------------------- local network permission (Android 17+)

    private var localNetPending: WebView? = null
    private var geoPending: ((Boolean) -> Unit)? = null

    private fun askLocalNetwork(view: WebView) {
        val perm = "android.permission.ACCESS_LOCAL_NETWORK"
        if (Build.VERSION.SDK_INT < 37 || checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return
        if (localNetPending != null) return
        localNetPending = view
        requestPermissions(arrayOf(perm), 2)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3) {
            geoPending?.invoke(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            geoPending = null
            return
        }
        if (requestCode != 2) return
        val view = localNetPending
        localNetPending = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            view?.reload()
        } else {
            snack("Local network access is needed to open this site", "Settings") {
                startActivity(
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            }
        }
    }

    private fun injectBlockers(view: WebView, url: String?) {
        if (url != null && url.startsWith("http")) view.evaluateJavascript(VIDEO_JS, null)
        if (!adblock || url == null || !url.startsWith("http")) return
        view.evaluateJavascript(AdBlocker.COSMETIC_JS, null)
        val host = Uri.parse(url).host.orEmpty()
        if (host == "youtube.com" || host.endsWith(".youtube.com")) view.evaluateJavascript(AdBlocker.YOUTUBE_JS, null)
    }

    private inner class Chrome(val tab: Tab) : WebChromeClient() {

        override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
            tab.favicon = icon
        }

        override fun onReceivedTouchIconUrl(view: WebView, url: String?, precomposed: Boolean) {
            if (url != null && (tab.touchIconUrl == null || precomposed)) tab.touchIconUrl = url
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            val url = view.url ?: return
            if (url.startsWith("http") && !title.isNullOrBlank()) history.updateTitle(url, title)
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (tab !== cur()) return
            progress.setProgress(newProgress, true)
            progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
        }

        /** "Use my location" on the start page's weather. Other sites aren't given location. */
        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) {
            if (origin == null || Uri.parse(origin).scheme != "file" || tab !== cur() || tab.liveWeb?.url != HOME) {
                callback.invoke(origin, false, false); return
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                callback.invoke(origin, true, false)
            } else {
                geoPending = { granted -> callback.invoke(origin, granted, false) }
                requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), 3)
            }
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (adblock && !isUserGesture) {
                snack("Pop-up blocked"); return false
            }
            val t = addTab(null, popup = true, opener = tab)
            (resultMsg.obj as WebView.WebViewTransport).webView = t.web
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            val i = tabs.indexOfFirst { it.liveWeb === window }
            if (i >= 0) closeTab(i)
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) {
                callback.onCustomViewHidden(); return
            }
            customView = view
            customCallback = callback
            view.setBackgroundColor(Color.BLACK)
            (window.decorView as FrameLayout).addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
            applyBarStyle(fullscreen = true)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        override fun onHideCustomView() = hideCustomView()

        override fun onShowFileChooser(
            webView: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
        ): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = callback
            return try {
                @Suppress("DEPRECATION")
                startActivityForResult(params.createIntent(), REQ_FILE)
                true
            } catch (e: ActivityNotFoundException) {
                fileCallback = null
                false
            }
        }
    }

    private fun hideCustomView() {
        val v = customView ?: return
        (window.decorView as FrameLayout).removeView(v)
        customView = null
        customCallback?.onCustomViewHidden()
        customCallback = null
        applyBarStyle(fullscreen = fullscreen) // stay full screen if the page was full screen
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    /** tel:, mailto:, intent://, market:// and other app links. */
    private fun openExternal(view: WebView, url: String) {
        try {
            val parsed = if (url.startsWith("intent:", true)) Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            else Intent(Intent.ACTION_VIEW, Uri.parse(url))
            val destination = requireNotNull(parsed.data)
            require(destination.scheme?.lowercase() !in setOf(null, "file", "content", "javascript", "data", "lite", "intent"))
            val intent = Intent(Intent.ACTION_VIEW, destination).addCategory(Intent.CATEGORY_BROWSABLE)
            parsed.`package`?.let { intent.setPackage(it) }
            startActivity(intent)
        } catch (e: Exception) {
            val fallback = runCatching {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME).getStringExtra("browser_fallback_url")
            }.getOrNull()
            if (fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://"))) {
                secureLoad(tabs.firstOrNull { it.liveWeb === view }, view, fallback)
            } else {
                snack("No app can open this link")
            }
        }
    }

    private fun intentUrl(i: Intent?): String? = when (i?.action) {
        Intent.ACTION_VIEW -> i.dataString?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        Intent.ACTION_WEB_SEARCH -> i.getStringExtra(SearchManager.QUERY)?.takeIf { it.isNotBlank() }?.let {
            engines[engineIndex()].second + URLEncoder.encode(it, "UTF-8")
        }
        else -> null
    }

    private fun share(w: WebView) {
        val url = w.url ?: return
        if (url == HOME) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            putExtra(Intent.EXTRA_SUBJECT, w.title)
        }
        startActivity(Intent.createChooser(send, null))
    }

    // ---------------------------------------------------------------- downloads

    private fun fmt(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

    /** Called when a page starts a download: ask first, showing the file name and size. */
    private fun onDownload(tab: Tab, url: String, ua: String, cd: String?, mime: String?, length: Long) {
        // The navigation that led to the file stops here: clear the loading state and the address bar.
        if (tab === cur()) {
            loading = false
            progress.visibility = View.GONE
            root.postDelayed({ updateUi() }, 300)
        }
        val scheme = url.substringBefore(':').lowercase()
        val referer = tab.web.url?.takeIf { it.startsWith("http") }
        if (scheme !in setOf("http", "https", "blob", "data")) {
            snack("This download type isn't supported"); return
        }
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
            snack("Allow storage access, then tap the download again"); return
        }
        val guessed = fallbackName(url, cd, mime)
        // A link with target=_blank opens an empty tab just for the file: close it again.
        if (tab.popup && scheme.startsWith("http")) {
            closePopup(tab, null)
            askDownload(tab, url, ua, mime, length, guessed, referer)
            return
        }
        // Use the name the page gave the link (<a download="report.csv">) when there is one.
        val q = JSONObject.quote(url)
        tab.web.evaluateJavascript(
            "(function(){var a=Array.prototype.find.call(document.querySelectorAll('a[download]')," +
                "function(e){return e.href===$q});return a?a.download:''})()"
        ) { res ->
            val fromPage = runCatching { JSONObject("{\"v\":$res}").optString("v") }.getOrDefault("")
                .takeIf { res != null && res != "null" }.orEmpty()
                .replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().take(120)
            askDownload(tab, url, ua, mime, length, fromPage.ifBlank { guessed }, referer)
        }
    }

    private fun fallbackName(url: String, cd: String?, mime: String?): String {
        if (url.startsWith("http") || cd?.contains("filename", ignoreCase = true) == true) {
            return URLUtil.guessFileName(url, cd, mime)
        }
        val type = mime?.takeIf { it.isNotBlank() } ?: if (url.startsWith("data:")) dataUrlMime(url) else ""
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
        return if (ext != null) "download.$ext" else "download"
    }

    private fun askDownload(tab: Tab, url: String, ua: String, mime: String?, length: Long, name: String, referer: String?) {
        val scheme = url.substringBefore(':').lowercase()
        val details = listOfNotNull(
            if (length > 0) fmt(length) else null,
            if (scheme.startsWith("http")) displayUrl(url) else "From this page",
        ).joinToString(" · ")

        if (scheme.startsWith("http") && (name.endsWith(".torrent", true) || mime == "application/x-bittorrent")) {
            askTorrentFile(url, ua, referer, name, details); return
        }

        val kind = MediaApps.kind(name, mime)
        if (kind != null && scheme.startsWith("http")) {
            showMediaOptions(tab, url, ua, mime, name, referer, kind, details); return
        }

        showSheet { c ->
            c.addView(label("Download file?", 17f, R.color.text, bold = true).apply {
                setPadding(dp(14), dp(6), dp(14), dp(8))
            })
            c.addView(row(R.drawable.ic_file, name, details) {})
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(4))
                addView(pillButton("Cancel", filled = false) { hideSheet() })
                addView(pillButton("Download", filled = true) {
                    hideSheet()
                    startDownload(tab, url, ua, mime, name, referer)
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
            })
        }
    }

    /** Video or audio link: download it, stream it in VLC / MX Player / the built-in player, or copy the link. */
    private fun showMediaOptions(
        tab: Tab, url: String, ua: String, mime: String?, name: String, referer: String?, kind: String, details: String,
    ) {
        val type = MediaApps.mimeFor(name, mime, kind)
        val cookie = CookieManager.getInstance().getCookie(url)
        val uri = Uri.parse(url)
        val hasVlc = MediaApps.installed(this, MediaApps.VLC)
        val mxPkg = MediaApps.mxPackage(this)
        val hasMx = MediaApps.installed(this, mxPkg)

        fun external(pkg: String, app: String, installed: Boolean) {
            hideSheet()
            if (!installed || !MediaApps.play(this, pkg, uri, type, name, ua, cookie, referer)) {
                snack("$app isn't installed", "Get it") { MediaApps.openStore(this, pkg) }
            }
        }

        showSheet { c ->
            c.addView(label(if (kind == "video") "Video file" else "Audio file", 17f, R.color.text, bold = true).apply {
                setPadding(dp(14), dp(6), dp(14), dp(4))
            })
            c.addView(label(listOf(name, details).filter { it.isNotBlank() }.joinToString("  ·  "), 13f, R.color.text2).apply {
                setPadding(dp(14), 0, dp(14), dp(8))
            })
            c.addView(divider())
            c.addView(row(R.drawable.ic_download, "Download now", "Save to your Downloads folder") {
                hideSheet(); startDownload(tab, url, ua, mime, name, referer)
            })
            c.addView(row(R.drawable.ic_play, "Play in VLC", if (hasVlc) "Stream without downloading" else "Not installed · tap to get it") {
                external(MediaApps.VLC, "VLC", hasVlc)
            })
            c.addView(row(R.drawable.ic_play, "Play in MX Player", if (hasMx) "Stream without downloading" else "Not installed · tap to get it") {
                external(mxPkg, "MX Player", hasMx)
            })
            c.addView(row(R.drawable.ic_play, "Play in browser player", "Built-in · no extra app needed", active = true) {
                hideSheet()
                startActivity(
                    Intent(this, PlayerActivity::class.java)
                        .setData(uri)
                        .putExtra(PlayerActivity.EXTRA_TITLE, name)
                        .putExtra(PlayerActivity.EXTRA_MIME, type)
                        .putExtra(PlayerActivity.EXTRA_UA, ua)
                        .putExtra(PlayerActivity.EXTRA_COOKIE, cookie)
                        .putExtra(PlayerActivity.EXTRA_REFERER, referer)
                )
            })
            c.addView(row(R.drawable.ic_link, "Copy download link") {
                hideSheet()
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("Download link", url))
                snack("Link copied")
            })
        }
    }

    private fun startDownload(tab: Tab, url: String, ua: String, mime: String?, name: String, referer: String?) {
        when {
            url.startsWith("http") -> confirmHttpDownload(url) { allowHttp ->
                val item = downloader.enqueue(url, ua, CookieManager.getInstance().getCookie(url), referer, name, mime, allowHttp)
                snack("Downloading ${item.name}", "View") { showDownloads() }
                askNotifications()
                if (browserReady) startTicker()
            }
            url.startsWith("data:") -> {
                snack("Saving $name…")
                Thread {
                    val bytes = decodeDataUrl(url)
                    if (bytes == null) runOnUiThread { snack("Couldn't save this file") }
                    else downloader.saveBytes(bytes, name, mime ?: dataUrlMime(url)) { onLocalSaved(it) }
                }.start()
            }
            url.startsWith("blob:") -> {
                // The file only exists inside the page, so ask the page to hand it over.
                val token = UUID.randomUUID().toString()
                pendingBlob = PendingBlob(token, name, mime.orEmpty())
                val q = JSONObject.quote(url)
                val tk = JSONObject.quote(token)
                tab.web.evaluateJavascript(
                    "(function(){var x=new XMLHttpRequest();x.open('GET',$q,true);x.responseType='blob';" +
                        "x.onload=function(){var r=new FileReader();r.onloadend=function(){LiteDl.save($tk,r.result)};" +
                        "r.readAsDataURL(x.response)};x.onerror=function(){LiteDl.fail($tk)};x.send();})();", null
                )
                snack("Saving $name…")
            }
        }
    }

    /**
     * HTTPS-Only for downloads: an http:// file is always tried over https first. Before a download that
     * might travel unencrypted, warn and let the person decide (sites already allowed this session pass).
     */
    private fun confirmHttpDownload(url: String, go: (allowHttp: Boolean) -> Unit) {
        val host = Uri.parse(url).host
        if (!url.startsWith("http:", true) || Net.insecureAllowed(host)) { go(url.startsWith("http:", true)); return }
        showSheet { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(6), dp(14), dp(10))
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_shield)
                    imageTintList = ColorStateList.valueOf(0xFFD14B3C.toInt())
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
                addView(label("Unencrypted download", 17f, R.color.text, bold = true))
            })
            c.addView(label(
                "This link uses http. Lite Browser will try a secure (https) connection first. If $host has none, " +
                    "the file comes unencrypted, and someone on the network could swap it for a harmful one.",
                14f, R.color.text2).apply { maxLines = 6; setPadding(dp(14), 0, dp(14), dp(6)) })
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(dp(8), dp(10), dp(8), dp(4))
                addView(pillButton("Secure only", filled = false) { hideSheet(); go(false) })
                addView(pillButton("Download anyway", filled = true) { hideSheet(); go(true) },
                    LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
            })
        }
    }

    private fun onLocalSaved(item: DlItem?) {
        if (item == null) {
            snack("Couldn't save this file"); return
        }
        snack("${item.name} downloaded", "Open") { openDownload(item) }
        if (downloadsOpen) showDownloads(animate = false)
    }

    private fun dataUrlMime(url: String) =
        url.substringAfter("data:").substringBefore(',').substringBefore(';').ifBlank { "application/octet-stream" }

    private fun decodeDataUrl(url: String): ByteArray? = runCatching {
        val comma = url.indexOf(',')
        val header = url.substring(0, comma)
        val payload = url.substring(comma + 1)
        if (header.endsWith(";base64")) Base64.decode(payload, Base64.DEFAULT)
        else URLDecoder.decode(payload, "UTF-8").toByteArray()
    }.getOrNull()

    /** Receives files from blob: links. Only accepts the one transfer the app just asked for. */
    private inner class BlobBridge {
        @JavascriptInterface
        fun save(token: String, dataUrl: String) {
            val p = pendingBlob ?: return
            if (p.token != token) return
            pendingBlob = null
            val bytes = decodeDataUrl(dataUrl)
            if (bytes == null) {
                runOnUiThread { snack("Couldn't save this file") }; return
            }
            downloader.saveBytes(bytes, p.name, p.mime.ifBlank { dataUrlMime(dataUrl) }) { onLocalSaved(it) }
        }

        @JavascriptInterface
        fun fail(token: String) {
            if (pendingBlob?.token != token) return
            pendingBlob = null
            runOnUiThread { snack("Couldn't save this file") }
        }
    }

    // ---------------------------------------------------------------- video download popup

    private var videoPop: LinearLayout? = null
    private var videoPopSub: TextView? = null
    private val videoExts = setOf("mp4", "webm", "m4v", "mov", "mkv", "3gp", "m3u8")

    /** YouTube doesn't allow downloading and protects its streams, so it's left out on purpose. */
    private fun isYouTube(host: String) = host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be" ||
        host.endsWith("googlevideo.com") || host.endsWith(".ytimg.com") || host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")

    /**
     * Every request a page makes passes here (background thread). Video files (.mp4, .webm, …) and
     * HLS streams (.m3u8) are remembered for the popup.
     */
    private fun noteVideo(tab: Tab, uri: Uri) {
        runCatching {
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return
            val host = uri.host?.lowercase() ?: return
            if (isYouTube(host) || isYouTube(tab.pageHost)) return
            val path = uri.path?.lowercase() ?: return
            var ext = path.substringAfterLast('.', "")
            if (ext !in videoExts) {
                if (uri.getQueryParameter("mime")?.startsWith("video/") == true) ext = "mp4" else return
            }
            // players that fetch byte ranges in the address (bytestart=…) → ask for the whole file instead
            val b = uri.buildUpon().clearQuery()
            uri.queryParameterNames.filter { it.lowercase() !in setOf("bytestart", "byteend", "range") }.forEach { k ->
                uri.getQueryParameters(k).forEach { v -> b.appendQueryParameter(k, v) }
            }
            val clean = b.build().toString()
            val hls = ext == "m3u8"
            if (tab.videos.containsKey(clean)) return
            // a stream's master playlist lists every quality; its per-quality playlists aren't needed
            if (hls && tab.videos.values.any { it.hls }) return
            tab.videos[clean] = VideoHit(clean, hls, ext)
            runOnUiThread { onVideoFound(tab) }
        }
    }

    /** The page script calls this when a video starts playing. */
    private inner class VideoBridge(val tab: Tab) {
        @JavascriptInterface
        fun played(src: String?, title: String?) {
            if (!title.isNullOrBlank()) tab.videoTitle = title.take(120)
            val u = runCatching { Uri.parse(src.orEmpty()) }.getOrNull()
            if (u != null && (u.scheme == "http" || u.scheme == "https")) {
                val ext = u.path?.substringAfterLast('.', "")?.lowercase().orEmpty()
                if (ext in videoExts) noteVideo(tab, u)
                else if (!isYouTube(u.host.orEmpty()) && !isYouTube(tab.pageHost)) {
                    // a playing <video src> without a known extension is still a video file
                    tab.videos.putIfAbsent(src!!, VideoHit(src, false, "mp4"))
                }
            }
            // a "blob:" player streams from addresses the network side has already collected
            runOnUiThread { onVideoFound(tab) }
            root.postDelayed({ onVideoFound(tab) }, 1500)
        }
    }

    private fun onVideoFound(tab: Tab) {
        if (tab !== cur() || tab.videoHidden || tab.videos.isEmpty() || isHome(tab)) return
        showVideoPopup(tab)
    }

    private fun videoSubtitle(tab: Tab): String {
        val n = tab.videos.size
        val what = tab.videoTitle.ifBlank { tab.web.title.orEmpty() }.ifBlank { tab.pageHost.removePrefix("www.") }
        return if (n > 1) "$what · $n videos" else what
    }

    /** A small card over the page: Download, or ✕ to hide it for this page. */
    private fun showVideoPopup(tab: Tab) {
        videoPop?.let { videoPopSub?.text = videoSubtitle(tab); return }
        val sub = label(videoSubtitle(tab), 12.5f, R.color.text2)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(6), dp(8))
            background = rounded(getColor(R.color.surface), 18)
            elevation = dp(8).toFloat()
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_play)
                imageTintList = ColorStateList.valueOf(getColor(R.color.accent))
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label("Video found", 14.5f, R.color.text, bold = true))
                addView(sub)
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(pillButton("Download", filled = true) { downloadVideos(tab) })
            addView(ImageButton(context).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(getColor(R.color.text2))
                background = ripple()
                contentDescription = "Hide"
                setPadding(dp(10), dp(10), dp(10), dp(10))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener { tab.videoHidden = true; hideVideoPopup() }
            }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(4) })
        }
        val host = snackHost.parent as ViewGroup
        host.addView(card, host.indexOfChild(snackHost), FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), if (fullscreen) dp(76) else dp(14))
        })
        videoPop = card; videoPopSub = sub
        card.alpha = 0f; card.translationY = dp(24).toFloat()
        card.animate().alpha(1f).translationY(0f).setDuration(200).start()
    }

    private fun hideVideoPopup() {
        val v = videoPop ?: return
        videoPop = null; videoPopSub = null
        v.animate().alpha(0f).translationY(dp(24).toFloat()).setDuration(150).withEndAction { (v.parent as? ViewGroup)?.removeView(v) }.start()
    }

    /** One video: download it. Several: let the person pick (newest first). */
    private fun downloadVideos(tab: Tab) {
        val hits = tab.videos.values.toList().asReversed()
        if (hits.size == 1) { startVideo(tab, hits[0]); return }
        showSheet { c ->
            c.addView(label("Download video", 17f, R.color.text, bold = true).apply { setPadding(dp(14), dp(6), dp(14), dp(8)) })
            hits.forEachIndexed { i, h ->
                val u = Uri.parse(h.url)
                val kind = if (h.hls) "Stream · saved as one video" else h.ext.uppercase() + " file"
                c.addView(row(R.drawable.ic_play, if (i == 0) "Latest video · $kind" else "Video ${i + 1} · $kind",
                    (u.host.orEmpty() + u.path.orEmpty()).take(70)) { hideSheet(); startVideo(tab, h) })
            }
        }
    }

    private fun startVideo(tab: Tab, h: VideoHit) {
        hideVideoPopup()
        val base = tab.videoTitle.ifBlank { tab.web.title.orEmpty() }.ifBlank { "video" }
            .replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().take(80)
        val ua = tab.web.settings.userAgentString
        val referer = tab.web.url?.takeIf { it.startsWith("http") }
        if (h.hls) {
            confirmHttpDownload(h.url) {
                downloader.addHls(h.url, ua, CookieManager.getInstance().getCookie(h.url), referer, "$base.mp4")
                snack("Downloading $base", "View") { showDownloads() }
                askNotifications(); startTicker()
            }
        } else {
            val mime = when (h.ext) { "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; "mov" -> "video/quicktime"; "3gp" -> "video/3gpp"; else -> "video/mp4" }
            startDownload(tab, h.url, ua, mime, "$base.${h.ext}", referer)
        }
    }

    private fun openDownload(item: DlItem) {
        val intent = downloader.openIntent(item)
        if (intent == null) {
            snack("File not found"); return
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            snack("No app can open this file")
        }
    }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            val item = downloader.find(id) ?: return
            when (downloader.statusAll()[id]?.state) {
                DlState.DONE -> snack("${item.name} downloaded", "Open") { openDownload(item) }
                DlState.FAILED -> snack("Download failed: ${item.name}", "Retry") { retry(item) }
            }
            refreshDownloads()
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerDownloadReceiver() {
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(downloadReceiver, filter)
    }

    private fun retry(item: DlItem) {
        downloader.retry(item, defaultUa, CookieManager.getInstance().getCookie(item.url))
        if (browserReady) startTicker()
        if (downloadsOpen) showDownloads(animate = false)
    }

    /** Polls download progress while something is downloading or the Downloads sheet is open. */
    private val ticker = object : Runnable {
        override fun run() {
            val active = refreshDownloads()
            if (active || downloadsOpen) root.postDelayed(this, 500) else tickerOn = false
        }
    }

    private fun startTicker() {
        if (tickerOn) return
        tickerOn = true
        root.post(ticker)
    }

    /** Updates the menu dot and the open Downloads sheet. Returns whether anything is still downloading. */
    private fun refreshDownloads(): Boolean {
        val st = downloader.statusAll()
        val active = st.values.any { it.active }
        dlDot.visibility = if (active) View.VISIBLE else View.GONE
        if (downloadsOpen) {
            val changed = dlRows.size != downloader.items.size ||
                dlRows.any { st[it.item.id]?.state != it.state }
            if (changed) {
                showDownloads(animate = false)
            } else {
                dlRows.forEach { r -> st[r.item.id]?.let { applyStatus(r, it) } }
                dlSpeed?.text = totalSpeedText(st)
            }
        }
        return active
    }

    private fun totalSpeedText(st: Map<Long, DlStatus>): String {
        val sp = st.values.filter { it.active }.sumOf { it.speed }
        return if (st.values.any { it.active }) "↓ " + Downloads.fmtSpeed(sp) else ""
    }

    /** Fills a download row: progress line, segment bar and the speed / connections line. */
    private fun applyStatus(r: DlRow, s: DlStatus) {
        val pct = if (s.total > 0) "${s.done * 100 / s.total}%  ·  " else ""
        val sizes = if (s.total > 0) "${fmt(s.done)} of ${fmt(s.total)}" else "${fmt(s.done)} downloaded"
        val torrent = r.item.kind == DlKind.TORRENT
        r.sub.text = when (s.state) {
            DlState.QUEUED -> if (s.done > 0) "Waiting  ·  $pct$sizes" else "Waiting to start…"
            DlState.RUNNING -> pct + sizes
            DlState.PAUSED -> "Paused  ·  $pct$sizes"
            DlState.WAITING_NET -> "No internet · continues when back  ·  $pct$sizes"
            DlState.METADATA -> "Finding the file list from peers…"
            DlState.CHECKING -> "Checking pieces already downloaded…"
            DlState.DONE -> "Done  ·  ${fmt(maxOf(s.total, s.done))}"
            DlState.FAILED -> (s.error ?: "Failed") + "  ·  tap ▶ to try again"
            else -> "File was removed"
        }
        val info = mutableListOf<String>()
        if (s.state == DlState.RUNNING || s.state == DlState.METADATA) {
            info += "↓ " + Downloads.fmtSpeed(s.speed)
            if (torrent) info += "↑ " + Downloads.fmtSpeed(s.up)
            if (s.speed > 1 && s.total > s.done) info += Downloads.fmtEta(((s.total - s.done) / s.speed).toLong()) + " left"
            info += if (torrent) "${s.conns} peers (${s.seeds} seeds)"
            else "${s.conns} connection" + if (s.conns == 1) "" else "s"
        }
        if (!torrent && !s.resumable && (s.state == DlState.RUNNING || s.state == DlState.PAUSED)) info += "server can't resume"
        r.info.text = info.joinToString("  ·  ")
        r.info.visibility = if (info.isEmpty()) View.GONE else View.VISIBLE
        r.bar.visibility = if (s.state == DlState.DONE || s.state == DlState.MISSING || (s.state == DlState.FAILED && s.done == 0L)) View.GONE else View.VISIBLE
        r.bar.set(s.segs, s.done, s.total, s.state == DlState.RUNNING || s.state == DlState.METADATA || s.state == DlState.CHECKING,
            if (s.state == DlState.PAUSED || s.state == DlState.FAILED) getColor(R.color.text2) else getColor(R.color.accent))
    }

    private fun showDownloads(animate: Boolean = true) {
        val st = downloader.statusAll()
        showSheet(animate) { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(4), dp(6), dp(8))
                addView(label("Downloads", 17f, R.color.text, bold = true))
                addView(label(totalSpeedText(st), 13f, R.color.accent, bold = true).also { dlSpeed = it; it.setPadding(dp(10), 0, 0, 0) },
                    LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(pillButton("+ Add", filled = false) { showAddDownload() })
                if (downloader.items.any { st[it.id]?.state.let { s -> s == DlState.DONE || s == DlState.FAILED || s == DlState.MISSING } }) {
                    addView(pillButton("Clear", filled = false) {
                        downloader.clearFinished(); showDownloads(animate = false)
                    })
                }
            })
            if (downloader.items.isEmpty()) {
                c.addView(label("No downloads yet", 14f, R.color.text2).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(28), 0, dp(32))
                }, LinearLayout.LayoutParams(MATCH, WRAP))
            }
            downloader.items.forEach { item ->
                val s = st[item.id] ?: DlStatus(DlState.MISSING, 0, 0)
                c.addView(downloadRow(item, s))
            }
        }
        downloadsOpen = true
        if (browserReady) startTicker()
    }

    private fun downloadRow(item: DlItem, s: DlStatus): View {
        val sub = label("", 12.5f, R.color.text2)
        val info = label("", 12f, R.color.accent).apply { maxLines = 2 }
        val bar = SegBar(this)
        val r = DlRow(item, s.state, sub, info, bar)
        applyStatus(r, s)
        dlRows.add(r)

        fun iconButton(icon: Int, desc: String, onClick: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(getColor(R.color.text2))
            background = ripple()
            contentDescription = desc
            setPadding(dp(10), dp(10), dp(10), dp(10))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { onClick(); showDownloads(animate = false) }
        }
        val engine = item.kind == DlKind.FAST || item.kind == DlKind.TORRENT || item.kind == DlKind.HLS
        val buttons = mutableListOf<View>()
        when {
            engine && s.canPause -> buttons += iconButton(R.drawable.ic_pause, "Pause") { downloader.pause(item) }
            engine && s.canResume -> buttons += iconButton(R.drawable.ic_play, "Continue") { downloader.resume(item); startTicker() }
            !engine && s.state == DlState.FAILED && item.kind == DlKind.SYSTEM -> buttons += iconButton(R.drawable.ic_reload, "Retry") { retry(item) }
        }
        buttons += if (s.state == DlState.DONE) iconButton(R.drawable.ic_delete, "Delete file") { confirmDelete(item) }
        else iconButton(R.drawable.ic_close, if (s.active || s.state == DlState.PAUSED) "Cancel download" else "Remove") { confirmDelete(item) }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(14), dp(8), dp(4), dp(8))
            background = ripple()
            setOnClickListener {
                when (s.state) {
                    DlState.DONE -> openDownload(item)
                    DlState.PAUSED, DlState.FAILED -> if (engine) { downloader.resume(item); startTicker(); showDownloads(animate = false) }
                        else if (item.kind == DlKind.SYSTEM) retry(item)
                }
            }
            addView(ImageView(context).apply {
                setImageResource(if (s.state == DlState.DONE) R.drawable.ic_file else if (item.kind == DlKind.TORRENT) R.drawable.ic_share else R.drawable.ic_download)
                imageTintList = ColorStateList.valueOf(getColor(if (s.active) R.color.accent else R.color.text))
            }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(item.name, 15f, R.color.text))
                addView(sub)
                addView(bar, LinearLayout.LayoutParams(MATCH, dp(6)).apply { topMargin = dp(6); bottomMargin = dp(3) })
                addView(info)
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
            buttons.forEach { addView(it) }
        }
    }

    /** Deleting a finished file or a half-done download can't be undone: ask first. */
    private fun confirmDelete(item: DlItem) {
        val s = downloader.statusAll()[item.id]
        if (s == null || s.state == DlState.MISSING || (s.state == DlState.FAILED && s.done == 0L)) {
            downloader.delete(item); showDownloads(animate = false); return
        }
        val what = when {
            s.state == DlState.DONE && item.kind == DlKind.TORRENT -> "Delete the downloaded files of \"${item.name}\"?"
            s.state == DlState.DONE -> "Delete \"${item.name}\" from your phone?"
            else -> "Cancel \"${item.name}\"? The part downloaded so far is deleted."
        }
        android.app.AlertDialog.Builder(this)
            .setMessage(what)
            .setPositiveButton(if (s.state == DlState.DONE) "Delete" else "Cancel download") { _, _ ->
                downloader.delete(item); showDownloads(animate = false)
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** "+ Add" in Downloads: paste a web link, a magnet link or a .torrent link, like ADM / IDM's Add URL. */
    private fun showAddDownload() {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        showSheet { c ->
            c.addView(label("Add download", 17f, R.color.text, bold = true).apply { setPadding(dp(14), dp(6), dp(14), dp(8)) })
            val input = EditText(this).apply {
                hint = "Paste a link or magnet:…"
                textSize = 15f
                setSingleLine()
                setTextColor(getColor(R.color.text))
                setHintTextColor(getColor(R.color.text2))
                background = rounded(getColor(R.color.pill), 20)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                if (clip.startsWith("http") || clip.startsWith("magnet:")) setText(clip)
            }
            c.addView(input, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(14), 0, dp(14), 0) })
            c.addView(label("Web files download over up to ${HttpEngine.MAX_CONN} connections at once. Magnet and .torrent links download as torrents.",
                12.5f, R.color.text2).apply { maxLines = 3; setPadding(dp(16), dp(8), dp(16), 0) })
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(dp(8), dp(12), dp(8), dp(4))
                addView(pillButton("Cancel", filled = false) { hideSheet() })
                addView(pillButton("Download", filled = true) {
                    val link = input.text.toString().trim()
                    when {
                        link.startsWith("magnet:", true) -> { hideSheet(); startMagnet(link) }
                        link.startsWith("http://") || link.startsWith("https://") -> {
                            hideSheet()
                            val name = URLUtil.guessFileName(link, null, null)
                            if (name.endsWith(".torrent", true)) fetchTorrent(link, defaultUa, null)
                            else confirmHttpDownload(link) { allowHttp ->
                                downloader.enqueue(link, defaultUa, CookieManager.getInstance().getCookie(link), null, name, null, allowHttp)
                                askNotifications(); startTicker(); showDownloads()
                            }
                        }
                        else -> snack("Paste a link starting with http, https or magnet")
                    }
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
            })
        }
    }

    // ---------------------------------------------------------------- torrents

    private fun askTorrent(magnet: String) {
        val name = TorrentEngine.magnetName(magnet) ?: "Torrent"
        showSheet { c ->
            c.addView(label("Download torrent?", 17f, R.color.text, bold = true).apply { setPadding(dp(14), dp(6), dp(14), dp(8)) })
            c.addView(row(R.drawable.ic_download, name, "Magnet link · saved to Downloads") {})
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(dp(8), dp(10), dp(8), dp(4))
                addView(pillButton("Cancel", filled = false) { hideSheet() })
                addView(pillButton("Download", filled = true) { hideSheet(); startMagnet(magnet) },
                    LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
            })
        }
    }

    private fun startMagnet(magnet: String) {
        val item = runCatching { downloader.addMagnet(magnet) }.getOrNull()
        if (item == null) { snack("Couldn't start this magnet link"); return }
        snack("Torrent added", "View") { showDownloads() }
        askNotifications(); startTicker()
    }

    private fun askTorrentFile(url: String, ua: String, referer: String?, name: String, details: String) {
        showSheet { c ->
            c.addView(label("Torrent file", 17f, R.color.text, bold = true).apply { setPadding(dp(14), dp(6), dp(14), dp(8)) })
            c.addView(label(listOf(name, details).filter { it.isNotBlank() }.joinToString("  ·  "), 13f, R.color.text2).apply {
                setPadding(dp(14), 0, dp(14), dp(8))
            })
            c.addView(divider())
            c.addView(row(R.drawable.ic_download, "Download its files", "Start the torrent here", active = true) {
                hideSheet(); fetchTorrent(url, ua, referer)
            })
            c.addView(row(R.drawable.ic_file, "Save the .torrent file only", "To open in another app") {
                hideSheet(); cur()?.let { startDownload(it, url, ua, "application/x-bittorrent", name, referer) }
            })
        }
    }

    /** Fetches a small .torrent file from the web and starts it. */
    private fun fetchTorrent(url: String, ua: String, referer: String?) {
        snack("Opening torrent…")
        Thread {
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = ua
            CookieManager.getInstance().getCookie(url)?.let { headers["Cookie"] = it }
            referer?.let { headers["Referer"] = it }
            // HTTPS-Only: try the secure address first; plain http only for a site the person allowed
            val host = Uri.parse(url).host
            val bytes = Net.bytes(Net.upgrade(url), RequestPrivacy.headers(url, Net.upgrade(url), headers))
                ?: if (url.startsWith("http:", true) && Net.insecureAllowed(host)) Net.bytes(url, headers) else null
            runOnUiThread { if (bytes == null) snack("Couldn't get the torrent file") else addTorrentBytes(bytes, url) }
        }.start()
    }

    private fun addTorrentBytes(bytes: ByteArray, source: String) {
        val item = runCatching { downloader.addTorrentFile(bytes, source) }.getOrNull()
        if (item == null) { snack("This isn't a valid torrent file"); return }
        snack("Torrent added: ${item.name}", "View") { showDownloads() }
        askNotifications(); startTicker()
    }

    /** A download finished or failed (also while the Downloads panel is closed). */
    private fun onDownloadChanged(id: Long) {
        val item = downloader.find(id) ?: return
        when (downloader.statusAll()[id]?.state) {
            DlState.DONE -> snack("${item.name} downloaded", "Open") { openDownload(item) }
            DlState.FAILED -> snack("Download failed: ${item.name}", "Retry") { downloader.resume(item); startTicker() }
        }
        refreshDownloads()
    }

    /** Android 13+: the download notification (speed, progress, "Pause all") needs permission once. */
    private fun askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (prefs.getBoolean("asked_notify", false)) return
        prefs.edit().putBoolean("asked_notify", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
    }

    // ---------------------------------------------------------------- sheets & small UI pieces

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }

    private fun ripple(content: Drawable? = null) =
        RippleDrawable(ColorStateList.valueOf(getColor(R.color.ripple)), content, rounded(Color.WHITE, 16))

    /** Shows a panel over the page: a dropdown under the toolbar ([top]) or a bottom sheet. */
    private fun showSheet(animate: Boolean = true, top: Boolean = false, build: (LinearLayout) -> Unit) {
        hideKeyboard()
        downloadsOpen = false
        dlRows.clear()
        overlay.animate().cancel()
        overlay.animate().withEndAction(null)
        overlay.removeAllViews()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            defaultFocusHighlightEnabled = false
            setPadding(dp(6), dp(10), dp(6), dp(10))
            background = if (cinema()) android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(if (isLight()) Color.rgb(244,246,252) else Color.rgb(27,32,48))
                setStroke(dp(1), if (isLight()) 0x22000000 else 0x33FFFFFF)
            } else rounded(getColor(R.color.surface), 24)
            elevation = dp(6).toFloat()
        }
        build(card)
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            defaultFocusHighlightEnabled = false
            clipToPadding = false
            setPadding(0, dp(6), 0, dp(6))
            addView(card)
        }
        overlay.addView(scroll, FrameLayout.LayoutParams(minOf(dp(720), resources.displayMetrics.widthPixels - dp(64)), MATCH, Gravity.CENTER).apply {
            if (top) setMargins(dp(10), dp(4), dp(10), dp(48)) else setMargins(dp(10), dp(48), dp(10), dp(6))
        })
        overlay.visibility = View.VISIBLE
        TvUi.prepare(card)
        card.post { if (card.isAttachedToWindow) TvUi.focusFirst(card) }
        if (animate) {
            overlay.alpha = 0f
            overlay.animate().alpha(1f).setDuration(150).start()
            scroll.translationY = dp(if (top) -40 else 60).toFloat()
            scroll.animate().translationY(0f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
        } else {
            overlay.alpha = 1f
        }
    }

    private fun hideSheet() {
        downloadsOpen = false
        dlRows.clear()
        overlay.animate().alpha(0f).setDuration(120).withEndAction {
            overlay.visibility = View.GONE
            overlay.removeAllViews()
            if (drawer != null) drawer?.getFocusables(View.FOCUS_FORWARD)?.firstOrNull()?.requestFocus()
            else {
                cur()?.liveWeb?.requestFocus()
                restoreHomeSelection()
            }
        }.start()
    }

    /** A short in-app notice at the bottom of the page, with an optional action button. */
    private fun snack(msg: String, action: String? = null, onAction: (() -> Unit)? = null) {
        val seq = ++snackSeq
        snackHost.removeAllViews()
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(6), dp(6), dp(6))
            minimumHeight = dp(50)
            background = rounded(getColor(R.color.text), 16)
            elevation = dp(6).toFloat()
            addView(label(msg, 14f, R.color.surface).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, WRAP, 1f))
            if (action != null) {
                addView(label(action, 14f, R.color.snack_action, bold = true).apply {
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = ripple()
                    setOnClickListener {
                        snackHost.removeAllViews(); onAction?.invoke()
                    }
                })
            } else {
                setPadding(dp(18), dp(14), dp(18), dp(14))
            }
        }
        snackHost.addView(bar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
            // On the start page, sit above its bottom bar instead of covering it
            setMargins(dp(12), 0, dp(12), if (isHome(cur())) dp(68) else dp(14))
        })
        bar.alpha = 0f
        bar.translationY = dp(20).toFloat()
        bar.animate().alpha(1f).translationY(0f).setDuration(180).start()
        bar.postDelayed({
            if (seq == snackSeq) bar.animate().alpha(0f).setDuration(200).withEndAction { snackHost.removeView(bar) }.start()
        }, if (action != null) 5000L else 2500L)
    }

    private fun label(text: String, size: Float, colorRes: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = maxOf(size, 17f)
        setTextColor(getColor(colorRes))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun pillButton(text: String, filled: Boolean, onClick: () -> Unit) =
        label(text, 14f, if (filled) R.color.surface else R.color.accent, bold = true).apply {
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = RippleDrawable(
                ColorStateList.valueOf(getColor(R.color.ripple)),
                if (filled) rounded(getColor(R.color.accent), 20) else null,
                rounded(Color.WHITE, 20),
            )
            setOnClickListener { onClick() }
        }

    private fun row(
        icon: Int, title: String, sub: String? = null, active: Boolean = false,
        trailing: View? = null, onClick: () -> Unit
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
        setPadding(dp(14), dp(8), dp(8), dp(8))
        background = ripple(if (active) rounded(getColor(R.color.pill), 16) else null)
        setOnClickListener { onClick() }

        addView(ImageView(context).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(getColor(if (active) R.color.accent else R.color.text))
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(16) })

        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 15f, R.color.text))
            if (!sub.isNullOrEmpty()) addView(label(sub, 12.5f, R.color.text2))
        }, LinearLayout.LayoutParams(0, WRAP, 1f))

        trailing?.let { addView(it) }
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(getColor(R.color.divider))
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(1)).apply { setMargins(dp(14), dp(6), dp(14), dp(6)) }
    }

    private fun toggle(on: Boolean) = Switch(this).apply {
        isChecked = on
        isClickable = false
        isFocusable = false
    }

    // ---------------------------------------------------------------- phone apps: start page row & app drawer

    private var homeAppsJson: String? = null
    private var drawer: FrameLayout? = null
    private val iconPool by lazy { java.util.concurrent.Executors.newFixedThreadPool(2) }

    /** Reads the favourite apps (names + icons) in the background, then updates open start pages. */
    private fun loadHomeApps() {
        Thread {
            val json = runCatching { AppLauncher.homeJson(this) }.getOrNull()
            runOnUiThread {
                if (!isDestroyed && json != null && json != homeAppsJson) { homeAppsJson = json; refreshHomePages() }
            }
        }.start()
    }

    private fun openApp(key: String) {
        if (key == AppLauncher.settingsTile.key) { openTvSystemSettings(); return }
        if (!AppLauncher.launch(this, key)) {
            snack("That app isn't on your phone anymore")
            loadHomeApps()
        }
    }

    private var drawerOptions: (() -> Unit)? = null
    private var cancelDrawerHold: (() -> Unit)? = null
    private fun appActions(app: LaunchApp, openingKey: Int, downTime: Long) {
        val uri = Uri.fromParts("package", app.pkg, null)
        val dialog = AlertDialog.Builder(this).setTitle(app.label)
            .setItems(arrayOf("App info", "Uninstall")) { _, choice ->
                val action = if (choice == 0) android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS else Intent.ACTION_DELETE
                runCatching {
                    startActivity(Intent(action, uri))
                    closeDrawer(false)
                }.onFailure { snack("This TV cannot open that action for this app") }
            }.create()
        // Do not let the held OK repeat or release choose an item in the new dialog.
        dialog.setOnKeyListener { _, key, event -> key == openingKey && event.downTime == downTime }
        dialog.show()
    }

    private fun closeDrawer(animate: Boolean = true) {
        cancelDrawerHold?.invoke()
        cancelDrawerHold = null
        drawerOptions = null
        val d = drawer ?: return
        drawer = null
        hideKeyboardFor(d)
        if (animate) {
            d.animate().alpha(0f).translationY(dp(40).toFloat()).setDuration(160).withEndAction {
                root.removeView(d); restoreHomeSelection()
            }.start()
        } else {
            root.removeView(d); restoreHomeSelection()
        }
    }

    /**
     * A full-screen grid of every app on the phone, with search. Tap opens an app, hold for options.
     * With [pick] it's the chooser for the start page row: tap up to [AppLauncher.MAX] apps.
     */
    private fun showAppDrawer(pick: Boolean = false) {
        closeDrawer(animate = false)
        if (overlay.visibility == View.VISIBLE) hideSheet()
        val max = AppLauncher.MAX
        val chosen = mutableListOf<String>()
        var all = emptyList<LaunchApp>()
        val iconPx = dp(52)

        val panel = FrameLayout(this).apply {
            if (cinema()) background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                if (isLight()) intArrayOf(0xFFE1EAFB.toInt(), 0xFFF8F6FC.toInt()) else intArrayOf(0xFF233455.toInt(), 0xFF0A0D19.toInt()))
            else setBackgroundColor(getColor(R.color.home_bg))
            isClickable = true
            defaultFocusHighlightEnabled = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), 0)
        }
        panel.addView(col, FrameLayout.LayoutParams(MATCH, MATCH))

        // Header: title + Done / close
        val title = TextView(this).apply {
            text = if (pick) "Choose apps" else "All apps"
            textSize = 30f
            typeface = if (cinema()) Typeface.DEFAULT_BOLD else Typeface.create(Typeface.SERIF, Typeface.ITALIC)
            setTextColor(getColor(R.color.home_ink))
        }
        // Buttons in the start page's paper colours
        fun paperButton(text: String, filled: Boolean, onClick: () -> Unit) =
            label(text, 14f, if (filled) R.color.home_bg else R.color.home_accent, bold = true).apply {
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = RippleDrawable(
                    ColorStateList.valueOf(getColor(R.color.ripple)),
                    if (filled) rounded(getColor(R.color.home_accent), 20) else null,
                    rounded(Color.WHITE, 20),
                )
                setOnClickListener { onClick() }
            }
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
            if (pick) {
                addView(paperButton("Done", filled = true) { closeDrawer() })
            } else {
                addView(paperButton("Choose", filled = false) { showAppDrawer(pick = true) })
                addView(ImageButton(context).apply {
                    setImageResource(R.drawable.ic_close)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.home_ink))
                    background = ripple()
                    contentDescription = "Close"
                    setOnClickListener { closeDrawer() }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
            }
        })
        val sub = label("", 13f, R.color.home_ink2).apply { maxLines = 2; setPadding(0, dp(2), 0, dp(12)) }
        col.addView(sub)
        fun updateSub(warn: Boolean = false) {
            sub.setTextColor(getColor(if (warn) R.color.home_accent else R.color.home_ink2))
            sub.text = when {
                !pick -> "OK to open  ·  Hold OK for 2 seconds for app actions  ·  Menu for favourites"
                warn -> "You can choose up to $max. Tap a chosen app to remove it first."
                else -> "Tap up to $max apps for your start page · ${chosen.size} of $max chosen"
            }
        }
        updateSub()

        // Search box
        val search = EditText(this).apply {
            hint = "Search apps"
            textSize = 16f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(getColor(R.color.home_ink))
            setHintTextColor(getColor(R.color.home_ink2))
            background = rounded(getColor(R.color.home_pill), 24)
            setPadding(dp(18), 0, dp(18), 0)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(12)
            compoundDrawableTintList = ColorStateList.valueOf(getColor(R.color.home_ink2))
            setOnEditorActionListener { v, _, _ -> hideKeyboardFor(v); true }
        }
        col.addView(search, LinearLayout.LayoutParams(MATCH, dp(48)).apply { bottomMargin = dp(10) })

        val empty = label("Loading apps…", 14f, R.color.home_ink2).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(40), 0, 0)
        }

        // The grid
        class Cell(val icon: ImageView, val badge: TextView, val name: TextView) { var key = "" }
        val adapter = object : android.widget.BaseAdapter() {
            var items: List<LaunchApp> = emptyList()
            override fun getCount() = items.size
            override fun getItem(p: Int) = items[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    isFocusable = false
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(2), dp(8), dp(2), dp(6))
                    background = if (cinema()) ripple(rounded(if (isLight()) 0xAAFFFFFF.toInt() else 0x19FFFFFF, 16)) else ripple()
                    val icon = ImageView(context)
                    val badge = label("", 11f, R.color.home_bg, bold = true).apply {
                        gravity = Gravity.CENTER
                        background = rounded(getColor(R.color.home_accent), 11)
                        elevation = dp(2).toFloat()
                    }
                    addView(FrameLayout(context).apply {
                        addView(icon, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
                        addView(badge, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END))
                    }, LinearLayout.LayoutParams(iconPx + dp(10), iconPx + dp(6)))
                    val name = label("", 12.5f, R.color.home_ink).apply {
                        gravity = Gravity.CENTER
                        textAlignment = View.TEXT_ALIGNMENT_CENTER
                        maxLines = 2
                        setPadding(0, dp(6), 0, 0)
                    }
                    addView(name, LinearLayout.LayoutParams(MATCH, WRAP))
                    tag = Cell(icon, badge, name)
                }
                val cell = v.tag as Cell
                val app = items[p]
                cell.key = app.key
                cell.name.text = app.label
                val cached = AppLauncher.cachedIcon(app, iconPx)
                if (cached != null) cell.icon.setImageBitmap(cached) else {
                    cell.icon.setImageDrawable(null)
                    iconPool.execute {
                        val b = AppLauncher.icon(this@MainActivity, app, iconPx)
                        runOnUiThread { if (cell.key == app.key) cell.icon.setImageBitmap(b) }
                    }
                }
                val n = chosen.indexOf(app.key)
                cell.badge.visibility = if (pick && n >= 0) View.VISIBLE else View.GONE
                cell.badge.text = "${n + 1}"
                v.alpha = if (pick && n < 0 && chosen.size >= max) 0.45f else 1f
                return v
            }
        }
        val grid = android.widget.GridView(this).apply {
            numColumns = if (cinema() && resources.configuration.screenWidthDp >= 850) 6 else 4
            if (cinema()) horizontalSpacing = dp(12)
            stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
            verticalSpacing = dp(10)
            id = View.generateViewId()
            isFocusable = true
            isFocusableInTouchMode = true
            selector = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (isLight()) 0x20124EDB else 0x2242D3FF)
                setStroke(dp(4), if (isLight()) Color.rgb(12, 66, 190) else Color.rgb(66, 211, 255))
                cornerRadius = dp(12).toFloat()
            }
            setDrawSelectorOnTop(true)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(24))
            this.adapter = adapter
            emptyView = empty
        }
        search.id = View.generateViewId()
        search.nextFocusDownId = grid.id
        grid.nextFocusUpId = search.id
        var pressed: LaunchApp? = null
        var heldKey = 0
        var heldSince = 0L
        fun favourites(app: LaunchApp) {
            showAppOptions(app) { chosen.clear(); chosen += AppLauncher.favorites(this) }
        }
        val holdAction = Runnable {
            val app = pressed ?: return@Runnable
            pressed = null
            if (drawer === panel && grid.hasFocus() && hasWindowFocus() &&
                overlay.visibility != View.VISIBLE && grid.selectedItem === app) {
                if (app === AppLauncher.settingsTile) favourites(app)
                else appActions(app, heldKey, heldSince)
            }
        }
        fun cancelHold() { handler.removeCallbacks(holdAction); pressed = null }
        cancelDrawerHold = { cancelHold() }
        if (!pick) drawerOptions = {
            cancelHold()
            (grid.selectedItem as? LaunchApp)?.let { favourites(it) }
        }
        grid.setOnFocusChangeListener { _, focused -> if (!focused) cancelHold() }
        grid.setOnKeyListener { _, key, event ->
            if (!pick && (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && pressed == null) {
                    pressed = grid.selectedItem as? LaunchApp
                    heldKey = key
                    heldSince = event.downTime
                    handler.postAtTime(holdAction, heldSince + 2000L)
                } else if (event.action == KeyEvent.ACTION_UP && key == heldKey) {
                    val app = pressed
                    if (!event.isCanceled && app != null && grid.selectedItem === app) {
                        if (event.eventTime - heldSince >= 2000L) holdAction.run()
                        else grid.performItemClick(grid.selectedView, grid.selectedItemPosition, grid.selectedItemId)
                    }
                    cancelHold()
                }
                return@setOnKeyListener true
            }
            if (event.action == KeyEvent.ACTION_DOWN) cancelHold()
            if (event.action == android.view.KeyEvent.ACTION_DOWN && key == android.view.KeyEvent.KEYCODE_DPAD_UP && grid.selectedItemPosition < grid.numColumns) {
                search.requestFocus(); true
            } else false
        }
        search.setOnEditorActionListener { v, _, _ -> hideKeyboardFor(v); grid.requestFocus(); grid.setSelection(0); true }
        col.addView(FrameLayout(this).apply {
            addView(grid, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(empty, FrameLayout.LayoutParams(MATCH, WRAP))
        }, LinearLayout.LayoutParams(MATCH, 0, 1f))

        fun filter() {
            val q = search.text.toString().trim()
            adapter.items = if (q.isEmpty()) all else all.filter { it.label.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true) }
            empty.text = if (all.isEmpty()) "Loading apps…" else "No apps match \"$q\""
            adapter.notifyDataSetChanged()
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = filter()
        })

        fun saveChoice() {
            AppLauncher.setFavorites(this, chosen)
            loadHomeApps()
        }

        grid.setOnItemClickListener { _, _, p, _ ->
            val app = adapter.items[p]
            if (pick) {
                when {
                    app.key in chosen -> chosen.remove(app.key)
                    chosen.size < max -> chosen += app.key
                    else -> { updateSub(warn = true); return@setOnItemClickListener }
                }
                updateSub()
                adapter.notifyDataSetChanged()
                saveChoice()
            } else {
                openApp(app.key)
                handler.postDelayed({ closeDrawer(animate = false) }, 400)
            }
        }
        if (!pick) grid.setOnItemLongClickListener { _, view, p, _ ->
            view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            showAppOptions(adapter.items[p]) { chosen.clear(); chosen += AppLauncher.favorites(this) }
            true
        }

        // Show it under the sheets layer, so app options can pop up over it
        root.addView(panel, root.indexOfChild(overlay), FrameLayout.LayoutParams(MATCH, MATCH))
        drawer = panel
        panel.alpha = 0f
        panel.translationY = dp(40).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()

        Thread {
            val list = AppLauncher.all(this)
            val fav = AppLauncher.favorites(this)
            runOnUiThread {
                if (drawer !== panel) return@runOnUiThread
                all = list
                chosen.clear(); chosen += fav
                updateSub()
                filter()
                TvUi.prepare(panel)
                grid.post { if (drawer === panel && adapter.count > 0) { grid.requestFocus(); grid.setSelection(0) } }
            }
        }.start()
    }

    /** Hold an app in the drawer: add to / remove from the start page, or the app's system info. */
    private fun showAppOptions(app: LaunchApp, changed: () -> Unit) {
        val fav = AppLauncher.favorites(this).toMutableList()
        val onHome = app.key in fav
        val full = !onHome && fav.size >= AppLauncher.MAX
        showSheet { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(6), dp(14), dp(10))
                addView(ImageView(context).apply {
                    setImageBitmap(AppLauncher.cachedIcon(app, dp(52)))
                }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(app.label, 17f, R.color.text, bold = true))
                    addView(label(app.pkg, 12.5f, R.color.text2))
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
            })
            c.addView(divider())
            c.addView(row(
                if (onHome) R.drawable.ic_star else R.drawable.ic_star_border,
                if (onHome) "Remove from start page" else "Add to start page",
                when {
                    onHome -> "It's in your apps row"
                    full -> "Your row is full (${AppLauncher.MAX}). Remove one first."
                    else -> "Shows in the apps row on the start page"
                },
            ) {
                if (full) return@row
                if (onHome) fav.remove(app.key) else fav += app.key
                AppLauncher.setFavorites(this, fav)
                loadHomeApps()
                changed()
                hideSheet()
            }.apply { if (full) alpha = 0.5f })
            if (onHome) {
                val index = fav.indexOf(app.key)
                fun move(to: Int) {
                    java.util.Collections.swap(fav, index, to)
                    AppLauncher.setFavorites(this, fav)
                    loadHomeApps()
                    changed()
                    showAppOptions(app, changed)
                }
                if (index > 0) c.addView(row(R.drawable.ic_up, "Move earlier in apps row") { move(index - 1) })
                if (index < fav.lastIndex) c.addView(row(R.drawable.ic_down, "Move later in apps row") { move(index + 1) })
            }
            if (app === AppLauncher.settingsTile) {
                c.addView(row(R.drawable.ic_home, "Change default launcher") { hideSheet(); changeLauncher() })
                return@showSheet
            }
            c.addView(row(R.drawable.ic_file, "App info", "Storage, permissions, uninstall") {
                hideSheet()
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.pkg}")))
                }
            })
        }
    }

    // ---------------------------------------------------------------- menu

    private fun showMenu() {
        val t = cur() ?: return
        val w = t.liveWeb ?: return
        // On the start page the menu button is at the bottom, so the menu rises from the bottom
        showSheet(top = !isHome(t)) { c ->
            c.addView(row(R.drawable.ic_reload, "Reload stuck page", "Recreate this tab’s WebView. Unsent page forms and playback reset.") {
                hideSheet(); restartCurrentPage()
            })
            c.addView(row(R.drawable.ic_menu, "Tv Toggle", "Theme, launcher, brightness, site exceptions and memory") { showTvSettings() })
            c.addView(row(R.drawable.ic_home, "Change default launcher", "Choose the TV Home app") { changeLauncher() })
            // Quick actions strip
            val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun quick(icon: Int, text: String, enabled: Boolean = true, act: () -> Unit) {
                strip.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(0, dp(12), 0, dp(10))
                    background = ripple()
                    isEnabled = enabled
                    alpha = if (enabled) 1f else 0.3f
                    setOnClickListener { hideSheet(); act() }
                    addView(ImageView(context).apply { setImageResource(icon) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    })
                    // Full-width, centred text so each label sits exactly under its icon
                    addView(label(text, 12f, R.color.text2).apply {
                        gravity = Gravity.CENTER
                        textAlignment = View.TEXT_ALIGNMENT_CENTER
                        setPadding(dp(2), dp(6), dp(2), 0)
                    }, LinearLayout.LayoutParams(MATCH, WRAP))
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
            }
            quick(R.drawable.ic_forward, "Forward", w.canGoForward()) { w.goForward() }
            quick(R.drawable.ic_home, "Home") { w.loadUrl(HOME) }
            quick(R.drawable.ic_share, "Share", w.url != null && w.url != HOME) { share(w) }
            val url = w.url
            val saved = url != null && (bookmarks.contains(url) || homeSites.contains(url))
            quick(if (saved) R.drawable.ic_star else R.drawable.ic_star_border, if (saved) "Saved" else "Save",
                url != null && url.startsWith("http")) { showSaveSheet() }
            quick(R.drawable.ic_add, "New tab") { addTab(HOME); focusUrlBar() }
            c.addView(strip)
            c.addView(divider())

            val running = downloader.statusAll().values.count { it.active }
            c.addView(row(
                R.drawable.ic_download, "Downloads",
                if (running > 0) "$running in progress" else "Files you've downloaded",
            ) { showDownloads() })

            c.addView(row(R.drawable.ic_bookmark, "Bookmarks", "${bookmarks.items.size} saved") { showBookmarks() })

            c.addView(row(R.drawable.ic_reorder, "Home page shortcuts", "${homeSites.items.size} on the start page · reorder") { showReorder() })

            c.addView(row(R.drawable.ic_star_border, "Start page apps", "Choose up to ${AppLauncher.MAX} favourite apps") {
                hideSheet(); showAppDrawer(pick = true)
            })

            if (cinema()) c.addView(row(R.drawable.ic_reload, "Next wallpaper", "Show the next Drive picture on Home") {
                hideSheet(); nextWallpaper(true)
            })
            c.addView(row(R.drawable.ic_quote, "Next quote", "Show a different quote of the day on the start page") {
                prefs.edit().putInt("quote_skip", (prefs.getInt("quote_skip", 0) + 1) % 1000).apply()
                hideSheet()
                refreshHomePages()
                snack(if (isHome(cur())) "New quote" else "New quote on the start page")
            })

            c.addView(row(R.drawable.ic_history, "History", "Sites you've visited, with date and time") { showHistory() })

            c.addView(row(
                R.drawable.ic_shield, "Block ads & trackers",
                if (adblock) "${t.blocked.get()} blocked on this page" else "Off",
                trailing = toggle(adblock)
            ) {
                adblock = !adblock
                prefs.edit().putBoolean("adblock", adblock).apply()
                hideSheet(); w.reload()
            })

            val updated = AdBlocker.lastUpdate(this)
            c.addView(row(
                R.drawable.ic_reload, "Update block list",
                "%,d ad domains · %s".format(
                    AdBlocker.size,
                    if (updated == 0L) "not downloaded yet" else "updated " +
                        DateUtils.getRelativeTimeSpanString(updated, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                ),
            ) {
                hideSheet()
                snack("Updating block list…")
                AdBlocker.update(this) { n ->
                    snack(if (n != null) "Block list updated · %,d ad domains".format(n) else "Couldn't update. Check your connection.")
                }
            })

            c.addView(row(R.drawable.ic_fullscreen, "Full screen", "Hide the toolbar and status bar", trailing = toggle(fullscreen)) {
                hideSheet(); setFullscreen(!fullscreen)
            })

            c.addView(row(R.drawable.ic_desktop, "Desktop site", trailing = toggle(desktop)) {
                desktop = !desktop
                val ua = if (desktop) desktopUa() else null
                tabs.forEach { it.liveWeb?.settings?.userAgentString = ua }
                hideSheet(); w.reload()
            })

            c.addView(row(R.drawable.ic_search, "Search engine", engines[engineIndex()].first) { showEngines() })

            c.addView(row(R.drawable.ic_lock, "Secure DNS", if (Net.doh == Net.Doh.OFF) "Off" else "On · " + Net.doh.label.substringBefore(" ·")) {
                showSecureDns()
            })

            c.addView(row(R.drawable.ic_shield, "Privacy and data", "Storage, network services and controls") {
                val info = assets.open("privacy.txt").bufferedReader().use { it.readText() }
                val dialog = AlertDialog.Builder(this).setTitle("Privacy and data").setMessage(info)
                    .setNegativeButton("Close", null)
                if (BuildConfig.PRIVACY_URL.isNotBlank()) dialog.setPositiveButton("Privacy policy") { _, _ ->
                    hideSheet(); addTab(BuildConfig.PRIVACY_URL)
                }
                dialog.show()
            })
            c.addView(row(R.drawable.ic_delete, "Clear browsing data", "History, cookies, cache") {
                hideSheet(); confirmClear()
            })
        }
    }

    // ---------------------------------------------------------------- history

    private fun showHistory(query: String = "") {
        val timeFmt = android.text.format.DateFormat.getTimeFormat(this)
        val dateFmt = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault())
        val today = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        fun dayLabel(t: Long) = when {
            t >= today -> "Today"
            t >= today - DateUtils.DAY_IN_MILLIS -> "Yesterday"
            else -> dateFmt.format(java.util.Date(t))
        }

        showSheet(animate = query.isEmpty()) { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(4), dp(6), dp(8))
                addView(label("History", 17f, R.color.text, bold = true), LinearLayout.LayoutParams(0, WRAP, 1f))
                if (history.items.isNotEmpty()) addView(pillButton("Clear all", filled = false) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Clear all history?")
                        .setMessage("This removes every site from your history.")
                        .setPositiveButton("Clear") { _, _ -> history.clear(); showHistory() }
                        .setNegativeButton("Cancel", null)
                        .show()
                })
            })

            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            fun fill(q: String) {
                list.removeAllViews()
                val ql = q.trim().lowercase()
                val matches = history.items.asSequence()
                    .filter { ql.isEmpty() || it.title.lowercase().contains(ql) || it.url.lowercase().contains(ql) }
                    .take(300).toList()
                if (matches.isEmpty()) {
                    list.addView(label(if (history.items.isEmpty()) "No history yet" else "No matches", 14f, R.color.text2).apply {
                        gravity = Gravity.CENTER; setPadding(0, dp(28), 0, dp(32))
                    }, LinearLayout.LayoutParams(MATCH, WRAP))
                }
                matches.forEach { e ->
                    // Time and date on the right side of each site
                    val stamp = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.END
                        setPadding(dp(10), 0, dp(6), 0)
                        addView(label(timeFmt.format(java.util.Date(e.time)), 13f, R.color.text, bold = true).apply { gravity = Gravity.END })
                        addView(label(dayLabel(e.time), 12f, R.color.text2).apply { gravity = Gravity.END })
                    }
                    val r = row(R.drawable.ic_globe, e.title.ifBlank { displayUrl(e.url) }, displayUrl(e.url), trailing = stamp) {
                        hideSheet(); navigate(e.url)
                    }
                    r.setOnLongClickListener {
                        history.remove(e)
                        list.removeView(r)
                        snack("Removed from history")
                        true
                    }
                    list.addView(r)
                }
            }

            val search = EditText(this).apply {
                hint = "Search history"
                textSize = 15f
                setSingleLine()
                setTextColor(getColor(R.color.text))
                setHintTextColor(getColor(R.color.text2))
                background = rounded(getColor(R.color.pill), 20)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setText(query)
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                    override fun afterTextChanged(s: android.text.Editable?) = fill(s?.toString().orEmpty())
                })
            }
            if (history.items.isNotEmpty()) {
                c.addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
                c.addView(label("Long-press a site to remove it", 11.5f, R.color.text2).apply { setPadding(dp(14), 0, dp(14), dp(6)) })
            }
            c.addView(list)
            fill(query)
        }
    }

    /**
     * DNS-over-HTTPS for the app's own connections (downloads, dictionary, updates), and the status of
     * Android's Private DNS, which is what encrypts DNS for web pages (Android doesn't let an app set
     * the DNS its page view uses).
     */
    private fun showSecureDns() {
        showSheet(animate = false, top = true) { c ->
            c.addView(label("Secure DNS (DNS-over-HTTPS)", 17f, R.color.text, bold = true).apply {
                setPadding(dp(14), dp(6), dp(14), dp(4))
            })
            c.addView(label("Encrypts the name lookups for downloads, the dictionary and list updates.", 13f, R.color.text2).apply {
                maxLines = 3; setPadding(dp(14), 0, dp(14), dp(8))
            })
            Net.Doh.values().forEach { p ->
                val selected = p == Net.doh
                c.addView(row(R.drawable.ic_lock, p.label.substringBefore(" ·"), p.label.substringAfter(" · ", "").ifEmpty { null },
                    active = selected,
                    trailing = if (selected) ImageView(this).apply {
                        setImageResource(R.drawable.ic_check)
                        imageTintList = ColorStateList.valueOf(getColor(R.color.accent))
                        setPadding(0, 0, dp(8), 0)
                    } else null
                ) {
                    Net.setDoh(p)
                    hideSheet()
                    snack(if (p == Net.Doh.OFF) "Secure DNS off" else "Secure DNS: ${p.label.substringBefore(" (")}")
                })
            }
            c.addView(divider())
            val on = Net.privateDnsActive()
            c.addView(row(R.drawable.ic_globe, "Web pages: Android Private DNS",
                if (on) "On · page lookups are encrypted" else "Off · tap to turn on in Android settings") {
                hideSheet()
                val i = Intent("android.settings.PRIVATE_DNS_SETTINGS")
                runCatching { startActivity(i) }.onFailure {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)) }
                }
            })
        }
    }

    private fun showEngines() {
        showSheet(animate = false, top = true) { c ->
            c.addView(label("Search engine", 17f, R.color.text, bold = true).apply {
                setPadding(dp(14), dp(6), dp(14), dp(10))
            })
            engines.forEachIndexed { i, (name, _) ->
                val selected = i == engineIndex()
                c.addView(row(R.drawable.ic_search, name, active = selected,
                    trailing = if (selected) ImageView(this).apply {
                        setImageResource(R.drawable.ic_check)
                        imageTintList = ColorStateList.valueOf(getColor(R.color.accent))
                        setPadding(0, 0, dp(8), 0)
                    } else null
                ) {
                    prefs.edit().putInt("engine", i).apply()
                    hideSheet()
                })
            }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("Clear browsing data?")
            .setMessage("This removes history, cookies, cache and saved site data. Downloaded files are kept.")
            .setPositiveButton("Clear") { _, _ ->
                tabs.forEach { it.savedState = null; it.liveWeb?.clearHistory(); it.liveWeb?.clearCache(true) }
                CookieManager.getInstance().removeAllCookies(null)
                if (browserReady) runCatching { CookieManager.getInstance().flush() }
                WebStorage.getInstance().deleteAllData()
                history.clear()
                snack("Browsing data cleared")
                updateUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTabs(animate: Boolean = true) {
        showSheet(animate) { c ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(4), dp(6), dp(10))
                addView(label("Tabs · ${tabs.size}", 17f, R.color.text, bold = true), LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(pillButton("+  New tab", filled = true) { hideSheet(); addTab(HOME); focusUrlBar() })
            })

            tabs.forEachIndexed { i, t ->
                val url = t.pending ?: t.liveWeb?.url ?: t.savedUrl
                val isHome = url == null || url == HOME
                val title = when {
                    isHome -> "New tab"
                    !t.liveWeb?.title.isNullOrBlank() -> t.liveWeb!!.title!!
                    else -> displayUrl(url)
                }
                val close = ImageButton(this).apply {
                    setImageResource(R.drawable.ic_close)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.text2))
                    background = ripple()
                    contentDescription = "Close tab"
                    setOnClickListener {
                        closeTab(i)
                        showTabs(animate = false)
                    }
                }
                c.addView(row(
                    if (isHome) R.drawable.ic_home else R.drawable.ic_globe, title,
                    if (isHome) "Start page" else displayUrl(url), active = i == current,
                    trailing = close
                ) {
                    hideSheet(); switchTo(i)
                })
            }

            if (tabs.size > 1) {
                c.addView(divider())
                c.addView(row(R.drawable.ic_delete, "Close all tabs") {
                    hideSheet()
                    tabs.forEach { it.release(false) }
                    tabs.clear()
                    addTab(HOME)
                })
            }
        }
    }
}
