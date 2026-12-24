#!/usr/bin/env python3
"""Apply the project-specific filesystem identity to pinned Termux package sources."""

from __future__ import annotations

from pathlib import Path
import subprocess
import sys

TERMUX_PACKAGES_COMMIT = "748c1b7b6880b576b095830d0bdfb9790f107141"
EXPECTED_PROPERTIES = Path("scripts/properties.sh")


def replace_once(content: str, old: str, new: str, label: str) -> str:
    if new in content:
        return content
    count = content.count(old)
    if count != 1:
        raise RuntimeError(
            f"{label}: expected one upstream assignment, found {count}; "
            "the pinned source layout changed"
        )
    return content.replace(old, new, 1)


def apply_properties(source: Path) -> None:
    properties = source / EXPECTED_PROPERTIES
    if not properties.is_file():
        raise RuntimeError(f"Missing Termux build properties: {properties}")

    content = properties.read_text()
    content = replace_once(
        content,
        'TERMUX_APP__PACKAGE_NAME="com.termux"',
        'TERMUX_APP__PACKAGE_NAME="com.soulz3r.nvim"',
        "custom Android application ID",
    )
    content = replace_once(
        content,
        'TERMUX__ROOTFS_SUBDIR="files"',
        'TERMUX__ROOTFS_SUBDIR="files/systems/system-001"',
        "single-system rootfs directory",
    )

    # Keep upstream repository identity untouched. Since it remains com.termux,
    # build-package.sh must not download packages built for official Termux paths.
    expected_repo_identity = 'TERMUX_REPO_APP__PACKAGE_NAME="com.termux"'
    if expected_repo_identity not in content:
        raise RuntimeError(
            "Upstream repository identity changed; review dependency reuse "
            "before enabling package builds"
        )

    properties.write_text(content)


def main() -> int:
    if len(sys.argv) != 2:
        print(f"usage: {Path(sys.argv[0]).name} TERMUX_PACKAGES_SOURCE_DIR", file=sys.stderr)
        return 2

    source = Path(sys.argv[1]).resolve()
    try:
        revision = subprocess.run(
            ["git", "-C", str(source), "rev-parse", "HEAD"],
            check=True,
            capture_output=True,
            text=True,
        ).stdout.strip()
    except (OSError, subprocess.CalledProcessError) as error:
        print(f"cannot verify Termux package source revision: {error}", file=sys.stderr)
        return 2

    if revision != TERMUX_PACKAGES_COMMIT:
        print(
            f"expected Termux package commit {TERMUX_PACKAGES_COMMIT}, got {revision}",
            file=sys.stderr,
        )
        return 2

    try:
        apply_properties(source)
    except (OSError, RuntimeError) as error:
        print(f"Termux bootstrap patch failed: {error}", file=sys.stderr)
        return 1

    print(f"Applied Termux bootstrap path overlay for {revision}")
    print("  app data: /data/data/com.soulz3r.nvim")
    print("  rootfs:   /data/data/com.soulz3r.nvim/files/systems/system-001")
    print("  home:     /data/data/com.soulz3r.nvim/files/systems/system-001/home")
    print("  prefix:   /data/data/com.soulz3r.nvim/files/systems/system-001/usr")
    print("Official Termux repository identity remains unchanged; packages must be built locally.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
