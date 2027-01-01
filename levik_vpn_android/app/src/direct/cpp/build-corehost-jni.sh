#!/usr/bin/env bash
set -euo pipefail

# Reproducibly compiles the immutable Direct-only JNI bridge (liblevikcorehost.so)
# for arm64-v8a, armeabi-v7a, and x86_64 with 16KB ELF page alignment and hardening flags.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="${1:?Usage: build-corehost-jni.sh <output-jniLibs-dir>}"
NDK_DIR="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must be set}"

PREBUILT_ROOT="${NDK_DIR}/toolchains/llvm/prebuilt"
if [ -d "${PREBUILT_ROOT}/darwin-arm64/bin" ]; then
    LLVM_BIN="${PREBUILT_ROOT}/darwin-arm64/bin"
elif [ -d "${PREBUILT_ROOT}/darwin-x86_64/bin" ]; then
    LLVM_BIN="${PREBUILT_ROOT}/darwin-x86_64/bin"
elif [ -d "${PREBUILT_ROOT}/linux-x86_64/bin" ]; then
    LLVM_BIN="${PREBUILT_ROOT}/linux-x86_64/bin"
else
    echo "Unsupported NDK host toolchain under ${PREBUILT_ROOT}" >&2
    exit 1
fi

SRC_C="${SCRIPT_DIR}/levik_core_host_jni.c"
COMMON_CFLAGS=(
    -std=c11
    -O2
    -fPIC
    -fvisibility=hidden
    -fstack-protector-strong
    -D_FORTIFY_SOURCE=2
    -Wall
    -Wextra
    -Werror
    "-I${SCRIPT_DIR}"
)
COMMON_LDFLAGS=(
    -shared
    -Wl,-z,max-page-size=16384
    -Wl,-z,relro
    -Wl,-z,now
    -Wl,-z,noexecstack
    -Wl,--build-id=none
    -ldl
)

build_abi() {
    local abi="$1"
    local compiler="$2"
    local abi_out="${OUT_DIR}/${abi}"
    mkdir -p "${abi_out}"
    "${LLVM_BIN}/${compiler}" \
        "${COMMON_CFLAGS[@]}" \
        "${SRC_C}" \
        "${COMMON_LDFLAGS[@]}" \
        -o "${abi_out}/liblevikcorehost.so"
    "${LLVM_BIN}/llvm-strip" --strip-unneeded "${abi_out}/liblevikcorehost.so"
    if [ "${abi}" != "armeabi-v7a" ]; then
        # Verify every PT_LOAD segment is 16KB-aligned (0x4000) for Android 15+/16KB page devices.
        local bad_align
        bad_align="$("${LLVM_BIN}/llvm-readelf" -lW "${abi_out}/liblevikcorehost.so" | awk '$1=="LOAD" && $NF != "0x4000" && $NF != "0x10000" {print $0}')"
        if [ -n "${bad_align}" ]; then
            echo "16KB alignment verification failed for ${abi}: ${bad_align}" >&2
            exit 1
        fi
    fi
}

build_abi "arm64-v8a" "aarch64-linux-android26-clang"
build_abi "armeabi-v7a" "armv7a-linux-androideabi26-clang"
build_abi "x86_64" "x86_64-linux-android26-clang"
