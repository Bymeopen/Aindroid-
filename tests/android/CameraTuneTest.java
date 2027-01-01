// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** The camera's settings: each has a usual step, and what a photo's exposure is made of. */
public final class CameraTuneTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    private static void tones() {
        for (int kind = 1; kind <= 2; kind++) {
            float[] c = CameraTune.curve(128, kind);
            if (c[0] != 0 || c[1] != 0 || c[254] != 1 || Math.abs(c[255] - 1) > 1e-4) throw new AssertionError("black and white stay, " + kind);
            for (int i = 2; i < c.length; i += 2)
                if (c[i] <= c[i - 2] || c[i + 1] < c[i - 1]) throw new AssertionError("never darker for more light, " + kind + " at " + i);
        }
        if (Math.abs(CameraTune.tone(0.18, 1) - 0.4614) > 0.001) throw new AssertionError("sRGB's middle grey");
        if (!(CameraTune.tone(0.02, 2) > CameraTune.tone(0.02, 1)) || !(1 - CameraTune.tone(0.9, 2) < 1 - CameraTune.tone(0.9, 1)))
            throw new AssertionError("dark places lifted");
    }

    public static void main(String[] args) {
        tones();
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (CameraTune.Item i : CameraTune.Item.values()) {
            check(i.usual >= 0 && i.usual < i.steps.length && i.steps.length >= 2, i + " has its usual step");
            check(keys.add(i.key), i + " has a key of its own");
            check(CameraTune.of(i) == i.steps[i.usual], i + " is as usual at first");
        }
        check(keys.size() == 23, "23 settings");
        for (CameraTune.Profile p : CameraTune.Profile.values()) for (CameraTune.Item i : CameraTune.Item.values())
            check(p.step(i) >= 0 && p.step(i) < i.steps.length && (p != CameraTune.Profile.USUAL || p.step(i) == i.usual), p + " sets " + i);
        // By how the hand moves: still, unknown, shaking.
        check(CameraTune.longest(0, 0) == 25_000_000 && CameraTune.longest(0, -1) == 20_000_000, "a still hand, and an unknown one");
        check(CameraTune.longest(0, 500) == 16_000_000 && CameraTune.longest(0, 9000) == 10_000_000, "a shaking hand");
        check(CameraTune.longest(-1, 9000) == 0 && CameraTune.longest(5, 0) == 5_000_000, "what the user says");
        // The light stays the same as far as the camera can go.
        int[] m = CameraTune.exposed(30_000_000, 15_000_000, 1000, 100, 50, 4000, 3199);
        check(m[0] == 2000 && m[1] == 100, "half as long, twice as sensitive");
        m = CameraTune.exposed(30_000_000, 10_000_000, 3000, 100, 50, 4000, 3199);
        check(m[0] == 4000 && m[1] == 225, "the rest by the boost");
        m = CameraTune.exposed(30_000_000, 10_000_000, 4000, 114, 50, 4000, 100);
        check(m[0] == 4000 && m[1] == 100, "without a boost");
        check(VideoEncoderLink.filmBits(0) == 0 && VideoEncoderLink.filmBits(7_651_584) == 15_303_168 && VideoEncoderLink.filmBits(100_000_000) == 120_000_000, "data of films");
        System.out.println("CameraTuneTest: ok");
    }
}
