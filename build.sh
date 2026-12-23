#!/usr/local/bin/bash

set -Eeuo pipefail

# ============================================================
# Configuration
# ============================================================

ANDROID_HOME="${ANDROID_HOME:-$HOME/Android}"

API_LEVEL=36
MIN_API=23

VERSION_CODE=1
VERSION_NAME="0.1.0"

PACKAGE_NAME="com.soulz3r.nvim"
KEY_ALIAS="nvim"

SERVER_PORT="${SERVER_PORT:-8000}"

BUILD_TOOLS="$ANDROID_HOME/downloads/build-tools-temp/android-16"
PLATFORM="$ANDROID_HOME/platforms/android-$API_LEVEL"

ANDROID_JAR="$PLATFORM/android.jar"

AAPT2="$BUILD_TOOLS/aapt2"
D8_JAR="$BUILD_TOOLS/lib/d8.jar"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

LINUX_BASH="/compat/linux/bin/bash"

KEYSTORE="$ANDROID_HOME/keystores/nvim-debug.jks"

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"

SRC="$ROOT/src"
MANIFEST="$ROOT/AndroidManifest.xml"

BUILD="$ROOT/build"

CLASSES="$BUILD/classes"
DEX="$BUILD/dex"

UNSIGNED="$BUILD/unsigned.apk"
ALIGNED="$BUILD/aligned.apk"
SIGNED="$BUILD/nvim-debug.apk"

JAVA_SOURCES=()
CLASS_FILES=()
DEX_ENTRIES=()


# ============================================================
# Error handling
# ============================================================

on_error() {
    local line="${1:-unknown}"
    local status="${2:-1}"

    trap - ERR

    printf '\n[ERROR] Build failed at line %s (exit %s)\n' \
        "$line" "$status" >&2

    exit "$status"
}

trap 'on_error "$LINENO" "$?"' ERR


# ============================================================
# Output helpers
# ============================================================

step() {
    printf '\n==> %s\n' "$1"
}

info() {
    printf '[INFO] %s\n' "$1"
}

warn() {
    printf '[WARN] %s\n' "$1" >&2
}

die() {
    printf '\n[ERROR] %s\n' "$1" >&2
    exit 1
}


# ============================================================
# Validation helpers
# ============================================================

check_command() {
    command -v "$1" >/dev/null 2>&1 ||
        die "Required command not found: $1"
}

check_file() {
    [[ -f "$1" ]] ||
        die "Required file not found: $1"
}

check_executable() {
    [[ -x "$1" ]] ||
        die "Required executable not found or not executable: $1"
}


# ============================================================
# Check build environment
# ============================================================

check_environment() {
    step "Checking build environment"

    check_command javac
    check_command java
    check_command keytool
    check_command zip
    check_command find
    check_command python3
    check_command sha256

    check_file "$ANDROID_JAR"
    check_file "$D8_JAR"
    check_file "$APKSIGNER"
    check_file "$MANIFEST"
    check_file "$KEYSTORE"

    check_executable "$AAPT2"
    check_executable "$ZIPALIGN"
    check_executable "$LINUX_BASH"

    [[ -d "$SRC" ]] ||
        die "Java source directory not found: $SRC"

    info "Android API: $API_LEVEL"
    info "Minimum API: $MIN_API"
    info "Package: $PACKAGE_NAME"
    info "Build tools: $BUILD_TOOLS"
}


# ============================================================
# Clean previous build
# ============================================================

clean_build() {
    step "Cleaning previous build"

    rm -rf \
        "$CLASSES" \
        "$DEX" \
        "$UNSIGNED" \
        "$ALIGNED" \
        "$SIGNED"

    mkdir -p "$CLASSES" "$DEX"

    info "Build directories prepared"
}


# ============================================================
# Find Java sources
# ============================================================

collect_java_sources() {
    JAVA_SOURCES=()

    while IFS= read -r -d '' file; do
        JAVA_SOURCES+=("$file")
    done < <(
        find "$SRC" -type f -name '*.java' -print0
    )

    ((${#JAVA_SOURCES[@]} > 0)) ||
        die "No Java source files found in $SRC"

    info "Found ${#JAVA_SOURCES[@]} Java source file(s)"
}


# ============================================================
# Compile Java
# ============================================================

compile_java() {
    step "Compiling Java sources"

    collect_java_sources

    javac \
        --release 8 \
        -Xlint:-options \
        -encoding UTF-8 \
        -classpath "$ANDROID_JAR" \
        -d "$CLASSES" \
        "${JAVA_SOURCES[@]}"

    info "Java compilation completed"
}


# ============================================================
# Convert Java classes to DEX
# ============================================================

compile_dex() {
    step "Converting classes to DEX"

    CLASS_FILES=()

    while IFS= read -r -d '' file; do
        CLASS_FILES+=("$file")
    done < <(
        find "$CLASSES" -type f -name '*.class' -print0
    )

    ((${#CLASS_FILES[@]} > 0)) ||
        die "No compiled Java class files found"

    java -cp "$D8_JAR" \
        com.android.tools.r8.D8 \
        --lib "$ANDROID_JAR" \
        --min-api "$MIN_API" \
        --output "$DEX" \
        "${CLASS_FILES[@]}"

    local dex_count=0

    while IFS= read -r -d '' file; do
        ((dex_count += 1))
    done < <(
        find "$DEX" -type f -name '*.dex' -print0
    )

    ((dex_count > 0)) ||
        die "D8 did not generate any DEX files"

    info "Generated $dex_count DEX file(s)"
}


# ============================================================
# Link Android manifest and resources
# ============================================================

link_apk() {
    step "Linking Android manifest"

    "$AAPT2" link \
        -o "$UNSIGNED" \
        --manifest "$MANIFEST" \
        -I "$ANDROID_JAR" \
        --version-code "$VERSION_CODE" \
        --version-name "$VERSION_NAME"

    check_file "$UNSIGNED"

    info "Base APK created"
}


# ============================================================
# Add DEX files to APK
# ============================================================

package_dex() {
    step "Adding DEX files to APK"

    DEX_ENTRIES=()

    while IFS= read -r -d '' file; do
        DEX_ENTRIES+=("${file##*/}")
    done < <(
        find "$DEX" -type f -name '*.dex' -print0
    )

    ((${#DEX_ENTRIES[@]} > 0)) ||
        die "No DEX files available for packaging"

    (
        cd "$DEX"

        zip -q "$UNSIGNED" "${DEX_ENTRIES[@]}"
    )

    info "DEX files packaged"
}


# ============================================================
# Align APK
# ============================================================

align_apk() {
    step "Aligning APK"

    "$ZIPALIGN" \
        -f \
        -v \
        4 \
        "$UNSIGNED" \
        "$ALIGNED"

    "$ZIPALIGN" -c -v 4 "$ALIGNED"

    check_file "$ALIGNED"

    info "APK alignment completed"
}


# ============================================================
# Sign APK
# ============================================================

sign_apk() {
    step "Signing APK"

    "$LINUX_BASH" "$APKSIGNER" sign \
        --ks "$KEYSTORE" \
        --ks-key-alias "$KEY_ALIAS" \
        --out "$SIGNED" \
        "$ALIGNED"

    check_file "$SIGNED"

    info "APK signing completed"
}


# ============================================================
# Verify APK signature
# ============================================================

verify_apk() {
    step "Verifying APK"

    "$LINUX_BASH" "$APKSIGNER" verify \
        --verbose \
        --print-certs \
        "$SIGNED"

    info "APK signature is valid"
}


# ============================================================
# Build summary
# ============================================================

build_summary() {
    step "Build completed"

    printf '\n'
    printf 'APK:     %s\n' "$SIGNED"
    printf 'Package: %s\n' "$PACKAGE_NAME"
    printf 'Version: %s\n' "$VERSION_NAME"
    printf 'Size:    '

    du -h "$SIGNED" | awk '{print $1}'

    printf '\nSHA-256:\n'
    sha256 "$SIGNED"

    printf '\n'
}


# ============================================================
# Start APK download server
# ============================================================

serve_apk() {
    step "Starting APK download server"

    info "Serving directory: $BUILD"
    info "Port: $SERVER_PORT"
    info "Open http://<YOUR-PC-IP>:$SERVER_PORT/ on your phone"
    info "Press Ctrl+C to stop the server."

    printf '\n'

    # Replace this script process with Python.
    # Ctrl+C stops the server and returns to the original shell.
    exec python3 -m http.server "$SERVER_PORT" \
        --bind 0.0.0.0 \
        --directory "$BUILD"
}


# ============================================================
# Main build pipeline
# ============================================================

main() {
    check_environment

    clean_build

    compile_java
    compile_dex

    link_apk
    package_dex

    align_apk
    sign_apk
    verify_apk

    build_summary

    serve_apk
}

main "$@"
