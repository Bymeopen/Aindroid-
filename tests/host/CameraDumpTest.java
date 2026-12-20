// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public class CameraDumpTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }

    public static void main(String[] a) {
        eq("null", "null", CameraDump.format(null));
        eq("int array", "[1, 2, 3]", CameraDump.format(new int[] {1, 2, 3}));
        eq("float array", "[6.62]", CameraDump.format(new float[] {6.62f}));
        eq("nested", "[[0, 1], [2]]", CameraDump.format(new int[][] {{0, 1}, {2}}));
        eq("empty", "[]", CameraDump.format(new long[0]));
        eq("plain", "main", CameraDump.format("main"));
        System.out.println(fails == 0 ? "CameraDumpTest: all passed" : "CameraDumpTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
