/*
 * Levik VPN Android Direct — Host API v1 C-ABI Contract
 *
 * Shared native module interface for dynamically loadable transport cores
 * (Tsubasa, and future TUIC / TrustTunnel v1 adapters).
 *
 * Ownership & lifecycle rules:
 *  - Every module is compiled as a position-independent shared library
 *    (Go -buildmode=c-shared, 16 KiB PT_LOAD alignment, no os.Exit).
 *  - Loaded into an isolated CoreHostService process via dlopen(RTLD_NOW|RTLD_LOCAL)
 *    from a verified, read-only (0444) internal path chosen by the APK.
 *  - Never dlclose() a loaded Go runtime; process termination reclaims it.
 *  - Every non-NULL out_json / out_err pointer returned by a call MUST be freed
 *    with levik_core_v1_free_string(). Callers MUST wipe secret-bearing buffers
 *    (specifically prepare() out_json containing loopback SOCKS5 credentials)
 *    before calling levik_core_v1_free_string().
 *  - protect_cb receives a live OS socket fd synchronously BEFORE connect/send.
 *    The module owns fd; the host MUST NOT close fd directly (dup() for Binder
 *    IPC and close the dup before returning). Returning anything other than 1
 *    aborts socket creation fail-closed.
 */
#ifndef LEVIK_CORE_V1_H
#define LEVIK_CORE_V1_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define LEVIK_CORE_HOST_API_V1 1

/* Stable Host API v1 error codes. */
enum levik_core_v1_error {
    LEVIK_CORE_OK                         = 0,
    LEVIK_CORE_ERR_INVALID_ARG            = 1,
    LEVIK_CORE_ERR_INVALID_CONFIG         = 2,
    LEVIK_CORE_ERR_UNSUPPORTED_SCHEMA     = 3,
    LEVIK_CORE_ERR_UNSUPPORTED_GENERATION = 4,
    LEVIK_CORE_ERR_INVALID_HANDLE         = 5,
    LEVIK_CORE_ERR_WRONG_STATE            = 6,
    LEVIK_CORE_ERR_BIND_FAILED            = 7,
    LEVIK_CORE_ERR_PROTECT_FAILED         = 8,
    LEVIK_CORE_ERR_HANDSHAKE_FAILED       = 9,
    LEVIK_CORE_ERR_TIMEOUT                = 10,
    LEVIK_CORE_ERR_CAPABILITY_MISSING     = 11,
    LEVIK_CORE_ERR_SELF_TEST_FAILED       = 12,
    LEVIK_CORE_ERR_BUSY                   = 13,
    LEVIK_CORE_ERR_INTERNAL               = 14
};

/*
 * Synchronous outbound socket protection callback.
 * Returns 1 if fd was protected and bound to the physical network, 0 otherwise.
 * Host MUST NOT close fd.
 */
typedef int32_t (*levik_core_protect_fd_fn)(int32_t fd, void* user_ctx);

/*
 * Optional asynchronous event callback (nullable).
 * event_json is valid only for the duration of the callback invocation.
 * Example: {"type":"terminal_error","code":"socks_listener_failed"}
 */
typedef void (*levik_core_event_fn)(uint64_t handle, const char* event_json, void* user_ctx);

/* Returns LEVIK_CORE_HOST_API_V1 (1). */
int32_t levik_core_v1_abi_version(void);

/* Returns module metadata JSON without opening sockets or requiring credentials. */
int32_t levik_core_v1_describe(char** out_json, char** out_err);

/* Runs offline module self-test (crypto, FEC/presets, config validation, loopback SOCKS5 auth). */
int32_t levik_core_v1_self_test(const char* params_json, char** out_json, char** out_err);

/*
 * Validates minimal config JSON, binds 127.0.0.1:0 SOCKS5 listener with fresh
 * per-session random username/password, and returns a handle (max 1 live handle/process).
 * protect_cb is REQUIRED.
 */
int32_t levik_core_v1_prepare(
    const char* config_json,
    levik_core_protect_fd_fn protect_cb,
    void* protect_ctx,
    levik_core_event_fn event_cb,
    void* event_ctx,
    uint64_t* out_handle,
    char** out_json,
    char** out_err
);

/* Optional v1 extensions. Legacy callbacks return 1 for a successful bind.
 * Classified callbacks return 1 (unknown), 2 (Wi-Fi) or 3 (mobile) only
 * after a successful bind. All other results must reject the socket. */
int32_t levik_core_v1_prepare_with_paths(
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
int32_t levik_core_v1_prepare_classified(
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

/*
 * Performs transport handshake over protected sockets, verifies required capabilities,
 * and opens the SOCKS5 accept loop. Bounded by timeout_ms (default 15000).
 */
int32_t levik_core_v1_start(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_json,
    char** out_err
);

/* Non-blocking sanitized telemetry/status snapshot (no secrets, URLs, or traffic). */
int32_t levik_core_v1_stats(
    uint64_t handle,
    char** out_json,
    char** out_err
);

/* Notifies transport of a physical network transition (Wi-Fi <-> LTE, default route change). */
int32_t levik_core_v1_network_changed(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_err
);

/* Notifies transport of device wake from Doze/suspend. */
int32_t levik_core_v1_wake(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_err
);

/* Optional Host API v1 power-mode hint flags for levik_core_v1_set_power_mode. */
#define LEVIK_CORE_V1_POWER_INTERACTIVE   0u
#define LEVIK_CORE_V1_POWER_SCREEN_OFF    1u
#define LEVIK_CORE_V1_POWER_DOZE_OR_SAVER 2u
#define LEVIK_CORE_V1_POWER_PRIMARY_CELL  4u

/*
 * Optional v1 extension: informs the active session of host power/radio state
 * (bitmask of LEVIK_CORE_V1_POWER_* flags). Safe to call repeatedly; non-blocking.
 */
int32_t levik_core_v1_set_power_mode(
    uint64_t handle,
    uint32_t mode_flags
);

/* Idempotent bounded shutdown; closes listeners, relays, wire, and zeroes in-memory secrets. */
int32_t levik_core_v1_stop(
    uint64_t handle,
    int32_t timeout_ms,
    char** out_err
);

/* Frees a string allocated by this module (out_json / out_err). Safe on NULL. */
void levik_core_v1_free_string(char* ptr);

#ifdef __cplusplus
}
#endif

#endif /* LEVIK_CORE_V1_H */
