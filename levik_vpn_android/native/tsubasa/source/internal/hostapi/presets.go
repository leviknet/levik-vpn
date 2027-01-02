package hostapi

import (
	"slices"
	"time"

	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"
)

const (
	PresetBalancedV1    = "balanced-v1"
	PresetLossyV1       = "lossy-v1"
	PresetLowOverheadV1 = "low-overhead-v1"
	PresetQuicLookV1    = "quic-look-v1"

	DefaultPresetID = PresetBalancedV1
)

// PresetSpec describes a restricted, pre-validated Tsubasa wire/FEC preset.
type PresetSpec struct {
	ID         string
	Obfs       bool
	Look       string
	Rests      bool
	MaxWire    int
	Window     sizing.Window
	FEC        relay.FECConfig
	FECEnabled bool
}

var presetOrder = []string{
	PresetBalancedV1,
	PresetLossyV1,
	PresetLowOverheadV1,
	PresetQuicLookV1,
}

var presets = map[string]PresetSpec{
	PresetBalancedV1: {
		ID:      PresetBalancedV1,
		Obfs:    true,
		Look:    "",
		Rests:   false,
		MaxWire: 1452,
		Window:  sizing.Window{Lo: 312, Hi: 532},
		FEC: relay.FECConfig{
			Enabled:        true,
			MaxGen:         16,
			FlushInterval:  25 * time.Millisecond,
			MinRedundancy:  0,
			MaxRedundancy:  8,
			AdaptInterval:  2 * time.Second,
			ResidualTarget: 1e-3,
			HARQ:           true,
		},
		FECEnabled: true,
	},
	PresetLossyV1: {
		ID:      PresetLossyV1,
		Obfs:    true,
		Look:    "",
		Rests:   false,
		MaxWire: 1400,
		Window:  sizing.Window{Lo: 312, Hi: 532},
		FEC: relay.FECConfig{
			Enabled:        true,
			MaxGen:         16,
			FlushInterval:  25 * time.Millisecond,
			MinRedundancy:  2,
			MaxRedundancy:  12,
			AdaptInterval:  1 * time.Second,
			ResidualTarget: 1e-3,
			HARQ:           true,
		},
		FECEnabled: true,
	},
	PresetLowOverheadV1: {
		ID:      PresetLowOverheadV1,
		Obfs:    true,
		Look:    "",
		Rests:   false,
		MaxWire: 1452,
		Window:  sizing.Window{Lo: 312, Hi: 532},
		FEC: relay.FECConfig{
			Enabled: false,
		},
		FECEnabled: false,
	},
	PresetQuicLookV1: {
		ID:      PresetQuicLookV1,
		Obfs:    false,
		Look:    "quic",
		Rests:   true,
		MaxWire: 1452,
		Window:  sizing.Window{Lo: 312, Hi: 532},
		FEC: relay.FECConfig{
			Enabled:        true,
			MaxGen:         16,
			FlushInterval:  25 * time.Millisecond,
			MinRedundancy:  0,
			MaxRedundancy:  8,
			AdaptInterval:  2 * time.Second,
			ResidualTarget: 1e-3,
			HARQ:           true,
		},
		FECEnabled: true,
	},
}

// SupportedPresetIDs returns the canonical allowlist of preset identifiers.
func SupportedPresetIDs() []string {
	return slices.Clone(presetOrder)
}

// IsValidPreset reports whether id is in the restricted preset allowlist.
func IsValidPreset(id string) bool {
	_, ok := presets[id]
	return ok
}

// LookupPreset returns the PresetSpec for id if valid.
func LookupPreset(id string) (PresetSpec, bool) {
	spec, ok := presets[id]
	return spec, ok
}

// BuildRelayConfig constructs a validated, restricted relay.Config for the client.
// External transport is strictly UDP; explicit Ports are always pinned; Knock and
// arbitrary IP-packet routing remain disabled.
func BuildRelayConfig(cfg *ValidatedConfig) (relay.Config, PresetSpec, error) {
	spec, ok := presets[cfg.PresetID]
	if !ok {
		return relay.Config{}, PresetSpec{}, NewError(CodeInvalidConfig, "unsupported presetId")
	}
	rc := relay.Config{
		PSK:            slices.Clone(cfg.PSK),
		Win:            spec.Window,
		MaxWire:        spec.MaxWire,
		Policy:         sizing.Auto,
		Calibrate:      true,
		FEC:            spec.FEC,
		Obfs:           spec.Obfs,
		ObfsPrefix:     "",
		Look:           spec.Look,
		Ports:          slices.Clone(cfg.Ports),
		Transport:      "udp",
		Reorder:        true,
		Paths:          1,
		Rests:          spec.Rests,
		Knock:          false,
		ConnWindow:     cfg.ConnWindowBytes,
		ClientToClient: false,
	}
	// Android physical network changes already call NetworkChanged() -> Take(),
	// restarting calibration on the new network. Avoid 5-minute background probes.
	rc.Calib.Interval = 30 * time.Minute
	if err := rc.Validate(); err != nil {
		WipeBytes(rc.PSK)
		return relay.Config{}, PresetSpec{}, NewError(CodeInvalidConfig, "relay preset validation failed: "+err.Error())
	}
	return rc, spec, nil
}
