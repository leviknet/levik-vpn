# Native Transport Modules for Android Direct

This directory holds the native transport helpers and dynamically loadable core
modules for the Android Direct distribution (`levik_vpn_android`).

## Host API v1 Dynamic Core Modules

- **`tsubasa/`**: First Host API v1 dynamically loadable transport module
  (`liblevik_core_tsubasa.so`, `-buildmode=c-shared`, 16 KiB ELF `PT_LOAD`
  alignment, `arm64-v8a`, `armeabi-v7a`, `x86_64`). See
  [tsubasa/README.md](tsubasa/README.md) and the canonical C contract in
  [tsubasa/include/levik_core_v1.h](tsubasa/include/levik_core_v1.h).
- TUIC v5 and TrustTunnel H2/H3 share the bridge in `socks-core/`. The optional modules use
  the same authenticated SOCKS configuration, protected socket channel and pinned Go sources
  as the bundled helpers. Independent probes continue to use separate processes. The Direct
  flags `tuic_core_module` and `trusttunnel_core_module` default to off. Module checks also
  need `tsubasa_core_updates`, trusted keys and the user's download preference.

Run these commands from this directory to build the two optional modules locally.

```sh
bash tuic/scripts/build-android-helper.sh --module
bash trusttunnel/build-android-helper.sh --module
```

The results in each `build/module` directory are independent of `build/android`.
No modules are published. Use a unique `LEVIK_SOCKS_MODULE_BUILD` per build.
`SignedCoreChannelInstrumentedTest` accepts disposable debug fixtures only, from
`files/local-channel` in the test app's private storage.

## Existing Sidecar Helpers

- `tuic/`: TUIC v5 loopback SOCKS5 sidecar (`libleviktuic.so`, PIE).
- `trusttunnel/`: TrustTunnel H2/H3 loopback SOCKS5 sidecar (`libleviktrusttunnel.so`, PIE).
- `dnstt/`, `game/`, `yandex/`: Transport-specific Direct helpers.
