// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

/** Kerangka Milestone 1: hanya menampilkan apakah Shizuku berjalan. Belum ada fitur. */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView t = new TextView(this);
        t.setPadding(48, 96, 48, 48);
        t.setText(getString(R.string.shizuku_status,
                getString(Shizuku.pingBinder() ? R.string.shizuku_running : R.string.shizuku_stopped)));
        setContentView(t);
    }
}
