# Tsubasa Native Core Module for Android Direct (Host API v1)

This directory contains the thin Go/C-shared transport core wrapper for Tsubasa on
Android Direct (`levik_vpn_android`). It integrates into `LevikVpnService` + Xray via
an isolated `CoreHostService` process and an authenticated loopback SOCKS5 bridge.

## Architecture & Security Invariants

- **Shared Library (`-buildmode=c-shared`), NOT PIE executable**: Built as
  `liblevik_core_tsubasa.so` for `arm64-v8a`, `armeabi-v7a`, and `x86_64` with
  16 KiB ELF `PT_LOAD` page alignment (`-Wl,-z,max-page-size=16384`). Never calls
  `os.Exit`. Loaded dynamically from a verified, read-only (`0444`) internal path via
  `dlopen(RTLD_NOW | RTLD_LOCAL)` inside the isolated `CoreHostService` process.
- **Host API v1 C-ABI ([levik_core_v1.h](include/levik_core_v1.h))**: Exports 11 stable C
  symbols (`levik_core_v1_{abi_version,describe,self_test,prepare,start,stats,network_changed,wake,stop,free_string}`).
  TUIC and TrustTunnel also implement this ABI through the optional adapters in
  [socks-core](../socks-core). The bundled helpers remain available as fallback.
- **Authenticated Loopback SOCKS5 (`internal/socks5`)**: Binds strictly to `127.0.0.1:0`
  (OS-assigned port) and enforces constant-time RFC 1929 username/password authentication
  **even on loopback** (explicitly rejecting RFC 1928 method `0x00` / No Auth). Supports
  TCP `CONNECT` and `UDP ASSOCIATE` bound strictly to the authenticated TCP control
  connection with clean resource teardown. Zero credentials are ever written to disk,
  CLI args, or logs; secrets are zeroized on `stop()`.
- **Fail-Closed Outbound Socket Protection (`internal/core/protect.go`)**: Every outbound
  UDP socket passes through `relay.Config.Control` -> host `protect_cb(fd, ctx)` BEFORE
  `connect()`. If the callback fails or returns `0`, socket creation aborts immediately
  and no datagram can leak onto the default network. `prepare()` requires a literal IPv4
  or IPv6 `host` (the Android host resolves hostnames via the bound physical `Network`
  before calling `prepare()`, avoiding unprotected Android cgo DNS lookups).
- **Streams + Datagrams Only, Pinned Ports & Restricted Presets**: Uses
  `relay.NewPacketClient` with a `streamsOnlyPacketIO` (no Yamabiko AAR, no second VPN,
  no routing engine, no self-update, no arbitrary IP-packet fallback). External transport
  is strictly `"udp"` on explicitly assigned `Config.Ports`. `start()` verifies
  `StreamsAvailable()` and `DatagramsAvailable()` (and `Secured` when `"pq"` is required)
  before reporting success. Only four restricted presets are permitted:
  `balanced-v1` (default), `lossy-v1`, `low-overhead-v1`, and `quic-look-v1`.

## Pinned Upstream Source & Toolchain

- Pinned Go module `github.com/AFK-in-RL/tsubasa@v1.314.72` (`314.72`, wire protocol `v2`, generation `gen2`),
  integrity-locked by [UPSTREAM_PIN.json](UPSTREAM_PIN.json).
- Go toolchain: `1.27.5` (`TSUBASA_GO_BIN` / `GO_BIN`).
- Android NDK: `29.0.14206865` (`ANDROID_NDK_HOME` or `levik_vpn_android/local.properties`).

## Turbo accounting and recovery

The native build and Experiment B use `scripts/measured-source.sh` after
checking the source pin. A private temporary copy of the relay counts
connected UDP reads, writes and batches per socket. Its route selection
keeps the successful primary socket while reserving a second path for
the declared loopback bridge. A new dial plan excludes stale alternates.
The Go module cache stays unchanged. The SBOM checks the local replacement
against a digest of the upstream pin and the overlay recipe. A plain build
inside `source/` skips instrumentation and omits the optional metrics.

The JNI bridge prefers `levik_core_v1_prepare_classified`, then falls back
to `levik_core_v1_prepare_with_paths` and ordinary prepare. Hosts that
cannot classify the bound network count its traffic as unknown. Every
retry still requires successful protection. Failed transitions retain the
current session, retry transient errors once after 750 ms and abandon
outdated attempts on a network change. An idle B waits for renewed demand
without a fixed cooldown.

## Commands

Verify upstream pin & run all Go unit, `-race`, C `dlopen` ABI, and Experiment B tests:

```bash
./scripts/run-experiment-b.sh
```

Build Direct Android `jniLibs` (`arm64-v8a`, `armeabi-v7a`, `x86_64`) with 16 KiB ELF
alignment & exported symbol checks:

```bash
./scripts/build-android-core.sh
```

Build Experiment A dual distinct modules (`Build A` and `Build B`) with distinct
`levikBuild`, `buildMarker`, `selfTestSignature`, and SHA-256 digests:

```bash
./scripts/build-experiment-a.sh
```

> Note: No OTA channels, production servers, or release signing keys are touched by these
> scripts. Keep secrets, contracts, and node inventories out of this public repository.
