package core

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"
	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

func TestOfferBindingAndExpiry(t *testing.T) {
	old := TurboRoutes
	t.Cleanup(func() { TurboRoutes = old })
	a := netip.MustParseAddrPort("192.0.2.1:17443")
	if routesFor(a) != nil {
		t.Fatal("unconfigured client")
	}
	TurboRoutes = "192.0.2.1:17443=192.0.2.2:17445,192.0.2.1:17443=10.10.0.1:2000,192.0.2.1:17443=192.0.2.1:17445,192.0.2.3:17443=192.0.2.4:17446"
	allowed := routesFor(a)
	if len(allowed) != 1 {
		t.Fatal("untrusted routes")
	}
	now := time.Now().Unix()
	o := offer{Version: 1, Nonce: "fresh", Enabled: true, PairID: "de-nl", Revision: 2, ExpiresAt: now + 60, Host: "192.0.2.2", Port: 17445, PSK: base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{1}, 32))}
	if o.valid("fresh", now, bytes.Repeat([]byte{1}, 32), allowed) {
		t.Fatal("accepted anchor key for transit")
	}
	if !o.valid("fresh", now, nil, allowed) || o.valid("other", now, nil, allowed) {
		t.Fatal("bad nonce gate")
	}
	for _, change := range []func(*offer){
		func(x *offer) { x.Version = 2 }, func(x *offer) { x.Enabled = false }, func(x *offer) { x.Host = "127.0.0.1" }, func(x *offer) { x.Port++ }, func(x *offer) { x.PairID = "../bad" }, func(x *offer) { x.PSK = "" }, func(x *offer) { x.Revision = 0 }, func(x *offer) { x.ExpiresAt = now }, func(x *offer) { x.ExpiresAt = now + 121 },
	} {
		bad := o
		change(&bad)
		if bad.valid("fresh", now, nil, allowed) {
			t.Fatal("invalid offer accepted")
		}
	}
}
func TestTurboReservedTargetsAndQuality(t *testing.T) {
	d := &tsubasaDialer{}
	for _, target := range []string{"TURBO.internal.:443", offerTarget, transitTarget} {
		if _, e := d.OpenTCP(context.Background(), target); e == nil {
			t.Fatal("reserved TCP")
		}
		if _, e := d.OpenUDP(context.Background(), target); e == nil {
			t.Fatal("reserved UDP")
		}
	}
	if reservedService("example.org:443") {
		t.Fatal("ordinary host")
	}
	q := pathQuality{base: 1 << 20}
	if !q.keep(8<<20, 2<<20) || !q.proven || !q.keep(5<<20, 0) || !q.keep(5<<20, 0) || q.keep(5<<20, 0) {
		t.Fatal("bad quality grace")
	}
	if !q.keep(0, 0) || !q.keep(0, 0) || q.keep(0, 0) {
		t.Fatal("idle grace")
	}
}
func TestTurboNetworkChangeCancelsTransit(t *testing.T) {
	b := turboState{}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	b.cancel = cancel
	b.invalidate()
	if ctx.Err() == nil || b.epoch != 1 {
		t.Fatal("radio lease not cancelled")
	}
}

func TestTurboDemand(t *testing.T) {
	for _, w := range [][3]uint64{{}, {0, 0, 64 << 10}, {3 << 20, 0, 1}} {
		if hasDemand(w) {
			t.Fatal("idle or short request started a transit")
		}
	}
	if !hasDemand([3]uint64{0, 0, 1 << 20}) || !hasDemand([3]uint64{800 << 10, 800 << 10, 800 << 10}) {
		t.Fatal("large or sustained transfer missed")
	}
}

func TestTurboCanonicalMultiportRoute(t *testing.T) {
	old := TurboRoutes
	t.Cleanup(func() { TurboRoutes = old })
	TurboRoutes = " [2001:0db8::1]:17444 = [2001:db8::2]:17445 "
	a := netip.MustParseAddr("2001:db8::1")
	b := netip.MustParseAddrPort("[2001:db8::2]:17445")
	if routesForAnchor(a, []uint16{17443})[b] || !routesForAnchor(a, []uint16{17443, 17444})[b] {
		t.Fatal("must match an exact configured anchor port")
	}
}

func TestTurboSanitizedStats(t *testing.T) {
	var resp hostapi.StatsResponse
	s := session{cfg: &hostapi.ValidatedConfig{Host: netip.MustParseAddr("192.0.2.1"), Ports: []uint16{17443}}}
	old := TurboRoutes
	t.Cleanup(func() { TurboRoutes = old })
	TurboRoutes = ""
	s.startTurbo(context.Background(), nil)
	s.turbo.fillStats(&resp)
	if resp.TurboState != "inactive" || resp.TurboReason != "no_route" || resp.TurboAttempts != 0 {
		t.Fatal("missing route should be identifiable with no attempts")
	}
	s.turbo.attempts.Add(2)
	s.turbo.up.Add(1234)
	s.turbo.down.Add(1 << 32)
	s.turbo.status("active", "contributing")
	s.turbo.fillStats(&resp)
	data, err := json.Marshal(resp)
	if err != nil {
		t.Fatal(err)
	}
	var values map[string]any
	if json.Unmarshal(data, &values) != nil || values["turboState"] != "active" || values["turboReason"] != "contributing" ||
		values["turboBytesUp"] != float64(1234) || values["turboBytesDown"] != float64(1<<32) || values["turboAttempts"] != float64(2) ||
		bytes.Contains(data, []byte("192.0.2.1")) {
		t.Fatal("invalid diagnostic snapshot")
	}
	s.turbo.status("cooldown", "no_gain")
	s.turbo.fillStats(&resp)
	if resp.TurboBytesDown != 1<<32 || resp.TurboState != "cooldown" || resp.TurboReason != "no_gain" {
		t.Fatal("lost history after a trial")
	}
}

func TestTurboContributionRequiresDelivery(t *testing.T) {
	q := pathQuality{}
	if q.contributing(1<<20, 1200, 1200) || q.contributing(1<<20, 1<<20, 0) ||
		q.contributing(0, 1200, 1<<20) || !q.contributing(1<<20, 1200, 1<<20) {
		t.Fatal("contribution must require real two-way transit under load")
	}
	q.weak = 2
	if q.contributing(1<<20, 1200, 1<<20) {
		t.Fatal("failed path still shown as active")
	}
}

// A real anchor can decline the offer. Keep the primary running, surface
// the reason, and do not open B or claim a single byte delivered over it.
func TestTurboOfferDeniedStats(t *testing.T) {
	key, encoded := newRandomPSK(t)
	addr, _, stop := startTestTsubasaServer(t, relay.Config{
		Peers:   []relay.Peer{{Name: "offer_test", PSK: key, StreamsOnly: true}},
		Streams: true, MaxWire: 1452, Win: sizing.Window{Lo: 312, Hi: 532}, Policy: sizing.Auto,
		FEC: relay.FECConfig{Enabled: true, MaxGen: 16, MaxRedundancy: 6, HARQ: true},
		Dial: func(_ context.Context, network, target string) (net.Conn, error) {
			if network != "tcp" || target != offerTarget {
				return nil, relay.ErrNoStreams
			}
			c, w := net.Pipe()
			go func() {
				defer w.Close()
				_ = w.SetDeadline(time.Now().Add(2 * time.Second))
				var req struct {
					Version int
					Nonce   string
				}
				if json.NewDecoder(w).Decode(&req) == nil && req.Version == 1 && len(req.Nonce) == 22 {
					_ = json.NewEncoder(w).Encode(map[string]any{"version": 1, "nonce": req.Nonce, "enabled": false})
				}
			}()
			return c, nil
		},
	})
	defer stop()
	old := TurboRoutes
	defer func() { TurboRoutes = old }()
	TurboRoutes = addr.String() + "=127.0.0.2:17445"
	mgr := NewManager()
	raw := buildTestConfigJSON(t, "offer_test", "127.0.0.1", []int{addr.Port}, encoded, hostapi.PresetBalancedV1)
	h, _, err := mgr.Prepare(raw, func(fd int32) bool { return fd >= 0 }, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if e := mgr.Stop(h, 3000); e != nil {
			t.Error(e)
		}
	}()
	if _, e := mgr.Start(h, 10000); e != nil {
		t.Fatal(e)
	}
	st, err := mgr.Stats(h)
	if err != nil || st.TurboState != "waiting" || st.TurboReason != "low_demand" || st.TurboAttempts != 0 {
		t.Fatal("expected low demand while idle")
	}
	s, err := mgr.lookupActive(h)
	if err != nil {
		t.Fatal(err)
	}
	s.turbo.bytes.Add(1 << 20)
	until := time.Now().Add(4 * time.Second)
	for st.TurboState != "cooldown" && time.Now().Before(until) {
		time.Sleep(25 * time.Millisecond)
		st, err = mgr.Stats(h)
		if err != nil {
			t.Fatal(err)
		}
	}
	if !st.Connected || st.TurboState != "cooldown" || st.TurboReason != "offer_denied" || st.TurboAttempts != 1 || st.TurboBytesUp+st.TurboBytesDown != 0 {
		t.Fatalf("unexpected result: state=%s reason=%s attempts=%d", st.TurboState, st.TurboReason, st.TurboAttempts)
	}
}
