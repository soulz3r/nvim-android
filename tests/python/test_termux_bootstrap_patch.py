from __future__ import annotations

import importlib.util
import tempfile
import unittest
from pathlib import Path


PATCHER = (
    Path(__file__).resolve().parents[2]
    / "patches/termux-packages/748c1b7b6880b576b095830d0bdfb9790f107141/apply.py"
)
SPEC = importlib.util.spec_from_file_location("termux_bootstrap_patch", PATCHER)
assert SPEC is not None and SPEC.loader is not None
PATCH = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PATCH)


class TermuxBootstrapPatchTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="termux-bootstrap-patch-")
        self.source = Path(self.temporary.name)
        properties = self.source / "scripts/properties.sh"
        properties.parent.mkdir(parents=True)
        properties.write_text(
            'TERMUX_APP__PACKAGE_NAME="com.termux"\n'
            'TERMUX__ROOTFS_SUBDIR="files"\n'
            'TERMUX__HOME_SUBDIR="home"\n'
            'TERMUX__PREFIX_SUBDIR="usr"\n'
            'TERMUX_REPO_APP__PACKAGE_NAME="com.termux"\n'
        )

    def tearDown(self) -> None:
        self.temporary.cleanup()

    def test_custom_paths_and_official_repo_identity(self) -> None:
        PATCH.apply_properties(self.source)
        content = (self.source / "scripts/properties.sh").read_text()
        self.assertIn('TERMUX_APP__PACKAGE_NAME="com.soulz3r.nvim"', content)
        self.assertIn(
            'TERMUX__ROOTFS_SUBDIR="files/systems/system-001"', content
        )
        self.assertIn('TERMUX__HOME_SUBDIR="home"', content)
        self.assertIn('TERMUX__PREFIX_SUBDIR="usr"', content)
        self.assertIn('TERMUX_REPO_APP__PACKAGE_NAME="com.termux"', content)

    def test_patch_is_idempotent(self) -> None:
        PATCH.apply_properties(self.source)
        first = (self.source / "scripts/properties.sh").read_text()
        PATCH.apply_properties(self.source)
        second = (self.source / "scripts/properties.sh").read_text()
        self.assertEqual(first, second)

    def test_fails_closed_when_upstream_changes(self) -> None:
        properties = self.source / "scripts/properties.sh"
        properties.write_text('TERMUX_APP__PACKAGE_NAME="unknown"\\n')
        with self.assertRaisesRegex(RuntimeError, "expected one upstream assignment"):
            PATCH.apply_properties(self.source)


if __name__ == "__main__":
    unittest.main()
