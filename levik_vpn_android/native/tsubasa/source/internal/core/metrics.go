package core

import (
	"context"
	"errors"
	"net"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

// ClassifiedProtectFunc binds the socket before its first packet. Only the
// host knows which physical network the bind actually selected.
type ClassifiedProtectFunc func(fd int32) int32

const (
	OtherNetwork  int32 = 1
	WifiNetwork   int32 = 2
	MobileNetwork int32 = 3
)

func unclassified(protect ProtectFunc) ClassifiedProtectFunc {
	if protect == nil {
		return nil
	}
	return func(fd int32) int32 {
		if protect(fd) {
			return OtherNetwork
		}
		return 0
	}
}

type wireCounter struct{ up, down atomic.Uint64 }
type wireCounters struct {
	attached atomic.Bool
	cells    [2][3]wireCounter
}

func (w *wireCounters) attach(raw syscall.RawConn, transit bool, network int32) {
	socket, ok := raw.(interface{ SetLevikMeter(func(int, int)) })
	if !ok {
		return
	} // Uninstrumented builds must not claim zero traffic.
	route := 0
	if transit {
		route = 1
	}
	cell := &w.cells[route][network-1]
	socket.SetLevikMeter(func(up, down int) {
		if up > 0 {
			cell.up.Add(uint64(up))
		}
		if down > 0 {
			cell.down.Add(uint64(down))
		}
	})
	w.attached.Store(true)
}

// Load each cell just once so both margins sum to exactly the same total
// even while a socket is receiving datagrams or changing networks.
func (w *wireCounters) snapshot() *hostapi.TurboMetrics {
	if !w.attached.Load() {
		return nil
	}
	r := &hostapi.TurboMetrics{}
	for path := range w.cells {
		for network := range w.cells[path] {
			c := &w.cells[path][network]
			up, down := c.up.Load(), c.down.Load()
			if path == 0 {
				r.DirectUp += up
				r.DirectDown += down
			} else {
				r.TransitUp += up
				r.TransitDown += down
			}
			switch int32(network + 1) {
			case WifiNetwork:
				r.WifiUp += up
				r.WifiDown += down
			case MobileNetwork:
				r.MobileUp += up
				r.MobileDown += down
				if path == 1 {
					r.MobileTransitUp = up
					r.MobileTransitDown = down
				}
			default:
				r.OtherUp += up
				r.OtherDown += down
			}
		}
	}
	return r
}

func pathFailure(err error) string {
	switch {
	case errors.Is(err, context.Canceled):
		return "stale"
	case errors.Is(err, ErrProtectFailed):
		return "protect"
	case errors.Is(err, net.ErrClosed):
		return "closed"
	case errors.Is(err, errors.ErrUnsupported):
		return "unsupported"
	case errors.Is(err, errPathConfig):
		return "config"
	}
	var e net.Error
	if errors.As(err, &e) && e.Timeout() {
		return "timeout"
	}
	var op *net.OpError
	if errors.As(err, &op) || errors.Is(err, syscall.ENETUNREACH) || errors.Is(err, syscall.EHOSTUNREACH) {
		return "network"
	}
	return "handshake"
}

var errPathConfig = errors.New("invalid path configuration")

// Do not carry an idle, stalled, or interrupted interval into the A baseline.
type rateHistory struct {
	last      time.Time
	samples   [3]uint64
	durations [3]time.Duration
}

func (r *rateHistory) observe(now time.Time, delta uint64) {
	d := now.Sub(r.last)
	r.last = now
	if delta < 64<<10 || d < 750*time.Millisecond || d > 1500*time.Millisecond {
		*r = rateHistory{last: now}
		return
	}
	r.samples = [3]uint64{r.samples[1], r.samples[2], delta}
	r.durations = [3]time.Duration{r.durations[1], r.durations[2], d}
}
func (r *rateHistory) bps() uint64 {
	var total uint64
	var elapsed time.Duration
	for i, n := range r.samples {
		total += n
		elapsed += r.durations[i]
	}
	return bitsPerSecond(total, elapsed)
}
func bitsPerSecond(total uint64, elapsed time.Duration) uint64 {
	if elapsed <= 0 {
		return 0
	}
	return uint64(float64(total) * 8 / elapsed.Seconds())
}

func (t *turboState) compare(before, traffic uint64, duration time.Duration) {
	if before == 0 || duration < 4500*time.Millisecond || duration > 5500*time.Millisecond || traffic < 512<<10 {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	t.beforeBps = before
	t.afterBps = bitsPerSecond(traffic, duration)
	t.comparisons++
}
