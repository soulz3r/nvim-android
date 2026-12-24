# Neovim v0.13.0 build patches

This patch series is applied to the disposable upstream checkout at
`third_party/neovim`. It is deliberately outside that checkout so
`scripts/fetch-neovim.sh` can restore the exact upstream tag before every
build.

The ordered manifest is `series`; `apply.py` applies each named patch
idempotently and fails closed if the pinned source no longer matches the
expected context.

| Patch | Purpose |
|---|---|
| 0001 | Allow the dependency build to receive a separate target C compiler. |
| 0002 | Make the bundled PUC Lua Makefile use that Android cross-compiler. |
| 0003 | Exclude the target-side `nlua0` module from the default Android build; host code generation uses the host module. |
| 0004 | Pass the bundled Lua include/library paths to luv's CMake build. |
| 0005 | Normalize bundled libuv include/library settings for the pinned dependency build. |
| 0006 | Let Lua, query, Markdown and help filetype plugins load without parser binaries; preserve parser-backed features when a grammar is installed. |

Do not edit `third_party/neovim` directly. Update the upstream pin and this
patch series together, then verify the complete Linux APK build and the
FreeBSD/Linuxulator build.
