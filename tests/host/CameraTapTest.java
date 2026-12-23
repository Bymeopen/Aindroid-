// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;

public class CameraTapTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (String.valueOf(want).equals(String.valueOf(got))) return;
        fails++;
        System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
    }

    static String at(float x, float y, int orientation, boolean video) {
        float[] p = CameraTap.point(x, y, 1220, 2656, orientation, video);
        return p == null ? "none" : Math.round(p[0] * 100) + "," + Math.round(p[1] * 100);
    }

    public static void main(String[] a) {
        CameraTap t = new CameraTap();
        t.follow(0, 100, 100, 1220, 0);
        eq("small move is still a tap", false, t.follow(2, 110, 105, 1220, 50));
        eq("tap", true, t.follow(1, 110, 105, 1220, 120));
        eq("one tap only", false, t.follow(1, 110, 105, 1220, 130));
        t.follow(0, 100, 100, 1220, 0);
        eq("long press", false, t.follow(1, 100, 100, 1220, 900));
        t.follow(0, 100, 100, 1220, 0);
        t.follow(2, 400, 100, 1220, 40);
        eq("a swipe that comes back", false, t.follow(1, 100, 100, 1220, 90));
        t.follow(0, 100, 100, 1220, 0);
        t.follow(5, 300, 300, 1220, 20);
        eq("second finger", false, t.follow(1, 100, 100, 1220, 90));

        float mid = 0.45f * 2656;
        eq("middle", "50,50", at(610, mid, 90, false));
        eq("middle of a video", "50,50", at(610, mid, 90, true));
        eq("upper left", "13,100", at(0, mid - 0.375f * 1220 * 4 / 3, 90, false));
        eq("right edge", "50,0", at(1220, mid, 90, false));
        eq("right edge of a video is inside", "50,13", at(1220, mid, 90, true));
        eq("sensor the other way up", "50,100", at(1220, mid, 270, false));
        eq("shutter button", "none", at(610, 2350, 90, false));
        eq("top bar", "none", at(610, 80, 90, false));
        eq("unknown mount", "none", at(610, mid, 0, false));
        eq("screen on its side", null, CameraTap.point(10, 10, 2656, 1220, 90, false));

        eq("area", "[1710, 1198, 676, 676]", Arrays.toString(CameraTap.area(new float[] {.5f, .5f}, 0, 0, 4096, 3072)));
        eq("area held inside", "[3420, 0, 676, 676]", Arrays.toString(CameraTap.area(new float[] {1, 0}, 0, 0, 4096, 3072)));
        eq("up a quarter screen is a stop brighter", 1f, CameraTap.stops(0, 1000, 1000 - 664, 2656));
        eq("down is darker, from where it was", -0.5f, CameraTap.stops(0.5f, 1000, 1664, 2656));
        eq("two stops at most", 2f, CameraTap.stops(1.5f, 2000, 0, 2656));
        eq("vertical", true, CameraTap.vertical(20, -200, 1220));
        eq("sideways", false, CameraTap.vertical(200, -200, 1220));
        eq("too short", false, CameraTap.vertical(0, 60, 1220));
        eq("sixths of a stop", 6, CameraTap.compensation(1, 1 / 6f, -24, 24));
        eq("camera's own limit", -3, CameraTap.compensation(-2, 1 / 6f, -3, 3));
        System.out.println(fails == 0 ? "CameraTapTest: all passed" : "CameraTapTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
