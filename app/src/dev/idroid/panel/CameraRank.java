// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Orders camera ids best first (stable), so the first usable rear camera is the main one, not a depth sensor. */
final class CameraRank {
    /** Added to a logical multi-camera's score: it fronts the physical lenses and is the phone's main camera. */
    static final long LOGICAL_BONUS = 1L << 40;

    private CameraRank() {}

    /** Ids sorted by descending score; equal scores keep Android's order. Missing scores count as 0. */
    static List<String> order(String[] ids, Map<String, Long> score) {
        List<String> list = new ArrayList<>(Arrays.asList(ids));
        list.sort((a, b) -> Long.compare(score.getOrDefault(b, 0L), score.getOrDefault(a, 0L)));
        return list;
    }

    /**
     * The AE fps range to ask for: among ranges whose upper end is at most `cap`, the one with the highest
     * upper end, then the highest lower end ([30,30] where there is one), so the camera does not drop to 15 fps
     * in dim light. Null when no range fits.
     */
    static int[] bestFps(int[][] ranges, int cap) {
        int[] best = null;
        if (ranges == null) return null;
        for (int[] r : ranges) {
            if (r == null || r.length != 2 || r[1] > cap) continue;
            if (best == null || r[1] > best[1] || (r[1] == best[1] && r[0] > best[0])) best = r;
        }
        return best;
    }

    /** The AF mode to ask for: continuous picture, else continuous video, else auto; -1 when the camera has none. */
    static int bestAfMode(int[] modes) {
        if (modes == null) return -1;
        int[] order = {4, 3, 1};  // CONTINUOUS_PICTURE, CONTINUOUS_VIDEO, AUTO
        for (int want : order) for (int m : modes) if (m == want) return want;
        return -1;
    }

    /** Name of a CONTROL_AF_STATE value, for the log. */
    static String afStateName(Integer s) {
        if (s == null) return "?";
        switch (s) {
            case 0: return "inactive";
            case 1: return "passive-scan";
            case 2: return "passive-focused";
            case 3: return "active-scan";
            case 4: return "focused-locked";
            case 5: return "not-focused-locked";
            case 6: return "passive-unfocused";
            default: return "state" + s;
        }
    }
}
