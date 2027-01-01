package core

import (
	"errors"
	"fmt"
	"math"
	"sync/atomic"
	"syscall"
)

// ProtectFunc is invoked synchronously for every outbound OS socket fd BEFORE connect/send.
// Returning false fails socket creation closed so no packet ever leaks on the default network.
type ProtectFunc func(fd int32) bool

// ErrProtectFailed indicates the host rejected or failed to bind/protect an outbound socket.
var ErrProtectFailed = errors.New("outbound socket protectAndBind failed")

func makeSocketControl(
	protect ProtectFunc,
	failures *atomic.Uint64,
	stopping *atomic.Bool,
	onDialed func(address string),
	onFail func(),
) func(network, address string, c syscall.RawConn) error {
	recordFail := func() {
		if failures != nil {
			failures.Add(1)
		}
		if onFail != nil {
			onFail()
		}
	}
	return func(_, address string, c syscall.RawConn) error {
		if stopping != nil && stopping.Load() {
			return ErrProtectFailed
		}
		if protect == nil {
			recordFail()
			return ErrProtectFailed
		}
		var ok bool
		ctrlErr := c.Control(func(fd uintptr) {
			if fd > math.MaxInt32 {
				ok = false
				return
			}
			ok = protect(int32(fd))
		})
		if ctrlErr != nil {
			recordFail()
			return fmt.Errorf("%w: raw conn control failed", ErrProtectFailed)
		}
		if !ok {
			recordFail()
			return ErrProtectFailed
		}
		if onDialed != nil && address != "" {
			onDialed(address)
		}
		return nil
	}
}
