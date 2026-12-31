// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import dev.idroid.panel.CameraSelection.Request;

public final class CameraSelectionTest {
    private static CameraSelection<String> scan(Request request, String... ids) {
        CameraSelection<String> cameras = new CameraSelection<>(request);
        for (String id : ids) {
            boolean front = id.startsWith("front");
            boolean wide = id.contains("wide");
            if (!cameras.needs(front, wide) || id.endsWith("unusable")) continue;
            cameras.add(id, front, wide);
            if (cameras.complete()) break;
        }
        return cameras;
    }

    private static void lenses() {
        // A Xiaomi 17's main and tele lens, as they say of themselves.
        float tele = CameraSelection.lensRatio(9f, 5.24288f, 3.93216f, 6.62f, 9.805824f, 7.354368f);
        if (Math.abs(tele - 2.54f) > 0.01f) throw new AssertionError("ratio of the lenses: " + tele);
        if (CameraSelection.lensRatio(9f, 5f, 4f, 0f, 9f, 7f) != 1) throw new AssertionError("an unknown lens has no ratio");
        if (!CameraSelection.lensComing(5f, tele, false, 100)) throw new AssertionError("a photo right after zooming waits for the lens");
        if (CameraSelection.lensComing(5f, tele, true, 100) || CameraSelection.lensComing(5f, tele, false, CameraSelection.LENS_WAIT)
                || CameraSelection.lensComing(2.6f, tele, false, 100) || CameraSelection.lensComing(1f, tele, false, 100)
                || CameraSelection.lensComing(null, tele, false, 100) || CameraSelection.lensComing(5f, 1f, false, 100))
            throw new AssertionError("no wait on the lens itself, for long, below its range or without one");
        if (Math.abs(CameraSelection.enlarged(5f, tele, true) - 1.97f) > 0.01f || CameraSelection.enlarged(5f, tele, false) != 5
                || CameraSelection.enlarged(0.7f, tele, false) != 1 || CameraSelection.enlarged(null, tele, false) != 1)
            throw new AssertionError("enlargement");
    }

    private static void shown() {
        float[][] all = {{1, 0.7f}, {3.37222f, 3.004f}, {10, 10}, {1.4736842f, 1}};  // what iOS asks for, and the camera's ratio
        for (float[] one : all)
            if (Math.abs(0.7f * CameraSelection.shownZoom(one[0], 0.7f, 10) - one[1]) > 0.005) throw new AssertionError("shown as it is: " + one[0]);
        if (CameraSelection.shownZoom(3, 1, 10) != 3) throw new AssertionError("the main lens is left alone");
    }

    private static void zoomSteps() {
        for (float[] way : new float[][] {{1, 3}, {3, 1}, {0.7f, 10}}) {
            float z = way[0];
            int n = 0;
            for (; z != way[1] && n < 100; n++) {
                float next = CameraSelection.zoomStep(z, way[1]);
                if (next != z && (next > z) != (way[1] > way[0]) || Math.abs(Math.log(next / z)) > 0.101) throw new AssertionError("an even way: " + z + " to " + next);
                z = next;
            }
            if (z != way[1] || n > 40) throw new AssertionError("arrives: " + z + " after " + n);
        }
        if (CameraSelection.zoomStep(2, 2) != 2 || CameraSelection.zoomStep(0, 2) != 2) throw new AssertionError("there already, or from nowhere");
    }

    public static void main(String[] args) {
        zoomSteps();
        shown();
        lenses();
        String[] ids = {"back", "front", "wide-unusable", "back2", "wide", "wide2"};
        CameraSelection<String> inventory = scan(Request.INVENTORY, ids);
        if (!"back".equals(inventory.back) || !"front".equals(inventory.front) || !"wide".equals(inventory.wide))
            throw new AssertionError("a later logical camera must supply only the ultra wide lens");
        if (!inventory.back.equals(scan(Request.BACK, ids).selected())
                || !inventory.front.equals(scan(Request.FRONT, ids).selected())
                || !inventory.wide.equals(scan(Request.WIDE, ids).selected())
                || !inventory.wide.equals(scan(Request.PREFER_WIDE, ids).selected()))
            throw new AssertionError("live source disagrees with guest inventory");

        CameraSelection<String> logical = scan(Request.INVENTORY, "wide", "back", "front");
        if (!"wide".equals(logical.back) || !"wide".equals(logical.wide))
            throw new AssertionError("one logical camera may serve both rear lenses");
        String[] ordinary = {"front-wide", "back", "wide-unusable"};
        if (scan(Request.WIDE, ordinary).selected() != null)
            throw new AssertionError("no rear ultra wide");
        if (!"back".equals(scan(Request.PREFER_WIDE, ordinary).selected()))
            throw new AssertionError("stale preference must fall back to ordinary rear camera");

        // Zoom baseline translation: normal wide (1.0x) and ultra-wide (0.6x).
        assertClose(CameraSelection.effectiveZoomRatio(null, 1.0f, 0.6f, 20.0f), 1.0f, "wide 1x");
        assertClose(CameraSelection.effectiveZoomRatio(null, 3.0f, 0.6f, 20.0f), 3.0f, "wide 3x");
        assertClose(CameraSelection.effectiveZoomRatio(null, 25.0f, 0.6f, 20.0f), 20.0f, "wide clamp");
        assertClose(CameraSelection.effectiveZoomRatio(0.6f, 1.0f, 0.6f, 20.0f), 0.6f, "ultra-wide 1x stays 0.6x");
        assertClose(CameraSelection.effectiveZoomRatio(0.6f, 2.0f, 0.6f, 20.0f), 1.2f, "ultra-wide 2x");
        assertClose(CameraSelection.effectiveZoomRatio(0.6f, 5.0f, 0.6f, 20.0f), 3.0f, "ultra-wide 5x");
        if (CameraSelection.effectiveZoomRatio(0.6f, null, 0.6f, 20.0f) != 0.6f)
            throw new AssertionError("null guest zoom must preserve baseline");
        if (CameraSelection.effectiveZoomRatio(null, 3.0f, null, null) != null)
            throw new AssertionError("unsupported zoom range must leave ratio null");
        assertClose(CameraSelection.maxGuestZoom(null, 0.6f, 20.0f), 20.0f, "max guest zoom wide");
        assertClose(CameraSelection.maxGuestZoom(0.6f, 0.6f, 12.0f), 20.0f, "max guest zoom ultra-wide");
        assertClose(CameraSelection.maxGuestZoom(null, null, null), 1.0f, "unsupported max guest zoom");

        // 60 fps capability advertisement and AE FPS range selection.
        int[] lo60 = {15, 24, 15, 30, 15, 60};
        int[] hi60 = {15, 24, 30, 30, 60, 60};
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 16_666_666L, 0L) != 60)
            throw new AssertionError("capable device must advertise 60 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 16_666_666L, 16_666_666L) != 60)
            throw new AssertionError("fast preview with fast paired YUV still must advertise 60 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 16_666_666L, 33_333_333L) != 30)
            throw new AssertionError("fast preview paired with 30 fps YUV still must cap at 30 fps");
        if (CameraSelection.advertisedMaxFrameRate(true, lo60, hi60, 16_666_666L, 0L) != 30)
            throw new AssertionError("constrained device must stay at 30 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo60, hi60, 33_333_333L, 0L) != 30)
            throw new AssertionError("30 fps preview sensor must advertise 30 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, new int[]{15, 30}, new int[]{30, 30}, 16_666_666L, 0L) != 30)
            throw new AssertionError("no 60 fps AE range must advertise 30 fps");

        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 15, 30) != -1)
            throw new AssertionError("<= 30 fps request should use default AE range");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 15, 50) != -1)
            throw new AssertionError("intermediate 50 fps request must not round up to 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 50, 50) != -1)
            throw new AssertionError("fixed 50 fps request must not round up to 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 60, 60) != 5)
            throw new AssertionError("60/60 request should pick [60, 60]");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 15, 60) != 4)
            throw new AssertionError("15/60 request should pick [15, 60]");
        if (CameraSelection.selectFpsRangeIndex(lo60, hi60, 30, 60) != 4)
            throw new AssertionError("30/60 request without [30, 60] should prefer [15, 60] over fixed [60, 60]");
        if (CameraSelection.selectFpsRangeIndex(new int[]{15, 30}, new int[]{30, 30}, 60, 60) != -1)
            throw new AssertionError("camera without >30 fps range must return -1");

        // Ranges above 60 fps only ([90, 90] or [30, 120]) must not be advertised or selected as 60 fps.
        int[] lo90 = {30, 90}, hi90 = {30, 90};
        int[] lo120 = {30, 30}, hi120 = {30, 120};
        if (CameraSelection.advertisedMaxFrameRate(false, lo90, hi90, 16_666_666L, 0L) != 30)
            throw new AssertionError("90 fps only range must not advertise 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo90, hi90, 60, 60) != -1)
            throw new AssertionError("90 fps only range must not be selected for 60 fps");
        if (CameraSelection.advertisedMaxFrameRate(false, lo120, hi120, 16_666_666L, 0L) != 30)
            throw new AssertionError("120 fps only range must not advertise 60 fps");
        if (CameraSelection.selectFpsRangeIndex(lo120, hi120, 60, 60) != -1)
            throw new AssertionError("120 fps only range must not be selected for 60 fps");

        // A Xiaomi 17's main and front cameras: a film keeps 30 fps where the preview may fall to 5.
        if (CameraSelection.selectFilmRangeIndex(
                new int[]{5, 5, 10, 5, 15, 5, 24, 5, 7, 30, 5, 60},
                new int[]{7, 10, 10, 15, 15, 20, 24, 30, 30, 30, 60, 60}) != 9
                || CameraSelection.selectFilmRangeIndex(new int[]{30, 24}, new int[]{30, 30}) != 0
                || CameraSelection.selectFilmRangeIndex(new int[]{15, 24}, new int[]{30, 30}) != 1)
            throw new AssertionError("a film must take the steadiest range that ends at 30 fps");
        if (CameraSelection.selectFilmRangeIndex(new int[]{15, 24, 60}, new int[]{30, 24, 60}) != -1
                || CameraSelection.selectFilmRangeIndex(null, null) != -1)
            throw new AssertionError("without a steady 30 fps range the preview's must stay");

        // Distinct rear camera IDs with different FPS capabilities under Prefer Ultra Wide.
        if (!"wide-30".equals(CameraSelection.rearCapabilitySource(true, "back-60", "wide-30")))
            throw new AssertionError("Prefer Ultra Wide must use wide source for Back Camera FPS capability");
        if (!"back-60".equals(CameraSelection.rearCapabilitySource(false, "back-60", "wide-30")))
            throw new AssertionError("normal rear mode must use back source for Back Camera FPS capability");
        if (!"back-60".equals(CameraSelection.rearCapabilitySource(true, "back-60", null)))
            throw new AssertionError("missing wide source must fall back to back source");
    }

    private static void assertClose(Float actual, float expected, String label) {
        if (actual == null || Math.abs(actual - expected) > 1e-4f)
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
}
