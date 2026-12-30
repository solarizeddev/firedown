/*
 * Drives the REAL downloader.c (compiled from app/src, never copied) through
 * its JNI entry points with a stub JNIEnv / JavaVM, on a host build of the
 * FFmpeg version the app pins.
 *
 * usage: driver <out.mp4> <url> [<url2>]
 *   STOP_AFTER_MS=n  stop() after n ms, as a user's Finish does (a live
 *                    playlist never ends by itself)
 *
 * Prints one key=value line per fact: the start() return, the progress
 * callbacks (how many, the highest value against its total, how many sat at
 * or above 100% / 99% before the closing one, any step back), started /
 * finished calls.
 */
#include <jni.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "helpers.h"
#include "downloader.h"

/* downloader.c, utils.c and helpers.c are linked as they are; helpers.c's
 * lookups go through the stub JNIEnv below (a method id IS its name, so
 * CallVoidMethod can tell the callbacks apart). */

/* --- fake objects --------------------------------------------------------- */

struct FakeObject { jlong native; };
struct FakeArray { int n; const void *items; };

static struct FakeObject g_obj;

static long g_progress_calls;
static long g_backward;
static long g_at_or_over_total;   /* callbacks with value >= total, closing one included */
static long g_over_total;         /* value > total */
static long g_at_99;              /* value*100/total >= 99, closing one included */
static jlong g_last_value = -1;
static jlong g_last_total;
static jlong g_max_value = -1;
static int g_started;
static int g_finished;

static void JNICALL fake_call_void_method(JNIEnv *env, jobject obj, jmethodID m, ...) {
    const char *name = (const char *) m;
    (void) env; (void) obj;
    if (strcmp(name, "downloadProgress") == 0) {
        va_list ap;
        jlong value, total;
        va_start(ap, m);
        value = va_arg(ap, jlong);
        total = va_arg(ap, jlong);
        va_end(ap);
        g_progress_calls++;
        if (g_last_value >= 0 && value < g_last_value) g_backward++;
        if (total > 0) {
            if (value >= total) g_at_or_over_total++;
            if (value > total) g_over_total++;
            if (value * 100 / total >= 99) g_at_99++;
        }
        if (value > g_max_value) g_max_value = value;
        g_last_value = value;
        g_last_total = total;
    } else if (strcmp(name, "downloadStarted") == 0) {
        g_started++;
    } else if (strcmp(name, "downloadFinished") == 0) {
        g_finished++;
    }
}

static JNIEnv *g_env;

static jint JNICALL vm_attach(JavaVM *vm, void **penv, void *args) {
    (void) vm; (void) args;
    *penv = g_env;
    return 0;
}

static jint JNICALL vm_detach(JavaVM *vm) {
    (void) vm;
    return 0;
}

static struct JNIInvokeInterface_ g_vm_fns;
static JavaVM g_vm_value;

static jint JNICALL fake_get_java_vm(JNIEnv *env, JavaVM **vm) {
    (void) env;
    *vm = &g_vm_value;
    return 0;
}

static jobject JNICALL fake_new_global_ref(JNIEnv *env, jobject obj) { (void) env; return obj; }
static void JNICALL fake_delete_ref(JNIEnv *env, jobject obj) { (void) env; (void) obj; }
static jclass JNICALL fake_find_class(JNIEnv *env, const char *name) { (void) env; (void) name; return (jclass) 1; }

static void JNICALL fake_set_long_field(JNIEnv *env, jobject obj, jfieldID f, jlong v) {
    (void) env; (void) f;
    ((struct FakeObject *) obj)->native = v;
}

static jlong JNICALL fake_get_long_field(JNIEnv *env, jobject obj, jfieldID f) {
    (void) env; (void) f;
    return ((struct FakeObject *) obj)->native;
}

static jfieldID JNICALL fake_get_field_id(JNIEnv *env, jclass c, const char *name, const char *sig) {
    (void) env; (void) c; (void) name; (void) sig;
    return (jfieldID) 1;
}

static jmethodID JNICALL fake_get_method_id(JNIEnv *env, jclass c, const char *name, const char *sig) {
    (void) env; (void) c; (void) sig;
    return (jmethodID) name;
}

static jboolean JNICALL fake_exception_check(JNIEnv *env) { (void) env; return JNI_FALSE; }
static void JNICALL fake_exception_clear(JNIEnv *env) { (void) env; }

static const char *JNICALL fake_get_string_utf_chars(JNIEnv *env, jstring s, jboolean *copy) {
    (void) env;
    if (copy != NULL) *copy = JNI_FALSE;
    return (const char *) s;
}

static void JNICALL fake_release_string_utf_chars(JNIEnv *env, jstring s, const char *c) {
    (void) env; (void) s; (void) c;
}

static jsize JNICALL fake_get_array_length(JNIEnv *env, jarray a) {
    (void) env;
    return ((struct FakeArray *) a)->n;
}

static jobject JNICALL fake_get_object_array_element(JNIEnv *env, jobjectArray a, jsize i) {
    (void) env;
    return (jobject) ((const char *const *) ((struct FakeArray *) a)->items)[i];
}

static jint *JNICALL fake_get_int_array_elements(JNIEnv *env, jintArray a, jboolean *copy) {
    (void) env;
    if (copy != NULL) *copy = JNI_FALSE;
    return (jint *) ((struct FakeArray *) a)->items;
}

static void JNICALL fake_release_int_array_elements(JNIEnv *env, jintArray a, jint *e, jint mode) {
    (void) env; (void) a; (void) e; (void) mode;
}

static struct JNINativeInterface_ g_fns;
static JNIEnv g_env_value;

static long g_stop_after_ms = -1;

static void *stopper(void *arg) {
    (void) arg;
    usleep((useconds_t) g_stop_after_ms * 1000);
    jni_downloader_stop(g_env, (jobject) &g_obj);
    return NULL;
}

int main(int argc, char **argv) {
    const char *urls[3];
    jint streams[3] = {-1, -1, -1};
    struct FakeArray jurls, jvideo, jaudio;
    int nb, ret;

    if (argc < 3 || argc > 5) {
        fprintf(stderr, "usage: %s out.mp4 url [url2]\n", argv[0]);
        return 2;
    }
    nb = argc - 2;
    for (int i = 0; i < nb; i++) urls[i] = argv[2 + i];
    jurls.n = nb; jurls.items = urls;
    jvideo.n = nb; jvideo.items = streams;
    jaudio.n = nb; jaudio.items = streams;

    g_fns.GetJavaVM = fake_get_java_vm;
    g_fns.NewGlobalRef = fake_new_global_ref;
    g_fns.DeleteGlobalRef = fake_delete_ref;
    g_fns.DeleteLocalRef = fake_delete_ref;
    g_fns.FindClass = fake_find_class;
    g_fns.SetLongField = fake_set_long_field;
    g_fns.GetLongField = fake_get_long_field;
    g_fns.CallVoidMethod = fake_call_void_method;
    g_fns.ExceptionCheck = fake_exception_check;
    g_fns.ExceptionClear = fake_exception_clear;
    g_fns.GetStringUTFChars = fake_get_string_utf_chars;
    g_fns.ReleaseStringUTFChars = fake_release_string_utf_chars;
    g_fns.GetFieldID = fake_get_field_id;
    g_fns.GetMethodID = fake_get_method_id;
    g_fns.GetStaticMethodID = fake_get_method_id;
    g_fns.GetArrayLength = fake_get_array_length;
    g_fns.GetObjectArrayElement = fake_get_object_array_element;
    g_fns.GetIntArrayElements = fake_get_int_array_elements;
    g_fns.ReleaseIntArrayElements = fake_release_int_array_elements;
    g_env_value = &g_fns;
    g_env = &g_env_value;
    g_vm_fns.AttachCurrentThread = vm_attach;
    g_vm_fns.DetachCurrentThread = vm_detach;
    g_vm_value = &g_vm_fns;

    ret = jni_downloader_init(g_env, (jobject) &g_obj);
    if (ret != 0) {
        printf("init=%d\n", ret);
        return 1;
    }
    if (getenv("STOP_AFTER_MS") != NULL) {
        pthread_t t;
        g_stop_after_ms = atol(getenv("STOP_AFTER_MS"));
        pthread_create(&t, NULL, stopper, NULL);
        pthread_detach(t);
    }
    ret = jni_downloader_start(g_env, (jobject) &g_obj, (jobjectArray) &jurls, NULL, NULL,
                               (jstring) argv[1], (jintArray) &jvideo, (jintArray) &jaudio, 0);
    jni_downloader_dealloc(g_env, (jobject) &g_obj);

    printf("ret=%d\n", ret);
    printf("progress_calls=%ld started=%d finished=%d\n", g_progress_calls, g_started, g_finished);
    printf("total=%lld max_value=%lld\n", (long long) g_last_total, (long long) g_max_value);
    printf("backward=%ld\n", g_backward);
    printf("over_total=%ld\n", g_over_total);
    /* The closing callback reports value == total once; more is the bar at
     * 100% while still downloading. */
    printf("at_total=%ld\n", g_at_or_over_total);
    printf("at_99=%ld\n", g_at_99);
    return 0;
}
