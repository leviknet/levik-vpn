#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "levik_core_host_v1.h"

#define MAX_MODULE_PATH_BYTES 4096
#define MAX_CONFIG_JSON_BYTES 8192

typedef struct {
    void* dl_handle;
    char loaded_path[MAX_MODULE_PATH_BYTES];
    bool loaded;
    levik_core_v1_abi_version_fn abi_version;
    levik_core_v1_describe_fn describe;
    levik_core_v1_self_test_fn self_test;
    levik_core_v1_prepare_fn prepare;
    levik_core_v1_prepare_with_paths_fn prepare_with_paths;
    levik_core_v1_prepare_with_paths_fn prepare_classified;
    levik_core_v1_start_fn start;
    levik_core_v1_stats_fn stats;
    levik_core_v1_network_changed_fn network_changed;
    levik_core_v1_wake_fn wake;
    levik_core_v1_set_power_mode_fn set_power_mode;
    levik_core_v1_stop_fn stop;
    levik_core_v1_free_string_fn free_string;
} loaded_module_t;

typedef struct {
    pthread_mutex_t mu;
    pthread_cond_t cv;
    bool active;
    uint64_t generation;
    uint32_t in_flight;
    jobject callback_ref;
    jmethodID protect_mid;
    jmethodID alternate_mid;
    jmethodID classified_mid;
    jmethodID event_mid;
} callback_slot_t;

static JavaVM* g_jvm = NULL;
static jclass g_string_cls = NULL;
static pthread_mutex_t g_module_mu = PTHREAD_MUTEX_INITIALIZER;
static loaded_module_t g_module = {0};

static callback_slot_t g_cb = {
    .mu = PTHREAD_MUTEX_INITIALIZER,
    .cv = PTHREAD_COND_INITIALIZER,
    .active = false,
    .generation = 0,
    .in_flight = 0,
    .callback_ref = NULL,
    .protect_mid = NULL,
    .event_mid = NULL,
};

static void secure_zero(void* ptr, size_t len) {
    if (ptr == NULL || len == 0) return;
    volatile unsigned char* p = (volatile unsigned char*)ptr;
    while (len--) {
        *p++ = 0;
    }
}

static void free_module_string(char* ptr, bool wipe) {
    if (ptr == NULL) return;
    if (wipe) {
        secure_zero(ptr, strlen(ptr));
    }
    if (g_module.free_string != NULL) {
        g_module.free_string(ptr);
    }
}

static jstring make_jstring(JNIEnv* env, const char* s) {
    if (s == NULL) return NULL;
    return (*env)->NewStringUTF(env, s);
}

static jobjectArray make_result_array(
    JNIEnv* env,
    int32_t code,
    const char* s1,
    const char* s2,
    const char* s3,
    int count
) {
    jclass string_cls = g_string_cls;
    bool local_cls = false;
    if (string_cls == NULL) {
        string_cls = (*env)->FindClass(env, "java/lang/String");
        if (string_cls == NULL) return NULL;
        local_cls = true;
    }
    jobjectArray arr = (*env)->NewObjectArray(env, count, string_cls, NULL);
    if (local_cls) {
        (*env)->DeleteLocalRef(env, string_cls);
    }
    if (arr == NULL) return NULL;

    char code_buf[32];
    snprintf(code_buf, sizeof(code_buf), "%d", code);
    jstring jcode = (*env)->NewStringUTF(env, code_buf);
    if (jcode != NULL) {
        (*env)->SetObjectArrayElement(env, arr, 0, jcode);
        (*env)->DeleteLocalRef(env, jcode);
    }
    if (count > 1 && s1 != NULL) {
        jstring j1 = make_jstring(env, s1);
        if (j1 != NULL) {
            (*env)->SetObjectArrayElement(env, arr, 1, j1);
            (*env)->DeleteLocalRef(env, j1);
        }
    }
    if (count > 2 && s2 != NULL) {
        jstring j2 = make_jstring(env, s2);
        if (j2 != NULL) {
            (*env)->SetObjectArrayElement(env, arr, 2, j2);
            (*env)->DeleteLocalRef(env, j2);
        }
    }
    if (count > 3 && s3 != NULL) {
        jstring j3 = make_jstring(env, s3);
        if (j3 != NULL) {
            (*env)->SetObjectArrayElement(env, arr, 3, j3);
            (*env)->DeleteLocalRef(env, j3);
        }
    }
    return arr;
}

static JNIEnv* acquire_env(bool* attached_out) {
    *attached_out = false;
    if (g_jvm == NULL) return NULL;
    JNIEnv* env = NULL;
    jint res = (*g_jvm)->GetEnv(g_jvm, (void**)&env, JNI_VERSION_1_6);
    if (res == JNI_OK && env != NULL) {
        return env;
    }
    if (res == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK && env != NULL) {
            *attached_out = true;
            return env;
        }
    }
    return NULL;
}

static void release_env(bool attached) {
    if (attached && g_jvm != NULL) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

static int32_t protect_fd(int32_t fd, void* user_ctx, bool alternate) {
    if (fd < 0) return 0;
    uint64_t expected_gen = (uint64_t)(uintptr_t)user_ctx;

    pthread_mutex_lock(&g_cb.mu);
    if (!g_cb.active || g_cb.generation != expected_gen || g_cb.callback_ref == NULL || g_cb.protect_mid == NULL) {
        pthread_mutex_unlock(&g_cb.mu);
        return 0;
    }
    g_cb.in_flight++;
    jobject cb_ref = g_cb.callback_ref;
    jmethodID classified = g_cb.classified_mid;
    jmethodID mid = alternate ? g_cb.alternate_mid : g_cb.protect_mid;
    pthread_mutex_unlock(&g_cb.mu);

    int32_t ok = 0;
    bool attached = false;
    JNIEnv* env = acquire_env(&attached);
    if (env != NULL) {
        jint res = classified != NULL
            ? (*env)->CallIntMethod(env, cb_ref, classified, (jint)fd, alternate ? JNI_TRUE : JNI_FALSE)
            : (*env)->CallBooleanMethod(env, cb_ref, mid, (jint)fd);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            ok = 0;
        } else {
            ok = res >= 1 && res <= (classified != NULL ? 3 : 1) ? res : 0;
        }
        release_env(attached);
    }

    pthread_mutex_lock(&g_cb.mu);
    g_cb.in_flight--;
    if (g_cb.in_flight == 0) {
        pthread_cond_broadcast(&g_cb.cv);
    }
    pthread_mutex_unlock(&g_cb.mu);

    return ok;
}

static int32_t bridge_protect_fd_cb(int32_t fd, void* user_ctx) {
    return protect_fd(fd, user_ctx, false);
}

static int32_t bridge_alternate_fd_cb(int32_t fd, void* user_ctx) {
    return protect_fd(fd, user_ctx, true);
}

static void bridge_event_cb(uint64_t handle, const char* event_json, void* user_ctx) {
    if (event_json == NULL) return;
    uint64_t expected_gen = (uint64_t)(uintptr_t)user_ctx;

    pthread_mutex_lock(&g_cb.mu);
    if (!g_cb.active || g_cb.generation != expected_gen || g_cb.callback_ref == NULL || g_cb.event_mid == NULL) {
        pthread_mutex_unlock(&g_cb.mu);
        return;
    }
    g_cb.in_flight++;
    jobject cb_ref = g_cb.callback_ref;
    jmethodID mid = g_cb.event_mid;
    pthread_mutex_unlock(&g_cb.mu);

    bool attached = false;
    JNIEnv* env = acquire_env(&attached);
    if (env != NULL) {
        jstring jevent = (*env)->NewStringUTF(env, event_json);
        if (jevent != NULL) {
            (*env)->CallVoidMethod(env, cb_ref, mid, (jlong)handle, jevent);
            (*env)->DeleteLocalRef(env, jevent);
        }
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        release_env(attached);
    }

    pthread_mutex_lock(&g_cb.mu);
    g_cb.in_flight--;
    if (g_cb.in_flight == 0) {
        pthread_cond_broadcast(&g_cb.cv);
    }
    pthread_mutex_unlock(&g_cb.mu);
}

static void clear_callback_slot(JNIEnv* env) {
    pthread_mutex_lock(&g_cb.mu);
    g_cb.active = false;
    while (g_cb.in_flight > 0) {
        pthread_cond_wait(&g_cb.cv, &g_cb.mu);
    }
    jobject old_ref = g_cb.callback_ref;
    g_cb.callback_ref = NULL;
    g_cb.protect_mid = NULL;
    g_cb.alternate_mid = NULL;
    g_cb.classified_mid = NULL;
    g_cb.event_mid = NULL;
    pthread_mutex_unlock(&g_cb.mu);

    if (old_ref != NULL && env != NULL) {
        (*env)->DeleteGlobalRef(env, old_ref);
    }
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    g_jvm = vm;
    JNIEnv* env = NULL;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) == JNI_OK && env != NULL) {
        jclass local = (*env)->FindClass(env, "java/lang/String");
        if (local != NULL) {
            g_string_cls = (jclass)(*env)->NewGlobalRef(env, local);
            (*env)->DeleteLocalRef(env, local);
        }
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeLoadModule(
    JNIEnv* env,
    jclass clazz,
    jstring jpath
) {
    (void)clazz;
    if (jpath == NULL) return LEVIK_CORE_ERR_INVALID_ARG;

    const char* path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (path == NULL) return LEVIK_CORE_ERR_INVALID_ARG;

    size_t path_len = strlen(path);
    if (path_len == 0 || path_len >= MAX_MODULE_PATH_BYTES || path[0] != '/') {
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return LEVIK_CORE_ERR_INVALID_ARG;
    }

    pthread_mutex_lock(&g_module_mu);
    if (g_module.loaded) {
        int same = (strcmp(g_module.loaded_path, path) == 0);
        pthread_mutex_unlock(&g_module_mu);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return same ? LEVIK_CORE_ERR_OK : LEVIK_HOST_ERR_ALREADY_LOADED_DIFFERENT;
    }

    void* handle = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (handle == NULL) {
        pthread_mutex_unlock(&g_module_mu);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return LEVIK_HOST_ERR_DLOPEN_FAILED;
    }

    loaded_module_t candidate = {0};
    candidate.dl_handle = handle;
    candidate.abi_version = (levik_core_v1_abi_version_fn)dlsym(handle, "levik_core_v1_abi_version");
    candidate.describe = (levik_core_v1_describe_fn)dlsym(handle, "levik_core_v1_describe");
    candidate.self_test = (levik_core_v1_self_test_fn)dlsym(handle, "levik_core_v1_self_test");
    candidate.prepare_classified = (levik_core_v1_prepare_with_paths_fn)dlsym(
        handle, "levik_core_v1_prepare_classified");
    candidate.prepare_with_paths = (levik_core_v1_prepare_with_paths_fn)dlsym(
        handle, "levik_core_v1_prepare_with_paths");
    candidate.prepare = (levik_core_v1_prepare_fn)dlsym(handle, "levik_core_v1_prepare");
    candidate.start = (levik_core_v1_start_fn)dlsym(handle, "levik_core_v1_start");
    candidate.stats = (levik_core_v1_stats_fn)dlsym(handle, "levik_core_v1_stats");
    candidate.network_changed = (levik_core_v1_network_changed_fn)dlsym(handle, "levik_core_v1_network_changed");
    candidate.wake = (levik_core_v1_wake_fn)dlsym(handle, "levik_core_v1_wake");
    candidate.set_power_mode = (levik_core_v1_set_power_mode_fn)dlsym(handle, "levik_core_v1_set_power_mode");
    candidate.stop = (levik_core_v1_stop_fn)dlsym(handle, "levik_core_v1_stop");
    candidate.free_string = (levik_core_v1_free_string_fn)dlsym(handle, "levik_core_v1_free_string");

    if (candidate.abi_version == NULL ||
        candidate.describe == NULL ||
        candidate.self_test == NULL ||
        candidate.prepare == NULL ||
        candidate.start == NULL ||
        candidate.stats == NULL ||
        candidate.network_changed == NULL ||
        candidate.wake == NULL ||
        candidate.stop == NULL ||
        candidate.free_string == NULL) {
        /* Never dlclose a Go runtime in-place; host process will exit cleanly on error. */
        pthread_mutex_unlock(&g_module_mu);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return LEVIK_HOST_ERR_SYMBOL_MISSING;
    }

    int32_t abi = candidate.abi_version();
    if (abi != 1) {
        pthread_mutex_unlock(&g_module_mu);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return LEVIK_HOST_ERR_ABI_MISMATCH;
    }

    memcpy(candidate.loaded_path, path, path_len + 1);
    candidate.loaded = true;
    g_module = candidate;

    pthread_mutex_unlock(&g_module_mu);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return LEVIK_CORE_ERR_OK;
}

JNIEXPORT jstring JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeGetLoadedPath(
    JNIEnv* env,
    jclass clazz
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    if (!g_module.loaded) {
        pthread_mutex_unlock(&g_module_mu);
        return NULL;
    }
    jstring result = (*env)->NewStringUTF(env, g_module.loaded_path);
    pthread_mutex_unlock(&g_module_mu);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeDescribe(
    JNIEnv* env,
    jclass clazz
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_describe_fn fn = g_module.loaded ? g_module.describe : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 3);
    }

    char* out_json = NULL;
    char* out_err = NULL;
    int32_t rc = fn(&out_json, &out_err);
    jobjectArray result = make_result_array(env, rc, out_json, out_err, NULL, 3);
    free_module_string(out_json, false);
    free_module_string(out_err, false);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeSelfTest(
    JNIEnv* env,
    jclass clazz,
    jstring jparams
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_self_test_fn fn = g_module.loaded ? g_module.self_test : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 3);
    }

    const char* params = NULL;
    if (jparams != NULL) {
        params = (*env)->GetStringUTFChars(env, jparams, NULL);
    }

    char* out_json = NULL;
    char* out_err = NULL;
    int32_t rc = fn(params != NULL ? params : "{}", &out_json, &out_err);

    if (params != NULL) {
        (*env)->ReleaseStringUTFChars(env, jparams, params);
    }

    jobjectArray result = make_result_array(env, rc, out_json, out_err, NULL, 3);
    free_module_string(out_json, false);
    free_module_string(out_err, false);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativePrepare(
    JNIEnv* env,
    jclass clazz,
    jstring jconfig,
    jobject jcallbacks
) {
    (void)clazz;
    if (jconfig == NULL || jcallbacks == NULL) {
        return make_result_array(env, LEVIK_CORE_ERR_INVALID_ARG, NULL, NULL, NULL, 4);
    }

    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_prepare_with_paths_fn with_paths = g_module.loaded ? g_module.prepare_with_paths : NULL;
    bool classified = g_module.loaded && g_module.prepare_classified != NULL;
    if (classified) with_paths = g_module.prepare_classified;
    levik_core_v1_prepare_fn fn = g_module.loaded ? g_module.prepare : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 4);
    }

    const char* config_utf = (*env)->GetStringUTFChars(env, jconfig, NULL);
    if (config_utf == NULL) {
        return make_result_array(env, LEVIK_CORE_ERR_INVALID_ARG, NULL, NULL, NULL, 4);
    }
    size_t config_len = strlen(config_utf);
    if (config_len == 0 || config_len > MAX_CONFIG_JSON_BYTES) {
        (*env)->ReleaseStringUTFChars(env, jconfig, config_utf);
        return make_result_array(env, LEVIK_CORE_ERR_INVALID_CONFIG, NULL, NULL, NULL, 4);
    }

    jclass cb_cls = (*env)->GetObjectClass(env, jcallbacks);
    if (cb_cls == NULL) {
        (*env)->ReleaseStringUTFChars(env, jconfig, config_utf);
        return make_result_array(env, LEVIK_CORE_ERR_INVALID_ARG, NULL, NULL, NULL, 4);
    }
    jmethodID classified_mid = classified
        ? (*env)->GetMethodID(env, cb_cls, "onProtectClassifiedFd", "(IZ)I") : NULL;
    jmethodID alternate_mid = (*env)->GetMethodID(env, cb_cls, "onProtectAlternateFd", "(I)Z");
    jmethodID protect_mid = (*env)->GetMethodID(env, cb_cls, "onProtectFd", "(I)Z");
    jmethodID event_mid = (*env)->GetMethodID(env, cb_cls, "onNativeEvent", "(JLjava/lang/String;)V");
    (*env)->DeleteLocalRef(env, cb_cls);
    if ((classified && classified_mid == NULL) || alternate_mid == NULL || protect_mid == NULL || event_mid == NULL) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->ReleaseStringUTFChars(env, jconfig, config_utf);
        return make_result_array(env, LEVIK_CORE_ERR_INVALID_ARG, NULL, NULL, NULL, 4);
    }

    jobject global_ref = (*env)->NewGlobalRef(env, jcallbacks);
    if (global_ref == NULL) {
        (*env)->ReleaseStringUTFChars(env, jconfig, config_utf);
        return make_result_array(env, LEVIK_CORE_ERR_INTERNAL, NULL, NULL, NULL, 4);
    }

    pthread_mutex_lock(&g_cb.mu);
    if (g_cb.active) {
        pthread_mutex_unlock(&g_cb.mu);
        (*env)->DeleteGlobalRef(env, global_ref);
        (*env)->ReleaseStringUTFChars(env, jconfig, config_utf);
        return make_result_array(env, LEVIK_CORE_ERR_BUSY, NULL, NULL, NULL, 4);
    }
    while (g_cb.in_flight > 0) {
        pthread_cond_wait(&g_cb.cv, &g_cb.mu);
    }
    jobject stale_ref = g_cb.callback_ref;
    g_cb.generation++;
    uint64_t current_gen = g_cb.generation;
    g_cb.callback_ref = global_ref;
    g_cb.protect_mid = protect_mid;
    g_cb.alternate_mid = alternate_mid;
    g_cb.classified_mid = classified_mid;
    g_cb.event_mid = event_mid;
    g_cb.active = true;
    pthread_mutex_unlock(&g_cb.mu);

    if (stale_ref != NULL) {
        (*env)->DeleteGlobalRef(env, stale_ref);
    }

    uint64_t out_handle = 0;
    char* out_json = NULL;
    char* out_err = NULL;
    void* gen_ctx = (void*)(uintptr_t)current_gen;

    int32_t rc = with_paths != NULL ? with_paths(
        config_utf,
        bridge_protect_fd_cb,
        bridge_alternate_fd_cb,
        gen_ctx,
        bridge_event_cb,
        gen_ctx,
        &out_handle,
        &out_json,
        &out_err
    ) : fn(
        config_utf,
        bridge_protect_fd_cb,
        gen_ctx,
        bridge_event_cb,
        gen_ctx,
        &out_handle,
        &out_json,
        &out_err
    );

    (*env)->ReleaseStringUTFChars(env, jconfig, config_utf);

    if (rc != LEVIK_CORE_ERR_OK) {
        clear_callback_slot(env);
    }

    char handle_buf[32];
    const char* handle_str = NULL;
    if (rc == LEVIK_CORE_ERR_OK) {
        snprintf(handle_buf, sizeof(handle_buf), "%llu", (unsigned long long)out_handle);
        handle_str = handle_buf;
    }

    jobjectArray result = make_result_array(env, rc, handle_str, out_json, out_err, 4);
    /* Wipe prepare out_json (contains ephemeral loopback SOCKS5 credentials) before free. */
    free_module_string(out_json, true);
    free_module_string(out_err, false);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeStart(
    JNIEnv* env,
    jclass clazz,
    jlong jhandle,
    jint timeout_ms
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_start_fn fn = g_module.loaded ? g_module.start : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 3);
    }

    char* out_json = NULL;
    char* out_err = NULL;
    int32_t rc = fn((uint64_t)jhandle, (int32_t)timeout_ms, &out_json, &out_err);
    jobjectArray result = make_result_array(env, rc, out_json, out_err, NULL, 3);
    free_module_string(out_json, false);
    free_module_string(out_err, false);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeStats(
    JNIEnv* env,
    jclass clazz,
    jlong jhandle
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_stats_fn fn = g_module.loaded ? g_module.stats : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 3);
    }

    char* out_json = NULL;
    char* out_err = NULL;
    int32_t rc = fn((uint64_t)jhandle, &out_json, &out_err);
    jobjectArray result = make_result_array(env, rc, out_json, out_err, NULL, 3);
    free_module_string(out_json, false);
    free_module_string(out_err, false);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeNetworkChanged(
    JNIEnv* env,
    jclass clazz,
    jlong jhandle,
    jint timeout_ms
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_network_changed_fn fn = g_module.loaded ? g_module.network_changed : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 2);
    }

    char* out_err = NULL;
    int32_t rc = fn((uint64_t)jhandle, (int32_t)timeout_ms, &out_err);
    jobjectArray result = make_result_array(env, rc, out_err, NULL, NULL, 2);
    free_module_string(out_err, false);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeWake(
    JNIEnv* env,
    jclass clazz,
    jlong jhandle,
    jint timeout_ms
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_wake_fn fn = g_module.loaded ? g_module.wake : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 2);
    }

    char* out_err = NULL;
    int32_t rc = fn((uint64_t)jhandle, (int32_t)timeout_ms, &out_err);
    jobjectArray result = make_result_array(env, rc, out_err, NULL, NULL, 2);
    free_module_string(out_err, false);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeSetPowerMode(
    JNIEnv* env,
    jobject thiz,
    jlong handle,
    jint mode_flags
) {
    (void)env;
    (void)thiz;
    pthread_mutex_lock(&g_module_mu);
    bool loaded = g_module.loaded;
    levik_core_v1_set_power_mode_fn fn = loaded ? g_module.set_power_mode : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (!loaded || fn == NULL) {
        /* Graceful no-op when module is not loaded or predates set_power_mode. */
        return LEVIK_CORE_ERR_OK;
    }
    return fn((uint64_t)handle, (uint32_t)mode_flags);
}

JNIEXPORT jobjectArray JNICALL
Java_com_leviknet_vpn_corehost_CoreNativeBridge_nativeStop(
    JNIEnv* env,
    jclass clazz,
    jlong jhandle,
    jint timeout_ms
) {
    (void)clazz;
    pthread_mutex_lock(&g_module_mu);
    levik_core_v1_stop_fn fn = g_module.loaded ? g_module.stop : NULL;
    pthread_mutex_unlock(&g_module_mu);

    if (fn == NULL) {
        clear_callback_slot(env);
        return make_result_array(env, LEVIK_HOST_ERR_NOT_LOADED, NULL, NULL, NULL, 2);
    }

    char* out_err = NULL;
    int32_t rc = fn((uint64_t)jhandle, (int32_t)timeout_ms, &out_err);
    clear_callback_slot(env);
    jobjectArray result = make_result_array(env, rc, out_err, NULL, NULL, 2);
    free_module_string(out_err, false);
    return result;
}
