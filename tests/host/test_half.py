# SPDX-License-Identifier: GPL-3.0-or-later
"""The viewfinder's picture at half its size (guest/camera/half.h)."""
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class Half(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
    def test_half(self):
        with tempfile.TemporaryDirectory() as folder:
            program = f"{folder}/halftest"
            subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-Werror", "-fsanitize=address,undefined", "-o", program,
                            str(ROOT / "tests/host/halftest.c")], check=True, timeout=60)
            done = subprocess.run([program], capture_output=True, text=True, timeout=60)
            self.assertEqual(done.returncode, 0, done.stdout + done.stderr)


if __name__ == "__main__":
    unittest.main()
