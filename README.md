# Neovim Android

A minimal native Android host for Neovim. The 0.0.1 milestone packages Neovim 0.13.0 for arm64-v8a, launches it with `--embed`, and verifies a MessagePack-RPC connection from a JNI C bridge.

## Current scope

- Fetches the pinned Neovim v0.13.0 source.
- Builds host-side Neovim generators, then cross-compiles Neovim and its bundled dependencies for Android ARM64.
- Packages the Neovim executable and runtime inside the APK.
- Starts Neovim with `--embed` and connects through MessagePack RPC.
- Opens the Android system keyboard automatically when the app starts or regains focus.
- Uses an Android input connection for soft-keyboard text and composition, and maps physical keyboard keys to Neovim key notation.
- Sends input using the `nvim_input` RPC method. The native bridge drains RPC replies so the pipe cannot fill before the grid renderer exists.
- Builds, aligns, signs and verifies the APK, then starts a download server.

The current screen is an input/bootstrap surface, not the final editor. It does not yet render Neovim's screen grid. Android or the active input method can still dismiss the keyboard; tapping the input surface, resuming the app, or regaining window focus requests it again.

## Host requirements

The build is intended for FreeBSD with 64-bit Linuxulator enabled. The Android NDK Linux host tools must execute through Linuxulator. No VM, Android Studio, Gradle, or Linux desktop environment is used.

Expected existing tools: FreeBSD Bash, Git, CMake, Ninja, Java/JDK, zip, unzip and Python 3; Android SDK Platform 36 at `$HOME/Android/platforms/android-36`; Android Build Tools extracted at `$HOME/Android/downloads/build-tools-temp/android-16`; debug key at `$HOME/Android/keystores/nvim-debug.jks` with alias `nvim`; and a working Linuxulator runtime.

The script downloads Android NDK r27c on its first run. `ANDROID_HOME`, `ANDROID_NDK_HOME` and `SERVER_PORT` can be overridden.

## Build

From the repository root, run:

```sh
chmod +x build.sh
./build.sh
```

The first build downloads the NDK and Neovim source and compiles Neovim's dependencies. It requires network access and can take a while.

When successful, it serves the build directory on port 8000. Open `http://<FreeBSD-host-IP>:8000/` on the phone and install `nvim-android-0.0.1.apk`. Press Ctrl+C in the server terminal to stop it.

## Android compatibility

The minimum supported Android version is Android 9 (API 28). The native runtime uses `posix_spawn`, which is available from API 28; this also covers libuv's `getifaddrs` requirement (API 24). The target SDK remains API 36.

## Architecture

- `src/com/soulz3r/nvim/MainActivity.java`: app lifecycle, startup and keyboard visibility.
- `src/com/soulz3r/nvim/NvimInputView.java`: Android IME input connection and physical-key mapping.
- `native/jni/bridge.c`: starts/stops Neovim, performs the RPC handshake, sends `nvim_input` requests and drains replies.
- `native/CMakeLists.txt`: Android NDK build for the JNI library.
- `scripts/fetch-neovim.sh`: fetches the pinned upstream release.
- `build.sh`: native build, APK packaging, signing and local HTTP server.

## Validation status

The keyboard integration is implemented but has not yet been compiled on the user's FreeBSD host or tested with the phone's active Android IME. The Neovim cross-build and Android executable launch path also remain unverified. The final grid renderer is a separate milestone.
