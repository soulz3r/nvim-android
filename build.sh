#!/usr/bin/env bash
set -Eeuo pipefail

# Neovim Android: FreeBSD/Linuxulator or Linux host, Android arm64-v8a target.
HOST_OS="$(uname -s)"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android}"
if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then
  ANDROID_NDK_HOME="$ANDROID_NDK_HOME"
elif [[ "$HOST_OS" == "FreeBSD" ]]; then
  ANDROID_NDK_HOME="$ANDROID_HOME/ndk/android-ndk-r27c"
elif [[ -d "$ANDROID_HOME/ndk/27.2.12479018" ]]; then
  ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
else
  ANDROID_NDK_HOME="$ANDROID_HOME/ndk/android-ndk-r27c"
fi
if [[ -n "${ANDROID_BUILD_TOOLS:-}" ]]; then
  BUILD_TOOLS="$ANDROID_BUILD_TOOLS"
elif [[ "$HOST_OS" == "FreeBSD" ]]; then
  BUILD_TOOLS="$ANDROID_HOME/downloads/build-tools-temp/android-16"
else
  BUILD_TOOLS="$ANDROID_HOME/build-tools/36.0.0"
fi
if [[ -n "${LINUX_BASH:-}" ]]; then
  LINUX_BASH="$LINUX_BASH"
elif [[ "$HOST_OS" == "FreeBSD" ]]; then
  LINUX_BASH=/compat/linux/bin/bash
else
  LINUX_BASH="$(command -v bash)"
fi
SERVE_AFTER_BUILD="${SERVE_AFTER_BUILD:-1}"
API_LEVEL=36
MIN_API=28
ABI=arm64-v8a
VERSION_CODE=3
VERSION_NAME=0.0.3
SERVER_PORT="${SERVER_PORT:-8000}"
ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
BUILD="$ROOT/build"
NVIM_SRC="$ROOT/third_party/neovim"
DEPS_BUILD="$NVIM_SRC/.deps"
DEPS_PREFIX="$DEPS_BUILD/usr"
HOST_DEPS_BUILD="$BUILD/host-deps"
HOST_DEPS_PREFIX="$HOST_DEPS_BUILD/usr"
HOST_NVIM_BUILD="$BUILD/host-neovim"
NVIM_BUILD="$BUILD/neovim"
NDK_TOOLCHAIN_WRAPPER="$BUILD/android-ndk-toolchain.cmake"
ANDROID_CLANG_WRAPPER="$BUILD/android-clang-arm64"
ANDROID_JAR="$ANDROID_HOME/platforms/android-$API_LEVEL/android.jar"
AAPT2="$BUILD_TOOLS/aapt2"
D8_JAR="$BUILD_TOOLS/lib/d8.jar"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"
KEYSTORE="$ANDROID_HOME/keystores/nvim-debug.jks"
CLASSES="$BUILD/classes"
DEX="$BUILD/dex"
ASSETS="$BUILD/assets"
APK_EXTRA="$BUILD/apk-extra"
UNSIGNED="$BUILD/unsigned.apk"
ALIGNED="$BUILD/aligned.apk"
SIGNED="$BUILD/nvim-android-$VERSION_NAME.apk"

step() { printf '\n==> %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
die() { printf '\n[ERROR] %s\n' "$1" >&2; exit 1; }
on_error() {
  local line="$1" status="$2"
  trap - ERR
  printf '\n[ERROR] Build failed at line %s (exit %s).\n' "$line" "$status" >&2
  exit "$status"
}
trap 'on_error "$LINENO" "$?"' ERR
require_cmd() { command -v "$1" >/dev/null 2>&1 || die "Missing command: $1"; }
require_file() { [[ -f "$1" ]] || die "Missing file: $1"; }
require_exec() { [[ -x "$1" ]] || die "Missing executable: $1"; }

download_file() {
  local url="$1" destination="$2"
  if command -v fetch >/dev/null 2>&1; then
    fetch -o "$destination" "$url"
  elif command -v curl >/dev/null 2>&1; then
    curl --fail --location --retry 5 --retry-all-errors --retry-delay 2 \
      --output "$destination" "$url"
  else
    die "A downloader is required (FreeBSD fetch or curl)"
  fi
}

sha256_file() {
  if command -v sha256 >/dev/null 2>&1; then
    sha256 -q "$1"
  elif command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    die "Missing SHA-256 utility (sha256 or sha256sum)"
  fi
}

check_host() {
  step "Checking build host"
  for cmd in git cmake ninja javac java keytool zip unzip python3 awk du uname; do require_cmd "$cmd"; done
  if [[ "$HOST_OS" == "FreeBSD" ]]; then
    require_cmd fetch
    require_cmd sha256
  else
    require_cmd curl
    require_cmd sha256sum
  fi
  require_file "$ANDROID_JAR"
  require_file "$D8_JAR"
  require_file "$APKSIGNER"
  require_file "$KEYSTORE"
  require_exec "$AAPT2"
  require_exec "$ZIPALIGN"
  require_exec "$LINUX_BASH"
  require_file "$ROOT/AndroidManifest.xml"
  info "Host: $HOST_OS"
  info "Android API $API_LEVEL; minimum API $MIN_API; ABI $ABI"
  info "Android build tools: $BUILD_TOOLS"
  info "Android NDK: $ANDROID_NDK_HOME"
}

fetch_nvim() {
  step "Fetching Neovim v0.13.0"
  bash "$ROOT/scripts/fetch-neovim.sh"
  require_file "$NVIM_SRC/CMakeLists.txt"
}

prepare_ndk() {
  step "Preparing Android NDK r27c"
  local clang="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
  if [[ ! -x "$clang" ]]; then
    local archive="$ANDROID_HOME/downloads/android-ndk-r27c-linux.zip"
    mkdir -p "$ANDROID_HOME/downloads" "$ANDROID_HOME/ndk"
    if [[ ! -f "$archive" ]]; then
      info "Downloading the Android NDK Linux archive"
      download_file https://dl.google.com/android/repository/android-ndk-r27c-linux.zip "$archive"
    fi
    unzip -q -o "$archive" -d "$ANDROID_HOME/ndk"
  fi
  require_exec "$clang"
  "$clang" --version >/dev/null
  export ANDROID_NDK_HOME
  mkdir -p "$BUILD"

  # The NDK Linux x86_64 host tools run natively on Linux and through
  # Linuxulator on FreeBSD. Pin the actual Android ABI and API in both cases.
  cat > "$NDK_TOOLCHAIN_WRAPPER" <<EOF
set(ANDROID_HOST_TAG "linux-x86_64")
set(CMAKE_ANDROID_NDK "$ANDROID_NDK_HOME")
set(ANDROID_ABI "$ABI")
set(ANDROID_PLATFORM "android-$MIN_API")
include("$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake")
EOF

  # CMake's NDK toolchain adds target flags for CMake-built projects. Neovim's
  # bundled PUC Lua Makefile build does not consume those CMake flags, so give
  # it a compiler wrapper that always targets Android ARM64.
  cat > "$ANDROID_CLANG_WRAPPER" <<EOF
#!/bin/sh
exec "$clang" --target=aarch64-linux-android$MIN_API --sysroot="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/sysroot" "\$@"
EOF
  chmod 755 "$ANDROID_CLANG_WRAPPER"

  info "NDK compiler is executable (Android arm64-v8a, API $MIN_API)"
}

build_neovim() {
  step "Building host generators and cross-compiling Neovim"
  local toolchain="$NDK_TOOLCHAIN_WRAPPER"

  # Neovim's cross-build needs host-native LuaJIT, nvim and libnlua0
  # to generate metadata. Build those first for the build host.
  # Reset the Android target cache once when its configuration changes.
  # Keep partial downloads and completed dependency builds across retries.
  local deps_config_stamp="$BUILD/android-deps-config"
  local deps_config_key="nvim-v0.13.0|$HOST_OS|$ANDROID_NDK_HOME|$ABI|$MIN_API|puc-lua|host-sed-v2"
  if [[ ! -f "$deps_config_stamp" ]] || [[ "$(cat "$deps_config_stamp")" != "$deps_config_key" ]]; then
    info "Resetting Android dependency cache for the corrected ABI/API configuration"
    rm -rf "$DEPS_BUILD" "$NVIM_BUILD"
    printf '%s\n' "$deps_config_key" > "$deps_config_stamp"
  fi

  step "Building host-side Neovim dependencies"
  cmake -S "$NVIM_SRC/cmake.deps" -B "$HOST_DEPS_BUILD" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release
  cmake --build "$HOST_DEPS_BUILD"
  require_file "$HOST_DEPS_PREFIX/bin/luajit"
  require_file "$HOST_DEPS_PREFIX/include/luv/luv.h"
  require_file "$HOST_DEPS_PREFIX/lib/libluv.a"
  require_file "$HOST_DEPS_PREFIX/include/uv.h"
  require_file "$HOST_DEPS_PREFIX/lib/libuv.a"
  require_file "$HOST_DEPS_PREFIX/include/tree_sitter/api.h"
  require_file "$HOST_DEPS_PREFIX/lib/libtree-sitter.a"
  require_file "$HOST_DEPS_PREFIX/include/utf8proc.h"
  require_file "$HOST_DEPS_PREFIX/lib/libutf8proc.a"
  require_file "$HOST_DEPS_PREFIX/include/unibilium.h"
  require_file "$HOST_DEPS_PREFIX/lib/libunibilium.a"

  step "Building host-side Neovim generators"
  cmake -S "$NVIM_SRC" -B "$HOST_NVIM_BUILD" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_PREFIX_PATH="$HOST_DEPS_PREFIX" \
    -DLUV_INCLUDE_DIR="$HOST_DEPS_PREFIX/include" \
    -DLUV_LIBRARY="$HOST_DEPS_PREFIX/lib/libluv.a" \
    -DLIBUV_INCLUDE_DIR="$HOST_DEPS_PREFIX/include" \
    -DLIBUV_LIBRARY="$HOST_DEPS_PREFIX/lib/libuv.a" \
    -DTREESITTER_INCLUDE_DIR="$HOST_DEPS_PREFIX/include" \
    -DTREESITTER_LIBRARY="$HOST_DEPS_PREFIX/lib/libtree-sitter.a" \
    -DUTF8PROC_INCLUDE_DIR="$HOST_DEPS_PREFIX/include" \
    -DUTF8PROC_LIBRARY="$HOST_DEPS_PREFIX/lib/libutf8proc.a" \
    -DUNIBILIUM_INCLUDE_DIR="$HOST_DEPS_PREFIX/include" \
    -DUNIBILIUM_LIBRARY="$HOST_DEPS_PREFIX/lib/libunibilium.a" \
    -DLUA_PRG="$HOST_DEPS_PREFIX/bin/luajit" \
    -DLUA_GEN_PRG="$HOST_DEPS_PREFIX/bin/luajit" \
    -DUSE_BUNDLED_LUAROCKS=ON
  cmake --build "$HOST_NVIM_BUILD"
  require_file "$HOST_NVIM_BUILD/bin/nvim"
  require_file "$HOST_NVIM_BUILD/lib/libnlua0.so"

  step "Applying Neovim v0.13.0 build patch series"
  python3 "$ROOT/patches/neovim/0.13.0/apply.py" "$NVIM_SRC"

  step "Preparing host sed compatibility"
  mkdir -p "$BUILD/host-tools"
  if [[ "$HOST_OS" == "FreeBSD" ]]; then
    # BSD sed requires an explicit backup suffix after -i; GNU sed does not.
    cat > "$BUILD/host-tools/sed" <<'PY'
#!/usr/bin/env python3
import os
import sys

args = []
for arg in sys.argv[1:]:
    args.extend(["-i", ""] if arg == "-i" else [arg])
os.execv("/usr/bin/sed", ["sed", *args])
PY
    chmod 755 "$BUILD/host-tools/sed"
  fi

  step "Building Android ARM64 dependencies"
  cmake -S "$NVIM_SRC/cmake.deps" -B "$DEPS_BUILD" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$toolchain" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$MIN_API" \
    -DDEPS_C_COMPILER="$ANDROID_CLANG_WRAPPER" \
    -DUSE_BUNDLED_LUAJIT=OFF \
    -DUSE_BUNDLED_LUA=ON \
    -DCMAKE_BUILD_TYPE=Release
  PATH="$BUILD/host-tools:$PATH" cmake --build "$DEPS_BUILD"
  require_file "$DEPS_PREFIX/include/lua.h"
  require_file "$DEPS_PREFIX/lib/liblua.a"
  require_file "$DEPS_PREFIX/include/uv.h"
  require_file "$DEPS_PREFIX/lib/libuv.a"
  require_file "$DEPS_PREFIX/include/luv/luv.h"
  require_file "$DEPS_PREFIX/lib/libluv.a"
  require_file "$DEPS_PREFIX/include/tree_sitter/api.h"
  require_file "$DEPS_PREFIX/lib/libtree-sitter.a"
  require_file "$DEPS_PREFIX/include/utf8proc.h"
  require_file "$DEPS_PREFIX/lib/libutf8proc.a"
  require_file "$DEPS_PREFIX/include/unibilium.h"
  require_file "$DEPS_PREFIX/lib/libunibilium.a"

  step "Building Android ARM64 Neovim"
  cmake -S "$NVIM_SRC" -B "$NVIM_BUILD" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$toolchain" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$MIN_API" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_PREFIX_PATH="$DEPS_PREFIX" \
    -DLUV_INCLUDE_DIR="$DEPS_PREFIX/include" \
    -DLUV_LIBRARY="$DEPS_PREFIX/lib/libluv.a" \
    -DLIBUV_INCLUDE_DIR="$DEPS_PREFIX/include" \
    -DLIBUV_LIBRARY="$DEPS_PREFIX/lib/libuv.a" \
    -DTREESITTER_INCLUDE_DIR="$DEPS_PREFIX/include" \
    -DTREESITTER_LIBRARY="$DEPS_PREFIX/lib/libtree-sitter.a" \
    -DUTF8PROC_INCLUDE_DIR="$DEPS_PREFIX/include" \
    -DUTF8PROC_LIBRARY="$DEPS_PREFIX/lib/libutf8proc.a" \
    -DUNIBILIUM_INCLUDE_DIR="$DEPS_PREFIX/include" \
    -DUNIBILIUM_LIBRARY="$DEPS_PREFIX/lib/libunibilium.a" \
    -DENABLE_LIBINTL=OFF \
    -DPREFER_LUA=ON \
    -DLUA_INCLUDE_DIR="$DEPS_PREFIX/include" \
    -DLUA_LIBRARY="$DEPS_PREFIX/lib/liblua.a" \
    -DLUA_LIBRARIES="$DEPS_PREFIX/lib/liblua.a" \
    -DLUA_PRG="$HOST_DEPS_PREFIX/bin/luajit" \
    -DLUA_GEN_PRG="$HOST_DEPS_PREFIX/bin/luajit" \
    -DNLUA0_HOST_PRG="$HOST_NVIM_BUILD/lib/libnlua0.so" \
    -DNVIM_HOST_PRG="$HOST_NVIM_BUILD/bin/nvim" \
    -DCOMPILE_LUA=OFF
  cmake --build "$NVIM_BUILD"

  require_file "$NVIM_BUILD/bin/nvim"
  require_file "$NVIM_SRC/runtime/doc/help.txt"
}

build_bridge() {
  step "Building JNI bridge"
  cmake -S "$ROOT/native" -B "$BUILD/native" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK_TOOLCHAIN_WRAPPER" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$MIN_API" \
    -DCMAKE_BUILD_TYPE=Release
  cmake --build "$BUILD/native"
  require_file "$BUILD/native/libnvim_android.so"
}

prepare_assets() {
  step "Preparing application assets"
  rm -rf "$ASSETS" "$APK_EXTRA"
  mkdir -p "$ASSETS/neovim" "$APK_EXTRA/lib/$ABI"
  cp -R "$NVIM_SRC/runtime" "$ASSETS/neovim/runtime"
  mkdir -p "$ASSETS/neovim"
  cp "$ROOT/runtime/nvim_android_clipboard.lua" "$ASSETS/neovim/clipboard.lua"
  cp "$NVIM_BUILD/bin/nvim" "$APK_EXTRA/lib/$ABI/libnvim.so"
  cp "$BUILD/native/libnvim_android.so" "$APK_EXTRA/lib/$ABI/"
  chmod 755 "$APK_EXTRA/lib/$ABI/libnvim.so"
}

compile_java() {
  step "Compiling Java and converting to DEX"
  rm -rf "$CLASSES" "$DEX"
  mkdir -p "$CLASSES" "$DEX"
  local sources=()
  while IFS= read -r -d '' f; do sources+=("$f"); done < <(
    find "$ROOT/src" -type f -name '*.java' -print0
  )
  (("${#sources[@]}" > 0)) || die "No Java sources found"
  javac --release 8 -Xlint:-options -encoding UTF-8 \
    -classpath "$ANDROID_JAR" -d "$CLASSES" "${sources[@]}"
  local classes=()
  while IFS= read -r -d '' f; do classes+=("$f"); done < <(
    find "$CLASSES" -type f -name '*.class' -print0
  )
  java -cp "$D8_JAR" com.android.tools.r8.D8 \
    --lib "$ANDROID_JAR" --min-api "$MIN_API" --output "$DEX" "${classes[@]}"
  require_file "$DEX/classes.dex"
}

package_apk() {
  step "Packaging, aligning and signing APK"
  local compiled_resources="$BUILD/resources.zip"
  "$AAPT2" compile --dir "$ROOT/res" -o "$compiled_resources"
  "$AAPT2" link -o "$UNSIGNED" \
    --manifest "$ROOT/AndroidManifest.xml" \
    -I "$ANDROID_HOME/platforms/android-$API_LEVEL/android.jar" \
    -R "$compiled_resources" \
    --auto-add-overlay \
    -A "$ASSETS" --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"
  (cd "$DEX" && zip -q "$UNSIGNED" classes.dex)
  (cd "$APK_EXTRA" && zip -q -r "$UNSIGNED" lib)
  "$ZIPALIGN" -f -v 4 "$UNSIGNED" "$ALIGNED"
  "$ZIPALIGN" -c -v 4 "$ALIGNED"
  local signing_args=()
  if [[ -n "${ANDROID_KEYSTORE_PASSWORD:-}" ]]; then
    signing_args+=(--ks-pass env:ANDROID_KEYSTORE_PASSWORD)
  fi
  if [[ -n "${ANDROID_KEY_PASSWORD:-}" ]]; then
    signing_args+=(--key-pass env:ANDROID_KEY_PASSWORD)
  fi
  "$LINUX_BASH" "$APKSIGNER" sign --ks "$KEYSTORE" \
    --ks-key-alias nvim "${signing_args[@]}" --out "$SIGNED" "$ALIGNED"
  "$LINUX_BASH" "$APKSIGNER" verify --verbose "$SIGNED"
  require_file "$SIGNED"
}

summary_and_serve() {
  step "Neovim Android $VERSION_NAME build complete"
  printf 'APK: %s\n' "$SIGNED"
  printf 'Size: '; du -h "$SIGNED" | awk '{print $1}'
  printf 'SHA-256: '; sha256_file "$SIGNED"
  if [[ "$SERVE_AFTER_BUILD" != "1" ]]; then
    printf '\n'
    return 0
  fi
  printf '\nOpen http://<PC-IP>:%s/ on your phone.\n' "$SERVER_PORT"
  printf 'Press Ctrl+C to stop the server.\n'
  exec python3 -m http.server "$SERVER_PORT" --bind 0.0.0.0 --directory "$BUILD"
}

main() {
  if [[ "${1:-}" == "--no-serve" ]]; then
    SERVE_AFTER_BUILD=0
    shift
  fi
  (( "$#" == 0 )) || die "Usage: ./build.sh [--no-serve]"
  check_host
  fetch_nvim
  prepare_ndk
  build_neovim
  build_bridge
  prepare_assets
  compile_java
  package_apk
  summary_and_serve
}
main "$@"
