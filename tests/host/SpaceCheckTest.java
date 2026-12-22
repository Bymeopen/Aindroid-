// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public class SpaceCheckTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }

    public static void main(String[] a) {
        long gb = 1L << 30;
        eq("plenty of room", true, SpaceCheck.fits(80 * gb, 6 * gb, 50 * gb));
        eq("exactly enough", true, SpaceCheck.fits(56 * gb, 6 * gb, 50 * gb));
        eq("copy would starve the install", false, SpaceCheck.fits(55 * gb, 6 * gb, 50 * gb));
        eq("no room at all", false, SpaceCheck.fits(1 * gb, 6 * gb, 50 * gb));
        System.out.println(fails == 0 ? "SpaceCheckTest: all passed" : "SpaceCheckTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
