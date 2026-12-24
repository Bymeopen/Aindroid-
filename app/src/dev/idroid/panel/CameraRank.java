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

    /** How long a photo waits at most: for exposure, for focus, and for a lens that focus holds is on its way but not there. */
    static final long EXPOSURE_WAIT_MS = 300, FOCUS_WAIT_MS = 700, TAP_WAIT_MS = 1500, SCAN_WAIT_MS = 1700;

    /**
     * Whether a photo asked for `waited` ms ago waits on, by the latest frame's CONTROL_AF_STATE and CONTROL_AE_STATE.
     * After OneiOS's StillPlan.shutter (runtime/bridges/camera/backend_hal.rs, github.com/akshaynexus/OneiOS):
     *   Copyright (c) 2026 akshaynexus and OneiOS contributors, MIT licence (docs/licenses/OneiOS-MIT.txt).
     * There exposure has 850 ms; here 300, as the stream's exposure follows a phone in motion and rarely settles.
     */
    static boolean holdPhoto(Integer afState, Integer aeState, boolean tapped, long waited) {
        boolean metering = aeState != null && (aeState == 1 || aeState == 5);  // SEARCHING, PRECAPTURE
        if (metering && waited < EXPOSURE_WAIT_MS) return true;
        if (!scanning(afState)) return false;
        // An active scan ends by itself, locked or not; a passive one can go on for as long as the scene moves.
        return waited < (afState == 3 ? SCAN_WAIT_MS : tapped ? TAP_WAIT_MS : FOCUS_WAIT_MS);
    }

    /** How long a tap must wait so that focus scans start at least `gap` ms apart (0: now). */
    static long tapWait(long now, long last, long gap) {
        return last <= 0 || now < last ? 0 : Math.max(0, gap - (now - last));
    }

    /**
     * How many photos to merge into one at this sensitivity (ISO with the boost after the sensor): 1 unless it is dark. The
     * camera's own processing of a single one is better as long as it has light: measured on a Xiaomi 17 against its own
     * camera app, merged photos at ISO 150 to 900 were softer than the viewfinder, with black shadows and loud colours.
     */
    static int photos(Integer iso, Integer boost) {
        if (iso == null || iso <= 0) return 1;
        long all = (long) iso * (boost == null || boost <= 0 ? 100 : boost) / 100;
        return all < 1600 ? 1 : all < 2600 ? 4 : 7;
    }

    /**
     * Exposure for one of several photos to merge: {time in ns, ISO}, or null to leave it to the camera. The camera
     * keeps to very short times in the dark (10 ms at its highest ISO) and the photo stays black; several photos
     * bear longer ones, as the shaken are left out. `mean` is the preview's brightness, 0..255, or 0 to leave it as it is.
     */
    static long[] nightExposure(Integer iso, Integer boost, Long exposure, double mean, int minIso, int maxIso, long minTime, long maxTime) {
        return nightExposure(iso, boost, exposure, mean, minIso, maxIso, minTime, maxTime, 50_000_000);
    }

    /**
     * How much of the light to take the photos with, 1 for all: with less, lamps and sky keep what would be plain white, and
     * merging makes up for the noise. `white`: the share of the preview that is as bright as it gets.
     */
    static double dimmed(double white) {
        return white < 0.004 ? 1 : 0.5;
    }

    /** {time, ISO, boost} for that share of the light: less boost first, then ISO, and only then less time (lamps flicker). */
    static long[] dim(long[] all, double share, int minIso, long minTime) {
        double light = (double) all[0] * all[1] * all[2] * share;
        long boost = Math.max(100, Math.min(all[2], Math.round(light / all[0] / all[1])));
        long iso = Math.max(minIso, Math.min(all[1], Math.round(light / all[0] / boost)));
        return new long[] {Math.max(minTime, Math.min(all[0], Math.round(light / iso / boost))), iso, boost};
    }

    /** What the photo's mean brightness has to be, for one that was to get `more` times the light of the preview. */
    static double brightness(double mean, double more) { return Math.min(Math.max(mean, 125), mean * Math.pow(more, 1 / 2.2)); }

    /** The longest exposure that a moving hand does not smear, of `smear` pixels a second; the lens steadies some of it. */
    static long still(double smear) { return smear <= 0 ? 50_000_000 : (long) Math.min(50_000_000, 2.5 / smear * 1e9); }

    /** `most`: no longer than this, as far as the sensor's sensitivity makes up for it. */
    static long[] nightExposure(Integer iso, Integer boost, Long exposure, double mean, int minIso, int maxIso, long minTime, long maxTime, long most) {
        return nightExposure(iso, boost, exposure, mean, minIso, maxIso, minTime, maxTime, most, 100);
    }

    /**
     * And the boost after the sensor, up to `mostBoost`, as the third: used only for a hand that moves, as it adds noise
     * but no smear, and merging takes noise away.
     */
    static long[] nightExposure(Integer iso, Integer boost, Long exposure, double mean, int minIso, int maxIso, long minTime, long maxTime, long most, int mostBoost) {
        if (iso == null || iso <= 0 || exposure == null || exposure <= 0 || maxIso <= minIso) return null;
        double total = (double) iso * (boost == null || boost <= 0 ? 100 : boost) / 100 * exposure;
        // At its limit the camera wanted more light than it took: longer times too. Otherwise only a little is added,
        // by sensitivity alone, or people who move would blur more.
        double lift = mean > 0 && mean < NIGHT_MEAN ? Math.pow(NIGHT_MEAN / mean, 2.2) : 1;
        boolean moves = most < 50_000_000 && mostBoost > 100;
        double limit = moves ? maxIso * (mostBoost / 100.0) : maxIso;
        if (iso >= maxIso * 0.93) {
            total *= Math.min(moves ? 2 : 4, lift);
            lift = 1;
        } else lift = Math.min(1.6, lift);
        // Whole periods of the lamps' flicker, which the camera's own time tells: 1/100 s, or 1/120 s.
        double r100 = exposure / 1e7, r120 = exposure * 120 / 1e9;
        double period = Math.abs(r120 - Math.rint(r120)) + 0.02 < Math.abs(r100 - Math.rint(r100)) && r120 > 0.9 ? 1e9 / 120 : 1e7;
        long steps = Math.max(1, Math.min((long) (50_000_000 / period), (long) Math.ceil(total / 800 / period)));
        long fewest = Math.max(1, (long) Math.ceil(total * lift / limit / period - 0.05));
        steps = Math.min(steps, Math.max(fewest, (long) (most / period)));
        long time = Math.max(minTime, Math.min(maxTime, Math.round(steps * period)));
        long sensor = Math.max(minIso, Math.min(maxIso, Math.round(total * lift / time)));
        long after = Math.max(100, Math.min(moves ? mostBoost : 100, Math.round(100 * total * lift / time / sensor)));
        return new long[] {time, sensor, after};
    }

    /**
     * The exposure for the stream while the phone moves, in ns, or 0 to leave it to the camera: a frame smeared by 20 ms
     * of walking stays smeared however well it is steadied. Always whole periods of the lamps' flicker. `smear`: pixels a
     * second in the stream; `now`: what was last asked for.
     */
    static long shutter(Integer iso, Integer boost, Long exposure, double smear, long now) {
        if (iso == null || iso <= 0 || exposure == null || exposure <= 0) return 0;
        double r100 = exposure / 1e7, r120 = exposure * 120 / 1e9;
        if (r100 < 1.5 && now == 0) return 0;  // short already
        if (smear < (now == 0 ? 150 : 60)) return 0;
        double period = Math.abs(r120 - Math.rint(r120)) + 0.02 < Math.abs(r100 - Math.rint(r100)) ? 1e9 / 120 : 1e7;
        double total = (double) iso * (boost == null || boost <= 0 ? 100 : boost) / 100 * exposure;
        long time = Math.round(Math.max(1, Math.ceil(total / MOST_STREAM_ISO / period - 0.05)) * period);
        // Near the limit between two times, each one's own numbers asked for the other, and the picture pumped bright and dark.
        if (now > 0 && (time < now && total > 0.8 * MOST_STREAM_ISO * time || time > now && total < 1.15 * MOST_STREAM_ISO * now))
            time = now;
        return time > 30_000_000 || now == 0 && time >= exposure ? 0 : time;
    }
    /** The exposure for a recording that begins, as if the phone moved, or 0 where that would cost more noise than it is worth to one held still. */
    static long recordShutter(Integer iso, Integer boost, Long exposure) {
        long time = shutter(iso, boost, exposure, 1000, 0);
        return time > 0 && (double) iso * (boost == null || boost <= 0 ? 100 : boost) / 100 * exposure / time <= 1600 ? time : 0;
    }
    /** Beyond this the noise is worse than the smear. */
    private static final double MOST_STREAM_ISO = 8000;
    private static final double NIGHT_MEAN = 70;
}
