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
}
