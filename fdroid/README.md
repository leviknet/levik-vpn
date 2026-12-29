# Levik VPN for F-Droid

This build keeps the application ID `com.leviknet.vpn` and the Android version
from the selected source commit. The only Gradle flavor in the staged project
is `fdroid`. Neither the source project nor its distribution workflows need
an F-Droid flag, credentials or signing changes.

## Local build

Use a fresh checkout for each source revision. Install JDK 17, Android SDK 36,
build-tools 35.0.0, NDK 29.0.14206865, Python 3, Bash, curl, tar, shasum and
Go 1.26.9 and 1.26.8. Set `ANDROID_HOME`, `ANDROID_NDK_HOME`, `JAVA_HOME`,
`GO_BIN` (absolute path to Go 1.26.9) and `GO_1268` (Go 1.26.8). From the root:

```sh
python3 fdroid/prepare.py
bash fdroid/native.sh
./levik_vpn_android/gradlew -p fdroid/project --max-workers=3 \
    :app:assembleFdroidRelease :app:testFdroidDebugUnitTest :app:lintFdroidDebug
PATH="$ANDROID_HOME/build-tools/35.0.0:$PATH" python3 fdroid/verify.py
```

The unsigned output is
`fdroid/project/app/build/outputs/apk/fdroid/release/app-fdroid-release-unsigned.apk`.
The wrapper selects Gradle 8.13. Only the staged project is configured.
`prepare.py` stops if a previous project exists. Use a fresh checkout to pick up
changes. To refresh just the distribution lock after reviewing a dependency
change, run `./levik_vpn_android/gradlew -p fdroid/project :app:resolveAndLockAll --write-locks`
in the staged project from the repository root. Review the diff before committing it.

## What is packaged

* The staging script copies shared sources, native build scripts, resources,
  Gradle verification metadata and the distribution-specific lock. It reuses
  the Direct tunnel adapters and purchase UI, the disabled update manager and
  the disclosure dialogs. It excludes both update mechanisms, Play libraries,
  the APK installation permission and the APK provider.
* Optional connection reporting, regional measurements, anonymous diagnostics
  and presence sharing start off with separate preference keys. Enabling
  reporting requires consent. The client still registers devices with the
  service and contacts Levik for accounts, configuration and VPN access.
* libXray v26.7.28 is built from Go module v1.260728.0 at the same revision.
  The source module pins the Xray core and mobile bindings. The other five
  helpers use the existing source scripts and checked inputs. See
  [component notices](../levik_vpn_android/THIRD_PARTY_NOTICES.md).
* The build supports arm64-v8a, armeabi-v7a and x86_64. All six components
  are required on each ABI. The universal APK keeps the original versionCode
  sequence across channels. Changing to per-ABI version codes needs a plan
  for upgrades in both directions.

## Preparing an upstream submission

1. Select the reviewed release commit with the right version and an increasing
   Android versionCode. Update the two Fastlane changelogs for that code.
   Check the [inclusion policy](https://f-droid.org/en/docs/Inclusion_Policy/)
   and prepare aggregate evidence of users if requesting an exception to the
   six-month public development criterion.
2. Run `python3 fdroid/submission.py` after committing the changes. It renders
   `fdroid/build/submission/metadata/com.leviknet.vpn.yml` from HEAD without
   creating tags, uploading files or changing the checkout. Regenerate it if
   the commit changes. The proposed tag convention is `fdroid-vX.Y.Z`.
   Only these tags enable F-Droid update checks.
3. Before the first submission, decide which key signs updates. The default
   draft uses F-Droid signing. A different signing certificate prevents in-place
   upgrades from Direct. For developer signing, use a separately signed F-Droid
   APK built from that exact revision. Set `Binaries` to its stable HTTPS URL
   pattern and pin the public certificate SHA-256 via `AllowedAPKSigningKeys`.
   Verify the result on Linux using the [reproducible build procedure](https://f-droid.org/en/docs/Reproducible_Builds/).
   Never provide private keys to the build service or use a Direct APK for this comparison.
4. Only after publication is authorized and the commit and matching tag are public,
   copy the single YAML file to a fork of [fdroiddata](https://gitlab.com/fdroid/fdroiddata).
   Run the checks below there with the Linux build environment, then use the
   [merge request draft](merge-request.md). Confirm the pipeline results and
   the signing choice before merge.

```sh
fdroid lint com.leviknet.vpn
fdroid rewritemeta --list com.leviknet.vpn
fdroid scanner -e com.leviknet.vpn
fdroid build --test --stop --scan-binary com.leviknet.vpn
```

The recipe stages sources during init, before the scanner runs. The packaging
checkout excludes desktop packages and a remote connectivity probe fixture. The probe is data served to clients and is not
linked or packaged. Native compilation runs after source scanning.
