package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The user's TeleSave switches (Settings → TeleSave).
 *
 * Each feature is ON only when the user has it on AND the bot has not switched
 * it off remotely (config app_update → flags, see SaveContentUpdater.flag):
 * the remote flag is a kill switch, never a way to turn something on for a
 * user who turned it off.
 */
public class SaveContentSettings {

    public static final String SAVE_PROTECTED = "protected";
    public static final String SCREENSHOTS = "screen";
    public static final String VIEW_ONCE = "view_once";
    public static final String KEEP_DELETED = "keep_deleted";
    public static final String EDIT_HISTORY = "edit_history";
    public static final String GHOST_READ = "ghost_read";
    public static final String GHOST_TYPING = "ghost_typing";
    public static final String GHOST_ONLINE = "ghost_online";
    public static final String GHOST_STORIES = "ghost_stories";

    private static final String PREFS = "sc_settings";

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** What the user picked; ghost mode is off until they turn it on. */
    public static boolean local(String key) {
        try {
            return prefs().getBoolean(key, !key.startsWith("ghost_"));
        } catch (Throwable e) {
            return !key.startsWith("ghost_");
        }
    }

    public static void set(String key, boolean on) {
        prefs().edit().putBoolean(key, on).apply();
        apply();
    }

    /** The remote switch that can turn this feature off. Ghost mode shares one. */
    private static String remote(String key) {
        return key.startsWith("ghost_") ? "ghost" : key;
    }

    /** On for the user and not switched off by the bot. */
    public static boolean on(String key) {
        return local(key) && SaveContentUpdater.flag(remote(key));
    }

    /** Whether the bot switched this feature off for everyone. */
    public static boolean blocked(String key) {
        return !SaveContentUpdater.flag(remote(key));
    }

    /** Copies the save switches into the fields the rest of the app reads. */
    public static void apply() {
        SaveContent.UNLOCK_PROTECTED = on(SAVE_PROTECTED);
        SaveContent.UNLOCK_SCREEN = on(SCREENSHOTS);
        SaveContent.UNLOCK_SELF_DESTRUCT = on(VIEW_ONCE);
    }
}
