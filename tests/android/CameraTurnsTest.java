// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** The gyroscope's samples between its thread and the one that draws (CameraSteady.Turns). */
public final class CameraTurnsTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) throws Exception {
        CameraSteady.Turns turns = new CameraSteady.Turns();
        long[] next = {0};
        CameraSteady.Turns.To to = (t, x, y, z) -> {
            check(t == next[0]++ && x == t && y == -t && z == 2 * t, "in order and whole: " + t);
        };
        int room = 0;
        while (turns.add(room, room, -room, 2 * room)) room++;
        check(room >= 200, "a second of them fits");  // at 200 a second
        turns.take(to);
        check(next[0] == room, "all taken");
        next[0] = 0;
        Thread adds = new Thread(() -> {
            for (int i = 0; i < 100_000; ) if (turns.add(i, i, -i, 2 * i)) i++; else Thread.yield();
        });
        adds.start();
        while (adds.isAlive()) turns.take(to);
        turns.take(to);
        check(next[0] == 100_000, "none lost between two threads");
    }
}
