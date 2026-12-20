// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

/** Milestone 1: status Shizuku, laporan perangkat, status dan tombol angkat batas phantom. */
public class MainActivity extends Activity {
    private static final int REQUEST_CODE = 1;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private ShizukuShell shell;
    private boolean bound;
    private TextView status;
    private TextView reportView;
    private Button grant;
    private Button check;
    private Button fix;
    private Button share;
    private String lastReport = "";

    private final Shizuku.OnBinderReceivedListener onBinder = this::refresh;
    private final Shizuku.OnBinderDeadListener onDead = this::refresh;
    private final Shizuku.OnRequestPermissionResultListener onPermission = (code, result) -> refresh();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        shell = new ShizukuShell(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets b = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
            v.setPadding(32 + b.left, 32 + b.top, 32 + b.right, 32 + b.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(22);
        status = new TextView(this);
        grant = button(R.string.btn_grant, v -> Shizuku.requestPermission(REQUEST_CODE));
        check = button(R.string.btn_check, v -> runCheck());
        fix = button(R.string.btn_fix, v -> confirmFix());
        share = button(R.string.btn_share, v -> shareReport());
        reportView = new TextView(this);
        reportView.setTextIsSelectable(true);
        reportView.setTypeface(android.graphics.Typeface.MONOSPACE);
        root.addView(title);
        status.setTextSize(16);
        status.setPadding(0, 16, 0, 16);
        root.addView(status);
        for (Button b : new Button[] {grant, check, fix, share}) root.addView(b);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(reportView);
        root.addView(scroll);
        setContentView(root);

        Shizuku.addBinderReceivedListenerSticky(onBinder);
        Shizuku.addBinderDeadListener(onDead);
        Shizuku.addRequestPermissionResultListener(onPermission);
        refresh();
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(onBinder);
        Shizuku.removeBinderDeadListener(onDead);
        Shizuku.removeRequestPermissionResultListener(onPermission);
        if (bound) shell.unbind();
        worker.shutdownNow();
        super.onDestroy();
    }

    private Button button(int label, android.view.View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(l);
        return b;
    }

    private void refresh() {
        runOnUiThread(() -> {
            boolean running = Shizuku.pingBinder();
            boolean granted = running && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            status.setText(!running ? R.string.state_not_running : !granted ? R.string.state_no_permission : R.string.state_ready);
            grant.setEnabled(running && !granted);
            check.setEnabled(granted);
            fix.setEnabled(granted);
            share.setEnabled(!lastReport.isEmpty());
            if (granted && !bound) {
                shell.bind();
                bound = true;
            }
        });
    }

    private void runCheck() {
        reportView.setText(R.string.working);
        worker.execute(() -> {
            Report r = Report.build(shell);
            lastReport = r.text;
            runOnUiThread(() -> {
                reportView.setText(r.text);
                share.setEnabled(true);
            });
        });
    }

    private void confirmFix() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.fix_title)
                .setMessage(R.string.fix_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.fix_confirm, (d, w) -> applyFix())
                .show();
    }

    private void applyFix() {
        reportView.setText(R.string.working);
        worker.execute(() -> {
            boolean[] lifted = new boolean[1];
            String result = PhantomFix.apply(shell, lifted);
            runOnUiThread(() -> reportView.setText(result));
        });
    }

    private void shareReport() {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, lastReport);
        startActivity(Intent.createChooser(send, getString(R.string.btn_share)));
    }
}
