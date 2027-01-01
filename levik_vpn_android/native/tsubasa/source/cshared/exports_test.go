package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"github.com/AFK-in-RL/tsubasa/crypto"
	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"

	"github.com/leviknet/levik-core-tsubasa/internal/hostapi"
)

func TestCSharedDynamicLoadAndABIRoundTrip(t *testing.T) {
	clangPath, err := exec.LookPath("clang")
	if err != nil {
		t.Skip("clang not found in PATH; skipping C dlopen ABI test")
	}
	goBin := filepath.Join(runtime.GOROOT(), "bin", "go")
	tmpDir := t.TempDir()

	ext := ".so"
	if runtime.GOOS == "darwin" {
		ext = ".dylib"
	}
	libA := filepath.Join(tmpDir, "liblevik_core_tsubasa_A"+ext)
	libB := filepath.Join(tmpDir, "liblevik_core_tsubasa_B"+ext)
	harnessBin := filepath.Join(tmpDir, "cabi_test")

	// Build two genuinely distinct c-shared libraries (Experiment A host verification).
	buildLib := func(outPath, buildVer, marker string) {
		t.Helper()
		ldflags := "-X github.com/leviknet/levik-core-tsubasa/internal/hostapi.LevikBuild=" + buildVer +
			" -X github.com/leviknet/levik-core-tsubasa/internal/hostapi.BuildMarker=" + marker +
			" -X github.com/AFK-in-RL/tsubasa/version.Version=314.72"
		cmd := exec.Command(goBin, "build", "-buildmode=c-shared", "-ldflags", ldflags, "-o", outPath, ".")
		cmd.Env = append(cmd.Environ(), "CGO_ENABLED=1")
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("go build c-shared (%s) failed: %v\n%s", marker, err, string(out))
		}
	}
	buildLib(libA, "2027.01.01-tsubasa.1", "A")
	buildLib(libB, "2027.01.01-tsubasa.2", "B")

	// Compile C dlopen test harness strictly against include/levik_core_v1.h.
	includeDir := filepath.Join("..", "..", "include")
	srcPath := filepath.Join("testdata", "cabi_test.c")
	ccArgs := []string{"-Wall", "-Wextra", "-Werror", "-I", includeDir, srcPath, "-o", harnessBin}
	if runtime.GOOS == "linux" {
		ccArgs = append(ccArgs, "-ldl")
	}
	if out, err := exec.Command(clangPath, ccArgs...).CombinedOutput(); err != nil {
		t.Fatalf("clang cabi_test failed: %v\n%s", err, string(out))
	}

	// Start a real loopback tsubasa-main server for full C-ABI prepare/start/stats/rebind/stop.
	psk := make([]byte, crypto.PSKSize)
	if _, err := rand.Read(psk); err != nil {
		t.Fatalf("rand.Read: %v", err)
	}
	srvConn, err := relay.ListenUDP("127.0.0.1:0", false)
	if err != nil {
		t.Fatalf("ListenUDP: %v", err)
	}
	srvCtx, srvCancel := context.WithCancel(context.Background())
	srvDone := make(chan error, 1)
	go func() {
		srv := relay.NewServer(srvConn, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 9}, relay.Config{
			Peers:          []relay.Peer{{Name: "cabi_peer", PSK: psk, StreamsOnly: true}},
			Streams:        true,
			ClientToClient: false,
			MaxWire:        1452,
			Win:            sizing.Window{Lo: 312, Hi: 532},
			Policy:         sizing.Auto,
			FEC:            relay.FECConfig{Enabled: true, MaxGen: 16, MaxRedundancy: 6, HARQ: true},
		})
		srvDone <- srv.Run(srvCtx)
	}()
	defer func() {
		srvCancel()
		_ = srvConn.Close()
		<-srvDone
	}()

	cfgBytes, err := json.Marshal(hostapi.ConfigJSON{
		Schema:               1,
		SessionID:            "cabi_lifecycle",
		Generation:           "gen2",
		Host:                 "127.0.0.1",
		Ports:                []int{srvConn.LocalAddr().(*net.UDPAddr).Port},
		PSK:                  base64.RawURLEncoding.EncodeToString(psk),
		PresetID:             hostapi.PresetBalancedV1,
		RequiredCapabilities: []string{"streams", "datagrams", "pq"},
	})
	if err != nil {
		t.Fatalf("marshal config: %v", err)
	}

	outA, err := exec.Command(harnessBin, libA, string(cfgBytes)).CombinedOutput()
	if err != nil {
		t.Fatalf("cabi_test(A) failed: %v\n%s", err, string(outA))
	}
	outB, err := exec.Command(harnessBin, libB).CombinedOutput()
	if err != nil {
		t.Fatalf("cabi_test(B) failed: %v\n%s", err, string(outB))
	}

	descA := parseTaggedJSON[hostapi.DescribeResponse](t, string(outA), "DESCRIBE:")
	descB := parseTaggedJSON[hostapi.DescribeResponse](t, string(outB), "DESCRIBE:")
	stA := parseTaggedJSON[hostapi.SelfTestResponse](t, string(outA), "SELFTEST:")
	stB := parseTaggedJSON[hostapi.SelfTestResponse](t, string(outB), "SELFTEST:")
	statsA := parseTaggedJSON[hostapi.StatsResponse](t, string(outA), "STATS:")

	if descA.BuildMarker != "A" || descB.BuildMarker != "B" {
		t.Fatalf("unexpected build markers: A=%q B=%q", descA.BuildMarker, descB.BuildMarker)
	}
	if descA.LevikBuild == descB.LevikBuild || descA.SelfTestSignature == descB.SelfTestSignature {
		t.Fatalf("builds A and B must have distinct levikBuild and selfTestSignature")
	}
	if !stA.OK || !stB.OK || stA.SelfTestSignature != descA.SelfTestSignature || stB.SelfTestSignature != descB.SelfTestSignature {
		t.Fatalf("selfTest signatures did not match describe: A=%+v B=%+v", stA, stB)
	}
	if !statsA.Connected || !statsA.SecuredPQ || statsA.State != "running" {
		t.Fatalf("unexpected C-ABI stats: %+v", statsA)
	}
}

func parseTaggedJSON[T any](t *testing.T, output, prefix string) T {
	t.Helper()
	for _, line := range strings.Split(output, "\n") {
		if strings.HasPrefix(line, prefix) {
			var v T
			if err := json.Unmarshal([]byte(strings.TrimPrefix(line, prefix)), &v); err != nil {
				t.Fatalf("unmarshal %s: %v (line=%s)", prefix, err, line)
			}
			return v
		}
	}
	t.Fatalf("missing prefix %q in output:\n%s", prefix, output)
	var zero T
	return zero
}
