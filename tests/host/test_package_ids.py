# SPDX-License-Identifier: GPL-3.0-or-later
"""The provider authorities belong to the package build-apk.sh names, not to upstream's.

aapt2's --rename-manifest-package leaves authorities as they are. WatchSettings asks for the package's own, and two
installed apps cannot have the same one.
"""
import pathlib
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
A = "{http://schemas.android.com/apk/res/android}"
PACKAGE = re.search(r"--rename-manifest-package (\S+)", (ROOT / "scripts/build-apk.sh").read_text()).group(1)


class PackageIds(unittest.TestCase):
    def setUp(self):
        self.app = ET.parse(ROOT / "app/AndroidManifest.xml").getroot().find("application")
        self.authorities = [p.get(A + "authorities") for p in self.app.iter("provider")]

    def test_manifest(self):
        self.assertTrue(self.authorities)
        for name in self.authorities:
            self.assertTrue(name.startswith(PACKAGE + "."), name)
        for activity in self.app.iter("activity"):
            affinity = activity.get(A + "taskAffinity")
            if affinity:
                self.assertTrue(affinity.startswith(PACKAGE + "."), affinity)

    def test_sources(self):
        for file in (ROOT / "app/src/dev/idroid/panel").glob("*.java"):
            text = file.read_text()
            used = re.findall(r'\bAUTHORITY = "([^"]+)"', text)
            used += [PACKAGE + s for s in re.findall(r'"content://" \+ c\.getPackageName\(\) \+ "([^"]+)"', text)]
            for name in used:
                self.assertIn(name, self.authorities, file.name)


if __name__ == "__main__":
    unittest.main()
