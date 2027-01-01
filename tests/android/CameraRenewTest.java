// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/** Who had the grainy iPhone profile gets the new one, and nobody else's settings change (CameraTune.renew). */
public final class CameraRenewTest {
    private static SharedPreferences prefs(Map<String, Object> in) {
        SharedPreferences.Editor[] e = new SharedPreferences.Editor[1];
        e[0] = (SharedPreferences.Editor) Proxy.newProxyInstance(CameraRenewTest.class.getClassLoader(), new Class<?>[] {SharedPreferences.Editor.class}, (p, m, a) -> {
            if (m.getName().equals("putInt")) in.put((String) a[0], a[1]);
            if (m.getName().equals("remove")) in.remove(a[0]);
            return m.getReturnType() == void.class ? null : m.getReturnType() == boolean.class ? (Object) true : e[0];
        });
        return (SharedPreferences) Proxy.newProxyInstance(CameraRenewTest.class.getClassLoader(), new Class<?>[] {SharedPreferences.class}, (p, m, a) ->
                m.getName().equals("getInt") ? in.getOrDefault(a[0], a[1]) : m.getName().equals("edit") ? e[0] : null);
    }

    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) {
        Map<String, Object> old = new HashMap<>();
        String[] keys = {"highlights", "film_steady", "film_sharp", "photo_sharp", "photo_noise", "night_smooth"};
        int[] steps = {4, 2, 0, 1, 1, 0};
        for (int i = 0; i < keys.length; i++) old.put("camera_tune_" + keys[i], steps[i]);
        Map<String, Object> own = new HashMap<>(old), none = new HashMap<>();
        own.put("camera_tune_colour", 4);
        Map<String, Object> ownBefore = new HashMap<>(own);
        CameraTune.renew(prefs(old));
        check(CameraTune.Profile.of(prefs(old)) == CameraTune.Profile.IPHONE, "the iPhone profile as it is now: " + old);
        check(!old.containsKey("camera_tune_photo_noise") && !old.containsKey("camera_tune_night_smooth"), "with the usual noise reduction");
        CameraTune.renew(prefs(own));
        check(own.equals(ownBefore), "the user's own stay");
        CameraTune.renew(prefs(none));
        check(none.isEmpty(), "the usual ones stay");
    }
}
