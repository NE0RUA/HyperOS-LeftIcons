package io.github.hyperos.lefticons;

import android.content.SharedPreferences;

import java.util.HashSet;

/**
 * Shared preference keys, default values, and icon slot definitions.
 */
public final class Prefs {

    public static final String PREFS_NAME = "left_icons_prefs";
    public static final String KEY_ENABLED = "enabled";
    // v2 key: default switched to false in 1.0.7 to keep SystemUI CPU/IPC overhead near zero.
    public static final String KEY_DEBUG = "debug_log_v2";
    // v2 key: semantics changed in 1.0.2 (only disables experimental geometry hooks,
    // animation wiring always stays on). New key so the old saved "true" doesn't carry over.
    public static final String KEY_NATIVE = "native_compat_v2";
    public static final String KEY_ISLAND_HIDE_BIG5G = "island_hide_big5g";
    public static final String KEY_HOTSPOT_HIDE_ON_ISLAND = "hotspot_hide_on_island";
    public static final String KEY_LEFT_ICON_GAP_X10 = "left_icon_gap_x10";
    public static final String KEY_CLOCK_ICON_GAP_X10 = "clock_icon_gap_x10";
    public static final String KEY_LEFT_ICON_OFFSET_Y_X10 = "left_icon_offset_y_x10";
    public static final String KEY_PREFIX_SLOT = "slot_";
    /** Virtual slot (not in config_statusBarIcons): splits roaming R indicator out of mobile signal. */
    public static final String SLOT_ROAMING = "roaming";

    /** Spacing & offset values are stored in tenths of dp (e.g. 40 = 4.0 dp). */
    public static final int GAP_STEP_X10 = 5;
    public static final int MIN_LEFT_ICON_GAP_X10 = 0;
    public static final int MAX_LEFT_ICON_GAP_X10 = 120;
    public static final int DEFAULT_LEFT_ICON_GAP_X10 = 40;
    public static final int MIN_CLOCK_ICON_GAP_X10 = -60;
    public static final int MAX_CLOCK_ICON_GAP_X10 = 120;
    public static final int DEFAULT_CLOCK_ICON_GAP_X10 = 0;
    public static final int OFFSET_Y_STEP_X10 = 2;
    public static final int MIN_LEFT_ICON_OFFSET_Y_X10 = -40;
    public static final int MAX_LEFT_ICON_OFFSET_Y_X10 = 40;
    public static final int DEFAULT_LEFT_ICON_OFFSET_Y_X10 = 0;

    public static final class SlotItem {
        public final String slot;
        public final String title;
        public final String summary;
        public final boolean defaultEnabled;

        public SlotItem(String slot, String title, String summary, boolean defaultEnabled) {
            this.slot = slot;
            this.title = title;
            this.summary = summary;
            this.defaultEnabled = defaultEnabled;
        }

        public String prefKey() {
            return KEY_PREFIX_SLOT + slot;
        }
    }

    public static final SlotItem[] SLOTS = new SlotItem[]{
            new SlotItem("volume", "声音情景（静音 / 震动）", "slot: volume（默认开启）", true),
            new SlotItem("location", "GPS 定位", "slot: location（默认开启）", true),
            new SlotItem("zen", "勿扰模式", "slot: zen（默认开启）", true),
            new SlotItem("alarm_clock", "闹钟", "slot: alarm_clock", false),
            new SlotItem("network_speed", "实时网速", "slot: network_speed", false),
            new SlotItem("bluetooth", "蓝牙", "slot: bluetooth", false),
            new SlotItem("nfc", "NFC", "slot: nfc", false),
            new SlotItem("headset", "耳机", "slot: headset", false),
            new SlotItem("vpn", "VPN", "slot: vpn", false),
            new SlotItem("hotspot", "个人热点", "slot: hotspot（默认开启）", true),
            new SlotItem(SLOT_ROAMING, "漫游（R）", "拆分信号格内的漫游标识到左侧（默认开启）", true)
    };

    private Prefs() {
    }

    public static int clampGapX10(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    public static boolean readEnabled(SharedPreferences prefs) {
        if (prefs == null) return true;
        return prefs.getBoolean(KEY_ENABLED, true);
    }

    public static boolean readDebug(SharedPreferences prefs) {
        if (prefs == null) return false;
        return prefs.getBoolean(KEY_DEBUG, false);
    }

    /** Experimental-geometry-off switch: only disables the island width-mirror and
     *  translationX/onLayout hooks. Animation/controller wiring always stays on.
     *  Default off (= full experimental mode, field-tested v1.0.0 behavior). */
    public static boolean readNative(SharedPreferences prefs) {
        if (prefs == null) return false;
        return prefs.getBoolean(KEY_NATIVE, false);
    }

    public static boolean readIslandHideBig5g(SharedPreferences prefs) {
        if (prefs == null) return true;
        return prefs.getBoolean(KEY_ISLAND_HIDE_BIG5G, true);
    }

    public static boolean readHotspotHideOnIsland(SharedPreferences prefs) {
        if (prefs == null) return true;
        return prefs.getBoolean(KEY_HOTSPOT_HIDE_ON_ISLAND, true);
    }

    public static int readLeftIconGapX10(SharedPreferences prefs) {
        int val = prefs == null ? DEFAULT_LEFT_ICON_GAP_X10 : prefs.getInt(KEY_LEFT_ICON_GAP_X10, DEFAULT_LEFT_ICON_GAP_X10);
        return clampGapX10(val, MIN_LEFT_ICON_GAP_X10, MAX_LEFT_ICON_GAP_X10);
    }

    public static int readClockIconGapX10(SharedPreferences prefs) {
        int val = prefs == null ? DEFAULT_CLOCK_ICON_GAP_X10 : prefs.getInt(KEY_CLOCK_ICON_GAP_X10, DEFAULT_CLOCK_ICON_GAP_X10);
        return clampGapX10(val, MIN_CLOCK_ICON_GAP_X10, MAX_CLOCK_ICON_GAP_X10);
    }

    public static int readLeftIconOffsetYX10(SharedPreferences prefs) {
        int val = prefs == null ? DEFAULT_LEFT_ICON_OFFSET_Y_X10 : prefs.getInt(KEY_LEFT_ICON_OFFSET_Y_X10, DEFAULT_LEFT_ICON_OFFSET_Y_X10);
        return clampGapX10(val, MIN_LEFT_ICON_OFFSET_Y_X10, MAX_LEFT_ICON_OFFSET_Y_X10);
    }

    public static HashSet<String> readLeftSlots(SharedPreferences prefs) {
        HashSet<String> result = new HashSet<String>();
        for (SlotItem item : SLOTS) {
            boolean checked = (prefs == null)
                    ? item.defaultEnabled
                    : prefs.getBoolean(item.prefKey(), item.defaultEnabled);
            if (checked) {
                result.add(item.slot);
            }
        }
        return result;
    }

    public static void ensureDefaults(SharedPreferences localPrefs) {
        if (localPrefs == null || localPrefs.contains(KEY_ENABLED)) return;
        SharedPreferences.Editor editor = localPrefs.edit();
        editor.putBoolean(KEY_ENABLED, true);
        editor.putBoolean(KEY_DEBUG, false);
        editor.putBoolean(KEY_NATIVE, false);
        editor.putBoolean(KEY_ISLAND_HIDE_BIG5G, true);
        editor.putBoolean(KEY_HOTSPOT_HIDE_ON_ISLAND, true);
        editor.putInt(KEY_LEFT_ICON_GAP_X10, DEFAULT_LEFT_ICON_GAP_X10);
        editor.putInt(KEY_CLOCK_ICON_GAP_X10, DEFAULT_CLOCK_ICON_GAP_X10);
        editor.putInt(KEY_LEFT_ICON_OFFSET_Y_X10, DEFAULT_LEFT_ICON_OFFSET_Y_X10);
        for (SlotItem item : SLOTS) {
            editor.putBoolean(item.prefKey(), item.defaultEnabled);
        }
        editor.apply();
    }
}
