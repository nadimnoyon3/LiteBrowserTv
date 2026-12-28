package com.lite.browser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lite Player: the browser's built-in video and audio player, built on Media3 (ExoPlayer) with an
 * FFmpeg audio decoder so AC3 / E-AC3 / DTS soundtracks play on any phone.
 *
 * - Audio track picker (e.g. Hindi / English in dual-audio files)
 * - Subtitle picker: embedded tracks, or load an .srt / .vtt / .ass file from the phone; text size
 * - Gestures: tap = controls, double-tap left/right = -10s/+10s, double-tap centre = play/pause,
 *   swipe up/down on the right = volume, on the left = brightness, swipe sideways = seek
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_UA = "ua"
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_MIME = "mime"
        private const val REQ_SUBTITLE = 11
    }

    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager

    private lateinit var uri: Uri
    private lateinit var title: String
    private var mime = "video/*"
    private var ua: String? = null
    private var cookie: String? = null
    private var referer: String? = null
    private val sideSubs = mutableListOf<MediaItem.SubtitleConfiguration>()
    private var pendingSubLabel: String? = null
    private var subSize = 1

    private lateinit var root: FrameLayout
    private lateinit var videoBox: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var subtitleView: SubtitleView
    private lateinit var controls: FrameLayout
    private lateinit var centre: LinearLayout
    private lateinit var aspectBtn: View
    private lateinit var rotateBtn: View
    private lateinit var playBtn: ImageButton
    private lateinit var seek: SeekBar
    private lateinit var timeCur: TextView
    private lateinit var timeTotal: TextView
    private lateinit var speedBtn: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var hint: TextView
    private lateinit var audioArt: LinearLayout
    private lateinit var errorBox: LinearLayout
    private lateinit var errorDetail: TextView
    private lateinit var panel: FrameLayout
    private lateinit var level: LinearLayout
    private lateinit var levelIcon: ImageView
    private lateinit var levelFill: View
    private lateinit var levelText: TextView

    private var ready = false
    private var completed = false
    private var audioOnly = false
    private var wasPlaying = true
    private var dragging = false
    private var controlsShown = true
    private var videoW = 0
    private var videoH = 0
    private var aspectMode = 0 // 0 fit, 1 fill (crop), 2 stretch
    private var userRotated = false
    private val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    private var speedIdx = 2

    private val posPrefs by lazy { getSharedPreferences("player", Context.MODE_PRIVATE) }
    private val posKey by lazy { "p2_" + uri.toString().hashCode() }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent.data
        if (data == null || data.scheme?.lowercase() !in setOf("content", "file", "http", "https")) {
            finish(); return
        }
        uri = data
        title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: nameOf(uri)
        mime = intent.getStringExtra(EXTRA_MIME) ?: intent.type ?: mime
        ua = intent.getStringExtra(EXTRA_UA)
        cookie = intent.getStringExtra(EXTRA_COOKIE)
        referer = intent.getStringExtra(EXTRA_REFERER)
        audio = getSystemService(AudioManager::class.java)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        buildUi()
        TvUi.prepare(root)
        root.viewTreeObserver.addOnGlobalLayoutListener { TvUi.prepare(root) }
        immersive()
        startPlayer()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
    }

    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("GestureBackNavigation") // Platform dispatcher is registered on API 33+.
    override fun onBackPressed() = handleBack()

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (panel.visibility == View.VISIBLE && TvUi.moveWithin(panel, event)) return true
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> { player?.play(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { player?.pause(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-10000); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(10000); return true }
                android.view.KeyEvent.KEYCODE_MENU -> { showControls(true, false); playBtn.requestFocus(); return true }
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> {
                    if (!controlsShown && panel.visibility != View.VISIBLE) {
                        showControls(true, false); playBtn.requestFocus(); return true
                    }
                }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!controlsShown && panel.visibility != View.VISIBLE) {
                        seekBy(if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) -10000 else 10000)
                        return true
                    }
                }
                android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!controlsShown && panel.visibility != View.VISIBLE) {
                        if (getSharedPreferences("lite", 0).getBoolean("tv_dpad_brightness", true)) {
                            applyVideoBrightness(videoBrightness + if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) 0.05f else -0.05f)
                        } else { showControls(true, false); playBtn.requestFocus() }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleBack() {
        when {
            panel.visibility == View.VISIBLE -> hidePanel()
            controlsShown -> showControls(false)
            else -> finish()
        }
    }

    override fun onPause() {
        super.onPause()
        val p = player ?: return
        wasPlaying = p.playWhenReady
        p.pause()
        if (ready) savePosition()
    }

    override fun onResume() {
        super.onResume()
        immersive()
        if (wasPlaying && !completed) player?.play()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (ready) savePosition()
        player?.release()
        player = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    // ---------------------------------------------------------------- playback

    private fun startPlayer() {
        val source = uri.toString()
        val client = okhttp3.OkHttpClient.Builder()
            .followSslRedirects(false)
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val dest = request.url.toString()
                if (source.startsWith("https:", true) && !request.url.isHttps)
                    throw java.io.IOException("Insecure media request")
                val filtered = request.newBuilder().removeHeader("Cookie").removeHeader("Referer")
                RequestPrivacy.headers(source, dest, request.headers.toMap().filterKeys {
                    it.equals("Cookie", true) || it.equals("Referer", true)
                }).forEach { (k, v) -> filtered.header(k, v) }
                chain.proceed(filtered.build())
            }.build()
        val http = OkHttpDataSource.Factory(client)
        ua?.let { http.setUserAgent(it) }
        val props = HashMap<String, String>()
        cookie?.takeIf { it.isNotBlank() }?.let { props["Cookie"] = it }
        referer?.takeIf { it.isNotBlank() }?.let { props["Referer"] = it }
        if (props.isNotEmpty()) http.setDefaultRequestProperties(props)

        val renderers = DefaultRenderersFactory(this)
            // Use the phone's decoders first; fall back to FFmpeg for AC3, E-AC3, DTS, TrueHD...
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)

        val p = ExoPlayer.Builder(this, renderers)
            .setLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(10000, 25000, 1500, 2500)
                .setTargetBufferBytes(16 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false).build())
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http), extractors))
            .build()
        p.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            true, // handle audio focus: pause for calls and other apps
        )
        p.setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
        p.setVideoSurfaceView(surface)
        p.addListener(listener)
        player = p

        val saved = posPrefs.getLong(posKey, 0L)
        if (saved > 5_000) {
            p.setMediaItem(buildItem(), saved)
            handler.postDelayed({ flashHint("Resumed at ${fmt(saved)}") }, 600)
        } else {
            p.setMediaItem(buildItem())
        }
        spinner.visibility = View.VISIBLE
        p.playWhenReady = true
        p.prepare()
    }

    private fun buildItem(): MediaItem {
        val b = MediaItem.Builder().setUri(uri).setSubtitleConfigurations(sideSubs)
        val path = uri.path.orEmpty().lowercase()
        if (path.endsWith(".m3u8") || mime.contains("mpegurl")) b.setMimeType(MimeTypes.APPLICATION_M3U8)
        return b.build()
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            when (state) {
                Player.STATE_READY -> if (!ready) {
                    ready = true
                    showControls(true)
                }
                Player.STATE_ENDED -> {
                    completed = true
                    posPrefs.edit().remove(posKey).apply()
                    showControls(true, autoHide = false)
                }
            }
            updatePlayIcon()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayIcon()
            if (isPlaying) showControls(controlsShown)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width == 0 || videoSize.height == 0) return
            videoW = (videoSize.width * videoSize.pixelWidthHeightRatio).roundToInt()
            videoH = videoSize.height
            layoutVideo()
            if (!userRotated) {
                requestedOrientation = if (videoW >= videoH) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!audioOnly && tracks.groups.isNotEmpty() && !tracks.containsType(C.TRACK_TYPE_VIDEO) &&
                tracks.containsType(C.TRACK_TYPE_AUDIO)
            ) showAudioOnlyUi()
            // Select a subtitle file the person just loaded
            val label = pendingSubLabel ?: return
            val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            val target = groups.firstOrNull { g -> (0 until g.length).any { g.getTrackFormat(it).label == label } }
                ?: groups.lastOrNull() ?: return
            pendingSubLabel = null
            val idx = (0 until target.length).firstOrNull { target.getTrackFormat(it).label == label } ?: 0
            selectTrack(target, idx)
            flashHint("Subtitles: $label", 1500)
        }

        override fun onCues(cueGroup: CueGroup) = subtitleView.setCues(cueGroup.cues)

        override fun onPlayerError(error: PlaybackException) = showError(error)
    }

    private fun togglePlay() {
        val p = player ?: return
        when {
            completed || p.playbackState == Player.STATE_ENDED -> {
                p.seekTo(0); completed = false; p.play()
            }
            p.isPlaying -> p.pause()
            else -> p.play()
        }
        updatePlayIcon()
        showControls(true)
    }

    private fun seekBy(ms: Long) {
        val p = player ?: return
        val d = p.duration
        if (d == C.TIME_UNSET) return
        p.seekTo((p.currentPosition + ms).coerceIn(0, d))
        completed = false
        flashHint((if (ms > 0) "+" else "−") + "${abs(ms) / 1000}s")
    }

    private fun savePosition() {
        val p = player ?: return
        val d = p.duration
        if (d == C.TIME_UNSET || d <= 0) return
        val pos = p.currentPosition
        if (completed || pos > d - 10_000) posPrefs.edit().remove(posKey).apply()
        else posPrefs.edit().putLong(posKey, pos).apply()
    }

    private val ticker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && !dragging) {
                val d = p.duration
                if (d != C.TIME_UNSET && d > 0) {
                    seek.isEnabled = true
                    seek.max = d.toInt()
                    seek.progress = p.currentPosition.toInt()
                    seek.secondaryProgress = p.bufferedPosition.toInt()
                    timeTotal.text = fmt(d)
                } else if (ready && p.isCurrentMediaItemLive) {
                    seek.isEnabled = false
                    timeTotal.text = "LIVE"
                }
                timeCur.text = fmt(p.currentPosition)
            }
            handler.postDelayed(this, 500)
        }
    }

    // ---------------------------------------------------------------- tracks: audio & subtitles

    private fun selectTrack(group: Tracks.Group, index: Int) {
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .setTrackTypeDisabled(group.type, false)
            .build()
    }

    private fun langName(f: Format): String? {
        val l = f.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED && it != "und" } ?: return null
        val name = Locale.forLanguageTag(l).getDisplayLanguage(Locale.getDefault())
        return name.takeIf { it.isNotBlank() && !it.equals(l, ignoreCase = true) } ?: l.uppercase()
    }

    private fun trackTitle(f: Format, n: Int): String {
        val parts = listOfNotNull(langName(f), f.label?.takeIf { it.isNotBlank() }).distinct()
        return parts.joinToString(" · ").ifEmpty { "Track $n" }
    }

    private fun codecName(f: Format): String? {
        val m = listOfNotNull(f.sampleMimeType, f.codecs).joinToString(" ").lowercase()
        return when {
            "eac3" in m || "ec-3" in m -> "Dolby Digital Plus (E-AC3)"
            "ac3" in m || "ac-3" in m -> "Dolby Digital (AC3)"
            "true-hd" in m || "truehd" in m -> "Dolby TrueHD"
            "dts" in m -> "DTS"
            "mp4a" in m || "aac" in m -> "AAC"
            "audio/mpeg" in m || "mp3" in m -> "MP3"
            "opus" in m -> "Opus"
            "vorbis" in m -> "Vorbis"
            "flac" in m -> "FLAC"
            "subrip" in m -> "SRT"
            "ssa" in m -> "ASS/SSA"
            "vtt" in m -> "WebVTT"
            "pgs" in m -> "PGS (image)"
            "vobsub" in m -> "VobSub (image)"
            "ttml" in m -> "TTML"
            "608" in m || "708" in m -> "Closed captions"
            else -> null
        }
    }

    private fun channels(n: Int) = when (n) {
        Format.NO_VALUE, 0 -> null
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$n ch"
    }

    private fun showAudioTracks() {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        showPanel("Audio track") { c ->
            if (groups.isEmpty()) c.addView(panelNote("No audio tracks in this file"))
            var n = 0
            groups.forEach { g ->
                for (i in 0 until g.length) {
                    n++
                    val f = g.getTrackFormat(i)
                    val supported = g.isTrackSupported(i)
                    val sub = listOfNotNull(codecName(f), channels(f.channelCount), if (!supported) "Can't play on this phone" else null)
                        .joinToString(" · ")
                    c.addView(panelRow(trackTitle(f, n), sub, g.isTrackSelected(i), enabled = supported) {
                        selectTrack(g, i)
                        hidePanel()
                        flashHint("Audio: ${trackTitle(f, n)}", 1500)
                    })
                }
            }
        }
    }

    private fun showSubtitles() {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val off = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) ||
            groups.none { g -> (0 until g.length).any { g.isTrackSelected(it) } }
        showPanel("Subtitles") { c ->
            c.addView(panelRow("Off", null, off) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                subtitleView.setCues(emptyList())
                hidePanel()
                flashHint("Subtitles off")
            })
            var n = 0
            groups.forEach { g ->
                for (i in 0 until g.length) {
                    n++
                    val f = g.getTrackFormat(i)
                    val supported = g.isTrackSupported(i)
                    val sub = listOfNotNull(codecName(f), if (!supported) "Not supported" else null).joinToString(" · ")
                    c.addView(panelRow(trackTitle(f, n), sub, !off && g.isTrackSelected(i), enabled = supported) {
                        selectTrack(g, i)
                        hidePanel()
                        flashHint("Subtitles: ${trackTitle(f, n)}", 1500)
                    })
                }
            }
            c.addView(panelDivider())
            c.addView(panelRow("Load subtitle file…", "Pick an .srt, .vtt or .ass file from your phone", false, icon = R.drawable.ic_add) {
                hidePanel()
                @Suppress("DEPRECATION")
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                    REQ_SUBTITLE,
                )
            })
            c.addView(panelRow("Text size: " + arrayOf("Small", "Normal", "Large", "Extra large")[subSize], null, false, icon = R.drawable.ic_subtitles) {
                subSize = (subSize + 1) % 4
                applySubtitleSize()
                showSubtitles()
            })
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SUBTITLE || resultCode != RESULT_OK) return
        val subUri = data?.data ?: return
        runCatching { contentResolver.takePersistableUriPermission(subUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = nameOf(subUri)
        val type = when (name.substringAfterLast('.', "").lowercase()) {
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "vtt", "webvtt" -> MimeTypes.TEXT_VTT
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "ttml", "dfxp", "xml" -> MimeTypes.APPLICATION_TTML
            else -> {
                Toast.makeText(this, "Pick a subtitle file (.srt, .vtt, .ass or .ssa)", Toast.LENGTH_LONG).show(); return
            }
        }
        sideSubs += MediaItem.SubtitleConfiguration.Builder(subUri)
            .setMimeType(type)
            .setLabel(name)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        pendingSubLabel = name
        // Reload the same video at the same spot with the new subtitle attached
        val p = player ?: return
        val pos = p.currentPosition
        p.setMediaItem(buildItem(), pos)
        p.prepare()
        completed = false
        wasPlaying = true // keep playing once we're back from the file picker
        p.playWhenReady = true
    }

    private fun applySubtitleSize() {
        val scale = floatArrayOf(0.8f, 1f, 1.3f, 1.6f)[subSize]
        subtitleView.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * scale)
    }

    // ---------------------------------------------------------------- picker panel (dark, centred)

    private fun showPanel(heading: String, build: (LinearLayout) -> Unit) {
        handler.removeCallbacks(hideRunnable)
        panel.removeAllViews()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(8), dp(14), dp(8), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(0xFF1C1D22.toInt()) }
            addView(text(heading, 18f, bold = true).apply { setPadding(dp(14), 0, dp(14), dp(10)) })
        }
        build(card)
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(card) }
        val w = minOf(dp(440), resources.displayMetrics.widthPixels - dp(32))
        panel.addView(scroll, FrameLayout.LayoutParams(w, WRAP, Gravity.CENTER).apply { setMargins(0, dp(24), 0, dp(24)) })
        panel.visibility = View.VISIBLE
        TvUi.prepare(panel)
        panel.post { panel.getFocusables(View.FOCUS_FORWARD).firstOrNull { it.isEnabled }?.requestFocus() }
        panel.alpha = 0f
        panel.animate().alpha(1f).setDuration(150).start()
    }

    private fun hidePanel() {
        panel.animate().alpha(0f).setDuration(120).withEndAction {
            panel.visibility = View.GONE; panel.removeAllViews()
        }.start()
        showControls(true)
    }

    private fun panelRow(
        label: String, sub: String?, selected: Boolean, enabled: Boolean = true, icon: Int? = null, onClick: () -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            if (selected) GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0x22FFFFFF) } else null,
            GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.WHITE) },
        )
        alpha = if (enabled) 1f else 0.45f
        if (enabled) setOnClickListener { onClick() }
        addView(ImageView(context).apply {
            when {
                icon != null -> setImageResource(icon)
                selected -> setImageResource(R.drawable.ic_check)
            }
            imageTintList = ColorStateList.valueOf(if (selected) getColor(R.color.snack_action) else Color.WHITE)
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(16) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(label, 15f, bold = selected))
            if (!sub.isNullOrBlank()) addView(text(sub, 12.5f).apply { alpha = 0.65f })
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
    }

    private fun panelNote(s: String) = text(s, 14f).apply {
        alpha = 0.7f; setPadding(dp(14), dp(10), dp(14), dp(14))
    }

    private fun panelDivider() = View(this).apply {
        setBackgroundColor(0x22FFFFFF)
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(1)).apply { setMargins(dp(14), dp(6), dp(14), dp(6)) }
    }

    // ---------------------------------------------------------------- sizing

    private fun layoutVideo() {
        val pw = videoBox.width
        val ph = videoBox.height
        if (videoW <= 0 || videoH <= 0 || pw == 0 || ph == 0) return
        val sx = pw.toFloat() / videoW
        val sy = ph.toFloat() / videoH
        val (w, h) = when (aspectMode) {
            1 -> maxOf(sx, sy).let { (videoW * it).roundToInt() to (videoH * it).roundToInt() }
            2 -> pw to ph
            else -> minOf(sx, sy).let { (videoW * it).roundToInt() to (videoH * it).roundToInt() }
        }
        surface.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun iconButton(icon: Int, size: Int, desc: String, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF), null, GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        )
        scaleType = ImageView.ScaleType.FIT_CENTER
        val pad = size / 4
        setPadding(pad, pad, pad, pad)
        contentDescription = desc
        layoutParams = LinearLayout.LayoutParams(size, size)
        setOnClickListener { onClick(); if (panel.visibility != View.VISIBLE) showControls(true) }
    }

    private fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = maxOf(size, 17f)
        setTextColor(Color.WHITE)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun buildUi() {
        val accent = getColor(R.color.accent)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        videoBox = FrameLayout(this).apply { clipChildren = true }
        surface = SurfaceView(this)
        videoBox.addView(surface, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        videoBrightness = getSharedPreferences("lite", 0).getFloat("tv_video_brightness", 1f).coerceIn(0.05f, 1f)
        brightnessDimmer = View(this).apply {
            setBackgroundColor(Color.BLACK); alpha = 1f - videoBrightness
            isFocusable = false; isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        videoBox.addView(brightnessDimmer, FrameLayout.LayoutParams(MATCH, MATCH))
        videoBox.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutVideo() }
        root.addView(videoBox, FrameLayout.LayoutParams(MATCH, MATCH))

        subtitleView = SubtitleView(this).apply {
            setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
            setBottomPaddingFraction(0.08f)
        }
        root.addView(subtitleView, FrameLayout.LayoutParams(MATCH, MATCH))
        applySubtitleSize()

        audioArt = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 0, 0, dp(140))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_music)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(32).toFloat()
                    colors = intArrayOf(accent, 0xFFA46BFF.toInt())
                    orientation = GradientDrawable.Orientation.TL_BR
                }
                setPadding(dp(36), dp(36), dp(36), dp(36))
            }, LinearLayout.LayoutParams(dp(140), dp(140)))
            addView(text(title, 18f, bold = true).apply { gravity = Gravity.CENTER; setPadding(dp(32), dp(24), dp(32), 0) })
        }
        root.addView(audioArt, FrameLayout.LayoutParams(MATCH, MATCH))

        spinner = ProgressBar(this).apply { indeterminateTintList = ColorStateList.valueOf(Color.WHITE) }
        root.addView(spinner, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))

        hint = text("", 18f, bold = true).apply {
            maxLines = 1
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0x99000000.toInt()) }
            visibility = View.GONE
        }
        root.addView(hint, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(84) })

        // Brightness / volume level shown while swiping
        levelIcon = ImageView(this).apply { imageTintList = ColorStateList.valueOf(Color.WHITE) }
        levelFill = View(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(accent) }
        }
        val track = FrameLayout(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(0x4DFFFFFF) }
            addView(levelFill, FrameLayout.LayoutParams(MATCH, 0, Gravity.BOTTOM))
        }
        levelText = text("", 13f, bold = true).apply { gravity = Gravity.CENTER }
        level = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(14), dp(12), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(0x99000000.toInt()) }
            visibility = View.GONE
            addView(levelIcon, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(track, LinearLayout.LayoutParams(dp(8), dp(140)).apply { setMargins(0, dp(10), 0, dp(10)) })
            addView(levelText, LinearLayout.LayoutParams(dp(44), WRAP))
        }
        root.addView(level, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_VERTICAL or Gravity.START))

        controls = FrameLayout(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(12), dp(8), dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xB3000000.toInt(), 0))
            addView(iconButton(R.drawable.ic_back, dp(44), "Back") { finish() })
            addView(text(title, 16f, bold = true).apply { maxLines = 1; setPadding(dp(8), 0, dp(8), 0) }, LinearLayout.LayoutParams(0, WRAP, 1f))
            speedBtn = text("1x", 14f, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setStroke(dp(1), 0x99FFFFFF.toInt()) }
                setOnClickListener { cycleSpeed(); showControls(true) }
            }
            addView(speedBtn, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(4) })
            addView(iconButton(R.drawable.ic_audiotrack, dp(44), "Audio track") { showAudioTracks() })
            addView(iconButton(R.drawable.ic_subtitles, dp(44), "Subtitles") { showSubtitles() })
            aspectBtn = iconButton(R.drawable.ic_aspect, dp(44), "Aspect ratio") { cycleAspect() }
            rotateBtn = iconButton(R.drawable.ic_rotate, dp(44), "Rotate") { rotate() }
            addView(aspectBtn)
            addView(rotateBtn)
        }
        controls.addView(top, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        playBtn = iconButton(R.drawable.ic_pause, dp(76), "Play or pause") { togglePlay() }.apply {
            background = RippleDrawable(
                ColorStateList.valueOf(0x33FFFFFF),
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }, null
            )
        }
        centre = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(iconButton(R.drawable.ic_rewind, dp(56), "Back 10 seconds") { seekBy(-10_000) })
            addView(playBtn, LinearLayout.LayoutParams(dp(76), dp(76)).apply { setMargins(dp(36), 0, dp(36), 0) })
            addView(iconButton(R.drawable.ic_ffwd, dp(56), "Forward 10 seconds") { seekBy(10_000) })
        }
        controls.addView(centre, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))

        seek = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(0x55FFFFFF)
            secondaryProgressTintList = ColorStateList.valueOf(0x88FFFFFF.toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) timeCur.text = fmt(progress.toLong())
                }
                override fun onStartTrackingTouch(sb: SeekBar) {
                    dragging = true; showControls(true, autoHide = false)
                }
                override fun onStopTrackingTouch(sb: SeekBar) {
                    dragging = false
                    player?.seekTo(sb.progress.toLong())
                    completed = false
                    showControls(true)
                }
            })
        }
        timeCur = text("0:00", 13f)
        timeTotal = text("0:00", 13f)
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(28), dp(16), dp(18))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xB3000000.toInt(), 0))
            addView(timeCur)
            addView(seek, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(timeTotal)
        }
        controls.addView(bottom, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        root.addView(controls, FrameLayout.LayoutParams(MATCH, MATCH))

        errorDetail = text("", 12f).apply { gravity = Gravity.CENTER; alpha = 0.5f; setPadding(0, 0, 0, dp(20)) }
        errorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            setPadding(dp(32), dp(32), dp(32), dp(32))
            addView(text("Can't play this file here", 19f, bold = true).apply { gravity = Gravity.CENTER })
            addView(text("Try VLC or MX Player instead.", 14f).apply {
                gravity = Gravity.CENTER; alpha = 0.75f; setPadding(0, dp(8), 0, dp(6))
            })
            addView(errorDetail)
            addView(pill("Play in VLC", filled = true) { external(MediaApps.VLC) })
            addView(pill("Play in MX Player", filled = false) { external(MediaApps.mxPackage(this@PlayerActivity)) })
            addView(pill("Close", filled = false) { finish() })
        }
        root.addView(errorBox, FrameLayout.LayoutParams(MATCH, MATCH))

        panel = FrameLayout(this).apply {
            setBackgroundColor(0x80000000.toInt())
            visibility = View.GONE
            isClickable = true
            setOnClickListener { hidePanel() }
        }
        root.addView(panel, FrameLayout.LayoutParams(MATCH, MATCH))

        controls.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            }
            insets
        }

        val gestures = GestureDetector(this, Gestures())
        root.setOnTouchListener { _, e ->
            gestures.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) endDrag()
            true
        }
        setContentView(root)
    }

    private fun pill(label: String, filled: Boolean, onClick: () -> Unit) = text(label, 15f, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), dp(12), dp(24), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            if (filled) setColor(getColor(R.color.accent)) else setStroke(dp(1), 0x66FFFFFF)
        }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(240), WRAP).apply { topMargin = dp(10) }
    }

    private fun external(pkg: String) {
        val ok = MediaApps.play(this, pkg, uri, mime, title, ua, cookie, referer) { finish() }
        if (!ok) MediaApps.openStore(this, pkg)
    }

    private fun showAudioOnlyUi() {
        audioOnly = true
        audioArt.visibility = View.VISIBLE
        surface.visibility = View.GONE
        aspectBtn.visibility = View.GONE
        rotateBtn.visibility = View.GONE
        centre.layoutParams = FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM)
            .apply { bottomMargin = dp(110) }
        showControls(true, autoHide = false)
    }

    private fun showError(e: PlaybackException) {
        spinner.visibility = View.GONE
        controls.visibility = View.GONE
        errorDetail.text = when (e.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Network problem: couldn't reach the server."
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The server refused the request (the link may have expired)."
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> "This file format isn't supported."
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> "This phone can't decode this video."
            else -> e.errorCodeName
        }
        errorBox.visibility = View.VISIBLE
    }

    private fun updatePlayIcon() {
        val p = player
        playBtn.setImageResource(
            when {
                completed || p?.playbackState == Player.STATE_ENDED -> R.drawable.ic_replay
                p != null && p.playWhenReady -> R.drawable.ic_pause
                else -> R.drawable.ic_play
            }
        )
    }

    private val hideRunnable = Runnable { showControls(false) }

    private fun showControls(show: Boolean, autoHide: Boolean = true) {
        handler.removeCallbacks(hideRunnable)
        controlsShown = show
        controls.animate().cancel()
        if (show) {
            controls.visibility = View.VISIBLE
            controls.animate().alpha(1f).setDuration(150).start()
            val playing = player?.isPlaying == true
            if (autoHide && playing && !audioOnly) handler.postDelayed(hideRunnable, 3500)
        } else {
            controls.animate().alpha(0f).setDuration(200).withEndAction { controls.visibility = View.GONE }.start()
        }
    }

    private val hideHint = Runnable { hint.visibility = View.GONE }

    private fun flashHint(s: String, ms: Long = 800) {
        hint.text = s
        hint.visibility = View.VISIBLE
        handler.removeCallbacks(hideHint)
        handler.postDelayed(hideHint, ms)
    }

    private val hideLevel = Runnable { level.animate().alpha(0f).setDuration(200).withEndAction { level.visibility = View.GONE }.start() }

    /** The brightness (left) / volume (right) bar shown while swiping. */
    private fun showLevel(left: Boolean, icon: Int, fraction: Float) {
        level.layoutParams = FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_VERTICAL or (if (left) Gravity.START else Gravity.END))
            .apply { setMargins(dp(40), 0, dp(40), 0) }
        levelIcon.setImageResource(icon)
        val f = fraction.coerceIn(0f, 1f)
        levelFill.layoutParams = (levelFill.layoutParams as FrameLayout.LayoutParams).apply { height = (dp(140) * f).roundToInt() }
        levelText.text = "${(f * 100).roundToInt()}%"
        level.animate().cancel()
        level.alpha = 1f
        level.visibility = View.VISIBLE
        handler.removeCallbacks(hideLevel)
        handler.postDelayed(hideLevel, 900)
    }

    private fun cycleSpeed() {
        val p = player ?: return
        speedIdx = (speedIdx + 1) % speeds.size
        p.setPlaybackSpeed(speeds[speedIdx])
        val label = speeds[speedIdx].toString().removeSuffix(".0") + "x"
        speedBtn.text = label
        flashHint("Speed $label")
    }

    private fun cycleAspect() {
        aspectMode = (aspectMode + 1) % 3
        layoutVideo()
        flashHint(arrayOf("Fit to screen", "Fill (crop)", "Stretch")[aspectMode])
    }

    private fun rotate() {
        userRotated = true
        val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    // ---------------------------------------------------------------- gestures

    private enum class Drag { NONE, BRIGHTNESS, VOLUME, SEEK }

    private var drag = Drag.NONE
    private var startBrightness = 0.5f
    private var startVolume = 0
    private var startPos = 0L
    private var seekTarget = 0L

    private var videoBrightness = 1f
    private var brightnessDimmer: View? = null
    private fun currentBrightness(): Float = videoBrightness
    private fun applyVideoBrightness(value: Float) {
        videoBrightness = value.coerceIn(0.05f, 1f)
        brightnessDimmer?.alpha = 1f - videoBrightness
        getSharedPreferences("lite", 0).edit().putFloat("tv_video_brightness", videoBrightness).apply()
        showLevel(left = true, icon = R.drawable.ic_brightness, fraction = videoBrightness)
    }

    private inner class Gestures : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            drag = Drag.NONE
            startBrightness = currentBrightness()
            startVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            startPos = player?.currentPosition ?: 0L
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            showControls(!controlsShown)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val w = root.width
            when {
                e.x < w / 3f -> seekBy(-10_000)
                e.x > w * 2 / 3f -> seekBy(10_000)
                else -> togglePlay()
            }
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            val start = e1 ?: return false
            val dx = e2.x - start.x
            val dy = e2.y - start.y
            if (drag == Drag.NONE) {
                if (abs(dx) < dp(14) && abs(dy) < dp(14)) return false
                // Ignore swipes that start on the screen edges (the system's own gestures live there)
                if (start.y < dp(40) || start.y > root.height - dp(40)) return false
                drag = when {
                    abs(dy) > abs(dx) -> if (start.x < root.width / 2f) Drag.BRIGHTNESS else Drag.VOLUME
                    (player?.duration ?: C.TIME_UNSET) != C.TIME_UNSET -> Drag.SEEK
                    else -> return false
                }
            }
            val h = (root.height * 0.6f).coerceAtLeast(1f) // a swipe over 60% of the screen = full range
            when (drag) {
                Drag.BRIGHTNESS -> {
                    val b = (startBrightness - dy / h).coerceIn(0.01f, 1f)
                    applyVideoBrightness(b)
                }
                Drag.VOLUME -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val v = (startVolume - dy / h * max).roundToInt().coerceIn(0, max)
                    if (v != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                    showLevel(left = false, icon = if (v == 0) R.drawable.ic_volume_off else R.drawable.ic_volume, fraction = v / max.toFloat())
                }
                Drag.SEEK -> {
                    val d = player?.duration ?: 0L
                    val delta = (dx / root.width.coerceAtLeast(1) * 120_000).toLong()
                    seekTarget = (startPos + delta).coerceIn(0L, d)
                    val sign = if (delta >= 0) "+" else "−"
                    flashHint("$sign${abs(delta) / 1000}s  ·  ${fmt(seekTarget)} / ${fmt(d)}", 1200)
                }
                Drag.NONE -> {}
            }
            return true
        }
    }

    private fun endDrag() {
        if (drag == Drag.SEEK) {
            player?.seekTo(seekTarget)
            completed = false
            updatePlayIcon()
        }
        drag = Drag.NONE
    }

    // ---------------------------------------------------------------- helpers

    private fun fmt(ms: Long): String {
        val s = (ms.coerceAtLeast(0)) / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun nameOf(u: Uri): String {
        if (u.scheme == "content") {
            runCatching {
                contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) return c.getString(0)
                }
            }
        }
        return Uri.decode(u.lastPathSegment ?: "Video")
    }
}

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
