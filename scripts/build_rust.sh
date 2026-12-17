#!/bin/bash
set -euo pipefail

# The exact versions below were observed in the successful Phase 00 PR #6 build.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"
JNI_LIBS_DIR="$PROJECT_ROOT/android/app/src/main/jniLibs"
export RUSTUP_TOOLCHAIN=1.100.1
NDK_VERSION=30.0.16248370
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${SDK_ROOT:+$SDK_ROOT/ndk/$NDK_VERSION}}"
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"

if [[ -z "$ANDROID_NDK_HOME" ]] || ! grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370[[:space:]]*$' "$ANDROID_NDK_HOME/source.properties"; then
    echo "Install NDK $NDK_VERSION and set ANDROID_NDK_HOME to its root." >&2
    exit 1
fi
if ! cargo ndk --version | grep -Eq '(^|[[:space:]])4\.1\.2([[:space:]]|$)'; then
    echo "Install cargo-ndk 4.1.2: cargo +1.100.1 install cargo-ndk --version 4.1.2 --locked" >&2
    exit 1
fi
rustup target add --toolchain "$RUSTUP_TOOLCHAIN" aarch64-linux-android armv7-linux-androideabi

# A new target directory rules out stale outputs and reused compiled artifacts.
# Stage both ABIs before touching the app tree.
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
export CARGO_TARGET_DIR="$tmp/target"
cd "$PROJECT_ROOT/rust"
cargo ndk -t arm64-v8a -t armeabi-v7a -o "$tmp/jni" build --release --locked -p rezvan-core
for abi in arm64-v8a armeabi-v7a; do
    test -s "$tmp/jni/$abi/librezvan_core.so"
done
for abi in arm64-v8a armeabi-v7a; do
    mkdir -p "$JNI_LIBS_DIR/$abi"
    cp "$tmp/jni/$abi/librezvan_core.so" "$JNI_LIBS_DIR/$abi/librezvan_core.so"
done
sha256sum "$JNI_LIBS_DIR"/{arm64-v8a,armeabi-v7a}/librezvan_core.so
