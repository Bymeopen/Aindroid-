// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import java.io.IOException;

/** Penjalan perintah sebagai uid shell. Diimplementasikan Shizuku di app, dan tiruan di uji. */
interface Shell {
    final class Result {
        final int exit;
        final String out;
        final String err;

        Result(int exit, String out, String err) {
            this.exit = exit;
            this.out = out == null ? "" : out;
            this.err = err == null ? "" : err;
        }

        boolean ok() {
            return exit == 0;
        }
    }

    Result run(String... argv) throws IOException;
}
