// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Size;

import java.util.Arrays;
import java.util.Set;

/** Everything Camera2 says about every camera and each physical lens of a logical camera, as text for a bug report. */
final class CameraDump {
    private CameraDump() {}

    static String build(Context c) {
        StringBuilder s = new StringBuilder("Camera2 dump\n");
        try {
            CameraManager m = c.getSystemService(CameraManager.class);
            for (String id : m.getCameraIdList()) dump(s, m, id, "camera");
        } catch (Exception e) {
            s.append("\nerror: ").append(e).append('\n');
        }
        return s.toString();
    }

    private static void dump(StringBuilder s, CameraManager m, String id, String label) {
        try {
            CameraCharacteristics c = m.getCameraCharacteristics(id);
            s.append("\n===== ").append(label).append(' ').append(id).append(" =====\n");
            for (CameraCharacteristics.Key<?> k : c.getKeys()) {
                try {
                    s.append(k.getName()).append(" = ").append(format(c.get(k))).append('\n');
                } catch (RuntimeException e) {
                    s.append(k.getName()).append(" = (unreadable: ").append(e).append(")\n");
                }
            }
            Set<String> physical = android.os.Build.VERSION.SDK_INT >= 28 ? c.getPhysicalCameraIds() : java.util.Collections.<String>emptySet();
            if (label.equals("camera")) for (String pid : physical) dump(s, m, pid, "physical lens of " + id + ":");
        } catch (Exception e) {
            s.append("\n===== ").append(label).append(' ').append(id).append(" unreadable: ").append(e).append('\n');
        }
    }

    static String format(Object v) {
        if (v == null) return "null";
        if (v instanceof StreamConfigurationMap) return streams((StreamConfigurationMap) v);
        if (v.getClass().isArray()) {
            int n = java.lang.reflect.Array.getLength(v);
            StringBuilder b = new StringBuilder("[");
            for (int i = 0; i < n; i++) {
                if (i > 0) b.append(", ");
                b.append(format(java.lang.reflect.Array.get(v, i)));
            }
            return b.append(']').toString();
        }
        return String.valueOf(v);
    }

    private static String streams(StreamConfigurationMap map) {
        StringBuilder b = new StringBuilder("\n");
        for (int fmt : map.getOutputFormats()) {
            Size[] sizes = map.getOutputSizes(fmt);
            b.append("    format ").append(fmt).append(": ");
            if (sizes == null) {
                b.append("(none)\n");
                continue;
            }
            Size[] top = sizes.clone();
            Arrays.sort(top, (x, y) -> Long.compare((long) y.getWidth() * y.getHeight(), (long) x.getWidth() * x.getHeight()));
            for (int i = 0; i < top.length; i++) b.append(i > 0 ? " " : "").append(top[i]);
            b.append('\n');
        }
        return b.toString().replaceAll("\n$", "");
    }
}
