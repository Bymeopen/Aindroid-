// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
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
    static final double CROP = 1.2;
    /** The gyroscope did not match the picture on this phone: not used again until the app restarts. */
    static volatile boolean refused;
    // Right, down and forward of an upright phone's picture as the sensor reads it (a quarter turn),
    // in the phone's own axes. CameraLink turns every camera's picture to this orientation.
    private static final double[] BACK = {0, -1, 0, -1, 0, 0, 0, 0, -1}, FRONT = {0, -1, 0, 1, 0, 0, 0, 0, 1};
    private static final int LOG_FRAMES = 300;

    private final SensorManager sensors;
    private final HandlerThread thread = new HandlerThread("camera-gyro");
    private final boolean upsideDown;
    private final byte[] scratch;
    private final int needed;
    private long handle;
    private volatile long exposure = 10_000_000, skew = 15_000_000;
    /** The focal length at the camera's zoom ratio `base`, where iOS's own zoom is 1. */
    private final double focal, base;
    private volatile double want = 1;
    private volatile long wanted;
    /** The ratio last asked of the camera, for one that does not tell what it has. */
    private volatile double asked;
    private double drawn;
    /** The camera's zoom ratio of the latest frames: a result can come before its picture, or after. */
    private final long[] zoomTimes = new long[16];
    private final float[] zooms = new float[16];
    private int zoomCount;
    private long spent;
    private int frames;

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
                front ? FRONT : BACK, CROP);
        if (handle == 0) return null;
        CameraSteady s = new CameraSteady(sensors, handle, degrees == 180, source, output, focal, zoom == null ? 1 : zoom);
        s.thread.start();
        if (!sensors.registerListener(s, gyro, 5000, 0, new Handler(s.thread.getLooper()))) {
            s.close();
            return null;
        }
        Log.i("iDroidCamera", "gyro stabilization: " + source + " to " + output + ", focal length " + Math.round(focal) + " px, " + gyro.getName());
        return s;
    }

    private CameraSteady(SensorManager sensors, long handle, boolean upsideDown, Size source, Size output, double focal, double base) {
        this.focal = focal;
        this.base = asked = drawn = base;
        this.sensors = sensors;
        this.handle = handle;
        this.upsideDown = upsideDown;
        scratch = new byte[source.getWidth() * source.getHeight() * 3 / 2];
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
    byte[] scratch() { return scratch; }

    /** From the capture results: how long rows are exposed and read out. */
    void timing(Long exposure, Long skew) {
        if (exposure != null && exposure > 0) this.exposure = exposure;
        if (skew != null && skew > 0 && skew < 100_000_000) this.skew = skew;
    }

    /** iOS's zoom, 1 for the whole picture. */
    void want(double zoom) {
        if (zoom == want) return;
        want = zoom;
        wanted = System.nanoTime();
    }

    void asked(float ratio) { asked = ratio; }

    /** How much of the camera's picture is cut away around what iOS gets, for points in it. */
    static double crop(double zoom) { return CROP * CameraControls.spare(zoom); }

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
        long until = System.nanoTime() + (System.nanoTime() - wanted < 1_000_000_000L && wanted != 0 ? 15_000_000 : 0);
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

    /** Draws the steadied frame at `at`. False once, when the gyroscope turns out not to match the picture. */
    synchronized boolean frame(byte[] into, int at, long timestamp) {
        if (handle == 0 || at < 0 || into.length - at < needed) return true;
        double ratio = drawn = ratio(timestamp);
        zoom(handle, focal * ratio / base, Math.max(1.02, CROP * want * base / ratio));
        long start = System.nanoTime();
        int result = frame(handle, scratch, into, at, timestamp, exposure, upsideDown ? -skew : skew);
        spent += System.nanoTime() - start;
        if (++frames % LOG_FRAMES == 0 || result == 2) log();
        if (result != 2) return true;
        refused = true;
        return false;
    }

    private void log() {
        double[] v = new double[13];
        stats(handle, v);
        Log.i("iDroidCamera", String.format(Locale.ROOT, "gyro stabilization: %.0f frames (%.0f without gyro, %.0f at the edge), shake %.2f -> %.2f px,"
                + " picture/gyro x %.2f y %.2f (match %.2f %.2f, %.0f samples), clock %+.0f ms, gain %.2f %.2f, %.1f ms a frame, exposure %.1f skew %.1f ms, zoom %.2f by camera %.2f (asked %.2f)",
                v[0], v[1], v[2], v[9], v[10], v[4], v[5], v[6], v[7], v[3], v[8], v[11], v[12], spent / 1e6 / Math.max(1, frames), exposure / 1e6, skew / 1e6, want, drawn, asked));
    }

    @Override public synchronized void onSensorChanged(SensorEvent e) {
        if (handle != 0) gyro(handle, e.timestamp, e.values[0], e.values[1], e.values[2]);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    void close() {
        sensors.unregisterListener(this);
        thread.quitSafely();
        synchronized (this) {
            if (handle == 0) return;
            if (frames > 0) log();
            destroy(handle);
            handle = 0;
        }
    }

    private static native long create(int sw, int sh, int w, int h, double focal, double[] axes, double crop);
    private static native void destroy(long handle);
    private static native void gyro(long handle, long t, float x, float y, float z);
    private static native void zoom(long handle, double focal, double crop);
    private static native int frame(long handle, byte[] src, byte[] dst, int at, long timestamp, long exposure, long skew);
    private static native void stats(long handle, double[] into);
}
