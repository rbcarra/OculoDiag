/*
 * Ponte JNI entre o OculoDiag (Kotlin) e o libuvc.
 *
 * O Android não dá aos apps acesso a /dev/video*: a câmera UVC é aberta pelo
 * UsbManager (com a permissão do usuário) e o descritor de arquivo é passado
 * para cá; o libuvc conversa com ela direto pelo usbfs (uvc_wrap), sem root.
 *
 * Um contexto libusb para o app inteiro, com uma thread de eventos própria.
 * Cada quadro MJPEG chega numa thread do libuvc (uma por câmera) e é entregue
 * ao Kotlin como byte[] + instante de chegada (CLOCK_MONOTONIC, o mesmo
 * relógio do System.nanoTime()).
 */
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <android/log.h>
#include <libusb.h>
#include <libuvc/libuvc.h>

#define TAG "oculouvc"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM *g_vm;
static pthread_key_t g_env_key;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static libusb_context *g_usb;
static uvc_context_t *g_uvc;
static pthread_t g_evt_thread;
static volatile int g_evt_run;

typedef struct {
    uvc_device_handle_t *devh;
    jobject cb;            /* referência global ao UvcCallback */
    jmethodID on_frame;
    volatile int streaming;
} cam_t;

/* ── threads ──────────────────────────────────────────────────────────── */

static void detach_thread(void *env) {
    (void) env;
    (*g_vm)->DetachCurrentThread(g_vm);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_vm = vm;
    pthread_key_create(&g_env_key, detach_thread);
    return JNI_VERSION_1_6;
}

static JNIEnv *thread_env(void) {
    JNIEnv *env = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK)
        return env;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != 0)
        return NULL;
    pthread_setspecific(g_env_key, env);   /* desanexa quando a thread terminar */
    return env;
}

static void *event_loop(void *arg) {
    (void) arg;
    while (g_evt_run) {
        struct timeval tv = {0, 100000};
        libusb_handle_events_timeout_completed(g_usb, &tv, NULL);
    }
    return NULL;
}

static int ensure_context(void) {
    int ok = 1;
    pthread_mutex_lock(&g_lock);
    if (g_usb == NULL) {
        /* sem varrer /dev/bus/usb: o Android não deixa; os aparelhos chegam
           pelo descritor do UsbManager */
        struct libusb_init_option opt[1];
        memset(opt, 0, sizeof(opt));
        opt[0].option = LIBUSB_OPTION_NO_DEVICE_DISCOVERY;
        int r = libusb_init_context(&g_usb, opt, 1);
        if (r < 0) {
            LOGE("libusb_init_context: %s", libusb_error_name(r));
            g_usb = NULL;
            ok = 0;
        } else if (uvc_init(&g_uvc, g_usb) < 0) {
            LOGE("uvc_init falhou");
            libusb_exit(g_usb);
            g_usb = NULL;
            ok = 0;
        } else {
            g_evt_run = 1;
            pthread_create(&g_evt_thread, NULL, event_loop, NULL);
        }
    }
    pthread_mutex_unlock(&g_lock);
    return ok;
}

/* ── quadros ──────────────────────────────────────────────────────────── */

static void frame_cb(uvc_frame_t *f, void *ptr) {
    cam_t *c = (cam_t *) ptr;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    if (!c->streaming || f->data_bytes == 0)
        return;
    JNIEnv *env = thread_env();
    if (env == NULL)
        return;
    jsize n = (jsize) f->data_bytes;
    jbyteArray arr = (*env)->NewByteArray(env, n);
    if (arr == NULL) {
        (*env)->ExceptionClear(env);
        return;
    }
    (*env)->SetByteArrayRegion(env, arr, 0, n, (const jbyte *) f->data);
    jlong t_arrival = (jlong) now.tv_sec * 1000000000LL + now.tv_nsec;
    jlong t_drv = (jlong) f->capture_time_finished.tv_sec * 1000000000LL + f->capture_time_finished.tv_nsec;
    (*env)->CallVoidMethod(env, c->cb, c->on_frame, arr, t_arrival, t_drv, (jint) f->sequence);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, arr);
}

/* FPS que a câmera aceita em MJPEG w×h, do maior para o menor (até 32). */
static int supported_fps(uvc_device_handle_t *devh, int w, int h, int *out, int *def_fps) {
    int n = 0;
    *def_fps = 0;
    const uvc_format_desc_t *fmt;
    for (fmt = uvc_get_format_descs(devh); fmt; fmt = fmt->next) {
        if (fmt->bDescriptorSubtype != UVC_VS_FORMAT_MJPEG)
            continue;
        const uvc_frame_desc_t *fr;
        for (fr = fmt->frame_descs; fr; fr = fr->next) {
            if (fr->wWidth != w || fr->wHeight != h)
                continue;
            if (fr->dwDefaultFrameInterval)
                *def_fps = (int) (10000000 / fr->dwDefaultFrameInterval);
            if (fr->intervals) {
                for (uint32_t *iv = fr->intervals; *iv && n < 32; ++iv)
                    out[n++] = (int) (10000000 / *iv);
            } else if (fr->dwMinFrameInterval && n < 32) {
                out[n++] = (int) (10000000 / fr->dwMinFrameInterval);
                if (fr->dwMaxFrameInterval && n < 32)
                    out[n++] = (int) (10000000 / fr->dwMaxFrameInterval);
            }
        }
    }
    /* ordena decrescente */
    for (int i = 0; i < n; i++)
        for (int j = i + 1; j < n; j++)
            if (out[j] > out[i]) { int t = out[i]; out[i] = out[j]; out[j] = t; }
    return n;
}

/* ── JNI ──────────────────────────────────────────────────────────────── */

JNIEXPORT jlong JNICALL
Java_br_oculodiag_UvcNative_open(JNIEnv *env, jclass cls, jint fd) {
    (void) env; (void) cls;
    if (!ensure_context())
        return 0;
    cam_t *c = calloc(1, sizeof(cam_t));
    uvc_error_t r = uvc_wrap(fd, g_uvc, &c->devh);
    if (r < 0) {
        LOGE("uvc_wrap: %s", uvc_strerror(r));
        free(c);
        return 0;
    }
    return (jlong) (intptr_t) c;
}

/* Devolve o FPS negociado (>0) ou um código de erro do libuvc (<0).
   fps <= 0: o padrão da câmera para esse tamanho. */
JNIEXPORT jint JNICALL
Java_br_oculodiag_UvcNative_start(JNIEnv *env, jclass cls, jlong handle, jint w, jint h, jint fps,
                                  jobject cb) {
    (void) cls;
    cam_t *c = (cam_t *) (intptr_t) handle;
    if (c == NULL)
        return UVC_ERROR_INVALID_PARAM;
    int cand[32], def_fps;
    int n = supported_fps(c->devh, w, h, cand, &def_fps);
    if (n == 0)
        return UVC_ERROR_INVALID_MODE;   /* sem MJPEG nesse tamanho */

    /* ordem de tentativa: o pedido (se existe), o maior <= pedido, os demais */
    int order[33], m = 0;
    int want = fps > 0 ? fps : (def_fps > 0 ? def_fps : cand[0]);
    for (int i = 0; i < n; i++) if (cand[i] == want) { order[m++] = want; break; }
    for (int i = 0; i < n; i++) if (cand[i] <= want && (m == 0 || cand[i] != order[0])) order[m++] = cand[i];
    for (int i = 0; i < n; i++) if (cand[i] > want) order[m++] = cand[i];

    uvc_stream_ctrl_t ctrl;
    uvc_error_t r = UVC_ERROR_INVALID_MODE;
    int chosen = 0;
    for (int i = 0; i < m && r < 0; i++) {
        if (order[i] <= 0)
            continue;
        r = uvc_get_stream_ctrl_format_size(c->devh, &ctrl, UVC_FRAME_FORMAT_MJPEG, w, h, order[i]);
        if (r >= 0)
            chosen = order[i];
    }
    if (r < 0)
        return r;

    jclass k = (*env)->GetObjectClass(env, cb);
    c->on_frame = (*env)->GetMethodID(env, k, "onFrame", "([BJJI)V");
    if (c->on_frame == NULL)
        return UVC_ERROR_OTHER;
    if (c->cb)
        (*env)->DeleteGlobalRef(env, c->cb);
    c->cb = (*env)->NewGlobalRef(env, cb);
    c->streaming = 1;
    r = uvc_start_streaming(c->devh, &ctrl, frame_cb, c, 0);
    if (r < 0) {
        c->streaming = 0;
        LOGE("uvc_start_streaming: %s", uvc_strerror(r));
        return r;
    }
    LOGI("streaming %dx%d MJPEG a %d fps (pedido %d)", w, h, chosen, fps);
    return chosen;
}

JNIEXPORT void JNICALL
Java_br_oculodiag_UvcNative_stop(JNIEnv *env, jclass cls, jlong handle) {
    (void) env; (void) cls;
    cam_t *c = (cam_t *) (intptr_t) handle;
    if (c == NULL)
        return;
    c->streaming = 0;
    uvc_stop_streaming(c->devh);
}

JNIEXPORT void JNICALL
Java_br_oculodiag_UvcNative_close(JNIEnv *env, jclass cls, jlong handle) {
    (void) cls;
    cam_t *c = (cam_t *) (intptr_t) handle;
    if (c == NULL)
        return;
    c->streaming = 0;
    uvc_stop_streaming(c->devh);
    uvc_close(c->devh);
    if (c->cb)
        (*env)->DeleteGlobalRef(env, c->cb);
    free(c);
}

/* Formatos MJPEG da câmera, para diagnóstico: "640x480@30,25 320x240@120 ..." */
JNIEXPORT jstring JNICALL
Java_br_oculodiag_UvcNative_describe(JNIEnv *env, jclass cls, jlong handle) {
    (void) cls;
    cam_t *c = (cam_t *) (intptr_t) handle;
    char buf[1024];
    size_t len = 0;
    buf[0] = 0;
    if (c != NULL) {
        const uvc_format_desc_t *fmt;
        for (fmt = uvc_get_format_descs(c->devh); fmt; fmt = fmt->next) {
            if (fmt->bDescriptorSubtype != UVC_VS_FORMAT_MJPEG)
                continue;
            const uvc_frame_desc_t *fr;
            for (fr = fmt->frame_descs; fr && len < sizeof(buf) - 64; fr = fr->next) {
                int cand[32], def_fps;
                int n = supported_fps(c->devh, fr->wWidth, fr->wHeight, cand, &def_fps);
                len += snprintf(buf + len, sizeof(buf) - len, "%s%dx%d@%d", len ? " " : "",
                                fr->wWidth, fr->wHeight, n ? cand[0] : 0);
            }
        }
    }
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jstring JNICALL
Java_br_oculodiag_UvcNative_strerror(JNIEnv *env, jclass cls, jint code) {
    (void) cls;
    return (*env)->NewStringUTF(env, uvc_strerror((uvc_error_t) code));
}
