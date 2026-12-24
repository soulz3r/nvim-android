# Termux runtime integration

## Goal

Reuse the Termux package ecosystem to provide Neovim with a native Android Unix environment:

- a private filesystem prefix with `bin`, `etc`, `include`, `lib`, `share`, and `var`;
- a bootstrap containing the minimum runtime needed to start the environment;
- `apt`/`dpkg` and the familiar `pkg` command interface;
- installable compilers, build tools, Git, Python, Node.js, language servers, and their dependencies.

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

The target layout should be derived from our own app-private directory, for example:

```text
<app-files>/
├── home/                   # Persistent user HOME
├── usr/                    # Termux-style PREFIX
│   ├── bin/
│   ├── etc/
│   ├── include/
│   ├── lib/
│   ├── libexec/
│   ├── share/
│   ├── tmp/
│   └── var/
└── runtime/                # Bootstrap metadata and installer state
```

The final values for Termux's build properties must be set deliberately for `com.soulz3r.nvim` and this app-private layout. We must not mix official `com.termux` packages with packages built for our app.

## Bootstrap and package repository

The package source repository provides the build system, package recipes, and bootstrap-generation scripts. It is not itself an installed package manager. The bootstrap must include the package manager and its required runtime packages.

For a custom app identity, the bootstrap and every installable package must be built for our package name and prefix. A bootstrap built from local package sources can avoid publishing an APT repository during the first bootstrap experiment, but ongoing package installation and updates require a package repository containing packages built for our custom prefix.

The initial bootstrap should stay small. Compilers, language servers, Python, Node.js, CMake, Ninja, and other development tools should be optional packages installed by the user, not bundled into the APK.

## Licensing

The Termux package repository does not have one blanket license for every file. Its build infrastructure outside the package recipe directories is Apache-2.0, while package build scripts and patches follow the license of the corresponding upstream package. Before redistributing a bootstrap or package repository, we must retain applicable notices and audit the licenses of the selected packages and patches. See the upstream [license file](https://github.com/termux/termux-packages/blob/748c1b7b6880b576b095830d0bdfb9790f107141/LICENSE.md).

## Current build-host blocker

The current project builds on FreeBSD using Linuxulator to execute Android NDK Linux binaries. The standard Termux package build workflow is designed around its Linux build environment and Docker-based scripts. The existing Neovim cross-build does not provide that environment.

The upstream maintainer documentation currently notes issues with the main-branch `build-bootstraps.sh` workflow and points maintainers to an experimental branch as a workaround. We should inspect and test that script at our pinned revision before relying on it; we must not blindly build production artifacts from an unreviewed workaround branch.

Therefore, fetching the package source is safe and useful for inspection, but it does **not** mean we can build a working custom-prefix bootstrap on the current host yet. Before integrating it into `build.sh`, we must prove a reproducible package/bootstrap build path that works with the no-VM constraint. We must not silently fall back to the official `com.termux` repository because those packages are not relocatable to our app's private prefix.

This is the gating decision for the runtime project. Possible future routes are adapting the package build scripts to the available FreeBSD/Linuxulator toolchain, or using a separately controlled build host to produce signed/verified package artifacts. Neither is implemented here.

## Runtime execution requirements

Once a custom bootstrap exists, the process launcher must supply a deliberate environment rather than blindly inheriting the Android app environment. At minimum, the runtime integration needs to define:

- `HOME` and `PREFIX`;
- `PATH` with our prefix's `bin` first;
- `TMPDIR`;
- `LD_LIBRARY_PATH` for prefix libraries;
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
