// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;

/** What the user can set of the camera, each a choice of a few steps (SettingsActivity.cameraTune). Read as the camera opens. */
final class CameraTune {
    /** One setting: its key, its steps' values and which of them is meant for everyone. */
    enum Item {
        TONE("tone", 0, 0, 1, 2),  // who makes the picture of the sensor's light: the phone's camera, or tone() plain or as an iPhone's
        STYLE("style", 1, 0, 1, 2),
        CONTRAST("contrast", 2, -.16, -.08, 0, .08, .16),
        COLOUR("colour", 2, -.2, -.1, 0, .1, .2),
        WARMTH("warmth", 2, -5, -2.5, 0, 2.5, 5),
        LIGHT("light", 2, -.2, -.1, 0, .1, .2),
        SHADOWS("shadows", 2, -.3, -.15, 0, .15, .3),
        HIGHLIGHTS("highlights", 2, -.3, -.15, 0, .15, .3),  // held back above 0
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
    static final double[][] STYLES = {{0, 1, 0, 0}, {.05, 1.04, 1.2, .02}, {.2, 1.3, 0, .08}};

    /**
     * All settings at once, by the steps that are not as usual. Neither Apple nor Samsung tells the values of its own: these
     * come from what tests found of the pictures (dxomark.com on the iPhone 18 Pro and the Galaxy S26 Ultra).
     */
    enum Profile {
        USUAL(),
        /** Natural, photos not sharpened much, lights that keep their detail. */
        IPHONE(Item.HIGHLIGHTS, 3, Item.PHOTO_SHARP, 1),
        /** Bright, strong colours, lifted shadows, sharpened, and films without noise. */
        SAMSUNG(Item.STYLE, 2, Item.SHADOWS, 3, Item.HIGHLIGHTS, 3, Item.FILM_SHARP, 2, Item.NIGHT_LIFT, 2, Item.NIGHT_SMOOTH, 0, Item.NIGHT_DETAIL, 2),
        /** The phone's camera as it is. */
        PHONE(Item.STYLE, 0, Item.FILM_SHARP, 0, Item.SHUTTER, 1);

        private final java.util.EnumMap<Item, Integer> other = new java.util.EnumMap<>(Item.class);

        Profile(Object... pairs) {
            for (int i = 0; i < pairs.length; i += 2) other.put((Item) pairs[i], (Integer) pairs[i + 1]);
        }

        int step(Item i) {
            Integer at = other.get(i);
            return at == null ? i.usual : at;
        }

        void set(SharedPreferences prefs) {
            SharedPreferences.Editor e = prefs.edit();
            for (Item i : Item.values()) if (step(i) == i.usual) e.remove(i.key); else e.putInt(i.key, step(i));
            e.apply();
        }

        /** The one the settings are those of, or null. */
        static Profile of(SharedPreferences prefs) {
            for (Profile p : values()) {
                boolean same = true;
                for (Item i : Item.values()) same &= p.step(i) == i.step(prefs);
                if (same) return p;
            }
            return null;
        }
    }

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
        if (prefs != null && DisplayLink.LOADED && !java.util.Arrays.equals(l, new double[] {0, 1, 0, 0, 0, 0})) make(made = new byte[768], l[0], l[1], l[2], l[3], l[4], l[5]);
        tables = made;
    }

    /**
     * The brightness of a picture, 0 to 1, for the light x that the sensor measured. Camera2 has the camera use it in place of its
     * maker's own (TONEMAP_MODE_CONTRAST_CURVE), which makes the contrast and much of the colours. kind 1: sRGB's and nothing
     * else. 2: with dark places lifted and bright ones held back, as an iPhone's pictures look; Apple does not publish its own.
     */
    static double tone(double x, int kind) {
        if (kind == 2) x = x * 1.6 / (1 + x * 0.6);
        double y = x <= 0.0031308 ? 12.92 * x : 1.055 * Math.pow(x, 1 / 2.4) - 0.055;
        if (kind == 2) y -= 0.08 * Math.sin(2 * Math.PI * y) / (2 * Math.PI);
        return Math.max(0, Math.min(1, y));
    }

    /** tone() at `n` places, close together in the dark where it is steep: x, y, x, y and so on. */
    static float[] curve(int n, int kind) {
        float[] all = new float[2 * n];
        for (int i = 0; i < n; i++) {
            double at = (double) i / (n - 1), x = at * at;
            all[2 * i] = (float) x;
            all[2 * i + 1] = (float) tone(x, kind);
        }
        return all;
    }

    /** The style with the single settings on top. */
    static double[] look(double[] values) {
        double[] s = STYLES[(int) values[Item.STYLE.ordinal()]];
        return new double[] {s[0] + values[Item.CONTRAST.ordinal()], s[1] + values[Item.COLOUR.ordinal()],
                s[2] + values[Item.WARMTH.ordinal()], s[3] + values[Item.LIGHT.ordinal()],
                values[Item.SHADOWS.ordinal()], values[Item.HIGHLIGHTS.ordinal()]};
    }

    static CameraTune load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        renew(prefs);
        return now = new CameraTune(prefs);
    }

    /** The iPhone profile as it was up to coba52: it took the noise reduction back, and dark places swarmed with grain. */
    private static final Object[] GRAINY = {Item.HIGHLIGHTS, 4, Item.FILM_STEADY, 2, Item.FILM_SHARP, 0, Item.PHOTO_SHARP, 1, Item.PHOTO_NOISE, 1, Item.NIGHT_SMOOTH, 0};

    /** Who had chosen that one gets it as it is now. Anything else is the user's own. */
    static void renew(SharedPreferences prefs) {
        java.util.EnumMap<Item, Integer> was = new java.util.EnumMap<>(Item.class);
        for (int i = 0; i < GRAINY.length; i += 2) was.put((Item) GRAINY[i], (Integer) GRAINY[i + 1]);
        for (Item i : Item.values()) if (i.step(prefs) != was.getOrDefault(i, i.usual)) return;
        Profile.IPHONE.set(prefs);
    }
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

    private static native void make(byte[] into, double contrast, double saturation, double warmth, double light, double shadows, double highlights);
    private static native void apply(byte[] tables, byte[] picture, int at, int w, int h);
}
