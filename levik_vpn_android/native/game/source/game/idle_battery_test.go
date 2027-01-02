package game

import (
	"encoding/hex"
	"encoding/json"
	"errors"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"levik.local/levik-game/wire"
)

type recordedPacket struct {
	port   int
	packet wire.Packet
}

type fakeIdleTransport struct {
	port    int
	closed  atomic.Bool
	onSend  func(port int, frame []byte)
}

func (t *fakeIdleTransport) Send(frame []byte) error {
	if t.closed.Load() {
		return errors.New("closed")
	}
	if t.onSend != nil {
		t.onSend(t.port, append([]byte(nil), frame...))
	}
	return nil
}

func (t *fakeIdleTransport) Close()       { t.closed.Store(true) }
func (t *fakeIdleTransport) Closed() bool { return t.closed.Load() }

type mockGameNet struct {
	mu           sync.Mutex
	client       *Client
	portToNode   map[int]string
	nodeInstance map[string][16]byte
	dropPings    bool
	authStatus   string
	sent         []recordedPacket
	receivers    map[int][]func([]byte)
}

func newMockGameNet(portToNode map[int]string) *mockGameNet {
	instances := make(map[string][16]byte, len(portToNode))
	var idx byte = 1
	for _, node := range portToNode {
		if _, ok := instances[node]; !ok {
			var inst [16]byte
			inst[0] = idx
			idx++
			instances[node] = inst
		}
	}
	return &mockGameNet{
		portToNode:   portToNode,
		nodeInstance: instances,
		authStatus:   "ok",
		receivers:    map[int][]func([]byte){},
	}
}

func (m *mockGameNet) dial(port int, _ string, receive func([]byte)) (Transport, error) {
	m.mu.Lock()
	m.receivers[port] = append(m.receivers[port], receive)
	m.mu.Unlock()
	tr := &fakeIdleTransport{
		port: port,
		onSend: func(p int, frame []byte) {
			m.handleUp(p, frame, receive)
		},
	}
	return tr, nil
}

func (m *mockGameNet) handleUp(port int, frame []byte, receive func([]byte)) {
	m.mu.Lock()
	c := m.client
	m.mu.Unlock()
	if c == nil {
		return
	}
	pkt, ok := wire.Decode(frame, c.resolve)
	if !ok {
		return
	}
	exitID := pkt.ExitNodeID
	if exitID == "" {
		exitID = m.portToNode[port]
	}
	m.mu.Lock()
	m.sent = append(m.sent, recordedPacket{port: port, packet: pkt})
	inst := m.nodeInstance[exitID]
	dropPings := m.dropPings
	authStatus := m.authStatus
	m.mu.Unlock()

	var reply *wire.Packet
	switch pkt.Kind {
	case wire.KindPing:
		if dropPings {
			return
		}
		reply = &wire.Packet{
			Version:    pkt.Version,
			Kind:       wire.KindPong,
			Path:       pkt.Path,
			ExitNodeID: exitID,
			Session:    pkt.Session,
			Sequence:   pkt.Sequence,
			Payload:    inst[:],
		}
	case wire.KindNodeInfo:
		body, _ := json.Marshal(map[string]any{
			"version":  2,
			"nodeId":   exitID,
			"instance": hex.EncodeToString(inst[:]),
			"capabilities": map[string]bool{
				"lgm3": true,
				"mesh": true,
				"eim":  true,
				"auth": true,
			},
		})
		reply = &wire.Packet{
			Version:    2,
			Kind:       wire.KindNodeInfo,
			Path:       pkt.Path,
			ExitNodeID: exitID,
			Session:    pkt.Session,
			Sequence:   pkt.Sequence,
			Payload:    body,
		}
	case wire.KindAuth:
		if authStatus == "" {
			return
		}
		body, _ := json.Marshal(map[string]string{"status": authStatus})
		reply = &wire.Packet{
			Version:    2,
			Kind:       wire.KindAuthResult,
			Path:       pkt.Path,
			ExitNodeID: exitID,
			Session:    pkt.Session,
			Sequence:   pkt.Sequence,
			Payload:    body,
		}
	}
	if reply != nil {
		raw, err := wire.Append(nil, reply)
		if err == nil {
			go receive(raw)
		}
	}
}

func (m *mockGameNet) countKind(kind wire.Kind) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	n := 0
	for _, item := range m.sent {
		if item.packet.Kind == kind {
			n++
		}
	}
	return n
}

func (m *mockGameNet) resetCounts() {
	m.mu.Lock()
	m.sent = nil
	m.mu.Unlock()
}

func newIdleTestClient(t *testing.T, m *mockGameNet, routes []RouteConfig, nodes []NodeConfig, preferred, token string, nowFn func() time.Time) *Client {
	t.Helper()
	raw, _ := json.Marshal(map[string]any{
		"version":         1,
		"listen":          map[string]any{"port": 0, "uuid": testUUID},
		"password":        "test-password-0123456789",
		"routes":          routes,
		"nodes":           nodes,
		"preferredExitId": preferred,
		"relayToken":      token,
	})
	cfg, err := ParseConfig(raw)
	if err != nil {
		t.Fatal(err)
	}
	c := New(cfg, m.dial, func(string) {})
	c.now = nowFn
	c.validTarget = func([4]byte) bool { return true }
	m.mu.Lock()
	m.client = c
	m.mu.Unlock()
	t.Cleanup(c.Stop)
	return c
}

func runTick(c *Client) {
	c.mu.Lock()
	c.tick()
	c.mu.Unlock()
}

func meshPathCount(c *Client) int {
	c.mu.Lock()
	defer c.mu.Unlock()
	n := 0
	for _, p := range c.paths {
		if !p.removed && p.entry != p.exit {
			n++
		}
	}
	return n
}

func TestIdleMeshCooldownAndRewarmOnFirstPacket(t *testing.T) {
	var mu sync.Mutex
	cur := time.Date(2027, 1, 1, 12, 0, 0, 0, time.UTC)
	now := func() time.Time { mu.Lock(); defer mu.Unlock(); return cur }
	advance := func(d time.Duration) { mu.Lock(); cur = cur.Add(d); mu.Unlock() }

	m := newMockGameNet(map[int]string{3001: "entry-a", 3002: "exit-b"})
	c := newIdleTestClient(
		t,
		m,
		[]RouteConfig{{Index: 0, Port: 3001, NodeID: "entry-a"}, {Index: 1, Port: 3002, NodeID: "exit-b"}},
		[]NodeConfig{{NodeID: "entry-a", Name: "A", State: "enabled"}, {NodeID: "exit-b", Name: "B", State: "enabled"}},
		"exit-b",
		"",
		now,
	)

	// Open direct paths and gather caps + initial startup mesh warmup.
	for i := 0; i < 40; i++ {
		runTick(c)
		time.Sleep(15 * time.Millisecond)
		advance(50 * time.Millisecond)
		if meshPathCount(c) > 0 {
			break
		}
	}
	if meshPathCount(c) == 0 {
		t.Fatal("expected initial startup warmup to open a backup mesh path")
	}

	// Idle ticks must NOT refresh warmAt, so backup mesh closes after warmFor (2m).
	for elapsed := time.Duration(0); elapsed < warmFor+15*time.Second; elapsed += 15 * time.Second {
		advance(15 * time.Second)
		runTick(c)
		time.Sleep(5 * time.Millisecond)
	}
	if got := meshPathCount(c); got != 0 {
		t.Fatalf("expected backup mesh paths to cool down after %s idle, got %d", warmFor, got)
	}

	// First game packet immediately wakes and re-warms backup mesh tunnels.
	c1, c2 := net.Pipe()
	t.Cleanup(func() { _ = c2.Close() })
	cn := &conn{c: c1, out: make(chan []byte, 4), flows: map[endpoint]*flow{}, wires: map[string]*wireFlow{}}
	c.mu.Lock()
	c.conns[cn] = struct{}{}
	c.forward(cn, endpoint{address: [4]byte{1, 1, 1, 1}, port: 5000}, []byte("hello"))
	c.mu.Unlock()

	select {
	case <-c.wake:
	default:
		t.Fatal("expected first game packet from idle to signal c.wake")
	}
	runTick(c)
	if got := meshPathCount(c); got == 0 {
		t.Fatal("expected backup mesh path to re-warm immediately on first game packet")
	}

	// After the match ends (flow expires after flowIdle + warmFor), backup mesh cools down again.
	advance(flowIdle + 5*time.Second)
	runTick(c)
	for elapsed := time.Duration(0); elapsed < warmFor+15*time.Second; elapsed += 15 * time.Second {
		advance(15 * time.Second)
		runTick(c)
		time.Sleep(5 * time.Millisecond)
	}
	if got := meshPathCount(c); got != 0 {
		t.Fatalf("expected backup mesh paths to cool down again after match ends, got %d", got)
	}
}

func TestIdleAuthSkippedWhenStableAndRetriedOnReopenOrPlay(t *testing.T) {
	var mu sync.Mutex
	cur := time.Date(2027, 1, 1, 12, 0, 0, 0, time.UTC)
	now := func() time.Time { mu.Lock(); defer mu.Unlock(); return cur }
	advance := func(d time.Duration) { mu.Lock(); cur = cur.Add(d); mu.Unlock() }

	m := newMockGameNet(map[int]string{4001: "exit-a"})
	c := newIdleTestClient(
		t,
		m,
		[]RouteConfig{{Index: 0, Port: 4001, NodeID: "exit-a"}},
		[]NodeConfig{{NodeID: "exit-a", Name: "A", State: "enabled"}},
		"exit-a",
		"TEdUMQ" + strings.Repeat("a", 120),
		now,
	)

	// Wait until path opens, receives Pong, authenticates, and receives AuthResult("ok").
	for i := 0; i < 40; i++ {
		runTick(c)
		time.Sleep(15 * time.Millisecond)
		advance(50 * time.Millisecond)
		if c.Status().Auth == "ok" {
			break
		}
	}
	if c.Status().Auth != "ok" {
		t.Fatal("expected initial auth to succeed")
	}

	m.resetCounts()
	// Idle ticks across multiple authEvery (15s) intervals must NOT resend KindAuth
	// AND must NOT advance c.lastAuth so match start re-authenticates immediately.
	c.mu.Lock()
	authBeforeIdle := c.lastAuth
	c.mu.Unlock()
	for i := 0; i < 4; i++ {
		advance(authEvery + time.Second)
		runTick(c)
		time.Sleep(10 * time.Millisecond)
	}
	if got := m.countKind(wire.KindAuth); got != 0 {
		t.Fatalf("expected 0 redundant idle KindAuth packets on stable authenticated path, got %d", got)
	}
	c.mu.Lock()
	authAfterIdle := c.lastAuth
	c.mu.Unlock()
	if !authAfterIdle.Equal(authBeforeIdle) {
		t.Fatalf("expected c.lastAuth not to advance when all idle paths were skipped (before=%v after=%v)", authBeforeIdle, authAfterIdle)
	}

	// Transitioning idle -> playing immediately re-authenticates on the very next tick (no 15s wait).
	c.mu.Lock()
	c.lastPacket = now()
	c.tick()
	c.mu.Unlock()
	time.Sleep(15 * time.Millisecond)
	if got := m.countKind(wire.KindAuth); got == 0 {
		t.Fatal("expected immediate KindAuth on idle -> playing transition without waiting authEvery")
	}

	// Recovering from prolonged silence (>= relaySessionSilent) with the same relay instance
	// clears authAckedKey and immediately re-authenticates on the recovery Pong.
	advance(relaySessionSilent + time.Second)
	m.resetCounts()
	c.mu.Lock()
	c.ping(c.paths[0])
	c.mu.Unlock()
	for i := 0; i < 40; i++ {
		time.Sleep(15 * time.Millisecond)
		if m.countKind(wire.KindAuth) > 0 {
			break
		}
	}
	if got := m.countKind(wire.KindAuth); got == 0 {
		t.Fatal("expected immediate KindAuth when recovering from prolonged silence with same instance")
	}
	m.resetCounts()

	// Failed auth must NOT be suppressed while idle: it retries at authEvery.
	m.mu.Lock()
	m.authStatus = "rejected"
	m.mu.Unlock()
	c.mu.Lock()
	c.exits["exit-a"].auth = "rejected"
	c.paths[0].authAckedKey = ""
	c.mu.Unlock()
	m.resetCounts()
	advance(authEvery + time.Second)
	runTick(c)
	time.Sleep(15 * time.Millisecond)
	if got := m.countKind(wire.KindAuth); got == 0 {
		t.Fatal("expected failed auth path to retry KindAuth while idle")
	}
	m.mu.Lock()
	m.authStatus = "ok"
	m.mu.Unlock()
	m.resetCounts()

	// Reopening the path must clear auth state and re-authenticate immediately on first Pong.
	c.mu.Lock()
	c.open(c.paths[0])
	c.mu.Unlock()
	for i := 0; i < 40; i++ {
		time.Sleep(15 * time.Millisecond)
		if m.countKind(wire.KindAuth) > 0 {
			break
		}
	}
	if got := m.countKind(wire.KindAuth); got == 0 {
		t.Fatal("expected reopened path to re-authenticate immediately")
	}

	// Wait for AuthResult("ok") on reopened path, then verify active play still refreshes authEvery.
	for i := 0; i < 40; i++ {
		c.mu.Lock()
		authed := c.pathAuthenticated(c.paths[0])
		c.mu.Unlock()
		if authed {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	m.resetCounts()
	advance(authEvery + time.Second)
	c.mu.Lock()
	c.lastPacket = now()
	c.tick()
	c.mu.Unlock()
	if got := m.countKind(wire.KindAuth); got == 0 {
		t.Fatal("expected active play to refresh KindAuth at authEvery")
	}
}

func TestIdlePingCadence35sAndRetryOnDropAndFastDuringPlay(t *testing.T) {
	var mu sync.Mutex
	cur := time.Date(2027, 1, 1, 12, 0, 0, 0, time.UTC)
	now := func() time.Time { mu.Lock(); defer mu.Unlock(); return cur }
	advance := func(d time.Duration) { mu.Lock(); cur = cur.Add(d); mu.Unlock() }

	m := newMockGameNet(map[int]string{5001: "exit-a"})
	c := newIdleTestClient(
		t,
		m,
		[]RouteConfig{{Index: 0, Port: 5001, NodeID: "exit-a"}},
		[]NodeConfig{{NodeID: "exit-a", Name: "A", State: "enabled"}},
		"exit-a",
		"",
		now,
	)

	// Wait until path is established and capsKnown.
	for i := 0; i < 40; i++ {
		runTick(c)
		time.Sleep(15 * time.Millisecond)
		advance(50 * time.Millisecond)
		c.mu.Lock()
		ready := c.exits["exit-a"] != nil && c.exits["exit-a"].capsKnown && c.paths[0].hasInstance && c.paths[0].awaitingSince.IsZero()
		c.mu.Unlock()
		if ready {
			break
		}
	}

	// Synchronize lastAll baseline on one idle ping.
	advance(idlePing)
	runTick(c)
	time.Sleep(25 * time.Millisecond)
	m.resetCounts()

	// Advancing 30s (< 35s idlePing) must send 0 pings when idle.
	advance(15 * time.Second)
	runTick(c)
	advance(15 * time.Second)
	runTick(c)
	if got := m.countKind(wire.KindPing); got != 0 {
		t.Fatalf("expected 0 pings before 35s idlePing, got %d", got)
	}

	// At 35s, exactly 1 idle ping is sent and the path stays fresh (< 65s idleFresh).
	advance(5 * time.Second)
	runTick(c)
	time.Sleep(25 * time.Millisecond)
	if got := m.countKind(wire.KindPing); got != 1 {
		t.Fatalf("expected 1 ping at 35s idlePing, got %d", got)
	}
	if status := c.Status(); status.State == "unavailable" {
		t.Fatalf("expected path to remain fresh across 35s idle ping, got %+v", status)
	}

	// If an idle ping is dropped, tickInterval stays 1s while awaitingSince is set so retries
	// fire promptly every 5s well before the 60s relay timeout even across multiple drops.
	m.mu.Lock()
	m.dropPings = true
	m.mu.Unlock()
	m.resetCounts()
	advance(idlePing)
	runTick(c)
	if got := m.countKind(wire.KindPing); got != 1 {
		t.Fatalf("expected 1 ping at next 35s boundary, got %d", got)
	}
	advance(2 * time.Second) // past pingTimeout (1.5s), still awaitingSince != 0
	c.mu.Lock()
	awaitingInterval := c.tickInterval(now())
	c.mu.Unlock()
	if awaitingInterval != time.Second {
		t.Fatalf("expected tickInterval=1s while path has awaitingSince set, got %s", awaitingInterval)
	}
	advance(idlePingRetry - 2*time.Second)
	runTick(c)
	if got := m.countKind(wire.KindPing); got != 2 {
		t.Fatalf("expected dropped idle ping retry after %s, got %d total pings", idlePingRetry, got)
	}

	// During active play, tickInterval immediately returns fastPing (200ms).
	c.mu.Lock()
	c.lastPacket = now()
	gotInterval := c.tickInterval(now())
	c.mu.Unlock()
	if gotInterval != fastPing {
		t.Fatalf("expected active play tickInterval=%s, got %s", fastPing, gotInterval)
	}
}
