package com.kaminari.imagine

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** First decoded/upscaled frame kept in memory for the before/after slider. */
object VideoPreviewHolder {
    @Volatile var before: Bitmap? = null
    @Volatile var after: Bitmap? = null

    fun set(beforeBitmap: Bitmap?, afterBitmap: Bitmap?) {
        before = beforeBitmap
        after = afterBitmap
    }

    fun clear() {
        before = null
        after = null
    }
}

/**
 * Process-wide video job status. Terminal states are persisted so that a
 * process kill cannot silently look like success when the app is reopened.
 */
object VideoJobState {

    enum class Phase { IDLE, RUNNING, DONE, FAILED, CANCELED, INTERRUPTED }

    data class Status(
        val phase: Phase = Phase.IDLE,
        val message: String = "",
        val resultUri: String? = null,
        val outWidth: Int = 0,
        val outHeight: Int = 0,
        val frames: Long = 0,
        val frame: Long = 0,
        val totalFrames: Long = 0,
        val fraction: Float = 0f,
        val etaMs: Long = -1,
        val scale: Int = 0,
        val modelLabel: String = "",
        val sourceUri: String? = null,
        val updatedAt: Long = 0
    ) {
        val running: Boolean get() = phase == Phase.RUNNING
        val terminal: Boolean
            get() = phase == Phase.DONE || phase == Phase.FAILED ||
                phase == Phase.CANCELED || phase == Phase.INTERRUPTED
    }

    private const val PREFS = "video_job_state"

    private val _state = MutableStateFlow(Status())
    val state: StateFlow<Status> = _state.asStateFlow()

    fun begin(context: Context, sourceUri: String, scale: Int, modelLabel: String) {
        VideoPreviewHolder.clear()
        val status = Status(
            phase = Phase.RUNNING,
            message = "Preparing video…",
            scale = scale,
            modelLabel = modelLabel,
            sourceUri = sourceUri,
            updatedAt = System.currentTimeMillis()
        )
        _state.value = status
        persist(context, status)
    }

    fun progress(frame: Long, total: Long, fraction: Float, etaMs: Long) {
        val current = _state.value
        if (current.phase != Phase.RUNNING) return
        _state.value = current.copy(
            frame = frame,
            totalFrames = total,
            fraction = fraction,
            etaMs = etaMs,
            updatedAt = System.currentTimeMillis()
        )
    }

    fun message(text: String) {
        val current = _state.value
        if (current.phase != Phase.RUNNING) return
        _state.value = current.copy(message = text, updatedAt = System.currentTimeMillis())
    }

    /** Stage marker persisted immediately, so a native crash still leaves a clue. */
    fun stage(context: Context, text: String) {
        val current = _state.value
        if (current.phase != Phase.RUNNING) return
        _state.value = current.copy(message = text, updatedAt = System.currentTimeMillis())
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("lastStage", text)
                .putLong("lastStageAt", System.currentTimeMillis())
                .apply()
        }
    }

    fun finish(
        context: Context,
        phase: Phase,
        message: String,
        resultUri: String? = null,
        outWidth: Int = 0,
        outHeight: Int = 0,
        frames: Long = 0
    ) {
        val current = _state.value
        val status = current.copy(
            phase = phase,
            message = message,
            resultUri = resultUri,
            outWidth = outWidth,
            outHeight = outHeight,
            frames = if (frames > 0) frames else current.frames,
            fraction = if (phase == Phase.DONE) 1f else current.fraction,
            etaMs = -1,
            updatedAt = System.currentTimeMillis()
        )
        _state.value = status
        persist(context, status)
    }

    /** Load the last persisted state after a fresh process start. */
    fun restore(context: Context) {
        if (_state.value.phase == Phase.RUNNING) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val phase = prefs.getString("phase", null) ?: return
        val parsed = runCatching { Phase.valueOf(phase) }.getOrNull() ?: return
        if (parsed == Phase.IDLE) return
        val status = Status(
            phase = if (parsed == Phase.RUNNING) Phase.INTERRUPTED else parsed,
            message = if (parsed == Phase.RUNNING) {
                val stage = prefs.getString("lastStage", null)
                "The previous video job was interrupted by the system" +
                    (if (stage != null) " during: $stage" else "") +
                    ". No output was saved."
            } else {
                prefs.getString("message", "") ?: ""
            },
            resultUri = prefs.getString("resultUri", null),
            outWidth = prefs.getInt("outWidth", 0),
            outHeight = prefs.getInt("outHeight", 0),
            frames = prefs.getLong("frames", 0),
            scale = prefs.getInt("scale", 0),
            modelLabel = prefs.getString("modelLabel", "") ?: "",
            sourceUri = prefs.getString("sourceUri", null),
            updatedAt = prefs.getLong("updatedAt", 0)
        )
        _state.value = status
        if (parsed == Phase.RUNNING) persist(context, status)
    }

    private fun persist(context: Context, status: Status) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("phase", status.phase.name)
            .putString("message", status.message)
            .putString("resultUri", status.resultUri)
            .putInt("outWidth", status.outWidth)
            .putInt("outHeight", status.outHeight)
            .putLong("frames", status.frames)
            .putInt("scale", status.scale)
            .putString("modelLabel", status.modelLabel)
            .putString("sourceUri", status.sourceUri)
            .putLong("updatedAt", status.updatedAt)
            .apply()
    }
}
