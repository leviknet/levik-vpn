"""Generate a Go overlay for the pinned relay without editing the module cache.

Count successful UDP payload I/O at the connected socket (including batch
writes). The per-socket callback is supplied only by the actual physical
protector. The internal A-to-B loopback bridge never registers a callback.
"""
import hashlib
import os
import shutil
import sys
from pathlib import Path


def replace(text, old, new, count=1):
    if text.count(old) != count:
        raise SystemExit("Unexpected relay source. Review UDP observer before updating the pin.")
    return text.replace(old, new)


src = Path(sys.argv[1]).resolve() / "relay"
out = Path(sys.argv[2]).resolve()
out.mkdir(parents=True, exist_ok=True)
root = Path(__file__).resolve().parents[1]
# Include the exact input pin and patch recipe in Go build metadata. This
# preserves a stable, verifiable SBOM even for a local module replacement.
digest = hashlib.sha256((root / "UPSTREAM_PIN.json").read_bytes() + Path(__file__).read_bytes()).hexdigest()
module = out / ("tsubasa-" + digest)
shutil.copytree(src.parent, module, copy_function=shutil.copyfile)
# Go marks its module directories read-only. Make the private copy
# removable when the build or a validation step exits.
for folder, _, _ in os.walk(module):
    Path(folder).chmod(0o700)

for name in ("mtu.go", "relay.go", "runs.go", "streams.go", "explore.go", "settings.go"):
    body = (src / name).read_text()
    if name == "mtu.go":
        body = replace(body, "type sock struct {", """type sock struct {
    meter func(int, int)""")
        prefix, methods = body.split("func (s sock) Read(", 1)
        for args in ("0, n", "n, 0"):
            methods = methods.replace("\treturn n, err", """
    if n > 0 && s.meter != nil { s.meter(""" + args + """) }
    return n, err""", 1)
        if methods.count("s.meter(") != 2:
            raise SystemExit("Socket methods changed")
        body = prefix + "func (s sock) Read(" + methods
    if name == "relay.go":
        body = replace(body, "func (c Config) dialWire(addr *net.UDPAddr)", """type levikMeterSocket struct {
    syscall.RawConn
    meter *func(int, int)
}

func (s levikMeterSocket) SetLevikMeter(m func(int, int)) { *s.meter = m }

func (c Config) dialWire(addr *net.UDPAddr)""")
        body = replace(body, "udp, err := c.dialUDP(addr, from)", """var meter func(int, int)
    if control := c.Control; control != nil {
        c.Control = func(network, address string, raw syscall.RawConn) error {
            return control(network, address, levikMeterSocket{raw, &meter})
        }
    }
    udp, err := c.dialUDP(addr, from)""")
        body = replace(body, "s := sock{UDPConn: udp}", "s := sock{UDPConn: udp, meter: meter}")
        # A reconfiguration must race the anchor ports, not a previous, closed
        # bridge in the client's cached dial plan. Keep the winning A socket
        # only. The relay's own holdEach then opens the declared alternate.
        body = replace(body, "all = c.asksAt(server, d.addr)", """all = c.asksAt(server, d.addr)
        if !mine {
            all = slices.DeleteFunc(all, func(a *net.UDPAddr) bool { return !a.IP.Equal(server.IP) })
        }""")
        body = replace(body, "asked = from.keep(cfg.paths())", """keep := cfg.paths()
            if len(cfg.Also) == 1 && cfg.Also[0].Addr().IsLoopback() { keep = 1 }
            asked = from.keep(keep)""")
        body = replace(body, "n := c.cfg().paths() - 1", """n := c.cfg().paths() - 1
    if also := c.cfg().Also; len(also) == 1 && also[0].Addr().IsLoopback() { n = 0 }""")
        # Mobile battery optimization: allow host wrapper to suspend keepalives during
        # zero-stream idle (matching CapBack/keptFor=24h) and relax keepalive cadence
        # when screen is off or Doze/Battery Saver is active.
        body = replace(
            body,
            "\tawake     news.News                   // a flow has come back (rest.go)",
            """\tawake     news.News                   // a flow has come back (rest.go)
\tlevikIdleCheck       atomic.Pointer[func() bool]
\tlevikRelaxedBeat     atomic.Pointer[func() time.Duration]
\tlevikStreamsLink     atomic.Pointer[link.Link]
\tlevikKeepalivePaused atomic.Bool
\tlevikPowerWake       news.News""",
        )
        body = replace(
            body,
            "\tc.began, c.nth = placeAt(addr), d.nth",
            """\tc.levikStreamsLink.Store(nil)
\tc.began, c.nth = placeAt(addr), d.nth""",
        )
        body = replace(
            body,
            """func (c *Client) keepaliveLoop(ctx context.Context) {
\tevery := c.beat()
\tt := time.NewTimer(every)
\tdefer t.Stop()
\tfor {
\t\tselect {
\t\tcase <-ctx.Done():
\t\t\treturn
\t\tcase <-t.C:
\t\t\tc.mu.Lock()
\t\t\ttun, l := c.tun, c.link
\t\t\tc.mu.Unlock()
\t\t\tawake := c.awake.Next()
\t\t\tif c.mayRest(l) {
\t\t\t\tleft := c.restsIn()
\t\t\t\tif left <= 0 {
\t\t\t\t\tc.restStreams()
\t\t\t\t\tselect {
\t\t\t\t\tcase <-ctx.Done():
\t\t\t\t\t\treturn
\t\t\t\t\tcase <-awake:
\t\t\t\t\t}
\t\t\t\t\tleft = every
\t\t\t\t}
\t\t\t\tt.Reset(left)
\t\t\t\tcontinue
\t\t\t}
\t\t\tagain := every
\t\t\tif tun != nil && l != nil {
\t\t\t\tvar w []byte
\t\t\t\tif w, again = l.KeepOpen(time.Now(), every); w != nil {
\t\t\t\t\ttellTo(tun, w) // a question: unanswered, the link asks again (probes)
\t\t\t\t\tevery = c.beat()
\t\t\t\t}
\t\t\t}
\t\t\tt.Reset(again)
\t\t}
\t}
}""",
            """func (c *Client) SetLevikPower(idleCheck func() bool, relaxedBeat func() time.Duration) {
\tif idleCheck != nil {
\t\tc.levikIdleCheck.Store(&idleCheck)
\t} else {
\t\tc.levikIdleCheck.Store(nil)
\t}
\tif relaxedBeat != nil {
\t\tc.levikRelaxedBeat.Store(&relaxedBeat)
\t} else {
\t\tc.levikRelaxedBeat.Store(nil)
\t}
\tc.LevikWakeKeepalive()
}

func (c *Client) LevikWakeKeepalive() {
\tc.levikPowerWake.Tell()
\tc.awake.Tell()
}

func (c *Client) LevikKeepalivePaused() bool {
\treturn c.levikKeepalivePaused.Load()
}

func (c *Client) levikBeat() time.Duration {
\tif fn := c.levikRelaxedBeat.Load(); fn != nil {
\t\tif d := (*fn)(); d > 0 {
\t\t\treturn jittered(d)
\t\t}
\t}
\treturn c.beat()
}

func (c *Client) levikCanIdleRest(l *link.Link) bool {
\tif l == nil || !l.Has(crypto.CapBack|crypto.CapStream) {
\t\treturn false
\t}
\t// Server only sets ss.comesBack=true at handshake for lookQUIC/Rests;
\t// for other presets it sets comesBack once a stream runs on this link.
\tif !c.cfg().Rests && !c.cfg().lookQUIC() && c.levikStreamsLink.Load() != l {
\t\treturn false
\t}
\tif c.StreamsOpen() > 0 {
\t\treturn false
\t}
\tif fn := c.levikIdleCheck.Load(); fn == nil || !(*fn)() {
\t\treturn false
\t}
\treturn true
}

func (c *Client) keepaliveLoop(ctx context.Context) {
\tevery := c.levikBeat()
\tt := time.NewTimer(every)
\tdefer t.Stop()
\tdefer c.levikKeepalivePaused.Store(false)
\tfor {
\t\tpowerWake := c.levikPowerWake.Next()
\t\tfromPowerWake := false
\t\tselect {
\t\tcase <-ctx.Done():
\t\t\treturn
\t\tcase <-powerWake:
\t\t\tfromPowerWake = true
\t\t\tif !t.Stop() {
\t\t\t\tselect {
\t\t\t\tcase <-t.C:
\t\t\t\tdefault:
\t\t\t\t}
\t\t\t}
\t\tcase <-t.C:
\t\t}
\t\tc.mu.Lock()
\t\ttun, l := c.tun, c.link
\t\tc.mu.Unlock()
\t\tawake := c.awake.Next()
\t\tpowerWake2 := c.levikPowerWake.Next()
\t\tif c.mayRest(l) {
\t\t\tleft := c.restsIn()
\t\t\tif left <= 0 {
\t\t\t\tc.restStreams()
\t\t\t\tc.levikKeepalivePaused.Store(true)
\t\t\t\tselect {
\t\t\t\tcase <-ctx.Done():
\t\t\t\t\treturn
\t\t\t\tcase <-awake:
\t\t\t\tcase <-powerWake2:
\t\t\t\t}
\t\t\t\tc.levikKeepalivePaused.Store(false)
\t\t\t\tevery = c.levikBeat()
\t\t\t\tleft = every
\t\t\t}
\t\t\tt.Reset(left)
\t\t\tcontinue
\t\t}
\t\tif c.levikCanIdleRest(l) {
\t\t\tc.restStreams()
\t\t\tc.levikKeepalivePaused.Store(true)
\t\t\twoke := false
\t\t\tif c.levikCanIdleRest(l) {
\t\t\t\tselect {
\t\t\t\tcase <-ctx.Done():
\t\t\t\t\treturn
\t\t\t\tcase <-awake:
\t\t\t\t\twoke = true
\t\t\t\tcase <-powerWake2:
\t\t\t\t\twoke = true
\t\t\t\t}
\t\t\t}
\t\t\tc.levikKeepalivePaused.Store(false)
\t\t\tevery = c.levikBeat()
\t\t\tif woke {
\t\t\t\t// Probe immediately upon leaving paused rest so stale NAT/session
\t\t\t\t// state is refreshed or recovered right away instead of waiting every.
\t\t\t\tc.mu.Lock()
\t\t\t\twTun, wLink := c.tun, c.link
\t\t\t\tc.mu.Unlock()
\t\t\t\tif wTun != nil && wLink != nil && !c.levikCanIdleRest(wLink) {
\t\t\t\t\tif w, _ := wLink.KeepOpen(time.Now(), 0); w != nil {
\t\t\t\t\t\ttellTo(wTun, w)
\t\t\t\t\t} else {
\t\t\t\t\t\ttellTo(wTun, wLink.Keepalive())
\t\t\t\t\t}
\t\t\t\t}
\t\t\t}
\t\t\tt.Reset(every)
\t\t\tcontinue
\t\t}
\t\tif fromPowerWake {
\t\t\tevery = c.levikBeat()
\t\t\tt.Reset(every)
\t\t\tcontinue
\t\t}
\t\tagain := every
\t\tif tun != nil && l != nil {
\t\t\tvar w []byte
\t\t\tif w, again = l.KeepOpen(time.Now(), every); w != nil {
\t\t\t\ttellTo(tun, w) // a question: unanswered, the link asks again (probes)
\t\t\t\tevery = c.levikBeat()
\t\t\t}
\t\t}
\t\tt.Reset(again)
\t}
}""",
        )
    if name == "streams.go":
        body = replace(
            body,
            """func (c *Client) sendDatagrams(token uint32, stream uint64, ps [][]byte) bool {
\tc.lastTX.now()""",
            """func (c *Client) sendDatagrams(token uint32, stream uint64, ps [][]byte) bool {
\tc.lastTX.now()
\tif c.levikKeepalivePaused.Load() {
\t\tc.LevikWakeKeepalive()
\t}""",
        )
        body = replace(
            body,
            """func (c *Client) sendStreams(token uint32, path uint8, pkts [][]byte, filler []bool) error {
\tc.lastTX.now()""",
            """func (c *Client) sendStreams(token uint32, path uint8, pkts [][]byte, filler []bool) error {
\tc.lastTX.now()
\tif c.levikKeepalivePaused.Load() {
\t\tc.LevikWakeKeepalive()
\t}""",
        )
        body = replace(
            body,
            """\tif cs != nil && cs.token == ev.Token {
\t\tc.down.Add(uint64(len(ev.Data)))
\t\tcs.conn.ReceiveOn(ev.Path, ev.Data)
\t}""",
            """\tif cs != nil && cs.token == ev.Token {
\t\tif cur := c.currentLink(); cur != nil {
\t\t\tc.levikStreamsLink.Store(cur)
\t\t}
\t\tc.down.Add(uint64(len(ev.Data)))
\t\tcs.conn.ReceiveOn(ev.Path, ev.Data)
\t}""",
        )
    if name == "explore.go":
        # When Paths==1 (single-path with failover ports) or Turbo loopback bridge,
        # hold only declared Also targets instead of opening/probing every backup port.
        body = replace(
            body,
            """func (c Config) holds(server *net.UDPAddr) []netip.AddrPort {
\tat := c.also(server)
\tfor _, port := range c.ports() {
\t\tat = append(at, netip.AddrPortFrom(placeAt(server).Addr(), port))
\t}
\treturn at
}""",
            """func (c Config) holds(server *net.UDPAddr) []netip.AddrPort {
\tat := c.also(server)
\tif c.paths() <= 1 || (len(c.Also) == 1 && c.Also[0].Addr().IsLoopback()) {
\t\treturn at
\t}
\tfor _, port := range c.ports() {
\t\tat = append(at, netip.AddrPortFrom(placeAt(server).Addr(), port))
\t}
\treturn at
}""",
        )
        body = replace(
            body,
            """\tif dead || inUse < e.inUse {
\t\te.draws, e.next = 0, now // a flow in use was lost: what there is to find has changed
\t}
\te.inUse = inUse""",
            """\tlostUse := dead || inUse < e.inUse
\tif lostUse {
\t\te.draws, e.next = 0, now // a flow in use was lost: what there is to find has changed
\t}
\te.inUse = inUse""",
        )
        body = replace(
            body,
            """\te.tire(stats, now)
\tdraw := slices.DeleteFunc(slices.Clone(places), c.cfg().one)""",
            """\te.tire(stats, now)
\tif len(c.cfg().Also) == 1 && c.cfg().Also[0].Addr().IsLoopback() {
\t\treturn
\t}
\tif c.cfg().paths() <= 1 && len(c.cfg().Also) == 0 && !dead && !lostUse && inUse >= c.cfg().paths() {
\t\treturn
\t}
\tdraw := slices.DeleteFunc(slices.Clone(places), c.cfg().one)""",
        )
    if name == "settings.go":
        body = replace(
            body,
            """\t\tcs.Watched = func() bool {
\t\t\tl := c.currentLink()
\t\t\treturn l != nil && l.Has(crypto.Cap312)
\t\t}""",
            """\t\tcs.Watched = func() bool {
\t\t\tl := c.currentLink()
\t\t\treturn l != nil && l.Has(crypto.Cap312)
\t\t}
\t\tcs.Idle = func() bool {
\t\t\tl := c.currentLink()
\t\t\treturn l != nil && !l.Busy()
\t\t}""",
        )
    if name == "runs.go":
        body = replace(body, "return s.runs.w.write(ds, nil, false) == nil", """if s.runs.w.write(ds, nil, false) != nil { return false }
    if s.meter != nil {
        size := 0
        for _, d := range ds { size += len(d) }
        s.meter(size, 0)
    }
    return true""")
    (module / "relay" / name).write_text(body)

calib_path = module / "internal" / "calib" / "calib.go"
calib_body = calib_path.read_text()
calib_body = replace(
    calib_body,
    "\tWatched func() bool\n}",
    "\tWatched func() bool\n\tIdle    func() bool\n}",
)
calib_body = replace(
    calib_body,
    """\tfor {
\t\tselect {
\t\tcase <-ctx.Done():
\t\t\treturn
\t\tcase <-again:
\t\tcase <-c.look:
\t\t\tselect {
\t\t\tcase <-ctx.Done():
\t\t\t\treturn
\t\t\tcase <-time.After(time.Until(ready)):
\t\t\t}
\t\t}
\t\tagain = nil""",
    """\tfor {
\t\tperiodic := false
\t\tselect {
\t\tcase <-ctx.Done():
\t\t\treturn
\t\tcase <-again:
\t\t\tperiodic = true
\t\tcase <-c.look:
\t\t\tselect {
\t\t\tcase <-ctx.Done():
\t\t\t\treturn
\t\t\tcase <-time.After(time.Until(ready)):
\t\t\t}
\t\t}
\t\tif periodic && c.s.Idle != nil && c.s.Idle() {
\t\t\tagain = time.After(c.nextInterval())
\t\t\tcontinue
\t\t}
\t\tagain = nil""",
)
calib_path.write_text(calib_body)
core = root / "source"
shutil.copytree(root / "include", out / "include", copy_function=shutil.copyfile)
# Keep the module replacement relative and reproducible across workspaces.
shutil.copytree(core, out / "source", copy_function=shutil.copyfile)
with (out / "source" / "go.mod").open("a") as mod:
    mod.write(f"\nreplace github.com/AFK-in-RL/tsubasa => ../{module.name}\n")
