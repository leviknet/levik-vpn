#!/usr/bin/env bash
# Builds two genuinely distinct Android Direct c-shared module artifacts (Build A and Build B)
# for Experiment A (Plan Section 2 & 9), verifies 16 KiB ELF alignment + distinct hashes/markers,
# and writes a local Experiment A verification report (NO OTA publishing, NO release signing).
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
tsubasa_native_dir="$(cd "${script_dir}/.." && pwd)"
exp_dir="${EXPERIMENT_A_DIR:-${tsubasa_native_dir}/build/experiment-a}"

build_a_ver="${BUILD_A_VERSION:-2027.01.01-tsubasa.1}"
build_b_ver="${BUILD_B_VERSION:-2027.01.01-tsubasa.2}"

mkdir -p "$exp_dir"
if [[ -e "$exp_dir/build-A" || -e "$exp_dir/build-B" ]]; then
  echo "Use a fresh EXPERIMENT_A_DIR to preserve previous builds" >&2
  exit 1
fi

printf '=== Building Experiment A — Module Build A (%s) ===\n' "${build_a_ver}"
LEVIK_BUILD="${build_a_ver}" BUILD_MARKER="A" \
  OUTPUT_DIR="${exp_dir}/build-A/jniLibs" \
  "${script_dir}/build-android-core.sh"

printf '=== Building Experiment A — Module Build B (%s) ===\n' "${build_b_ver}"
LEVIK_BUILD="${build_b_ver}" BUILD_MARKER="B" \
  OUTPUT_DIR="${exp_dir}/build-B/jniLibs" \
  "${script_dir}/build-android-core.sh"

python3 - "${exp_dir}/build-A/metadata.json" "${exp_dir}/build-B/metadata.json" "${exp_dir}/experiment-a-report.json" <<'PY'
import json
import sys

meta_a_path, meta_b_path, report_path = sys.argv[1:4]
with open(meta_a_path, "r", encoding="utf-8") as fh:
    meta_a = json.load(fh)
with open(meta_b_path, "r", encoding="utf-8") as fh:
    meta_b = json.load(fh)

assert meta_a["levikBuild"] != meta_b["levikBuild"], "Build A and B must have distinct levikBuild"
assert meta_a["buildMarker"] != meta_b["buildMarker"], "Build A and B must have distinct buildMarker"

by_abi_a = {item["abi"]: item for item in meta_a["artifacts"]}
by_abi_b = {item["abi"]: item for item in meta_b["artifacts"]}
assert set(by_abi_a.keys()) == set(by_abi_b.keys()), "ABI mismatch between Build A and B"

comparisons = []
for abi in sorted(by_abi_a.keys()):
    a, b = by_abi_a[abi], by_abi_b[abi]
    if a["sha256"] == b["sha256"]:
        raise SystemExit(f"ERROR: ABI {abi} produced identical SHA-256 for Build A and Build B")
    comparisons.append({
        "abi": abi,
        "buildASha256": a["sha256"],
        "buildASizeBytes": a["sizeBytes"],
        "buildBSha256": b["sha256"],
        "buildBSizeBytes": b["sizeBytes"],
        "distinctBytes": True,
    })

report = {
    "experiment": "A",
    "status": "artifacts_ready_and_verified",
    "hostApi": 1,
    "moduleId": "tsubasa",
    "buildA": {
        "levikBuild": meta_a["levikBuild"],
        "buildMarker": meta_a["buildMarker"],
        "upstreamVersion": meta_a["upstreamVersion"],
    },
    "buildB": {
        "levikBuild": meta_b["levikBuild"],
        "buildMarker": meta_b["buildMarker"],
        "upstreamVersion": meta_b["upstreamVersion"],
    },
    "abiComparisons": comparisons,
}

with open(report_path, "w", encoding="utf-8") as fh:
    json.dump(report, fh, indent=2)
    fh.write("\n")

print(f"Experiment A verified: {len(comparisons)} ABIs built with distinct A/B hashes -> {report_path}")
PY
