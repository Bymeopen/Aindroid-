// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** How long a recording's frames are held back (CameraSteady.due), at 30 a second. */
public final class CameraAheadTest {
    /** The frames that have come after the one drawn, with the camera's own delay and that of the stream's first frame. */
    private static int held(int delay, int first) { return held(delay, first, 0); }

    /** more: ms that drawing and sending takes longer than it did with the first frame. */
    private static int held(int delay, int first, int more) {
        for (int n = 0; ; n++)
            if (CameraSteady.due((delay + 33L * n) * 1_000_000, first * 1_000_000L, 33_000_000L * n, n + 1, more * 1_000_000L)) return n;
    }

    public static void main(String[] args) {
        for (int delay = 20; delay <= 200; delay += 5) for (int first = 20; first <= 600; first += 5) {
            int n = held(delay, first);
            if (n > 0 && delay + 33 * n > first + 100) throw new AssertionError("later than iOS's viewfinder allows: " + delay + " " + first);
            for (int more = 0; more <= 60; more += 5) {
                int m = held(delay, first, more);
                if (m > n || m > 0 && delay + 33 * m + more > first + 100) throw new AssertionError("later than allowed with " + more + " ms more work: " + delay + " " + first);
            }
            if (n >= CameraSteady.HELD) throw new AssertionError("more frames than there is room for");
        }
        if (held(80, 80) != 2) throw new AssertionError("two frames fit into what the viewfinder allows");
        if (held(80, 400) != 7) throw new AssertionError("no more than is looked ahead");
        if (CameraSteady.tooSlow(12e6) || !CameraSteady.tooSlow(20e6)) throw new AssertionError("20 ms a frame are too many, 12 are not");
        if (held(300, 80) != 0) throw new AssertionError("a camera that is late already waits for nothing");
    }
}
