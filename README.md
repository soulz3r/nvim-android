# Neovim Android

A minimal native Android host for Neovim. The first milestone packages Neovim 0.13.0 for arm64-v8a, launches it with --embed, and verifies a MessagePack-RPC request from a JNI C bridge.

## 0.0.1 scope

- Fetches the pinned Neovim v0.13.0 source.
- Builds host-side Neovim generators first, then cross-compiles Neovim and its bundled dependencies for Android ARM64. This follows Neovim's documented cross-compilation requirement for host tools.
- Builds a small JNI library in C.
- Packages the Neovim PIE executable as libnvim.so in the APK native-library directory and the runtime as assets.
- Starts nvim --embed from Android's APK-extracted native-library directory (app-private writable files are not used for executable code).
- Sends nvim_get_api_info and checks the MessagePack-RPC response.
- Builds, aligns, signs and verifies the APK, then starts a download server.

This is an engine/bootstrap milestone, not the editor GUI yet. It does not attach a Neovim UI, render the grid, or provide keyboard input. Those are subsequent milestones.

## Host requirements

The build is intended for FreeBSD with 64-bit Linuxulator enabled. The Android NDK Linux host tools must execute through Linuxulator. No VM, Android Studio, Gradle, or Linux desktop environment is used.

Expected existing tools: FreeBSD Bash, Git, CMake, Ninja, Java/JDK, zip, unzip and Python 3; Android SDK Platform 36 at $HOME/Android/platforms/android-36; Android Build Tools extracted at $HOME/Android/downloads/build-tools-temp/android-16; debug key at $HOME/Android/keystores/nvim-debug.jks with alias nvim; and a working Linuxulator runtime.

The script downloads Android NDK r27c on its first run. ANDROID_HOME, ANDROID_NDK_HOME and SERVER_PORT can be overridden.

## Build

From the repository root, run chmod +x build.sh && ./build.sh.

The first build downloads the NDK and Neovim source and compiles Neovim's dependencies. It requires network access and can take a while.

When successful, the script serves the build directory on port 8000. Open http://<FreeBSD-host-IP>:8000/ on the phone and install nvim-android-0.0.1.apk. Press Ctrl+C in the server terminal to stop it.

## Architecture

- src/com/soulz3r/nvim/MainActivity.java: Android bootstrap and asset extraction.
- native/jni/bridge.c: starts/stops Neovim and performs the initial RPC handshake.
- native/CMakeLists.txt: Android NDK build for the JNI library.
- scripts/fetch-neovim.sh: fetches the pinned upstream release.
- build.sh: native build, APK packaging, signing and local HTTP server.

## Validation status

This implementation has been committed but has not yet been executed on the user's FreeBSD host or installed on an Android device. The upstream cross-build and Android execution policy for the extracted Neovim executable must be verified before calling 0.0.1 device-tested.