// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;

import java.io.File;
import java.util.Date;
import java.util.regex.Pattern;

/** A text report about the camera only: what Camera2 offers, what iOS was told, and the camera lines of every log. */
final class CameraReport {
    static final Pattern CAMERA = Pattern.compile(
            "(?i)camera|iDroidCamera|CameraDevice|ImageReader|cameracaptured|appleh13|AVCapture|mediasafetynet|ISP\\.|lens request|focus|stream use cases|stream ended");
    private static final int MAX_LINES = 6000;

    private CameraReport() {}

    /** The lines of `text` that match, at most `max` (the last ones). */
    static String filter(String text, Pattern p, int max) {
        return filter(new java.io.BufferedReader(new java.io.StringReader(text)), p, max);
    }

    private static String filter(java.io.BufferedReader from, Pattern p, int max) {
        java.util.ArrayDeque<String> keep = new java.util.ArrayDeque<>();
        try {
            for (String line; (line = from.readLine()) != null; ) {
                if (!p.matcher(line).find()) continue;
                if (keep.size() == max) keep.removeFirst();
                keep.addLast(line);
            }
        } catch (java.io.IOException e) {
            keep.addLast("[" + e + "]");
        }
        return String.join("\n", keep);
    }

    /** Of a whole file, however long: iOS's logs in it can be far more than the app's. */
    private static String filter(File f) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8))) {
            return filter(r, CAMERA, MAX_LINES);
        } catch (java.io.IOException e) {
            return "[" + e + "]";
        }
    }

    static String build(Context c) {
        File home = c.getFilesDir(), root = new File(home, "root");  // iOS writes under root, links as well
        StringBuilder s = new StringBuilder("aiDroid camera report ").append(new Date()).append("\n")
                .append(UpdateCheck.currentVersion(c)).append(" | ").append(android.os.Build.MANUFACTURER).append(' ')
                .append(android.os.Build.MODEL).append(" | Android ").append(android.os.Build.VERSION.RELEASE).append('\n');
        s.append("\n## What iOS was told (camera-capabilities.json)\n")
                .append(AppLog.tail(new File(home, "camera-capabilities.json"), 64 << 10)).append('\n');
        s.append("\n## Camera2 dump\n").append(CameraDump.build(c)).append('\n');
        File[] runs = AppLog.sessions(AppLog.dir(c));
        for (int i = 0; i < Math.min(3, runs.length); i++) {
            s.append("\n## App log, camera lines: ").append(runs[i].getName()).append('\n')
                    .append(filter(runs[i])).append('\n');
        }
        for (String rel : new String[] {"ikernel.log", "root/private/var/log/com.apple.xpc.launchd/launchd.log", "gpu-host.log"}) {
            File f = new File(home, rel);
            if (rel.startsWith("root/") ? !GuestFile.plain(root, f) : !f.isFile()) continue;
            s.append("\n## iOS side, camera lines: ").append(rel).append('\n')
                    .append(filter(f)).append('\n');
        }
        File crashes = new File(home, "root/private/var/mobile/Library/Logs/CrashReporter");
        File[] list = crashes.listFiles(f -> f.getName().toLowerCase(java.util.Locale.ROOT).contains("camera") && GuestFile.plain(root, f));
        if (list != null) for (int i = 0; i < Math.min(3, list.length); i++)
            s.append("\n## iOS crash report: ").append(list[i].getName()).append('\n').append(AppLog.tail(list[i], 64 << 10)).append('\n');
        return s.toString();
    }
}
