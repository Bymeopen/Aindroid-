// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Each new photo and video goes to the gallery once, when it is whole. */
public class GalleryScanTest {
    private static File home, folder;
    private static final List<String> copied = new ArrayList<>();

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what + " " + copied);
    }

    private static void fresh() throws IOException {
        home = Files.createTempDirectory("gallery").toFile();
        folder = new File(home, GalleryScan.DCIM + "/100APPLE");
        folder.mkdirs();
        copied.clear();
    }

    private static void put(String name, byte[] b) throws IOException {
        Files.write(new File(folder, name).toPath(), b);
    }

    private static boolean take(File f) { return copied.add(f.getName()); }

    private static byte[] movie(boolean index) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        for (String box : index ? new String[] {"ftyp", "mdat", "moov"} : new String[] {"ftyp", "mdat"}) {
            d.writeInt(12);
            d.writeBytes(box);
            d.writeInt(0);
        }
        return b.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        long now = System.currentTimeMillis();
        fresh();
        put("IMG_0001.JPG", new byte[9]);
        GalleryScan s = new GalleryScan(home);
        s.look(now, GalleryScanTest::take);
        put("IMG_0002.JPG", new byte[9]);
        put("IMG_0003.MOV", movie(false));
        for (int i = 0; i < 4; i++) s.look(now, GalleryScanTest::take);
        check(copied.equals(Arrays.asList("IMG_0002.JPG")), "one new photo");
        put("IMG_0003.MOV", movie(true));  // the folder does not change by that
        for (int i = 0; i < 4; i++) s.look(now, GalleryScanTest::take);
        check(copied.equals(Arrays.asList("IMG_0002.JPG", "IMG_0003.MOV")), "the finished video");
        // The app's process ends; the next one goes on where this was.
        put("IMG_0004.PNG", new byte[9]);
        s = new GalleryScan(home);
        for (int i = 0; i < 3; i++) s.look(now, GalleryScanTest::take);
        check(copied.size() == 3 && copied.get(2).equals("IMG_0004.PNG"), "after a restart");
        // A copy that fails is tried again after RETRY_MS, though nothing in the folder changed.
        put("IMG_0005.JPG", new byte[9]);
        int[] tries = {0};
        for (int i = 0; i < 5; i++) s.look(now, f -> { tries[0]++; return false; });
        check(tries[0] == 1, "tries " + tries[0]);
        s.look(now + GalleryScan.RETRY_MS, GalleryScanTest::take);
        check(copied.size() == 4, "tried again");
        // Deleted in iOS, then another photo of that name.
        check(new File(folder, "IMG_0005.JPG").delete(), "delete");
        s.look(now, GalleryScanTest::take);
        put("IMG_0005.JPG", new byte[10]);
        for (int i = 0; i < 3; i++) s.look(now, GalleryScanTest::take);
        check(copied.size() == 5, "a name used again");
        // A new folder.
        File next = new File(folder.getParentFile(), "101APPLE");
        check(next.mkdir(), "mkdir");
        Files.write(new File(next, "IMG_1000.HEIC").toPath(), movie(true));
        for (int i = 0; i < 3; i++) s.look(now, GalleryScanTest::take);
        check(copied.size() == 6, "a new folder");
        // Off and on again: only what is new from then on.
        s.forget();
        put("IMG_0006.JPG", new byte[9]);
        for (int i = 0; i < 3; i++) s.look(now, GalleryScanTest::take);
        put("IMG_0007.JPG", new byte[9]);
        for (int i = 0; i < 3; i++) s.look(now, GalleryScanTest::take);
        check(copied.size() == 7 && copied.get(6).equals("IMG_0007.JPG"), "off and on");

        fresh();
        for (int i = 0; i < 20000; i++) new File(folder, "IMG_" + i + ".JPG").createNewFile();
        s = new GalleryScan(home);
        s.look(now, GalleryScanTest::take);
        Thread.sleep(2100);  // the folder has rested
        now = System.currentTimeMillis();
        s.look(now, GalleryScanTest::take);
        long began = System.nanoTime();
        for (int i = 0; i < 20; i++) s.look(now, GalleryScanTest::take);
        System.out.println("  20000 photos: " + (System.nanoTime() - began) / 20_000_000.0 + " ms a look");
        System.out.println("GalleryScanTest passed");
    }
}
