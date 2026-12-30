/*
 * Drives the REAL thumbnailer.c (compiled from app/src, never copied) through
 * its JNI entry points with a stub JNIEnv / JavaVM.
 *
 * usage: driver <file> <width> <height> <exact 0|1> <position us>...
 *
 * One thumbnailer, one getBitmap per position, as Java may use it. Prints per
 * position: the return, the bitmap's size, the mean colour, and "flat" or
 * "picture" (the share of samples far from the mean, judged here apart).
 */
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "helpers.h"
#include "thumbnailer.h"

struct FakeObject { jlong native; };
static struct FakeObject g_obj;
static uint8_t *g_pixels;
static int g_width, g_height, g_rendered;

static JNIEnv *g_env;
static struct JNIInvokeInterface_ g_vm_fns;
static JavaVM g_vm = &g_vm_fns;
static struct JNINativeInterface_ g_fns;
static JNIEnv g_env_value = &g_fns;

static jint JNICALL f_get_java_vm(JNIEnv *e, JavaVM **vm) { (void) e; *vm = &g_vm; return 0; }
static jint JNICALL f_get_env(JavaVM *vm, void **e, jint v) { (void) vm; (void) v; *e = g_env; return 0; }
static jobject JNICALL f_ref(JNIEnv *e, jobject o) { (void) e; return o; }
static void JNICALL f_unref(JNIEnv *e, jobject o) { (void) e; (void) o; }
static jclass JNICALL f_class(JNIEnv *e, const char *n) { (void) e; (void) n; return (jclass) 1; }
static jclass JNICALL f_object_class(JNIEnv *e, jobject o) { (void) e; (void) o; return (jclass) 1; }
static jfieldID JNICALL f_field(JNIEnv *e, jclass c, const char *n, const char *s) { (void) e; (void) c; (void) n; (void) s; return (jfieldID) 1; }
static jmethodID JNICALL f_method(JNIEnv *e, jclass c, const char *n, const char *s) { (void) e; (void) c; (void) s; return (jmethodID) n; }
static void JNICALL f_set_long(JNIEnv *e, jobject o, jfieldID f, jlong v) { (void) e; (void) f; ((struct FakeObject *) o)->native = v; }
static jlong JNICALL f_get_long(JNIEnv *e, jobject o, jfieldID f) { (void) e; (void) f; return ((struct FakeObject *) o)->native; }
static jboolean JNICALL f_check(JNIEnv *e) { (void) e; return JNI_FALSE; }
static void JNICALL f_clear(JNIEnv *e) { (void) e; }
static const char *JNICALL f_chars(JNIEnv *e, jstring s, jboolean *c) { (void) e; if (c) *c = JNI_FALSE; return (const char *) s; }
static void JNICALL f_release_chars(JNIEnv *e, jstring s, const char *c) { (void) e; (void) s; (void) c; }

/* bitmapInit(size, width, height): the direct buffer the frame is drawn into. */
static jobject JNICALL f_call_object(JNIEnv *e, jobject o, jmethodID m, ...) {
    va_list ap;
    int size;
    (void) e; (void) o; (void) m;
    va_start(ap, m);
    size = va_arg(ap, jint);
    g_width = va_arg(ap, jint);
    g_height = va_arg(ap, jint);
    va_end(ap);
    free(g_pixels);
    g_pixels = malloc(size);
    return (jobject) g_pixels;
}
static void *JNICALL f_address(JNIEnv *e, jobject b) { (void) e; return b; }
static void JNICALL f_call_void(JNIEnv *e, jobject o, jmethodID m, ...) { (void) e; (void) o; (void) m; g_rendered++; }

static void report(long long pos, int ret) {
    long sum[3] = {0, 0, 0}, n = (long) g_width * g_height, far = 0;
    if (g_rendered == 0) { printf("%lld ret=%d none\n", pos, ret); return; }
    for (long i = 0; i < n; i++) for (int c = 0; c < 3; c++) sum[c] += g_pixels[i * 4 + c];
    for (long i = 0; i < n; i++) {
        for (int c = 0; c < 3; c++) {
            if (labs(g_pixels[i * 4 + c] - sum[c] / n) > 16) { far++; break; }
        }
    }
    printf("%lld ret=%d %dx%d rgb=%ld,%ld,%ld %s renders=%d\n", pos, ret, g_width, g_height,
           sum[0] / n, sum[1] / n, sum[2] / n, far * 50 < n ? "flat" : "picture", g_rendered);
}

int main(int argc, char **argv) {
    if (argc < 6) return 2;
    g_env = &g_env_value;
    g_vm_fns.GetEnv = f_get_env;
    g_fns.GetJavaVM = f_get_java_vm;
    g_fns.NewGlobalRef = f_ref; g_fns.DeleteGlobalRef = f_unref; g_fns.DeleteLocalRef = f_unref;
    g_fns.FindClass = f_class; g_fns.GetObjectClass = f_object_class;
    g_fns.GetFieldID = f_field; g_fns.GetMethodID = f_method;
    g_fns.SetLongField = f_set_long; g_fns.GetLongField = f_get_long;
    g_fns.ExceptionCheck = f_check; g_fns.ExceptionClear = f_clear;
    g_fns.GetStringUTFChars = f_chars; g_fns.ReleaseStringUTFChars = f_release_chars;
    g_fns.CallObjectMethod = f_call_object; g_fns.CallVoidMethod = f_call_void;
    g_fns.GetDirectBufferAddress = f_address;

    if (jni_init_thumbnailer(g_env, (jobject) &g_obj) < 0) { printf("init failed\n"); return 1; }
    if (jni_extract_bitmap_setdata_source(g_env, (jobject) &g_obj, (jstring) argv[1], NULL) < 0) {
        printf("open failed\n");
        jni_dealloc_thumbnailer(g_env, (jobject) &g_obj);
        return 1;
    }
    jni_set_target_size(g_env, (jobject) &g_obj, atoi(argv[2]), atoi(argv[3]));
    jni_set_exact(g_env, (jobject) &g_obj, atoi(argv[4]) ? JNI_TRUE : JNI_FALSE);
    for (int i = 5; i < argc; i++) {
        g_rendered = 0;
        report(atoll(argv[i]), jni_extract_bitmap(g_env, (jobject) &g_obj, atoll(argv[i])));
    }
    jni_dealloc_thumbnailer(g_env, (jobject) &g_obj);
    free(g_pixels);
    return 0;
}
