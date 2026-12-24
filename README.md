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
- Fits the editor font to the available Android view so the native Neovim intro has at least 50 columns and 21 rows when the display permits; resizes Neovim's UI when the view changes, including when the soft keyboard appears.
- Forwards Android window focus changes through Neovim's `nvim_ui_set_focus()` API.
- Installs the bundled runtime into a staging directory, records its version, and avoids unpacking it again on every launch.
- Keeps the Android system IME connected to the editor but does not force it open at launch. The Neovim intro is shown first; the first ordinary tap opens the keyboard. Android window-focus changes are forwarded to Neovim, and the first Android Back press maps to Escape while a deliberate second press exits the app.
- Builds, aligns, signs and verifies the APK, then starts a local HTTP download server.

## Current UI scope

This is a real embedded Neovim UI, not a terminal emulator and not a screenshot of the splash screen. Neovim owns the editor state and emits screen-grid events; Android draws those cells.

The renderer supports the global grid plus basic multigrid composition for normal and floating windows, fractional Neovim-managed float positions, 24-bit colors, common text attributes, Neovim block/vertical/horizontal cursor shapes with blink timing and a contrast outline, external command-line and popup-menu overlays, nested command-line prompts, tap-to-position, long-press drag selection, and vertical swipe scrolling. A top-anchored contextual selection toolbar appears as soon as a long-press selects text, with Copy, Paste, Select all, and More actions. It uses Android's primary contextual action mode rather than the floating toolbar implicated in recent Android selection-toolbar regressions. The rendered `cmdline_block` output (including `:messages`) has an Android-side selection implementation with visible highlighting, draggable endpoints, and direct clipboard copy. Its end-to-end behavior, especially Select all in `:messages`, remains a device-validation item tracked in [issue #4](https://github.com/soulz3r/nvim-android/issues/4); it is not considered verified yet. It renders completed redraw batches at the `flush` boundary and handles Neovim's zero-argument busy, popup-hide, command-line-block-hide and mouse-mode events. This is not yet a complete Neovim GUI: complex Unicode shaping, advanced floating-window blending and borders, detailed popup/cmdline highlight styling, and full accessibility remain unfinished. The APK does not bundle Tree-sitter grammar parser binaries, so the local Neovim runtime patch makes its built-in Lua, query, Markdown, and help filetype plugins degrade gracefully when a parser is absent. Parser-backed highlighting and parser-dependent help/Markdown features require installing the corresponding grammar. The app stores Neovim configuration, data, state and cache under its private application files directory. Documents can be opened from Android Files or another app using Open with, Edit, or Share; Neovim edits a private working copy and syncs changes back only when the source grants write permission. On Android 11+, users may optionally grant All files access to let Neovim's built-in `dir.lua` browse direct paths such as `/sdcard/`; without it, Android scoped storage restricts direct filesystem enumeration. The permission is opt-in and can be enabled later under Settings > Apps > Neovim > All files access. Android's `Android/data` app-private directories remain inaccessible.

## Private Unix environment

The app provisions a private environment under its Android files directory. Each environment has a generated storage ID, a display name, and its own `PREFIX`, `HOME`, and `TMPDIR`. The Android package ID remains `com.soulz3r.nvim`; it is not the Unix environment name.

First launch asks the user to name the initial environment. The current release deliberately provisions one environment until the custom bootstrap and package lifecycle are proven. RuntimeManager owns its filesystem initialization and constructs the complete environment passed to the native launcher; it migrates the previous HOME without overwriting existing data. The native Neovim process receives the selected environment paths and a PATH containing only `$PREFIX/bin`; Android system tools are invoked by absolute path. This is filesystem scaffolding only; it does not yet install packages or provide a shell.

See [private runtime filesystem](docs/runtime-filesystem.md) and [Termux runtime architecture](docs/termux-runtime.md) for the storage model and package-build constraints. The Termux package source can be fetched separately with:

```sh
./scripts/fetch-termux-packages.sh
```

This fetches a pinned upstream source checkout for inspection. It is not part of the APK build and does not imply that packages can be installed or executed. The custom-prefix identity overlay is applied separately and has its own tests:

```sh
python3 patches/termux-packages/748c1b7b6880b576b095830d0bdfb9790f107141/apply.py \
  third_party/termux-packages
```

That overlay only patches the upstream application ID and the rootfs subdirectory. The bootstrap format, Android path identity, linker-backed execution, and child-process behavior are still unproven.

## Host requirements

The complete APK build supports FreeBSD with 64-bit Linuxulator and native Linux x86_64. FreeBSD remains the primary local development host; Linux CI runs the same build script to provide an independent, reproducible APK build. No Android Studio, Gradle, desktop environment, or local VM is required.

On FreeBSD, the Android NDK Linux host tools execute through Linuxulator. Use FreeBSD Bash, Git, CMake, Ninja, Java/JDK, zip, unzip, Python 3, Android SDK Platform 36, the project's extracted Build Tools, and a debug keystore. On Linux, use the standard Android SDK layout with Platform 36, Build Tools 36.0.0, and NDK 27.2.12479018, plus the same native build tools.

The script defaults to the existing FreeBSD SDK layout or the standard Linux SDK layout. `ANDROID_HOME`, `ANDROID_NDK_HOME`, `ANDROID_BUILD_TOOLS`, `LINUX_BASH`, and `SERVER_PORT` can be overridden. FreeBSD downloads use `fetch`; Linux downloads use `curl`. For non-interactive signing, set `ANDROID_KEYSTORE_PASSWORD` and `ANDROID_KEY_PASSWORD`; the signing tool reads them from environment variables. When either is unset, local builds retain the normal interactive prompt. Do not commit passwords or release keystores.

## Build

From the repository root:

```sh
chmod +x build.sh
./build.sh
```

The first build downloads the NDK and Neovim source and compiles Neovim's dependencies. It requires network access and can take a while. Existing build caches are retained between retries unless the Android dependency configuration changes.

When successful, the script serves the build directory on port 8000. Open `http://<host-IP>:8000/` on the phone and install `nvim-android-0.0.3.apk`. Use `./build.sh --no-serve` in CI or when you only want the signed APK without starting the download server. Press Ctrl+C in the server terminal to stop the server.

## Shared storage access

The app's normal private runtime and Android document-intent workflow do not require broad storage permission. Direct Neovim filesystem access to arbitrary shared-storage paths (for example `/sdcard/`) on Android 11+ requires the user to enable `MANAGE_EXTERNAL_STORAGE` in system settings. This is optional, disclosed in an in-app prompt, and used so Neovim's `vim.uv.fs_scandir()` and ordinary file operations can work with real filesystem paths. Android restricts this permission to appropriate file-management/document-management use cases; a Google Play release would require a policy review and approval. Android continues to protect other apps' private `Android/data` directories.

## Android compatibility

The minimum supported Android version is Android 9 (API 28). The native runtime uses `posix_spawn`, which is available from API 28; this also covers libuv's `getifaddrs` requirement (API 24). The target SDK remains API 36.

## Architecture

- `src/com/soulz3r/nvim/MainActivity.java`: app lifecycle, Neovim process startup, document-intent import/save-back, clipboard synchronization, RPC output callback and keyboard visibility.
- `src/com/soulz3r/nvim/RuntimeManager.java`: single-environment initialization, validated metadata, locked HOME migration, and the complete child-process environment contract.
- `src/com/soulz3r/nvim/NvimInputView.java`: incremental MessagePack decoder, Neovim grid model, Canvas renderer, Android IME/key mapping, touch-to-mouse conversion, and selection/clipboard interactions. This class is intentionally identified as a modularization target after v0.0.3 is device-validated.
- `native/jni/bridge.c`: starts/stops Neovim, applies RuntimeManager's environment overrides, streams RPC output to Java, and sends UI attach, focus, resize, mouse and input requests.
- `native/jni/runtime_env.c`: validates environment overrides, removes inherited duplicates, and builds the exact environment passed to `posix_spawn`.
- `native/CMakeLists.txt`: Android NDK build for the JNI library.
- `scripts/fetch-neovim.sh`: fetches the pinned upstream release.
- `build.sh`: host and Android builds, APK packaging, signing and local HTTP server.

## Validation

The Android integration workflow and full Linux APK build passed on the previous branch tip. The touch-toolbar and missing-parser fixes added after that validation must pass CI and a fresh physical-device build before release.

The v0.0.2 core application was previously installed and checked on a physical Android device. The current branch tip includes later RuntimeManager/JNI, selection-toolbar, and command-output-selection changes that have passed source compilation and CI but still require a fresh device smoke test. In particular, verify ordinary-buffer and `:messages` selection/clipboard, shared-storage browsing after granting All files access, document write-back, and run `tests/runtime-child-env.lua` plus `tests/runtime-filetype-fallback.lua` from the updated installation. Do not treat CI as physical-device validation. The custom package bootstrap and Android 10+ executable compatibility layer remain separate gates before package installation is supported.
