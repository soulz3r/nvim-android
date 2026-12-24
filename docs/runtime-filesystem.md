# Private runtime filesystem

## Storage model

The Android package ID remains `com.soulz3r.nvim`. It identifies the Android application and its sandbox; it is not the name or path of a Unix environment.

All runtime environments live under the app-private files directory. Executables, libraries, and package databases will never be stored on shared storage.

```text
<app-files>/
├── systems/
│   ├── active-system
│   └── system-001/
│       ├── usr/                 # $PREFIX
│       │   ├── bin/
│       │   ├── etc/
│       │   ├── include/
│       │   ├── lib/
│       │   ├── libexec/
│       │   ├── share/
│       │   └── var/
│       ├── home/                # $HOME
│       │   ├── .config/
│       │   ├── .local/share/
│       │   ├── .local/state/
│       │   └── .cache/
│       ├── tmp/                 # $TMPDIR
│       └── metadata/
│           └── system.json
├── documents/                   # private SAF working copies
└── neovim/                      # bundled Neovim runtime assets
```

The initial environment has the stable internal ID `system-001`; the first-run setup dialog asks the user for its display name. A display name is metadata only and is never used as a path component. The current release intentionally provisions one environment only. Multiple environment creation and switching are deferred until a working bootstrap exists.

The `active-system` file contains only a validated system ID and is replaced atomically. Each `system.json` records a schema version, ID, display name, and timestamps. Malformed IDs, corrupted metadata, and unknown schema versions fail closed rather than being silently overwritten.

## Migration

On first initialization, RuntimeManager moves the previous `<app-files>/home` directory to `systems/system-001/home` using a same-filesystem atomic rename where supported. It does not overwrite an existing destination. If both old and new HOME directories exist, initialization stops with an explicit error rather than discarding either copy. Initialization is serialized with a process-wide lock and an app-private file lock.

The current Neovim runtime assets remain separate under `<app-files>/neovim/runtime`; they are not the future package prefix. SAF document working copies remain outside Unix HOME.

## Process environment

The RuntimeManager is the single source of truth for the Neovim process environment. It constructs the complete override list and passes it to the JNI launcher; the native layer only merges those overrides with the inherited Android process environment.

- `PREFIX=<system>/usr`
- `HOME=<system>/home`
- `TMPDIR=<system>/tmp`
- `PATH=$PREFIX/bin` (Android system tools are invoked by explicit system paths)
- `VIMRUNTIME` to the separately installed Neovim runtime
- XDG config, data, state, and cache directories below HOME
- `SHELL` uses prefix Bash when installed, otherwise Android's `/system/bin/sh`
- `TERMUX_APP__DATA_DIR` is taken from Android `ApplicationInfo.dataDir`, so `termux-exec` can recognize modern `/data/user/<id>/<package>` paths
- `TERMUX_APP__LEGACY_DATA_DIR` is exported only when `/data/data/<package>` is actually accessible
- `LD_PRELOAD` points to `$PREFIX/lib/libtermux-exec-ld-preload.so` only when the bootstrap has installed it; otherwise it is explicitly empty
- `LD_LIBRARY_PATH` is explicitly empty; packages must use the correct absolute `DT_RUNPATH`

The process inherits the Android app's remaining environment. Dynamic-library search paths are deliberately not overridden until the custom-prefix bootstrap and Android linker requirements are implemented and tested.

## Safety and lifecycle rules

- Runtime files stay in Android app-private storage, preserving executable permissions and Unix filesystem semantics.
- System IDs are generated internally and validated before path construction.
- Display names are trimmed, limited to 48 characters, and reject control characters and path separators.
- Metadata writes sync a temporary file before atomic replacement where supported.
- Only one environment is provisioned until the custom bootstrap and package lifecycle are proven.
- RuntimeManager serializes initialization across threads and processes.
- Shared documents continue to use Android's Storage Access Framework.

## Android executable policy

The app targets Android API 36. Android 10 and later prevent apps targeting API 29 or newer from directly executing arbitrary binaries in writable app-data directories because of the W^X policy. The bundled Neovim executable is packaged as an APK native library and extracted to the system-managed native-library directory. Future package binaries under the writable prefix require a validated `termux-exec` `system_linker_exec` compatibility path. `PATH` and `LD_LIBRARY_PATH` alone do not bypass this restriction. Bootstrap installation remains unsupported until the execution bridge is tested on-device.

Neovim child processes such as `jobstart()`, LSP servers, and formatters inherit Neovim's environment by default. RuntimeManager supplies the same `PREFIX`, `HOME`, `PATH`, `TMPDIR`, XDG paths, and `LD_PRELOAD` to the parent process. A job-specific `env` option may deliberately override individual values. This inheritance must be included in the first package-runtime smoke test.

## Child-process environment smoke test

Neovim child processes inherit the parent environment unless a job explicitly overrides it. The native launcher supplies RuntimeManager's validated environment to Neovim, and the C environment merger removes inherited duplicate keys before spawning it.

After rebuilding and installing the latest APK, run `tests/runtime-child-env.lua` inside Neovim:

```vim
:luafile /path/to/tests/runtime-child-env.lua
```

The script starts the configured shell through Neovim's process API and compares `PREFIX`, `HOME`, `TMPDIR`, `PATH`, `SHELL`, `TERMUX_APP__DATA_DIR`, `TERMUX_APP__LEGACY_DATA_DIR`, `LD_PRELOAD`, and `LD_LIBRARY_PATH` in the child with the parent. This is a required smoke test before installing packages, especially for LSP servers and formatters.

## Scope boundary

This is filesystem and process-environment scaffolding, not a Linux distribution. It does not install packages, provide a shell, create a chroot, or claim full Linux compatibility. The custom Termux-derived bootstrap and package manager remain future work.


## Shared-storage access

Neovim's built-in directory browser enumerates directories using libuv filesystem APIs. Android 11+ scoped storage does not provide general direct-path access to arbitrary shared-storage files. The app can optionally request the user-granted `MANAGE_EXTERNAL_STORAGE` special access so paths such as `/sdcard/` work with Neovim's normal filesystem APIs. This is not needed for private runtime files or documents opened through Android's document picker. Android still blocks other apps' private `Android/data` directories. The permission is not granted automatically and can be declined.
