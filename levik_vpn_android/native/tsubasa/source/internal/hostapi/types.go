package hostapi

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"time"

	"github.com/AFK-in-RL/tsubasa/crypto"
	"github.com/AFK-in-RL/tsubasa/version"
)

const (
	HostAPIVersion   = 1
	ModuleID         = "tsubasa"
	ConfigSchemaV1   = 1
	GenerationGen2   = "gen2"
	MaxConfigBytes   = 8192
	MaxPorts         = 8
	MaxCapabilities  = 8
	DefaultKeepalive = 15000 // ms
	MinKeepaliveMs   = 5000
	MaxKeepaliveMs   = 60000
	DefaultConnWin   = 8 * 1024 * 1024 // 8 MiB
	MinConnWinBytes  = 256 * 1024      // 256 KiB
	MaxConnWinBytes  = 32 * 1024 * 1024

	DefaultStartTimeoutMs   = 15000
	MinStartTimeoutMs       = 1000
	MaxStartTimeoutMs       = 60000
	DefaultControlTimeoutMs = 5000
	MinControlTimeoutMs     = 500
	MaxControlTimeoutMs     = 30000
	DefaultStopTimeoutMs    = 3000
	MinStopTimeoutMs        = 200
	MaxStopTimeoutMs        = 15000
	DefaultSelfTestMs       = 5000
	MinSelfTestMs           = 500
	MaxSelfTestMs           = 15000

	// Power-mode bitmask flags for levik_core_v1_set_power_mode.
	PowerInteractive uint32 = 0
	PowerScreenOff   uint32 = 1 << 0
	PowerDozeOrSaver uint32 = 1 << 1
	PowerPrimaryCell uint32 = 1 << 2
)

// Build metadata injected at link time (-ldflags "-X ...").
var (
	LevikBuild      = "2027.01.01-tsubasa.1"
	BuildMarker     = "dev"
	UpstreamVersion = "314.72"
	TargetABI       = ""
	SourcePinDigest = "dev-unpinned"
)

// ErrorCode matches enum levik_core_v1_error in include/levik_core_v1.h.
type ErrorCode int32

const (
	CodeOK                    ErrorCode = 0
	CodeInvalidArg            ErrorCode = 1
	CodeInvalidConfig         ErrorCode = 2
	CodeUnsupportedSchema     ErrorCode = 3
	CodeUnsupportedGeneration ErrorCode = 4
	CodeInvalidHandle         ErrorCode = 5
	CodeWrongState            ErrorCode = 6
	CodeBindFailed            ErrorCode = 7
	CodeProtectFailed         ErrorCode = 8
	CodeHandshakeFailed       ErrorCode = 9
	CodeTimeout               ErrorCode = 10
	CodeCapabilityMissing     ErrorCode = 11
	CodeSelfTestFailed        ErrorCode = 12
	CodeBusy                  ErrorCode = 13
	CodeInternal              ErrorCode = 14
)

func (c ErrorCode) Slug() string {
	switch c {
	case CodeOK:
		return "ok"
	case CodeInvalidArg:
		return "invalid_arg"
	case CodeInvalidConfig:
		return "invalid_config"
	case CodeUnsupportedSchema:
		return "unsupported_schema"
	case CodeUnsupportedGeneration:
		return "unsupported_generation"
	case CodeInvalidHandle:
		return "invalid_handle"
	case CodeWrongState:
		return "wrong_state"
	case CodeBindFailed:
		return "bind_failed"
	case CodeProtectFailed:
		return "protect_failed"
	case CodeHandshakeFailed:
		return "handshake_failed"
	case CodeTimeout:
		return "timeout"
	case CodeCapabilityMissing:
		return "capability_missing"
	case CodeSelfTestFailed:
		return "self_test_failed"
	case CodeBusy:
		return "busy"
	default:
		return "internal_error"
	}
}

// HostError carries a stable C-ABI error code and sanitized message (never secrets).
type HostError struct {
	Code    ErrorCode
	Message string
}

func (e *HostError) Error() string {
	return fmt.Sprintf("%s: %s", e.Code.Slug(), e.Message)
}

func NewError(code ErrorCode, message string) *HostError {
	return &HostError{Code: code, Message: sanitizeMessage(message)}
}

// ErrorPayload is serialized into *out_err on failure.
type ErrorPayload struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func (e *HostError) JSON() string {
	b, err := json.Marshal(ErrorPayload{
		Code:    e.Code.Slug(),
		Message: sanitizeMessage(e.Message),
	})
	if err != nil {
		return `{"code":"internal_error","message":"failed to encode error"}`
	}
	return string(b)
}

func AsHostError(err error) *HostError {
	if err == nil {
		return nil
	}
	var he *HostError
	if errors.As(err, &he) {
		return he
	}
	return NewError(CodeInternal, err.Error())
}

func sanitizeMessage(s string) string {
	s = strings.TrimSpace(strings.ReplaceAll(strings.ReplaceAll(s, "\r", " "), "\n", " "))
	if len(s) > 320 {
		s = s[:320]
	}
	if s == "" {
		return "operation failed"
	}
	return s
}

// DescribeResponse is returned by levik_core_v1_describe.
type DescribeResponse struct {
	HostAPI                int      `json:"hostApi"`
	ModuleID               string   `json:"moduleId"`
	LevikBuild             string   `json:"levikBuild"`
	BuildMarker            string   `json:"buildMarker"`
	UpstreamVersion        string   `json:"upstreamVersion"`
	UpstreamWireProtocol   uint8    `json:"upstreamWireProtocol"`
	SupportedConfigSchemas []int    `json:"supportedConfigSchemas"`
	SupportedGenerations   []string `json:"supportedGenerations"`
	Capabilities           []string `json:"capabilities"`
	SupportedPresets       []string `json:"supportedPresets"`
	ABI                    string   `json:"abi"`
	FECKernel              string   `json:"fecKernel"`
	SelfTestSignature      string   `json:"selfTestSignature"`
}

// SelfTestParams is the optional JSON input to levik_core_v1_self_test.
type SelfTestParams struct {
	TimeoutMs int `json:"timeoutMs"`
}

// SelfTestResponse is returned by levik_core_v1_self_test.
type SelfTestResponse struct {
	OK                bool     `json:"ok"`
	ModuleID          string   `json:"moduleId"`
	LevikBuild        string   `json:"levikBuild"`
	BuildMarker       string   `json:"buildMarker"`
	SelfTestSignature string   `json:"selfTestSignature"`
	Checks            []string `json:"checks"`
	ElapsedMs         int64    `json:"elapsedMs"`
}

// ConfigJSON is the strict Host API v1 input JSON for levik_core_v1_prepare.
type ConfigJSON struct {
	Schema               int      `json:"schema"`
	SessionID            string   `json:"sessionId"`
	Generation           string   `json:"generation"`
	Host                 string   `json:"host"`
	Ports                []int    `json:"ports"`
	PSK                  string   `json:"psk"`
	PresetID             string   `json:"presetId"`
	RequiredCapabilities []string `json:"requiredCapabilities"`
	KeepaliveMs          int      `json:"keepaliveMs"`
	ConnWindowBytes      uint64   `json:"connWindowBytes"`
	LogLevel             string   `json:"logLevel"`
}

// ValidatedConfig holds validated, normalized session configuration.
// Call Wipe() during stop/cleanup to clear PSK bytes from memory.
type ValidatedConfig struct {
	Schema               int
	SessionID            string
	Generation           string
	Host                 netip.Addr
	Ports                []uint16
	PSK                  []byte
	PresetID             string
	RequiredCapabilities []string
	Keepalive            time.Duration
	ConnWindowBytes      uint64
	LogLevel             string
}

func (c *ValidatedConfig) Wipe() {
	if c == nil {
		return
	}
	WipeBytes(c.PSK)
	c.PSK = nil
}

// PrepareResponse is returned by levik_core_v1_prepare.
// Callers MUST wipe this buffer before freeing it because it carries session SOCKS5 credentials.
type PrepareResponse struct {
	SessionID     string `json:"sessionId"`
	ListenHost    string `json:"listenHost"`
	ListenPort    uint16 `json:"listenPort"`
	SocksUsername string `json:"socksUsername"`
	SocksPassword string `json:"socksPassword"`
}

// StartResponse is returned by levik_core_v1_start.
type StartResponse struct {
	Connected              bool     `json:"connected"`
	ListenHost             string   `json:"listenHost"`
	ListenPort             uint16   `json:"listenPort"`
	ActiveEndpoint         string   `json:"activeEndpoint"`
	WireProtocol           uint8    `json:"wireProtocol"`
	NegotiatedCapabilities []string `json:"negotiatedCapabilities"`
	RTTMs                  int64    `json:"rttMs"`
}

// StatsResponse is returned by levik_core_v1_stats (strictly sanitized).
type StatsResponse struct {
	TurboMetrics          *TurboMetrics `json:"turboMetrics,omitempty"`
	TurboState            string        `json:"turboState,omitempty"`
	TurboReason           string        `json:"turboReason,omitempty"`
	TurboBytesUp          uint64        `json:"turboBytesUp"`
	TurboBytesDown        uint64        `json:"turboBytesDown"`
	TurboAttempts         uint64        `json:"turboAttempts"`
	State                 string        `json:"state"`
	Connected             bool          `json:"connected"`
	UptimeMs              int64         `json:"uptimeMs"`
	RxBytes               uint64        `json:"rxBytes"`
	TxBytes               uint64        `json:"txBytes"`
	ActiveStreams         int           `json:"activeStreams"`
	ActiveUDPAssociations int           `json:"activeUdpAssociations"`
	MinRTTMs              int64         `json:"minRttMs"`
	LastRTTMs             int64         `json:"lastRttMs"`
	LossPct               float64       `json:"lossPct"`
	FECOverheadPct        int           `json:"fecOverheadPct"`
	DeliveredPackets      uint64        `json:"deliveredPackets"`
	RecoveredPackets      uint64        `json:"recoveredPackets"`
	SecuredPQ             bool          `json:"securedPq"`
	DroppedRawPackets     uint64        `json:"droppedRawPackets"`
	AuthFailures          uint64        `json:"authFailures"`
	ProtectFailures       uint64        `json:"protectFailures"`
	LastErrorCode         string        `json:"lastErrorCode"`
}

var sessionIDRe = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,64}$`)

// ResolvedABI returns the Android ABI string (or host arch for local builds).
func ResolvedABI() string {
	if TargetABI != "" {
		return TargetABI
	}
	switch runtime.GOARCH {
	case "arm64":
		if runtime.GOOS == "android" {
			return "arm64-v8a"
		}
		return "arm64"
	case "arm":
		if runtime.GOOS == "android" {
			return "armeabi-v7a"
		}
		return "arm"
	case "amd64":
		if runtime.GOOS == "android" {
			return "x86_64"
		}
		return "amd64"
	default:
		return runtime.GOARCH
	}
}

// FECKernel extracts the active FEC kernel name reported by tsubasa-main/version.
func FECKernel() string {
	s := version.String("tsubasa")
	const marker = "; fec "
	idx := strings.LastIndex(s, marker)
	if idx < 0 {
		return "unknown"
	}
	rest := s[idx+len(marker):]
	rest = strings.TrimSuffix(rest, ")")
	if rest == "" {
		return "unknown"
	}
	return rest
}

// SelfTestSignature computes a deterministic build-identifying signature.
func SelfTestSignature() string {
	h := sha256.New()
	_, _ = io.WriteString(h, "levik-tsubasa-v1|")
	_, _ = io.WriteString(h, LevikBuild)
	_, _ = io.WriteString(h, "|")
	_, _ = io.WriteString(h, BuildMarker)
	_, _ = io.WriteString(h, "|")
	_, _ = io.WriteString(h, UpstreamVersion)
	_, _ = io.WriteString(h, "|")
	_, _ = io.WriteString(h, ResolvedABI())
	_, _ = io.WriteString(h, "|")
	_, _ = io.WriteString(h, SourcePinDigest)
	return hex.EncodeToString(h.Sum(nil))
}

// BuildDescribe constructs the pure metadata descriptor for this module build.
func BuildDescribe() DescribeResponse {
	return DescribeResponse{
		HostAPI:                HostAPIVersion,
		ModuleID:               ModuleID,
		LevikBuild:             LevikBuild,
		BuildMarker:            BuildMarker,
		UpstreamVersion:        UpstreamVersion,
		UpstreamWireProtocol:   crypto.Version,
		SupportedConfigSchemas: []int{ConfigSchemaV1},
		SupportedGenerations:   []string{GenerationGen2},
		Capabilities: []string{
			"streams",
			"datagrams",
			"pq",
			"udp_external",
			"socks5_auth",
			"protect_fd",
			"network_changed",
			"wake",
		},
		SupportedPresets:  SupportedPresetIDs(),
		ABI:               ResolvedABI(),
		FECKernel:         FECKernel(),
		SelfTestSignature: SelfTestSignature(),
	}
}

// ParseSelfTestParams parses optional self-test parameters and clamps timeout.
func ParseSelfTestParams(raw []byte) (time.Duration, error) {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		return time.Duration(DefaultSelfTestMs) * time.Millisecond, nil
	}
	if len(trimmed) > 1024 {
		return 0, NewError(CodeInvalidArg, "self_test params exceed maximum size")
	}
	var p SelfTestParams
	if err := decodeStrictJSON(trimmed, &p); err != nil {
		return 0, NewError(CodeInvalidArg, "invalid self_test params")
	}
	return ClampTimeout(p.TimeoutMs, DefaultSelfTestMs, MinSelfTestMs, MaxSelfTestMs), nil
}

// ParseConfig strictly validates a Host API v1 prepare() config JSON payload.
func ParseConfig(raw []byte) (*ValidatedConfig, error) {
	if len(raw) == 0 {
		return nil, NewError(CodeInvalidConfig, "config is empty")
	}
	if len(raw) > MaxConfigBytes {
		return nil, NewError(CodeInvalidConfig, "config exceeds maximum allowed size")
	}
	var in ConfigJSON
	if err := decodeStrictJSON(raw, &in); err != nil {
		return nil, NewError(CodeInvalidConfig, "malformed config JSON or unknown field")
	}
	if in.Schema != ConfigSchemaV1 {
		return nil, NewError(CodeUnsupportedSchema, fmt.Sprintf("unsupported config schema %d", in.Schema))
	}
	if !sessionIDRe.MatchString(in.SessionID) {
		return nil, NewError(CodeInvalidConfig, "invalid sessionId")
	}
	if in.Generation != GenerationGen2 {
		return nil, NewError(CodeUnsupportedGeneration, fmt.Sprintf("unsupported generation %q", in.Generation))
	}
	addr, err := parseLiteralHost(in.Host)
	if err != nil {
		return nil, err
	}
	ports, err := parsePorts(in.Ports)
	if err != nil {
		return nil, err
	}
	psk, err := parsePSK(in.PSK)
	if err != nil {
		return nil, err
	}
	presetID := in.PresetID
	if presetID == "" {
		presetID = DefaultPresetID
	}
	if !IsValidPreset(presetID) {
		WipeBytes(psk)
		return nil, NewError(CodeInvalidConfig, fmt.Sprintf("unsupported presetId %q", presetID))
	}
	reqCaps, err := parseRequiredCapabilities(in.RequiredCapabilities)
	if err != nil {
		WipeBytes(psk)
		return nil, err
	}
	keepaliveMs := in.KeepaliveMs
	if keepaliveMs == 0 {
		keepaliveMs = DefaultKeepalive
	}
	if keepaliveMs < MinKeepaliveMs || keepaliveMs > MaxKeepaliveMs {
		WipeBytes(psk)
		return nil, NewError(CodeInvalidConfig, "keepaliveMs out of allowed range")
	}
	connWin := in.ConnWindowBytes
	if connWin == 0 {
		connWin = DefaultConnWin
	}
	if connWin < MinConnWinBytes || connWin > MaxConnWinBytes {
		WipeBytes(psk)
		return nil, NewError(CodeInvalidConfig, "connWindowBytes out of allowed range")
	}
	logLevel := strings.ToLower(strings.TrimSpace(in.LogLevel))
	if logLevel == "" {
		logLevel = "warn"
	}
	switch logLevel {
	case "off", "error", "warn", "info":
	default:
		WipeBytes(psk)
		return nil, NewError(CodeInvalidConfig, "invalid logLevel")
	}

	return &ValidatedConfig{
		Schema:               in.Schema,
		SessionID:            in.SessionID,
		Generation:           in.Generation,
		Host:                 addr,
		Ports:                ports,
		PSK:                  psk,
		PresetID:             presetID,
		RequiredCapabilities: reqCaps,
		Keepalive:            time.Duration(keepaliveMs) * time.Millisecond,
		ConnWindowBytes:      connWin,
		LogLevel:             logLevel,
	}, nil
}

// TransitConfig builds the dedicated datagram-only leg from an already
// authenticated and allowlisted endpoint. The anchor PSK is never reused.
func TransitConfig(endpoint netip.AddrPort, encoded string) (*ValidatedConfig, error) {
	if !endpoint.IsValid() || endpoint.Port() < 1024 {
		return nil, NewError(CodeInvalidConfig, "invalid transit endpoint")
	}
	key, err := parsePSK(encoded)
	if err != nil {
		return nil, err
	}
	return &ValidatedConfig{Schema: 1, Generation: GenerationGen2, Host: endpoint.Addr(), Ports: []uint16{endpoint.Port()}, PSK: key, PresetID: PresetBalancedV1, Keepalive: 25 * time.Second, ConnWindowBytes: 8 << 20}, nil
}

func parseLiteralHost(raw string) (netip.Addr, error) {
	if raw == "" || strings.Contains(raw, "%") {
		return netip.Addr{}, NewError(CodeInvalidConfig, "host must be a literal IPv4 or IPv6 address without zone")
	}
	addr, err := netip.ParseAddr(raw)
	if err != nil {
		return netip.Addr{}, NewError(CodeInvalidConfig, "host must be a literal IPv4 or IPv6 address")
	}
	addr = addr.Unmap()
	if addr.IsUnspecified() || addr.IsMulticast() || addr.IsLinkLocalMulticast() || addr.IsInterfaceLocalMulticast() {
		return netip.Addr{}, NewError(CodeInvalidConfig, "host IP address is not routable")
	}
	return addr, nil
}

func parsePorts(raw []int) ([]uint16, error) {
	if len(raw) == 0 || len(raw) > MaxPorts {
		return nil, NewError(CodeInvalidConfig, "ports must contain 1..8 entries")
	}
	out := make([]uint16, 0, len(raw))
	seen := make(map[uint16]struct{}, len(raw))
	for _, p := range raw {
		if p < 1 || p > 65535 {
			return nil, NewError(CodeInvalidConfig, "port out of range 1..65535")
		}
		u := uint16(p)
		if _, dup := seen[u]; dup {
			return nil, NewError(CodeInvalidConfig, "duplicate port in ports")
		}
		seen[u] = struct{}{}
		out = append(out, u)
	}
	return out, nil
}

func parsePSK(encoded string) ([]byte, error) {
	// 32 bytes in unpadded base64url is always 43 characters.
	if len(encoded) != 43 {
		return nil, NewError(CodeInvalidConfig, "psk must be a 43-char unpadded base64url 32-byte key")
	}
	decoded, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil || len(decoded) != crypto.PSKSize {
		WipeBytes(decoded)
		return nil, NewError(CodeInvalidConfig, "invalid base64url psk")
	}
	// Reject non-canonical trailing bits and all-zero keys.
	if base64.RawURLEncoding.EncodeToString(decoded) != encoded {
		WipeBytes(decoded)
		return nil, NewError(CodeInvalidConfig, "non-canonical base64url psk")
	}
	var allZero byte
	for _, b := range decoded {
		allZero |= b
	}
	if allZero == 0 {
		WipeBytes(decoded)
		return nil, NewError(CodeInvalidConfig, "psk must not be all zeros")
	}
	return decoded, nil
}

func parseRequiredCapabilities(raw []string) ([]string, error) {
	if len(raw) == 0 || len(raw) > MaxCapabilities {
		return nil, NewError(CodeInvalidConfig, "requiredCapabilities must contain 1..8 entries")
	}
	out := make([]string, 0, len(raw))
	seen := make(map[string]struct{}, len(raw))
	for _, capName := range raw {
		switch capName {
		case "streams", "datagrams", "pq":
		default:
			return nil, NewError(CodeInvalidConfig, fmt.Sprintf("unsupported capability %q", capName))
		}
		if _, dup := seen[capName]; dup {
			return nil, NewError(CodeInvalidConfig, "duplicate capability in requiredCapabilities")
		}
		seen[capName] = struct{}{}
		out = append(out, capName)
	}
	if !slices.Contains(out, "streams") || !slices.Contains(out, "datagrams") {
		return nil, NewError(CodeInvalidConfig, "requiredCapabilities must include streams and datagrams")
	}
	return out, nil
}

func decodeStrictJSON(raw []byte, dst any) error {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return err
	}
	// Reject trailing tokens after the single top-level JSON object.
	var extra any
	if err := dec.Decode(&extra); err != io.EOF {
		return errors.New("unexpected trailing JSON data")
	}
	return nil
}

// ClampTimeout normalizes caller-supplied millisecond timeouts into safe bounds.
func ClampTimeout(ms, defMs, minMs, maxMs int) time.Duration {
	if ms <= 0 {
		ms = defMs
	}
	if ms < minMs {
		ms = minMs
	}
	if ms > maxMs {
		ms = maxMs
	}
	return time.Duration(ms) * time.Millisecond
}

// WipeBytes overwrites a byte slice with zeros.
func WipeBytes(b []byte) {
	for i := range b {
		b[i] = 0
	}
	runtime.KeepAlive(b)
}
