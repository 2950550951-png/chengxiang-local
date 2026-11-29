#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <net.h>
#include <gpu.h>
#include <string>
#include <vector>
#include <algorithm>
#include <cmath>

#define LOG_TAG "CxNcnn"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct Session {
    ncnn::Net net;
    std::string input_name;
    std::string output_name;
    bool gpu = false;
};

static ncnn::Mat rgb_from_bitmap(const uint32_t* pixels, int stride, int w, int h,
                                 int x0, int y0, int tw, int th) {
    ncnn::Mat in(tw, th, 3);
    for (int c = 0; c < 3; ++c) {
        float* row = in.channel(c);
        for (int y = 0; y < th; ++y) {
            const uint32_t* src = pixels + (size_t)(y0 + y) * stride + x0;
            for (int x = 0; x < tw; ++x) {
                uint32_t p = src[x];
                int v = (c == 0) ? ((p >> 16) & 255) : (c == 1) ? ((p >> 8) & 255) : (p & 255);
                row[y * tw + x] = v / 255.0f;
            }
        }
    }
    return in;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_chengxiang_local_engine_NcnnEngine_nativeCreate(
        JNIEnv* env, jobject, jstring param_path, jstring bin_path,
        jstring input_name, jstring output_name, jboolean use_gpu, jint threads) {
    const char* p = env->GetStringUTFChars(param_path, nullptr);
    const char* b = env->GetStringUTFChars(bin_path, nullptr);
    const char* in = env->GetStringUTFChars(input_name, nullptr);
    const char* out = env->GetStringUTFChars(output_name, nullptr);
    auto* s = new Session();
    s->input_name = in;
    s->output_name = out;
    s->gpu = use_gpu && ncnn::get_gpu_count() > 0;
    s->net.opt.use_vulkan_compute = s->gpu;
    s->net.opt.num_threads = threads > 0 ? threads : 4;
    s->net.opt.use_fp16_packed = true;
    s->net.opt.use_fp16_storage = true;
    s->net.opt.use_fp16_arithmetic = true;
    int rc = s->net.load_param(p);
    if (rc == 0) rc = s->net.load_model(b);
    env->ReleaseStringUTFChars(param_path, p);
    env->ReleaseStringUTFChars(bin_path, b);
    env->ReleaseStringUTFChars(input_name, in);
    env->ReleaseStringUTFChars(output_name, out);
    if (rc != 0) {
        LOGE("load failed rc=%d", rc);
        delete s;
        return 0;
    }
    return (jlong)(uintptr_t)s;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_chengxiang_local_engine_NcnnEngine_nativeUpscale(
        JNIEnv* env, jobject, jlong handle, jobject input, jobject output,
        jint scale, jint tile_size) {
    if (!handle) return JNI_FALSE;
    auto* s = (Session*)(uintptr_t)handle;
    AndroidBitmapInfo src_info{}, dst_info{};
    if (AndroidBitmap_getInfo(env, input, &src_info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        AndroidBitmap_getInfo(env, output, &dst_info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (src_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        dst_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;
    void* src_pixels = nullptr;
    void* dst_pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, input, &src_pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, output, &dst_pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, input);
        return JNI_FALSE;
    }
    const int w = (int)src_info.width, h = (int)src_info.height;
    const int outw = (int)dst_info.width, outh = (int)dst_info.height;
    const int stride = (int)(src_info.stride / 4);
    const int out_stride = (int)(dst_info.stride / 4);
    auto* src = (const uint32_t*)src_pixels;
    auto* dst = (uint32_t*)dst_pixels;
    int tile = tile_size > 0 ? tile_size : 256;
    const int pad = 16;
    bool ok = true;
    for (int oy = 0; oy < h && ok; oy += tile) {
        for (int ox = 0; ox < w && ok; ox += tile) {
            int tw = std::min(tile, w - ox);
            int th = std::min(tile, h - oy);
            int sx0 = std::max(0, ox - pad), sy0 = std::max(0, oy - pad);
            int sx1 = std::min(w, ox + tw + pad), sy1 = std::min(h, oy + th + pad);
            int sw = sx1 - sx0, sh = sy1 - sy0;
            ncnn::Mat in = rgb_from_bitmap(src, stride, w, h, sx0, sy0, sw, sh);
            ncnn::Extractor ex = s->net.create_extractor();
            ex.input(s->input_name.c_str(), in);
            ncnn::Mat out;
            if (ex.extract(s->output_name.c_str(), out) != 0) { ok = false; break; }
            ncnn::Mat unpacked;
            if (out.elempack != 1) ncnn::convert_packing(out, unpacked, 1);
            const ncnn::Mat& res = out.elempack == 1 ? out : unpacked;
            // The model has a fixed native scale (e.g. Real-ESRGAN is 4x).
            // The output bitmap may ask for a smaller target scale. Never
            // allocate a full native 4x bitmap for a 2x request.
            int native_scale = std::max(1, res.w / std::max(1, sw));
            int copy_w = tw * scale, copy_h = th * scale;
            int base_nx = (ox - sx0) * native_scale;
            int base_ny = (oy - sy0) * native_scale;
            for (int c = 0; c < 3; ++c) {
                const float* row = res.channel(c);
                for (int y = 0; y < copy_h; ++y) {
                    uint32_t* drow = dst + (size_t)(oy * scale + y) * out_stride + ox * scale;
                    int ny = base_ny + (y * native_scale) / std::max(1, scale);
                    const float* srow = row + (size_t)ny * res.w;
                    for (int x = 0; x < copy_w; ++x) {
                        int nx = base_nx + (x * native_scale) / std::max(1, scale);
                        float v = srow[nx];
                        int iv = (int)std::lround(std::min(1.0f, std::max(0.0f, v)) * 255.0f);
                        if (c == 0) drow[x] = (drow[x] & 0xFF00FFFFu) | ((uint32_t)iv << 16) | 0xFF000000u;
                        else if (c == 1) drow[x] = (drow[x] & 0xFFFF00FFu) | ((uint32_t)iv << 8) | 0xFF000000u;
                        else drow[x] = (drow[x] & 0xFFFFFF00u) | (uint32_t)iv | 0xFF000000u;
                    }
                }
            }
        }
    }
    AndroidBitmap_unlockPixels(env, input);
    AndroidBitmap_unlockPixels(env, output);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_chengxiang_local_engine_NcnnEngine_nativeRelease(JNIEnv*, jobject, jlong handle) {
    if (handle) delete (Session*)(uintptr_t)handle;
}
