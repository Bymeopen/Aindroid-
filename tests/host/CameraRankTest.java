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
        eq("passive scan moves the lens", true, CameraRank.scanning(1));
        eq("active scan moves the lens", true, CameraRank.scanning(3));
        for (int still : new int[] {0, 2, 4, 5, 6}) eq("lens at rest in state " + still, false, CameraRank.scanning(still));
        eq("no focus state", false, CameraRank.scanning(null));
        eq("photo in focus and exposed", false, CameraRank.holdPhoto(2, 2, false, 0));
        eq("exposure on its way", true, CameraRank.holdPhoto(2, 1, false, 299));
        eq("exposure never settles", false, CameraRank.holdPhoto(2, 1, false, 300));
        eq("exposure state unknown, or set by hand", false, CameraRank.holdPhoto(4, null, false, 0));
        eq("dark, flash wanted", false, CameraRank.holdPhoto(4, 4, false, 0));
        eq("lens on its way", true, CameraRank.holdPhoto(3, 2, false, 1699));
        eq("but not for ever", false, CameraRank.holdPhoto(3, 2, false, 1700));
        eq("passive scan", true, CameraRank.holdPhoto(1, 2, false, 699));
        eq("passive scan of a moving scene", false, CameraRank.holdPhoto(1, 2, false, 700));
        eq("passive scan after a tap", true, CameraRank.holdPhoto(1, 2, true, 1499));
        eq("focus failed", false, CameraRank.holdPhoto(5, 2, true, 0));
        eq("first tap", 0L, CameraRank.tapWait(5000, 0, 700));
        eq("tap during a scan", 500L, CameraRank.tapWait(5200, 5000, 700));
        eq("tap after a scan", 0L, CameraRank.tapWait(6000, 5000, 700));
        eq("daylight", 1, CameraRank.photos(50, 100));
        eq("indoors", 1, CameraRank.photos(877, 100));
        eq("dim", 4, CameraRank.photos(1600, 100));
        eq("night", 7, CameraRank.photos(2600, null));
        eq("boosted after the sensor", 7, CameraRank.photos(700, 400));
        eq("sensitivity unknown", 1, CameraRank.photos(null, 100));
        long[] e = CameraRank.nightExposure(1088, 100, 10_000_000L, 80, 64, 4079, 25950, 1_000_000_000L);
        eq("lit room: twice as long", 20_000_000L, e[0]);
        eq("and half the ISO", 544L, e[1]);
        e = CameraRank.nightExposure(4079, 100, 10_000_000L, 40, 64, 4079, 25950, 1_000_000_000L);
        eq("dark: 50 ms", 50_000_000L, e[0]);
        eq("and more light in all", true, e[0] / 1e7 * e[1] > 3 * 4079 && e[1] < 4079);
        e = CameraRank.nightExposure(4079, 100, 10_000_000L, 90, 64, 4079, 25950, 1_000_000_000L);
        eq("bright enough: no more light", true, Math.abs(e[0] / 1e7 * e[1] - 4079) < 5);
        e = CameraRank.nightExposure(2000, 100, 8_333_333L, 80, 64, 4079, 25950, 1_000_000_000L);
        eq("lamps at 60 Hz", 0L, Math.round(e[0] * 120 / 1e9 * 100) % 100);
        e = CameraRank.nightExposure(791, 100, 30_000_000L, 61, 64, 4079, 25950, 1_000_000_000L);
        eq("dim, not at the limit: more sensitivity, no more time", true, e[0] == 30_000_000L && e[1] > 1040 && e[1] < 1110);
        e = CameraRank.nightExposure(791, 100, 30_000_000L, 0, 64, 4079, 25950, 1_000_000_000L);
        eq("darkened on purpose", true, e[0] == 30_000_000L && e[1] == 791);
        eq("held still", 50_000_000L, CameraRank.still(50));
        eq("no white: all the light", 1.0, CameraRank.dimmed(0.001));
        eq("a lamp", 0.5, CameraRank.dimmed(0.01));
        eq("boost goes first", "[10000000, 800, 100]", java.util.Arrays.toString(CameraRank.dim(new long[] {10_000_000, 800, 200}, 0.5, 64, 25950)));
        eq("then ISO", "[10000000, 400, 100]", java.util.Arrays.toString(CameraRank.dim(new long[] {10_000_000, 800, 100}, 0.5, 64, 25950)));
        eq("then time", "[500000, 64, 100]", java.util.Arrays.toString(CameraRank.dim(new long[] {1_000_000, 64, 100}, 0.5, 64, 25950)));
        eq("as bright as seen", 90L, Math.round(CameraRank.brightness(90, 1)));
        eq("a bright scene stays so", 180L, Math.round(CameraRank.brightness(180, 2)));
        eq("a moving hand", 10_000_000L, CameraRank.still(250));
        e = CameraRank.nightExposure(2400, 100, 20_000_000L, 90, 64, 4079, 25950, 1_000_000_000L, 20_000_000L);
        eq("shorter when the hand moves", true, e[0] == 20_000_000L && e[1] == 2400);
        e = CameraRank.nightExposure(2400, 100, 20_000_000L, 90, 64, 4079, 25950, 1_000_000_000L, 5_000_000L);
        eq("but never darker", true, e[0] == 20_000_000L && e[1] == 2400);
        e = CameraRank.nightExposure(4000, 100, 30_000_000L, 60, 25, 4000, 25950, 1_000_000_000L, 20_000_000L, 300);
        eq("in the dark a moving hand gets a boost, not a smear", true, e[0] == 20_000_000L && e[1] == 4000 && e[2] > 150 && e[2] <= 300);
        e = CameraRank.nightExposure(4000, 100, 30_000_000L, 60, 25, 4000, 25950, 1_000_000_000L, 50_000_000L, 300);
        eq("a still one does not", true, e[0] == 50_000_000L && e[2] == 100);
        eq("walking in a lit room", 10_000_000L, CameraRank.shutter(1376, 100, 20_000_000L, 400, 0));
        eq("held still", 0L, CameraRank.shutter(1376, 100, 20_000_000L, 40, 0));
        eq("goes on while it moves a little", 10_000_000L, CameraRank.shutter(2752, 100, 10_000_000L, 100, 10_000_000L));
        eq("then ends", 0L, CameraRank.shutter(2752, 100, 10_000_000L, 40, 10_000_000L));
        eq("in the dark a compromise", 20_000_000L, CameraRank.shutter(4000, 100, 30_000_000L, 400, 0));
        eq("lamps at 60 Hz", 8_333_333L, CameraRank.shutter(1000, 100, 16_666_667L, 400, 0));
        eq("recording indoors by day", 8_333_333L, CameraRank.recordShutter(166, 100, 16_666_667L));
        eq("recording in the dark", 0L, CameraRank.recordShutter(1376, 100, 20_000_000L));
        eq("recording outside", 0L, CameraRank.recordShutter(50, 100, 2_000_000L));
        eq("recording, nothing known yet", 0L, CameraRank.recordShutter(null, null, null));
        // A Xiaomi 17 in the dark went from one to the other every second.
        eq("stays long at the limit", 16_666_667L, CameraRank.shutter(4079, 100, 16_666_667L, 400, 16_666_667L));
        eq("stays short at the limit", 8_333_333L, CameraRank.shutter(4079, 212, 8_333_333L, 400, 8_333_333L));
        eq("shorter with light enough", 8_333_333L, CameraRank.shutter(1500, 100, 16_666_667L, 400, 16_666_667L));
        eq("longer when it is darker", 16_666_667L, CameraRank.shutter(4079, 250, 8_333_333L, 400, 8_333_333L));
        eq("daylight", 0L, CameraRank.shutter(50, 100, 2_000_000L, 900, 0));
        eq("nothing known", true, CameraRank.nightExposure(null, 100, 10_000_000L, 80, 64, 4079, 0, 1) == null);
        System.out.println(fails == 0 ? "CameraRankTest: all passed" : "CameraRankTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
