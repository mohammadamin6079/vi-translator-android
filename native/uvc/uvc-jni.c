// The app's own USB video driver (app.vitranslator.phone.card.UvcNative): a capture card that
// Android doesn't offer as a camera, read with libuvc over libusb. Android's USB host API opens the
// card (with the user's permission) and passes its file descriptor here; libusb wraps it
// (libusb_wrap_sys_device) and never scans the bus itself (LIBUSB_OPTION_NO_DEVICE_DISCOVERY: an app
// may not). Each frame the card sends goes to the Java sink as a direct ByteBuffer over libuvc's
// own buffer, valid only during the call (the Java side copies the frames it keeps).

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include <android/log.h>

#include <libusb.h>
#include <libuvc/libuvc.h>

#define TAG "UvcNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

// (the Java side's format codes: UvcFormats.Kind)
#define FMT_MJPEG 1
#define FMT_YUY2 2
#define FMT_NV12 3

typedef struct {
    libusb_context *usb;
    uvc_context_t *uvc;
    uvc_device_handle_t *dev;
    pthread_t events;
    volatile int quit;
    int streaming;
    jobject sink;     // global ref while streaming
    jmethodID onFrame;
    int format;       // FMT_*
} Card;

static JavaVM *vm;
static pthread_key_t attached;

// libuvc calls the sink from a thread of its own: attached to Java once, and detached when it ends
static void detach(void *env) {
    (void) env;
    (*vm)->DetachCurrentThread(vm);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *v, void *reserved) {
    (void) reserved;
    vm = v;
    pthread_key_create(&attached, detach);
    return JNI_VERSION_1_6;
}

static JNIEnv *env_here(void) {
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*vm)->AttachCurrentThreadAsDaemon(vm, &env, NULL) != JNI_OK) return NULL;
    pthread_setspecific(attached, env);
    return env;
}

// libusb's events (the transfers' completions), on a thread of their own: libuvc runs its own only
// for a libusb context it made itself
static void *events(void *arg) {
    Card *c = arg;
    struct timeval tv = {0, 100000};
    while (!c->quit) libusb_handle_events_timeout_completed(c->usb, &tv, NULL);
    return NULL;
}

static void frame_cb(uvc_frame_t *f, void *user) {
    Card *c = user;
    if (!c->sink || !f || !f->data || f->data_bytes == 0) return;
    // (a frame cut short: the uncompressed ones have a known size; libuvc hands over what came)
    if (c->format == FMT_YUY2 && f->data_bytes < (size_t) f->width * f->height * 2) return;
    if (c->format == FMT_NV12 && f->data_bytes < (size_t) f->width * f->height * 3 / 2) return;
    JNIEnv *env = env_here();
    if (!env) return;
    jobject buf = (*env)->NewDirectByteBuffer(env, f->data, (jlong) f->data_bytes);
    if (!buf) {
        (*env)->ExceptionClear(env);
        return;
    }
    (*env)->CallVoidMethod(env, c->sink, c->onFrame, buf, c->format, (jint) f->width, (jint) f->height);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, buf);
}

static void card_free(Card *c) {
    if (c->dev) uvc_close(c->dev);
    c->dev = NULL;
    if (c->events) {
        c->quit = 1;
        libusb_interrupt_event_handler(c->usb);
        pthread_join(c->events, NULL);
        c->events = 0;
    }
    if (c->uvc) uvc_exit(c->uvc);
    if (c->usb) libusb_exit(c->usb);
    free(c);
}

/** Opens the card behind [fd] (from UsbDeviceConnection): a handle, or a negative uvc_error_t. */
JNIEXPORT jlong JNICALL
Java_app_vitranslator_phone_card_UvcNative_open(JNIEnv *env, jclass cls, jint fd) {
    (void) env;
    (void) cls;
    Card *c = calloc(1, sizeof(Card));
    if (!c) return UVC_ERROR_NO_MEM;
    struct libusb_init_option opts[] = {{.option = LIBUSB_OPTION_NO_DEVICE_DISCOVERY}};
    int r = libusb_init_context(&c->usb, opts, 1);
    if (r != LIBUSB_SUCCESS) {
        LOGW("libusb_init_context: %s", libusb_error_name(r));
        c->usb = NULL;
        card_free(c);
        return r;
    }
    r = uvc_init(&c->uvc, c->usb);
    if (r != UVC_SUCCESS) {
        LOGW("uvc_init: %s", uvc_strerror(r));
        c->uvc = NULL;
        card_free(c);
        return r;
    }
    if (pthread_create(&c->events, NULL, events, c) != 0) {
        c->events = 0;
        card_free(c);
        return UVC_ERROR_OTHER;
    }
    r = uvc_wrap(fd, c->uvc, &c->dev);
    if (r != UVC_SUCCESS) {
        LOGW("uvc_wrap: %s", uvc_strerror(r));
        c->dev = NULL;
        card_free(c);
        return r;
    }
    LOGI("opened: UVC %x", uvc_get_spec_version(c->dev));
    return (jlong) (intptr_t) c;
}

/**
 * Starts the card's picture in one format (FMT_*), size and frame rate (0: the first it has for
 * that size); frames go to sink.onFrame(ByteBuffer, int format, int width, int height). 0, or a
 * negative uvc_error_t (the card doesn't have that mode, or the USB bandwidth isn't there).
 */
JNIEXPORT jint JNICALL
Java_app_vitranslator_phone_card_UvcNative_start(JNIEnv *env, jclass cls, jlong h, jint format, jint w, jint ht, jint fps, jobject sink) {
    (void) cls;
    Card *c = (Card *) (intptr_t) h;
    if (!c || !c->dev || c->streaming) return UVC_ERROR_INVALID_PARAM;
    enum uvc_frame_format f;
    switch (format) {
        case FMT_MJPEG: f = UVC_FRAME_FORMAT_MJPEG; break;
        case FMT_YUY2: f = UVC_FRAME_FORMAT_YUYV; break;
        case FMT_NV12: f = UVC_FRAME_FORMAT_NV12; break;
        default: return UVC_ERROR_INVALID_PARAM;
    }
    uvc_stream_ctrl_t ctrl;
    int r = uvc_get_stream_ctrl_format_size(c->dev, &ctrl, f, w, ht, fps);
    if (r != UVC_SUCCESS) {
        LOGW("no mode %d %dx%d@%d: %s", format, w, ht, fps, uvc_strerror(r));
        return r;
    }
    jclass k = (*env)->GetObjectClass(env, sink);
    c->onFrame = (*env)->GetMethodID(env, k, "onFrame", "(Ljava/nio/ByteBuffer;III)V");
    (*env)->DeleteLocalRef(env, k);
    if (!c->onFrame) return UVC_ERROR_INVALID_PARAM;
    c->sink = (*env)->NewGlobalRef(env, sink);
    c->format = format;
    r = uvc_start_streaming(c->dev, &ctrl, frame_cb, c, 0);
    if (r != UVC_SUCCESS) {
        LOGW("start %d %dx%d@%d: %s", format, w, ht, fps, uvc_strerror(r));
        (*env)->DeleteGlobalRef(env, c->sink);
        c->sink = NULL;
        return r;
    }
    c->streaming = 1;
    LOGI("streaming %d %dx%d@%d", format, w, ht, fps);
    return 0;
}

/** Stops the picture (the card stays open: another mode may be started). */
JNIEXPORT void JNICALL
Java_app_vitranslator_phone_card_UvcNative_stop(JNIEnv *env, jclass cls, jlong h) {
    (void) cls;
    Card *c = (Card *) (intptr_t) h;
    if (!c || !c->streaming) return;
    uvc_stop_streaming(c->dev);
    c->streaming = 0;
    if (c->sink) (*env)->DeleteGlobalRef(env, c->sink);
    c->sink = NULL;
}

/** Stops and lets the card go (the file descriptor stays open: the Java side closes its connection). */
JNIEXPORT void JNICALL
Java_app_vitranslator_phone_card_UvcNative_close(JNIEnv *env, jclass cls, jlong h) {
    Card *c = (Card *) (intptr_t) h;
    if (!c) return;
    Java_app_vitranslator_phone_card_UvcNative_stop(env, cls, h);
    card_free(c);
}

JNIEXPORT jstring JNICALL
Java_app_vitranslator_phone_card_UvcNative_errorName(JNIEnv *env, jclass cls, jint code) {
    (void) cls;
    return (*env)->NewStringUTF(env, uvc_strerror((uvc_error_t) code));
}
