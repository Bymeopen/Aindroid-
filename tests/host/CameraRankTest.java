// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public class CameraRankTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }

    public static void main(String[] a) {
        eq("fps prefers fixed 30", "30,30", CameraRank.bestFps(new int[][] {{15, 30}, {30, 30}, {24, 30}, {15, 60}}, 30)[0] + "," + CameraRank.bestFps(new int[][] {{15, 30}, {30, 30}, {24, 30}, {15, 60}}, 30)[1]);
        eq("fps without fixed picks highest lower", "24,30", CameraRank.bestFps(new int[][] {{15, 30}, {24, 30}}, 30)[0] + "," + CameraRank.bestFps(new int[][] {{15, 30}, {24, 30}}, 30)[1]);
        eq("fps none fit", true, CameraRank.bestFps(new int[][] {{60, 60}}, 30) == null);
        eq("fps null ranges", true, CameraRank.bestFps(null, 30) == null);
        eq("af picture first", 4, CameraRank.bestAfMode(new int[] {0, 1, 3, 4}));
        eq("af video when no picture", 3, CameraRank.bestAfMode(new int[] {0, 1, 3}));
        eq("af auto only", 1, CameraRank.bestAfMode(new int[] {0, 1}));
        eq("af none", -1, CameraRank.bestAfMode(new int[] {0}));
        eq("af null", -1, CameraRank.bestAfMode(null));
        eq("af state name", "focused-locked", CameraRank.afStateName(4));
        eq("stabilization whole stream first", 2, CameraRank.bestStabilization(new int[] {0, 1, 2}));
        eq("stabilization video only", 1, CameraRank.bestStabilization(new int[] {0, 1}));
        eq("stabilization none", -1, CameraRank.bestStabilization(new int[] {0}));
        eq("stabilization null", -1, CameraRank.bestStabilization(null));
        System.out.println(fails == 0 ? "CameraRankTest: all passed" : "CameraRankTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
