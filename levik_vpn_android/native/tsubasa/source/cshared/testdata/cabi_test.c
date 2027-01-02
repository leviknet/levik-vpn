#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "levik_core_v1.h"

typedef int32_t (*abi_version_fn)(void);
typedef int32_t (*describe_fn)(char** out_json, char** out_err);
typedef int32_t (*self_test_fn)(const char* params_json, char** out_json, char** out_err);
typedef int32_t (*prepare_fn)(
    const char* config_json,
    levik_core_protect_fd_fn protect_cb,
    void* protect_ctx,
    levik_core_event_fn event_cb,
    void* event_ctx,
    uint64_t* out_handle,
    char** out_json,
    char** out_err
);
typedef int32_t (*start_fn)(uint64_t handle, int32_t timeout_ms, char** out_json, char** out_err);
typedef int32_t (*stats_fn)(uint64_t handle, char** out_json, char** out_err);
typedef int32_t (*control_fn)(uint64_t handle, int32_t timeout_ms, char** out_err);
typedef int32_t (*set_power_mode_fn)(uint64_t handle, uint32_t mode_flags);
typedef void (*free_string_fn)(char* ptr);

static int32_t allow_protect_cb(int32_t fd, void* ctx) {
    int32_t* calls = (int32_t*)ctx;
    if (calls != NULL) {
        (*calls)++;
    }
    return fd >= 0 ? 1 : 0;
}

static int32_t deny_protect_cb(int32_t fd, void* ctx) {
    (void)fd;
    int32_t* calls = (int32_t*)ctx;
    if (calls != NULL) {
        (*calls)++;
    }
    return 0;
}

static void wipe_and_free(free_string_fn free_str, char* s) {
    if (s == NULL) {
        return;
    }
    volatile char* p = (volatile char*)s;
    while (*p != '\0') {
        *p++ = 0;
    }
    free_str(s);
}

static void* must_sym(void* lib, const char* name) {
    dlerror();
    void* sym = dlsym(lib, name);
    const char* err = dlerror();
    if (err != NULL || sym == NULL) {
        fprintf(stderr, "dlsym(%s) failed: %s\n", name, err ? err : "NULL");
        exit(2);
    }
    return sym;
}

int main(int argc, char** argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: cabi_test <lib_path> [config_json]\n");
        return 2;
    }
    const char* lib_path = argv[1];
    const char* cfg_json = argc >= 3 ? argv[2] : NULL;

    void* lib = dlopen(lib_path, RTLD_NOW | RTLD_LOCAL);
    if (lib == NULL) {
        fprintf(stderr, "dlopen(%s) failed: %s\n", lib_path, dlerror());
        return 2;
    }

    abi_version_fn abi_version = (abi_version_fn)must_sym(lib, "levik_core_v1_abi_version");
    describe_fn describe = (describe_fn)must_sym(lib, "levik_core_v1_describe");
    self_test_fn self_test = (self_test_fn)must_sym(lib, "levik_core_v1_self_test");
    prepare_fn prepare = (prepare_fn)must_sym(lib, "levik_core_v1_prepare");
    start_fn start = (start_fn)must_sym(lib, "levik_core_v1_start");
    stats_fn stats = (stats_fn)must_sym(lib, "levik_core_v1_stats");
    control_fn net_changed = (control_fn)must_sym(lib, "levik_core_v1_network_changed");
    control_fn wake = (control_fn)must_sym(lib, "levik_core_v1_wake");
    set_power_mode_fn set_power_mode = (set_power_mode_fn)must_sym(lib, "levik_core_v1_set_power_mode");
    control_fn stop = (control_fn)must_sym(lib, "levik_core_v1_stop");
    free_string_fn free_str = (free_string_fn)must_sym(lib, "levik_core_v1_free_string");

    int32_t ver = abi_version();
    if (ver != LEVIK_CORE_HOST_API_V1) {
        fprintf(stderr, "unexpected abi_version: %d\n", ver);
        return 3;
    }

    char* out_json = NULL;
    char* out_err = NULL;
    int32_t rc = describe(&out_json, &out_err);
    if (rc != LEVIK_CORE_OK || out_json == NULL || out_err != NULL) {
        fprintf(stderr, "describe failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 4;
    }
    printf("DESCRIBE:%s\n", out_json);
    free_str(out_json);
    out_json = NULL;

    rc = self_test("{\"timeoutMs\":5000}", &out_json, &out_err);
    if (rc != LEVIK_CORE_OK || out_json == NULL || out_err != NULL) {
        fprintf(stderr, "self_test failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 5;
    }
    printf("SELFTEST:%s\n", out_json);
    free_str(out_json);
    out_json = NULL;

    if (cfg_json == NULL) {
        free_str(NULL);
        /* Do NOT dlclose Go c-shared runtime; process exit cleans up. */
        return 0;
    }

    /* 1. NULL protect_cb must fail with INVALID_ARG. */
    uint64_t handle = 0;
    rc = prepare(cfg_json, NULL, NULL, NULL, NULL, &handle, &out_json, &out_err);
    if (rc != LEVIK_CORE_ERR_INVALID_ARG) {
        fprintf(stderr, "expected INVALID_ARG for NULL protect_cb, got %d\n", rc);
        return 6;
    }
    free_str(out_err);
    out_err = NULL;

    /* 2. Deny protect_cb must fail closed on start with PROTECT_FAILED. */
    int32_t deny_calls = 0;
    rc = prepare(cfg_json, deny_protect_cb, &deny_calls, NULL, NULL, &handle, &out_json, &out_err);
    if (rc != LEVIK_CORE_OK || handle == 0 || out_json == NULL) {
        fprintf(stderr, "prepare(deny) failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 7;
    }
    wipe_and_free(free_str, out_json);
    out_json = NULL;

    rc = start(handle, 5000, &out_json, &out_err);
    if (rc != LEVIK_CORE_ERR_PROTECT_FAILED || deny_calls <= 0) {
        fprintf(stderr, "expected PROTECT_FAILED with calls>0, got rc=%d calls=%d err=%s\n",
                rc, deny_calls, out_err ? out_err : "(null)");
        return 8;
    }
    free_str(out_err);
    out_err = NULL;

    rc = stop(handle, 3000, &out_err);
    if (rc != LEVIK_CORE_OK) {
        fprintf(stderr, "stop(deny) failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 9;
    }

    /* 3. Allow protect_cb full lifecycle: prepare -> start -> stats -> network_changed -> wake -> stop (x2). */
    int32_t allow_calls = 0;
    handle = 0;
    rc = prepare(cfg_json, allow_protect_cb, &allow_calls, NULL, NULL, &handle, &out_json, &out_err);
    if (rc != LEVIK_CORE_OK || handle == 0 || out_json == NULL) {
        fprintf(stderr, "prepare(allow) failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 10;
    }
    wipe_and_free(free_str, out_json);
    out_json = NULL;

    rc = start(handle, 10000, &out_json, &out_err);
    if (rc != LEVIK_CORE_OK || out_json == NULL || allow_calls <= 0) {
        fprintf(stderr, "start(allow) failed: rc=%d calls=%d err=%s\n",
                rc, allow_calls, out_err ? out_err : "(null)");
        return 11;
    }
    printf("START:%s\n", out_json);
    free_str(out_json);
    out_json = NULL;

    rc = stats(handle, &out_json, &out_err);
    if (rc != LEVIK_CORE_OK || out_json == NULL) {
        fprintf(stderr, "stats failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 12;
    }
    printf("STATS:%s\n", out_json);
    free_str(out_json);
    out_json = NULL;

    int32_t before_net = allow_calls;
    rc = net_changed(handle, 5000, &out_err);
    if (rc != LEVIK_CORE_OK || allow_calls <= before_net) {
        fprintf(stderr, "network_changed failed: rc=%d before=%d after=%d err=%s\n",
                rc, before_net, allow_calls, out_err ? out_err : "(null)");
        return 13;
    }

    int32_t before_wake = allow_calls;
    rc = wake(handle, 5000, &out_err);
    if (rc != LEVIK_CORE_OK || allow_calls <= before_wake) {
        fprintf(stderr, "wake failed: rc=%d before=%d after=%d err=%s\n",
                rc, before_wake, allow_calls, out_err ? out_err : "(null)");
        return 14;
    }

    if (set_power_mode(0, LEVIK_CORE_V1_POWER_SCREEN_OFF) != LEVIK_CORE_ERR_INVALID_HANDLE) {
        fprintf(stderr, "expected INVALID_HANDLE for handle 0 in set_power_mode\n");
        return 17;
    }
    rc = set_power_mode(handle, LEVIK_CORE_V1_POWER_SCREEN_OFF | LEVIK_CORE_V1_POWER_PRIMARY_CELL);
    if (rc != LEVIK_CORE_OK) {
        fprintf(stderr, "set_power_mode(screen_off|primary_cell) failed: rc=%d\n", rc);
        return 18;
    }
    rc = set_power_mode(handle, LEVIK_CORE_V1_POWER_DOZE_OR_SAVER);
    if (rc != LEVIK_CORE_OK) {
        fprintf(stderr, "set_power_mode(doze_or_saver) failed: rc=%d\n", rc);
        return 19;
    }
    rc = set_power_mode(handle, LEVIK_CORE_V1_POWER_INTERACTIVE);
    if (rc != LEVIK_CORE_OK) {
        fprintf(stderr, "set_power_mode(interactive) failed: rc=%d\n", rc);
        return 20;
    }

    rc = stop(handle, 3000, &out_err);
    if (rc != LEVIK_CORE_OK) {
        fprintf(stderr, "stop #1 failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 15;
    }
    rc = stop(handle, 3000, &out_err);
    if (rc != LEVIK_CORE_OK) {
        fprintf(stderr, "stop #2 (idempotent) failed: rc=%d err=%s\n", rc, out_err ? out_err : "(null)");
        return 16;
    }

    free_str(NULL);
    return 0;
}
