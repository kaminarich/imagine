package com.kaminari.imagine

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Log
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

// ── Source metadata ───────────────────────────────────────────────────────

data class VideoInfo(
    val codedWidth: Int,
    val codedHeight: Int,
    val rotation: Int,
    val durationMs: Long,
    val fps: Float,
    val fpsEstimated: Boolean,
    val videoMime: String,
    val audioMime: String?,
    val audioBitrate: Int,
    val hasAudio: Boolean
) {
    val displayWidth: Int get() = if (rotation == 90 || rotation == 270) codedHeight else codedWidth
    val displayHeight: Int get() = if (rotation == 90 || rotation == 270) codedWidth else codedHeight
    val frameEstimate: Long
        get() = if (durationMs > 0 && fps > 0f) {
            (durationMs / 1000.0 * fps).toLong().coerceAtLeast(1)
        } else 0L
}

object VideoProbe {

    private const val TAG = "VideoProbe"

    fun probe(context: Context, uri: Uri): VideoInfo {
        var width = 0
        var height = 0
        var durationMs = 0L
        var fps = 0f
        var videoMime = ""
        var audioMime: String? = null
        var audioBitrate = 128_000
        var rotation = 0

        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(pfd.fileDescriptor)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.stringOr(MediaFormat.KEY_MIME, "")
                    if (mime.startsWith("video/") && videoMime.isEmpty()) {
                        videoMime = mime
                        width = format.intOr(MediaFormat.KEY_WIDTH)
                        height = format.intOr(MediaFormat.KEY_HEIGHT)
                        // MediaFormat durations are microseconds; the UI uses milliseconds.
                        durationMs = format.longOr(MediaFormat.KEY_DURATION) / 1000L
                        fps = format.floatOr(MediaFormat.KEY_FRAME_RATE)
                        if (Build.VERSION.SDK_INT >= 23 && format.containsKey(MediaFormat.KEY_ROTATION)) {
                            rotation = format.intOr(MediaFormat.KEY_ROTATION)
                        }
                    } else if (mime.startsWith("audio/") && audioMime == null) {
                        audioMime = mime
                        audioBitrate = format.intOr(MediaFormat.KEY_BIT_RATE, 128_000)
                    }
                }
            } finally {
                extractor.release()
            }
        }

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            if (width <= 0) width = retriever.metaInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            if (height <= 0) height = retriever.metaInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (durationMs <= 0) durationMs = retriever.metaInt(MediaMetadataRetriever.METADATA_KEY_DURATION).toLong()
            if (rotation == 0) rotation = retriever.metaInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            if (fps <= 0f && Build.VERSION.SDK_INT >= 23) {
                fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                    ?.toFloatOrNull() ?: 0f
            }
        } catch (e: Exception) {
            Log.w(TAG, "MetadataRetriever failed: ${e.message}")
        } finally {
            retriever.release()
        }

        if (width <= 0 || height <= 0) {
            throw IllegalArgumentException("Unsupported video: no video track found")
        }
        rotation = ((rotation % 360) + 360) % 360
        val fpsEstimated = fps <= 0f
        if (fpsEstimated) fps = 30f

        return VideoInfo(
            codedWidth = width,
            codedHeight = height,
            rotation = rotation,
            durationMs = durationMs,
            fps = fps,
            fpsEstimated = fpsEstimated,
            videoMime = videoMime.ifBlank { "video/avc" },
            audioMime = audioMime,
            audioBitrate = audioBitrate,
            hasAudio = audioMime != null
        )
    }

    /** First displayed frame, rotated and downscaled for UI. */
    fun firstFrame(context: Context, uri: Uri, maxEdge: Int = 2048): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val rotation = retriever.metaInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            var bmp = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            bmp = rotateBitmap(bmp, rotation)
            downscale(bmp, maxEdge)
        } catch (e: Exception) {
            Log.w(TAG, "firstFrame failed: ${e.message}")
            null
        } finally {
            retriever.release()
        }
    }

    fun scaleSupports(info: VideoInfo): Map<Int, ScaleSupport> =
        listOf(2, 3, 4).associateWith { scale ->
            val w = info.codedWidth * scale
            val h = info.codedHeight * scale
            if (w % 2 != 0 || h % 2 != 0) {
                ScaleSupport(scale, w, h, false, "H.264 needs even width and height", null)
            } else {
                val choice = VideoEncoder.choose(w, h, info.fps)
                if (choice == null) {
                    ScaleSupport(scale, w, h, false, "Not supported by this device's H.264 encoder", null)
                } else {
                    ScaleSupport(scale, w, h, true, null, choice)
                }
            }
        }

    fun preflight(context: Context, info: VideoInfo, scale: Int): Preflight {
        val support = scaleSupports(info)[scale]
            ?: return Preflight(scale, 0, 0, 0, null, 0, 0, listOf("Unsupported scale"), emptyList())
        val encoder = support.encoder
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (!support.supported || encoder == null) {
            errors += support.reason ?: "Scale ${scale}× is not supported"
        }

        val frames = info.frameEstimate
        val durationSec = info.durationMs / 1000.0
        val bitrate = encoder?.bitrate ?: 0
        val estimatedBytes = if (durationSec > 0) {
            (durationSec * (bitrate + info.audioBitrate) / 8.0 * 1.15).toLong()
        } else 0L

        if (encoder != null) {
            val frameBytes = info.codedWidth.toLong() * info.codedHeight * 4 +
                support.width.toLong() * support.height * 4 * 3
            val am = context.getSystemService(ActivityManager::class.java)
            val deviceMemory = am.memoryClass.toLong() * 1024 * 1024
            if (frameBytes > deviceMemory * 6 / 10) {
                errors += "Output frame is too large for this device's memory"
            }

            val storageRoot = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            val available = try {
                StatFs(storageRoot.absolutePath).availableBytes
            } catch (e: Exception) {
                0L
            }
            if (estimatedBytes > 0 && available > 0) {
                if (estimatedBytes > available * 8 / 10) {
                    errors += "Not enough free storage (need about ${formatBytes(estimatedBytes)})"
                } else if (estimatedBytes > available / 2) {
                    warnings += "Output may use ${formatBytes(estimatedBytes)} of ${formatBytes(available)} free"
                }
            }
            if (frames > 0) {
                val pixels = frames * support.width.toLong() * support.height
                if (pixels > 16_000_000_000L) {
                    warnings += "Very large job (~${frames} frames). It may take a long time and heat the phone."
                }
            }
        }
        val battery = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (battery in 0..20) warnings += "Battery is low (~$battery%). Plug in before a long video."
        if (info.fpsEstimated) warnings += "Frame rate is unknown; assuming ${info.fps.roundToInt()} fps"
        if (info.hasAudio && info.audioMime != null) {
            val mime = info.audioMime
            if (mime != "audio/mp4a-latm" && mime != "audio/mpeg" && mime != "audio/opus" && mime != "audio/amr-wb") {
                warnings += "Audio codec $mime may not be copyable into MP4"
            }
        }
        if (info.rotation != 0) warnings += "Rotation ${info.rotation}° will be preserved"

        val freeBytes = availableBytes(context)
        return Preflight(
            scale = scale,
            outWidth = support.width,
            outHeight = support.height,
            frames = frames,
            encoder = encoder,
            estimatedBytes = estimatedBytes,
            availableBytes = freeBytes,
            errors = errors,
            warnings = warnings
        )
    }

    private fun availableBytes(context: Context): Long = try {
        val root = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        StatFs(root.absolutePath).availableBytes
    } catch (e: Exception) {
        0L
    }
}

data class ScaleSupport(
    val scale: Int,
    val width: Int,
    val height: Int,
    val supported: Boolean,
    val reason: String?,
    val encoder: EncoderChoice?
)

data class Preflight(
    val scale: Int,
    val outWidth: Int,
    val outHeight: Int,
    val frames: Long,
    val encoder: EncoderChoice?,
    val estimatedBytes: Long,
    val availableBytes: Long,
    val errors: List<String>,
    val warnings: List<String>
) {
    val ok: Boolean get() = errors.isEmpty() && encoder != null
}

// ── Encoder capability selection (all limits come from the device) ───────

data class EncoderChoice(
    val codecName: String,
    val colorFormat: Int,
    val width: Int,
    val height: Int,
    val fps: Float,
    val bitrate: Int
)

object VideoEncoder {

    fun choose(width: Int, height: Int, fps: Float): EncoderChoice? {
        if (width <= 0 || height <= 0) return null
        // H.264 4:2:0 output is chroma-subsampled; reject odd sizes up front.
        if (width % 2 != 0 || height % 2 != 0) return null
        val rate = if (fps.isFinite() && fps > 0f) fps.toDouble() else 30.0
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (codec in list.codecInfos) {
            if (!codec.isEncoder) continue
            if (codec.supportedTypes.none { it.equals("video/avc", true) }) continue
            val caps = try {
                codec.getCapabilitiesForType("video/avc")
            } catch (e: Exception) {
                continue
            }
            val video = caps.videoCapabilities ?: continue
            if (!video.isSizeSupported(width, height)) continue
            if (!video.areSizeAndRateSupported(width, height, rate)) continue
            val colorFormat = pickColorFormat(caps.colorFormats) ?: continue
            val range = video.bitrateRange
            val target = (width.toLong() * height * rate * 0.12).toLong()
                .coerceIn(range.lower.toLong(), range.upper.toLong()).toInt()
            return EncoderChoice(codec.name, colorFormat, width, height, rate.toFloat(), target)
        }
        return null
    }

    private fun pickColorFormat(formats: IntArray): Int? {
        val preferred = intArrayOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        )
        return preferred.firstOrNull { p -> formats.contains(p) }
    }
}

// ── Small helpers ────────────────────────────────────────────────────────

internal fun MediaFormat.intOr(key: String, fallback: Int = 0): Int =
    if (!containsKey(key)) fallback else try {
        getInteger(key)
    } catch (e: Exception) {
        fallback
    }

internal fun MediaFormat.longOr(key: String, fallback: Long = 0L): Long =
    if (!containsKey(key)) fallback else try {
        getLong(key)
    } catch (e: Exception) {
        fallback
    }

internal fun MediaFormat.floatOr(key: String, fallback: Float = 0f): Float =
    if (!containsKey(key)) fallback else try {
        getFloat(key)
    } catch (e: Exception) {
        try {
            getInteger(key).toFloat()
        } catch (e2: Exception) {
            fallback
        }
    }

internal fun MediaFormat.stringOr(key: String, fallback: String = ""): String =
    if (!containsKey(key)) fallback else try {
        getString(key) ?: fallback
    } catch (e: Exception) {
        fallback
    }

private fun MediaMetadataRetriever.metaInt(key: Int): Int =
    extractMetadata(key)?.toIntOrNull() ?: 0

internal fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
    val normalized = ((degrees % 360) + 360) % 360
    if (normalized == 0) return src
    val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
    val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    if (out !== src) src.recycle()
    return out
}

internal fun downscale(src: Bitmap, maxEdge: Int): Bitmap {
    val longest = max(src.width, src.height)
    if (longest <= maxEdge) return src
    val ratio = maxEdge.toFloat() / longest
    val out = Bitmap.createScaledBitmap(
        src,
        (src.width * ratio).toInt().coerceAtLeast(1),
        (src.height * ratio).toInt().coerceAtLeast(1),
        true
    )
    if (out !== src) src.recycle()
    return out
}

internal fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "%.0f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000L -> "%.0f KB".format(bytes / 1_000.0)
    else -> "$bytes B"
}
