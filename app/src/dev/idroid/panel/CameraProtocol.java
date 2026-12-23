// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Messages the guest camera provider sends the app after its first byte (guest/camera/provider.m). */
final class CameraProtocol {
    static final int STILL = 1;
    /** A focus or exposure setting: a CameraControls.Message. */
    static final int CONTROL = 2;
    /** A property iOS set that the provider does not handle: a 16-bit little-endian length, then UTF-8 text. */
    static final int PROPERTY = 9;
    private static final int MAX_TEXT = 1024;

    private CameraProtocol() {}

    /** The text of a PROPERTY message whose code byte was just read. */
    static String readProperty(InputStream in) throws IOException {
        int lo = in.read(), hi = in.read();
        if (lo < 0 || hi < 0) throw new IOException("short property message");
        int n = lo | (hi << 8);
        if (n > MAX_TEXT) throw new IOException("property message too long: " + n);
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            int c = in.read();
            if (c < 0) throw new IOException("short property message");
            b[i] = (byte) c;
        }
        return new String(b, StandardCharsets.UTF_8);
    }
}
