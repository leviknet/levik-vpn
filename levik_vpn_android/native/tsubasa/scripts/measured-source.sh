# Source after prepare-upstream.sh has verified the pinned tree. Use an
# isolated copy for the UDP meter. The module cache remains read-only.
measured_dir="$(mktemp -d "${TMPDIR:-/tmp}/levik-measured.XXXXXXXX")"
trap 'rm -rf -- "${measured_dir:?}"' EXIT
upstream_dir="$(cd "$source_dir" && GOWORK=off GOTOOLCHAIN=local "$go_bin" list -m -f '{{.Dir}}' github.com/AFK-in-RL/tsubasa)"
test -n "$upstream_dir"
python3 "$script_dir/relay-overlay.py" "$upstream_dir" "$measured_dir"
source_dir="$measured_dir/source"
