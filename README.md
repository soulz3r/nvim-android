# Neovim Android

A native Android host for Neovim. The app packages Neovim 0.13.0 for `arm64-v8a`, launches the real Neovim executable as an embedded process, and attaches an Android Canvas UI through Neovim's MessagePack-RPC line-grid, multigrid, popup-menu and command-line UI protocols. Android IME, hardware keys, clipboard and document access are integrated with the editor.

## Current implementation

- Uses the original Neovim mark as the Android launcher icon, with attribution under CC BY 3.0.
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
- Sends tap, long-press drag, and swipe-wheel input through Neovim's `nvim_input_mouse()` API using screen-grid coordinates for Neovim-managed floating-window composition. Mouse support defaults to `a` only when the user's configuration has not explicitly set the `mouse` option; explicit user choices are preserved.
- Processes every argument tuple in batched redraw events and redraws completed frames at Neovim's `flush` boundary.
- Resizes Neovim's UI when the available Android view size changes, including when the soft keyboard appears.
- Forwards Android window focus changes through Neovim's `nvim_ui_set_focus()` API.
- Installs the bundled runtime into a staging directory, records its version, and avoids unpacking it again on every launch.
- Requests the Android system keyboard on startup, focus regain and resume; forwards Android window-focus changes to Neovim; maps the first Android Back press to Escape and a deliberate second press to app exit.
- Builds, aligns, signs and verifies the APK, then starts a local HTTP download server.

## Current UI scope

This is a real embedded Neovim UI, not a terminal emulator and not a screenshot of the splash screen. Neovim owns the editor state and emits screen-grid events; Android draws those cells.

The renderer supports the global grid plus basic multigrid composition for normal and floating windows, fractional Neovim-managed float positions, 24-bit colors, common text attributes, Neovim block/vertical/horizontal cursor shapes with blink timing and a contrast outline, external command-line and popup-menu overlays, nested command-line prompts, tap-to-position, long-press drag selection, and vertical swipe scrolling. A Termux-inspired floating selection toolbar provides Copy, Paste, Select all, and More actions. The rendered `cmdline_block` output (including `:messages`) has its own selectable text range, visible highlighting, draggable endpoints, and direct Android clipboard copy. It renders completed redraw batches at the `flush` boundary and handles Neovim's zero-argument busy, popup-hide, command-line-block-hide and mouse-mode events. This is not yet a complete Neovim GUI: complex Unicode shaping, advanced floating-window blending and borders, detailed popup/cmdline highlight styling, and full accessibility remain unfinished. The app stores Neovim configuration, data, state and cache under its private application files directory. Documents are opened from Android Files or another app using Open with, Edit, or Share. Neovim edits a private working copy and changes are synced back only when the source grants write permission; there is no in-app file browser or general shared-storage filesystem.

## Private Unix environment

The app provisions a private environment under its Android files directory. Each environment has a generated storage ID, a display name, and its own `PREFIX`, `HOME`, and `TMPDIR`. The Android package ID remains `com.soulz3r.nvim`; it is not the Unix environment name.

First launch asks the user to name the initial environment. The current release deliberately provisions one environment until the custom bootstrap and package lifecycle are proven. RuntimeManager owns its filesystem initialization and constructs the complete environment passed to the native launcher; it migrates the previous HOME without overwriting existing data. The native Neovim process receives the selected environment paths and a PATH containing only `$PREFIX/bin`; Android system tools are invoked by absolute path. This is filesystem scaffolding only; it does not yet install packages or provide a shell.

See [private runtime filesystem](docs/runtime-filesystem.md) and [Termux runtime architecture](docs/termux-runtime.md) for the storage model and package-build constraints. The Termux package source can be fetched separately with:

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

When successful, the script serves the build directory on port 8000. Open `http://<FreeBSD-host-IP>:8000/` on the phone and install `nvim-android-0.0.2.apk`. Press Ctrl+C in the server terminal to stop it.

## Android compatibility

The minimum supported Android version is Android 9 (API 28). The native runtime uses `posix_spawn`, which is available from API 28; this also covers libuv's `getifaddrs` requirement (API 24). The target SDK remains API 36.

## Architecture

- `src/com/soulz3r/nvim/MainActivity.java`: app lifecycle, Neovim process startup, document-intent import/save-back, clipboard synchronization, RPC output callback and keyboard visibility.
- `src/com/soulz3r/nvim/RuntimeManager.java`: single-environment initialization, validated metadata, locked HOME migration, and the complete child-process environment contract.
- `src/com/soulz3r/nvim/NvimInputView.java`: incremental MessagePack decoder, Neovim grid model, Canvas renderer, Android IME/key mapping, touch-to-mouse conversion, and selection/clipboard interactions. This class is intentionally identified as a modularization target after v0.0.2 is device-validated.
- `native/jni/bridge.c`: starts/stops Neovim, applies RuntimeManager's environment overrides, streams RPC output to Java, and sends UI attach, focus, resize, mouse and input requests.
- `native/jni/runtime_env.c`: validates environment overrides, removes inherited duplicates, and builds the exact environment passed to `posix_spawn`.
- `native/CMakeLists.txt`: Android NDK build for the JNI library.
- `scripts/fetch-neovim.sh`: fetches the pinned upstream release.
- `build.sh`: host and Android builds, APK packaging, signing and local HTTP server.

## Validation

The v0.0.2 core application was previously installed and checked on a physical Android device. The current branch tip includes later RuntimeManager/JNI, selection-toolbar, and command-output-selection changes that have passed source compilation and CI but still require a fresh device smoke test. In particular, verify ordinary-buffer selection, `:messages` selection and clipboard copying, document write-back, and run `tests/runtime-child-env.lua` from the updated installation. Do not treat CI as physical-device validation. The custom package bootstrap and Android 10+ executable compatibility layer remain separate gates before package installation is supported.
