# SPDX-License-Identifier: GPL-3.0-or-later
"""FirmwareBackup.restore takes a file only at its size on the storage: those sizes must be fwprep's."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class Sizes(unittest.TestCase):
    def test_unpacked_sizes_match_fwprep(self):
        go = (ROOT / "tools/fwprep/install.go").read_text()
        java = (ROOT / "app/src/dev/idroid/panel/FirmwareBackup.java").read_text()
        table = dict(re.findall(r'case "([^"]+)": return (\d+);', java))
        trees = dict(re.findall(r'"(DeviceTree\.[a-z0-9]+\.im4p)", (\d+)[,}]', go))
        trees[re.search(r'deviceTree\s+= "([^"]+)"', go)[1]] = re.search(r"deviceTreeSize = (\d+)", go)[1]
        apps = {re.search(r'appCryptexImage = "([^"]+)"', go)[1]: re.search(r"appCryptexSize\s+= (\d+)", go)[1]}
        apps.update(re.findall(r'"([0-9-]+\.dmg)", (\d+),', go))
        self.assertEqual(len(trees), 5)
        self.assertEqual(len(apps), 2)
        self.assertEqual(table, {**trees, **apps})


if __name__ == "__main__":
    unittest.main()
