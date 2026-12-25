// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Locale;

/** Several photos of a dark scene, made into one with less noise (app/jni/night.c). */
final class CameraNight {
    /** Settings switch, on by default. */
    static final String ENABLED = "camera_night_merge";
    private final int size, limit;
    private int count;
    private long handle;

    /** Null when this phone cannot, or has no memory for it. */
    static CameraNight open(int w, int h, int frames) {
        if (!DisplayLink.LOADED) return null;
        long handle = create(w, h, frames);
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
    private static native boolean add(long handle, byte[] src, int at, long timestamp);
    private static native long merge(long handle, byte[] dst, int at, int size, double target, double[] stats);
}
