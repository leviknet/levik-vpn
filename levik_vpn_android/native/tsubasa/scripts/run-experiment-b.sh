#!/usr/bin/env bash
# Runs the full Go unit, -race, C dlopen ABI, and Experiment B client <-> server integration suite.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
tsubasa_native_dir="$(cd "${script_dir}/.." && pwd)"
source_dir="${tsubasa_native_dir}/source"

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
  command -v go
}

go_bin="$(resolve_go_bin)"
printf 'Using Go: %s (%s)\n' "${go_bin}" "$("${go_bin}" version)"

TSUBASA_GO_BIN="$go_bin" bash "${script_dir}/prepare-upstream.sh"

source "${script_dir}/measured-source.sh"
(
  cd "${source_dir}"
  GOTOOLCHAIN=local "${go_bin}" vet ./...
  GOTOOLCHAIN=local "${go_bin}" test -v -race -count=1 ./...
)
