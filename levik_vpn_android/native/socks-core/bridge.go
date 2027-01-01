// Host API v1 for the two pinned sing-box helpers. A host slot owns one session.
// The helper's existing protect_path and wake_path stay attached to the VPN service.
package main

/*
#include <stdint.h>
#include <stdlib.h>
typedef int32_t (*protect_fn)(int32_t,void*);
typedef void (*event_fn)(uint64_t,const char*,void*);
*/
import "C"

import (
	"context"
	"encoding/json"
	"net"
	"runtime/debug"
	"strings"
	"sync"
	"time"
	"unsafe"
)

var moduleID, moduleBuild, upstream, generations, androidABI string

type message = map[string]any
type listenerConfig struct {
	Type   string
	Listen string
	Port   int `json:"listen_port"`
	Users  []struct{ Username, Password string }
}
type configEnvelope struct {
	Inbounds  []listenerConfig
	Outbounds []struct {
		Type    string
		Protect string `json:"protect_path"`
		TLS     struct{ Enabled bool }
	}
}
type sessionState struct {
	sync.Mutex
	id      uint64
	pending []byte
	port    int
	cancel  context.CancelFunc
	closed  <-chan struct{}
	since   time.Time
}

var current sessionState

func send(dst **C.char, data message) C.int32_t {
	b, err := json.Marshal(data)
	if dst == nil || err != nil {
		return 1
	}
	*dst = C.CString(string(b))
	return 0
}

func fail(dst **C.char) C.int32_t {
	send(dst, message{"code": "module_failed"})
	return 1
}

//export levik_core_v1_abi_version
func levik_core_v1_abi_version() C.int32_t { return 1 }

//export levik_core_v1_describe
func levik_core_v1_describe(out, problem **C.char) C.int32_t {
	return send(out, message{"hostApi": 1, "moduleId": moduleID, "levikBuild": moduleBuild, "upstreamVersion": upstream,
		"supportedConfigSchemas": []int{1}, "supportedGenerations": strings.Split(generations, ","),
		"capabilities": []string{"streams", "datagrams"}, "abi": androidABI})
}

//export levik_core_v1_self_test
func levik_core_v1_self_test(params *C.char, out, problem **C.char) C.int32_t {
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fail(problem)
	}
	if l.Close() != nil || moduleID == "" || moduleBuild == "" || androidABI == "" {
		return fail(problem)
	}
	return send(out, message{"ok": true, "moduleId": moduleID, "levikBuild": moduleBuild, "checks": []string{"loopback"}})
}

//export levik_core_v1_prepare
func levik_core_v1_prepare(input *C.char, protect C.protect_fn, protection unsafe.Pointer, event C.event_fn, events unsafe.Pointer, handle *C.uint64_t, out, problem **C.char) C.int32_t {
	current.Lock()
	defer current.Unlock()
	if input == nil || handle == nil || out == nil || current.pending != nil || current.cancel != nil {
		return fail(problem)
	}
	data := []byte(C.GoString(input))
	var c configEnvelope
	if json.Unmarshal(data, &c) != nil || len(c.Inbounds) != 1 || len(c.Outbounds) != 1 {
		clear(data)
		return fail(problem)
	}
	in, remote := c.Inbounds[0], c.Outbounds[0]
	if in.Type != "socks" || in.Listen != "127.0.0.1" || in.Port < 1024 || in.Port > 65535 || len(in.Users) != 1 ||
		in.Users[0].Username == "" || in.Users[0].Password == "" || remote.Type != moduleID || !remote.TLS.Enabled ||
		!strings.HasPrefix(remote.Protect, "@levik_"+moduleID+"_protect_") {
		clear(data)
		return fail(problem)
	}
	current.id++
	current.pending = data
	current.port = in.Port
	*handle = C.uint64_t(current.id)
	return send(out, message{"sessionId": moduleID + "-local", "listenHost": in.Listen, "listenPort": in.Port,
		"socksUsername": in.Users[0].Username, "socksPassword": in.Users[0].Password})
}

//export levik_core_v1_start
func levik_core_v1_start(handle C.uint64_t, timeout C.int32_t, out, problem **C.char) C.int32_t {
	current.Lock()
	defer current.Unlock()
	if current.id != uint64(handle) || current.pending == nil {
		return fail(problem)
	}
	debug.SetMemoryLimit(64 << 20)
	ctx, cancel := context.WithCancel(context.Background())
	done, err := startTransport(ctx, current.pending)
	clear(current.pending)
	current.pending = nil
	if err != nil {
		cancel()
		return fail(problem)
	}
	current.cancel = cancel
	current.closed = done
	current.since = time.Now()
	return send(out, message{"connected": true, "listenHost": "127.0.0.1", "listenPort": current.port})
}

//export levik_core_v1_stats
func levik_core_v1_stats(handle C.uint64_t, out, problem **C.char) C.int32_t {
	current.Lock()
	defer current.Unlock()
	if current.id != uint64(handle) || current.cancel == nil {
		return fail(problem)
	}
	select {
	case <-current.closed:
		return send(out, message{"connected": false, "state": "stopped"})
	default:
	}
	return send(out, message{"connected": true, "state": "running", "uptimeMs": time.Since(current.since).Milliseconds()})
}

//export levik_core_v1_network_changed
func levik_core_v1_network_changed(handle C.uint64_t, timeout C.int32_t, problem **C.char) C.int32_t {
	return fail(problem) // Request the same reconnect as the bundled helper.
}

//export levik_core_v1_wake
func levik_core_v1_wake(handle C.uint64_t, timeout C.int32_t, problem **C.char) C.int32_t {
	return 0 // Signalled separately over the existing wake_path.
}

//export levik_core_v1_stop
func levik_core_v1_stop(handle C.uint64_t, timeout C.int32_t, problem **C.char) C.int32_t {
	current.Lock()
	defer current.Unlock()
	if current.id != uint64(handle) {
		return fail(problem)
	}
	clear(current.pending)
	current.pending = nil
	if current.cancel != nil {
		current.cancel()
		select {
		case <-current.closed:
			current.cancel = nil
		case <-time.After(time.Duration(timeout) * time.Millisecond):
			return fail(problem)
		}
	}
	return 0
}

//export levik_core_v1_free_string
func levik_core_v1_free_string(p *C.char) { C.free(unsafe.Pointer(p)) }
