package main

/*
#include <stdint.h>
#include <stdlib.h>

typedef int32_t (*levik_core_protect_fd_fn)(int32_t fd, void* user_ctx);
typedef void (*levik_core_event_fn)(uint64_t handle, const char* event_json, void* user_ctx);

static inline int32_t levik_invoke_protect_cb(levik_core_protect_fd_fn fn, int32_t fd, void* user_ctx) {
    if (fn == NULL) {
        return 0;
    }
    return fn(fd, user_ctx);
}

static inline void levik_invoke_event_cb(levik_core_event_fn fn, uint64_t handle, const char* event_json, void* user_ctx) {
    if (fn != NULL) {
        fn(handle, event_json, user_ctx);
    }
}
*/
import "C"

import (
	"encoding/json"
	"unsafe"

	"github.com/leviknet/levik-core-tsubasa/internal/core"
	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

var globalManager = core.NewManager()

func main() {}

func setOutString(dst **C.char, value string) {
	if dst == nil {
		return
	}
	*dst = C.CString(value)
}

func clearOutString(dst **C.char) {
	if dst != nil {
		*dst = nil
	}
}

func writeJSONOrError(outJSON **C.char, outErr **C.char, value any) C.int32_t {
	raw, err := json.Marshal(value)
	if err != nil {
		return writeError(outErr, hostapi.NewError(hostapi.CodeInternal, "failed to encode JSON response"))
	}
	defer hostapi.WipeBytes(raw)
	clearOutString(outErr)
	setOutString(outJSON, string(raw))
	return C.int32_t(hostapi.CodeOK)
}

func writeError(outErr **C.char, err error) C.int32_t {
	he := hostapi.AsHostError(err)
	setOutString(outErr, he.JSON())
	return C.int32_t(he.Code)
}

//export levik_core_v1_abi_version
func levik_core_v1_abi_version() C.int32_t {
	return C.int32_t(hostapi.HostAPIVersion)
}

//export levik_core_v1_describe
func levik_core_v1_describe(out_json **C.char, out_err **C.char) C.int32_t {
	clearOutString(out_json)
	clearOutString(out_err)
	if out_json == nil {
		return writeError(out_err, hostapi.NewError(hostapi.CodeInvalidArg, "out_json is required"))
	}
	return writeJSONOrError(out_json, out_err, globalManager.Describe())
}

//export levik_core_v1_self_test
func levik_core_v1_self_test(params_json *C.char, out_json **C.char, out_err **C.char) C.int32_t {
	clearOutString(out_json)
	clearOutString(out_err)
	if out_json == nil {
		return writeError(out_err, hostapi.NewError(hostapi.CodeInvalidArg, "out_json is required"))
	}
	var params []byte
	if params_json != nil {
		params = []byte(C.GoString(params_json))
	}
	resp, err := globalManager.SelfTest(params)
	if err != nil {
		return writeError(out_err, err)
	}
	return writeJSONOrError(out_json, out_err, resp)
}

//export levik_core_v1_prepare
func levik_core_v1_prepare(
	config_json *C.char,
	protect_cb C.levik_core_protect_fd_fn,
	protect_ctx unsafe.Pointer,
	event_cb C.levik_core_event_fn,
	event_ctx unsafe.Pointer,
	out_handle *C.uint64_t,
	out_json **C.char,
	out_err **C.char,
) C.int32_t {
	return levik_core_v1_prepare_with_paths(config_json, protect_cb, nil, protect_ctx, event_cb, event_ctx, out_handle, out_json, out_err)
}

//export levik_core_v1_prepare_with_paths
func levik_core_v1_prepare_with_paths(
	config_json *C.char,
	protect_cb C.levik_core_protect_fd_fn,
	alternate_cb C.levik_core_protect_fd_fn,
	protect_ctx unsafe.Pointer,
	event_cb C.levik_core_event_fn,
	event_ctx unsafe.Pointer,
	out_handle *C.uint64_t,
	out_json **C.char,
	out_err **C.char,
) C.int32_t {
	return preparePaths(false, config_json, protect_cb, alternate_cb, protect_ctx, event_cb, event_ctx, out_handle, out_json, out_err)
}

//export levik_core_v1_prepare_classified
func levik_core_v1_prepare_classified(
	config_json *C.char,
	protect_cb C.levik_core_protect_fd_fn,
	alternate_cb C.levik_core_protect_fd_fn,
	protect_ctx unsafe.Pointer,
	event_cb C.levik_core_event_fn,
	event_ctx unsafe.Pointer,
	out_handle *C.uint64_t,
	out_json **C.char,
	out_err **C.char,
) C.int32_t {
	return preparePaths(true, config_json, protect_cb, alternate_cb, protect_ctx, event_cb, event_ctx, out_handle, out_json, out_err)
}

func preparePaths(classified bool,
	config_json *C.char,
	protect_cb C.levik_core_protect_fd_fn,
	alternate_cb C.levik_core_protect_fd_fn,
	protect_ctx unsafe.Pointer,
	event_cb C.levik_core_event_fn,
	event_ctx unsafe.Pointer,
	out_handle *C.uint64_t,
	out_json **C.char,
	out_err **C.char,
) C.int32_t {
	clearOutString(out_json)
	clearOutString(out_err)
	if out_handle != nil {
		*out_handle = 0
	}
	if config_json == nil || out_handle == nil || out_json == nil || protect_cb == nil {
		return writeError(out_err, hostapi.NewError(hostapi.CodeInvalidArg, "config_json, protect_cb, out_handle, and out_json are required"))
	}

	rawConfig := []byte(C.GoString(config_json))
	defer hostapi.WipeBytes(rawConfig)

	bind := func(fn C.levik_core_protect_fd_fn) core.ClassifiedProtectFunc {
		if fn == nil {
			return nil
		}
		return func(fd int32) int32 {
			code := int32(C.levik_invoke_protect_cb(fn, C.int32_t(fd), protect_ctx))
			if !classified && code != 1 {
				return 0
			}
			return code
		}
	}
	var eventFn core.EventFunc
	if event_cb != nil {
		eventFn = func(handle uint64, eventJSON string) {
			cEvent := C.CString(eventJSON)
			defer C.free(unsafe.Pointer(cEvent))
			C.levik_invoke_event_cb(event_cb, C.uint64_t(handle), cEvent, event_ctx)
		}
	}

	handle, resp, err := globalManager.PrepareClassified(rawConfig, bind(protect_cb), bind(alternate_cb), eventFn)
	if err != nil {
		return writeError(out_err, err)
	}
	code := writeJSONOrError(out_json, out_err, resp)
	if code != C.int32_t(hostapi.CodeOK) {
		_ = globalManager.Stop(handle, hostapi.MinStopTimeoutMs)
		*out_handle = 0
		return code
	}
	*out_handle = C.uint64_t(handle)
	return code
}

//export levik_core_v1_start
func levik_core_v1_start(handle C.uint64_t, timeout_ms C.int32_t, out_json **C.char, out_err **C.char) C.int32_t {
	clearOutString(out_json)
	clearOutString(out_err)
	if out_json == nil {
		return writeError(out_err, hostapi.NewError(hostapi.CodeInvalidArg, "out_json is required"))
	}
	resp, err := globalManager.Start(uint64(handle), int(timeout_ms))
	if err != nil {
		return writeError(out_err, err)
	}
	return writeJSONOrError(out_json, out_err, resp)
}

//export levik_core_v1_stats
func levik_core_v1_stats(handle C.uint64_t, out_json **C.char, out_err **C.char) C.int32_t {
	clearOutString(out_json)
	clearOutString(out_err)
	if out_json == nil {
		return writeError(out_err, hostapi.NewError(hostapi.CodeInvalidArg, "out_json is required"))
	}
	resp, err := globalManager.Stats(uint64(handle))
	if err != nil {
		return writeError(out_err, err)
	}
	return writeJSONOrError(out_json, out_err, resp)
}

//export levik_core_v1_network_changed
func levik_core_v1_network_changed(handle C.uint64_t, timeout_ms C.int32_t, out_err **C.char) C.int32_t {
	clearOutString(out_err)
	if err := globalManager.NetworkChanged(uint64(handle), int(timeout_ms)); err != nil {
		return writeError(out_err, err)
	}
	return C.int32_t(hostapi.CodeOK)
}

//export levik_core_v1_wake
func levik_core_v1_wake(handle C.uint64_t, timeout_ms C.int32_t, out_err **C.char) C.int32_t {
	clearOutString(out_err)
	if err := globalManager.Wake(uint64(handle), int(timeout_ms)); err != nil {
		return writeError(out_err, err)
	}
	return C.int32_t(hostapi.CodeOK)
}

//export levik_core_v1_set_power_mode
func levik_core_v1_set_power_mode(handle C.uint64_t, mode_flags C.uint32_t) C.int32_t {
	if err := globalManager.SetPowerMode(uint64(handle), uint32(mode_flags)); err != nil {
		return C.int32_t(hostapi.AsHostError(err).Code)
	}
	return C.int32_t(hostapi.CodeOK)
}

//export levik_core_v1_stop
func levik_core_v1_stop(handle C.uint64_t, timeout_ms C.int32_t, out_err **C.char) C.int32_t {
	clearOutString(out_err)
	if err := globalManager.Stop(uint64(handle), int(timeout_ms)); err != nil {
		return writeError(out_err, err)
	}
	return C.int32_t(hostapi.CodeOK)
}

//export levik_core_v1_free_string
func levik_core_v1_free_string(ptr *C.char) {
	if ptr != nil {
		C.free(unsafe.Pointer(ptr))
	}
}
