# SPDX-License-Identifier: GPL-3.0-or-later
"""The camera's gyroscope stabilization (app/jni/stabilize.c) on a made-up scene."""
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class Stabilize(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
    def test_steadies(self):
        with tempfile.TemporaryDirectory() as folder:
            program = f"{folder}/stabilizetest"
            subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-Werror", "-o", program, str(ROOT / "tests/host/stabilizetest.c"),
                            str(ROOT / "app/jni/stabilize.c"), "-lm", "-pthread"], check=True, timeout=60)
            done = subprocess.run([program], capture_output=True, text=True, timeout=100)
            self.assertEqual(done.returncode, 0, done.stdout)


if __name__ == "__main__":
    unittest.main()
