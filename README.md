# Neovim Android

A native Android host for Neovim. The app packages Neovim 0.13.0 for `arm64-v8a`, launches the real Neovim executable as an embedded process, and attaches an Android Canvas UI through Neovim's MessagePack-RPC line-grid, multigrid, popup-menu and command-line UI protocols. Android IME, hardware keys, clipboard and document access are integrated with the editor.

## Current implementation

- Builds and packages the pinned Neovim v0.13.0 executable and runtime for Android ARM64.
- Starts Neovim with `--embed` and a persistent app-private home directory. With no file argument, Neovim displays its own built-in intro/splash screen. The app uses normal Neovim startup configuration and ShaDa paths inside its private home.
- Attaches an Android UI with `nvim_ui_attach()`, line-grid/multigrid rendering, popup-menu events and external command-line events.
- Reads the MessagePack-RPC output stream on a native reader thread and forwards data to the Java UI.
- Decodes incremental MessagePack-RPC messages and renders Neovim grid updates with Android Canvas.
- Handles line-grid events plus basic multigrid window placement, floating-window composition order, fractional screen positions, visibility and grid lifecycle.
- Handles external popup-menu and command-line events with native Canvas overlays.
- Accepts Android `ACTION_VIEW`, `ACTION_EDIT` and `ACTION_SEND` document intents. It imports the selected file into a private working copy and syncs completed writes back only when the provider grants write access.
- Synchronizes Neovim clipboard registers with Android's `ClipboardManager` through the clipboard provider and private app storage; clipboard access uses Neovim's normal registers, not app buttons.
- Sends soft-keyboard text, live IME composition updates, deletion, enter/tab and physical keyboard keys directly to Neovim through `nvim_input()`.
- Uses the Android system keyboard and physical hardware keys directly. The editor occupies the full application content area without a floating shortcut toolbar or on-screen action buttons.
- Sends tap, long-press drag, and swipe-wheel input through Neovim's `nvim_input_mouse()` API using screen-grid coordinates for Neovim-managed floating-window composition, and respects Neovim mouse enable/disable events.
- Processes every argument tuple in batched redraw events and redraws completed frames at Neovim's `flush` boundary.
- Resizes Neovim's UI when the available Android view size changes, including when the soft keyboard appears.
- Forwards Android window focus changes through Neovim's `nvim_ui_set_focus()` API.
- Installs the bundled runtime into a staging directory, records its version, and avoids unpacking it again on every launch.
- Requests the Android system keyboard on startup, focus regain and resume; forwards Android window-focus changes to Neovim; maps the first Android Back press to Escape and a deliberate second press to app exit.
- Builds, aligns, signs and verifies the APK, then starts a local HTTP download server.

## Current UI scope

This is a real embedded Neovim UI, not a terminal emulator and not a screenshot of the splash screen. Neovim owns the editor state and emits screen-grid events; Android draws those cells.

The renderer supports the global grid plus basic multigrid composition for normal and floating windows, fractional Neovim-managed float positions, 24-bit colors, common text attributes, Neovim block/vertical/horizontal cursor shapes with blink timing and a contrast outline, external command-line and popup-menu overlays, nested command-line prompts, tap-to-position, long-press drag selection, and vertical swipe scrolling. It renders completed redraw batches at the `flush` boundary and handles Neovim's zero-argument busy, popup-hide, command-line-block-hide and mouse-mode events. This is not yet a complete Neovim GUI: complex Unicode shaping, advanced floating-window blending and borders, detailed popup/cmdline highlight styling, and full accessibility remain unfinished. The app stores Neovim configuration, data, state and cache under its private application files directory. Documents are opened from Android Files or another app using Open with, Edit, or Share. Neovim edits a private working copy and changes are synced back only when the source grants write permission; there is no in-app file browser or general shared-storage filesystem.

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

- `src/com/soulz3r/nvim/MainActivity.java`: app lifecycle, Neovim process startup, persistent private home, Android document-intent import/save-back, clipboard synchronization, RPC output callback and keyboard visibility.
- `src/com/soulz3r/nvim/NvimInputView.java`: incremental MessagePack decoder, Neovim grid model, Canvas renderer, Android IME/key mapping and touch-to-mouse conversion.
- `native/jni/bridge.c`: starts/stops Neovim, builds its private environment, streams RPC output to Java, and sends UI attach, focus, resize, mouse and input requests.
- `native/CMakeLists.txt`: Android NDK build for the JNI library.
- `scripts/fetch-neovim.sh`: fetches the pinned upstream release.
- `build.sh`: host and Android builds, APK packaging, signing and local HTTP server.

## Validation

The Neovim executable and initial input bootstrap were previously built and launched on the Android device. The current cursor renderer, fractional multigrid composition and screen-coordinate mouse routing, nested popup/cmdline overlays, toolbar removal, IME changes, clipboard bridge, document-intent import/save-back, runtime installer, and JNI lifecycle changes have **not** been built into a fresh APK or validated on-device. Static source review is not a substitute for that validation.
