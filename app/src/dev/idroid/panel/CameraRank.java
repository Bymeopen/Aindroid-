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
}
