// A capture card's MJPEG frames decoded straight into a surface (libvit-jpeg.so): Android's own JPEG decoder
// (AImageDecoder, Android 11 and later, libjnigraphics) writes each picture into the surface's buffer, which the
// GPU then shows and reads (GlFrames), as the PS5's video is. No Java bitmap, nothing drawn on the main thread.
// AImageDecoder is looked up when first used: the app runs from Android 8, where it isn't there.

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#define TAG "vit-jpeg"

typedef struct AImageDecoder AImageDecoder;
typedef int (*create_fn)(const void *, size_t, AImageDecoder **);
typedef int (*format_fn)(AImageDecoder *, int32_t);
typedef int (*decode_fn)(AImageDecoder *, void *, size_t, size_t);
typedef void (*delete_fn)(AImageDecoder *);

#define ANDROID_BITMAP_FORMAT_RGBA_8888 1
#define ANDROID_IMAGE_DECODER_SUCCESS 0

static create_fn create_from_buffer;
static format_fn set_format;
static decode_fn decode_image;
static delete_fn delete_decoder;

static int load(void) {
    static int tried = 0, ok = 0;
    if (tried) return ok;
    tried = 1;
    void *lib = dlopen("libjnigraphics.so", RTLD_NOW);
    if (!lib) return 0;
    create_from_buffer = (create_fn) dlsym(lib, "AImageDecoder_createFromBuffer");
    set_format = (format_fn) dlsym(lib, "AImageDecoder_setAndroidBitmapFormat");
    decode_image = (decode_fn) dlsym(lib, "AImageDecoder_decodeImage");
    delete_decoder = (delete_fn) dlsym(lib, "AImageDecoder_delete");
    ok = create_from_buffer && set_format && decode_image && delete_decoder;
    if (!ok) __android_log_print(ANDROID_LOG_INFO, TAG, "no AImageDecoder on this Android");
    return ok;
}

JNIEXPORT jboolean JNICALL
Java_app_vitranslator_phone_card_JpegNative_available(JNIEnv *env, jclass cls) {
    return load() ? JNI_TRUE : JNI_FALSE;
}

/** The surface's window, sized for the pictures (RGBA): a handle, or 0. */
JNIEXPORT jlong JNICALL
Java_app_vitranslator_phone_card_JpegNative_attach(JNIEnv *env, jclass cls, jobject surface, jint w, jint h) {
    if (!load()) return 0;
    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (!win) return 0;
    if (ANativeWindow_setBuffersGeometry(win, w, h, WINDOW_FORMAT_RGBA_8888) != 0) {
        ANativeWindow_release(win);
        return 0;
    }
    return (jlong) (intptr_t) win;
}

/** One JPEG ([len] bytes of the direct buffer [jpeg]) decoded into the window's next buffer and shown. */
JNIEXPORT jboolean JNICALL
Java_app_vitranslator_phone_card_JpegNative_draw(JNIEnv *env, jclass cls, jlong handle, jobject jpeg, jint len) {
    ANativeWindow *win = (ANativeWindow *) (intptr_t) handle;
    const void *data = (*env)->GetDirectBufferAddress(env, jpeg);
    if (!win || !data || len <= 0) return JNI_FALSE;
    AImageDecoder *dec = NULL;
    if (create_from_buffer(data, (size_t) len, &dec) != ANDROID_IMAGE_DECODER_SUCCESS || !dec) return JNI_FALSE;
    set_format(dec, ANDROID_BITMAP_FORMAT_RGBA_8888);
    ANativeWindow_Buffer buf;
    jboolean ok = JNI_FALSE;
    if (ANativeWindow_lock(win, &buf, NULL) == 0) {
        size_t stride = (size_t) buf.stride * 4;
        ok = decode_image(dec, buf.bits, stride, stride * (size_t) buf.height) == ANDROID_IMAGE_DECODER_SUCCESS;
        ANativeWindow_unlockAndPost(win);
    }
    delete_decoder(dec);
    return ok;
}

JNIEXPORT void JNICALL
Java_app_vitranslator_phone_card_JpegNative_detach(JNIEnv *env, jclass cls, jlong handle) {
    ANativeWindow *win = (ANativeWindow *) (intptr_t) handle;
    if (win) ANativeWindow_release(win);
}
