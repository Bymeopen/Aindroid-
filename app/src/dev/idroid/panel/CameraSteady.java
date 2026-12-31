// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.util.SizeF;
import java.util.Locale;

/**
 * Steadies the camera's stream with the phone's gyroscope (app/jni/stabilize.c): frames of `source`
 * go in, steadied ones of `output` come out, with the picture's edges given up to have room for it.
 * The camera's own stabilization, optical too, must be off: the gyroscope cannot see what they move.
 */
final class CameraSteady implements SensorEventListener {
    /** Settings switch, on by default; with it off the camera's own stabilization is asked for. */
    static final String ENABLED = "camera_stabilize_gyro";
    /** How much of the picture's edges is given up. */
    private final double crop;
    double crop() { return crop; }
    private final long aheadNs;
    /**
     * How long a recording's frames are held back at most, for their view to be planned by what the phone does next. Each keeps
     * the time it was taken, which is what iOS sets it to the sound by; only the viewfinder is that much later.
     */
    static final long AHEAD_NS = 200_000_000;
    /** The most frames held back for that, at 30 a second. */
    static final int HELD = 8;
    /**
     * iOS's viewfinder leaves out every other frame that comes over 100 ms later than the stream's first one did
     * (guest/camera/preview-layer.m). Frames wait no longer than that allows.
     */
    private static final long LATE_NS = 80_000_000, FRAME_NS = 34_000_000;

    /**
     * Whether the oldest frame held is to be drawn now and not when the next one comes. age: ns since it was taken; first: the
     * same for the stream's first frame, when it was sent; span: ns to the newest frame held; more: ns by which drawing and
     * sending a frame takes longer lately than it took with the first.
     */
    static boolean due(long age, long first, long span, int held, long more) {
        return held >= HELD || span >= Math.min(AHEAD_NS, (long) CameraTune.of(CameraTune.Item.FILM_AHEAD) * 1_000_000) || age + FRAME_NS + Math.max(0, more) > first + LATE_NS;
    }
    /**
     * How many frames are held back, kept the same from frame to frame. Decided for each by its age alone it was one more here and
     * one less there, as they come a few ms early or late: two frames together, then none, and the viewfinder jerked at 30 a second.
     */
    static final class Steps {
        private int most = HELD, spare;

        /** With n held the oldest is to go. */
        boolean due(int n) { return n >= most; }

        /** It had to go with n held, or it would have been late: so few from now on. */
        void late(int n) {
            if (n < most) most = n;
            spare = 0;
        }

        /** It went in time. enough: one more could have been waited for. After two seconds of that, one more is. */
        void room(boolean enough) {
            spare = enough ? spare + 1 : 0;
            if (spare < 60 || most >= HELD) return;
            most++;
            spare = 0;
        }
    }

    /** The gyroscope did not match the picture on this phone: not used again until the app restarts. */
    static volatile boolean refused;
    // Right, down and forward of an upright phone's picture as the sensor reads it (a quarter turn),
    // in the phone's own axes. CameraLink turns every camera's picture to this orientation.
    private static final double[] BACK = {0, -1, 0, -1, 0, 0, 0, 0, -1}, FRONT = {0, -1, 0, 1, 0, 0, 0, 0, 1};
    private static final int LOG_FRAMES = 300;

    private final SensorManager sensors;
    private final HandlerThread thread = new HandlerThread("camera-gyro");
    private final boolean upsideDown;
    private final int needed, sourceWidth, sourceHeight;
    private long handle;
    private volatile long exposure = 10_000_000, skew = 15_000_000;
    /** The focal length at the camera's zoom ratio `base`, where iOS's own zoom is 1. */
    private final double focal, base;
    /** The ratio last asked of the camera, for one that does not tell what it has. */
    private volatile double asked;
    private double drawn;
    /** The camera's zoom ratio of the latest frames: a result can come before its picture, or after. */
    private final long[] zoomTimes = new long[16];
    private final float[] zooms = new float[16];
    private int zoomCount;
    private long spent, recent;
    private int logged;
    private int frames;
    /** Frames that came more than half a frame late or not at all, by the camera's own times. */
    private int gaps;
    private long before;
    /** How fast the phone turns just now, in rad/s. */
    private volatile double turning;
    private byte[] scratch;
    private final Context context;
    /** Tells the phone how soon a frame has to be drawn, for it to choose fast enough cores. */
    private android.os.PerformanceHintManager.Session hint;
    private boolean hinted;
    /** A frame is drawn while the one before it is sent: well within 33 ms is soon enough, and leaves the fast cores to iOS. */
    private static final long DRAW_NS = 16_000_000;

    /** What drawing a frame takes lately, in ns, and whether it was too long: the rest of the recording is then not sharpened. */
    private double pace;
    private boolean plain;
    /** For firm(): not at all. */
    static final int PLAIN = -1;
    /** Half a frame's time. Beyond it the phone is hot or iOS busy, and frames that come are worth more than crisp ones that do not. */
    static boolean tooSlow(double ns) { return ns > FRAME_NS / 2.0; }

    /** On the thread that draws. */
    private void hint(long took) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        if (!hinted) {
            hinted = true;
            try {
                int[] others = threads(handle), all = java.util.Arrays.copyOf(others, others.length + 1);
                all[others.length] = android.os.Process.myTid();
                android.os.PerformanceHintManager m = context.getSystemService(android.os.PerformanceHintManager.class);
                hint = m == null ? null : m.createHintSession(all, DRAW_NS);
                Log.i("iDroidCamera", "gyro stabilization: " + all.length + " threads, speed hints " + (hint == null ? "not offered" : "given"));
            } catch (RuntimeException e) {
                Log.w("iDroidCamera", "gyro stabilization: no speed hints", e);
            }
        }
        if (hint != null && took > 0) hint.reportActualWorkDuration(took);
    }

    /** degrees: how far CameraLink turns the picture. Null when this phone or camera cannot. */
    static CameraSteady open(Context context, CameraCharacteristics c, boolean front, int degrees, Float zoom, Size source, Size output) {
        if (refused || !DisplayLink.LOADED || (degrees != 0 && degrees != 180)) return null;
        Integer clock = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        if (clock == null || clock != CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) return null;
        SensorManager sensors = context.getSystemService(SensorManager.class);
        Sensor gyro = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        double focal = focal(c, source) * (zoom == null ? 1 : zoom);
        if (gyro == null || !(focal > 0)) return null;
        long handle = create(source.getWidth(), source.getHeight(), output.getWidth(), output.getHeight(), focal,
                front ? FRONT : BACK, CameraTune.of(CameraTune.Item.FILM_STEADY));
        if (handle == 0) return null;
        firm(handle, (int) CameraTune.of(CameraTune.Item.FILM_SHARP));
        CameraSteady s = new CameraSteady(context.getApplicationContext(), sensors, handle, degrees == 180, source, output, focal, zoom == null ? 1 : zoom);
        s.thread.start();
        if (!sensors.registerListener(s, gyro, 5000, 0, new Handler(s.thread.getLooper()))) {
            s.close();
            return null;
        }
        Log.i("iDroidCamera", "gyro stabilization: " + source + " to " + output + ", focal length " + Math.round(focal) + " px, " + gyro.getName());
        return s;
    }

    private CameraSteady(Context context, SensorManager sensors, long handle, boolean upsideDown, Size source, Size output, double focal, double base) {
        crop = CameraTune.of(CameraTune.Item.FILM_STEADY);
        aheadNs = Math.min(AHEAD_NS, (long) CameraTune.of(CameraTune.Item.FILM_AHEAD) * 1_000_000);
        this.context = context;
        this.focal = focal;
        this.base = asked = drawn = base;
        this.sensors = sensors;
        this.handle = handle;
        this.upsideDown = upsideDown;
        sourceWidth = source.getWidth();
        sourceHeight = source.getHeight();
        needed = output.getWidth() * output.getHeight() * 3 / 2;
    }

    /** In pixels of a stream of this size: the maker's calibration where it is plausible, or the lens's data. */
    private static double focal(CameraCharacteristics c, Size size) {
        android.graphics.Rect array = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        float[] lens = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (array == null || array.width() <= 0 || array.height() <= 0) return 0;
        double nominal = lens == null || lens.length == 0 || sensor == null || sensor.getWidth() <= 0 ? 0
                : lens[0] / sensor.getWidth() * array.width();
        float[] calibration = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
        double f = calibration == null || calibration.length == 0 ? 0 : calibration[0];
        if (!(f > 0) || (nominal > 0 && Math.abs(f / nominal - 1) > 0.15)) f = nominal;
        return f * Math.max((double) size.getWidth() / array.width(), (double) size.getHeight() / array.height());
    }

    /** Where to put the source frame before calling frame(). Camera handler only. */
    byte[] scratch() {
        if (scratch == null) scratch = new byte[sourceWidth * sourceHeight * 3 / 2];
        return scratch;
    }

    /** How many pixels a second a photo of this width smears now, at iOS's zoom, without the lens's own stabilization. */
    double smear(int width) { return turning * focal * width / sourceWidth; }

    /** From the capture results: how long rows are exposed and read out. */
    void timing(Long exposure, Long skew) {
        if (exposure != null && exposure > 0) this.exposure = exposure;
        if (skew != null && skew > 0 && skew < 100_000_000) this.skew = skew;
    }

    void asked(float ratio) { asked = ratio; }

    /** From the capture results, on any thread: the zoom ratio the frame of this time was taken with. */
    void zoomed(Long timestamp, Float ratio) {
        if (timestamp == null || ratio == null || !(ratio > 0)) return;
        synchronized (zooms) {
            int newest = (zoomCount + 15) % 16;
            if (zoomCount > 0 && zoomTimes[newest] == timestamp) return;
            zoomTimes[zoomCount % 16] = timestamp;
            zooms[zoomCount++ % 16] = ratio;
            if (zoomCount == 32) zoomCount = 16;
            zooms.notifyAll();
        }
    }

    /** That frame's ratio; while zooming its result is worth a short wait, or the picture's size would jump. */
    private double ratio(long timestamp) {
        long until = System.nanoTime();
        synchronized (zooms) {
            while (true) {
                for (int i = 0; i < Math.min(16, zoomCount); i++) if (zoomTimes[i] == timestamp) return zooms[i];
                long left = (until - System.nanoTime()) / 1_000_000;
                if (left <= 0) return zoomCount == 0 ? asked : zooms[(zoomCount + 15) % 16];
                try { zooms.wait(left); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    until = 0;
                }
            }
        }
    }

    /** As the other frame(), straight from the camera's planes. Null when they are not laid out for that. */
    synchronized Boolean frame(android.media.Image.Plane[] p, byte[] into, int at, long timestamp) {
        if (handle == 0 || at < 0 || into.length - at < needed) return true;
        if (upsideDown || p[0].getPixelStride() != 1 || p[1].getPixelStride() != 2 || p[2].getPixelStride() != 2
                || p[1].getRowStride() != p[2].getRowStride()) return null;
        long start = begin(timestamp);
        int result = picture(handle, sourceWidth, sourceHeight, p[0].getBuffer(), p[0].getRowStride(), p[1].getBuffer(), p[2].getBuffer(),
                p[1].getRowStride(), into, at, timestamp, exposure, skew);
        return result < 0 ? null : (Boolean) done(start, result, timestamp);
    }

    /** Without a recording the frames are not steadied and nearly the whole picture is shown, as a photo takes it:
     * steadying each one, on several threads, heats the phone until all of iOS is slow. */
    void calm(boolean calm) { this.calm = calm; }
    /** Whether the edges are given up now, also when the gyroscope was refused meanwhile. */
    boolean crops() { return !calm; }
    /** Whether frames are to be held back now. More than 30 a second would take twice the memory. */
    boolean looksAhead() { return aheadNs > 0 && !calm && !refused && !fast; }
    void fast(boolean fast) { this.fast = fast; }
    private volatile boolean fast;
    private volatile boolean calm;
    private int calmed;
    /** What the thread that draws was last set up for. */
    private Boolean calmly;

    private long begin(long timestamp) {
        turned();
        boolean calm = this.calm;
        if (calmly == null || calmly != calm) {
            calmly = calm;
            // Only a recording may take the fast cores from the threads that draw iOS: a phone can have just two.
            // iOS's own threads come up to one short of urgent, and a frame is ready when the last of the threads that draw it is.
            int priority = calm ? android.os.Process.THREAD_PRIORITY_FOREGROUND : android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY;
            android.os.Process.setThreadPriority(priority);
            for (int tid : threads(handle)) {
                try { android.os.Process.setThreadPriority(tid, priority); }
                catch (RuntimeException e) { Log.w("iDroidCamera", "gyro stabilization: thread " + tid + " keeps its priority", e); }
            }
            if (hint != null) hint.close();
            hint = null;
            hinted = false;
        }
        calm(handle, calm);
        ahead(handle, looksAhead() ? aheadNs : 0);
        if (calm) calmed++;
        // The camera zooms by itself; the edges given up stay the same share of its picture.
        double ratio = drawn = ratio(timestamp);
        zoom(handle, focal * ratio / base, calm ? 1.02 : crop);
        return System.nanoTime();
    }

    private boolean done(long start, int result, long timestamp) {
        long took = System.nanoTime() - start;
        spent += took;
        recent += took;
        if (!Boolean.TRUE.equals(calmly)) {
            hint(took);
            pace += (took - pace) / 15;
            if (!plain && tooSlow(pace)) {
                plain = true;
                firm(handle, PLAIN);
                Log.i("iDroidCamera", String.format(Locale.ROOT, "gyro stabilization: %.1f ms a frame, no longer sharpened", pace / 1e6));
            }
        }
        if (before != 0 && timestamp - before > 50_000_000) gaps++;
        before = timestamp;
        if (++frames % LOG_FRAMES == 0 || result == 2) log();
        if (result != 2) return true;
        refused = true;
        return false;
    }

    /** Draws the steadied frame at `at`. False once, when the gyroscope turns out not to match the picture. */
    synchronized boolean frame(byte[] into, int at, long timestamp) {
        if (handle == 0 || at < 0 || into.length - at < needed) return true;
        long start = begin(timestamp);
        int result = frame(handle, scratch, into, at, timestamp, exposure, upsideDown ? -skew : skew);
        return done(start, result, timestamp);
    }

    private void log() {
        double[] v = new double[15];
        stats(handle, v);
        Log.i("iDroidCamera", String.format(Locale.ROOT, "gyro stabilization: %.0f frames (%.0f without gyro, %.0f at the edge), shake %.2f -> %.2f px,"
                + " picture/gyro x %.2f y %.2f (match %.2f %.2f, %.0f samples), clock %+.0f ms, gain %.2f %.2f, %.1f ms a frame (lately %.1f), exposure %.1f skew %.1f ms, zoom %.2f by camera %.2f (asked %.2f), %d late, %s copy, %d only enlarged, looked %.0f ms ahead, %.0f jumps of the lenses taken up",
                v[0], v[1], v[2], v[9], v[10], v[4], v[5], v[6], v[7], v[3], v[8], v[11], v[12], spent / 1e6 / Math.max(1, frames), recent / 1e6 / Math.max(1, frames - logged), exposure / 1e6, skew / 1e6, base, drawn, asked, gaps, scratch == null ? "no" : "with", calmed, v[13], v[14])
                + "; " + PhoneLoad.now(context));
        recent = 0;
        logged = frames;
    }

    /** What the gyroscope told and the native side has not got yet. */
    static final class Turns {
        interface To { void turn(long time, float x, float y, float z); }
        private final long[] times = new long[256];
        private final float[] values = new float[3 * 256];
        private int first, count;

        /** False when there is no room: the oldest are to be taken first. */
        synchronized boolean add(long time, float x, float y, float z) {
            if (count == times.length) return false;
            int i = (first + count++) % times.length;
            times[i] = time;
            values[3 * i] = x;
            values[3 * i + 1] = y;
            values[3 * i + 2] = z;
            return true;
        }

        synchronized void take(To to) {
            for (; count > 0; count--, first = (first + 1) % times.length)
                to.turn(times[first], values[3 * first], values[3 * first + 1], values[3 * first + 2]);
        }
    }
    private final Turns turns = new Turns();

    /** With this object's lock. */
    private void turned() {
        turns.take((t, x, y, z) -> { if (handle != 0) gyro(handle, t, x, y, z); });
    }

    /** Not with this object's lock: while frames are drawn one after the other it was not to be had for a third of a second. */
    @Override public void onSensorChanged(SensorEvent e) {
        double speed = Math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
        turning += (speed - turning) * 0.05;  // over a tenth of a second
        if (turns.add(e.timestamp, e.values[0], e.values[1], e.values[2])) return;
        synchronized (this) { turned(); }
        turns.add(e.timestamp, e.values[0], e.values[1], e.values[2]);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    void close() {
        sensors.unregisterListener(this);
        thread.quitSafely();
        synchronized (this) {
            if (handle == 0) return;
            if (frames > 0) log();
            if (hint != null) hint.close();
            hint = null;
            destroy(handle);
            handle = 0;
        }
    }

    private static native int[] threads(long handle);

    private static native long create(int sw, int sh, int w, int h, double focal, double[] axes, double crop);
    private static native void destroy(long handle);
    private static native void gyro(long handle, long t, float x, float y, float z);
    private static native void calm(long handle, boolean calm);
    private static native void ahead(long handle, long ns);
    private static native void firm(long handle, int amount);
    private static native void zoom(long handle, double focal, double crop);
    private static native int frame(long handle, byte[] src, byte[] dst, int at, long timestamp, long exposure, long skew);
    private static native int picture(long handle, int w, int h, java.nio.ByteBuffer y, int yRow, java.nio.ByteBuffer u, java.nio.ByteBuffer v, int uvRow,
            byte[] dst, int at, long timestamp, long exposure, long skew);
    private static native void stats(long handle, double[] into);
}
