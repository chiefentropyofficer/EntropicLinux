/* Minimal host-compile JNI stub for tools/audit-gates unit tests.
 * Declarations ONLY — exactly the surface entropic_hwc.c references. The unit
 * tests never execute any JNI call, so table layout/offsets are irrelevant;
 * member names and signatures must simply compile. Production builds use the
 * real NDK <jni.h>. */
#ifndef _STUB_JNI_H
#define _STUB_JNI_H

#include <stdint.h>
#include <stddef.h>

#define JNIEXPORT __attribute__((visibility("default")))
#define JNICALL

typedef uint8_t  jboolean;
typedef int32_t  jint;
typedef int64_t  jlong;
typedef jint     jsize;

typedef void*   jobject;
typedef jobject jclass;
typedef jobject jstring;
typedef jobject jarray;
typedef jarray jintArray;
typedef jarray jlongArray;

typedef struct {
    const char *name;
    const char *signature;
    void       *fnPtr;
} JNINativeMethod;

struct JNINativeInterface_;
typedef const struct JNINativeInterface_ *JNIEnv;

struct JNINativeInterface_ {
    jclass      (*FindClass)(JNIEnv *, const char *);
    jsize       (*GetArrayLength)(JNIEnv *, jarray);
    jint       *(*GetIntArrayElements)(JNIEnv *, jintArray, jboolean *);
    const char *(*GetStringUTFChars)(JNIEnv *, jstring, jboolean *);
    jint        (*RegisterNatives)(JNIEnv *, jclass, const JNINativeMethod *, jint);
    void        (*ReleaseIntArrayElements)(JNIEnv *, jintArray, jint *, jint);
    void        (*ReleaseStringUTFChars)(JNIEnv *, jstring, const char *);
    void        (*SetLongArrayRegion)(JNIEnv *, jlongArray, jsize, jsize, const jlong *);
};

struct JNIInvokeInterface_;
typedef const struct JNIInvokeInterface_ *JavaVM;

struct JNIInvokeInterface_ {
    jint (*DestroyJavaVM)(JavaVM *);
    jint (*AttachCurrentThread)(JavaVM *, void **);
    jint (*DetachCurrentThread)(JavaVM *);
    jint (*GetEnv)(JavaVM *, void **, jint);
};

#define JNI_VERSION_1_6 0x00010006
#define JNI_OK 0
#define JNI_ERR (-1)
#define JNI_ABORT 2

#endif /* _STUB_JNI_H */
