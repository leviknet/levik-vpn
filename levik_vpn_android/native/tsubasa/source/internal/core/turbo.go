package core

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"net/netip"
	"regexp"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

// TurboRoutes is pinned at link time inside the signed module. No arbitrary
// destination from an offer can be dialled. Only the lab harness uses loopback.
var TurboRoutes string

const offerTarget = "turbo.internal:443"
const transitTarget = "transit.internal:443"

var pairName = regexp.MustCompile("^[a-z0-9][a-z0-9._-]{0,63}$")

func reservedService(target string) bool {
	h, _, e := net.SplitHostPort(target)
	if e != nil {
		return true
	}
	h = strings.ToLower(strings.TrimRight(strings.TrimSpace(h), "."))
	return h == "turbo.internal" || h == "transit.internal"
}

type meteredConn struct {
	net.Conn
	traffic *atomic.Uint64
}

func (c *meteredConn) Read(b []byte) (int, error) {
	n, e := c.Conn.Read(b)
	c.traffic.Add(uint64(n))
	return n, e
}
func (c *meteredConn) Write(b []byte) (int, error) {
	n, e := c.Conn.Write(b)
	c.traffic.Add(uint64(n))
	return n, e
}
func (c *meteredConn) CloseWrite() error {
	if half, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return half.CloseWrite()
	}
	return nil
}

type turboState struct {
	// Cumulative deliveries into and out of B across trials for this session.
	up, down, attempts atomic.Uint64
	state, reason      string
	bytes              atomic.Uint64
	takeMu             sync.Mutex
	mu                 sync.Mutex
	epoch              uint64
	cancel             context.CancelFunc
	done               chan struct{}
}

func (t *turboState) status(state, reason string) {
	t.mu.Lock()
	t.state, t.reason = state, reason
	t.mu.Unlock()
}

func (t *turboState) fillStats(resp *hostapi.StatsResponse) {
	t.mu.Lock()
	resp.TurboState, resp.TurboReason = t.state, t.reason
	t.mu.Unlock()
	resp.TurboBytesUp = t.up.Load()
	resp.TurboBytesDown = t.down.Load()
	resp.TurboAttempts = t.attempts.Load()
}

func (t *turboState) invalidate() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.epoch++
	if t.cancel != nil {
		t.cancel()
	}
}

type offer struct {
	Version   int
	Nonce     string
	Enabled   bool
	PairID    string
	Revision  uint64
	ExpiresAt int64
	Host      string
	Port      uint16
	PSK       string
}

func (o offer) endpoint() netip.AddrPort {
	addr, _ := netip.ParseAddr(o.Host)
	return netip.AddrPortFrom(addr, o.Port)
}
func (o offer) String() string { return "TurboOffer{redacted}" }
func (o offer) valid(nonce string, now int64, anchorPSK []byte, allowed map[netip.AddrPort]bool) bool {
	if o.Nonce != nonce || o.Version != 1 || !o.Enabled || !pairName.MatchString(o.PairID) || o.Revision == 0 || o.ExpiresAt <= now+3 || o.ExpiresAt > now+120 || !allowed[o.endpoint()] || len(o.PSK) != 43 {
		return false
	}
	key, e := base64.RawURLEncoding.Strict().DecodeString(o.PSK)
	defer hostapi.WipeBytes(key)
	return e == nil && len(key) == 32 && !bytes.Equal(key, make([]byte, 32)) && !bytes.Equal(key, anchorPSK)
}
func routesFor(anchor netip.AddrPort) map[netip.AddrPort]bool {
	var out map[netip.AddrPort]bool
	for _, pair := range strings.Split(TurboRoutes, ",") {
		a, b, ok := strings.Cut(pair, "=")
		p, err := netip.ParseAddrPort(strings.TrimSpace(a))
		if !ok || err != nil || p != anchor {
			continue
		}
		addr, e := netip.ParseAddrPort(strings.TrimSpace(b))
		if e != nil || addr == anchor || addr.Port() < 1024 || addr.Addr().Zone() != "" {
			continue
		}
		if !(anchor.Addr().IsLoopback() && addr.Addr().IsLoopback()) && (!addr.Addr().IsGlobalUnicast() || addr.Addr().IsPrivate() || addr.Addr().Is4In6() || addr.Addr() == anchor.Addr()) {
			continue
		}
		if out == nil {
			out = make(map[netip.AddrPort]bool)
		}
		out[addr] = true
	}
	return out
}

func routesForAnchor(host netip.Addr, ports []uint16) map[netip.AddrPort]bool {
	var out map[netip.AddrPort]bool
	for _, port := range ports {
		for ep := range routesFor(netip.AddrPortFrom(host, port)) {
			if out == nil {
				out = make(map[netip.AddrPort]bool)
			}
			out[ep] = true
		}
	}
	return out
}

func getOffer(ctx context.Context, c *relay.Client, anchorPSK []byte, allowed map[netip.AddrPort]bool) (offer, string) {
	if ctx.Err() != nil {
		return offer{}, "offer_error"
	}
	var rnd [16]byte
	if _, e := rand.Read(rnd[:]); e != nil {
		return offer{}, "offer_error"
	}
	nonce := base64.RawURLEncoding.EncodeToString(rnd[:])
	stream, e := c.OpenStream(offerTarget)
	if e != nil {
		return offer{}, "offer_error"
	}
	defer stream.Close()
	stop := context.AfterFunc(ctx, func() { stream.Close() })
	defer stop()
	if stream.SetDeadline(time.Now().Add(time.Second)) != nil {
		return offer{}, "offer_error"
	}
	if json.NewEncoder(stream).Encode(map[string]any{"version": 1, "nonce": nonce}) != nil {
		return offer{}, "offer_error"
	}
	line, e := bufio.NewReaderSize(stream, 4096).ReadSlice('\n')
	if e != nil {
		return offer{}, "offer_error"
	}
	defer hostapi.WipeBytes(line)
	var o offer
	dec := json.NewDecoder(bytes.NewReader(line))
	dec.DisallowUnknownFields()
	if dec.Decode(&o) != nil || dec.Decode(new(any)) != io.EOF || o.Nonce != nonce || o.Version != 1 {
		return offer{}, "invalid_offer"
	}
	if !o.Enabled {
		return offer{}, "offer_denied"
	}
	if !o.valid(nonce, time.Now().Unix(), anchorPSK, allowed) {
		return offer{}, "invalid_offer"
	}
	return o, ""
}

func (s *session) startTurbo(ctx context.Context, c *relay.Client) {
	allowed := routesForAnchor(s.cfg.Host, s.cfg.Ports)
	if len(allowed) == 0 {
		s.turbo.status("inactive", "no_route")
		return
	}
	s.turbo.status("waiting", "low_demand")
	s.turbo.done = make(chan struct{})
	go func() {
		defer close(s.turbo.done)
		defer s.turbo.status("inactive", "stopped")
		ticker := time.NewTicker(time.Second)
		defer ticker.Stop()
		var demand demandMeter
		var seenEpoch uint64
		var previous uint64
		var next time.Time
		for {
			select {
			case <-ctx.Done():
				return
			case now := <-ticker.C:
				total := s.turbo.bytes.Load()
				delta := total - previous
				previous = total
				s.turbo.mu.Lock()
				epochNow := s.turbo.epoch
				s.turbo.mu.Unlock()
				if epochNow != seenEpoch {
					demand = demandMeter{}
					next = time.Time{}
					seenEpoch = epochNow
				}
				if now.Before(next) {
					continue
				}
				if !demand.observe(delta) {
					s.turbo.status("waiting", "low_demand")
					continue
				}
				s.rebindMu.Lock()
				if s.rebindInFlight != nil || s.stopping.Load() {
					s.rebindMu.Unlock()
					continue
				}
				child, cancel := context.WithCancel(ctx)
				s.turbo.mu.Lock()
				epoch := s.turbo.epoch
				s.turbo.cancel = cancel
				s.turbo.mu.Unlock()
				s.rebindMu.Unlock()
				baseline := demand.baseline(c.Stats().BtlBw)
				enabled, reason := s.runTurbo(child, c, allowed, baseline, epoch)
				cancel()
				s.turbo.mu.Lock()
				changed := epoch != s.turbo.epoch
				s.turbo.cancel = nil
				s.turbo.mu.Unlock()
				if enabled && !changed && ctx.Err() == nil {
					s.changePaths(ctx, c, nil, epoch)
				}
				next = time.Now().Add(time.Minute)
				demand = demandMeter{}
				if changed {
					next = time.Now()
					s.turbo.status("waiting", "network_changed")
				} else {
					s.turbo.status("cooldown", reason)
				}
				previous = s.turbo.bytes.Load()
			}
		}
	}()
}

// Count only successfully accepted application data. Datagram-heavy
// downloads (e.g. HTTP/3) otherwise never activate transit and appear idle.
type meteredDatagrams struct {
	relay.DatagramFlow
	traffic *atomic.Uint64
}

func (d *meteredDatagrams) SendDatagram(p []byte) error {
	err := d.DatagramFlow.SendDatagram(p)
	if err == nil {
		d.traffic.Add(uint64(len(p)))
	}
	return err
}
func (d *meteredDatagrams) ReadDatagram() ([]byte, error) {
	p, err := d.DatagramFlow.ReadDatagram()
	if err == nil {
		d.traffic.Add(uint64(len(p)))
	}
	return p, err
}

// Keep the fast-start gate. A slow but sustained stream gets a trial once
// it has transferred a full MiB. The quiet tail of a burst cannot start B.
func hasDemand(w [3]uint64) bool {
	total := w[0] + w[1] + w[2]
	return w[2] >= 1<<20 || (w[2] >= 128<<10 && total >= 2<<20) ||
		(min(w[0], w[1], w[2]) >= 64<<10 && total >= 1<<20)
}

// Extend the observation period for paths below ~2.8 Mbit/s without
// accumulating sparse background traffic across idle seconds.
type demandMeter struct {
	recent      [3]uint64
	consecutive uint64
}

func (d *demandMeter) observe(delta uint64) bool {
	d.recent = [3]uint64{d.recent[1], d.recent[2], delta}
	if delta < 64<<10 {
		d.consecutive = 0
	} else {
		d.consecutive += delta
	}
	return hasDemand(d.recent) || (d.consecutive >= 1<<20 && min(d.recent[0], d.recent[1], d.recent[2]) >= 64<<10)
}

func (d *demandMeter) baseline(bw float64) uint64 {
	w := d.recent
	seconds := uint64(1)
	if w[0] != 0 {
		seconds = 3
	} else if w[1] != 0 {
		seconds = 2
	}
	rate := (w[0] + w[1] + w[2]) / seconds
	// A buffered upload can appear far faster than the actual A path.
	if bw >= 64<<10 && float64(rate) > 2*bw {
		return uint64(bw)
	}
	return rate
}

// Keep the trial and reporting thresholds in sync. At a high aggregate
// rate a real second path can carry MiBs while contributing under 10%.
func significantTransit(traffic uint64) uint64 {
	return min(traffic/10, 512<<10)
}

func shouldRetryProbe(traffic, transit uint64) bool {
	return traffic >= 512<<10 && transit < significantTransit(traffic)
}

// Serialize with NetworkChanged and Wake. Never install an old-epoch path.
func (s *session) changePaths(ctx context.Context, c *relay.Client, b *bridge, epoch uint64) bool {
	s.turbo.takeMu.Lock()
	defer s.turbo.takeMu.Unlock()
	s.turbo.mu.Lock()
	stale := s.turbo.epoch != epoch
	s.turbo.mu.Unlock()
	if stale || ctx.Err() != nil || s.stopping.Load() {
		return false
	}
	cfg := s.relayCfg
	// Never mutate the base key while the upstream library retains a reference.
	cfg.PSK = slices.Clone(cfg.PSK)
	s.mu.Lock()
	s.ownedPSKs = append(s.ownedPSKs, cfg.PSK)
	s.mu.Unlock()
	if b != nil {
		cfg.Also = []netip.AddrPort{b.endpoint}
		cfg.Paths = 2
		// The transit codec splits larger inner datagrams. Shrinking MaxWire
		// here would also truncate the budget for existing UDP/QUIC flows.
		cfg.Control = b.wrapControl(cfg.Control)
	}
	if cfg.Validate() != nil {
		return false
	}
	return c.Take(cfg, s.cfg.Keepalive) == nil
}
func (s *session) pathEvent(code string) {
	if s.alternate != nil && s.eventFn != nil {
		msg, _ := json.Marshal(map[string]string{"type": "turbo", "code": code})
		s.eventFn(s.handle, string(msg))
	}
}
func (s *session) runTurbo(ctx context.Context, c *relay.Client, allowed map[netip.AddrPort]bool, baseline uint64, epoch uint64) (bool, string) {
	s.turbo.attempts.Add(1)
	s.turbo.status("requesting", "demand")
	current, reason := getOffer(ctx, c, s.cfg.PSK, allowed)
	if reason != "" {
		return false, reason
	}
	s.turbo.status("connecting", "starting")
	s.pathEvent("starting")
	defer s.pathEvent("stopped")
	b, err := s.openBridge(ctx, current)
	if err != nil {
		if err == ErrProtectFailed {
			return false, "bind_failed"
		}
		return false, "transit_failed"
	}
	defer b.close()
	if !s.changePaths(ctx, c, b, epoch) {
		return false, "path_failed"
	}
	s.turbo.status("probing", "measuring")
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	activity := time.NewTicker(time.Second)
	defer activity.Stop()
	before := s.turbo.bytes.Load()
	lastUp, lastDown := s.turbo.up.Load(), s.turbo.down.Load()
	// The initial route trial can leave B carrying only measurements.
	// Give a saturated transfer one fresh trial, never loop on a weak link.
	// Allow one full path discovery cycle and two seconds of measurements.
	// Sampling earlier interrupts a path that has not finished warming up.
	probe := time.NewTimer(3 * time.Second)
	defer probe.Stop()
	quality := pathQuality{base: float64(baseline)}
	for {
		select {
		case <-b.ctx.Done():
			if time.Now().Unix() >= b.expiry.Load() {
				return true, "expired"
			}
			return true, "transit_failed"
		case <-probe.C:
			traffic := s.turbo.bytes.Load() - before
			transit := s.turbo.up.Load() - lastUp + s.turbo.down.Load() - lastDown
			if b.live() && shouldRetryProbe(traffic, transit) && !s.changePaths(ctx, c, b, epoch) {
				return true, "path_failed"
			}
		case <-activity.C:
			if b.live() && quality.contributing(s.turbo.bytes.Load()-before, s.turbo.up.Load()-lastUp, s.turbo.down.Load()-lastDown) {
				s.turbo.status("active", "contributing")
			}
		case <-ticker.C:
			now, up, down := s.turbo.bytes.Load(), s.turbo.up.Load(), s.turbo.down.Load()
			traffic, tx, rx := now-before, up-lastUp, down-lastDown
			if !quality.keep(traffic, tx+rx) {
				if quality.idle >= 3 {
					return true, "idle"
				}
				return true, "no_gain"
			}
			if b.live() && quality.contributing(traffic, tx, rx) {
				s.turbo.status("active", "contributing")
			} else {
				s.turbo.status("probing", "measuring")
			}
			before, lastUp, lastDown = now, up, down
			if current.ExpiresAt-time.Now().Unix() <= 60 {
				next, reason := getOffer(ctx, c, s.cfg.PSK, allowed)
				if reason != "" {
					return true, reason
				}
				if next.PairID != current.PairID || next.PSK != current.PSK || next.endpoint() != current.endpoint() || next.Revision < current.Revision {
					return true, "invalid_offer"
				}
				current = next
				b.renew(current.ExpiresAt)
			}
		}
	}
}

// An offer or a successful handshake alone says nothing about actual use
// of B. Require application traffic and substantive two-way delivery.
func (q *pathQuality) contributing(traffic, tx, rx uint64) bool {
	return q.weak < 2 && traffic > 0 && tx > 0 && rx > 0 && tx+rx >= 128<<10 && tx+rx >= significantTransit(traffic)
}

type pathQuality struct {
	base       float64
	weak, idle int
	proven     bool
}

func (q *pathQuality) keep(traffic, via uint64) bool {
	if traffic < 128<<10 {
		q.idle++
		return q.idle < 3
	}
	q.idle = 0
	factor := float64(traffic) / 5 / q.base
	if via > 32<<10 && factor >= 1.15 {
		q.proven = true
	}
	if via < 32<<10 || factor < 1.05 || !q.proven {
		q.weak++
	} else {
		q.weak = 0
	}
	return q.weak < 3
}
