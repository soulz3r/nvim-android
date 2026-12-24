# Termux runtime integration

## Goal

Reuse the Termux package ecosystem to provide Neovim with a native Android Unix environment:

- a private filesystem prefix with `bin`, `etc`, `include`, `lib`, `share`, and `var`;
- a bootstrap containing the minimum runtime needed to start the environment;
- a package manager and repository format proven to work with this app's Android target SDK and custom prefix;
- installable compilers, build tools, Git, Python, Node.js, language servers, and their dependencies.

APT/dpkg remains a candidate, not a settled decision. The pinned upstream bootstrap script has separate legacy and Android-10+ modes, and the API-36 executable policy must be validated before selecting the package database and command interface. Do not promise `pkg`, APT, or APK package commands until that compatibility test passes.

The Neovim Android app remains the host application. We do **not** need the Termux terminal UI, session UI, add-on applications, or the rest of `termux-app`.

## Source strategy

Use `termux/termux-packages` as a pinned third-party source checkout under `third_party/termux-packages`. Fetch it with:

```sh
./scripts/fetch-termux-packages.sh
```

The checkout is disposable and pinned to commit `748c1b7b6880b576b095830d0bdfb9790f107141`. Do not edit it directly: the fetch script restores the pinned upstream tree. Keep our changes as small, reviewable patches under `runtime/termux/patches/` and apply them from our own scripts. This keeps upstream history intact and makes updates auditable.

We should not vendor the entire `termux-app` repository. Its terminal UI and app-specific integration are not part of the runtime we need.

## Critical compatibility constraint

Official Termux packages are compiled for Termux's own Android application identity and filesystem prefix, normally rooted at:

```text
/data/data/com.termux/files
/data/data/com.termux/files/usr
```

Our app has a different Android package name and a different private data directory. The official Termux package repository cannot simply be pointed at our prefix: package binaries and scripts contain paths and assumptions for the Termux prefix. The Termux maintainers explicitly document that packages built for a different app package name or rootfs must be rebuilt for that environment. See the [execution environment](https://github.com/termux/termux-packages/wiki/Termux-execution-environment), [filesystem layout](https://github.com/termux/termux-packages/wiki/Termux-file-system-layout), and [maintainer bootstrap instructions](https://github.com/termux/termux-packages/wiki/For-maintainers).

The current app-private layout reserves one isolated directory per environment:

```text
<app-files>/
└── systems/
    ├── active-system
    └── <system-id>/
        ├── home/           # $HOME
        ├── usr/            # $PREFIX
        │   ├── bin/
        │   ├── etc/
        │   ├── include/
        │   ├── lib/
        │   ├── libexec/
        │   ├── share/
        │   └── var/
        ├── tmp/            # $TMPDIR
        └── metadata/
            └── system.json
```

The final values for Termux's build properties must be set deliberately for `com.soulz3r.nvim` and this app-private layout. We must not mix official `com.termux` packages with packages built for our app.

## Bootstrap and package repository

The package source repository provides the build system, package recipes, and bootstrap-generation scripts. It is not itself an installed package manager. The bootstrap must include the package manager and its required runtime packages.

For a custom app identity, the bootstrap and every installable package must be built for our package name and prefix. A bootstrap built from local package sources can avoid publishing an APT repository during the first bootstrap experiment, but ongoing package installation and updates require a package repository containing packages built for our custom prefix.

The initial bootstrap should stay small. Compilers, language servers, Python, Node.js, CMake, Ninja, and other development tools should be optional packages installed by the user, not bundled into the APK.

## Licensing

The Termux package repository does not have one blanket license for every file. Its build infrastructure outside the package recipe directories is Apache-2.0, while package build scripts and patches follow the license of the corresponding upstream package. Before redistributing a bootstrap or package repository, we must retain applicable notices and audit the licenses of the selected packages and patches. See the upstream [license file](https://github.com/termux/termux-packages/blob/748c1b7b6880b576b095830d0bdfb9790f107141/LICENSE.md).

## Current build-host blocker

**Decision: use a dedicated Linux builder for runtime bootstrap and package artifacts.** Keep the existing FreeBSD/Linuxulator workflow for building the Android application itself; do not port Termux's Docker-based package builder to FreeBSD. A hosted Linux CI runner can run the upstream Termux package-builder container without requiring a VM on the developer's FreeBSD machine.

The bootstrap builder uses the pinned Termux package-source revision and the project-owned overlay at `patches/termux-packages/748c1b7b6880b576b095830d0bdfb9790f107141`. The overlay patches the upstream `scripts/properties.sh` assignments (they are not environment-variable overrides): `TERMUX_APP__PACKAGE_NAME=com.soulz3r.nvim` and `TERMUX__ROOTFS_SUBDIR=files/systems/system-001`. Upstream `home` and `usr` subdirectories are retained, yielding the same logical `home` and `usr` paths as RuntimeManager. It intentionally leaves the upstream repository identity as `com.termux`; the pinned builder currently uses that identity to decide whether prebuilt dependencies may be downloaded, so the custom build must compile packages locally rather than reuse official Termux binaries. The overlay has unit tests for the exact assignments, idempotence, and fail-closed source changes. See [the overlay README](../patches/termux-packages/748c1b7b6880b576b095830d0bdfb9790f107141/README.md). Artifacts must be checksummed and versioned with their source revision and builder image identity.

**Android execution is a separate hard gate.** This app targets API 36. Android 10+ blocks direct execution of writable app-data files for apps targeting API 29 or newer. The bundled Neovim executable is packaged in the APK native-library area; binaries installed later under the writable prefix need the `termux-exec` `system_linker_exec` workaround and must be tested on-device. RuntimeManager exports `LD_PRELOAD` only when the bootstrap's `libtermux-exec-ld-preload.so` exists and deliberately leaves `LD_LIBRARY_PATH` empty. Termux-built Android binaries are expected to use an absolute `DT_RUNPATH` for prefix libraries.

At this pinned upstream revision, `scripts/build-bootstraps.sh` has two different formats. Its default mode generates the legacy APT/dpkg bootstrap for Android 7 through 9. The `--android10` flag generates the Android 10+ bootstrap format described upstream as the APK packaging-system mode; it omits APT/dpkg metadata and includes `proot`. This is not an APT bootstrap with a different linker setting. We have not chosen either format for this app. First prove the API-36 `termux-exec` linker-backed preload on the target device, then decide which bootstrap/package-manager format is compatible with the native Neovim process model. See the upstream [maintainer bootstrap instructions](https://github.com/termux/termux-packages/wiki/For-maintainers), [Android execution policy](https://github.com/termux/termux-packages/wiki/Termux-execution-environment#app-data-file-execute-restrictions), and [Termux execution environment](https://github.com/termux/termux-packages/wiki/Termux-execution-environment).



**Path identity is an additional release gate.** Termux's package properties derive `TERMUX_APP__DATA_DIR` from the literal `/data/data/com.soulz3r.nvim`, while RuntimeManager derives its root from Android `Context.getFilesDir()`. Verify on the actual device that the configured prefix path used by Termux and the absolute path used by RuntimeManager resolve to the same directory and are interpreted as inside the app-data directory by `termux-exec`. Android may expose compatibility aliases such as `/data/data` and `/data/user/0`; do not assume string equality or symlink handling without testing. The bootstrap must not be built or installed until this check passes.

This is the gating decision for the runtime project. The selected build-host architecture is Linux CI; the API-36 bootstrap mode and on-device execution bridge remain unproven and are not advertised as working functionality.

## Runtime execution requirements

Once a custom bootstrap exists, the process launcher must supply a deliberate environment rather than blindly inheriting the Android app environment. At minimum, the runtime integration needs to define:

- `HOME` and `PREFIX`;
- `TERMUX_APP__DATA_DIR` from Android `ApplicationInfo.dataDir`, plus `TERMUX_APP__LEGACY_DATA_DIR` only when the legacy alias is accessible;
- `PATH=$PREFIX/bin` only; Android system tools are invoked by absolute path. Keep this contract until package execution is validated;
- `TMPDIR`;
- `LD_LIBRARY_PATH` remains explicitly empty in the current contract; package libraries must use the validated absolute `DT_RUNPATH` strategy;
- the Termux execution compatibility preload, where required by the selected package set;
- `LANG`, locale, and other runtime variables required by packages.

The Neovim process, `jobstart()`, LSP clients, formatters, and compiler invocations must all use the same runtime environment. Environment construction and executable launching should live in a runtime manager, not be scattered across the UI.

## Integration sequence

1. Inspect the pinned package/bootstrap scripts and document the exact minimal bootstrap package set.
2. Configure the custom package identity, rootfs, HOME, and PREFIX.
3. Establish a no-VM build path and produce an ARM64 bootstrap for the custom prefix.
4. Install it transactionally into app-private storage with checksums and version metadata.
5. Add the package repository and `pkg`/APT management interface.
6. Launch Neovim and all child processes with the runtime environment.
7. Add package selection UI only after the command-line package manager works reliably.

Until steps 1-3 are proven, the runtime remains a design/source-inspection task and is not advertised as working functionality.
