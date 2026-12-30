# SPDX-License-Identifier: GPL-3.0-or-later
"""The camera's colours and contrast (app/jni/look.c)."""
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class Look(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
    def test_look(self):
        with tempfile.TemporaryDirectory() as folder:
            program = f"{folder}/looktest"
            subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-Werror", "-o", program, str(ROOT / "tests/host/looktest.c"),
                            str(ROOT / "app/jni/look.c"), "-lm"], check=True, timeout=60)
            done = subprocess.run([program], capture_output=True, text=True, timeout=60)
            self.assertEqual(done.returncode, 0, done.stdout)


if __name__ == "__main__":
    unittest.main()
