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
        // A camera whose frames come up to 4 ms early or late, 80 ms old: once settled they go one with each that comes.
        for (int first = 41; first < 160; first += 7) {
            CameraSteady.Steps steps = new CameraSteady.Steps();
            int waiting = 0, uneven = 0, seen = 0;
            for (int i = 0; i < 600; i++) {
                waiting++;
                int gone = 0;
                while (waiting > 0) {
                    long age = (80 + 33L * (waiting - 1) + Math.round(4 * Math.sin(i * 2.4))) * 1_000_000, span = 33_000_000L * (waiting - 1);
                    if (CameraSteady.due(age, first * 1_000_000L, span, waiting, 0)) steps.late(waiting);
                    else if (!steps.due(waiting)) break;
                    else steps.room(!CameraSteady.due(age + 50_000_000, first * 1_000_000L, span, waiting, 0));
                    waiting--;
                    gone++;
                }
                if (i >= 60) { seen++; if (gone != 1) uneven++; }
            }
            if (uneven > seen / 50) throw new AssertionError(uneven + " of " + seen + " steps uneven with " + first);
        }
        if (held(80, 80) != 2) throw new AssertionError("two frames fit into what the viewfinder allows");
        if (held(80, 400) != 7) throw new AssertionError("no more than is looked ahead");
        if (CameraSteady.tooSlow(12e6) || !CameraSteady.tooSlow(20e6)) throw new AssertionError("20 ms a frame are too many, 12 are not");
        if (held(300, 80) != 0) throw new AssertionError("a camera that is late already waits for nothing");
    }
}
