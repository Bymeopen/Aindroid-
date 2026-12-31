// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.Random;

/** Which of the pictures sent to iOS one that it gives to be encoded is (CameraFilm.Prints). */
public final class CameraFilmTest {
    private static final int W = 1920, H = 1440, CUT = 1080, AT = 9;

    /** A scene that moves by a little and has the sensor's noise. */
    private static byte[] picture(int n, Random noise) {
        byte[] p = new byte[AT + W * H * 3 / 2];
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++)
            p[AT + y * W + x] = (byte) (110 + 60 * Math.sin((x + 3 * n) / 90.0) * Math.cos((y + n) / 70.0) + noise.nextGaussian() * 2);
        return p;
    }

    /** What iOS makes of it for a film. */
    private static byte[] cut(byte[] p) {
        byte[] c = new byte[W * CUT * 3 / 2];
        System.arraycopy(p, AT + (H - CUT) / 2 * W, c, 0, W * CUT);
        return c;
    }

    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) {
        Random noise = new Random(1);
        CameraFilm.Prints prints = new CameraFilm.Prints();
        byte[][] sent = new byte[12][];
        for (int i = 0; i < sent.length; i++) {
            sent[i] = picture(i, noise);
            prints.add(CameraFilm.Prints.of(sent[i], AT, W, H), 1000 + i);
        }
        long last = Long.MIN_VALUE;
        for (int i : new int[] {0, 1, 2, 5, 6, 9, 11}) {  // iOS left some out
            long found = prints.find(CameraFilm.Prints.of(cut(sent[i]), 0, W, CUT), last);
            check(found == 1000 + i, "picture " + i + " taken for " + (found - 1000));
            last = found;
        }
        check(prints.find(CameraFilm.Prints.of(cut(sent[3]), 0, W, CUT), last) == -1, "none after the last");
        check(prints.find(new byte[128], 1003) == 1004, "of none alike, the next");
        long awake = 257_461_232_000_000L, always = 466_634_583_000_000L;  // a phone that slept for two days
        check(awake - 50_000_000 + CameraFilm.later(awake - 50_000_000, awake, always) == always - 50_000_000, "a time by the clock that stands still");
        check(CameraFilm.later(always - 50_000_000, awake, always) == 0, "a time by the other");
        check(CameraFilm.later(always - 50_000_000, always, always) == 0, "a phone that never slept");
        byte[] still = picture(0, noise);
        CameraFilm.Prints same = new CameraFilm.Prints();
        for (int i = 0; i < 5; i++) same.add(CameraFilm.Prints.of(still, AT, W, H), i);
        check(same.find(CameraFilm.Prints.of(cut(still), 0, W, CUT), 1) == 2, "of those alike, the first that is left");
    }
}
