package com.kaminari.imagine

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * JNI bridge to Real-ESRGAN ncnn Vulkan engine.
 * Runs on-device GPU for fast, offline enhancement.
 */
object Engine {

    private const val TAG = "ImagineEngine"

    private val loaded: Boolean = try {
        System.loadLibrary("engine_jni")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.e(TAG, "Failed to load engine_jni: ${e.message}")
        false
    } catch (e: Throwable) {
        Log.e(TAG, "Failed to load engine_jni", e)
        false
    }

    /** External native methods — calling them when !loaded will throw. */
    external fun initGpu(): Boolean
    external fun gpuCount(): Int
    external fun loadModel(paramPath: String, binPath: String, scale: Int, tilesize: Int, prepadding: Int): Boolean
    external fun processImage(input: ByteArray, width: Int, height: Int, progressSink: Any?): ByteArray?
    external fun destroy()

    // Stateless colour-space helpers used by the video pipeline (engine_jni.cpp).
    external fun yuvToRgba(
        yBuffer: ByteBuffer, yOffset: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uOffset: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vOffset: Int, vRowStride: Int, vPixelStride: Int,
        width: Int, height: Int, cropLeft: Int, cropTop: Int
    ): ByteArray?

    external fun rgbaToYuv420(
        rgba: ByteArray, width: Int, height: Int, semiPlanar: Boolean
    ): ByteArray?

    external fun rgbaToImagePlanes(
        rgba: ByteArray, width: Int, height: Int,
        yBuffer: ByteBuffer, yOffset: Int, yRowStride: Int, yPixelStride: Int,
        uBuffer: ByteBuffer, uOffset: Int, uRowStride: Int, uPixelStride: Int,
        vBuffer: ByteBuffer, vOffset: Int, vRowStride: Int, vPixelStride: Int
    ): Boolean

    /** True if the native library loaded successfully. */
    val nativeAvailable: Boolean get() = loaded

    /** Model definitions matching assets/models/ file names. */
    data class ModelInfo(
        val assetParam: String,
        val assetBin: String,
        val scale: Int,
        val prepadding: Int,
        val label: String,
        /** true if file lives in repo assets; false = downloaded at build time by CI */
        val bundled: Boolean = true
    )

    val MODELS = listOf(
        ModelInfo("models/realesr-animevideov3-x2.param", "models/realesr-animevideov3-x2.bin", 2, 10, "AnimeVideo v3 ×2 (fast)"),
        ModelInfo("models/realesr-animevideov3-x3.param", "models/realesr-animevideov3-x3.bin", 3, 10, "AnimeVideo v3 ×3 (fast)"),
        ModelInfo("models/realesr-animevideov3-x4.param", "models/realesr-animevideov3-x4.bin", 4, 10, "AnimeVideo v3 ×4 (fast)"),
        ModelInfo("models/realesrgan-x4plus-anime.param", "models/realesrgan-x4plus-anime.bin", 4, 10, "Real-ESRGAN ×4 Anime (17 MB)", bundled = false),
        ModelInfo("models/realesrgan-x4plus.param", "models/realesrgan-x4plus.bin", 4, 10, "Real-ESRGAN ×4 Photo (64 MB)", bundled = false)
    )

    private var initialized = false
    private val lock = Any()
    private var loadedKey: String? = null

    /** Initialize Vulkan and extract bundled models from assets to filesDir. */
    fun init(context: Context): Boolean = synchronized(lock) {
        if (initialized) return true
        if (!nativeAvailable) return false
        return try {
            val gpuOk = initGpu()
            if (gpuOk) {
                extractBundledModels(context)
            }
            initialized = gpuOk
            gpuOk
        } catch (e: Throwable) {
            Log.e(TAG, "Engine init failed", e)
            false
        }
    }

    private fun extractBundledModels(context: Context) {
        val modelsDir = File(context.filesDir, "models")
        if (!modelsDir.exists()) modelsDir.mkdirs()
        for (m in MODELS.filter { it.bundled }) {
            copyAssetIfNeeded(context, m.assetParam, File(modelsDir, File(m.assetParam).name))
            copyAssetIfNeeded(context, m.assetBin, File(modelsDir, File(m.assetBin).name))
        }
    }

    /** Extract a CI-bundled (non-repo) model that gradle placed in assets. */
    fun ensureModelExtracted(context: Context, model: ModelInfo): Boolean {
        val modelsDir = File(context.filesDir, "models")
        if (!modelsDir.exists()) modelsDir.mkdirs()
        val p = copyAssetIfNeeded(context, model.assetParam, File(modelsDir, File(model.assetParam).name))
        val b = copyAssetIfNeeded(context, model.assetBin, File(modelsDir, File(model.assetBin).name))
        return p && b
    }

    private fun copyAssetIfNeeded(context: Context, assetPath: String, dest: File): Boolean {
        if (dest.exists() && dest.length() > 0L) return true
        return try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
            Log.i(TAG, "Extracted $assetPath -> ${dest.absolutePath} (${dest.length()} bytes)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Missing asset $assetPath: ${e.message}")
            false
        }
    }

    fun load(context: Context, model: ModelInfo): Boolean = synchronized(lock) {
        loadLocked(context, model)
    }

    /** Load [model] unless it is already resident. Caller must hold [lock]. */
    private fun loadLocked(context: Context, model: ModelInfo): Boolean {
        if (!nativeAvailable) return false
        if (!ensureModelExtracted(context, model)) return false
        val key = "${model.assetParam}|${model.assetBin}|${model.scale}|${model.prepadding}"
        if (loadedKey == key) return true
        val dir = File(context.filesDir, "models")
        return try {
            val ok = loadModel(
                File(dir, File(model.assetParam).name).absolutePath,
                File(dir, File(model.assetBin).name).absolutePath,
                model.scale, 0, model.prepadding
            )
            loadedKey = if (ok) key else null
            ok
        } catch (e: Throwable) {
            Log.e(TAG, "loadModel failed", e)
            loadedKey = null
            false
        }
    }

    /** Enhance a bitmap. Returns upscaled bitmap or null on failure. */
    fun process(bitmap: Bitmap, onProgress: (Float) -> Unit = {}): Bitmap? = synchronized(lock) {
        processBitmapLocked(bitmap, onProgress)
    }

    /** Load [model] and enhance [bitmap] without another caller swapping the model in between. */
    fun enhance(
        context: Context,
        model: ModelInfo,
        bitmap: Bitmap,
        onProgress: (Float) -> Unit = {}
    ): Bitmap? = synchronized(lock) {
        if (!loadLocked(context, model)) return null
        processBitmapLocked(bitmap, onProgress)
    }

    /** Load [model] and upscale raw RGBA bytes (video frames). */
    fun processRgbaFrame(
        context: Context,
        model: ModelInfo,
        rgba: ByteArray,
        width: Int,
        height: Int,
        onProgress: (Float) -> Unit = {}
    ): ByteArray? = synchronized(lock) {
        if (!loadLocked(context, model)) return null
        processRgbaLocked(rgba, width, height, onProgress)
    }

    fun processRgba(
        rgba: ByteArray,
        width: Int,
        height: Int,
        onProgress: (Float) -> Unit = {}
    ): ByteArray? = synchronized(lock) {
        processRgbaLocked(rgba, width, height, onProgress)
    }

    private fun processBitmapLocked(bitmap: Bitmap, onProgress: (Float) -> Unit): Bitmap? {
        val w = bitmap.width
        val h = bitmap.height
        val rgba = ByteArray(w * h * 4)
        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(rgba))
        val outBytes = processRgbaLocked(rgba, w, h, onProgress) ?: return null
        val scale = derivedScale(outBytes.size, w, h) ?: return null
        val outBitmap = Bitmap.createBitmap(w * scale, h * scale, Bitmap.Config.ARGB_8888)
        outBitmap.copyPixelsFromBuffer(ByteBuffer.wrap(outBytes))
        return outBitmap
    }

    private fun processRgbaLocked(
        rgba: ByteArray,
        width: Int,
        height: Int,
        onProgress: (Float) -> Unit
    ): ByteArray? {
        if (!nativeAvailable) return null
        if (width <= 0 || height <= 0 || rgba.size < width.toLong() * height * 4) return null

        // refuse inputs whose upscaled result would exceed ~256MB
        // (native side allocates w*h*4 in, w*h*scale^2*4 out)
        if (width.toLong() * height * 4 > 256L * 1024 * 1024) {
            Log.e(TAG, "Input too large: $width x $height")
            return null
        }

        val sink = object {
            @Suppress("unused")
            fun onProgress(fraction: Float) { onProgress(fraction) }
        }

        val outBytes = try {
            processImage(rgba, width, height, sink) ?: return null
        } catch (e: Throwable) {
            Log.e(TAG, "processImage failed", e)
            return null
        }

        if (derivedScale(outBytes.size, width, height) == null) {
            Log.e(TAG, "Unexpected output size: ${outBytes.size} for ${width}x${height}")
            return null
        }
        return outBytes
    }

    /** output size = (w*scale) * (h*scale) * 4  =>  scale = sqrt(size / (w*h*4)) */
    private fun derivedScale(outSize: Int, w: Int, h: Int): Int? {
        val rawScale = outSize.toDouble() / (w.toLong() * h * 4)
        val scale = kotlin.math.round(kotlin.math.sqrt(rawScale)).toInt()
        if (scale < 2 || w.toLong() * scale * h * scale * 4L != outSize.toLong()) return null
        return scale
    }

    // ── Video frame helpers ────────────────────────────────────────────────

    /** Convert a YUV_420_888 decoder image into tightly packed RGBA. */
    fun imageToRgba(image: Image): ByteArray? {
        val crop = image.cropRect
        val p = image.planes
        if (p.size < 3) return null
        val y = p[0]; val u = p[1]; val v = p[2]
        return yuvToRgba(
            y.buffer, y.buffer.position(), y.rowStride, y.pixelStride,
            u.buffer, u.buffer.position(), u.rowStride, u.pixelStride,
            v.buffer, v.buffer.position(), v.rowStride, v.pixelStride,
            crop.width(), crop.height(), crop.left, crop.top
        )
    }

    /** Write tightly packed RGBA into a MediaCodec input image's YUV planes. */
    fun rgbaToImage(image: Image, rgba: ByteArray, width: Int, height: Int): Boolean {
        val p = image.planes
        if (p.size < 3) return false
        val y = p[0]; val u = p[1]; val v = p[2]
        return rgbaToImagePlanes(
            rgba, width, height,
            y.buffer, y.buffer.position(), y.rowStride, y.pixelStride,
            u.buffer, u.buffer.position(), u.rowStride, u.pixelStride,
            v.buffer, v.buffer.position(), v.rowStride, v.pixelStride
        )
    }

    fun cleanup() = synchronized(lock) {
        if (nativeAvailable) runCatching { destroy() }
        loadedKey = null
        initialized = false
    }
}
