#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
VARIANT="${1:-debug}"
case "$VARIANT" in
    debug) TASK=assembleDebug; APK=debug/Workbench-debug.apk ;;
    release) TASK=assembleRelease; APK=release/Workbench-release-unsigned.apk ;;
    *) printf 'Usage: %s [debug|release]\n' "$0" >&2; exit 2 ;;
esac
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$PWD")/.gradle-cache}"
NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/28.2.13676358}"
CLANG="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
if [[ ! -x "$CLANG" ]]; then printf 'Android NDK clang is missing: %s\n' "$CLANG" >&2; exit 1; fi
mkdir -p native/arm64-v8a
"$CLANG" -shared -fPIC -O2 -Wall -Wextra -Wl,-z,max-page-size=16384 native-src/ptyjni.c -llog -o native/arm64-v8a/libptyjni.so
if [[ "$VARIANT" == debug && ! -f .local/debug.jks ]]; then
    mkdir -p .local
    keytool -genkeypair -keystore .local/debug.jks -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Android Debug' -noprompt
fi
GRADLE="$(dirname "$PWD")/.toolchain/gradle-8.13/bin/gradle"
if [[ ! -x "$GRADLE" ]]; then GRADLE=./gradlew; fi
"$GRADLE" --console=plain "$TASK"
printf 'APK: %s/build/outputs/apk/%s\n' "$PWD" "$APK"
