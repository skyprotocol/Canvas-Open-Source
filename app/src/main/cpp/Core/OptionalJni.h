#pragma once

#include <android/log.h>
#include <jni.h>

namespace OptionalJni {
// Only consume exceptions raised by our own optional bridge operations.
inline bool failed(JNIEnv* env, const char* operation) {
    if (!env->ExceptionCheck()) return false;
    __android_log_print(ANDROID_LOG_ERROR, "Canvas", "JNI failure in %s", operation);
    env->ExceptionDescribe();
    env->ExceptionClear();
    return true;
}

class Session {
    JavaVM* vm;
    bool attached = false;
    JNIEnv* env = nullptr;

public:
    explicit Session(JavaVM* vm) : vm(vm) {
        if (!vm) return;
        JNIEnv* current = nullptr;
        jint status = vm->GetEnv(reinterpret_cast<void**>(&current), JNI_VERSION_1_6);
        if (status == JNI_EDETACHED) {
            if (vm->AttachCurrentThread(&current, nullptr) != JNI_OK) return;
            attached = true;
        } else if (status != JNI_OK) {
            return;
        }
        if (current->ExceptionCheck()) return;
        jint frame = current->PushLocalFrame(16);
        if (!failed(current, "PushLocalFrame") && frame == JNI_OK) env = current;
    }

    Session(const Session&) = delete;
    Session& operator=(const Session&) = delete;
    JNIEnv* get() const { return env; }

    ~Session() {
        if (env) env->PopLocalFrame(nullptr);
        if (attached) vm->DetachCurrentThread();
    }
};
}
