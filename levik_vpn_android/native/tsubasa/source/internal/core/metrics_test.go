package core

import (
	"context"
	"errors"
	"net"
	"os"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

type testMeterSocket struct {
	syscall.RawConn
	count func(int, int)
}

func (s *testMeterSocket) SetLevikMeter(f func(int, int)) { s.count = f }

func TestOuterWireTotalsRemainConsistent(t *testing.T) {
	var stats turboState
	if stats.wire.snapshot() != nil {
		t.Fatal("missing observer reported as zero traffic")
	}
	var workers sync.WaitGroup
	for _, network := range []int32{OtherNetwork, WifiNetwork, MobileNetwork} {
		for _, viaB := range []bool{false, true} {
			sock := new(testMeterSocket)
			stats.wire.attach(sock, viaB, network)
			workers.Go(func() {
				for range 10000 {
					sock.count(7, 11)
				}
			})
		}
	}
	for range 500 {
		r := stats.wire.snapshot()
		if r.DirectUp+r.TransitUp != r.WifiUp+r.MobileUp+r.OtherUp || r.DirectDown+r.TransitDown != r.WifiDown+r.MobileDown+r.OtherDown || r.MobileTransitDown > r.MobileDown || r.MobileTransitUp > r.TransitUp {
			t.Fatal("inconsistent path or radio snapshot")
		}
	}
	workers.Wait()
	r := stats.wire.snapshot()
	if r.MobileTransitDown != 110000 || r.TransitUp != 210000 || r.DirectDown != 330000 || r.OtherUp != 140000 {
		t.Fatal("unexpected classified counters")
	}
}

func TestTurboBeforeAfterRates(t *testing.T) {
	start := time.Now()
	h := rateHistory{last: start}
	for i := 1; i <= 4; i++ {
		h.observe(start.Add(time.Duration(i)*time.Second), uint64(i)*1000000)
	}
	before := h.bps()
	if before != 24000000 {
		t.Fatalf("before = %d", before)
	}
	var s turboState
	s.compare(before, 10000000, 5*time.Second)
	if s.beforeBps != 24000000 || s.afterBps != 16000000 || s.comparisons != 1 {
		t.Fatal("negative speed change lost")
	}
	s.compare(before, 20000000, 5*time.Second)
	s.compare(before, 32000, 5*time.Second)
	s.compare(before, 10000000, 8*time.Second)
	h.observe(start.Add(5*time.Second), 1)
	s.compare(h.bps(), 10000000, 5*time.Second)
	if h.bps() != 0 || s.comparisons != 2 || s.afterBps != 32000000 {
		t.Fatal("accepted idle or stalled measurement")
	}
	h.observe(start.Add(9*time.Second), 1000000)
	if h.bps() != 0 {
		t.Fatal("rate survived prolonged gap")
	}
}

func TestPathErrorsAreBounded(t *testing.T) {
	cases := map[error]string{
		&net.OpError{Op: "dial", Err: ErrProtectFailed}: "protect",
		context.Canceled: "stale", os.ErrDeadlineExceeded: "timeout",
		net.ErrClosed: "closed", errors.ErrUnsupported: "unsupported", errPathConfig: "config",
		syscall.ENETUNREACH: "network", errors.New("sensitive diagnostic"): "handshake",
	}
	for err, want := range cases {
		if got := pathFailure(err); got != want {
			t.Errorf("want %q got %q", want, got)
		}
	}
}

func TestClassifiedProtectRejectsUnknownResults(t *testing.T) {
	m := NewManager()
	_, key := newRandomPSK(t)
	raw := buildTestConfigJSON(t, "invalid_class", "127.0.0.1", []int{17443}, key, hostapi.PresetBalancedV1)
	h, _, err := m.PrepareClassified(raw, func(int32) int32 { return 4 }, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer m.Stop(h, 2000)
	if _, err = m.Start(h, 2000); err == nil {
		t.Fatal("accepted invalid bind result")
	}
}
