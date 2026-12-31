# SPDX-License-Identifier: GPL-3.0-or-later
"""A plane at twice its size, for films of 4K (guest/camera/twice.h)."""
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class Twice(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
    def test_twice(self):
        with tempfile.TemporaryDirectory() as folder:
            program = f"{folder}/twicetest"
            subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-Werror", "-fsanitize=address,undefined", "-o", program,
                            str(ROOT / "tests/host/twicetest.c")], check=True, timeout=60)
            done = subprocess.run([program], capture_output=True, text=True, timeout=60)
            self.assertEqual(done.returncode, 0, done.stdout + done.stderr)


if __name__ == "__main__":
    unittest.main()
