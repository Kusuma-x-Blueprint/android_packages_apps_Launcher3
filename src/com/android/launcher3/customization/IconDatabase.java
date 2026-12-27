package com.android.launcher3.customization;

import android.content.Context;
import android.content.SharedPreferences;

import com.android.launcher3.BuildConfig;
import com.android.launcher3.LauncherPrefs;
import com.android.launcher3.util.ComponentKey;

public class IconDatabase {

    private static final String PREF_FILE_NAME = BuildConfig.APPLICATION_ID + ".ICON_DATABASE";
    public static final String KEY_ICON_PACK = "pref_icon_pack";
    public static final String VALUE_DEFAULT = "";

    public static String getGlobal(Context context) {
        return LauncherPrefs.get(context).get(LauncherPrefs.ICON_PACK);
    }

    public static void setGlobal(Context context, String value) {
        LauncherPrefs.get(context).put(LauncherPrefs.ICON_PACK, value == null ? VALUE_DEFAULT : value);
    }

    public static void resetGlobal(Context context) {
        LauncherPrefs.get(context).put(LauncherPrefs.ICON_PACK, VALUE_DEFAULT);
    }

    public static String getByComponent(Context context, ComponentKey key) {
        return getIconPackPrefs(context).getString(key.toString(), getGlobal(context));
    }

    public static void setForComponent(Context context, ComponentKey key, String value) {
        getIconPackPrefs(context).edit().putString(key.toString(), value).apply();
    }

    public static void resetForComponent(Context context, ComponentKey key) {
        getIconPackPrefs(context).edit().remove(key.toString()).apply();
    }

    private static SharedPreferences getIconPackPrefs(Context context) {
        return context.getSharedPreferences(PREF_FILE_NAME, Context.MODE_PRIVATE);
    }
}
