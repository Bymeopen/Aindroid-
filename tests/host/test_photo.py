# SPDX-License-Identifier: GPL-3.0-or-later
"""A photo's conversion for iOS (app/jni/photo.c) against the one in Java (CameraYuv)."""
import pathlib
import random
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
JAVA = """package dev.idroid.panel;
public class Photo {
    public static void main(String[] a) throws Exception {
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        byte[] in = System.in.readAllBytes(), out = new byte[w * h * 3 / 2];
        int[] rows = new int[2 * w];
        for (int y = 0; y < h; y += 2) {
            for (int i = 0; i < 2 * w; i++) {
                int at = (y + i / w) * (4 * w + 12) + 4 * (i % w);
                rows[i] = 255 << 24 | (in[at] & 255) << 16 | (in[at + 1] & 255) << 8 | in[at + 2] & 255;
            }
            CameraYuv.argbRowPairToNv12(rows, w, out, y * w, w * h + y / 2 * w);
        }
        System.out.write(out);
        System.out.flush();
    }
}
"""


class Photo(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cc") and shutil.which("javac"), "requires a C compiler and Java")
    def test_photo(self):
        with tempfile.TemporaryDirectory() as folder:
            program, java = f"{folder}/phototest", pathlib.Path(folder, "Photo.java")
            subprocess.run(["cc", "-O3", "-Wall", "-Wextra", "-Werror", "-o", program, str(ROOT / "tests/host/phototest.c"),
                            str(ROOT / "app/jni/photo.c")], check=True, timeout=60)
            java.write_text(JAVA)
            subprocess.run(["javac", "-nowarn", "-d", folder, str(java), str(ROOT / "app/src/dev/idroid/panel/CameraYuv.java")],
                           check=True, capture_output=True, timeout=60)
            chance = random.Random(1)
            for w, h in ((2, 2), (34, 6), (640, 480)):
                pixels = b"".join(chance.randbytes(4 * w + 12) if y % 3 else bytes([y % 2 * 255]) * (4 * w + 12) for y in range(h))
                there = subprocess.run(["java", "-cp", folder, "dev.idroid.panel.Photo", str(w), str(h)], input=pixels,
                                       capture_output=True, check=True, timeout=60).stdout
                here = [subprocess.run([program, str(w), str(h), t], input=pixels, capture_output=True, check=True, timeout=60).stdout
                        for t in "01"]
                self.assertEqual(here[0], there)
                y, uv = there[:w * h], there[w * h:]
                pairs = [uv[i:i + 2] for i in range(0, len(uv), 2)]
                self.assertEqual(here[1], y[::-1] + b"".join(reversed(pairs)))


if __name__ == "__main__":
    unittest.main()
