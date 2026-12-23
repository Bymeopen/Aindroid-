// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * What iOS asked of the lens and the sensor during one connection of its camera (guest/camera/controls.h). Points are
 * 0..1 of the picture iOS gets. Used on the camera's handler; the volatile fields are read elsewhere too.
 */
final class CameraControls {
    static final int FOCUS_AUTO = 1, FOCUS_POSITION = 2, BIAS = 3, EXPOSURE_AUTO = 4, EXPOSURE_LOCK = 5, EXPOSURE_CUSTOM = 6, ZOOM = 7;
    static final int CONTINUOUS = 1, DEFAULT_AREA = 4;
    static final int BYTES = 20;

    /** One message, after its code byte. */
    static final class Message {
        final int op, flags;
        final float[] value = new float[4];

        Message(int op, int flags, float... value) {
            this.op = op;
            this.flags = flags;
            System.arraycopy(value, 0, this.value, 0, value.length);
        }

        static Message read(InputStream in) throws IOException {
            byte[] b = new byte[BYTES];
            for (int n = 0, r; n < BYTES; n += r)
                if ((r = in.read(b, n, BYTES - n)) <= 0) throw new IOException("short camera control");
            ByteBuffer data = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            return new Message(b[0], b[1], data.getFloat(4), data.getFloat(8), data.getFloat(12), data.getFloat(16));
        }

        /** The area's middle, or null for one that is not in the picture. */
        float[] middle() {
            float x = value[0] + value[2] / 2, y = value[1] + value[3] / 2;
            return x >= 0 && x <= 1 && y >= 0 && y <= 1 ? new float[] {x, y} : null;
        }

        @Override public String toString() {
            String[] names = {"?", "focus", "lens", "bias", "exposure", "lock exposure", "custom exposure", "zoom"};
            return String.format(Locale.ROOT, "%s%s%s %.3f %.3f %.3f %.3f", op > 0 && op < names.length ? names[op] : "op " + op,
                    (flags & CONTINUOUS) != 0 ? " continuous" : "", (flags & DEFAULT_AREA) != 0 ? " default" : "",
                    value[0], value[1], value[2], value[3]);
        }
    }

    /** What is left to do after a message: nothing, focus at `focus`, go back to the camera's own choice, or send the settings. */
    enum Todo { NOTHING, FOCUS, RELEASE, APPLY, ZOOM }

    /** iOS sends taps and brightness itself: the app no longer guesses them from the touches. */
    volatile boolean taps, brightness;
    float[] focus;
    /** Where to meter exposure apart from the focus point, or null. */
    float[] exposure;
    /** Stops set apart from a tap (the exposure dial): they outlast it. */
    float lastingStops;
    /** 0 near .. 1 far, or null; `held` keeps the lens where it is. */
    Float lens;
    boolean held, locked;
    /** iOS's zoom, which the lens does instead of iOS: 1 is the whole picture. */
    float zoom = 1;
    /** It said so at least once: then it also takes word of the zoom each frame has. */
    boolean zooms;
    /** iOS says when exposure is automatic again. On 24B156 it does not: there the next focus setting ends a lock. */
    private boolean tellsAuto;
    /** A manual exposure, 0 for what is not set. */
    float iso, seconds;

    CameraControls() { this(false); }

    /** `taps`: iOS is known to send its taps. */
    CameraControls(boolean taps) { this.taps = taps; }

    /**
     * The lens is to stay where it is. iOS also holds it for every recording it starts, which would leave the video out
     * of focus as soon as anything moves; only together with an exposure lock (AE/AF LOCK) is it the user's wish.
     */
    boolean holds() { return held && locked; }

    boolean manual() { return iso > 0 && seconds > 0; }

    /** A lock or a manual setting holds until iOS ends it, not for some seconds. */
    boolean stays() { return locked || lens != null || manual(); }

    /** `tapped`: a focus point is in force, so a bias belongs to it. */
    Todo take(Message m, boolean tapped) {
        for (float v : m.value) if (Float.isNaN(v) || Float.isInfinite(v)) return Todo.NOTHING;
        switch (m.op) {
            case FOCUS_AUTO: {
                boolean manual = held || lens != null;
                if (!tellsAuto && (locked || manual())) {
                    manual = true;
                    locked = false;
                    iso = seconds = 0;
                }
                held = false;
                lens = null;
                float[] at = m.middle();
                boolean aside = at != null && Math.hypot(at[0] - 0.5, at[1] - 0.5) > 0.02;
                if ((m.flags & CONTINUOUS) == 0 ? at != null : aside) {
                    taps = true;
                    focus = at;
                    return Todo.FOCUS;
                }
                // Until iOS has sent a tap, the point in force is one the app took from the touch.
                if (taps && tapped) return Todo.RELEASE;
                return manual ? Todo.APPLY : Todo.NOTHING;
            }
            case FOCUS_POSITION: {
                float at = m.value[0];
                boolean set = at >= 0 && at <= 1;
                lens = set ? (Float) at : null;
                held = !set;
                return Todo.APPLY;
            }
            case BIAS: {
                float stops = Math.max(-8, Math.min(8, m.value[0]));
                if (stops != 0) brightness = true;
                if (!brightness) return Todo.NOTHING;
                if (!tapped) lastingStops = stops;
                return Todo.APPLY;
            }
            case EXPOSURE_AUTO: {
                tellsAuto = true;
                boolean had = locked || manual() || exposure != null;
                locked = false;
                iso = seconds = 0;
                exposure = (m.flags & DEFAULT_AREA) != 0 ? null : m.middle();
                return had || exposure != null ? Todo.APPLY : Todo.NOTHING;
            }
            case EXPOSURE_LOCK:
                if (locked) return Todo.NOTHING;
                locked = true;
                return Todo.APPLY;
            case EXPOSURE_CUSTOM:
                locked = false;
                iso = Math.max(0, m.value[0]);
                seconds = Math.max(0, m.value[1]);
                return Todo.APPLY;
            case ZOOM: {
                zooms = true;
                float to = Math.max(1, Math.min(100, m.value[0]));
                if (to == zoom) return Todo.NOTHING;
                zoom = to;
                return Todo.ZOOM;
            }
            default:
                return Todo.NOTHING;
        }
    }

    /**
     * A point of the picture iOS gets as one of the sensor: the picture is the sensor's turned by `turned` degrees
     * and is its middle, `crop` times smaller, while steadied; a video is cut to 16:9. Null for a turn that has no answer here.
     */
    static float[] onSensor(float[] point, int turned, boolean video, double crop) {
        if (point == null || turned != 0 && turned != 180) return null;
        double x = point[0] - 0.5, y = point[1] - 0.5;
        if (video) y *= 0.75;
        if (turned == 180) {
            x = -x;
            y = -y;
        }
        return new float[] {(float) (0.5 + x / crop), (float) (0.5 + y / crop)};
    }

    /**
     * Of a zoom, how much is left to drawing: up to this much costs no detail, as the source has more pixels than
     * the output, and it leaves twice the room to steady a picture that shakes more the closer it is.
     */
    static double spare(double zoom) { return Math.max(1, Math.min(1.25, zoom)); }

    /** Camera2's focus distance, in dioptres, for iOS's lens position; 0 is far away. */
    static float dioptres(float lens, float nearest) { return (1 - lens) * nearest; }
}
