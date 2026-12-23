#!/usr/local/bin/bash
set -Eeuo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
NVIM_DIR="$ROOT/third_party/neovim"
NVIM_TAG="v0.13.0"

mkdir -p "$(dirname "$NVIM_DIR")"

if [[ -d "$NVIM_DIR/.git" ]]; then
    current="$(git -C "$NVIM_DIR" describe --tags --exact-match 2>/dev/null || true)"
    if [[ "$current" == "$NVIM_TAG" ]]; then
        printf '[INFO] Neovim %s is present; restoring the pinned source tree.\\n' "$NVIM_TAG"
    else
        printf '[INFO] Updating existing Neovim checkout to %s.\\n' "$NVIM_TAG"
        # This is a disposable, pinned third-party checkout. Drop compatibility
        # edits from an interrupted build before switching to the required tag.
        git -C "$NVIM_DIR" reset --hard >/dev/null
        git -C "$NVIM_DIR" fetch --depth 1 origin "refs/tags/$NVIM_TAG:refs/tags/$NVIM_TAG"
        git -C "$NVIM_DIR" checkout --detach "$NVIM_TAG"
    fi
    # build.sh reapplies its host-specific patches on every run. Keep ignored
    # build artifacts such as .deps intact; reset tracked upstream files only.
    git -C "$NVIM_DIR" reset --hard "$NVIM_TAG" >/dev/null
elif [[ -e "$NVIM_DIR" ]]; then
    # A previous interrupted clone may have left a non-empty directory without
    # .git. Preserve it rather than deleting user data, then clone cleanly.
    backup="$NVIM_DIR.incomplete-$(date +%Y%m%d-%H%M%S)"
    printf '[WARN] Found an incomplete Neovim directory.\\n'
    printf '[INFO] Preserving it as %s\\n' "$backup"
    mv "$NVIM_DIR" "$backup"
    git clone --depth 1 --branch "$NVIM_TAG" https://github.com/neovim/neovim.git "$NVIM_DIR"
else
    git clone --depth 1 --branch "$NVIM_TAG" https://github.com/neovim/neovim.git "$NVIM_DIR"
fi

actual="$(git -C "$NVIM_DIR" describe --tags --exact-match)"
[[ "$actual" == "$NVIM_TAG" ]] || {
    printf '[ERROR] Expected Neovim %s, got %s.\n' "$NVIM_TAG" "$actual" >&2
    exit 1
}
printf '[INFO] Neovim source pinned to %s.\n' "$actual"
