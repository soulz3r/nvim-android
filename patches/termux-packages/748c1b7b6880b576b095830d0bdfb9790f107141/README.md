# Termux bootstrap source overlay

This overlay is for the exact Termux package-source revision:

`748c1b7b6880b576b095830d0bdfb9790f107141`

It changes only two upstream build properties:

- Android application ID: `com.soulz3r.nvim`
- Rootfs subdirectory: `files/systems/system-001`

The upstream `home` and `usr` subdirectories are retained, so the generated layout matches RuntimeManager:

| RuntimeManager path | Termux build path |
|---|---|
| `files/systems/system-001` | `TERMUX__ROOTFS` |
| `files/systems/system-001/home` | `TERMUX__HOME` |
| `files/systems/system-001/usr` | `TERMUX__PREFIX` |

The overlay deliberately leaves `TERMUX_REPO_APP__PACKAGE_NAME=com.termux` unchanged. The upstream package builder uses this mismatch to avoid downloading official Termux package artifacts built for a different application identity and prefix. Bootstrap and packages must be built from source for this fork.

Apply it after `scripts/fetch-termux-packages.sh`:

```sh
python3 patches/termux-packages/748c1b7b6880b576b095830d0bdfb9790f107141/apply.py \
  third_party/termux-packages
```

This is only a source-configuration overlay. It does not build or install a bootstrap.

## Android path-identity gate

Termux upstream uses a literal `/data/data/<application-id>` base path. RuntimeManager currently derives its root from Android `Context.getFilesDir()`. Those paths must be verified to resolve to the same app-private directory on the target device before any bootstrap is built or installed. Do not assume that lexical paths match merely because Android exposes compatibility aliases such as `/data/data` and `/data/user/0`.

## Package-manager decision gate

At this pinned upstream revision, `scripts/build-bootstraps.sh` has two different formats:

- Default mode creates the legacy APT/dpkg bootstrap for Android 7 through 9.
- `--android10` creates the Android 10+ APK-packaging-system bootstrap, omits APT/dpkg metadata, and includes `proot`.

These are not interchangeable. Neither mode is selected by this overlay. First validate the `termux-exec` linker-backed preload on API 36, then decide which package-manager surface is supported and whether it fits this app's non-terminal Neovim process model.
