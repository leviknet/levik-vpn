#!/usr/bin/env bash
# Called after the appropriate helper has verified and prepared its locked Go sources.
set -euo pipefail
module="$1" source_dir="$2" go_bin="$3" tools="$4" upstream="$5"
here="$(cd "$(dirname "$0")" && pwd)"
target="$here/../$module/build/module"
case "$module" in
  tuic) generations="tuic-v5"; tags="" ;;
  trusttunnel) generations="tt-h2,tt-h3"; tags="with_quic,with_trusttunnel,with_utls" ;;
  *) exit 2 ;;
esac
build="${LEVIK_SOCKS_MODULE_BUILD:-$upstream.1}"
[[ "$build" =~ ^[a-zA-Z0-9._+-]{1,32}$ ]]
cd "$source_dir"
cmd="cmd/levik-core-$module"
mkdir -p "$cmd"
cp "cmd/levik-$module/main.go" "$here/bridge.go" "$here/$module.go" "$cmd/"
build_abi() {
  local abi="$1" goarch="$2" compiler="$3" goarm="${4:-}"
  local file="$target/jniLibs/$abi/liblevik_core_$module.so"
  mkdir -p "$(dirname "$file")"
  env GOOS=android GOARCH="$goarch" GOARM="$goarm" CGO_ENABLED=1 CC="$tools/$compiler" GOTOOLCHAIN=local \
    "$go_bin" build -mod=readonly -buildvcs=false -buildmode=c-shared -trimpath -tags "$tags" \
      -ldflags "-s -w -buildid= -X main.moduleID=$module -X main.androidABI=$abi -X main.moduleBuild=$build -X main.upstream=$upstream -X main.generations=$generations -extldflags=-Wl,-z,max-page-size=16384" \
      -o "$file" "./$cmd"
  "$tools/llvm-readelf" -lW "$file" | awk '/ LOAD / { if ($NF!="0x4000" && $NF!="0x10000") exit 1; n++ } END { if (!n) exit 1 }'
  test "$("$tools/llvm-nm" -D --defined-only "$file" | grep -c ' T levik_core_v1_')" = 10
  echo "Verified $module $abi"
}
build_abi arm64-v8a arm64 aarch64-linux-android26-clang
build_abi armeabi-v7a arm armv7a-linux-androideabi26-clang 7
build_abi x86_64 amd64 x86_64-linux-android26-clang
python3 - "$target" "$module" "$build" "$upstream" "$generations" <<'PY'
from pathlib import Path
import hashlib, json, sys
root, module, build, upstream, generations = sys.argv[1:]
artifacts = []
for abi in ("arm64-v8a","armeabi-v7a","x86_64"):
    data = (Path(root)/"jniLibs"/abi/f"liblevik_core_{module}.so").read_bytes()
    artifacts.append(dict(abi=abi,sha256=hashlib.sha256(data).hexdigest(),sizeBytes=len(data)))
info = dict(moduleId=module,hostApi=1,levikBuild=build,upstreamVersion=upstream,
            generation=generations.split(",")[0],generations=generations.split(","),
            requiredCapabilities=["streams","datagrams"],artifacts=artifacts)
(Path(root)/"metadata.json").write_text(json.dumps(info,indent=2)+"\n")
PY
