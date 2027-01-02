#!/usr/bin/env bash
# Reproducibly builds liblevik_core_tsubasa.so (Host API v1 c-shared library) for
# Android Direct ABIs (arm64-v8a, armeabi-v7a, x86_64) with 16 KiB ELF page alignment
# and strict exported symbol verification.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
tsubasa_native_dir="$(cd "${script_dir}/.." && pwd)"
android_dir="$(cd "${tsubasa_native_dir}/../.." && pwd)"
source_dir="${tsubasa_native_dir}/source"
pin_file="${tsubasa_native_dir}/UPSTREAM_PIN.json"

output_dir="${OUTPUT_DIR:-${tsubasa_native_dir}/build/android/jniLibs}"
levik_build="${LEVIK_BUILD:-direct-314.72-4}"
build_marker="${BUILD_MARKER:-builtin}"
routes="${TSUBASA_TURBO_ROUTES:-}"
# Pin public A=B address:port pairs in the signed binary. Empty is opt-out.
if [[ "${TSUBASA_REQUIRE_TURBO:-0}" == 1 && -z "$routes" ]]; then
  echo "Missing required Tsubasa Turbo routes" >&2
  exit 1
fi
if [[ -n "$routes" ]]; then
  python3 - "$routes" <<'PY'
import ipaddress,sys
items=sys.argv[1].split(',')
if len(items)>128 or len(items)!=len(set(items)): raise SystemExit("Invalid Turbo route count")
for item in items:
    if item.count('=')!=1: raise SystemExit("Expected anchor=transit")
    hosts=[]
    for endpoint in item.split('='):
        host,_,port=endpoint.rpartition(':')
        ip=ipaddress.ip_address(host.strip('[]'))
        if not ip.is_global or ip.is_multicast or '%' in host or getattr(ip,'ipv4_mapped',None):
            raise SystemExit("Expected a public Turbo address")
        if host!=(f'[{ip}]' if ip.version==6 else str(ip)) or not port.isascii() or not port.isdecimal() or not 1024<=int(port)<=65535 or port!=str(int(port)):
            raise SystemExit("Invalid Turbo endpoint")
        hosts.append(ip)
    if hosts[0]==hosts[1]: raise SystemExit("Turbo requires distinct machines")
PY
fi
upstream_version="314.72"
target_abis="${ABIS:-arm64-v8a armeabi-v7a x86_64}"

resolve_go_bin() {
  if [[ -n "${TSUBASA_GO_BIN:-}" && -x "${TSUBASA_GO_BIN}" ]]; then
    printf '%s\n' "${TSUBASA_GO_BIN}"
    return
  fi
  if [[ -n "${GO_BIN:-}" && -x "${GO_BIN}" ]]; then
    printf '%s\n' "${GO_BIN}"
    return
  fi
  local cached
  for cached in "${HOME}"/go/pkg/mod/golang.org/toolchain@v0.0.1-go1.27.5.*/bin/go; do
    if [[ -x "${cached}" ]]; then
      printf '%s\n' "${cached}"
      return
    fi
  done
  if command -v go >/dev/null 2>&1; then
    command -v go
    return
  fi
  printf 'Go 1.27.5 is required (set TSUBASA_GO_BIN or GO_BIN)\n' >&2
  exit 1
}

resolve_ndk_dir() {
  if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
    printf '%s\n' "${ANDROID_NDK_HOME}"
    return
  fi
  if [[ -r "${android_dir}/local.properties" ]]; then
    local sdk_dir
    sdk_dir="$(awk -F= '/^sdk\.dir=/ { sub(/^[^=]*=/, ""); print; exit }' "${android_dir}/local.properties")"
    if [[ -n "${sdk_dir}" && -d "${sdk_dir}/ndk/29.0.14206865" ]]; then
      printf '%s\n' "${sdk_dir}/ndk/29.0.14206865"
      return
    fi
  fi
  printf 'ANDROID_NDK_HOME must point to Android NDK 29.0.14206865\n' >&2
  exit 1
}

go_bin="$(resolve_go_bin)"
ndk_dir="$(resolve_ndk_dir)"

go_ver="$("${go_bin}" version)"
if [[ "${go_ver}" != go\ version\ go1.27.5* ]]; then
  printf 'Go 1.27.5 is required, found: %s\n' "${go_ver}" >&2
  exit 1
fi
if [[ ! -r "${ndk_dir}/source.properties" ]] ||
  ! grep -Eq '^Pkg\.Revision[[:space:]]*=[[:space:]]*29\.0\.14206865$' "${ndk_dir}/source.properties"; then
  printf 'ANDROID_NDK_HOME must point to Android NDK 29.0.14206865 (checked %s)\n' "${ndk_dir}" >&2
  exit 1
fi

case "$(uname -s)-$(uname -m)" in
  Linux-x86_64) host_tag="linux-x86_64" ;;
  Darwin-*) host_tag="darwin-x86_64" ;;
  *) printf 'unsupported Android NDK build host: %s-%s\n' "$(uname -s)" "$(uname -m)" >&2; exit 1 ;;
esac
toolchain="${ndk_dir}/toolchains/llvm/prebuilt/${host_tag}"
readelf_bin="${toolchain}/bin/llvm-readelf"

# Verify pinned upstream source tree before compiling.
TSUBASA_GO_BIN="$go_bin" bash "${script_dir}/prepare-upstream.sh"
source "${script_dir}/measured-source.sh"
source_pin_digest="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["sourceTree"]["treeSha256"])' "${pin_file}")"

required_symbols=(
  levik_core_v1_abi_version
  levik_core_v1_describe
  levik_core_v1_self_test
  levik_core_v1_prepare
  levik_core_v1_prepare_with_paths
  levik_core_v1_prepare_classified
  levik_core_v1_start
  levik_core_v1_stats
  levik_core_v1_network_changed
  levik_core_v1_wake
  levik_core_v1_set_power_mode
  levik_core_v1_stop
  levik_core_v1_free_string
)

mkdir -p "${output_dir}"
metadata_dir="$(dirname "${output_dir}")"
mkdir -p "${metadata_dir}"
metadata_tmp="${metadata_dir}/build-artifacts.jsonl"
: > "${metadata_tmp}"

build_abi() {
  local abi="$1" goarch="$2" compiler="$3" expected_machine="$4" goarm="${5:-}"
  local destination="${output_dir}/${abi}/liblevik_core_tsubasa.so"
  local tmp_out="${destination}.next"

  test -x "${toolchain}/bin/${compiler}"
  mkdir -p "$(dirname "${destination}")"

  local ldflags
  ldflags="-s -w -buildid= -linkmode=external"
  if [[ -n "$routes" ]]; then
    ldflags="${ldflags} -X github.com/leviknet/levik-core-tsubasa/internal/core.TurboRoutes=${routes}"
  fi
  ldflags="${ldflags} -extldflags=-Wl,-z,max-page-size=16384,-soname,liblevik_core_tsubasa.so"
  ldflags="${ldflags} -X github.com/leviknet/levik-core-tsubasa/internal/hostapi.LevikBuild=${levik_build}"
  ldflags="${ldflags} -X github.com/leviknet/levik-core-tsubasa/internal/hostapi.BuildMarker=${build_marker}"
  ldflags="${ldflags} -X github.com/leviknet/levik-core-tsubasa/internal/hostapi.UpstreamVersion=${upstream_version}"
  ldflags="${ldflags} -X github.com/leviknet/levik-core-tsubasa/internal/hostapi.TargetABI=${abi}"
  ldflags="${ldflags} -X github.com/leviknet/levik-core-tsubasa/internal/hostapi.SourcePinDigest=${source_pin_digest}"
  ldflags="${ldflags} -X github.com/AFK-in-RL/tsubasa/version.Version=${upstream_version}"

  (
    cd "${source_dir}"
    env GOOS=android GOARCH="${goarch}" GOARM="${goarm}" CGO_ENABLED=1 \
      GOTOOLCHAIN=local GOFLAGS=-mod=readonly CC="${toolchain}/bin/${compiler}" \
      "${go_bin}" build -buildvcs=false -buildmode=c-shared -trimpath \
      -ldflags="${ldflags}" \
      -o "${tmp_out}" ./cshared
  )
  # Remove c-shared generated .h sidecar so jniLibs contains only .so files.
  rm -f "${tmp_out%.next}.h" "${tmp_out}.h" "${destination%.so}.h"

  local elf_header program_headers dynamic_section dyn_syms go_metadata
  elf_header="$("${readelf_bin}" -h "${tmp_out}")"
  program_headers="$("${readelf_bin}" -lW "${tmp_out}")"
  dynamic_section="$("${readelf_bin}" -d "${tmp_out}")"
  dyn_syms="$("${readelf_bin}" --dyn-syms -W "${tmp_out}")"
  go_metadata="$("${go_bin}" version -m "${tmp_out}")"

  # 1. Verify ELF shared library type, target machine, SONAME, and no PT_INTERP.
  grep -Eq 'Type:[[:space:]]+DYN' <<<"${elf_header}"
  grep -Fq "${expected_machine}" <<<"${elf_header}"
  if grep -Fq 'Requesting program interpreter:' <<<"${program_headers}"; then
    printf 'ERROR: %s unexpectedly contains PT_INTERP (must be shared library, not PIE executable)\n' "${abi}" >&2
    exit 1
  fi
  grep -Fq '[liblevik_core_tsubasa.so]' <<<"${dynamic_section}"

  # 2. Verify 16 KiB PT_LOAD page alignment (0x4000).
  if ! awk '/ LOAD / { seen=1; if ($NF != "0x4000") bad=1 } END { exit (!seen || bad) }' <<<"${program_headers}"; then
    printf 'ERROR: %s does not have 16 KiB (0x4000) LOAD segment alignment\n' "${abi}" >&2
    printf '%s\n' "${program_headers}" >&2
    exit 1
  fi

  # 3. Verify all Host API v1 C symbols are exported globally.
  local sym
  for sym in "${required_symbols[@]}"; do
    if ! grep -Eq "FUNC[[:space:]]+GLOBAL[[:space:]]+DEFAULT[[:space:]]+[0-9]+[[:space:]]+${sym}$" <<<"${dyn_syms}"; then
      printf 'ERROR: %s missing exported Host API v1 symbol %s\n' "${abi}" "${sym}" >&2
      exit 1
    fi
  done

  # 4. Verify Go toolchain metadata.
  grep -Fq 'go1.27.5' <<<"${go_metadata}"

  if [[ -n "$routes" ]]; then
    python3 - "$tmp_out" <<'PYTHON'
import os, sys
with open(sys.argv[1], "rb") as f:
    if os.environ["TSUBASA_TURBO_ROUTES"].encode() not in f.read():
        raise SystemExit("Missing Turbo route pins in native module")
PYTHON
  fi
  mv "${tmp_out}" "${destination}"

  local sha size
  sha="$(shasum -a 256 "${destination}" | awk '{print $1}')"
  size="$(wc -c < "${destination}" | tr -d ' ')"
  printf '{"abi":"%s","file":"%s/liblevik_core_tsubasa.so","sha256":"%s","sizeBytes":%s}\n' \
    "${abi}" "${abi}" "${sha}" "${size}" >> "${metadata_tmp}"
  printf 'built & verified %s (size=%s sha256=%s build=%s marker=%s)\n' \
    "${destination}" "${size}" "${sha}" "${levik_build}" "${build_marker}"
}

for abi in ${target_abis}; do
  case "${abi}" in
    arm64-v8a)   build_abi arm64-v8a   arm64 aarch64-linux-android26-clang    "AArch64" ;;
    armeabi-v7a) build_abi armeabi-v7a arm   armv7a-linux-androideabi26-clang "ARM" 7 ;;
    x86_64)      build_abi x86_64      amd64 x86_64-linux-android26-clang     "Advanced Micro Devices X86-64" ;;
    *) printf 'unsupported ABI: %s\n' "${abi}" >&2; exit 1 ;;
  esac
done

python3 - "${metadata_tmp}" "${metadata_dir}/metadata.json" "${levik_build}" "${build_marker}" "${upstream_version}" "${source_pin_digest}" <<'PY'
import json
import sys

jsonl_path, out_path, levik_build, build_marker, upstream_ver, pin_digest = sys.argv[1:7]
artifacts = []
with open(jsonl_path, "r", encoding="utf-8") as fh:
    for line in fh:
        line = line.strip()
        if line:
            artifacts.append(json.loads(line))

meta = {
    "hostApi": 1,
    "moduleId": "tsubasa",
    "levikBuild": levik_build,
    "buildMarker": build_marker,
    "upstreamVersion": upstream_ver,
    "generation": "gen2",
    "supportedPresets": ["balanced-v1", "lossy-v1", "low-overhead-v1", "quic-look-v1"],
    "requiredCapabilities": ["streams", "datagrams"],
    "sourceTreeSha256": pin_digest,
    "artifacts": artifacts,
}
with open(out_path, "w", encoding="utf-8") as fh:
    json.dump(meta, fh, indent=2)
    fh.write("\n")
PY
rm -f "${metadata_tmp}"
