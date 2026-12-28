//
// Created by maks on 11.12.2022.
//

#include "fileselector.h"
#include "Canvas/Canvas.h"
#include "../../include/misc/visibility.h"
#include "../OptionalJni.h"
#include <climits>
#include <android/log.h>

jclass class_FileSelector;
jclass class_String;
jmethodID method_nselectFileMulti;
jmethodID method_nselectFileMultiNamed;
jmethodID method_nselectFiles;

static jclass globalClass(JNIEnv* env, const char* name) {
    jclass local = env->FindClass(name);
    if (OptionalJni::failed(env, name) || !local) return nullptr;
    auto global = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    return OptionalJni::failed(env, name) ? nullptr : global;
}

PRIVATE_API void fsel_setup(JNIEnv* env) {
    if (env->ExceptionCheck()) return;
    class_FileSelector = globalClass(env, "git/artdeell/skymodloader/FileSelector");
    if (!class_FileSelector) return;
    class_String = globalClass(env, "java/lang/String");
    if (!class_String) return;
    auto lookup = [env](const char* name, const char* signature) -> jmethodID {
        jmethodID method = env->GetStaticMethodID(class_FileSelector, name, signature);
        return OptionalJni::failed(env, name) ? nullptr : method;
    };
    method_nselectFileMulti = lookup("nselectFileMulti", "([Ljava/lang/String;JZ)Z");
    method_nselectFileMultiNamed = lookup("nselectFileMultiNamed", "([Ljava/lang/String;JZLjava/lang/String;)Z");
    method_nselectFiles = lookup("nselectFiles", "([Ljava/lang/String;J)Z");
}

extern "C"
JNIEXPORT void JNICALL
Java_git_artdeell_skymodloader_FileSelector_callbackFunctionCall(JNIEnv *env, jclass clazz,
                                                                 jlong cb, jint fd) {
    auto callbackFunction = (callback_function)cb;
    callbackFunction(fd);
}

extern "C"
JNIEXPORT void JNICALL
Java_git_artdeell_skymodloader_FileSelector_multiCallbackFunctionCall(JNIEnv *env, jclass clazz,
                                                                       jlong cb, jintArray fds) {
    auto callback = (callback_function_files)cb;
    if (!fds) {
        callback(0, nullptr);
        return;
    }
    const jsize n = env->GetArrayLength(fds);
    if (n == 0) {
        callback(0, nullptr);
        return;
    }
    jint* native = env->GetIntArrayElements(fds, nullptr);
    if (!native) {
        env->ExceptionClear();
        callback(0, nullptr);
        return;
    }
    callback(static_cast<size_t>(n),
             reinterpret_cast<const int*>(native));
    env->ReleaseIntArrayElements(fds, native, JNI_ABORT);
}

// Returns null on failure; any pending exception is already cleared.
static jobjectArray fsel_build_mime_array(JNIEnv* env,
                                          const char* const* mime_types,
                                          size_t count) {
    jobjectArray arr = env->NewObjectArray(
        static_cast<jsize>(count), class_String, nullptr);
    if (OptionalJni::failed(env, "NewObjectArray") || !arr) return nullptr;

    for (size_t i = 0; i < count; ++i) {
        if (!mime_types[i]) return nullptr;
        jstring s = env->NewStringUTF(mime_types[i]);
        if (OptionalJni::failed(env, "NewStringUTF") || !s) {
            env->DeleteLocalRef(arr);
            return nullptr;
        }
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
        if (OptionalJni::failed(env, "SetObjectArrayElement")) {
            env->DeleteLocalRef(arr);
            return nullptr;
        }
    }
    return arr;
}

bool requestFileMultiNamed(const char* const* mime_types, size_t mime_type_count,
                           callback_function callback, bool save,
                           const char* suggested_name) {
    if (!callback || !mime_types || !mime_type_count || mime_type_count > INT_MAX) return false;
    if (!class_FileSelector || !class_String || (!method_nselectFileMultiNamed && !method_nselectFileMulti)) return false;
    OptionalJni::Session session(Canvas::javaVM);
    JNIEnv* env = session.get();
    if (!env) return false;

    jobjectArray mimeArr = fsel_build_mime_array(env, mime_types, mime_type_count);
    if (!mimeArr) return false;

    if (!method_nselectFileMultiNamed) {
        jboolean result = env->CallStaticBooleanMethod(
            class_FileSelector, method_nselectFileMulti, mimeArr, (jlong)callback, save);
        return !OptionalJni::failed(env, "nselectFileMulti") && result == JNI_TRUE;
    }
    jstring nameStr = nullptr;
    if (suggested_name && *suggested_name) {
        nameStr = env->NewStringUTF(suggested_name);
        if (OptionalJni::failed(env, "NewStringUTF(name)") || !nameStr) return false;
    }
    jboolean result = env->CallStaticBooleanMethod(
        class_FileSelector, method_nselectFileMultiNamed, mimeArr, (jlong)callback, save, nameStr);
    return !OptionalJni::failed(env, "nselectFileMultiNamed") && result == JNI_TRUE;
}

// Kept as a delegate rather than a second copy of the body: this symbol is
// linked by every mod already built against this header, so it has to stay -
// but two JNI bodies to keep in step is how the two forms drift apart.
bool requestFileMulti(const char* const* mime_types, size_t mime_type_count,
                      callback_function callback, bool save) {
    return requestFileMultiNamed(mime_types, mime_type_count, callback, save, nullptr);
}

bool requestFiles(const char* const* mime_types, size_t mime_type_count,
                  callback_function_files callback) {
    if (!callback || !mime_types || !mime_type_count || mime_type_count > INT_MAX) return false;
    if (!class_FileSelector || !class_String || !method_nselectFiles) return false;
    OptionalJni::Session session(Canvas::javaVM);
    JNIEnv* env = session.get();
    if (!env) return false;

    jobjectArray mimeArr = fsel_build_mime_array(env, mime_types, mime_type_count);
    if (!mimeArr) return false;

    jboolean result = env->CallStaticBooleanMethod(
        class_FileSelector, method_nselectFiles,
        mimeArr, (jlong)callback);
    return !OptionalJni::failed(env, "nselectFiles") && result == JNI_TRUE;
}

bool requestFile(const char* mime_type, callback_function callback, bool save) {
    return requestFileMulti(&mime_type, 1, callback, save);
}