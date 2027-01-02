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
	traffic    *atomic.Uint64
	onActivity func()
}

func (c *meteredConn) Read(b []byte) (int, error) {
	n, e := c.Conn.Read(b)
	if n > 0 {
		c.traffic.Add(uint64(n))
		if c.onActivity != nil {
			c.onActivity()
		}
	}
	return n, e
}
func (c *meteredConn) Write(b []byte) (int, error) {
	n, e := c.Conn.Write(b)
	if n > 0 {
		c.traffic.Add(uint64(n))
		if c.onActivity != nil {
			c.onActivity()
		}
	}
	return n, e
}
func (c *meteredConn) CloseWrite() error {
	if half, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return half.CloseWrite()
	}
	return nil
}

var (
	turboTickInterval   = time.Second
	turboIdleSleepTicks = 3
	turboIdleQuietTicks = 5
)

type turboState struct {
	wire                                           wireCounters
	beforeBps, afterBps, comparisons, pathFailures uint64
	pathError                                      string
	// Cumulative deliveries into and out of B across trials for this session.
	up, down, attempts atomic.Uint64
	state, reason      string
	bytes              atomic.Uint64
	sleeping           atomic.Bool
	wakeCh             chan struct{}
	powerCh            chan struct{}
	takeMu             sync.Mutex
	mu                 sync.Mutex
	epoch              uint64
	cancel             context.CancelFunc
	powerStopped       bool
	done               chan struct{}
}

func (t *turboState) status(state, reason string) {
	t.mu.Lock()
	if t.state != state || t.reason != reason {
		t.state, t.reason = state, reason
	}
	t.mu.Unlock()
}

func (t *turboState) wakeMonitor() {
	if t.wakeCh == nil {
		return
	}
	select {
	case t.wakeCh <- struct{}{}:
	default:
	}
}

func (t *turboState) wakePower() {
	if t.powerCh == nil {
		return
	}
	select {
	case t.powerCh <- struct{}{}:
	default:
	}
}

func (t *turboState) cancelForPower() {
	t.mu.Lock()
	cancel := t.cancel
	if cancel != nil {
		t.powerStopped = true
	}
	t.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (t *turboState) fillStats(resp *hostapi.StatsResponse) {
	t.mu.Lock()
	resp.TurboState, resp.TurboReason = t.state, t.reason
	resp.TurboMetrics = t.wire.snapshot()
	if m := resp.TurboMetrics; m != nil {
		m.BeforeBps, m.AfterBps, m.Comparisons = t.beforeBps, t.afterBps, t.comparisons
		m.PathFailures, m.PathError = t.pathFailures, t.pathError
	}
	t.mu.Unlock()
	resp.TurboBytesUp = t.up.Load()
	resp.TurboBytesDown = t.down.Load()
	resp.TurboAttempts = t.attempts.Load()
}

func (t *turboState) invalidate() {
	t.mu.Lock()
	t.epoch++
	t.powerStopped = false
	cancel := t.cancel
	t.mu.Unlock()
	if cancel != nil {
		cancel()
	}
	t.wakePower()
}

func turboPowerBlockReason(mode uint32) string {
	switch {
	case mode&hostapi.PowerDozeOrSaver != 0:
		return "power_save"
	case mode&hostapi.PowerPrimaryCell != 0:
		return "primary_cellular"
	case mode&hostapi.PowerScreenOff != 0:
		return "screen_off"
	default:
		return ""
	}
}

type turboBackoff struct {
	pathFailStreak int
	failStreak     int
}

func (b *turboBackoff) reset() {
	b.pathFailStreak = 0
	b.failStreak = 0
}

func (b *turboBackoff) cooldown(reason string, proven bool) time.Duration {
	if proven {
		b.reset()
	}
	switch reason {
	case "idle":
		if proven {
			return 0
		}
		return 20 * time.Second
	case "power_save", "screen_off", "primary_cellular":
		return 0
	case "path_failed":
		b.pathFailStreak++
		steps := [4]time.Duration{10 * time.Second, 30 * time.Second, time.Minute, 5 * time.Minute}
		return steps[min(b.pathFailStreak-1, len(steps)-1)]
	default:
		b.failStreak++
		steps := [4]time.Duration{time.Minute, 2 * time.Minute, 5 * time.Minute, 10 * time.Minute}
		return steps[min(b.failStreak-1, len(steps)-1)]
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
	if s.turbo.wakeCh == nil {
		s.turbo.wakeCh = make(chan struct{}, 1)
	}
	if s.turbo.powerCh == nil {
		s.turbo.powerCh = make(chan struct{}, 1)
	}
	s.turbo.status("waiting", "low_demand")
	s.turbo.done = make(chan struct{})
	// Snapshot baseline byte count synchronously before launching the goroutine
	// so immediate bursts right after Start() are never dropped from the first delta.
	previous := s.turbo.bytes.Load()
	go func() {
		defer close(s.turbo.done)
		defer s.turbo.sleeping.Store(false)
		defer s.turbo.status("inactive", "stopped")
		ticker := time.NewTicker(turboTickInterval)
		defer ticker.Stop()
		stopTicker := func() {
			ticker.Stop()
			select {
			case <-ticker.C:
			default:
			}
		}
		lastState, lastReason := "waiting", "low_demand"
		setStatus := func(st, rsn string) {
			if st == lastState && rsn == lastReason {
				return
			}
			lastState, lastReason = st, rsn
			s.turbo.status(st, rsn)
		}
		var demand demandMeter
		var backoff turboBackoff
		var seenEpoch uint64
		history := rateHistory{last: time.Now()}
		var next time.Time
		idleTicks := 0
		for {
			if blockReason := turboPowerBlockReason(s.powerMode.Load()); blockReason != "" {
				stopTicker()
				s.turbo.sleeping.Store(false)
				demand = demandMeter{}
				history = rateHistory{last: time.Now()}
				idleTicks = 0
				setStatus("waiting", blockReason)
				// Re-check before parking in case power state cleared concurrently.
				if turboPowerBlockReason(s.powerMode.Load()) == "" {
					previous = s.turbo.bytes.Load()
					ticker.Reset(turboTickInterval)
					continue
				}
				select {
				case <-ctx.Done():
					return
				case <-s.turbo.powerCh:
					s.turbo.mu.Lock()
					epochNow := s.turbo.epoch
					s.turbo.mu.Unlock()
					if epochNow != seenEpoch {
						backoff.reset()
						next = time.Time{}
						seenEpoch = epochNow
					}
					if turboPowerBlockReason(s.powerMode.Load()) == "" {
						previous = s.turbo.bytes.Load()
						history = rateHistory{last: time.Now()}
						ticker.Reset(turboTickInterval)
					}
					continue
				}
			}

			select {
			case <-ctx.Done():
				return
			case <-s.turbo.powerCh:
				s.turbo.mu.Lock()
				epochNow := s.turbo.epoch
				s.turbo.mu.Unlock()
				if epochNow != seenEpoch {
					demand = demandMeter{}
					backoff.reset()
					history = rateHistory{last: time.Now()}
					next = time.Time{}
					seenEpoch = epochNow
					previous = s.turbo.bytes.Load()
					idleTicks = 0
				}
				continue
			case <-ticker.C:
				now := time.Now()
				total := s.turbo.bytes.Load()
				delta := total - previous
				previous = total
				s.turbo.mu.Lock()
				epochNow := s.turbo.epoch
				s.turbo.mu.Unlock()
				if epochNow != seenEpoch {
					demand = demandMeter{}
					backoff.reset()
					history = rateHistory{last: now}
					next = time.Time{}
					seenEpoch = epochNow
					idleTicks = 0
					// The last second may include traffic from both physical networks.
					continue
				}
				if delta == 0 {
					idleTicks++
				} else {
					idleTicks = 0
				}
				// Keep the A-only baseline fresh even during backoff. The next
				// transfer may trigger B on its very first eligible second.
				history.observe(now, delta)
				if idleTicks >= turboIdleSleepTicks {
					demand = demandMeter{}
					history = rateHistory{last: now}
					if !now.Before(next) {
						setStatus("waiting", "low_demand")
					}
					stopTicker()
					s.turbo.sleeping.Store(true)
					// Dekker check: if traffic, epoch, or power mode changed before
					// sleeping was visible, resume without missing a wakeup.
					s.turbo.mu.Lock()
					ep := s.turbo.epoch
					s.turbo.mu.Unlock()
					if s.turbo.bytes.Load() != previous || ep != seenEpoch || turboPowerBlockReason(s.powerMode.Load()) != "" {
						s.turbo.sleeping.Store(false)
						idleTicks = 0
						ticker.Reset(turboTickInterval)
						continue
					}
					select {
					case <-ctx.Done():
						s.turbo.sleeping.Store(false)
						return
					case <-s.turbo.wakeCh:
						s.turbo.sleeping.Store(false)
					case <-s.turbo.powerCh:
						s.turbo.sleeping.Store(false)
					}
					idleTicks = 0
					history = rateHistory{last: time.Now()}
					ticker.Reset(turboTickInterval)
					continue
				}
				if now.Before(next) {
					continue
				}
				if !demand.observe(delta) {
					setStatus("waiting", "low_demand")
					continue
				}
				if blockReason := turboPowerBlockReason(s.powerMode.Load()); blockReason != "" {
					setStatus("waiting", blockReason)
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
				if epoch != epochNow || turboPowerBlockReason(s.powerMode.Load()) != "" {
					s.turbo.mu.Unlock()
					s.rebindMu.Unlock()
					cancel()
					continue
				}
				s.turbo.powerStopped = false
				s.turbo.cancel = cancel
				s.turbo.mu.Unlock()
				s.rebindMu.Unlock()
				baseline := demand.baseline(c.Stats().BtlBw)
				enabled, reason, proven := s.runTurbo(child, c, allowed, baseline, epoch, history.bps())
				cancel()
				s.turbo.mu.Lock()
				changed := epoch != s.turbo.epoch
				powerStopped := s.turbo.powerStopped
				s.turbo.powerStopped = false
				s.turbo.cancel = nil
				s.turbo.mu.Unlock()
				if enabled && !changed && ctx.Err() == nil {
					s.changePaths(ctx, c, nil, epoch)
				}
				ticker.Reset(turboTickInterval)
				history = rateHistory{last: time.Now()}
				demand = demandMeter{}
				idleTicks = 0
				if changed {
					backoff.reset()
					next = time.Time{}
					lastState, lastReason = "", ""
					setStatus("waiting", "network_changed")
				} else if powerStopped || reason == "power_save" {
					next = time.Time{}
					lastState, lastReason = "", ""
					setStatus("waiting", "power_save")
				} else {
					cd := backoff.cooldown(reason, proven)
					if cd > 0 {
						next = time.Now().Add(cd)
					} else {
						next = time.Time{}
					}
					lastState, lastReason = "", ""
					if reason == "idle" && cd == 0 {
						setStatus("waiting", "idle")
					} else {
						setStatus("cooldown", reason)
					}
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
	traffic    *atomic.Uint64
	onActivity func()
}

func (d *meteredDatagrams) SendDatagram(p []byte) error {
	err := d.DatagramFlow.SendDatagram(p)
	if err == nil && len(p) > 0 {
		d.traffic.Add(uint64(len(p)))
		if d.onActivity != nil {
			d.onActivity()
		}
	}
	return err
}
func (d *meteredDatagrams) ReadDatagram() ([]byte, error) {
	p, err := d.DatagramFlow.ReadDatagram()
	if err == nil && len(p) > 0 {
		d.traffic.Add(uint64(len(p)))
		if d.onActivity != nil {
			d.onActivity()
		}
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

// A failed Take leaves the current session intact. Retry a transient
// failure once, with freshly protected sockets, outside the rebind lock.
func (s *session) changePaths(ctx context.Context, c *relay.Client, b *bridge, epoch uint64) bool {
	for attempt := 0; attempt < 2; attempt++ {
		err := s.takePaths(ctx, c, b, epoch)
		if err == nil {
			return true
		}
		if ctx.Err() != nil || s.stopping.Load() {
			return false
		}
		reason := pathFailure(err)
		s.turbo.mu.Lock()
		if s.turbo.epoch != epoch {
			s.turbo.mu.Unlock()
			return false
		}
		s.turbo.pathError = reason
		s.turbo.pathFailures++
		s.turbo.mu.Unlock()
		if attempt > 0 || reason == "config" || reason == "unsupported" || reason == "closed" || reason == "stale" {
			return false
		}
		select {
		case <-ctx.Done():
			return false
		case <-time.After(750 * time.Millisecond):
		}
	}
	return false
}

// Serialize with NetworkChanged and Wake. Never install an old-epoch path.
func (s *session) takePaths(ctx context.Context, c *relay.Client, b *bridge, epoch uint64) error {
	s.turbo.takeMu.Lock()
	defer s.turbo.takeMu.Unlock()
	s.turbo.mu.Lock()
	stale := s.turbo.epoch != epoch
	s.turbo.mu.Unlock()
	if stale || ctx.Err() != nil || s.stopping.Load() || (b != nil && !b.live()) {
		return context.Canceled
	}
	cfg := s.relayCfg
	// Reuse a single session-owned PSK copy so ownedPSKs stays O(1) and the
	// base key is never mutated while upstream retains a reference.
	cfg.PSK = s.sessionTakePSK()
	if b != nil {
		cfg.Also = []netip.AddrPort{b.endpoint}
		cfg.Paths = 2
		// The transit codec splits larger inner datagrams. Shrinking MaxWire
		// here would also truncate the budget for existing UDP/QUIC flows.
		cfg.Control = b.wrapControl(cfg.Control)
	}
	if cfg.Validate() != nil {
		return errPathConfig
	}
	failures := s.protectFailures.Load()
	err := c.Take(cfg, s.cfg.Keepalive)
	if err != nil && s.protectFailures.Load() != failures {
		return ErrProtectFailed
	}
	return err
}
func (s *session) pathEvent(code string) {
	if s.alternate != nil && s.eventFn != nil {
		msg, _ := json.Marshal(map[string]string{"type": "turbo", "code": code})
		s.eventFn(s.handle, string(msg))
	}
}
func (s *session) runTurbo(ctx context.Context, c *relay.Client, allowed map[netip.AddrPort]bool, baseline uint64, epoch uint64, beforeBps uint64) (bool, string, bool) {
	s.turbo.attempts.Add(1)
	s.turbo.status("requesting", "demand")
	trialStart := time.Now()
	current, reason := getOffer(ctx, c, s.cfg.PSK, allowed)
	if reason != "" {
		if s.powerMode.Load()&hostapi.PowerDozeOrSaver != 0 {
			return false, "power_save", false
		}
		return false, reason, false
	}
	s.turbo.status("connecting", "starting")
	s.pathEvent("starting")
	defer s.pathEvent("stopped")
	b, err := s.openBridge(ctx, current)
	if err != nil {
		if s.powerMode.Load()&hostapi.PowerDozeOrSaver != 0 {
			return false, "power_save", false
		}
		if err == ErrProtectFailed {
			return false, "bind_failed", false
		}
		return false, "transit_failed", false
	}
	defer b.close()
	if !s.changePaths(ctx, c, b, epoch) {
		if s.powerMode.Load()&hostapi.PowerDozeOrSaver != 0 {
			return false, "power_save", false
		}
		return false, "path_failed", false
	}
	s.turbo.status("probing", "measuring")
	ticks := 0
	quietSecs := 0
	everContributed := false
	activity := time.NewTicker(turboTickInterval)
	defer activity.Stop()
	before := s.turbo.bytes.Load()
	sampleStart := time.Now()
	sampleBytes := before
	continuous := sampleStart.Sub(trialStart) <= 5*time.Second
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
			s.turbo.mu.Lock()
			powerStopped := s.turbo.powerStopped
			s.turbo.mu.Unlock()
			if powerStopped || s.powerMode.Load()&hostapi.PowerDozeOrSaver != 0 {
				return true, "power_save", quality.proven || everContributed
			}
			if time.Now().Unix() >= b.expiry.Load() {
				return true, "expired", quality.proven || everContributed
			}
			return true, "transit_failed", quality.proven || everContributed
		case <-probe.C:
			traffic := s.turbo.bytes.Load() - before
			transit := s.turbo.up.Load() - lastUp + s.turbo.down.Load() - lastDown
			if b.live() && shouldRetryProbe(traffic, transit) {
				// A failed refresh did not invalidate the already installed session.
				// Keep measuring it instead of closing a working B on a transient error.
				s.changePaths(ctx, c, b, epoch)
				continuous = false
			}
		case <-activity.C:
			currentBytes := s.turbo.bytes.Load()
			secDelta := currentBytes - sampleBytes
			if secDelta < 64<<10 {
				continuous = false
			}
			sampleBytes = currentBytes
			if secDelta < 32<<10 {
				quietSecs++
				if quietSecs >= turboIdleQuietTicks {
					return true, "idle", quality.proven || everContributed
				}
			} else {
				quietSecs = 0
			}
			if b.live() && quality.contributing(currentBytes-before, s.turbo.up.Load()-lastUp, s.turbo.down.Load()-lastDown) {
				everContributed = true
				s.turbo.status("active", "contributing")
			}
			ticks++
			if ticks < 5 {
				continue
			}
			ticks = 0
			now, up, down := currentBytes, s.turbo.up.Load(), s.turbo.down.Load()
			traffic, tx, rx := now-before, up-lastUp, down-lastDown
			if continuous && b.live() && quality.contributing(traffic, tx, rx) {
				everContributed = true
				s.turbo.compare(beforeBps, traffic, time.Since(sampleStart))
			}
			// Only the first window can be paired with the contiguous A baseline.
			continuous = false
			if !quality.keep(traffic, tx+rx) {
				if quality.idle >= 3 {
					return true, "idle", quality.proven || everContributed
				}
				return true, "no_gain", quality.proven || everContributed
			}
			if b.live() && quality.contributing(traffic, tx, rx) {
				everContributed = true
				s.turbo.status("active", "contributing")
			} else {
				s.turbo.status("probing", "measuring")
			}
			before, lastUp, lastDown = now, up, down
			if current.ExpiresAt-time.Now().Unix() <= 60 {
				next, reason := getOffer(ctx, c, s.cfg.PSK, allowed)
				if reason != "" {
					return true, reason, quality.proven || everContributed
				}
				if next.PairID != current.PairID || next.PSK != current.PSK || next.endpoint() != current.endpoint() || next.Revision < current.Revision {
					return true, "invalid_offer", quality.proven || everContributed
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
