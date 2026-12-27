// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Shows the app's own log (AppLog) with copy and save. Copy takes the end of the log (the clipboard is small). */
public final class AppLogActivity extends Activity {
    private static final int SAVE = 1, SHOWN = 200 << 10;

    private File[] sessions;
    private File selected;
    private TextView text, info;
    private ScrollView scroll;
    /** An export takes a while: a second tap must not start another. */
    private static boolean working;

    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle b) {
        if (ThemePrefs.monet(this)) setTheme(R.style.Theme_Idroid_Monet);
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            if (android.os.Build.VERSION.SDK_INT < 30) {
                v.setPadding(pad + ins.getSystemWindowInsetLeft(), pad + ins.getSystemWindowInsetTop(),
                        pad + ins.getSystemWindowInsetRight(), pad + ins.getSystemWindowInsetBottom());
            } else {
                Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(pad + i.left, pad + i.top, pad + i.right, pad + i.bottom);
            }
            return android.os.Build.VERSION.SDK_INT < 30 ? ins.consumeSystemWindowInsets() : WindowInsets.CONSUMED;
        });
        info = new TextView(this);
        info.setTextSize(14);
        root.addView(info);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(button(R.string.applog_refresh, v -> load(selected)));
        row.addView(button(R.string.applog_sessions, v -> pick()));
        root.addView(row);
        row = new LinearLayout(this);  // two a row: four broke their words in a larger font
        row.addView(button(R.string.applog_copy, v -> copy()));
        boolean saves = android.os.Build.VERSION.SDK_INT >= 29;  // AppLog.newDownload
        if (saves) row.addView(button(R.string.applog_save, v -> save()));
        root.addView(row);
        LinearLayout whole = new LinearLayout(this);  // the buttons share a row's width
        whole.addView(button(R.string.applog_cam, v -> exportCamera()));
        whole.addView(button(R.string.applog_full, v -> exportFull()));
        if (saves) root.addView(whole);
        text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(11);
        text.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(text);
        root.addView(scroll);
        setContentView(root);
        sessions = AppLog.sessions(AppLog.dir(this));
        File shown = AppLog.currentFile() != null ? AppLog.currentFile() : sessions.length > 0 ? sessions[0] : null;
        String chosen = b == null ? null : b.getString("session");  // turned, or in another theme: the same run
        for (File f : sessions) if (f.getName().equals(chosen)) shown = f;
        load(shown);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (selected != null) out.putString("session", selected.getName());
    }

    private Button button(int label, android.view.View.OnClickListener l) {
        Button x = new Button(this);
        x.setText(label);
        x.setTextSize(12);
        x.setOnClickListener(l);
        x.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return x;
    }

    private void load(File f) {
        selected = f;
        if (f == null || !f.isFile()) {
            info.setText(R.string.applog_none);
            text.setText("");
            return;
        }
        info.setText(getString(R.string.applog_info, f.getName(), f.length() / 1024));
        text.setText(AppLog.tail(f, SHOWN));
        scroll.post(() -> scroll.scrollTo(0, text.getBottom()));  // the newest lines
    }

    private void copy() {
        if (selected == null) return;
        String s = AppLog.tail(selected, 300 << 10);
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("aiDroid log", s));
        Toast.makeText(this, getString(R.string.applog_copied, s.length() / 1024), Toast.LENGTH_LONG).show();
    }

    private void save() {
        if (selected == null || working) return;
        working = true;
        File which = selected;
        Toast.makeText(this, R.string.applog_full_working, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean saved = AppLog.exportToDownloads(this, which);
            done(saved ? getString(R.string.applog_saved)
                    : getString(R.string.applog_save_failed, "Download/" + AppLog.DOWNLOAD_DIR));
        }, "applog-save").start();
    }

    /** A text report about the camera only, in Download/aindroid. */
    private void exportCamera() {
        if (working) return;
        working = true;
        Toast.makeText(this, R.string.applog_full_working, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String name = "aiDroid-kamera-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT)
                    .format(new java.util.Date()) + ".txt";
            String msg;
            try {
                File tmp = new File(getCacheDir(), name);
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) {
                    o.write(CameraReport.build(this).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                msg = AppLog.exportAs(this, tmp, name, "text/plain") ? getString(R.string.applog_full_done, name)
                        : getString(R.string.applog_save_failed, "Download/" + AppLog.DOWNLOAD_DIR);
                tmp.delete();
            } catch (IOException | RuntimeException e) {
                msg = getString(R.string.applog_save_failed, e.toString());
            }
            final String shown = msg;
            done(shown);
        }, "camera-report").start();
    }

    /** One ZIP with everything (device, camera dump, iOS and app logs) in Download/aindroid. */
    private void exportFull() {
        if (working) return;
        working = true;
        Toast.makeText(this, R.string.applog_full_working, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String name = "aiDroid-diagnosis-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT)
                    .format(new java.util.Date()) + ".zip";
            String msg;
            try {
                File zip = LogShare.collect(this);
                msg = AppLog.exportAs(this, zip, name, "application/zip") ? getString(R.string.applog_full_done, name)
                        : getString(R.string.applog_save_failed, "Download/" + AppLog.DOWNLOAD_DIR);
            } catch (IOException | RuntimeException e) {
                msg = getString(R.string.applog_save_failed, e.toString());
            }
            final String shown = msg;
            done(shown);
        }, "diagnosis").start();
    }

    private void done(String told) {
        runOnUiThread(() -> {
            working = false;
            Toast.makeText(this, told, Toast.LENGTH_LONG).show();
        });
    }

    private void pick() {
        sessions = AppLog.sessions(AppLog.dir(this));
        String[] names = new String[sessions.length];
        for (int i = 0; i < names.length; i++) names[i] = sessions[i].getName();
        new AlertDialog.Builder(this).setTitle(R.string.applog_sessions)
                .setItems(names, (d, which) -> load(sessions[which])).show();
    }
}
