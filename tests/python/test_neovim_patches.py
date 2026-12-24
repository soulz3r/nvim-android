#!/usr/bin/env python3
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
PATCHER = ROOT / "patches/neovim/0.13.0/apply.py"


def write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content)


class NeovimPatchSeriesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="nvim-patches-")
        self.source = Path(self.temporary.name)
        write(self.source / "CMakeLists.txt", "cmake_minimum_required(VERSION 3.22)\n")
        write(
            self.source / "cmake/Deps.cmake",
            'set(DEPS_C_COMPILER "${CMAKE_C_COMPILER}")\n',
        )
        write(
            self.source / "cmake.deps/cmake/BuildLua.cmake",
            '/^CC/s@gcc@${CMAKE_C_COMPILER}@\n',
        )
        write(
            self.source / "cmake.deps/cmake/BuildLuv.cmake",
            """list(APPEND LUV_CMAKE_ARGS -D WITH_LUA_ENGINE=${LUA_ENGINE})
if(USE_BUNDLED_LIBUV)
  list(APPEND LUV_CMAKE_ARGS
    -D CMAKE_PREFIX_PATH=${DEPS_INSTALL_DIR}
    -D LIBUV_INCLUDE_DIR=${DEPS_INSTALL_DIR}/include
    -D LIBUV_LIBRARIES=${DEPS_INSTALL_DIR}/lib/libuv.a)
endif()
""",
        )
        write(
            self.source / "src/nvim/CMakeLists.txt",
            "add_library(nlua0 MODULE)\n",
        )

    def tearDown(self) -> None:
        self.temporary.cleanup()

    def apply_patches(self) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(PATCHER), str(self.source)],
            check=False,
            capture_output=True,
            text=True,
        )

    def test_series_applies_and_is_idempotent(self) -> None:
        first = self.apply_patches()
        self.assertEqual(first.returncode, 0, first.stderr)
        second = self.apply_patches()
        self.assertEqual(second.returncode, 0, second.stderr)

        deps = (self.source / "cmake/Deps.cmake").read_text()
        lua = (self.source / "cmake.deps/cmake/BuildLua.cmake").read_text()
        luv = (self.source / "cmake.deps/cmake/BuildLuv.cmake").read_text()
        nvim = (self.source / "src/nvim/CMakeLists.txt").read_text()

        self.assertIn("if(NOT DEPS_C_COMPILER)", deps)
        self.assertIn("${DEPS_C_COMPILER}", lua)
        self.assertIn("LUA_INCLUDE_DIR=${DEPS_INSTALL_DIR}/include", luv)
        self.assertIn("LIBUV_LIBRARIES=${DEPS_INSTALL_DIR}/lib/libuv.a", luv)
        self.assertIn("add_library(nlua0 MODULE EXCLUDE_FROM_ALL)", nvim)
        self.assertEqual(sum(line.strip() == "add_library(nlua0 MODULE)" for line in nvim.splitlines()), 1)
        self.assertIn("else()", nvim)

    def test_series_fails_closed_on_unexpected_upstream_source(self) -> None:
        write(self.source / "cmake/Deps.cmake", "# unexpected upstream change\n")
        result = self.apply_patches()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Patch context mismatch", result.stderr)


if __name__ == "__main__":
    unittest.main()
