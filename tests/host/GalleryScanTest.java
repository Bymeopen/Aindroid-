// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public class GalleryScanTest {
    static int fails;
    static final List<String> got = new ArrayList<>();
    static boolean refuse;

    static void eq(String what, Object want, Object is) {
        if (want.equals(is)) return;
        fails++;
        System.out.println("FAIL " + what + ": want <" + want + "> got <" + is + ">");
    }

    static boolean copy(File f) {
        if (!refuse) got.add(f.getName());
        return !refuse;
    }

    /** What two looks copy: the first may find a file still being written. */
    static String looks(GalleryScan s, long now) throws Exception {
        got.clear();
        s.look(now, GalleryScanTest::copy);
        s.look(now + 3000, GalleryScanTest::copy);
        return got.toString();
    }

    static byte[] boxes(Object... typesAndSizes) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        for (int i = 0; i < typesAndSizes.length; i += 2) {
            int size = (Integer) typesAndSizes[i + 1];
            d.writeInt(size);
            d.writeBytes((String) typesAndSizes[i]);
            d.write(new byte[Math.max(0, size - 8)]);
        }
        return b.toByteArray();
    }

    public static void main(String[] a) throws Exception {
        File home = Files.createTempDirectory("gallery").toFile();
        File dir = new File(home, GalleryScan.DCIM + "/100APPLE");
        long now = System.currentTimeMillis();
        eq("no iOS yet", "[]", looks(new GalleryScan(home), now));
        eq("and no first look", false, new File(home, GalleryScan.STATE).exists());

        dir.mkdirs();
        Files.write(new File(dir, "IMG_0001.JPG").toPath(), new byte[9]);
        GalleryScan s = new GalleryScan(home);
        eq("what was there stays", "[]", looks(s, now));

        File photo = new File(dir, "IMG_0002.JPG");
        Files.write(photo.toPath(), new byte[5]);
        got.clear();
        s.look(now, GalleryScanTest::copy);
        eq("not at first sight", "[]", got.toString());
        Files.write(photo.toPath(), new byte[50]);
        s.look(now, GalleryScanTest::copy);
        eq("not while it grows", "[]", got.toString());
        s.look(now, GalleryScanTest::copy);
        eq("then once", "[IMG_0002.JPG]", got.toString());
        eq("and never again", "[]", looks(s, now));
        photo.setLastModified(now - 99_000);
        eq("nor when iOS touches it", "[]", looks(s, now));
        eq("nor after a restart", "[]", looks(new GalleryScan(home), now));

        s = new GalleryScan(home);
        looks(s, now);
        Files.write(new File(dir, "IMG_0003.HEIC").toPath(), boxes("ftyp", 16, "meta", 40, "mdat", 80));
        Files.write(new File(dir, "IMG_0003.AAE").toPath(), new byte[5]);
        Files.write(new File(dir, ".IMG_0003.JPG").toPath(), new byte[5]);
        eq("photo, not its side files", "[IMG_0003.HEIC]", looks(s, now));

        File movie = new File(dir, "IMG_0004.MOV");
        Files.write(movie.toPath(), boxes("ftyp", 20, "wide", 8, "mdat", 500));
        movie.setLastModified(now);
        eq("a video without its index", "[]", looks(s, now));
        eq("in the end as it is", "[IMG_0004.MOV]", looks(s, now + GalleryScan.QUIET_MS));
        movie = new File(dir, "IMG_0005.MOV");
        Files.write(movie.toPath(), boxes("ftyp", 20, "mdat", 500, "moov", 90));
        eq("a whole one", "[IMG_0005.MOV]", looks(s, now));

        Files.write(new File(dir, "IMG_0006.PNG").toPath(), new byte[5]);
        refuse = true;
        eq("no room", "[]", looks(s, now));
        refuse = false;
        eq("not tried at once", "[]", looks(s, now + 6000));
        eq("but later", "[IMG_0006.PNG]", looks(s, now + GalleryScan.RETRY_MS + 6000));

        photo.delete();
        looks(s, now);
        Files.write(photo.toPath(), new byte[7]);
        eq("a name used again", "[IMG_0002.JPG]", looks(s, now));
        File next = new File(home, GalleryScan.DCIM + "/101APPLE");
        next.mkdirs();
        Files.write(new File(next, "IMG_0002.JPG").toPath(), new byte[7]);
        eq("the next folder", "[IMG_0002.JPG]", looks(s, now));

        s.forget();
        Files.write(new File(dir, "IMG_0007.JPG").toPath(), new byte[5]);
        eq("taken while off", "[]", looks(s, now));
        Files.write(new File(dir, "IMG_0008.JPG").toPath(), new byte[5]);
        eq("taken after", "[IMG_0008.JPG]", looks(s, now));

        for (String real : a) {
            File f = new File(real);
            eq(real + " whole", true, GalleryScan.whole(f));
            byte[] all = Files.readAllBytes(f.toPath());
            File cut = new File(home, "cut.mov");
            Files.write(cut.toPath(), java.util.Arrays.copyOf(all, all.length - 1000));
            eq(real + " cut", false, GalleryScan.whole(cut));
        }
        System.out.println(fails == 0 ? "GalleryScanTest: all passed" : "GalleryScanTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
