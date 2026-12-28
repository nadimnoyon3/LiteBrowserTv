package com.lite.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Keeps downloads going while the browser is in the background or closed, with a notification that
 * shows the speed and progress. Stops by itself when nothing is downloading.
 */
class DownloadService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!update()) { stopSelf(); return }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Downloader.instance == null) Downloader(this) // started without the browser open: load the list
        HttpEngine.init(this)
        TorrentEngine.init(this)
        HlsEngine.init(this)
        channel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE_ALL) {
            Downloads.pauseAll()
        }
        val n = build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID, n)
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_STICKY
    }

    // Android 15+: background data transfers get a daily time limit. Stop cleanly; downloads carry on next time the app opens.
    override fun onTimeout(startId: Int, fgsType: Int) {
        Downloads.pauseAll(keepQueued = true)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    /** Refreshes the notification. Returns false when nothing is downloading any more. */
    private fun update(): Boolean {
        if (!Downloads.anyActive()) return false
        getSystemService(NotificationManager::class.java).notify(ID, build())
        return true
    }

    private fun build(): Notification {
        val s = Downloads.summary()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_SHOW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pause = PendingIntent.getService(this, 1,
            Intent(this, DownloadService::class.java).setAction(ACTION_PAUSE_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(s.title)
            .setContentText(s.text)
            .setProgress(1000, s.permille, s.permille < 0)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Pause all", pause).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 7
        const val ACTION_PAUSE_ALL = "com.lite.browser.PAUSE_ALL"

        fun channel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Download progress and speed"
                    setShowBadge(false)
                })
        }

        /** Makes sure the service runs while something is downloading. Safe to call often. */
        fun kick(ctx: Context) {
            if (!Downloads.anyActive()) return
            runCatching { ctx.startForegroundService(Intent(ctx, DownloadService::class.java)) }
        }
    }
}
