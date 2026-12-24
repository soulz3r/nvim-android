# Neovim Android

A native Android host for Neovim. The app packages Neovim 0.13.0 for `arm64-v8a`, launches the real Neovim executable as an embedded process, and attaches an Android Canvas UI through Neovim's MessagePack-RPC line-grid, multigrid, popup-menu and command-line UI protocols. Android IME, hardware keys, clipboard and document access are integrated with the editor.

## Current implementation

- Builds and packages the pinned Neovim v0.13.0 executable and runtime for Android ARM64.
- Starts Neovim with `--embed` and a persistent app-private home directory. With no file argument, Neovim displays its own built-in intro/splash screen. The app uses normal Neovim startup configuration and ShaDa paths inside its private home.
- Attaches an Android UI with `nvim_ui_attach()`, line-grid/multigrid rendering, popup-menu events and external command-line events.
- Reads the MessagePack-RPC output stream on a native reader thread and forwards data to the Java UI.
- Decodes incremental MessagePack-RPC messages and renders Neovim grid updates with Android Canvas.
- Handles line-grid events plus basic multigrid window placement, floating-window composition, visibility and grid lifecycle.
- Handles external popup-menu and command-line events with native Canvas overlays.
- Opens documents through Android's Storage Access Framework and watches the private working copy to save changes back to the selected document.
- Synchronizes Neovim clipboard registers with Android's `ClipboardManager`, including unnamed-plus yanks, paste, and shortcut-bar copy/paste actions.
- Sends soft-keyboard text, live IME composition updates, deletion, enter/tab and physical keyboard keys directly to Neovim through `nvim_input()`.
- Provides a compact shortcut row for Open, Save, Copy, Paste, Escape, Tab, Ctrl/Alt modifiers, navigation and delete keys while retaining the Android system keyboard.
- Sends tap, long-press drag, and swipe-wheel input through Neovim's `nvim_input_mouse()` API and enables Neovim mouse support by default.
- Processes every argument tuple in batched redraw events and redraws completed frames at Neovim's `flush` boundary.
- Resizes Neovim's UI when the available Android view size changes, including when the soft keyboard appears.
- Forwards Android window focus changes through Neovim's `nvim_ui_set_focus()` API.
- Installs the bundled runtime into a staging directory, records its version, and avoids unpacking it again on every launch.
- Requests the Android system keyboard on startup, focus regain and resume; forwards Android window-focus changes to Neovim; maps the first Android Back press to Escape and a deliberate second press to app exit.
- Builds, aligns, signs and verifies the APK, then starts a local HTTP download server.

## Current UI scope

This is a real embedded Neovim UI, not a terminal emulator and not a screenshot of the splash screen. Neovim owns the editor state and emits screen-grid events; Android draws those cells.

The renderer supports the global grid plus basic multigrid composition for normal and floating windows, 24-bit colors, basic text attributes, Neovim cursor shapes and cursor blinking when the UI reports cursor-style metadata, external command-line and popup-menu overlays, tap-to-position, long-press drag selection, and vertical swipe scrolling. It respects redraw ordering and waits for `flush` before presenting a completed frame. Folder/tree browsing, document-provider edge cases, advanced floating-window blending, rich clipboard metadata, and full highlight-aware command-line/popup-menu styling remain unfinished. The app stores Neovim's configuration, data, state and cache under its private application files directory. SAF support currently imports one selected document into a private working copy and syncs writes back; it does not provide folder browsing or a general shared-storage filesystem.

## Termux runtime direction

The planned Unix environment is based on the Termux package ecosystem, not the Termux terminal application. The app will own its Android UI and Neovim process while a separate runtime layer provides a private Unix prefix, bootstrap installation, and package management.

See [Termux runtime architecture](docs/termux-runtime.md) for the integration constraints and implementation plan. The Termux package source can be fetched separately with:

```sh
./scripts/fetch-termux-packages.sh
```

This fetches a pinned upstream source checkout for inspection. It is not yet part of the APK build and does not imply that Termux packages can already be installed or executed. The custom-prefix bootstrap, package repository, and Android execution environment still need to be implemented and validated.

## Host requirements

The build is intended for FreeBSD with 64-bit Linuxulator enabled. The Android NDK Linux host tools must execute through Linuxulator. No VM, Android Studio, Gradle, or Linux desktop environment is used.

Expected existing tools: FreeBSD Bash, Git, CMake, Ninja, Java/JDK, zip, unzip and Python 3; Android SDK Platform 36 at `$HOME/Android/platforms/android-36`; Android Build Tools extracted at `$HOME/Android/downloads/build-tools-temp/android-16`; debug key at `$HOME/Android/keystores/nvim-debug.jks` with alias `nvim`; and a working Linuxulator runtime.

The script downloads Android NDK r27c on its first run. `ANDROID_HOME`, `ANDROID_NDK_HOME` and `SERVER_PORT` can be overridden.

## Build

From the repository root:

```sh
chmod +x build.sh
./build.sh
```

The first build downloads the NDK and Neovim source and compiles Neovim's dependencies. It requires network access and can take a while. Existing build caches are retained between retries unless the Android dependency configuration changes.

When successful, the script serves the build directory on port 8000. Open `http://<FreeBSD-host-IP>:8000/` on the phone and install `nvim-android-0.0.1.apk`. Press Ctrl+C in the server terminal to stop it.

## Android compatibility

The minimum supported Android version is Android 9 (API 28). The native runtime uses `posix_spawn`, which is available from API 28; this also covers libuv's `getifaddrs` requirement (API 24). The target SDK remains API 36.

## Architecture

- `src/com/soulz3r/nvim/MainActivity.java`: app lifecycle, Neovim process startup, persistent private home, SAF document open/save-back, Android clipboard synchronization, RPC output callback and keyboard visibility.
- `src/com/soulz3r/nvim/NvimInputView.java`: incremental MessagePack decoder, Neovim grid model, Canvas renderer, Android IME/key mapping and touch-to-mouse conversion.
- `native/jni/bridge.c`: starts/stops Neovim, builds its private environment, streams RPC output to Java, and sends UI attach, focus, resize, mouse and input requests.
- `native/CMakeLists.txt`: Android NDK build for the JNI library.
- `scripts/fetch-neovim.sh`: fetches the pinned upstream release.
- `build.sh`: host and Android builds, APK packaging, signing and local HTTP server.

## Validation

The Neovim executable and original keyboard/input bootstrap were previously built and launched on the Android device. The current multigrid renderer, popup/cmdline overlays, keyboard toolbar and IME changes, clipboard bridge, SAF import/save-back, runtime installer, and native lifecycle changes have not yet been built into a fresh APK or validated on-device. Source review is not a substitute for that validation.
