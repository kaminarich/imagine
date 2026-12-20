package com.kaminari.imagine

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToInt

sealed class VideoOutcome {
    data class Success(
        val uri: Uri,
        val width: Int,
        val height: Int,
        val frames: Long
    ) : VideoOutcome()

    data object Canceled : VideoOutcome()
    data class Failed(val message: String) : VideoOutcome()
    data class ThermalStop(val status: Int) : VideoOutcome()
}

private class VideoCanceledException : Exception("Canceled")
private class VideoThermalException(val status: Int) : Exception("Thermal status $status")

/**
 * On-device video upscale: MediaCodec decode -> ncnn Vulkan upscale -> MediaCodec
 * encode, with the audio track copied through untouched. Frames are streamed
 * through memory; nothing is written to disk until the final MP4 is muxed.
 */
object VideoUpscaler {

    private const val TAG = "VideoUpscaler"

    /** Remove partial files left behind if a previous process was killed. */
    fun cleanupStale(context: Context) {
        context.cacheDir.listFiles { f ->
            f.name.startsWith("imagine_video_") && f.name.endsWith(".mp4")
        }?.forEach { runCatching { it.delete() } }
    }

    suspend fun upscale(
        context: Context,
        uri: Uri,
        scale: Int,
        model: Engine.ModelInfo,
        shouldCancel: () -> Boolean,
        thermalStatus: () -> Int,
        onProgress: (frame: Long, total: Long, fraction: Float, etaMs: Long) -> Unit,
        onPreview: (before: Bitmap?, after: Bitmap?) -> Unit,
        onStage: (String) -> Unit = {}
    ): VideoOutcome = withContext(Dispatchers.IO) {
        try {
            Transcode(
                context, uri, scale, model,
                shouldCancel, thermalStatus, onProgress, onPreview, onStage
            ).run()
        } catch (e: VideoCanceledException) {
            VideoOutcome.Canceled
        } catch (e: VideoThermalException) {
            VideoOutcome.ThermalStop(e.status)
        } catch (e: Throwable) {
            Log.e(TAG, "Video upscale failed", e)
            VideoOutcome.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private class Transcode(
        val context: Context,
        val uri: Uri,
        val scale: Int,
        val model: Engine.ModelInfo,
        val shouldCancel: () -> Boolean,
        val thermalStatus: () -> Int,
        val onProgress: (Long, Long, Float, Long) -> Unit,
        val onPreview: (Bitmap?, Bitmap?) -> Unit,
        val onStage: (String) -> Unit
    ) {
        private var videoPfd: ParcelFileDescriptor? = null
        private var audioPfd: ParcelFileDescriptor? = null
        private var videoExtractor: MediaExtractor? = null
        private var audioExtractor: MediaExtractor? = null
        private var decoder: MediaCodec? = null
        private var encoder: MediaCodec? = null
        private var imageReader: ImageReader? = null
        private var muxer: MediaMuxer? = null

        private var muxerStarted = false
        private var videoTrack = -1
        private var audioTrack = -1
        private var videoSourceTrack = -1
        private var audioSourceTrack = -1
        private var audioBuffer: ByteBuffer? = null
        private var encoderColorFormat = 0
        private var outWidth = 0
        private var outHeight = 0
        private var frameIndex = 0L
        private var totalFrames = 0L
        private var startedAt = 0L
        private var lastVideoPts = -1L
        private var info: VideoInfo? = null

        fun run(): VideoOutcome {
            val temp = File(context.cacheDir, "imagine_video_${System.currentTimeMillis()}.mp4")
            var success = false
            try {
                if (!Engine.init(context)) {
                    throw IllegalStateException("GPU not available on this device")
                }
                val probed = VideoProbe.probe(context, uri)
                info = probed
                val preflight = VideoProbe.preflight(context, probed, scale)
                if (!preflight.ok) {
                    throw IllegalStateException(preflight.errors.joinToString(" · "))
                }
                totalFrames = probed.frameEstimate
                onStage("Opening video")
                openExtractors()
                setupMuxer(temp)
                onStage("Decoding video")
                decodeLoop()
                finishEncoder()
                stopEncoder()
                if (muxerStarted) {
                    muxer?.stop()
                    muxerStarted = false
                }
                muxer?.release()
                muxer = null
                onStage("Saving to Movies/Imagine")
                val saved = publish(temp)
                temp.delete()
                success = true
                val rotation = info?.rotation ?: 0
                val dw = if (rotation == 90 || rotation == 270) outHeight else outWidth
                val dh = if (rotation == 90 || rotation == 270) outWidth else outHeight
                return VideoOutcome.Success(saved, dw, dh, frameIndex)
            } finally {
                releaseAll()
                if (!success) temp.delete()
            }
        }

        // ── Setup ─────────────────────────────────────────────────────────

        private fun openExtractors() {
            val vp = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Cannot open video")
            videoPfd = vp
            videoExtractor = MediaExtractor().apply {
                setDataSource(vp.fileDescriptor)
                val index = findTrack(this, "video/")
                if (index < 0) throw IllegalArgumentException("No video track")
                videoSourceTrack = index
                selectTrack(index)
            }

            val ap = context.contentResolver.openFileDescriptor(uri, "r")
            if (ap != null) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(ap.fileDescriptor)
                    val index = findTrack(extractor, "audio/")
                    if (index >= 0) {
                        audioSourceTrack = index
                        extractor.selectTrack(index)
                        audioPfd = ap
                        audioExtractor = extractor
                        audioBuffer = ByteBuffer.allocateDirect(
                            extractor.getTrackFormat(index)
                                .intOr(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024)
                                .coerceAtLeast(64 * 1024)
                        )
                    } else {
                        extractor.release()
                        ap.close()
                    }
                } catch (e: Exception) {
                    extractor.release()
                    ap.close()
                    throw e
                }
            }
        }

        private fun findTrack(extractor: MediaExtractor, prefix: String): Int {
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).stringOr(MediaFormat.KEY_MIME)
                if (mime.startsWith(prefix)) return i
            }
            return -1
        }

        private fun setupMuxer(output: File) {
            val m = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val rotation = info?.rotation ?: 0
            if (rotation != 0) m.setOrientationHint(rotation)
            val audioFormat = audioExtractor?.let {
                it.getTrackFormat(audioSourceTrack)
            }
            if (audioFormat != null) {
                try {
                    audioTrack = m.addTrack(audioFormat)
                } catch (e: Exception) {
                    m.release()
                    throw IllegalStateException(
                        "Cannot copy audio (${audioFormat.stringOr(MediaFormat.KEY_MIME)}) into MP4: ${e.message}"
                    )
                }
            }
            muxer = m
        }

        private fun setupDecoder(): MediaCodec {
            val extractor = videoExtractor!!
            val format = extractor.getTrackFormat(videoSourceTrack)
            val mime = format.stringOr(MediaFormat.KEY_MIME, "video/avc")
            val w = format.intOr(MediaFormat.KEY_WIDTH).takeIf { it > 0 }
                ?: info?.codedWidth ?: throw IllegalStateException("Bad video size")
            val h = format.intOr(MediaFormat.KEY_HEIGHT).takeIf { it > 0 }
                ?: info?.codedHeight ?: throw IllegalStateException("Bad video size")
            val reader = ImageReader.newInstance(w, h, android.graphics.ImageFormat.YUV_420_888, 3)
            imageReader = reader
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, reader.surface, null, 0)
            codec.start()
            decoder = codec
            return codec
        }

        // ── Decode loop ───────────────────────────────────────────────────

        private fun decodeLoop() {
            val codec = setupDecoder()
            val reader = imageReader!!
            val bufferInfo = MediaCodec.BufferInfo()
            val extractor = videoExtractor!!
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                checkAbort()
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)
                        val size = if (buffer != null) extractor.readSampleData(buffer, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    else -> if (outIndex >= 0) {
                        val render = bufferInfo.size != 0
                        val pts = bufferInfo.presentationTimeUs
                        codec.releaseOutputBuffer(outIndex, render)
                        if (render) {
                            val image = reader.acquireNextImage()
                                ?: throw IllegalStateException("Decoder produced no image")
                            try {
                                processFrame(image, pts)
                            } finally {
                                image.close()
                            }
                        }
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        }

        private fun processFrame(image: android.media.Image, pts: Long) {
            checkAbort()
            val crop = image.cropRect
            val w = crop.width()
            val h = crop.height()
            if (w <= 0 || h <= 0) throw IllegalStateException("Empty video frame")

            val rgba = Engine.imageToRgba(image)
                ?: throw IllegalStateException("Cannot read decoder frame")
            if (frameIndex == 0L) onStage("Upscaling first frame")
            val outRgba = Engine.processRgbaFrame(context, model, rgba, w, h)
                ?: throw IllegalStateException("Upscaler failed on frame ${frameIndex + 1}")

            val ow = w * scale
            val oh = h * scale
            if (outWidth == 0) {
                outWidth = ow
                outHeight = oh
                setupEncoder(ow, oh)
            } else if (ow != outWidth || oh != outHeight) {
                throw IllegalStateException("Video size changed mid-stream")
            }

            if (frameIndex == 0L) {
                makePreview(rgba, outRgba, w, h, ow, oh)
            }

            feedEncoder(outRgba, ow, oh, pts)
            frameIndex++
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - startedAt
            val eta = if (totalFrames > frameIndex && frameIndex > 0) {
                (elapsed / frameIndex) * (totalFrames - frameIndex)
            } else -1L
            val fraction = if (totalFrames > 0) {
                (frameIndex.toFloat() / totalFrames).coerceIn(0f, 0.99f)
            } else 0f
            onProgress(frameIndex, totalFrames, fraction, eta)
        }

        private fun makePreview(
            beforeRgba: ByteArray,
            afterRgba: ByteArray,
            w: Int, h: Int, ow: Int, oh: Int
        ) {
            try {
                val rotation = info?.rotation ?: 0
                val before = downscale(rotateBitmap(rgbaToBitmap(beforeRgba, w, h), rotation), 1600)
                val after = downscale(rotateBitmap(rgbaToBitmap(afterRgba, ow, oh), rotation), 1600)
                onPreview(before, after)
            } catch (e: Throwable) {
                Log.w(TAG, "Preview generation failed", e)
            }
        }

        // ── Encode ───────────────────────────────────────────────────────

        private fun setupEncoder(w: Int, h: Int) {
            val fps = info?.fps ?: 30f
            val choice = VideoEncoder.choose(w, h, fps)
                ?: throw IllegalStateException("No H.264 encoder supports ${w}×${h} at ${fps.roundToInt()} fps")
            val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    choice.colorFormat
                )
                setInteger(MediaFormat.KEY_BIT_RATE, choice.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.roundToInt().coerceAtLeast(1))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val codec = MediaCodec.createByCodecName(choice.codecName)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            encoder = codec
            encoderColorFormat = choice.colorFormat
            startedAt = SystemClock.elapsedRealtime()
            onStage("Encoding video")
        }

        private fun feedEncoder(rgba: ByteArray, w: Int, h: Int, pts: Long) {
            val codec = encoder ?: throw IllegalStateException("Encoder not ready")
            var index = codec.dequeueInputBuffer(10_000)
            if (index < 0) {
                drainEncoder(false)
                index = codec.dequeueInputBuffer(10_000)
            }
            if (index < 0) throw IllegalStateException("Encoder input stalled")

            if (encoderColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
                val frameSize = w * h * 3 / 2
                val rawBuffer = codec.getInputBuffer(index)
                    ?: throw IllegalStateException("Encoder input buffer unavailable")
                if (rawBuffer.capacity() < frameSize) {
                    throw IllegalStateException("Encoder input buffer too small")
                }
                val image = codec.getInputImage(index)
                    ?: throw IllegalStateException("Encoder input image unavailable")
                if (!Engine.rgbaToImage(image, rgba, w, h)) {
                    throw IllegalStateException("Cannot fill encoder input image")
                }
                codec.queueInputBuffer(index, 0, frameSize, pts, 0)
            } else {
                val semi = encoderColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                val yuv = Engine.rgbaToYuv420(rgba, w, h, semi)
                    ?: throw IllegalStateException("Cannot convert frame to YUV")
                val buffer = codec.getInputBuffer(index)
                    ?: throw IllegalStateException("Encoder input buffer unavailable")
                buffer.clear()
                buffer.put(yuv)
                codec.queueInputBuffer(index, 0, yuv.size, pts, 0)
            }
            lastVideoPts = pts
            drainEncoder(false)
        }

        private fun drainEncoder(endOfStream: Boolean) {
            val codec = encoder ?: return
            var eosQueued = !endOfStream
            var idleLoops = 0
            val bufferInfo = MediaCodec.BufferInfo()
            while (true) {
                if (!eosQueued) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        codec.queueInputBuffer(
                            index, 0, 0, lastVideoPts + 1,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        eosQueued = true
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) return
                        if (++idleLoops > 6000) {
                            throw IllegalStateException("Encoder did not finish")
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleLoops = 0
                        val mux = muxer ?: throw IllegalStateException("Muxer missing")
                        videoTrack = mux.addTrack(codec.outputFormat)
                        if (!muxerStarted) {
                            mux.start()
                            muxerStarted = true
                        }
                    }
                    outIndex >= 0 -> {
                        idleLoops = 0
                        val buffer = codec.getOutputBuffer(outIndex)
                            ?: throw IllegalStateException("Encoder output buffer unavailable")
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size > 0) {
                            if (!muxerStarted) throw IllegalStateException("Muxer not started")
                            drainAudio(bufferInfo.presentationTimeUs, false)
                            buffer.position(bufferInfo.offset)
                            buffer.limit(bufferInfo.offset + bufferInfo.size)
                            muxer!!.writeSampleData(videoTrack, buffer, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        private fun finishEncoder() {
            drainEncoder(true)
            drainAudio(Long.MAX_VALUE, true)
        }

        private fun drainAudio(upToUs: Long, forceAll: Boolean) {
            val extractor = audioExtractor ?: return
            val mux = muxer ?: return
            if (audioTrack < 0 || !muxerStarted) return
            val buffer = audioBuffer ?: return
            while (true) {
                val sampleTime = extractor.sampleTime
                if (sampleTime < 0) return
                if (!forceAll && sampleTime > upToUs) return
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) return
                buffer.position(0)
                buffer.limit(size)
                val info = MediaCodec.BufferInfo().apply {
                    set(0, size, sampleTime, extractor.sampleFlags)
                }
                mux.writeSampleData(audioTrack, buffer, info)
                extractor.advance()
            }
        }

        private fun stopEncoder() {
            val codec = encoder ?: return
            runCatching { codec.stop() }
            codec.release()
            encoder = null
        }

        // ── Output ───────────────────────────────────────────────────────

        private fun publish(temp: File): Uri {
            val name = "imagine_video_${System.currentTimeMillis()}.mp4"
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Imagine")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val target = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Cannot create MediaStore entry")
                try {
                    resolver.openOutputStream(target, "w")?.use { out ->
                        temp.inputStream().use { input -> input.copyTo(out) }
                    } ?: throw IllegalStateException("Cannot open MediaStore output")
                    val done = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(target, done, null, null)
                    return target
                } catch (e: Throwable) {
                    runCatching { resolver.delete(target, null, null) }
                    throw e
                }
            }

            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                throw IllegalStateException("Storage permission is required on Android 8–9")
            }
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "Imagine"
            )
            if (!dir.exists() && !dir.mkdirs()) {
                throw IllegalStateException("Cannot create Movies/Imagine")
            }
            val dest = File(dir, name)
            temp.copyTo(dest, overwrite = true)
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                @Suppress("DEPRECATION")
                put(MediaStore.Video.Media.DATA, dest.absolutePath)
            }
            val target = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Cannot index saved video")
            return target
        }

        // ── Lifecycle ────────────────────────────────────────────────────

        private fun checkAbort() {
            if (shouldCancel()) throw VideoCanceledException()
            val status = thermalStatus()
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                throw VideoThermalException(status)
            }
        }

        private fun releaseAll() {
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            encoder = null
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            decoder = null
            runCatching { imageReader?.close() }
            imageReader = null
            if (muxerStarted) runCatching { muxer?.stop() }
            muxerStarted = false
            runCatching { muxer?.release() }
            muxer = null
            runCatching { videoExtractor?.release() }
            videoExtractor = null
            runCatching { audioExtractor?.release() }
            audioExtractor = null
            runCatching { videoPfd?.close() }
            videoPfd = null
            runCatching { audioPfd?.close() }
            audioPfd = null
        }
    }
}

private fun rgbaToBitmap(rgba: ByteArray, width: Int, height: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
    return bitmap
}
