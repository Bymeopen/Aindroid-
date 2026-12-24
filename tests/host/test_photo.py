# SPDX-License-Identifier: GPL-3.0-or-later
"""A decoded JPEG photo as the camera takes it (app/jni/photo.c)."""
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class Photo(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
    def test_converts(self):
        with tempfile.TemporaryDirectory() as folder:
            program = f"{folder}/phototest"
            subprocess.run(["cc", "-O3", "-Wall", "-Wextra", "-Werror", "-o", program, str(ROOT / "tests/host/phototest.c"),
                            str(ROOT / "app/jni/photo.c"), "-lm"], check=True, timeout=60)
            done = subprocess.run([program], capture_output=True, text=True, timeout=30)
            self.assertEqual(done.returncode, 0, done.stdout)


if __name__ == "__main__":
    unittest.main()
