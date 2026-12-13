// JNI bridge over the tinyasr C API (include/tinyasr.h). The Kotlin side (TinyAsrNative) owns the
// lifetime contracts: its Synchronized facade serialises every call per object, and this bridge adds
// its own locks so that a JVM-level misuse can never turn into a native use-after-free.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <jni.h>

#include <android/log.h>
#include <sched.h>
#include <time.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <limits>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "tinyasr.h"

namespace {

constexpr char kLogTag[] = "TinyAsrJni";
constexpr char kBindingsClass[] = "com/kafkasl/phonewhisper/TinyAsrNative$JniBindings";
constexpr char kNativeExceptionClass[] = "com/kafkasl/phonewhisper/TinyAsrNativeException";
constexpr size_t kErrorBufferSize = 512;
constexpr uint32_t kDefaultThreads = 2;
constexpr uint32_t kMaxThreads = 4;
constexpr uint32_t kDefaultBeam = 4;

// The 16 kHz mono PCM the recognizer consumes is the only audio contract; nothing else is interpreted here.
using ByteBuffer = std::vector<uint8_t>;

// Cached once in JNI_OnLoad: decoding a JSON reply through String(byte[], "UTF-8") is the only safe
// way to hand arbitrary UTF-8 (accents, emoji, CJK) back to the JVM.
jclass g_string_class = nullptr;
jmethodID g_string_utf8_constructor = nullptr;
jstring g_utf8_charset = nullptr;

void log_warning(const std::string & message) {
    __android_log_print(ANDROID_LOG_WARN, kLogTag, "%s", message.c_str());
}

void log_info(const std::string & message) {
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "%s", message.c_str());
}

void throw_exception(JNIEnv * env, const char * class_name, const std::string & message) {
    if (env->ExceptionCheck()) return;
    jclass exception_class = env->FindClass(class_name);
    if (exception_class == nullptr) {
        env->ExceptionClear();
        exception_class = env->FindClass("java/lang/RuntimeException");
    }
    if (exception_class != nullptr) {
        env->ThrowNew(exception_class, message.c_str());
        env->DeleteLocalRef(exception_class);
    }
}

void throw_closed_handle(JNIEnv * env, const char * what) {
    throw_exception(env, "java/lang/IllegalStateException", std::string("TinyASR ") + what + " handle is closed or invalid");
}

std::string to_std_string(JNIEnv * env, jstring value) {
    if (value == nullptr) return {};
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string copy(chars);
    env->ReleaseStringUTFChars(value, chars);
    return copy;
}

jstring json_to_jstring(JNIEnv * env, const char * text, size_t size) {
    if (text == nullptr) return nullptr;
    if (g_string_class == nullptr || g_string_utf8_constructor == nullptr || g_utf8_charset == nullptr) {
        throw_exception(env, kNativeExceptionClass, "TinyAsrJni UTF-8 decoder is not initialised");
        return nullptr;
    }
    if (size > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        throw_exception(env, "java/lang/OutOfMemoryError", "TinyASR reply is too large to copy");
        return nullptr;
    }
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(size));
    if (bytes == nullptr) return nullptr;
    if (size > 0) {
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(size), reinterpret_cast<const jbyte *>(text));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(bytes);
            return nullptr;
        }
    }
    jobject result = env->NewObject(g_string_class, g_string_utf8_constructor, bytes, g_utf8_charset);
    env->DeleteLocalRef(bytes);
    return static_cast<jstring>(result);
}

bool read_file(const std::string & path, ByteBuffer & destination, std::string & error) {
    std::ifstream stream(path, std::ios::binary);
    if (!stream) {
        error = "cannot open " + path;
        return false;
    }
    stream.seekg(0, std::ios::end);
    const std::streamoff length = stream.tellg();
    if (length <= 0) {
        error = "empty or unreadable model file " + path;
        return false;
    }
    stream.seekg(0, std::ios::beg);
    destination.resize(static_cast<size_t>(length));
    stream.read(reinterpret_cast<char *>(destination.data()), length);
    if (!stream) {
        error = "cannot read " + path;
        destination.clear();
        return false;
    }
    return true;
}

int read_core_capacity(int index) {
    char path[64];
    std::snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", index);
    FILE * file = std::fopen(path, "r");
    if (file == nullptr) return -1;
    int capacity = -1;
    if (std::fscanf(file, "%d", &capacity) != 1) capacity = -1;
    std::fclose(file);
    return capacity;
}

// Snapshot of /sys/devices/system/cpu/*/cpu_capacity, read once per query.
struct CoreCapacities {
    int capacities[CPU_SETSIZE] = {};
    int count = 0;
    int maximum = 0;
    int big = 0;
};

CoreCapacities read_core_capacities() {
    CoreCapacities cores;
    for (int index = 0; index < CPU_SETSIZE; index++) {
        const int capacity = read_core_capacity(index);
        if (capacity < 0) break;
        cores.capacities[index] = capacity;
        cores.count++;
        if (capacity > cores.maximum) cores.maximum = capacity;
    }
    if (cores.maximum > 0) {
        for (int index = 0; index < cores.count; index++) {
            if (cores.capacities[index] * 10 >= cores.maximum * 9) cores.big++;
        }
    }
    return cores;
}

// Best effort: pin the calling thread to the big cores so the threads tinyasr starts inherit them.
void pin_to_big_cores() {
    const CoreCapacities cores = read_core_capacities();
    if (cores.big <= 0) return;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int index = 0; index < cores.count; index++) {
        if (cores.capacities[index] * 10 >= cores.maximum * 9) CPU_SET(index, &set);
    }
    if (sched_setaffinity(0, sizeof(set), &set) != 0) {
        log_warning("tinyasr: could not pin the calling thread to the big cores");
    }
}

uint32_t preferred_thread_count() {
    const int big = read_core_capacities().big;
    uint32_t threads = big > 0 ? static_cast<uint32_t>(big) : kDefaultThreads;
    if (threads < 1) threads = 1;
    if (threads > kMaxThreads) threads = kMaxThreads;
    return threads;
}

double monotonic_seconds() {
    timespec now{};
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return 0.0;
    return static_cast<double>(now.tv_sec) + static_cast<double>(now.tv_nsec) / 1'000'000'000.0;
}

// Frees the models only once the last session that owns them is gone: closing the models handle from
// Kotlin while a session is still running therefore never turns into a use-after-free.
struct NativeModels {
    tinyasr_models * models = nullptr;

    ~NativeModels() {
        if (models != nullptr) {
            tinyasr_free(models);
            models = nullptr;
        }
    }
};

struct NativeSession {
    std::mutex mutex;
    std::shared_ptr<NativeModels> owner;
    tinyasr_session * session = nullptr;

    ~NativeSession() {
        if (session != nullptr) {
            tinyasr_session_free(session);
            session = nullptr;
        }
        owner.reset();
    }
};

std::mutex g_handles_mutex;
std::unordered_map<jlong, std::shared_ptr<NativeModels>> g_models;
std::unordered_map<jlong, std::shared_ptr<NativeSession>> g_sessions;
std::atomic<jlong> g_next_handle{1};

jlong next_handle() {
    return g_next_handle.fetch_add(1);
}

std::shared_ptr<NativeModels> acquire_models(JNIEnv * env, jlong handle) {
    if (handle <= 0) {
        throw_closed_handle(env, "models");
        return nullptr;
    }
    std::lock_guard<std::mutex> lock(g_handles_mutex);
    const auto found = g_models.find(handle);
    if (found == g_models.end() || found->second->models == nullptr) {
        throw_closed_handle(env, "models");
        return nullptr;
    }
    return found->second;
}

std::shared_ptr<NativeSession> acquire_session(JNIEnv * env, jlong handle) {
    if (handle <= 0) {
        throw_closed_handle(env, "session");
        return nullptr;
    }
    std::lock_guard<std::mutex> lock(g_handles_mutex);
    const auto found = g_sessions.find(handle);
    if (found == g_sessions.end()) {
        throw_closed_handle(env, "session");
        return nullptr;
    }
    return found->second;
}

jlong native_open(JNIEnv * env, jobject, jstring asr_path, jstring vad_path, jstring para_path) {
    try {
        if (asr_path == nullptr || vad_path == nullptr) {
            throw_exception(env, "java/lang/IllegalArgumentException", "asrPath and vadPath must not be null");
            return 0;
        }
        const std::string recognizer_path = to_std_string(env, asr_path);
        const std::string vad_path_copy = to_std_string(env, vad_path);
        const std::string paragraph_path = to_std_string(env, para_path);
        if (env->ExceptionCheck()) return 0;
        if (recognizer_path.empty() || vad_path_copy.empty()) {
            throw_exception(env, "java/lang/IllegalArgumentException", "asrPath and vadPath must not be empty");
            return 0;
        }

        std::string error;
        ByteBuffer recognizer;
        if (!read_file(recognizer_path, recognizer, error)) {
            throw_exception(env, kNativeExceptionClass, "TinyASR " + error);
            return 0;
        }
        ByteBuffer vad;
        if (!read_file(vad_path_copy, vad, error)) {
            throw_exception(env, kNativeExceptionClass, "TinyASR " + error);
            return 0;
        }

        char reason[kErrorBufferSize] = {};
        tinyasr_models * raw_models = tinyasr_load(
            recognizer.data(),
            recognizer.size(),
            vad.data(),
            vad.size(),
            reason,
            sizeof reason
        );
        // The models copy their bytes: the buffers can go before any session exists.
        ByteBuffer().swap(recognizer);
        ByteBuffer().swap(vad);
        if (raw_models == nullptr) {
            const std::string detail = reason[0] != '\0' ? std::string(reason) : std::string("unknown reason");
            throw_exception(env, kNativeExceptionClass, "tinyasr_load failed: " + detail);
            return 0;
        }

        auto owner = std::make_shared<NativeModels>();
        owner->models = raw_models;

        if (!paragraph_path.empty()) {
            // Fail-open: a missing or unusable paragraph model costs the newlines, never the dictation.
            ByteBuffer paragraph;
            std::string paragraph_error;
            if (!read_file(paragraph_path, paragraph, paragraph_error)) {
                log_warning("tinyasr: paragraphing disabled, " + paragraph_error);
            } else {
                char paragraph_reason[kErrorBufferSize] = {};
                if (tinyasr_set_para(
                        owner->models,
                        paragraph.data(),
                        paragraph.size(),
                        paragraph_reason,
                        sizeof paragraph_reason
                    ) != 1) {
                    const std::string detail =
                        paragraph_reason[0] != '\0' ? std::string(paragraph_reason) : std::string("unknown reason");
                    log_warning("tinyasr_set_para failed, continuing without paragraphing: " + detail);
                }
            }
        }

        const uint32_t threads = preferred_thread_count();
        tinyasr_set_threads(owner->models, threads);
        log_info("tinyasr models loaded with " + std::to_string(threads) + " threads");

        const jlong handle = next_handle();
        if (handle <= 0) {
            throw_exception(env, "java/lang/IllegalStateException", "TinyASR handle space exhausted");
            return 0;
        }
        {
            std::lock_guard<std::mutex> lock(g_handles_mutex);
            g_models.emplace(handle, owner);
        }
        return handle;
    } catch (const std::exception & failure) {
        throw_exception(env, "java/lang/RuntimeException", failure.what());
        return 0;
    } catch (...) {
        throw_exception(env, "java/lang/RuntimeException", "Unexpected native tinyasr failure");
        return 0;
    }
}

jlong native_begin_session(JNIEnv * env, jobject, jlong models_handle, jstring language, jint beam, jboolean low_cpu) {
    try {
        const auto owner = acquire_models(env, models_handle);
        if (owner == nullptr) return 0;
        const std::string language_copy = language == nullptr ? std::string() : to_std_string(env, language);
        if (env->ExceptionCheck()) return 0;

        // The library's helper threads inherit this thread's affinity.
        pin_to_big_cores();

        const uint32_t beam_width = beam > 0 ? static_cast<uint32_t>(beam) : kDefaultBeam;
        tinyasr_session * raw_session = tinyasr_session_new(
            owner->models,
            language_copy.c_str(),
            language_copy.c_str(),
            monotonic_seconds,
            beam_width,
            low_cpu == JNI_TRUE ? 1 : 0
        );
        if (raw_session == nullptr) {
            throw_exception(env, kNativeExceptionClass, "tinyasr_session_new failed");
            return 0;
        }

        auto native_session = std::make_shared<NativeSession>();
        native_session->owner = owner;
        native_session->session = raw_session;

        const jlong handle = next_handle();
        if (handle <= 0) {
            throw_exception(env, "java/lang/IllegalStateException", "TinyASR handle space exhausted");
            return 0;
        }
        {
            std::lock_guard<std::mutex> lock(g_handles_mutex);
            g_sessions.emplace(handle, native_session);
        }
        return handle;
    } catch (const std::exception & failure) {
        throw_exception(env, "java/lang/RuntimeException", failure.what());
        return 0;
    } catch (...) {
        throw_exception(env, "java/lang/RuntimeException", "Unexpected native tinyasr failure");
        return 0;
    }
}

jstring native_push(JNIEnv * env, jobject, jlong session_handle, jfloatArray samples) {
    try {
        const auto native_session = acquire_session(env, session_handle);
        if (native_session == nullptr) return nullptr;
        std::lock_guard<std::mutex> lock(native_session->mutex);
        if (native_session->session == nullptr) {
            throw_closed_handle(env, "session");
            return nullptr;
        }
        if (samples == nullptr) {
            throw_exception(env, "java/lang/IllegalArgumentException", "samples must not be null");
            return nullptr;
        }
        const jsize length = env->GetArrayLength(samples);
        const char * events = nullptr;
        if (length <= 0) {
            events = tinyasr_session_push(native_session->session, nullptr, 0);
        } else {
            jfloat * pcm = env->GetFloatArrayElements(samples, nullptr);
            if (pcm == nullptr) return nullptr;
            events = tinyasr_session_push(native_session->session, pcm, static_cast<size_t>(length));
            env->ReleaseFloatArrayElements(samples, pcm, JNI_ABORT);
        }
        if (events == nullptr) events = "[]";
        return json_to_jstring(env, events, std::strlen(events));
    } catch (const std::exception & failure) {
        throw_exception(env, "java/lang/RuntimeException", failure.what());
        return nullptr;
    } catch (...) {
        throw_exception(env, "java/lang/RuntimeException", "Unexpected native tinyasr failure");
        return nullptr;
    }
}

jstring native_finish(JNIEnv * env, jobject, jlong session_handle) {
    try {
        const auto native_session = acquire_session(env, session_handle);
        if (native_session == nullptr) return nullptr;
        std::lock_guard<std::mutex> lock(native_session->mutex);
        if (native_session->session == nullptr) {
            throw_closed_handle(env, "session");
            return nullptr;
        }
        const char * events = tinyasr_session_finish(native_session->session);
        if (events == nullptr) events = "[]";
        return json_to_jstring(env, events, std::strlen(events));
    } catch (const std::exception & failure) {
        throw_exception(env, "java/lang/RuntimeException", failure.what());
        return nullptr;
    } catch (...) {
        throw_exception(env, "java/lang/RuntimeException", "Unexpected native tinyasr failure");
        return nullptr;
    }
}

void native_free_session(JNIEnv * env, jobject, jlong session_handle) {
    try {
        if (session_handle <= 0) return;
        std::shared_ptr<NativeSession> native_session;
        {
            std::lock_guard<std::mutex> lock(g_handles_mutex);
            const auto found = g_sessions.find(session_handle);
            if (found == g_sessions.end()) return;
            native_session = found->second;
            g_sessions.erase(found);
        }
        std::lock_guard<std::mutex> lock(native_session->mutex);
        if (native_session->session != nullptr) {
            tinyasr_session_free(native_session->session);
            native_session->session = nullptr;
        }
        native_session->owner.reset();
    } catch (const std::exception & failure) {
        throw_exception(env, "java/lang/RuntimeException", failure.what());
    } catch (...) {
        throw_exception(env, "java/lang/RuntimeException", "Unexpected native tinyasr failure");
    }
}

void native_close(JNIEnv * env, jobject, jlong models_handle) {
    try {
        if (models_handle <= 0) return;
        std::shared_ptr<NativeModels> owner;
        {
            std::lock_guard<std::mutex> lock(g_handles_mutex);
            const auto found = g_models.find(models_handle);
            if (found == g_models.end()) return;
            owner = found->second;
            g_models.erase(found);
        }
        owner.reset();
    } catch (const std::exception & failure) {
        throw_exception(env, "java/lang/RuntimeException", failure.what());
    } catch (...) {
        throw_exception(env, "java/lang/RuntimeException", "Unexpected native tinyasr failure");
    }
}

const JNINativeMethod kMethods[] = {
    {const_cast<char *>("open"), const_cast<char *>("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)J"), reinterpret_cast<void *>(native_open)},
    {const_cast<char *>("beginSession"), const_cast<char *>("(JLjava/lang/String;IZ)J"), reinterpret_cast<void *>(native_begin_session)},
    {const_cast<char *>("push"), const_cast<char *>("(J[F)Ljava/lang/String;"), reinterpret_cast<void *>(native_push)},
    {const_cast<char *>("finish"), const_cast<char *>("(J)Ljava/lang/String;"), reinterpret_cast<void *>(native_finish)},
    {const_cast<char *>("freeSession"), const_cast<char *>("(J)V"), reinterpret_cast<void *>(native_free_session)},
    {const_cast<char *>("close"), const_cast<char *>("(J)V"), reinterpret_cast<void *>(native_close)},
};

} // namespace

JNIEXPORT jint JNI_OnLoad(JavaVM * vm, void *) {
    JNIEnv * env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        return JNI_ERR;
    }

    jclass string_class = env->FindClass("java/lang/String");
    if (string_class == nullptr) {
        env->ExceptionClear();
        return JNI_ERR;
    }
    g_string_class = static_cast<jclass>(env->NewGlobalRef(string_class));
    env->DeleteLocalRef(string_class);
    if (g_string_class == nullptr) {
        env->ExceptionClear();
        return JNI_ERR;
    }
    g_string_utf8_constructor = env->GetMethodID(g_string_class, "<init>", "([BLjava/lang/String;)V");
    if (g_string_utf8_constructor == nullptr) {
        env->ExceptionClear();
        return JNI_ERR;
    }
    jstring charset = env->NewStringUTF("UTF-8");
    if (charset == nullptr) {
        env->ExceptionClear();
        return JNI_ERR;
    }
    g_utf8_charset = static_cast<jstring>(env->NewGlobalRef(charset));
    env->DeleteLocalRef(charset);
    if (g_utf8_charset == nullptr) return JNI_ERR;

    jclass bindings_class = env->FindClass(kBindingsClass);
    if (bindings_class == nullptr) return JNI_ERR;
    const jint result = env->RegisterNatives(
        bindings_class,
        kMethods,
        static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0]))
    );
    env->DeleteLocalRef(bindings_class);
    return result == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}
