/* Host stand-in for <android/log.h>: downloader.c's LOG macros compile to
 * nothing at its LOG_LEVEL 0; utils.c's FFmpeg log callback maps levels and
 * calls the printer, so the levels and both printers must exist. */
#ifndef HARNESS_ANDROID_LOG_H
#define HARNESS_ANDROID_LOG_H
#include <stdio.h>
#include <stdarg.h>
#define ANDROID_LOG_VERBOSE 2
#define ANDROID_LOG_DEBUG 3
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5
#define ANDROID_LOG_ERROR 6
#define ANDROID_LOG_FATAL 7
#define __android_log_print(prio, tag, ...) \
    (fprintf(stderr, "[%s] ", tag), fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#define __android_log_vprint(prio, tag, fmt, ap) \
    (fprintf(stderr, "[%s] ", tag), vfprintf(stderr, fmt, ap))
#endif
