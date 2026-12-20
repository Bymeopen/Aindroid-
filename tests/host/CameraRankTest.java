// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class CameraRankTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }

    public static void main(String[] a) {
        // Android lists a depth sensor ("2", area 0) and a 2 MP helper ("3") before the logical main ("0").
        String[] ids = {"2", "3", "0", "1", "4"};
        Map<String, Long> s = new HashMap<>();
        s.put("2", 0L);
        s.put("3", 1600L * 1200);
        s.put("0", 4096L * 3072 + CameraRank.LOGICAL_BONUS);
        s.put("1", 0L);   // front
        s.put("4", 4000L * 3000);  // a physical lens listed separately
        List<String> o = CameraRank.order(ids, s);
        eq("main first", "0", o.get(0));
        eq("then bigger lens", "4", o.get(1));
        eq("then helper", "3", o.get(2));
        eq("ties keep Android order", "2,1", o.get(3) + "," + o.get(4));
        eq("missing score is 0", "x", CameraRank.order(new String[] {"x"}, new HashMap<>()).get(0));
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
        System.out.println(fails == 0 ? "CameraRankTest: all passed" : "CameraRankTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
