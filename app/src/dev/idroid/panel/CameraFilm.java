// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * The camera's own 4K pictures of a film, which go from it to the phone's encoder without a copy. iOS gets and gives back
 * pictures of 1080p as ever, and says with each that a frame is to be encoded; which one is told by what the picture shows, as
 * iOS leaves some out and sends no time along.
 */
final class CameraFilm {
    /** Settings switch, off by default. The one before it, camera_4k, no longer counts: it was turned on for a test and left on. */
    static final String ENABLED = "camera_4k_films";
    static final int WIDTH = 3840, HEIGHT = 2160;
    /** Frames that wait for a busy iOS at most. */
    static final int WAITING = 14;
    /** Pictures of 12 MB kept for iOS to come back to: during a film, before one, and with those the camera and the encoder have. */
    private static final int KEPT = 17, BEFORE = 6, ALL = KEPT + 4;
    /** Whether a film is made. */
    volatile boolean films;
    private volatile boolean ending;
    static volatile CameraFilm current;
    /** This phone's camera does not give them beside the others. */
    static volatile boolean refused;

    /** What a picture sent to iOS shows, at 128 points of the part a film has. */
    static final class Prints {
        private static final int ACROSS = 16, DOWN = 8, MOST = 40;
        /** Further off than this, on average, it is another picture. */
        private static final int ALIKE = 12;
        private final ArrayDeque<byte[]> prints = new ArrayDeque<>();
        private final ArrayDeque<Long> times = new ArrayDeque<>();

        /** Of the 16:9 middle of the NV12 picture at `at`, as the provider cuts it out (guest/camera/provider.m). */
        static byte[] of(byte[] p, int at, int w, int h) {
            int high = Math.min(h, w * 9 / 16 & ~1), top = (h - high) / 2 & ~1;
            byte[] all = new byte[ACROSS * DOWN];
            for (int y = 0; y < DOWN; y++) for (int x = 0; x < ACROSS; x++)
                all[y * ACROSS + x] = p[at + (top + high * (2 * y + 1) / (2 * DOWN)) * w + w * (2 * x + 1) / (2 * ACROSS)];
            return all;
        }

        void add(byte[] print, long time) {
            prints.addLast(print);
            times.addLast(time);
            if (prints.size() > MOST) { prints.removeFirst(); times.removeFirst(); }
        }

        /** The time of the picture most like it of those after `after`; of none like it, the one next to `after`; -1 for none. */
        long find(byte[] print, long after) {
            long best = -1, next = -1;
            int least = Integer.MAX_VALUE;
            Iterator<Long> t = times.iterator();
            for (byte[] of : prints) {
                long time = t.next();
                if (time <= after) continue;
                if (next < 0) next = time;
                int off = 0;
                for (int i = 0; i < of.length; i++) off += Math.abs((of[i] & 255) - (print[i] & 255));
                if (off < least) { least = off; best = time; }
            }
            return least <= ALIKE * ACROSS * DOWN ? best : next;
        }
    }

    private final ImageReader reader;
    private final ArrayDeque<Image> images = new ArrayDeque<>();
    /** What is added to their times for those of the pictures iOS gets, in ns. */
    private long later;
    private boolean told;

    /**
     * Pictures for a video encoder may have their time by the clock that stands still while the phone sleeps
     * (OutputConfiguration.TIMESTAMP_BASE_DEFAULT), the others have it by the one that does not. 0 where this one has too.
     */
    static long later(long time, long awake, long always) {
        return Math.abs(awake - time) < Math.abs(always - time) ? always - awake : 0;
    }

    private long time(Image i) { return i.getTimestamp() + later; }
    private final Prints prints = new Prints();
    private long last = Long.MIN_VALUE;
    private boolean closed;
    private int exact, near;

    /** Null where it is not wanted or the camera has no such pictures at 30 a second. */
    static CameraFilm open(android.content.SharedPreferences prefs, CameraCharacteristics info, Handler handler) {
        if (Build.VERSION.SDK_INT < 29 || refused || info == null || !prefs.getBoolean(ENABLED, false)) return null;
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = new Size(WIDTH, HEIGHT);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.PRIVATE);
        if (sizes == null || !java.util.Arrays.asList(sizes).contains(size) || map.getOutputMinFrameDuration(ImageFormat.PRIVATE, size) > 34_000_000) {
            Log.w("iDroidCamera", "4K films: this camera has no such pictures");
            return null;
        }
        try { return new CameraFilm(handler); }
        catch (RuntimeException e) {
            Log.w("iDroidCamera", "4K films: no room for the pictures", e);
            return null;
        }
    }

    private CameraFilm(Handler handler) {
        reader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.PRIVATE, ALL, HardwareBuffer.USAGE_VIDEO_ENCODE);
        reader.setOnImageAvailableListener(this::come, handler);
        CameraFilm before = current;
        current = this;
        if (before != null) before.finish();
    }

    Surface surface() { return reader.getSurface(); }

    private synchronized void come(ImageReader from) {
        if (closed || ending) return;
        try {
            Image next = from.acquireNextImage();
            if (next == null) return;
            // Once: the two are read one after the other, and a frame is told from the next by its time.
            if (!told) {
                told = true;
                later = later(next.getTimestamp(), System.nanoTime(), SystemClock.elapsedRealtimeNanos());
                Log.i("iDroidCamera", "4K films: the camera's pictures come, their times " + later / 1_000_000 + " ms behind");
            }
            images.addLast(next);
            while (images.size() > (films ? KEPT : BEFORE)) images.removeFirst().close();
            notifyAll();
        } catch (IllegalStateException e) { Log.w("iDroidCamera", "4K films: a picture was left out", e); }
    }

    /** A picture on its way to iOS. */
    synchronized void sent(byte[] picture, int at, int w, int h, long time) { prints.add(Prints.of(picture, at, w, h), time); }

    /** The one to encode for a picture iOS gave, or with null for that just the newest; the caller's to close. Null after `wait` ms. */
    synchronized Image take(byte[] given, int w, int h, long wait) {
        long until = SystemClock.elapsedRealtime() + wait, time = given == null ? -1 : prints.find(Prints.of(given, 0, w, h), last);
        for (;;) {
            Image one = null;
            for (Image i : images) if (time(i) > last && (one == null || time < 0
                    || Math.abs(time(i) - time) < Math.abs(time(one) - time))) one = i;
            boolean right = one != null && (time < 0 || Math.abs(time(one) - time) < 10_000_000);
            long left = until - SystemClock.elapsedRealtime();
            // Its own comes with the picture sent to iOS or soon after it: one that is not there after this long is gone.
            if (right || one != null && left < wait - 100 || closed || left <= 0) {
                if (one == null || closed) return null;
                if (given != null) {
                    if (right && time >= 0) exact++; else near++;
                    last = time(one);
                }
                for (Iterator<Image> i = images.iterator(); i.hasNext(); ) {
                    Image old = i.next();
                    if (old != one && (given == null || time(old) > last)) continue;
                    i.remove();
                    if (old != one) old.close();
                }
                return one;
            }
            try { wait(left); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** For the log: how many frames were the very ones iOS meant. */
    synchronized String told() { return exact + " frames found, " + near + " by the nearest"; }

    /**
     * The camera gives no more. In the middle of a film iOS still has frames to be encoded: their pictures stay until those of the
     * camera opened next come, or the film ends. Closed at once, the encoder failed and the whole film was lost.
     */
    synchronized void close() {
        if (films && !closed && current == this) {
            ending = true;
            reader.setOnImageAvailableListener(null, null);
        } else finish();
    }

    /** The film ended. */
    static void ended() {
        CameraFilm left = current;
        if (left != null && left.ending) left.finish();
    }

    private synchronized void finish() {
        if (closed) return;
        closed = true;
        if (current == this) current = null;
        for (Image i : images) i.close();
        images.clear();
        reader.close();
        notifyAll();
    }
}
