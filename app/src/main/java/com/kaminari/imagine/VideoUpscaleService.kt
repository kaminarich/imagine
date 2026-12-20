package com.kaminari.imagine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps a video upscale alive with the screen off.
 * The actual pipeline lives in [VideoUpscaler]; this service owns progress,
 * cancellation, thermal monitoring and the wake lock.
 */
class VideoUpscaleService : Service() {

    companion object {
        private const val CHANNEL_ID = "video_upscale"
        private const val NOTIFICATION_ID = 42
        private const val TAG = "VideoUpscaleService"
        private const val ACTION_START = "com.kaminari.imagine.action.START_VIDEO"
        private const val ACTION_CANCEL = "com.kaminari.imagine.action.CANCEL_VIDEO"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_SCALE = "scale"
        private const val EXTRA_MODEL_INDEX = "model_index"

        fun start(context: Context, uri: Uri, scale: Int, modelIndex: Int) {
            val intent = Intent(context, VideoUpscaleService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URI, uri.toString())
                putExtra(EXTRA_SCALE, scale)
                putExtra(EXTRA_MODEL_INDEX, modelIndex)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, VideoUpscaleService::class.java)
                .setAction(ACTION_CANCEL)
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    @Volatile private var cancelRequested = false
    @Volatile private var thermalStatus = 0
    private var lastNotifyAt = 0L

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelRequested = true
                if (job?.isActive != true) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                VideoJobState.message("Canceling…")
                updateProgressNotification(
                    "Canceling…", VideoJobState.state.value, force = true
                )
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (job?.isActive == true) return START_NOT_STICKY
                try {
                    startForegroundNow()
                } catch (e: Throwable) {
                    Log.e(TAG, "Cannot enter foreground", e)
                    Toast.makeText(
                        this, "Cannot start video service: ${e.message}", Toast.LENGTH_LONG
                    ).show()
                    stopSelf()
                    return START_NOT_STICKY
                }
                val uri = intent.getStringExtra(EXTRA_URI)?.let(Uri::parse)
                val scale = intent.getIntExtra(EXTRA_SCALE, 0)
                val modelIndex = intent.getIntExtra(EXTRA_MODEL_INDEX, -1)
                val model = Engine.MODELS.getOrNull(modelIndex)
                if (uri == null || scale !in 2..4 || model == null || model.scale != scale) {
                    showTerminalNotification("Video upscale failed", "Invalid video job request")
                    stopSelf()
                    return START_NOT_STICKY
                }

                cancelRequested = false
                acquireWakeLock()
                registerThermalListener()
                VideoUpscaler.cleanupStale(this)
                job = scope.launch { runJob(uri, scale, model) }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runJob(uri: Uri, scale: Int, model: Engine.ModelInfo) {
        try {
        VideoJobState.begin(this, uri.toString(), scale, model.label)
        updateProgressNotification("Preparing video…", VideoJobState.state.value, force = true)
        val outcome = VideoUpscaler.upscale(
            context = this,
            uri = uri,
            scale = scale,
            model = model,
            shouldCancel = { cancelRequested },
            thermalStatus = { thermalStatus },
            onProgress = { frame, total, fraction, eta ->
                VideoJobState.progress(frame, total, fraction, eta)
                val now = SystemClock.elapsedRealtime()
                if (now - lastNotifyAt >= 500L || frame <= 1L) {
                    lastNotifyAt = now
                    updateProgressNotification(null, VideoJobState.state.value, force = false)
                }
            },
            onPreview = { before, after -> VideoPreviewHolder.set(before, after) },
            onStage = { text -> VideoJobState.stage(this, text) }
        )

        when (outcome) {
            is VideoOutcome.Success -> {
                VideoJobState.finish(
                    this, VideoJobState.Phase.DONE,
                    "Saved to Movies/Imagine",
                    outcome.uri.toString(), outcome.width, outcome.height, outcome.frames
                )
                showTerminalNotification(
                    "Video saved to Movies/Imagine",
                    "${outcome.width}×${outcome.height} · ${outcome.frames} frames"
                )
            }
            is VideoOutcome.Canceled -> {
                VideoJobState.finish(this, VideoJobState.Phase.CANCELED, "Video upscale canceled")
                runCatching {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
                }
            }
            is VideoOutcome.ThermalStop -> {
                val message = when (outcome.status) {
                    PowerManager.THERMAL_STATUS_SHUTDOWN,
                    PowerManager.THERMAL_STATUS_CRITICAL -> "Device too hot · stopped"
                    else -> "Device is hot · stopped to protect it"
                }
                VideoJobState.finish(this, VideoJobState.Phase.FAILED, message)
                showTerminalNotification("Video upscale stopped", message)
            }
            is VideoOutcome.Failed -> {
                VideoJobState.finish(this, VideoJobState.Phase.FAILED, outcome.message)
                showTerminalNotification("Video upscale failed", outcome.message)
            }
        }
        } catch (e: Throwable) {
            VideoJobState.finish(
                this, VideoJobState.Phase.FAILED,
                e.message ?: e.javaClass.simpleName
            )
            showTerminalNotification("Video upscale failed", e.message ?: "Unknown error")
        } finally {
            releaseResources()
            stopSelf()
        }
    }

    // ── Foreground / notification ────────────────────────────────────────

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Video upscaling",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Progress for on-device video upscaling"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun foregroundType(): Int =
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    private fun startForegroundNow() {
        val notification = buildNotification(
            "Upscaling video", "Preparing…", indeterminate = true, ongoing = true, showCancel = true
        )
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundType())
    }

    private fun updateProgressNotification(
        message: String?,
        status: VideoJobState.Status,
        force: Boolean
    ) {
        val text = message ?: buildString {
            append("Frame ${status.frame}")
            if (status.totalFrames > 0) append(" / ${status.totalFrames}")
            if (status.fraction > 0f) append(" · ${(status.fraction * 100).toInt()}%")
            if (status.etaMs > 0) append(" · ~${formatDuration(status.etaMs)} left")
        }
        val notification = buildNotification(
            "Upscaling video",
            text,
            indeterminate = status.totalFrames <= 0,
            ongoing = true,
            showCancel = true,
            progress = (status.fraction * 100).toInt(),
            max = 100
        )
        notifySafely(notification)
    }

    private fun showTerminalNotification(title: String, text: String) {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        val notification = buildNotification(
            title, text, indeterminate = false, ongoing = false, showCancel = false
        )
        notifySafely(notification)
    }

    private fun buildNotification(
        title: String,
        text: String,
        indeterminate: Boolean,
        ongoing: Boolean,
        showCancel: Boolean,
        progress: Int = 0,
        max: Int = 0
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, VideoUpscaleService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_imagine)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setColor(0xFF8B7CC7.toInt())
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        if (max > 0) {
            builder.setProgress(max, progress, indeterminate)
        } else if (indeterminate) {
            builder.setProgress(0, 0, true)
        }
        if (showCancel) {
            builder.addAction(0, "Cancel", cancelIntent)
        }
        return builder.build()
    }

    private fun notifySafely(notification: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (e: Throwable) {
            // POST_NOTIFICATIONS denied or OEM notification limit: the job still runs.
            Log.w(TAG, "Notification update failed", e)
        }
    }

    // ── Device state ────────────────────────────────────────────────────

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Imagine:videoUpscale")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < 29) return
        val pm = getSystemService(PowerManager::class.java)
        thermalStatus = pm.currentThermalStatus
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            thermalStatus = status
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                VideoJobState.message("Device is hot · stopping…")
            }
        }
        thermalListener = listener
        pm.addThermalStatusListener(ContextCompat.getMainExecutor(this), listener)
    }

    private fun releaseResources() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        if (Build.VERSION.SDK_INT >= 29) {
            thermalListener?.let {
                runCatching {
                    getSystemService(PowerManager::class.java).removeThermalStatusListener(it)
                }
            }
        }
        thermalListener = null
    }

    override fun onDestroy() {
        releaseResources()
        scope.cancel()
        super.onDestroy()
    }
}
