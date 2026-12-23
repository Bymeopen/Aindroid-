// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** What the app does with iOS's focus and exposure settings. Plain JVM. */
public final class CameraControlsTest {
    private static final CameraControls.Todo NOTHING = CameraControls.Todo.NOTHING, FOCUS = CameraControls.Todo.FOCUS,
            RELEASE = CameraControls.Todo.RELEASE, APPLY = CameraControls.Todo.APPLY;

    private static CameraControls.Message m(int op, int flags, float... v) { return new CameraControls.Message(op, flags, v); }

    public static void main(String[] args) throws IOException {
        // The guest's struct CameraControl, little endian.
        ByteBuffer b = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 1).put((byte) 3).putShort((short) 0).putFloat(0.2f).putFloat(0.3f).putFloat(0.1f).putFloat(0.2f);
        CameraControls.Message read = CameraControls.Message.read(new ByteArrayInputStream(b.array()));
        check(read.op == 1 && read.flags == 3 && near(read.middle(), 0.25f, 0.4f), "message " + read);
        try {
            CameraControls.Message.read(new ByteArrayInputStream(new byte[19]));
            check(false, "a short message was taken");
        } catch (IOException expected) { }

        CameraControls c = new CameraControls();
        // iOS starts with continuous focus in the middle: nothing changes, nor for a point the app took from a touch.
        check(c.take(m(1, 1, 0.4f, 0.4f, 0.2f, 0.2f), false) == NOTHING && !c.taps, "start");
        check(c.take(m(1, 1, 0.4f, 0.4f, 0.2f, 0.2f), true) == NOTHING, "a touch's point stays");
        check(c.take(m(3, 0, 0), false) == NOTHING && !c.brightness, "no bias");
        check(c.take(m(4, 4, 0, 0, 1, 1), false) == NOTHING, "exposure as it was");
        // A tap, once or continuous, then back.
        check(c.take(m(1, 0, 0.4f, 0.4f, 0.2f, 0.2f), false) == FOCUS && c.taps, "a tap in the middle");
        check(c.take(m(1, 1, 0.7f, 0.1f, 0.1f, 0.1f), true) == FOCUS && near(c.focus, 0.75f, 0.15f), "a tap aside");
        check(c.take(m(1, 1, 0, 0, 1, 1), true) == RELEASE, "back to continuous");
        check(c.take(m(1, 0, 1.5f, 0.4f, 0.2f, 0.2f), false) == NOTHING, "outside the picture");
        check(c.take(m(1, 0, Float.NaN, 0, 0, 0), false) == NOTHING, "not a number");
        // Brightness beside a focus point goes with it; the dial's stays.
        check(c.take(m(3, 0, -1), true) == APPLY && c.lastingStops == 0 && c.brightness, "slider");
        check(c.take(m(3, 0, 0.5f), false) == APPLY && c.lastingStops == 0.5f, "dial");
        check(c.take(m(3, 0, 0), false) == APPLY && c.lastingStops == 0, "dial back");
        // On 24B156 iOS does not say that exposure is automatic again: the next focus setting does.
        CameraControls old = new CameraControls(true);
        check(old.take(m(2, 0, -1), false) == APPLY && !old.holds() && !old.stays(), "a recording does not stop the focus");
        check(old.take(m(5, 0), false) == APPLY && old.holds() && old.stays(), "AE/AF lock");
        check(old.take(m(1, 1, 0, 0, 1, 1), false) == APPLY && !old.holds() && !old.stays(), "lock ended");
        old.take(m(6, 0, 400, 0.01f), false);
        check(old.take(m(1, 0, 0.1f, 0.1f, 0.2f, 0.2f), false) == FOCUS && !old.manual(), "a tap ends a manual exposure");
        CameraControls z = new CameraControls();
        check(z.take(m(7, 0, 2.5f), false) == CameraControls.Todo.ZOOM && z.zoom == 2.5f && z.zooms, "zoom");
        check(z.take(m(7, 0, 2.5f), false) == NOTHING && !z.stays(), "the same zoom");
        check(z.take(m(7, 0, 0.5f), false) == CameraControls.Todo.ZOOM && z.zoom == 1, "never less than the picture");
        check(CameraControls.spare(1) == 1 && CameraControls.spare(1.1) == 1.1 && CameraControls.spare(5) == 1.25, "what drawing enlarges");
        // Locks and manual settings stay until iOS ends them.
        check(c.take(m(5, 0), true) == APPLY && c.stays() && c.take(m(5, 0), true) == NOTHING, "lock");
        check(c.take(m(4, 0, 0.1f, 0.1f, 0.2f, 0.2f), true) == APPLY && !c.stays() && near(c.exposure, 0.2f, 0.2f), "unlock");
        check(c.take(m(6, 0, 400, 0.01f), false) == APPLY && c.manual() && c.stays(), "manual");
        check(c.take(m(4, 4, 0, 0, 1, 1), false) == APPLY && !c.manual() && c.exposure == null, "automatic");
        check(c.take(m(2, 0, 0.25f), false) == APPLY && c.lens == 0.25f && !c.held, "lens");
        check(c.take(m(2, 0, Float.MAX_VALUE), false) == APPLY && c.lens == null && c.held, "lens as it is");
        check(c.take(m(1, 1, 0, 0, 1, 1), false) == APPLY && !c.stays(), "lens let go");
        check(c.take(m(99, 0), false) == NOTHING, "unknown");

        check(near(CameraControls.onSensor(new float[] {0.25f, 0.8f}, 0, false, 1), 0.25f, 0.8f), "as it is");
        check(near(CameraControls.onSensor(new float[] {0.25f, 0.8f}, 180, false, 1), 0.75f, 0.2f), "front camera");
        check(near(CameraControls.onSensor(new float[] {1, 1}, 0, true, 1.25), 0.9f, 0.8f), "steadied video");
        check(CameraControls.onSensor(new float[] {0, 0}, 90, false, 1) == null, "other turns");
        check(CameraControls.dioptres(1, 10) == 0 && CameraControls.dioptres(0, 10) == 10, "distance");
        System.out.println("OK: camera controls");
    }

    private static boolean near(float[] a, float x, float y) {
        return a != null && Math.abs(a[0] - x) < 1e-5 && Math.abs(a[1] - y) < 1e-5;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
