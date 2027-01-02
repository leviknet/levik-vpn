package hostapi

// TurboMetrics counts outer UDP payloads (including protocol overhead), not
// IP headers or billable carrier units. Rates refer to application data only.
type TurboMetrics struct {
	DirectUp          uint64 `json:"directUp"`
	DirectDown        uint64 `json:"directDown"`
	TransitUp         uint64 `json:"transitUp"`
	TransitDown       uint64 `json:"transitDown"`
	WifiUp            uint64 `json:"wifiUp"`
	WifiDown          uint64 `json:"wifiDown"`
	MobileUp          uint64 `json:"mobileUp"`
	MobileDown        uint64 `json:"mobileDown"`
	OtherUp           uint64 `json:"otherUp"`
	OtherDown         uint64 `json:"otherDown"`
	MobileTransitUp   uint64 `json:"mobileTransitUp"`
	MobileTransitDown uint64 `json:"mobileTransitDown"`
	Comparisons       uint64 `json:"comparisons"`
	BeforeBps         uint64 `json:"beforeBps,omitempty"`
	AfterBps          uint64 `json:"afterBps,omitempty"`
	PathFailures      uint64 `json:"pathFailures"`
	PathError         string `json:"pathError,omitempty"`
}
