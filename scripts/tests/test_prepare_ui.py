import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest


spec = importlib.util.spec_from_file_location(
    "prepare_ui", Path(__file__).resolve().parents[1] / "prepare-ui.py"
)
prepare_ui = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prepare_ui)


class PatchPreparationTest(unittest.TestCase):
    def apply_patch_with_newline(self, newline):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            library = root / "library"
            subprocess.run(["git", "init", "--quiet", str(library)], check=True)
            subprocess.run(
                ["git", "-C", str(library), "config", "core.autocrlf", "false"], check=True
            )
            source = library / "control.kt"
            source.write_bytes(b"before\n\nunchanged\n")
            subprocess.run(["git", "-C", str(library), "add", "control.kt"], check=True)
            source.write_bytes(b"after\n\nunchanged\n")
            patch = subprocess.check_output(["git", "-C", str(library), "diff"])
            source.write_bytes(b"before\n\nunchanged\n")
            patch_file = root / "control.patch"
            patch_file.write_bytes(patch.replace(b"\n", newline))

            prepare_ui.apply_git_patch(library, patch_file)

            self.assertEqual(source.read_bytes(), b"after\n\nunchanged\n")

    def test_applies_lf_patch(self):
        self.apply_patch_with_newline(b"\n")

    def test_applies_windows_crlf_patch(self):
        self.apply_patch_with_newline(b"\r\n")


if __name__ == "__main__":
    unittest.main()
