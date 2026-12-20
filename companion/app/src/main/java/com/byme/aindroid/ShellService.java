// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** Layanan pengguna Shizuku: dijalankan sebagai uid shell, memeriksa daftar putih lalu menjalankan perintah. */
public class ShellService extends IShell.Stub {
    public ShellService() {}

    @Override
    public void destroy() {
        System.exit(0);
    }

    @Override
    public String[] run(String[] argv, int timeoutMs) {
        if (!Allowlist.allowed(argv)) return new String[] {"126", "", "perintah tidak diizinkan"};
        try {
            Process p = new ProcessBuilder(argv).start();
            p.getOutputStream().close();
            StreamGrabber out = new StreamGrabber(p.getInputStream());
            StreamGrabber err = new StreamGrabber(p.getErrorStream());
            out.start();
            err.start();
            if (!p.waitFor(Math.max(1000, timeoutMs), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return new String[] {"124", out.text(), "waktu habis"};
            }
            out.join(2000);
            err.join(2000);
            return new String[] {Integer.toString(p.exitValue()), out.text(), err.text()};
        } catch (IOException | InterruptedException e) {
            return new String[] {"127", "", String.valueOf(e)};
        }
    }

    private static final class StreamGrabber extends Thread {
        private final InputStream in;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        StreamGrabber(InputStream in) {
            this.in = in;
        }

        @Override
        public void run() {
            byte[] b = new byte[8192];
            try {
                for (int n; (n = in.read(b)) > 0; ) {
                    synchronized (buf) {
                        if (buf.size() < (4 << 20)) buf.write(b, 0, n);
                    }
                }
            } catch (IOException ignored) {
                // Aliran ditutup bersama proses.
            }
        }

        String text() {
            synchronized (buf) {
                return buf.toString();
            }
        }
    }
}
