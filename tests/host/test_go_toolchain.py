# SPDX-License-Identifier: GPL-3.0-or-later
"""fwprep downloads and reads files from outside: not with a Go whose own library has known holes."""
from pathlib import Path
import re
import unittest

FIXED = (1, 26, 12)  # govulncheck finds nothing from here on; 1.26.0 had 35 that fwprep reaches


class GoToolchainTest(unittest.TestCase):
    def test_not_older_than_the_fixed_one(self):
        mod = (Path(__file__).resolve().parents[2] / 'tools/fwprep/go.mod').read_text()
        named = re.findall(r'^(?:go |toolchain go)(\d+)\.(\d+)(?:\.(\d+))?$', mod, re.M)
        self.assertGreaterEqual(max(tuple(int(n or 0) for n in v) for v in named), FIXED)


if __name__ == '__main__':
    unittest.main()
