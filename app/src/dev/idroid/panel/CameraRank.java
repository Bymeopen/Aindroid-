// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Pure helpers of the camera options (fps range, autofocus mode, focus state names). */
final class CameraRank {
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

    /** Preview stabilization (2) covers a YUV stream; plain video stabilization (1) otherwise; -1 for neither. */
    static int bestStabilization(int[] modes) {
        int best = -1;
        if (modes != null) for (int m : modes) if ((m == 1 || m == 2) && m > best) best = m;
        return best;
    }

    /** The lens is moving to find focus: a photo taken now is blurred. */
    static boolean scanning(Integer afState) {
        return afState != null && (afState == 1 || afState == 3);
    }

    /** How long a tap must wait so that focus scans start at least `gap` ms apart (0: now). */
    static long tapWait(long now, long last, long gap) {
        return last <= 0 || now < last ? 0 : Math.max(0, gap - (now - last));
    }

    /** How many photos to merge into one at this sensitivity (ISO with the boost after the sensor): 1 in good light. */
    static int photos(Integer iso, Integer boost) {
        if (iso == null || iso <= 0) return 1;
        long all = (long) iso * (boost == null || boost <= 0 ? 100 : boost) / 100;
        return all < 250 ? 1 : all < 700 ? 4 : 7;
    }
}
