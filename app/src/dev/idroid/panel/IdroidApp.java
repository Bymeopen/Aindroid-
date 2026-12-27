// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Application;
import android.content.Context;
import android.content.res.Resources;

/**
 * Gives the application context the language chosen in Settings (AppLanguage) and starts the
 * optional privilege backend listener without blocking startup.
 */
public final class IdroidApp extends Application {
    private volatile String localizedTag = "";
    private volatile Context localized;

    @Override
    public void onCreate() {
        super.onCreate();
        // Known before any of its components are made: the log follows that device's files, not the phone's as well.
        if (android.os.Build.VERSION.SDK_INT >= 28 && getProcessName().endsWith(":watch")) WatchActivity.companion = true;
        AppLog.start(this);
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            private int shown;
            @Override public void onActivityStarted(android.app.Activity a) { if (shown++ == 0) AppLog.away(false); }
            @Override public void onActivityStopped(android.app.Activity a) { if (--shown == 0) AppLog.away(true); }
            @Override public void onActivityCreated(android.app.Activity a, android.os.Bundle b) { }
            @Override public void onActivityResumed(android.app.Activity a) { }
            @Override public void onActivityPaused(android.app.Activity a) { }
            @Override public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle b) { }
            @Override public void onActivityDestroyed(android.app.Activity a) { }
        });
        HostPrivilege.init(this);
    }

    @Override
    public Resources getResources() {
        String tag = AppLanguage.saved(this);
        if (tag.isEmpty()) return super.getResources();
        Context c = localized;
        if (c == null || !tag.equals(localizedTag)) {
            synchronized (this) {
                if (localized == null || !tag.equals(localizedTag)) {
                    localized = AppLanguage.wrap(getBaseContext(), tag);
                    localizedTag = tag;
                }
                c = localized;
            }
        }
        return c.getResources();
    }
}
