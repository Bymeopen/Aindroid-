// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Which photo iOS is asked to delete next, and how a copy is told from another file (GalleryErase). */
public final class GalleryEraseTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    private static boolean same(byte[] a, byte[] b) throws IOException {
        return GalleryErase.same(new ByteArrayInputStream(a), new ByteArrayInputStream(b));
    }

    public static void main(String[] args) throws Exception {
        File home = Files.createTempDirectory("erase").toFile(), folder = new File(home, GalleryScan.DCIM + "/100APPLE");
        check(folder.mkdirs(), "folder");
        long now = 1_800_000_000_000L;
        for (int i = 1; i <= 4; i++) {
            File f = new File(folder, "IMG_" + i + ".JPG");
            Files.write(f.toPath(), new byte[i == 2 ? 0 : 10 * i]);
            check(f.setLastModified(now - (i == 3 ? 10_000 : 100_000)), "time");
        }
        Files.createSymbolicLink(new File(folder, "IMG_5.JPG").toPath(), new File(folder, "IMG_1.JPG").toPath());
        List<String> copied = Arrays.asList("100APPLE/IMG_9.JPG", "100APPLE/IMG_2.JPG", "100APPLE/IMG_3.JPG", "100APPLE/IMG_5.JPG", "100APPLE/IMG_1.JPG");
        Set<String> over = new HashSet<>();
        Set<Long> there = new HashSet<>(Arrays.asList(10L, 30L, 40L));
        check("100APPLE/IMG_1.JPG".equals(GalleryErase.next(home, copied, over, there, now)), "not one that is gone, empty, new or a link, nor IMG_4, which was not copied");
        over.add(GalleryErase.line("100APPLE/IMG_1.JPG", 10, now - 100_000));
        check(GalleryErase.next(home, copied, over, there, now) == null, "each once");
        check("100APPLE/IMG_3.JPG".equals(GalleryErase.next(home, copied, over, there, now + 60_000)), "a new one a minute later");
        Files.write(new File(folder, "IMG_1.JPG").toPath(), new byte[11]);
        check(new File(folder, "IMG_1.JPG").setLastModified(now - 90_000), "time");
        check(GalleryErase.next(home, copied, over, there, now) == null, "not one of a size Android has none of");
        there.add(11L);
        check("100APPLE/IMG_1.JPG".equals(GalleryErase.next(home, copied, over, there, now)), "another photo of the same name");
        check("100APPLE/IMG_3.JPG".equals(GalleryErase.next(home, copied, over, there, now + 60_000)), "the newest first");

        byte[] r = GalleryErase.request("100APPLE/IMG_1.JPG");
        check(r[0] == 1 && (r[1] & 255 | (r[2] & 255) << 8) == r.length - 3 && new String(r, 3, r.length - 3, "UTF-8").equals("DCIM/100APPLE/IMG_1.JPG"), "request");

        byte[] a = new byte[300_000], b = a.clone();
        check(same(a, b) && same(new byte[1 << 17], new byte[1 << 17]) && same(new byte[0], new byte[0]), "the same");
        b[299_999] = 1;
        check(!same(a, b) && !same(a, new byte[299_999]) && !same(new byte[1 << 17], new byte[(1 << 17) + 1]), "not the same");
    }
}
