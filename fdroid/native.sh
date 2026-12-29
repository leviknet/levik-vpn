#!/usr/bin/env bash
# Run after the F-Droid source scan. Never use app/libs or the other channels' native outputs.
set -euo pipefail
cd "$(dirname "$0")/project"
: "${ANDROID_HOME:?Set ANDROID_HOME}"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}"
: "${GO_BIN:?Absolute path to Go 1.26.9}"
: "${GO_1268:?Absolute path to Go 1.26.8}"
export GOTOOLCHAIN=local
export GOBIN="$PWD/build/bin" PATH="$PWD/build/bin:${GO_BIN%/*}:$PATH"
[[ "$(go env GOVERSION)" == go1.26.9 && "$("$GO_1268" env GOVERSION)" == go1.26.8 ]]
mkdir -p build/bin build/xray
(
    cd build/xray
    # XTLS/libXray v26.7.28, commit 80263da83e96b2972455b0a94b13ee1a10e51391.
    # Binding "." embeds an absolute replace path in Go build info despite -trimpath.
    # Bind the same source as a versioned module and keep its upstream tool pins.
    module=github.com/xtls/libxray
    version=v1.260728.0
    source_dir="$(go mod download -json "$module@$version" | python3 -c '
import json, sys
data = json.load(sys.stdin)
if data["Sum"] != "h1:V40n3apY/S3+GhD0er+TGIUS7tSXyPAVoqfJAY8brDo=" or \
   data["GoModSum"] != "h1:nYXEbNmTRKTfi6KneSrDujLqntAusY+Qe24TyN4mI/E=":
    sys.exit("Unexpected libXray module digest")
print(data["Dir"])')"
    cat "$source_dir/go.mod" > go.mod
    cat "$source_dir/go.sum" > go.sum
    go mod edit -module=leviknet.org/fdroid/bind -require="$module@$version"
    go mod download "$module"
    go install -mod=readonly golang.org/x/mobile/cmd/gobind golang.org/x/mobile/cmd/gomobile
    gomobile bind -target=android/arm64,android/arm,android/amd64 -androidapi 26 -trimpath \
        '-ldflags=-s -w -buildid= -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384' \
        -o libXray.aar "$module"
    go mod verify
)
bash relay/scripts/build-android-client.sh
bash native/trusttunnel/build-android-helper.sh
for helper in yandex tuic game; do
    GO_BIN="$GO_1268" bash "native/$helper/scripts/build-android-helper.sh"
done
