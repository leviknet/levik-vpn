# New app: Levik VPN

Levik VPN is the Android client for the Levik VPN service. It lets people
choose a server manually or by latency, use separate regular and mobile
server lists, select apps for split tunneling and pause the VPN temporarily.
It also supports Android TV. The client combines mobile-specific connection
modes with automatic recovery and per-app routing.

[Home](../fastlane/metadata/android/en-US/images/phoneScreenshots/1.png) ·
[Servers](../fastlane/metadata/android/en-US/images/phoneScreenshots/2.png) ·
[Statistics](../fastlane/metadata/android/en-US/images/phoneScreenshots/3.png) ·
[Traffic history](../fastlane/metadata/android/en-US/images/phoneScreenshots/4.png)

These screenshots show the native UI with sample data. The source includes
English and Russian Fastlane listings.

## Service and privacy

The Android client is licensed under AGPL-3.0-only. The service requires
Levik infrastructure, hence NonFreeNet and TetheredNet. Regular trial access
works without registration. The mobile trial uses Telegram confirmation.
Continued access requires a paid subscription.

Device registration sends device and app details and a key-derived identifier.
The Android VPN service handles tunneling. Package visibility supports per-app
routing. Optional diagnostics and regional reporting are disabled by default.
See the [privacy policy](https://leviknet.org/legal/privacy).

## Packaging

The fdroid flavor excludes Play Integrity, Google Play in-app updates and
the Direct APK updater. The native components are built from source for
arm64-v8a, armeabi-v7a and x86_64. The universal package preserves the Android
version code sequence for channel compatibility. Updates are limited to
dedicated fdroid-v tags. Reports can be filed on the
[issue tracker](https://github.com/leviknet/levik-vpn/issues).

## Inclusion and maintenance

This is an upstream submission. The current public repository was created on
17 November 2026. Please consider the existing-user exception to the six-month
criterion. The [Android releases](https://github.com/leviknet/levik-vpn/releases)
and [download counters](https://api.github.com/repos/leviknet/levik-vpn/releases)
show use across multiple versions. Download counts do not measure unique users.

The proposed build uses F-Droid signing. The Direct APK contains a separate
updater and cannot be used as the signed reference for this flavor. Switching
from a differently signed package with the same application ID requires a
fresh install. A single APK covers all supported architectures, so the version
code reported to the VPN service matches the upstream Android release.

The recipe omits the desktop packages and a remote connectivity test payload
from the packaging checkout. The payload is never bundled in the client.
libXray is compiled from its pinned Go module with gomobile. The additional
native helpers use versioned sources with checksum verification. There are no
scanner exemptions.

/label ~"New App"
