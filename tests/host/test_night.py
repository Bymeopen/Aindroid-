# SPDX-License-Identifier: GPL-3.0-or-later
"""The camera's merging of several photos in the dark (app/jni/night.c) on a made-up scene."""
import concurrent.futures
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class Night(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
    def test_merges(self):
        with tempfile.TemporaryDirectory() as folder:
            program = f"{folder}/nighttest"
            subprocess.run(["cc", "-O3", "-Wall", "-Wextra", "-Werror", "-o", program, str(ROOT / "tests/host/nighttest.c"),
                            str(ROOT / "app/jni/night.c"), "-lm", "-pthread"], check=True, timeout=60)
            with concurrent.futures.ThreadPoolExecutor(3) as pool:
                for done in pool.map(lambda case: subprocess.run([program, str(case)], capture_output=True, text=True, timeout=100), range(9)):
                    self.assertEqual(done.returncode, 0, done.stdout)


if __name__ == "__main__":
    unittest.main()
