/* Stub android/log.h for host unit-test compilation of entropic_hwc.c.
 * NOTE: entropic_hwc.c defines its own ALOGI/ALOGW/ALOGE macros on top of
 * __android_log_print — this stub provides only the priority enum and the
 * logging entry point declaration. */
#ifndef _STUB_ANDROID_LOG_H
#define _STUB_ANDROID_LOG_H

#include <stdarg.h>

enum {
    ANDROID_LOG_VERBOSE = 2,
    ANDROID_LOG_DEBUG   = 3,
    ANDROID_LOG_INFO    = 4,
    ANDROID_LOG_WARN    = 5,
    ANDROID_LOG_ERROR   = 6,
};

int __android_log_print(int prio, const char *tag, const char *fmt, ...)
    __attribute__((format(printf, 3, 4)));

#endif /* _STUB_ANDROID_LOG_H */
