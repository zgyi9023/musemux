#!/bin/bash
# Build the Rust protocol sidecar for Android arm64 and stage it as
# android/app/src/main/jniLibs/arm64-v8a/libswitcher_protocol.so.
#
# It is an executable, not a JNI library: targetSdk >= 29 W^X forbids
# exec() from the app home directory, but nativeLibraryDir (where
# jniLibs are extracted with useLegacyPackaging=true) stays
# exec-allowed. Kotlin ProtocolChannel runs it via ProcessBuilder
# with the same stdin/stdout/stderr contract as macOS.
#
# Requires: rustup target aarch64-linux-android, Android NDK r27+
# (16 KB page-size alignment). NDK lookup: $ANDROID_NDK_HOME, else
# newest under ${ANDROID_HOME:-~/android-sdk}/ndk/.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
API="${ANDROID_API:-26}"

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  SDK="${ANDROID_HOME:-$HOME/android-sdk}"
  ANDROID_NDK_HOME="$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -1)"
  ANDROID_NDK_HOME="${ANDROID_NDK_HOME%/}"
fi
if [ -z "$ANDROID_NDK_HOME" ] || [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "error: Android NDK not found (set ANDROID_NDK_HOME)" >&2
  exit 1
fi
case "$(uname -s)" in
  Darwin) HOST_TAG="darwin-x86_64" ;;
  Linux) HOST_TAG="linux-x86_64" ;;
  *) echo "error: unsupported host $(uname -s)" >&2; exit 1 ;;
esac
NDK_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CLANG="$NDK_BIN/aarch64-linux-android${API}-clang"
[ -x "$CLANG" ] || { echo "error: $CLANG not found" >&2; exit 1; }

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
export CC_aarch64_linux_android="$CLANG"
export CXX_aarch64_linux_android="${CLANG}++"
export AR_aarch64_linux_android="$NDK_BIN/llvm-ar"
export RANLIB_aarch64_linux_android="$NDK_BIN/llvm-ranlib"
export RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384"

cd "$ROOT/protocol-sidecar"
cargo build --release --target aarch64-linux-android

DEST_DIR="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$DEST_DIR"
"$NDK_BIN/llvm-strip" \
  -o "$DEST_DIR/libswitcher_protocol.so" \
  target/aarch64-linux-android/release/switcher-protocol-sidecar
chmod 755 "$DEST_DIR/libswitcher_protocol.so"
ls -lh "$DEST_DIR/libswitcher_protocol.so"
echo "staged: $DEST_DIR/libswitcher_protocol.so"
