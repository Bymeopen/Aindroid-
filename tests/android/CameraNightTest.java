// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** When photos are merged in the dark, and how bright the result gets. */
public final class CameraNightTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) {
        long free = 4L << 30;
        check(CameraNight.photos(64, 100, free, 1) == 1 && CameraNight.photos(800, 100, free, 1) == 1, "a single photo in good light");
        check(CameraNight.photos(2383, 100, free, 1) == 4 && CameraNight.photos(640, 200, free, 1) == 4, "a burst in the dark, by sensor and boost together");
        check(CameraNight.photos(4079, 1411, 1L << 30, 1) == 1, "a single photo with little memory free");
        check(CameraNight.photos(1200, 0, free, 1) == 4, "a camera that does not tell its boost has none");
        check(CameraNight.photos(400, 100, free, 1) == 1 && CameraNight.photos(400, 100, free, 1.97f) == 4, "a burst sooner where the picture is enlarged");
        check(CameraNight.photos(100, 100, free, 5) == 1 && CameraNight.photos(400, 100, free, 1.2f) == 1, "a single photo in daylight, zoomed or not");
        check(CameraNight.dark(1200, 100) && !CameraNight.dark(400, 100), "enlarged is not dark");
        check(CameraNight.target(60) == 75 && CameraNight.target(100) == 110 && CameraNight.target(140) == 0, "the dark is lifted, a bright picture is left");
        for (int m = 1; m < 110; m++) check(CameraNight.target(m) > m && CameraNight.target(m) <= 110, "never darker than it was: " + m);
        byte[] picture = new byte[9 + 1000];
        java.util.Arrays.fill(picture, 9, picture.length, (byte) 200);
        check(CameraNight.mean(picture, 9, 1000) == 200 && CameraNight.mean(picture, 9, 0) == 0, "brightness is counted without a sign");
        check(CameraNight.fits(4096, 3072) && !CameraNight.fits(4080, 3060) && !CameraNight.fits(4000, 3000), "a burst only of what can be merged");
        check(CameraNight.ENOUGH < CameraNight.NO_MERGE, "what came in time is merged");
        System.out.println("CameraNightTest ok");
    }
}
