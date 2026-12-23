// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * A tap on the iOS camera's preview as a point of the back camera's sensor. iOS sends the camera no focus point
 * (guest/camera/provider.m offers no such property), so the app takes it from the touch itself. Where the preview
 * lies is estimated from the iPhone's portrait layout; REGION is large enough to forgive that.
 */
final class CameraTap {
    /** A tap is one finger, up again within this time and distance (a share of the screen's width). */
    static final long MAX_MS = 350;
    static final float MAX_MOVE = 0.04f;
    /** The focus and exposure area's side, as a share of the sensor's. */
    static final float REGION = 0.22f;
    /** The middle of the preview, as a share of the screen's height. */
    private static final float MIDDLE = 0.45f;

    private float downX, downY;
    private long downAt;
    private boolean candidate;

    /** Follows one-finger touches; `kind` is 0 down, 1 up, 2 move, anything else ends the tap. True as a tap completes. */
    boolean follow(int kind, float x, float y, float width, long ms) {
        if (kind == 0) {
            candidate = true;
            downX = x;
            downY = y;
            downAt = ms;
            return false;
        }
        boolean near = Math.hypot(x - downX, y - downY) <= MAX_MOVE * width;
        boolean tap = candidate && kind == 1 && near && ms - downAt <= MAX_MS;
        if (kind != 2 || !near) candidate = false;
        return tap;
    }

    /**
     * The point {x, y}, 0..1 of the sensor's long and short side, under a tap on an upright screen of w x h; null
     * outside the preview. `orientation` is SENSOR_ORIENTATION. A 4:3 preview fills the width; while a video is
     * recorded a 16:9 one does, cut from the sensor's middle.
     */
    static float[] point(float x, float y, float w, float h, int orientation, boolean video) {
        if (w <= 0 || h <= w) return null;
        float high = w * (video ? 16f / 9 : 4f / 3);
        float u = x / w, v = (y - MIDDLE * h) / high + 0.5f;
        // The strip along the bottom edge holds the lens buttons.
        if (u < 0 || u > 1 || v < 0 || v > 0.88f) return null;
        // While a video is recorded they lie on the picture, further up: touching them zooms.
        if (video && Math.abs(u - 0.5f) < 0.3f && y > 0.66f * h && y < 0.76f * h) return null;
        if (video) u = 0.5f + (u - 0.5f) * 0.75f;
        switch (orientation) {
            case 90: return new float[] {v, 1 - u};
            case 270: return new float[] {1 - v, u};
            default: return null;
        }
    }

    /** {left, top, width, height} of the area around a point, inside a sensor area at (left, top) of w x h. */
    static int[] area(float[] point, int left, int top, int w, int h) {
        int side = Math.round(Math.min(w, h) * REGION);
        int x = Math.round(point[0] * w) - side / 2, y = Math.round(point[1] * h) - side / 2;
        return new int[] {left + Math.max(0, Math.min(w - side, x)), top + Math.max(0, Math.min(h - side, y)), side, side};
    }

    /** Brightness for a finger moved from downY to y after a tap: a quarter of the screen is one stop, two at most. */
    static float stops(float base, float downY, float y, float h) {
        return h <= 0 ? base : Math.max(-2, Math.min(2, base + (downY - y) / (h / 4)));
    }

    /** Upwards or downwards rather than along the mode switcher, and further than a tap wanders. */
    static boolean vertical(float dx, float dy, float w) {
        return Math.abs(dy) > 2 * MAX_MOVE * w && Math.abs(dy) > 2 * Math.abs(dx);
    }

    /** Stops as the camera counts them, `step` stops each, within its range. */
    static int compensation(float stops, float step, int min, int max) {
        return step <= 0 ? 0 : Math.max(min, Math.min(max, Math.round(stops / step)));
    }
}
