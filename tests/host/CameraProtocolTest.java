// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.IOException;

public class CameraProtocolTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }

    static boolean fails(byte[] data) {
        try {
            CameraProtocol.readProperty(new ByteArrayInputStream(data));
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    public static void main(String[] a) throws Exception {
        byte[] text = "FocusPoint = {X=0.5 Y=0.25}".getBytes("UTF-8");
        byte[] msg = new byte[2 + text.length];
        msg[0] = (byte) (text.length & 0xff);
        msg[1] = (byte) (text.length >> 8);
        System.arraycopy(text, 0, msg, 2, text.length);
        eq("property text", "FocusPoint = {X=0.5 Y=0.25}", CameraProtocol.readProperty(new ByteArrayInputStream(msg)));
        eq("empty text", "", CameraProtocol.readProperty(new ByteArrayInputStream(new byte[] {0, 0})));
        eq("short header", true, fails(new byte[] {5}));
        eq("short body", true, fails(new byte[] {5, 0, 'a'}));
        eq("too long", true, fails(new byte[] {(byte) 0xff, (byte) 0xff}));
        System.out.println(fails == 0 ? "CameraProtocolTest: all passed" : "CameraProtocolTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
