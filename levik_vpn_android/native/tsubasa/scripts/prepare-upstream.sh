#!/usr/bin/env bash
# Verify the exact module shared by CI, developer builds and the node.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/../source"
export GOWORK=off GOTOOLCHAIN=local
go_bin="${TSUBASA_GO_BIN:-go}"
tree="$("$go_bin" mod download -json github.com/AFK-in-RL/tsubasa | python3 -c 'import json,sys; print(json.load(sys.stdin)["Dir"])')"
TSUBASA_UPSTREAM_DIR="$tree" bash "$here/pin-upstream.sh" --check
