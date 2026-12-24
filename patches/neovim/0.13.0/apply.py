#!/usr/bin/env python3
"""Apply the versioned, idempotent Neovim 0.13.0 Android/FreeBSD build patches."""

from __future__ import annotations

from pathlib import Path
import sys


PATCH_SERIES = (
    "0001-dependency-compiler-override",
    "0002-lua-cross-compiler",
    "0003-exclude-android-host-nlua",
    "0004-bundled-lua-for-luv",
    "0005-normalize-bundled-libuv",
)


def replace_once(path: Path, old: str, new: str) -> None:
    content = path.read_text()
    if new in content:
        return
    if old not in content:
        raise SystemExit(f"Patch context mismatch in {path}: expected source text not found")
    path.write_text(content.replace(old, new, 1))


def patch_dependency_compiler(source: Path) -> None:
    replace_once(
        source / "cmake/Deps.cmake",
        'set(DEPS_C_COMPILER "${CMAKE_C_COMPILER}")',
        """if(NOT DEPS_C_COMPILER)
  set(DEPS_C_COMPILER "${CMAKE_C_COMPILER}")
endif()""",
    )


def patch_lua_cross_compiler(source: Path) -> None:
    replace_once(
        source / "cmake.deps/cmake/BuildLua.cmake",
        '/^CC/s@gcc@${CMAKE_C_COMPILER}@',
        '/^CC/s@gcc@${DEPS_C_COMPILER}@',
    )


def patch_android_host_nlua(source: Path) -> None:
    # The Android cross-build already receives the host-native nlua0 module via
    # NLUA0_HOST_PRG. The target-side module is not used for code generation and
    # cannot link against Lua symbols under Android's strict shared-library
    # linker flags, so it must not be part of the default build graph.
    replace_once(
        source / "src/nvim/CMakeLists.txt",
        "add_library(nlua0 MODULE)",
        """if(ANDROID)
  add_library(nlua0 MODULE EXCLUDE_FROM_ALL)
else()
  add_library(nlua0 MODULE)
endif()""",
    )


def patch_bundled_lua_for_luv(source: Path) -> None:
    replace_once(
        source / "cmake.deps/cmake/BuildLuv.cmake",
        "list(APPEND LUV_CMAKE_ARGS -D WITH_LUA_ENGINE=${LUA_ENGINE})",
        """list(APPEND LUV_CMAKE_ARGS -D WITH_LUA_ENGINE=${LUA_ENGINE})
list(APPEND LUV_CMAKE_ARGS
  -D LUA_INCLUDE_DIR=${DEPS_INSTALL_DIR}/include
  -D LUA_LIBRARY=${DEPS_INSTALL_DIR}/lib/liblua.a
  -D LUA_LIBRARIES=${DEPS_INSTALL_DIR}/lib/liblua.a)""",
    )


def patch_bundled_libuv(source: Path) -> None:
    path = source / "cmake.deps/cmake/BuildLuv.cmake"
    replacement = """if(USE_BUNDLED_LIBUV)
  list(APPEND LUV_CMAKE_ARGS
    -D CMAKE_PREFIX_PATH=${DEPS_INSTALL_DIR}
    -D LIBUV_INCLUDE_DIR=${DEPS_INSTALL_DIR}/include
    -D LIBUV_LIBRARIES=${DEPS_INSTALL_DIR}/lib/libuv.a)
endif()"""
    lines = path.read_text().splitlines()
    normalized = False
    for start, line in enumerate(lines):
        if line.strip() != "if(USE_BUNDLED_LIBUV)":
            continue
        end = next(
            (index for index in range(start + 1, len(lines))
             if lines[index].strip() == "endif()"),
            None,
        )
        if end is None:
            continue
        block = "\n".join(lines[start:end + 1])
        if "CMAKE_PREFIX_PATH" not in block or "DEPS_INSTALL_DIR" not in block:
            continue
        lines[start:end + 1] = replacement.splitlines()
        normalized = True
        break
    if not normalized and replacement not in "\n".join(lines):
        raise SystemExit(f"Patch context mismatch in {path}: bundled-libuv block not found")
    path.write_text("\n".join(lines) + "\n")


PATCHES = {
    PATCH_SERIES[0]: patch_dependency_compiler,
    PATCH_SERIES[1]: patch_lua_cross_compiler,
    PATCH_SERIES[2]: patch_android_host_nlua,
    PATCH_SERIES[3]: patch_bundled_lua_for_luv,
    PATCH_SERIES[4]: patch_bundled_libuv,
}


def main() -> int:
    if len(sys.argv) != 2:
        print(f"usage: {Path(sys.argv[0]).name} NEOVIM_SOURCE_DIR", file=sys.stderr)
        return 2
    source = Path(sys.argv[1]).resolve()
    if not (source / "CMakeLists.txt").is_file():
        print(f"not a Neovim source tree: {source}", file=sys.stderr)
        return 2

    for patch_name in PATCH_SERIES:
        PATCHES[patch_name](source)
        print(f"[PATCH] {patch_name}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
