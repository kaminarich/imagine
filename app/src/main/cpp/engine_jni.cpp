// Real-ESRGAN JNI bridge for Android (Vulkan GPU, ncnn)
// Loads models from app files, processes via GPU, returns byte buffer

#include <jni.h>
#include <string>
#include <vector>
#include <cstring>
#include <cstdint>
#include <android/log.h>

#include "realesrgan.h"

#define TAG "ImagineJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

static RealESRGAN* g_realesrgan = nullptr;
static bool g_gpu_init = false;

// Kotlin progress callback: Engine.reportProgress(float) — called per completed tile
static JavaVM* g_vm = nullptr;
static jobject g_progress_obj = nullptr;
static jmethodID g_progress_method = nullptr;

static void cache_callback(JNIEnv* env, jobject progressSink) {
    if (g_progress_obj) {
        env->DeleteGlobalRef(g_progress_obj);
        g_progress_obj = nullptr;
    }
    if (progressSink) {
        g_progress_obj = env->NewGlobalRef(progressSink);
        g_progress_method = env->GetMethodID(env->GetObjectClass(progressSink), "onProgress", "(F)V");
    } else {
        g_progress_method = nullptr;
    }
}

// called from inside RealESRGAN::process on the worker thread
static float forward_progress(float fraction) {
    if (!g_vm || !g_progress_obj || !g_progress_method) return 0.f;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return 0.f;
        attached = true;
    }
    env->CallVoidMethod(g_progress_obj, g_progress_method, (jfloat)fraction);
    if (attached) g_vm->DetachCurrentThread();
    return 0.f;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    JNIEnv* env;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK)
        return -1;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

// initialize GPU instance
extern "C" JNIEXPORT jboolean JNICALL
Java_com_kaminari_imagine_Engine_initGpu(JNIEnv* env, jobject thiz) {
    if (g_gpu_init) return JNI_TRUE;
    ncnn::create_gpu_instance();
    int gpu_count = ncnn::get_gpu_count();
    if (gpu_count <= 0) {
        LOGE("No Vulkan GPU found");
        return JNI_FALSE;
    }
    LOGI("Vulkan GPU initialized, count=%d", gpu_count);
    g_gpu_init = true;
    return JNI_TRUE;
}

// get number of vulkan devices
extern "C" JNIEXPORT jint JNICALL
Java_com_kaminari_imagine_Engine_gpuCount(JNIEnv* env, jobject thiz) {
    if (!g_gpu_init) return 0;
    return ncnn::get_gpu_count();
}

// load model from files on disk (extracted from assets by Kotlin side)
// paramPath/binPath: absolute paths. scale: model native scale.
// tilesize: 0 = auto based on GPU heap budget
extern "C" JNIEXPORT jboolean JNICALL
Java_com_kaminari_imagine_Engine_loadModel(JNIEnv* env, jobject thiz,
                                           jstring paramPath, jstring binPath,
                                           jint scale, jint tilesize, jint prepadding) {
    if (!g_gpu_init) {
        LOGE("GPU not initialized");
        return JNI_FALSE;
    }
    if (g_realesrgan) {
        delete g_realesrgan;
        g_realesrgan = nullptr;
    }

    const char* cParam = env->GetStringUTFChars(paramPath, nullptr);
    const char* cBin = env->GetStringUTFChars(binPath, nullptr);

    g_realesrgan = new RealESRGAN(ncnn::get_default_gpu_index(), false);

    // choose tile size automatically like upstream main.cpp
    int tile = tilesize;
    if (tile <= 0) {
        uint32_t heap_budget = ncnn::get_gpu_device(ncnn::get_default_gpu_index())->get_heap_budget();
        if (heap_budget > 1900) tile = 200;
        else if (heap_budget > 550) tile = 100;
        else if (heap_budget > 190) tile = 64;
        else tile = 32;
    }

    g_realesrgan->scale = scale;
    g_realesrgan->tilesize = tile;
    g_realesrgan->prepadding = prepadding;

    int ret = g_realesrgan->load(std::string(cParam), std::string(cBin));

    env->ReleaseStringUTFChars(paramPath, cParam);
    env->ReleaseStringUTFChars(binPath, cBin);

    if (ret != 0) {
        LOGE("Model load failed: %d", ret);
        delete g_realesrgan;
        g_realesrgan = nullptr;
        return JNI_FALSE;
    }
    LOGI("Model ready: scale=%d, tilesize=%d, prepadding=%d", scale, tile, prepadding);
    return JNI_TRUE;
}

// progress hook symbol from realesrgan.cpp
extern float (*realesrgan_progress_hook)(float);

// process image: RGBA byte array in, RGBA byte array out.
// progressSink: optional object with onProgress(F)V called per tile (0..1)
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_kaminari_imagine_Engine_processImage(JNIEnv* env, jobject thiz,
                                              jbyteArray input, jint width, jint height,
                                              jobject progressSink) {
    if (!g_realesrgan) {
        LOGE("Model not loaded");
        return nullptr;
    }

    jsize inLen = env->GetArrayLength(input);
    if (inLen < width * height * 4) {
        LOGE("Input too small: %d < %d", (int)inLen, width * height * 4);
        return nullptr;
    }

    jbyte* inputData = env->GetByteArrayElements(input, nullptr);
    if (!inputData) {
        LOGE("Failed to get input buffer");
        return nullptr;
    }

    const int scale = g_realesrgan->scale;
    const int64_t outW64 = (int64_t)width * scale;
    const int64_t outH64 = (int64_t)height * scale;
    const int64_t outSize64 = outW64 * outH64 * 4;
    if (outW64 > 32767 || outH64 > 32767 || outSize64 > INT32_MAX) {
        LOGE("Output too large: %lld", (long long)outSize64);
        return nullptr;
    }
    const int outW = (int)outW64;
    const int outH = (int)outH64;
    const jsize outSize = (jsize)outSize64;

    // install per-tile progress hook while processing
    cache_callback(env, progressSink);
    realesrgan_progress_hook = progressSink ? &forward_progress : nullptr;

    // Build input/output exactly like upstream main.cpp:
    //   inimage  = Mat(w, h, (void*)data, (size_t)c, c)
    //   outimage = Mat(w*scale, h*scale, (size_t)c, c)
    // with c=4 (RGBA) to keep alpha through the pipeline.
    ncnn::Mat inimage = ncnn::Mat(width, height, (void*)inputData, (size_t)4, 4);
    ncnn::Mat outimage = ncnn::Mat(outW, outH, (size_t)4, 4);

    LOGI("Processing %dx%d -> %dx%d (tile %d)", width, height, outW, outH, g_realesrgan->tilesize);
    int ret = g_realesrgan->process(inimage, outimage);

    // always detach the hook before returning
    realesrgan_progress_hook = nullptr;
    if (g_progress_obj) {
        env->DeleteGlobalRef(g_progress_obj);
        g_progress_obj = nullptr;
        g_progress_method = nullptr;
    }

    env->ReleaseByteArrayElements(input, inputData, JNI_ABORT);

    if (ret != 0) {
        LOGE("Process failed: %d", ret);
        return nullptr;
    }

    jbyteArray result = env->NewByteArray(outSize);
    if (!result) {
        LOGE("Cannot allocate output array of %d bytes", (int)outSize);
        return nullptr;
    }
    env->SetByteArrayRegion(result, 0, outSize, (const jbyte*)outimage.data);
    return result;
}

// ── YUV <-> RGBA helpers for the on-device video pipeline ────────────────
// The video path never writes decoded frames to disk: MediaCodec hands us
// YUV_420_888 planes, we convert in native code, run the same ncnn Vulkan
// upscaler, and hand RGBA straight back to the encoder's input image.

static inline uint8_t clamp_u8(int v) {
    return (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// Verify that every index the conversion will touch fits inside the direct
// buffer. A bad stride/offset must fail the call, never write out of bounds.
static bool plane_fits(JNIEnv* env, jobject buffer, jint offset, jint rowStride,
                       jint pixelStride, int width, int height) {
    if (!buffer || width <= 0 || height <= 0) return false;
    jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0) return false;
    int64_t last = (int64_t)offset
        + (int64_t)(height - 1) * rowStride
        + (int64_t)(width - 1) * pixelStride + 1;
    return last <= capacity;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_kaminari_imagine_Engine_yuvToRgba(JNIEnv* env, jobject,
                                          jobject yBuf, jint yOff, jint yRow, jint yPix,
                                          jobject uBuf, jint uOff, jint uRow, jint uPix,
                                          jobject vBuf, jint vOff, jint vRow, jint vPix,
                                          jint width, jint height,
                                          jint cropLeft, jint cropTop) {
    if (width <= 0 || height <= 0) return nullptr;
    uint8_t* yBase = (uint8_t*)env->GetDirectBufferAddress(yBuf);
    uint8_t* uBase = (uint8_t*)env->GetDirectBufferAddress(uBuf);
    uint8_t* vBase = (uint8_t*)env->GetDirectBufferAddress(vBuf);
    if (!yBase || !uBase || !vBase) return nullptr;
    if (!plane_fits(env, yBuf, yOff, yRow, yPix, cropLeft + width, cropTop + height) ||
        !plane_fits(env, uBuf, uOff, uRow, uPix, (cropLeft + width + 1) / 2, (cropTop + height + 1) / 2) ||
        !plane_fits(env, vBuf, vOff, vRow, vPix, (cropLeft + width + 1) / 2, (cropTop + height + 1) / 2)) {
        return nullptr;
    }
    const uint8_t* yPlane = yBase + yOff;
    const uint8_t* uPlane = uBase + uOff;
    const uint8_t* vPlane = vBase + vOff;

    jsize outLen = (jsize)((int64_t)width * height * 4);
    jbyteArray out = env->NewByteArray(outLen);
    if (!out) return nullptr;
    uint8_t* dstBase = (uint8_t*)env->GetPrimitiveArrayCritical(out, nullptr);
    if (!dstBase) return nullptr;
    uint8_t* dst = dstBase;

    for (int j = 0; j < height; j++) {
        const uint8_t* yp = yPlane + (size_t)(cropTop + j) * yRow + (size_t)cropLeft * yPix;
        const uint8_t* up = uPlane + (size_t)((cropTop + j) >> 1) * uRow;
        const uint8_t* vp = vPlane + (size_t)((cropTop + j) >> 1) * vRow;
        for (int i = 0; i < width; i++) {
            int yy = yp[(size_t)i * yPix];
            int uvx = (cropLeft + i) >> 1;
            int uu = up[(size_t)uvx * uPix] - 128;
            int vv = vp[(size_t)uvx * vPix] - 128;
            int c = yy - 16;
            if (c < 0) c = 0;
            int r = (298 * c + 409 * vv + 128) >> 8;
            int g = (298 * c - 100 * uu - 208 * vv + 128) >> 8;
            int b = (298 * c + 516 * uu + 128) >> 8;
            *dst++ = clamp_u8(r);
            *dst++ = clamp_u8(g);
            *dst++ = clamp_u8(b);
            *dst++ = 255;
        }
    }

    env->ReleasePrimitiveArrayCritical(out, dstBase, 0);
    return out;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_kaminari_imagine_Engine_rgbaToYuv420(JNIEnv* env, jobject,
                                             jbyteArray rgba, jint width, jint height,
                                             jboolean semiPlanar) {
    if (width <= 0 || height <= 0) return nullptr;
    jsize inLen = env->GetArrayLength(rgba);
    if ((int64_t)inLen < (int64_t)width * height * 4) return nullptr;

    const int cw = (width + 1) / 2;
    const int ch = (height + 1) / 2;
    const int64_t outLen64 = (int64_t)width * height + (int64_t)cw * ch * 2;
    jbyteArray out = env->NewByteArray((jsize)outLen64);
    if (!out) return nullptr;
    uint8_t* dst = (uint8_t*)env->GetPrimitiveArrayCritical(out, nullptr);
    if (!dst) return nullptr;
    const uint8_t* src = (const uint8_t*)env->GetByteArrayElements(rgba, nullptr);
    if (!src) {
        env->ReleasePrimitiveArrayCritical(out, dst, JNI_ABORT);
        return nullptr;
    }

    uint8_t* yOut = dst;
    uint8_t* uOut = dst + (int64_t)width * height;
    uint8_t* vOut = uOut + (int64_t)cw * ch;

    for (int j = 0; j < height; j++) {
        for (int i = 0; i < width; i++) {
            const uint8_t* p = src + ((size_t)j * width + i) * 4;
            int r = p[0], g = p[1], b = p[2];
            int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            yOut[(size_t)j * width + i] = clamp_u8(y);
            if ((i & 1) == 0 && (j & 1) == 0) {
                int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                int uvIndex = (j >> 1) * cw + (i >> 1);
                if (semiPlanar) {
                    uOut[uvIndex * 2] = clamp_u8(u);
                    uOut[uvIndex * 2 + 1] = clamp_u8(v);
                } else {
                    uOut[uvIndex] = clamp_u8(u);
                    vOut[uvIndex] = clamp_u8(v);
                }
            }
        }
    }

    env->ReleaseByteArrayElements(rgba, (jbyte*)src, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(out, dst, 0);
    return out;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_kaminari_imagine_Engine_rgbaToImagePlanes(JNIEnv* env, jobject,
                                                  jbyteArray rgba, jint width, jint height,
                                                  jobject yBuf, jint yOff, jint yRow, jint yPix,
                                                  jobject uBuf, jint uOff, jint uRow, jint uPix,
                                                  jobject vBuf, jint vOff, jint vRow, jint vPix) {
    if (width <= 0 || height <= 0) return JNI_FALSE;
    jsize inLen = env->GetArrayLength(rgba);
    if ((int64_t)inLen < (int64_t)width * height * 4) return JNI_FALSE;
    uint8_t* yBase = (uint8_t*)env->GetDirectBufferAddress(yBuf);
    uint8_t* uBase = (uint8_t*)env->GetDirectBufferAddress(uBuf);
    uint8_t* vBase = (uint8_t*)env->GetDirectBufferAddress(vBuf);
    if (!yBase || !uBase || !vBase) return JNI_FALSE;
    if (!plane_fits(env, yBuf, yOff, yRow, yPix, width, height) ||
        !plane_fits(env, uBuf, uOff, uRow, uPix, (width + 1) / 2, (height + 1) / 2) ||
        !plane_fits(env, vBuf, vOff, vRow, vPix, (width + 1) / 2, (height + 1) / 2)) {
        return JNI_FALSE;
    }
    uint8_t* yPlane = yBase + yOff;
    uint8_t* uPlane = uBase + uOff;
    uint8_t* vPlane = vBase + vOff;

    const uint8_t* src = (const uint8_t*)env->GetPrimitiveArrayCritical(rgba, nullptr);
    if (!src) return JNI_FALSE;

    for (int j = 0; j < height; j++) {
        for (int i = 0; i < width; i++) {
            const uint8_t* p = src + ((size_t)j * width + i) * 4;
            int r = p[0], g = p[1], b = p[2];
            int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            yPlane[(size_t)j * yRow + (size_t)i * yPix] = clamp_u8(y);
            if ((i & 1) == 0 && (j & 1) == 0) {
                int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                size_t uvIndex = (size_t)(j >> 1) * uRow + (size_t)(i >> 1) * uPix;
                size_t vvIndex = (size_t)(j >> 1) * vRow + (size_t)(i >> 1) * vPix;
                uPlane[uvIndex] = clamp_u8(u);
                vPlane[vvIndex] = clamp_u8(v);
            }
        }
    }

    env->ReleasePrimitiveArrayCritical(rgba, (void*)src, JNI_ABORT);
    return JNI_TRUE;
}

// cleanup
extern "C" JNIEXPORT void JNICALL
Java_com_kaminari_imagine_Engine_destroy(JNIEnv* env, jobject thiz) {
    if (g_realesrgan) {
        delete g_realesrgan;
        g_realesrgan = nullptr;
    }
    if (g_gpu_init) {
        ncnn::destroy_gpu_instance();
        g_gpu_init = false;
    }
    LOGI("Destroyed");
}
