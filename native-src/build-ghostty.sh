#!/usr/bin/env bash
# Copyright Safzan Pirani. Build recipe adapted for Workbench under Apache-2.0.
# See ghostty-PROVENANCE.txt. No source or toolchain is downloaded by this script.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GHOSTTY_COMMIT=6ba144158577d033ccb6ed4b574e4013957c9161
ZIG_VERSION=0.17.0
SOURCE="${GHOSTTY_SOURCE:-$ROOT/.local/native/ghostty}"
CACHE="${WORKBENCH_GHOSTTY_CACHE:-$ROOT/.local/native/ghostty-build}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.2.13676358}"
NDKBIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
ZIG="${ZIG:-zig}"

if [[ ! -f "$SOURCE/build.zig" ]]; then
    printf 'Set GHOSTTY_SOURCE to Ghostty source at commit %s (no automatic download).\n' "$GHOSTTY_COMMIT" >&2
    exit 1
fi
SOURCE="$(cd "$SOURCE" && pwd)"
# A Git checkout can be checked directly; extracted release source must come from the pinned archive.
if [[ -e "$SOURCE/.git" ]]; then
    if [[ "$(git -C "$SOURCE" rev-parse HEAD)" != "$GHOSTTY_COMMIT" ]]; then
        printf 'GHOSTTY_SOURCE must be at commit %s.\n' "$GHOSTTY_COMMIT" >&2
        exit 1
    fi
fi
if ! command -v "$ZIG" >/dev/null 2>&1; then
    printf 'Set ZIG to a Zig %s executable (no automatic download).\n' "$ZIG_VERSION" >&2
    exit 1
fi
if [[ "$("$ZIG" version)" != "$ZIG_VERSION" ]]; then
    printf 'Ghostty %s requires Zig %s.\n' "$GHOSTTY_COMMIT" "$ZIG_VERSION" >&2
    exit 1
fi
for tool in clang llvm-objcopy llvm-strip; do
    if [[ ! -x "$NDKBIN/$tool" ]]; then
        printf 'Android NDK tool is missing: %s/%s\n' "$NDKBIN" "$tool" >&2
        exit 1
    fi
done
mkdir -p "$CACHE"
CACHE="$(cd "$CACHE" && pwd)"
CORE="$CACHE/arm64-v8a"
if [[ "${WORKBENCH_GHOSTTY_ALLOW_FETCH:-0}" != 1 ]]; then
    printf 'Set WORKBENCH_GHOSTTY_ALLOW_FETCH=1 to permit Zig to resolve the pinned build dependencies. Cached packages are reused.\n' >&2
    exit 1
fi
# Reuse Zig's incremental cache, but install to a Workbench-owned directory.
(cd "$SOURCE" && "$ZIG" build -Demit-lib-vt -Doptimize=ReleaseFast -Dsimd=false \
    -Dtarget=aarch64-linux-android.30 --prefix "$CORE")
# The freestanding archive has weak allocator stubs for wuffs. Keep the installed core pristine:
# localize the stubs in a link-only copy so libc calloc/free serve the JNI allocations.
cp "$CORE/lib/libghostty-vt.a" "$CACHE/libghostty-vt-link.a"
"$NDKBIN/llvm-objcopy" --localize-symbol=calloc --localize-symbol=free "$CACHE/libghostty-vt-link.a"
mkdir -p "$ROOT/native/arm64-v8a"
OUT="$ROOT/native/arm64-v8a/libworkbenchghostty.so"
"$NDKBIN/clang" --target=aarch64-linux-android30 \
    -std=c11 -O2 -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections -Wall -Wextra -Werror \
    -I"$CORE/include" -shared -Wl,--gc-sections -Wl,-z,defs \
    -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 \
    -o "$OUT" "$ROOT/native-src/ghostty_jni.c" "$CACHE/libghostty-vt-link.a" -lm
"$NDKBIN/llvm-strip" --strip-unneeded "$OUT"
printf 'Native terminal: %s\n' "$OUT"
