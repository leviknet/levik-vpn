#ifndef LEVIK_CORE_HOST_V1_H
#define LEVIK_CORE_HOST_V1_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Host API v1 C-ABI contract shared by Tsubasa and future Direct dynamic transport modules
 * (TUIC, TrustTunnel).
 *
 * Ownership rules:
 * - Every non-NULL out_json / out_err returned by a module MUST be freed via
 *   levik_core_v1_free_string().
 * - protect_cb receives a live socket fd owned by the module; the host MUST NOT close it
 *   (dup for cross-process Binder transfer and close the dup before returning 1=ok or 0=fail).
 * - A loaded Go c-shared module MUST NEVER be dlclose()'d in-place; terminate the isolated
 *   process or switch to another pre-declared process slot to swap module versions.
 */
typedef int32_t (*levik_core_protect_fd_fn)(int32_t fd, void* user_ctx);
typedef void (*levik_core_event_fn)(uint64_t handle, const char* event_json, void* user_ctx);

typedef int32_t (*levik_core_v1_abi_version_fn)(void);
typedef int32_t (*levik_core_v1_describe_fn)(char** out_json, char** out_err);
typedef int32_t (*levik_core_v1_self_test_fn)(
    const char* params_json,
    char** out_json,
    char** out_err
);
typedef int32_t (*levik_core_v1_prepare_fn)(
    const char* config_json,
    levik_core_protect_fd_fn protect_cb,
    void* protect_ctx,
    levik_core_event_fn event_cb,
    void* event_ctx,
    uint64_t* out_handle,
    char** out_json,
    char** out_err
);
/* Optional extension. The ordinary prepare entry point remains mandatory. */
typedef int32_t (*levik_core_v1_prepare_with_paths_fn)(
    const char* config_json,
    levik_core_protect_fd_fn protect_cb,
    levik_core_protect_fd_fn alternate_cb,
    void* protect_ctx,
    levik_core_event_fn event_cb,
    void* event_ctx,
    uint64_t* out_handle,
    char** out_json,
    char** out_err
);
typedef int32_t (*levik_core_v1_start_fn)(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_json,
    char** out_err
);
typedef int32_t (*levik_core_v1_stats_fn)(
    uint64_t handle,
    char** out_json,
    char** out_err
);
typedef int32_t (*levik_core_v1_network_changed_fn)(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_err
);
typedef int32_t (*levik_core_v1_wake_fn)(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_err
);

/* Optional Host API v1 power-mode hint flags for levik_core_v1_set_power_mode. */
#define LEVIK_CORE_V1_POWER_INTERACTIVE   0u
#define LEVIK_CORE_V1_POWER_SCREEN_OFF    1u
#define LEVIK_CORE_V1_POWER_DOZE_OR_SAVER 2u
#define LEVIK_CORE_V1_POWER_PRIMARY_CELL  4u

/* Optional v1 extension: non-blocking power/radio mode hint. */
typedef int32_t (*levik_core_v1_set_power_mode_fn)(
    uint64_t handle,
    uint32_t mode_flags
);

typedef int32_t (*levik_core_v1_stop_fn)(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_err
);
typedef void (*levik_core_v1_free_string_fn)(char* ptr);

enum {
    LEVIK_CORE_ERR_OK = 0,
    LEVIK_CORE_ERR_INVALID_ARG = 1,
    LEVIK_CORE_ERR_INVALID_CONFIG = 2,
    LEVIK_CORE_ERR_UNSUPPORTED_SCHEMA = 3,
    LEVIK_CORE_ERR_UNSUPPORTED_GENERATION = 4,
    LEVIK_CORE_ERR_INVALID_HANDLE = 5,
    LEVIK_CORE_ERR_WRONG_STATE = 6,
    LEVIK_CORE_ERR_BIND_FAILED = 7,
    LEVIK_CORE_ERR_PROTECT_FAILED = 8,
    LEVIK_CORE_ERR_HANDSHAKE_FAILED = 9,
    LEVIK_CORE_ERR_TIMEOUT = 10,
    LEVIK_CORE_ERR_CAPABILITY_MISSING = 11,
    LEVIK_CORE_ERR_SELF_TEST_FAILED = 12,
    LEVIK_CORE_ERR_BUSY = 13,
    LEVIK_CORE_ERR_INTERNAL = 14,

    /* Host JNI bridge specific codes (>= 100) */
    LEVIK_HOST_ERR_NOT_LOADED = 100,
    LEVIK_HOST_ERR_ALREADY_LOADED_DIFFERENT = 101,
    LEVIK_HOST_ERR_DLOPEN_FAILED = 102,
    LEVIK_HOST_ERR_SYMBOL_MISSING = 103,
    LEVIK_HOST_ERR_ABI_MISMATCH = 104
};

#ifdef __cplusplus
}
#endif

#endif /* LEVIK_CORE_HOST_V1_H */
