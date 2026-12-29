package io.github.aaron_gh.guestdroid;

import android.content.Context;
import android.content.SharedPreferences;

/** Opt-in configuration for the experimental Android 7 Goldfish graphics bridge. */
final class GoldfishRenderer {
    static final String PREFERENCES = "goldfish_renderer";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_STATUS = "status";

    private GoldfishRenderer() {
    }

    static boolean isEnabled(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, enabled)
                .remove(KEY_STATUS)
                .apply();
    }

    static void setStatus(Context context, String status) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString(KEY_STATUS, status)
                .apply();
    }

    static String status(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getString(KEY_STATUS, null);
    }
}
