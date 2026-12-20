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

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(24 + i.left, 24 + i.top, 24 + i.right, 24 + i.bottom);
            return WindowInsets.CONSUMED;
        });
        info = new TextView(this);
        info.setTextSize(14);
        root.addView(info);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(button(R.string.applog_refresh, v -> load(selected)));
        row.addView(button(R.string.applog_copy, v -> copy()));
        row.addView(button(R.string.applog_save, v -> save()));
        row.addView(button(R.string.applog_sessions, v -> pick()));
        root.addView(row);
        text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(11);
        text.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(text);
        root.addView(sv);
        setContentView(root);
        sessions = AppLog.sessions(AppLog.dir(this));
        load(AppLog.currentFile() != null ? AppLog.currentFile() : sessions.length > 0 ? sessions[0] : null);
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
    }

    private void copy() {
        if (selected == null) return;
        String s = AppLog.tail(selected, 300 << 10);
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("aiDroid log", s));
        Toast.makeText(this, getString(R.string.applog_copied, s.length() / 1024), Toast.LENGTH_LONG).show();
    }

    private void save() {
        if (selected == null) return;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE, selected.getName());
        startActivityForResult(i, SAVE);
    }

    private void pick() {
        sessions = AppLog.sessions(AppLog.dir(this));
        String[] names = new String[sessions.length];
        for (int i = 0; i < names.length; i++) names[i] = sessions[i].getName();
        new AlertDialog.Builder(this).setTitle(R.string.applog_sessions)
                .setItems(names, (d, which) -> load(sessions[which])).show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != SAVE || result != RESULT_OK || data == null || data.getData() == null || selected == null) return;
        Uri uri = data.getData();
        try (InputStream in = new FileInputStream(selected); OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("no output");
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            Toast.makeText(this, R.string.applog_saved, Toast.LENGTH_LONG).show();
        } catch (IOException e) {
            Toast.makeText(this, getString(R.string.applog_save_failed, e.getMessage()), Toast.LENGTH_LONG).show();
        }
    }
}
