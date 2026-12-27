# SPDX-License-Identifier: GPL-3.0-or-later
"""The names Android wants unique on the device carry this app's package, not iDroid's."""

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAVA = ROOT / "app/src/dev/idroid/panel"
A = "{http://schemas.android.com/apk/res/android}"
# The installed package: scripts/build-apk.sh renames the manifest's.
PACKAGE = re.search(r"--rename-manifest-package (\S+)", (ROOT / "scripts/build-apk.sh").read_text()).group(1)


class ManifestTest(unittest.TestCase):
    def setUp(self):
        self.app = ET.parse(ROOT / "app/AndroidManifest.xml").getroot().find("application")
        self.authorities = {p.get(A + "name"): p.get(A + "authorities") for p in self.app.iter("provider")}

    def test_authorities_are_this_apps(self):
        # Android installs no second app with the same authority, and iDroid can be beside this one.
        for name, authority in self.authorities.items():
            self.assertTrue(authority.startswith(PACKAGE + "."), f"{name}: {authority}")

    def test_task_affinities_are_this_apps(self):
        for activity in self.app.iter("activity"):
            affinity = activity.get(A + "taskAffinity")
            if affinity:
                self.assertTrue(affinity.startswith(PACKAGE + "."), f"{activity.get(A + 'name')}: {affinity}")

    def test_code_asks_the_declared_authorities(self):
        # The companion watch builds it from the package's name: another one ends it at its start.
        self.assertIn('c.getPackageName() + ".watchsettings"', (JAVA / "WatchSettings.java").read_text())
        self.assertEqual(self.authorities[".WatchSettings"], PACKAGE + ".watchsettings")
        for name in ("AirDropProvider", "LogProvider", "IosFiles", "PrivilegeBinderProvider"):
            code = (JAVA / f"{name}.java").read_text()
            self.assertIn(f'"{self.authorities["." + name]}"', code, name)


if __name__ == "__main__":
    unittest.main()
