package com.shosho.videodownloader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Lightweight foreground service used during active downloads and video exports so Android
 * keeps the worker alive across app switching and screen locks, with an explicit Cancel action.
 */
class ExportForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                WorkspaceController.cancelActiveJob()
                stopSelfSafely()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopSelfSafely()
                return START_NOT_STICKY
            }
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Processing video"
                val detail = intent?.getStringExtra(EXTRA_DETAIL) ?: "Working…"
                val percent = intent?.getIntExtra(EXTRA_PERCENT, -1) ?: -1
                val notification = buildNotification(title, detail, percent)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                } catch (_: Exception) {
                    // Android 13+ may refuse foreground notification if permission/background restrictions apply.
                    // The job still continues in the Application-scoped WorkspaceController.
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android gives only a few seconds to stop after its background time budget expires.
        // Cancellation stops the subprocess and PDF writer; do not wait for worker cleanup here.
        try {
            WorkspaceController.appendLog("Android background processing time limit reached; cancelling active work.")
            WorkspaceController.cancelActiveJob()
        } finally {
            stopSelfSafely()
        }
    }

    private fun stopSelfSafely() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Video processing",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shows progress while downloading, trimming, compressing, saving frames or transcribing."
                }
                mgr.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(title: String, detail: String, percent: Int) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (percent in 0..100) setProgress(100, percent, false)
                else setProgress(100, 0, true)
            }
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    1,
                    Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancel",
                PendingIntent.getService(
                    this,
                    2,
                    Intent(this, ExportForegroundService::class.java).apply { action = ACTION_CANCEL },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

    companion object {
        private const val CHANNEL_ID = "shosho_video_jobs"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_START_OR_UPDATE = "com.shosho.videodownloader.action.JOB_UPDATE"
        const val ACTION_STOP = "com.shosho.videodownloader.action.JOB_STOP"
        const val ACTION_CANCEL = "com.shosho.videodownloader.action.JOB_CANCEL"
        const val EXTRA_TITLE = "title"
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_PERCENT = "percent"

        fun update(context: Context, title: String, detail: String, percent: Int = -1) {
            val app = context.applicationContext
            val intent = Intent(app, ExportForegroundService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PERCENT, percent)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            // Cleanup must not create a new service after a timeout already stopped it.
            runCatching { app.stopService(Intent(app, ExportForegroundService::class.java)) }
        }
    }
}
