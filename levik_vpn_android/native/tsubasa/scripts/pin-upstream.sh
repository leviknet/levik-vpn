#!/usr/bin/env bash
# Generates or verifies UPSTREAM_PIN.json against the local pinned tsubasa-main source tree.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
tsubasa_native_dir="$(cd "${script_dir}/.." && pwd)"
repo_root="$(cd "${tsubasa_native_dir}/../../.." && pwd)"
upstream_dir="${TSUBASA_UPSTREAM_DIR:-${repo_root}/tsubasa-main}"
pin_file="${tsubasa_native_dir}/UPSTREAM_PIN.json"

mode="${1:---check}"
if [[ "${mode}" != "--check" && "${mode}" != "--write" ]]; then
  printf 'usage: %s [--check|--write]\n' "$0" >&2
  exit 2
fi

if [[ ! -f "${upstream_dir}/go.mod" ]]; then
  printf 'upstream tsubasa-main tree not found at %s\n' "${upstream_dir}" >&2
  exit 1
fi

python3 - "${upstream_dir}" "${pin_file}" "${mode}" <<'PY'
import hashlib
import json
import os
import sys

upstream_dir, pin_file, mode = sys.argv[1], sys.argv[2], sys.argv[3]

included_exts = {".go", ".s", ".S", ".c", ".h"}
included_names = {"go.mod", "go.sum", "CHANGELOG.md", "PROTOCOL.md", "NOTICE"}

files = []
for root, dirs, filenames in os.walk(upstream_dir):
    dirs[:] = sorted(d for d in dirs if d not in {".git", ".github", "build"})
    for name in sorted(filenames):
        if name == ".DS_Store":
            continue
        _, ext = os.path.splitext(name)
        if ext in included_exts or name in included_names:
            full = os.path.join(root, name)
            rel = os.path.relpath(full, upstream_dir).replace(os.sep, "/")
            files.append((rel, full))

files.sort(key=lambda item: item[0])

tree_hasher = hashlib.sha256()
key_files = {
    "go.mod",
    "go.sum",
    "version/version.go",
    "crypto/crypto.go",
    "relay/relay.go",
    "relay/peers.go",
    "relay/users.go",
    "relay/streams.go",
    "relay/packetio.go",
}
key_digests = {}

for rel, full in files:
    h = hashlib.sha256()
    with open(full, "rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            h.update(chunk)
    digest = h.hexdigest()
    tree_hasher.update(f"{digest}  {rel}\n".encode("utf-8"))
    if rel in key_files:
        key_digests[rel] = digest

pin = {
    "moduleId": "tsubasa",
    "hostApi": 1,
    "upstreamRepository": "github.com/AFK-in-RL/tsubasa",
    "upstreamVersion": "314.72",
    "upstreamWireProtocol": 2,
    "generation": "gen2",
    "requiredCapabilities": ["streams", "datagrams"],
    "supportedPresets": ["balanced-v1", "lossy-v1", "low-overhead-v1", "quic-look-v1"],
    "toolchain": {
        "goVersion": "1.27.5",
        "androidNdkRevision": "29.0.14206865",
        "androidMinApi": 26,
        "abis": ["arm64-v8a", "armeabi-v7a", "x86_64"],
        "elfPageSizeBytes": 16384,
    },
    "sourceTree": {
        "relativePath": "tsubasa-main",
        "fileCount": len(files),
        "treeSha256": tree_hasher.hexdigest(),
        "keyFileSha256": {k: key_digests[k] for k in sorted(key_digests)},
    },
    "licenseNote": "Upstream PolyForm-Noncommercial-1.0.0; commercial license for 10,000 users confirmed by owner (contract/keys excluded from git).",
}

if mode == "--write":
    with open(pin_file, "w", encoding="utf-8") as fh:
        json.dump(pin, fh, indent=2, sort_keys=False)
        fh.write("\n")
    print(f"wrote {pin_file} (files={len(files)}, treeSha256={pin['sourceTree']['treeSha256']})")
    sys.exit(0)

if not os.path.isfile(pin_file):
    print(f"missing pin file: {pin_file} (run with --write first)", file=sys.stderr)
    sys.exit(1)

with open(pin_file, "r", encoding="utf-8") as fh:
    expected = json.load(fh)

if expected.get("sourceTree", {}).get("treeSha256") != pin["sourceTree"]["treeSha256"]:
    print(
        f"UPSTREAM_PIN.json mismatch: expected {expected.get('sourceTree', {}).get('treeSha256')}, "
        f"got {pin['sourceTree']['treeSha256']}",
        file=sys.stderr,
    )
    sys.exit(1)

print(f"verified {pin_file} (files={len(files)}, treeSha256={pin['sourceTree']['treeSha256']})")
PY
