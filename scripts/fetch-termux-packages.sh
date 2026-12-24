#!/usr/local/bin/bash
set -Eeuo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
TERMUX_DIR="$ROOT/third_party/termux-packages"
TERMUX_REPO="https://github.com/termux/termux-packages.git"
TERMUX_COMMIT="748c1b7b6880b576b095830d0bdfb9790f107141"

die() {
    printf '[ERROR] %s\n' "$1" >&2
    exit 1
}

command -v git >/dev/null 2>&1 || die "Missing command: git"
mkdir -p "$(dirname "$TERMUX_DIR")"

if [[ -e "$TERMUX_DIR" && ! -d "$TERMUX_DIR/.git" ]]; then
    backup="$TERMUX_DIR.incomplete-$(date +%Y%m%d-%H%M%S)"
    printf '[WARN] Preserving incomplete directory as %s\n' "$backup"
    mv "$TERMUX_DIR" "$backup"
fi

if [[ ! -d "$TERMUX_DIR/.git" ]]; then
    printf '[INFO] Cloning Termux package sources\n'
    git clone --filter=blob:none --no-checkout "$TERMUX_REPO" "$TERMUX_DIR"
else
    remote="$(git -C "$TERMUX_DIR" remote get-url origin)"
    [[ "$remote" == "$TERMUX_REPO" ]] || die "Unexpected origin for $TERMUX_DIR: $remote"
fi

current="$(git -C "$TERMUX_DIR" rev-parse HEAD 2>/dev/null || true)"
if [[ "$current" != "$TERMUX_COMMIT" ]]; then
    printf '[INFO] Fetching pinned Termux package source %s\n' "$TERMUX_COMMIT"
    git -C "$TERMUX_DIR" fetch --depth 1 origin "$TERMUX_COMMIT"
fi

# Restore tracked upstream files even when HEAD already matches the pin.
# Project-specific changes belong in our patch overlay, never this checkout.
git -C "$TERMUX_DIR" checkout --detach --force "$TERMUX_COMMIT"
git -C "$TERMUX_DIR" reset --hard "$TERMUX_COMMIT"

actual="$(git -C "$TERMUX_DIR" rev-parse HEAD)"
[[ "$actual" == "$TERMUX_COMMIT" ]] || die "Expected $TERMUX_COMMIT, got $actual"
printf '[INFO] Termux package sources pinned to %s\n' "$actual"
printf '[INFO] Keep project-specific changes in runtime/termux/patches, not in this disposable checkout.\n'
