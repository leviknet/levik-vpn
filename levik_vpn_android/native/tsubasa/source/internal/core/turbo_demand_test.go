package core

import (
	"io"
	"sync/atomic"
	"testing"

	"github.com/AFK-in-RL/tsubasa/relay"
)

func TestTurboSustainedDemand(t *testing.T) {
	// At 2.88 Mbit/s goodput a saturated 3 Mbit/s path never reaches
	// the historic 2 MiB / 3 s threshold. Try B by the third full tick.
	var slow demandMeter
	if slow.observe(360000) || slow.observe(360000) || !slow.observe(360000) ||
		slow.baseline(0) != 360000 {
		t.Fatal("saturated 3 Mbit/s path missed or measured incorrectly")
	}
	var slower demandMeter
	for i := 1; i <= 8; i++ {
		if slower.observe(128<<10) != (i == 8) {
			t.Fatalf("unexpected trial on 1 Mbit/s path at tick %d", i)
		}
	}
	var sparse demandMeter
	for i := 0; i < 100; i++ {
		if sparse.observe(32<<10) || sparse.observe(300<<10) || sparse.observe(300<<10) {
			t.Fatal("accumulated background traffic across quiet ticks")
		}
	}
	var upload demandMeter
	if !upload.observe(2<<20) || upload.baseline(360000) != 360000 {
		t.Fatal("buffered upload obscured the slow wire rate")
	}
	if !shouldRetryProbe(1080000, 2048) || shouldRetryProbe(1080000, 256<<10) || shouldRetryProbe(64<<10, 0) {
		t.Fatal("expected second probe only with real demand and negligible transit")
	}
}

type testMeteredFlow struct {
	relay.DatagramFlow
	err error
}

func (f *testMeteredFlow) SendDatagram([]byte) error     { return f.err }
func (f *testMeteredFlow) ReadDatagram() ([]byte, error) { return []byte("response"), f.err }

func TestTurboDatagramDemand(t *testing.T) {
	var traffic atomic.Uint64
	flow := &testMeteredFlow{}
	meter := &meteredDatagrams{DatagramFlow: flow, traffic: &traffic}
	for _, err := range []error{nil, io.EOF} {
		flow.err = err
		if meter.SendDatagram([]byte("request")) != err {
			t.Fatal("send result changed")
		}
		if data, readErr := meter.ReadDatagram(); readErr != err || string(data) != "response" {
			t.Fatal("read result changed")
		}
		if got := traffic.Load(); got != uint64(len("requestresponse")) {
			t.Fatalf("meter counted %d bytes", got)
		}
	}
}

func TestTurboFastAnchorContribution(t *testing.T) {
	const traffic, tx, rx = 160 << 20, 6 << 20, 4 << 20
	q := pathQuality{}
	if shouldRetryProbe(traffic, tx+rx) || !q.contributing(traffic, tx, rx) {
		t.Fatal("multi-MiB two-way delivery on a fast anchor went unreported")
	}
	if q.contributing(traffic, 100<<10, 100<<10) ||
		q.contributing(0, tx, rx) ||
		q.contributing(traffic, tx, 0) {
		t.Fatal("weak, idle or one-way transit reported as contributing")
	}
}
