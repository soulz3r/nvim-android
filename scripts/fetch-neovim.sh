#!/usr/local/bin/bash
set -Eeuo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
NVIM_DIR="$ROOT/third_party/neovim"
NVIM_TAG="v0.13.0"

if [[ -d "$NVIM_DIR/.git" ]]; then
    current="$(git -C "$NVIM_DIR" describe --tags --exact-match 2>/dev/null || true)"
    if [[ "$current" == "$NVIM_TAG" ]]; then
        printf '[INFO] Neovim %s is already present.\n' "$NVIM_TAG"
        exit 0
    fi
    printf '[ERROR] %s exists but is not checked out at %s.\n' "$NVIM_DIR" "$NVIM_TAG" >&2
    printf '        Remove it manually if you want a fresh clone.\n' >&2
    exit 1
fi

mkdir -p "$(dirname "$NVIM_DIR")"
git clone --depth 1 --branch "$NVIM_TAG" https://github.com/neovim/neovim.git "$NVIM_DIR"
git -C "$NVIM_DIR" describe --tags --exact-match
printf '[INFO] Neovim source pinned to %s.\n' "$NVIM_TAG"
