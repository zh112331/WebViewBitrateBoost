#!/usr/bin/env sh
# Cross-compile rust-native/ for arm64 Android and drop the .so into jniLibs.
#
# Requires: rustup target aarch64-linux-android, ANDROID_NDK_HOME pointing at an
# NDK that ships aarch64-linux-android28-clang (r23+).
set -eu

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ]; then
  echo "ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) must be set" >&2
  exit 1
fi

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) HOST_TAG=windows-x86_64; SUFFIX=.exe; CLANG_SUFFIX=.cmd ;;
  Darwin)               HOST_TAG=darwin-x86_64;  SUFFIX=;     CLANG_SUFFIX= ;;
  *)                    HOST_TAG=linux-x86_64;   SUFFIX=;     CLANG_SUFFIX= ;;
esac

BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$BIN/aarch64-linux-android28-clang$CLANG_SUFFIX"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$BIN/llvm-ar$SUFFIX"

cd "$(dirname "$0")/../rust-native"
cargo build --release --target aarch64-linux-android

mkdir -p ../app/src/main/jniLibs/arm64-v8a
cp target/aarch64-linux-android/release/libvbb_native.so ../app/src/main/jniLibs/arm64-v8a/
echo "installed app/src/main/jniLibs/arm64-v8a/libvbb_native.so"
