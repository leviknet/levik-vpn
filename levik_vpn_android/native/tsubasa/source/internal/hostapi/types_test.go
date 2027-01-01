package hostapi

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
)

func testPSK(t *testing.T) string {
	t.Helper()
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		t.Fatalf("rand.Read: %v", err)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

func validConfigMap(t *testing.T) map[string]any {
	t.Helper()
	return map[string]any{
		"schema":               1,
		"sessionId":            "sess_01",
		"generation":           "gen2",
		"host":                 "198.51.100.10",
		"ports":                []int{44301, 44302},
		"psk":                  testPSK(t),
		"presetId":             "balanced-v1",
		"requiredCapabilities": []string{"streams", "datagrams"},
		"keepaliveMs":          15000,
		"connWindowBytes":      8388608,
		"logLevel":             "warn",
	}
}

func mustMarshal(t *testing.T, v any) []byte {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	return b
}

func TestParseConfigValidAndPresets(t *testing.T) {
	for _, preset := range SupportedPresetIDs() {
		t.Run(preset, func(t *testing.T) {
			m := validConfigMap(t)
			m["presetId"] = preset
			cfg, err := ParseConfig(mustMarshal(t, m))
			if err != nil {
				t.Fatalf("ParseConfig(%s) failed: %v", preset, err)
			}
			defer cfg.Wipe()

			rc, spec, err := BuildRelayConfig(cfg)
			if err != nil {
				t.Fatalf("BuildRelayConfig(%s) failed: %v", preset, err)
			}
			defer WipeBytes(rc.PSK)

			if rc.Transport != "udp" {
				t.Fatalf("expected udp transport, got %q", rc.Transport)
			}
			if rc.Knock {
				t.Fatalf("expected Knock=false for mobile preset %s", preset)
			}
			if len(rc.Ports) != 2 || rc.Ports[0] != 44301 || rc.Ports[1] != 44302 {
				t.Fatalf("expected pinned ports [44301 44302], got %v", rc.Ports)
			}
			if spec.ID != preset {
				t.Fatalf("preset spec ID mismatch: %q vs %q", spec.ID, preset)
			}
		})
	}
}

func TestParseConfigRejections(t *testing.T) {
	cases := []struct {
		name     string
		mutate   func(m map[string]any) []byte
		wantCode ErrorCode
	}{
		{
			name:     "empty",
			mutate:   func(map[string]any) []byte { return nil },
			wantCode: CodeInvalidConfig,
		},
		{
			name:     "oversized",
			mutate:   func(map[string]any) []byte { return []byte(strings.Repeat(" ", MaxConfigBytes+1)) },
			wantCode: CodeInvalidConfig,
		},
		{
			name: "unknown_field",
			mutate: func(m map[string]any) []byte {
				m["cabinetToken"] = "secret"
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "trailing_json",
			mutate: func(m map[string]any) []byte {
				return append(mustMarshal(t, m), []byte(`{"extra":true}`)...)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "unsupported_schema",
			mutate: func(m map[string]any) []byte {
				m["schema"] = 2
				return mustMarshal(t, m)
			},
			wantCode: CodeUnsupportedSchema,
		},
		{
			name: "unsupported_generation",
			mutate: func(m map[string]any) []byte {
				m["generation"] = "gen99"
				return mustMarshal(t, m)
			},
			wantCode: CodeUnsupportedGeneration,
		},
		{
			name: "hostname_not_literal_ip",
			mutate: func(m map[string]any) []byte {
				m["host"] = "de1.example.net"
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "unspecified_ip",
			mutate: func(m map[string]any) []byte {
				m["host"] = "0.0.0.0"
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "multicast_ip",
			mutate: func(m map[string]any) []byte {
				m["host"] = "224.0.0.1"
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "ipv6_with_zone",
			mutate: func(m map[string]any) []byte {
				m["host"] = "fe80::1%eth0"
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "empty_ports",
			mutate: func(m map[string]any) []byte {
				m["ports"] = []int{}
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "duplicate_ports",
			mutate: func(m map[string]any) []byte {
				m["ports"] = []int{44301, 44301}
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "port_zero",
			mutate: func(m map[string]any) []byte {
				m["ports"] = []int{0}
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "all_zero_psk",
			mutate: func(m map[string]any) []byte {
				m["psk"] = base64.RawURLEncoding.EncodeToString(make([]byte, 32))
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "short_psk",
			mutate: func(m map[string]any) []byte {
				m["psk"] = "short"
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "unknown_preset",
			mutate: func(m map[string]any) []byte {
				m["presetId"] = "arbitrary-fec"
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "missing_datagrams_capability",
			mutate: func(m map[string]any) []byte {
				m["requiredCapabilities"] = []string{"streams"}
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
		{
			name: "unknown_capability",
			mutate: func(m map[string]any) []byte {
				m["requiredCapabilities"] = []string{"streams", "datagrams", "raw_ip"}
				return mustMarshal(t, m)
			},
			wantCode: CodeInvalidConfig,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			raw := tc.mutate(validConfigMap(t))
			cfg, err := ParseConfig(raw)
			if err == nil {
				cfg.Wipe()
				t.Fatalf("expected error %s, got nil", tc.wantCode.Slug())
			}
			he := AsHostError(err)
			if he.Code != tc.wantCode {
				t.Fatalf("expected error code %s (%d), got %s (%d): %s",
					tc.wantCode.Slug(), tc.wantCode, he.Code.Slug(), he.Code, he.Message)
			}
		})
	}
}

func TestDescribeAndDistinctSignatures(t *testing.T) {
	origBuild, origMarker := LevikBuild, BuildMarker
	defer func() {
		LevikBuild, BuildMarker = origBuild, origMarker
	}()

	LevikBuild, BuildMarker = "2027.01.01-tsubasa.1", "A"
	descA := BuildDescribe()

	LevikBuild, BuildMarker = "2027.01.01-tsubasa.2", "B"
	descB := BuildDescribe()

	if descA.HostAPI != 1 || descA.ModuleID != "tsubasa" {
		t.Fatalf("unexpected describe metadata: %+v", descA)
	}
	if descA.LevikBuild == descB.LevikBuild || descA.BuildMarker == descB.BuildMarker || descA.SelfTestSignature == descB.SelfTestSignature {
		t.Fatalf("Experiment A builds A and B must have distinct build metadata & selfTestSignature: A=%+v B=%+v", descA, descB)
	}
	if len(descA.SupportedGenerations) != 1 || descA.SupportedGenerations[0] != "gen2" {
		t.Fatalf("unexpected supportedGenerations: %v", descA.SupportedGenerations)
	}
}
