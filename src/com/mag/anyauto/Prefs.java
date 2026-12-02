package com.mag.anyauto;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The apps chosen for the car and the one shown last. */
public final class Prefs {
    private static final String CAR_APPS = "car_apps";
    private static final String LAST = "last";
    private static final String KEYBOARD_ON_CAR = "keyboard_on_car";
    private static final String FULL_SCREEN = "full_screen";
    private static final String KEEP_PHONE_ON = "keep_phone_on";
    private static final String AUTO_UPDATE = "auto_update";
    private static final String UPDATE_CHECKED = "update_checked";
    private static final String UPDATE_VERSION = "update_version";
    private static final String NAV_BAR = "nav_bar";
    private static final String NAV_RIGHT = "nav_right";
    private static final String PHONE_GROUP = "phone_group";
    private static final String DARK_NOTE_HIDDEN = "dark_note_hidden";
    private static final String DARK_TOLD = "dark_told";
    private static final String CAR_KNOB = "car_knob";
    private static final String POINTER_TOLD = "pointer_told";
    private static final String POINTER_BUTTONS = "pointer_buttons";
    private static final String ZOOM = "zoom";
    private static final String NAV_BUTTON = "nav_button";
    private static final String PHONE_APPS = "phone_layout_apps";
    public static final int ZOOM_MIN = 80, ZOOM_MAX = 200, ZOOM_STEP = 10;
    // the split pane can go smaller: a narrow pane laid out as a phone looks big on a car screen
    public static final int PANE_ZOOM_MIN = 50;

    private Prefs() {
    }

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences("anyauto", Context.MODE_PRIVATE);
    }

    static Set<String> carApps(Context c) {
        return new HashSet<>(p(c).getStringSet(CAR_APPS, new HashSet<>()));
    }

    static boolean isCarApp(Context c, ComponentName cn) {
        return carApps(c).contains(cn.flattenToString());
    }

    static void setCarApp(Context c, ComponentName cn, boolean on) {
        Set<String> s = carApps(c);
        if (on) s.add(cn.flattenToString());
        else s.remove(cn.flattenToString());
        p(c).edit().putStringSet(CAR_APPS, s).apply();
    }

    static List<ComponentName> carAppComponents(Context c) {
        List<ComponentName> out = new ArrayList<>();
        for (String f : carApps(c)) {
            ComponentName cn = ComponentName.unflattenFromString(f);
            if (cn != null) out.add(cn);
        }
        return out;
    }

    // the last car surface size: the phone preview takes the car's shape
    public static void setCarSize(Context c, int w, int h) {
        if (w > 0 && h > 0) p(c).edit().putInt("car_w", w).putInt("car_h", h).apply();
    }

    /** {width, height} of the last car surface, or null before the first car. */
    static int[] carSize(Context c) {
        int w = p(c).getInt("car_w", 0), h = p(c).getInt("car_h", 0);
        return w > 0 && h > 0 ? new int[]{w, h} : null;
    }

    // the install-for-the-car card was hidden for this version
    static boolean installCardHidden(Context c, long versionCode) {
        return p(c).getLong("install_card_hidden", -1) == versionCode;
    }

    static void hideInstallCard(Context c, long versionCode) {
        p(c).edit().putLong("install_card_hidden", versionCode).apply();
    }

    public static ComponentName last(Context c) {
        String f = p(c).getString(LAST, null);
        return f == null ? null : ComponentName.unflattenFromString(f);
    }

    public static void setLast(Context c, ComponentName cn) {
        p(c).edit().putString(LAST, cn.flattenToString()).apply();
    }

    /** The app was closed on the car screen: the next drive starts at the apps grid. */
    public static void clearLast(Context c) {
        p(c).edit().remove(LAST).apply();
    }

    /** AnyAuto's navigation bar on the car screen (Back, Apps, Keyboard, Close, Hide); default shown. */
    public static boolean navBar(Context c) {
        return p(c).getBoolean(NAV_BAR, true);
    }

    public static void setNavBar(Context c, boolean on) {
        p(c).edit().putBoolean(NAV_BAR, on).apply();
    }

    /**
     * The button Android Auto shows at the top right to hide or show the navigation bar (default
     * on). Off: the button is gone and the bar is always shown.
     */
    public static boolean navButton(Context c) {
        return p(c).getBoolean(NAV_BUTTON, true);
    }

    public static void setNavButton(Context c, boolean on) {
        p(c).edit().putBoolean(NAV_BUTTON, on).apply();
    }

    /** The navigation bar on the car screen's right edge instead of the left (default left). */
    public static boolean navRight(Context c) {
        return p(c).getBoolean(NAV_RIGHT, false);
    }

    public static void setNavRight(Context c, boolean right) {
        p(c).edit().putBoolean(NAV_RIGHT, right).apply();
    }

    /**
     * What the last display told about this phone ({@code IDisplayService.phoneGroup}): 1 = the car
     * display shares the phone's display group, so the phone's screen goes dark while the car shows
     * AnyAuto; 0 = it has its own, the phone is left alone; -1 = not known yet.
     */
    static int phoneGroup(Context c) {
        return p(c).getInt(PHONE_GROUP, -1);
    }

    static void setPhoneGroup(Context c, int g) {
        if (g >= 0 && g != phoneGroup(c)) p(c).edit().putInt(PHONE_GROUP, g).apply();
    }

    private static final String CAR_LOG = "car_log";
    private static final int CAR_LOG_LINES = 12;

    /** The car screen's sizes, newest last: what the car told, to size things for it. */
    static String carLog(Context c) {
        return p(c).getString(CAR_LOG, "");
    }

    static void clearCarLog(Context c) {
        p(c).edit().remove(CAR_LOG).apply();
    }

    static void addCarLog(Context c, String line) {
        String[] old = carLog(c).isEmpty() ? new String[0] : carLog(c).split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, old.length - (CAR_LOG_LINES - 1)); i < old.length; i++) sb.append(old[i]).append('\n');
        String all = sb.append(line).toString();
        p(c).edit().putString(CAR_LOG, all).apply();
        // also as a file, which adb can read: /sdcard/Android/data/<package>/files/car_log.txt
        try {
            java.io.File dir = c.getExternalFilesDir(null);
            if (dir != null) {
                try (java.io.FileWriter w = new java.io.FileWriter(new java.io.File(dir, "car_log.txt"))) {
                    w.write(all + "\n");
                }
            }
        } catch (Exception ignore) {
            // the preference has it anyway
        }
    }

    /** The Home card "The phone's screen turns off in the car" was dismissed. */
    static boolean darkNoteHidden(Context c) {
        return p(c).getBoolean(DARK_NOTE_HIDDEN, false);
    }

    static void hideDarkNote(Context c) {
        p(c).edit().putBoolean(DARK_NOTE_HIDDEN, true).apply();
    }

    /** How many drives the car screen said that the phone's dark screen is on purpose. */
    static int darkTold(Context c) {
        return p(c).getInt(DARK_TOLD, 0);
    }

    static void addDarkTold(Context c) {
        p(c).edit().putInt(DARK_TOLD, darkTold(c) + 1).apply();
    }

    /**
     * The car has a rotary knob or a touchpad: Android Auto showed it the pan button (which touch
     * screens don't get) and the user pressed it. Its action strip then has Apps too.
     */
    public static boolean carKnob(Context c) {
        return p(c).getBoolean(CAR_KNOB, false);
    }

    static void setCarKnob(Context c) {
        if (!carKnob(c)) p(c).edit().putBoolean(CAR_KNOB, true).apply();
    }

    /** Forgets the knob car and the pointer hints (tests: the headless car's {@code --ez knob false}). */
    static void forgetCarKnob(Context c) {
        p(c).edit().remove(CAR_KNOB).remove(POINTER_TOLD).apply();
    }

    /**
     * The setting "Pointer buttons": Android Auto's buttons get Pointer, which turns them into
     * arrows, Tap and Done that move and click AnyAuto's pointer. For cars with a knob that
     * Android Auto takes for a touch screen (some wireless boxes), where the pan button never shows.
     */
    public static boolean pointerButtons(Context c) {
        return p(c).getBoolean(POINTER_BUTTONS, false);
    }

    public static void setPointerButtons(Context c, boolean on) {
        p(c).edit().putBoolean(POINTER_BUTTONS, on).apply();
    }

    /** How many drives the car explained the pointer (knob and touchpad cars). */
    static int pointerTold(Context c) {
        return p(c).getInt(POINTER_TOLD, 0);
    }

    static void addPointerTold(Context c) {
        p(c).edit().putInt(POINTER_TOLD, pointerTold(c) + 1).apply();
    }

    /** Where the keyboard opens while the car shows an app: on the car screen (default) or the phone. */
    public static boolean keyboardOnCar(Context c) {
        return p(c).getBoolean(KEYBOARD_ON_CAR, true);
    }

    public static void setKeyboardOnCar(Context c, boolean onCar) {
        p(c).edit().putBoolean(KEYBOARD_ON_CAR, onCar).apply();
    }

    /** Apps that get a phone layout instead of a tablet one in the car (set per app). */
    static boolean isPhoneLayout(Context c, ComponentName cn) {
        return p(c).getStringSet(PHONE_APPS, new HashSet<>()).contains(cn.flattenToString());
    }

    static void setPhoneLayout(Context c, ComponentName cn, boolean on) {
        Set<String> s = new HashSet<>(p(c).getStringSet(PHONE_APPS, new HashSet<>()));
        if (on) s.add(cn.flattenToString());
        else s.remove(cn.flattenToString());
        p(c).edit().putStringSet(PHONE_APPS, s).apply();
    }

    /** The split view: a second app in a narrow pane beside the open one (null: no split). */
    public static ComponentName splitApp(Context c) {
        String f = p(c).getString("split_app", null);
        return f == null ? null : ComponentName.unflattenFromString(f);
    }

    public static void setSplitApp(Context c, ComponentName cn) {
        if (cn == null) p(c).edit().remove("split_app").apply();
        else p(c).edit().putString("split_app", cn.flattenToString()).apply();
    }

    /**
     * Every app renders at the phone's own density and is scaled down (sharper, and right for apps
     * that size things from the phone's density), not only the apps in the phone layout. Slower.
     */
    public static boolean sharpAll(Context c) {
        return p(c).getBoolean("sharp_all", false);
    }

    public static void setSharpAll(Context c, boolean on) {
        p(c).edit().putBoolean("sharp_all", on).apply();
    }

    /** The split view is shown (the second app is kept while it is off: full screen of one app). */
    public static boolean splitOn(Context c) {
        return p(c).getBoolean("split_on", splitApp(c) != null);
    }

    public static void setSplitOn(Context c, boolean on) {
        p(c).edit().putBoolean("split_on", on).apply();
    }

    /**
     * Where the Split button is in its cycle: 0 full screen A, 1 A | B, 2 B | A, 3 full screen B.
     * A is the app that was big when the split started.
     */
    public static int splitPhase(Context c) {
        return Math.max(0, Math.min(3, p(c).getInt("split_phase", 0)));
    }

    public static void setSplitPhase(Context c, int phase) {
        p(c).edit().putInt("split_phase", phase & 3).apply();
    }

    private static final int RECENT_MAX = 8;

    /** The apps opened in the car, most recent first (the dock). */
    public static java.util.List<ComponentName> recent(Context c) {
        java.util.List<ComponentName> out = new java.util.ArrayList<>();
        for (String f : p(c).getString("recent_apps", "").split("\n")) {
            ComponentName cn = f.isEmpty() ? null : ComponentName.unflattenFromString(f);
            if (cn != null) out.add(cn);
        }
        return out;
    }

    public static void addRecent(Context c, ComponentName cn) {
        if (cn == null) return;
        java.util.List<ComponentName> l = recent(c);
        l.remove(cn);
        l.add(0, cn);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(RECENT_MAX, l.size()); i++) {
            if (i > 0) sb.append('\n');
            sb.append(l.get(i).flattenToString());
        }
        p(c).edit().putString("recent_apps", sb.toString()).apply();
    }

    /** How big the split pane's app looks, in percent (50-200, default 60). */
    public static int paneZoom(Context c) {
        return Math.max(PANE_ZOOM_MIN, Math.min(ZOOM_MAX, p(c).getInt("pane_zoom", 60)));
    }

    public static void setPaneZoom(Context c, int percent) {
        p(c).edit().putInt("pane_zoom", Math.max(PANE_ZOOM_MIN, Math.min(ZOOM_MAX, percent))).apply();
    }

    /** The pane's share of the width in percent (20-50, default 33). */
    public static int splitShare(Context c) {
        return Math.max(20, Math.min(50, p(c).getInt("split_share", 33)));
    }

    public static void setSplitShare(Context c, int percent) {
        p(c).edit().putInt("split_share", Math.max(20, Math.min(50, percent))).apply();
    }

    /** How big the apps look in the car, in percent of the car screen's own density (80-200, default 100). */
    public static int zoom(Context c) {
        return Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, p(c).getInt(ZOOM, 100)));
    }

    public static void setZoom(Context c, int percent) {
        p(c).edit().putInt(ZOOM, Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, percent))).apply();
    }

    /** The app also uses the band Android Auto keeps for Apps and Back (default on). */
    public static boolean fullScreen(Context c) {
        return p(c).getBoolean(FULL_SCREEN, true);
    }

    public static void setFullScreen(Context c, boolean on) {
        p(c).edit().putBoolean(FULL_SCREEN, on).apply();
    }

    /** The phone stays awake with its screen on while the car shows AnyAuto (default off). */
    public static boolean keepPhoneOn(Context c) {
        return p(c).getBoolean(KEEP_PHONE_ON, false);
    }

    public static void setKeepPhoneOn(Context c, boolean on) {
        p(c).edit().putBoolean(KEEP_PHONE_ON, on).apply();
    }

    /** Check GitHub for a new version when AnyAuto is opened (default on). */
    public static boolean autoUpdate(Context c) {
        return p(c).getBoolean(AUTO_UPDATE, true);
    }

    public static void setAutoUpdate(Context c, boolean on) {
        p(c).edit().putBoolean(AUTO_UPDATE, on).apply();
    }

    static long lastUpdateCheck(Context c) {
        return p(c).getLong(UPDATE_CHECKED, 0);
    }

    static void setLastUpdateCheck(Context c, long when) {
        p(c).edit().putLong(UPDATE_CHECKED, when).apply();
    }

    /** The downloaded update's version name (Updater), or null. */
    static String updateVersion(Context c) {
        return p(c).getString(UPDATE_VERSION, null);
    }

    static void setUpdateVersion(Context c, String v) {
        p(c).edit().putString(UPDATE_VERSION, v).apply();
    }
}
