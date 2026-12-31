// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** First usable Camera2 source for each guest lens, in Android's enumeration order. */
final class CameraSelection<T> {
    enum Request { INVENTORY, FRONT, BACK, WIDE, PREFER_WIDE }

    private final Request request;
    T front, back, wide;

    CameraSelection(Request request) { this.request = request; }

    boolean needs(boolean frontFacing, boolean hasWideZoom) {
        if (frontFacing) return front == null && (request == Request.FRONT || request == Request.INVENTORY);
        if (request == Request.FRONT) return false;
        if (request == Request.BACK) return back == null;
        if (request != Request.WIDE && back == null) return true;
        // A logical camera with sub-1x zoom need not be the first rear camera.
        return wide == null && hasWideZoom;
    }

    void add(T camera, boolean frontFacing, boolean hasWideZoom) {
        if (frontFacing) {
            if (front == null) front = camera;
        } else {
            if (back == null) back = camera;
            if (wide == null && hasWideZoom) wide = camera;
        }
    }

    boolean complete() {
        switch (request) {
            case INVENTORY: return front != null && back != null && wide != null;
            case FRONT: return front != null;
            case BACK: return back != null;
            default: return wide != null;
        }
    }

    T selected() {
        switch (request) {
            case FRONT: return front;
            case BACK: return back;
            case WIDE: return wide;
            case PREFER_WIDE: return wide != null ? wide : back;
            default: throw new IllegalStateException("inventory has no single camera");
        }
    }

    /**
     * Translates a guest zoom factor (>= 1x) relative to the selected Camera2 source's
     * baseline ratio (e.g., 0.6x for ultra-wide or 1.0x for main wide), clamped to the
     * camera's supported CONTROL_ZOOM_RATIO_RANGE. Returns baseZoom unchanged when no
     * guest zoom was requested, or null when hardware zoom is unavailable.
     */
    static Float effectiveZoomRatio(Float baseZoom, Float guestZoom, Float minZoom, Float maxZoom) {
        if (guestZoom == null) return baseZoom;
        if (minZoom == null || maxZoom == null || maxZoom < minZoom || maxZoom <= 0f) return baseZoom;
        if (!Float.isFinite(guestZoom) || guestZoom <= 0f) return baseZoom;
        float base = baseZoom != null && Float.isFinite(baseZoom) && baseZoom > 0f ? baseZoom : 1.0f;
        float target = base * guestZoom;
        return Math.max(minZoom, Math.min(maxZoom, target));
    }

    /**
     * The guest zoom of the ultra wide lens for which its Camera shows what the phone's camera then does, once its limit is
     * raised to `most` (GalleryErase.FAR_ZOOM): it shows 0.5 at 1 and `most` at `most`, and evenly in between. A 3x shown was
     * 2.36x taken on a Xiaomi 17.
     */
    static float shownZoom(float guest, float base, float most) {
        if (!(guest >= 1) || !(base > 0) || base >= 1 || !(most > 1)) return guest;
        float shown = 0.5f + (guest - 1) * (most - 0.5f) / (most - 1);
        return (shown >= 1 ? shown : base + (shown - 0.5f) * 2 * (1 - base)) / base;
    }

    /** How long a photo waits for the camera to change lenses after the zoom changed, ms. */
    static final int LENS_WAIT = 800;

    /** A lens's zoom ratio beside another's, by their focal lengths and sensor sizes; 1 when either is not told. */
    static float lensRatio(float focal, float width, float height, float focal0, float width0, float height0) {
        double r = focal / Math.hypot(width, height) / (focal0 / Math.hypot(width0, height0));
        return Double.isNaN(r) || Double.isInfinite(r) || r <= 0 ? 1 : (float) r;
    }

    /**
     * Whether a photo at this zoom is to wait: a longer lens, `tele` times the main one, sees it with more detail, but the
     * camera has not changed to it yet. It changes a little above the lens's own ratio, and stays with the main lens where
     * it finds that better (close things, darkness), so only for a moment after the zoom changed.
     */
    static boolean lensComing(Float zoom, float tele, boolean onTele, long sinceZoom) {
        return zoom != null && tele > 1.2f && zoom >= tele * 1.15f && !onTele && sinceZoom >= 0 && sinceZoom < LENS_WAIT;
    }

    /** So many of a zoom's frames are asked for before the camera has given them. A result comes eight frames after its request
     * on a Xiaomi 17, and two of them at a time: with fewer the camera ran out of them, and the zoom stood still in between. */
    static final int ZOOM_AHEAD = 12;

    /**
     * The next frame's zoom on the way to what iOS asks for. iOS asks unevenly, by nothing in one frame and 15 % in the next,
     * which is seen as jerks: here each frame has its share, at most a tenth.
     */
    static float zoomStep(float now, float target) {
        double left = Math.log(target / now);
        if (Double.isNaN(left) || Double.isInfinite(left) || Math.abs(left) < 0.004) return target;
        return (float) (now * Math.exp(Math.max(-0.1, Math.min(0.1, left * 0.3))));
    }

    /** How many times what the lens in use sees is enlarged. */
    static float enlarged(Float zoom, float tele, boolean onTele) {
        if (zoom == null) return 1;
        return Math.max(1, onTele ? zoom / tele : zoom);
    }

    /**
     * Maximum guest zoom factor (relative to the source's baseline ratio) that Camera2 can
     * satisfy optically/in-hardware. Returns 1.0f when Camera2 zoom is unavailable.
     */
    static float maxGuestZoom(Float baseZoom, Float minZoom, Float maxZoom) {
        if (minZoom == null || maxZoom == null || maxZoom < minZoom || maxZoom <= 0f) return 1.0f;
        float base = baseZoom != null && Float.isFinite(baseZoom) && baseZoom > 0f ? baseZoom : 1.0f;
        float relativeMax = maxZoom / base;
        return Float.isFinite(relativeMax) && relativeMax > 1.0f ? relativeMax : 1.0f;
    }

    /**
     * Maximum video frame rate to advertise to the guest for a lens: 60 when the phone has
     * headroom, the preview stream's minimum frame duration supports 60 fps (<= 17 ms), any
     * paired non-JPEG YUV still stream also supports 60 fps (<= 17 ms), and Camera2 exposes
     * an AE target FPS range with an upper bound of 60 fps; otherwise 30.
     * Pass pairedYuvStillMinFrameDurationNs = 0 when there is no separate YUV still stream
     * (e.g., preview-only or JPEG still output, which is not part of the repeating preview).
     */
    static int advertisedMaxFrameRate(boolean constrainedMemory, int[] lowers, int[] uppers,
                                      long previewMinFrameDurationNs,
                                      long pairedYuvStillMinFrameDurationNs) {
        if (constrainedMemory) return 30;
        if (previewMinFrameDurationNs <= 0 || previewMinFrameDurationNs > 17_000_000L) return 30;
        if (pairedYuvStillMinFrameDurationNs < 0 || pairedYuvStillMinFrameDurationNs > 17_000_000L) return 30;
        if (lowers == null || uppers == null || lowers.length != uppers.length) return 30;
        for (int i = 0; i < uppers.length; i++) {
            if (lowers[i] > 0 && uppers[i] >= lowers[i] && uppers[i] == 60) return 60;
        }
        return 30;
    }

    /**
     * Returns the rear Camera2 source that supplies live frames for "Back Camera" under the
     * current Prefer Ultra Wide setting so capability advertisement matches open().
     */
    static <T> T rearCapabilitySource(boolean preferWide, T back, T wide) {
        return preferWide && wide != null ? wide : back;
    }

    /**
     * Selects the best Camera2 AE target FPS range index with upper == 60 when the guest
     * explicitly requests 60 fps (requestedMax == 60). Returns -1 for lower or intermediate
     * limits (such as 30 or 50 fps) so Camera2 never exceeds the guest's explicit maximum.
     */
    static int selectFpsRangeIndex(int[] lowers, int[] uppers, int requestedMin, int requestedMax) {
        if (requestedMax != 60) return -1;
        if (lowers == null || uppers == null || lowers.length != uppers.length) return -1;
        int minReq = requestedMin > 0 ? Math.min(requestedMin, 60) : 15;
        int best = -1;
        int bestLowerPenalty = Integer.MAX_VALUE;
        for (int i = 0; i < lowers.length; i++) {
            int lo = lowers[i], hi = uppers[i];
            if (lo <= 0 || hi < lo || hi != 60) continue;
            // Prefer an exact match on lower, else the closest lower
            // (favoring lower <= minReq so exposure can still adapt slightly if exact match is absent).
            int lowerPenalty;
            if (lo == minReq) {
                lowerPenalty = 0;
            } else if (lo < minReq) {
                lowerPenalty = (minReq - lo);
            } else {
                lowerPenalty = (lo - minReq) + 500;
            }
            if (best < 0 || lowerPenalty < bestLowerPenalty) {
                best = i;
                bestLowerPenalty = lowerPenalty;
            }
        }
        return best;
    }

    /**
     * The AE target FPS range for a recording at up to 30 fps: the one that ends at 30 and lets
     * the rate fall least. The preview's own reaches down to 5 or 10 fps, and in a dim room the
     * camera then exposes for 70 ms: 14 pictures a second in the film. Returns -1 where no range
     * keeps 24 fps, and the preview's stays.
     */
    static int selectFilmRangeIndex(int[] lowers, int[] uppers) {
        if (lowers == null || uppers == null || lowers.length != uppers.length) return -1;
        int best = -1;
        for (int i = 0; i < lowers.length; i++)
            if (uppers[i] == 30 && lowers[i] >= 24 && lowers[i] <= 30
                    && (best < 0 || lowers[i] > lowers[best])) best = i;
        return best;
    }
}
