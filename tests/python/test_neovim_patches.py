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
        write(
            self.source / "runtime/ftplugin/lua.lua",
            """vim.treesitter.start()
vim.bo.includeexpr = [[v:lua.require'vim._ftplugin.lua'.includeexpr(v:fname)]]
vim.bo.omnifunc = vim.lua_omnifunc
vim.wo[0][0].foldexpr = 'v:lua.vim.treesitter.foldexpr()'
vim.b.undo_ftplugin = (vim.b.undo_ftplugin or '')
  .. '\\n call v:lua.vim.treesitter.stop()'
""",
        )
        write(
            self.source / "runtime/ftplugin/query.lua",
            """vim.treesitter.start()
vim.bo.omnifunc = vim.treesitter.query.omnifunc
if not vim.b.disable_query_linter and #query_lint_on > 0 then
vim.b.undo_ftplugin = vim.b.undo_ftplugin .. ' | call v:lua.vim.treesitter.stop()'
""",
        )
        write(
            self.source / "runtime/ftplugin/markdown.lua",
            """vim.treesitter.start()
vim.keymap.set('n', 'gO', function()
end, { buf = 0 })
vim.b.undo_ftplugin = (vim.b.undo_ftplugin or '')
  .. '\\n call v:lua.vim.treesitter.stop()'
""",
        )
        write(
            self.source / "runtime/ftplugin/help.lua",
            "vim.treesitter.start()\n",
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

        lua_ftplugin = (self.source / "runtime/ftplugin/lua.lua").read_text()
        query_ftplugin = (self.source / "runtime/ftplugin/query.lua").read_text()
        markdown_ftplugin = (self.source / "runtime/ftplugin/markdown.lua").read_text()
        help_ftplugin = (self.source / "runtime/ftplugin/help.lua").read_text()
        self.assertIn("pcall(vim.treesitter.start)", lua_ftplugin)
        self.assertIn("if treesitter_ok then", lua_ftplugin)
        self.assertIn("treesitter_ok and not vim.b.disable_query_linter", query_ftplugin)
        self.assertIn("if treesitter_ok then", query_ftplugin)
        self.assertIn("if treesitter_ok then", markdown_ftplugin)
        self.assertIn("if not treesitter_ok then", help_ftplugin)

    def test_series_fails_closed_on_unexpected_upstream_source(self) -> None:
        write(self.source / "cmake/Deps.cmake", "# unexpected upstream change\n")
        result = self.apply_patches()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Patch context mismatch", result.stderr)

    def test_series_fails_closed_on_unexpected_runtime_ftplugin(self) -> None:
        write(self.source / "runtime/ftplugin/lua.lua", "-- unexpected upstream change\\n")
        result = self.apply_patches()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Patch context mismatch", result.stderr)


if __name__ == "__main__":
    unittest.main()
