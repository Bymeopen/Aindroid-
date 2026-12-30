// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;

/** What the user can set of the camera, each a choice of a few steps (SettingsActivity.cameraTune). Read as the camera opens. */
final class CameraTune {
    /** One setting: its key, its steps' values and which of them is meant for everyone. */
    enum Item {
        STYLE("style", 1, 0, 1, 2),
        CONTRAST("contrast", 2, -.16, -.08, 0, .08, .16),
        COLOUR("colour", 2, -.2, -.1, 0, .1, .2),
        WARMTH("warmth", 2, -5, -2.5, 0, 2.5, 5),
        LIGHT("light", 2, -.2, -.1, 0, .1, .2),
        EXPOSURE("exposure", 2, -2 / 3d, -1 / 3d, 0, 1 / 3d, 2 / 3d),
        FLICKER("flicker", 0, 3, 1, 2),  // CONTROL_AE_ANTIBANDING_MODE

        FILM_DATA("film_data", 2, 1, 1.5, 2, 3, 5),  // times what iOS asks for, about 7.7 Mbit/s at 1080p30
        FILM_STEADY("film_steady", 1, 1.12, 1.2, 1.3, 1.4),
        FILM_AHEAD("film_ahead", 2, 0, 100, 200),
        FILM_SHARP("film_sharp", 1, 0, 24, 56, 96),
        FILM_NOISE("film_noise", 0, -1, 2, 3, 0),  // NOISE_REDUCTION_MODE, -1 for the camera's choice

        SHUTTER("shutter", 0, 0, -1, 33, 20, 10, 5),  // ms at most; 0 by how the hand moves, -1 no limit
        NIGHT_PHOTOS("night_photos", 2, 2, 3, 4, 6),
        NIGHT_FROM("night_from", 1, 600, 1200, 2400),
        NIGHT_LIFT("night_lift", 1, 1, 1.25, 1.5),
        NIGHT_SMOOTH("night_smooth", 1, .6, 1, 1.4),
        NIGHT_DETAIL("night_detail", 1, 0, 1, 2),
        PHOTO_SHARP("photo_sharp", 0, 2, 1, 0),  // EDGE_MODE
        PHOTO_NOISE("photo_noise", 0, 2, 1, 3);  // NOISE_REDUCTION_MODE

        final String key;
        final int usual;
        final double[] steps;

        Item(String key, int usual, double... steps) {
            this.key = "camera_tune_" + key;
            this.usual = usual;
            this.steps = steps;
        }

        int step(SharedPreferences prefs) {
            int at = prefs.getInt(key, usual);
            return at < 0 || at >= steps.length ? usual : at;
        }
    }

    /** Contrast, colour, warmth and light of a style: as the phone's camera makes it, natural and a little warm, or vivid. */
    static final double[][] STYLES = {{0, 1, 0, 0}, {.05, 1.04, 1.2, .02}, {.14, 1.18, 0, .07}};

    private static volatile CameraTune now = new CameraTune(null);
    private final double[] values = new double[Item.values().length];
    private final String told;
    /** What the look makes of each brightness and colour, or null where it changes nothing. */
    private final byte[] tables;

    private CameraTune(SharedPreferences prefs) {
        StringBuilder t = new StringBuilder();
        for (Item i : Item.values()) {
            int at = prefs == null ? i.usual : i.step(prefs);
            values[i.ordinal()] = i.steps[at];
            if (at != i.usual) t.append(' ').append(i.key.substring(12)).append('=').append(at);
        }
        told = t.length() == 0 ? "usual" : t.substring(1);
        double[] l = look(values);
        byte[] made = null;
        if (prefs != null && DisplayLink.LOADED && (l[0] != 0 || l[1] != 1 || l[2] != 0 || l[3] != 0)) make(made = new byte[768], l[0], l[1], l[2], l[3]);
        tables = made;
    }

    /** The style with the single settings on top. */
    static double[] look(double[] values) {
        double[] s = STYLES[(int) values[Item.STYLE.ordinal()]];
        return new double[] {s[0] + values[Item.CONTRAST.ordinal()], s[1] + values[Item.COLOUR.ordinal()],
                s[2] + values[Item.WARMTH.ordinal()], s[3] + values[Item.LIGHT.ordinal()]};
    }

    static CameraTune load(Context context) { return now = new CameraTune(context.getSharedPreferences("panel", Context.MODE_PRIVATE)); }
    static CameraTune now() { return now; }
    static double of(Item i) { return now.values[i.ordinal()]; }

    /** Those that are not as usual, for the log. */
    @Override public String toString() { return told; }

    /** Gives an NV12 picture that starts at `at` the look asked for. */
    void apply(byte[] picture, int at, int w, int h) { if (tables != null) apply(tables, picture, at, w, h); }

    /**
     * The longest a photo may be exposed, in ns, or 0 for as long as the camera likes. smear: how many of the photo's pixels
     * the hand moves the picture in a second, below 0 if that is not known. The lens makes up for most of it, and no
     * gyroscope tells of people that move: so never very long, and never so short that only noise is left.
     */
    static long longest(double setting, double smear) {
        if (setting < 0) return 0;
        if (setting > 0) return (long) (setting * 1_000_000);
        return smear < 0 ? 20_000_000 : (long) (Math.max(10, Math.min(25, 8000 / Math.max(1, smear))) * 1_000_000);
    }

    /** Sensitivity and boost after it, in percent, that make up for an exposure of `cut` instead of `was` ns. */
    static int[] exposed(long was, long cut, int iso, int boost, int least, int most, int mostBoost) {
        double all = (double) iso * (boost <= 0 ? 100 : boost) / 100 * was / cut;
        int s = (int) Math.max(least, Math.min(most, Math.round(all)));
        return new int[] {s, (int) Math.max(100, Math.min(Math.max(100, mostBoost), Math.round(all * 100 / s)))};
    }

    private static native void make(byte[] into, double contrast, double saturation, double warmth, double light);
    private static native void apply(byte[] tables, byte[] picture, int at, int w, int h);
}
