// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Locale;

/** Several photos of a dark scene, made into one with less noise (app/jni/night.c). */
final class CameraNight {
    /** Settings switch, on by default. */
    static final String ENABLED = "camera_night_merge";
    /** Photos in a burst. More of them took over three seconds on a Xiaomi 17. */
    static final int PHOTOS = 4;
    /** From the shutter on, ms: what is there by then is all that is waited for, and from when on nothing is merged. iOS lost a photo that took 4 s. */
    static final int ENOUGH = 1500, NO_MERGE = 2300;

    /** More photos than usual are given the time they take, short of what iOS waits. */
    static int later(int photos) { return Math.max(0, photos - PHOTOS) * 350; }
    private final int size, limit;
    private int count;
    private long handle;

    private static long light(int iso, int boost) { return (long) iso * (boost <= 0 ? 100 : boost) / 100; }

    /** Whether the preview is seen in the dark. */
    static boolean dark(int iso, int boost) { return light(iso, boost) >= CameraTune.of(CameraTune.Item.NIGHT_FROM); }

    /**
     * How many photos to take in the light the preview is seen by: 1 unless it is dark, or dim and what the lens sees is
     * `enlarged` that many times: noise is enlarged with it, and taking that away is what makes a zoomed photo look painted.
     */
    static int photos(int iso, int boost, long freeMemory, float enlarged) {
        long all = light(iso, boost);
        boolean dim = enlarged >= 1.3f && all >= 300 && all * enlarged * enlarged >= CameraTune.of(CameraTune.Item.NIGHT_FROM);
        return !dim && !dark(iso, boost) || freeMemory < 3L << 29 ? 1 : (int) CameraTune.of(CameraTune.Item.NIGHT_PHOTOS);
    }

    /** Whether photos of this size can be merged (night_new); of others a burst would only give a grainy one. */
    static boolean fits(int w, int h) { return w >= 512 && h >= 512 && w <= 8192 && h <= 8192 && w % 16 == 0 && h % 16 == 0; }

    /** The average brightness a merged photo gets, from that of one of its photos: with less noise in it, the dark can be lifted. */
    static double target(double mean) { return mean >= 110 ? 0 : Math.min(mean * CameraTune.of(CameraTune.Item.NIGHT_LIFT), 110); }

    /** The average brightness of a picture's first `pixels` bytes from `at` on. */
    static double mean(byte[] picture, int at, int pixels) {
        long sum = 0;
        int n = 0;
        for (int i = 0; i < pixels; i += 101, n++) sum += picture[at + i] & 255;
        return n == 0 ? 0 : (double) sum / n;
    }

    /** Null when this phone cannot, or has no memory for it. */
    static CameraNight open(int w, int h, int frames) {
        if (!DisplayLink.LOADED) return null;
        long handle = create(w, h, frames);
        if (handle != 0) finish(handle, CameraTune.of(CameraTune.Item.NIGHT_SMOOTH), CameraTune.of(CameraTune.Item.NIGHT_DETAIL));
        return handle == 0 ? null : new CameraNight(handle, w * h * 3 / 2, frames);
    }

    private CameraNight(long handle, int size, int limit) {
        this.handle = handle;
        this.size = size;
        this.limit = limit;
    }

    synchronized boolean add(byte[] from, int at, long timestamp) {
        if (handle == 0 || at < 0 || from.length - at < size || !add(handle, from, at, timestamp)) return false;
        count++;
        return true;
    }

    /** Puts the merged photo at `at`, made as bright on average as `target` if that is not 0, and as dark as it is if that is less; the time of the photo it is based on, or 0 if there is none. */
    synchronized long merge(byte[] into, int at, double target) {
        if (handle == 0 || count == 0 || at < 0 || into.length - at < size) return 0;
        long start = System.nanoTime();
        double[] v = new double[23];
        long ts = merge(handle, into, at, size, target, v);
        StringBuilder sharp = new StringBuilder();
        for (int i = 0; i < count && i < 16; i++) sharp.append(String.format(Locale.ROOT, " %.2f", v[7 + i]));
        android.util.Log.i("iDroidCamera", String.format(Locale.ROOT, "night photo: %d of %d taken, based on %.0f, %.0f used (%.0f%% of them), noise %.1f, moved %.0f px,"
                + " sharpness%s, dark parts lifted %.2f (to a mean of %.0f), contrast %.2f, merged in %d ms", count, limit, v[0], v[1], v[2] * 100, v[3], v[4], sharp, v[5], target, v[6], (System.nanoTime() - start) / 1_000_000));
        return ts;
    }

    synchronized void close() {
        if (handle != 0) destroy(handle);
        handle = 0;
    }

    private static native long create(int w, int h, int frames);
    private static native void destroy(long handle);
    private static native void finish(long handle, double smooth, double detail);
    private static native boolean add(long handle, byte[] src, int at, long timestamp);
    private static native long merge(long handle, byte[] dst, int at, int size, double target, double[] stats);
}
