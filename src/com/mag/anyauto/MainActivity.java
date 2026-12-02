package com.mag.anyauto;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Home: status cards only when something needs doing (the car
 * has the display, Shizuku isn't ready, not installed for the car), then the apps in the car with
 * Try, and one pinned button at the bottom, Choose apps. Help and the install guidance are in
 * the overflow menu.
 */
public final class MainActivity extends Activity implements Shell.Listener {
    static final String UNKNOWNAUTO = "com.mag.unknownauto";
    static final String UNKNOWNAUTO_RELEASES = "https://github.com/GitMag/UnknownAuto/releases/latest";
    private static final int MENU_HELP = 1, MENU_INSTALL = 2, MENU_KEYBOARD = 3, MENU_FULL = 4, MENU_PHONE_ON = 5,
            MENU_AUTO_UPDATE = 6, MENU_CHECK_UPDATE = 7, MENU_NAV_SIDE = 8, MENU_POINTER = 9, MENU_NAV_BUTTON = 10, MENU_SPLIT = 11, MENU_SPLIT_WIDTH = 12, MENU_CAR_LOG = 13, MENU_SHARP = 14;

    private LinearLayout cards;
    private TextView section, sectionCount;
    private View empty;
    private final AppAdapter adapter = new AppAdapter();
    private List<Apps.App> chosen = new ArrayList<>();
    private final Runnable carChanged = this::refresh;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Shell.init(this);
        setTitle(R.string.app_name);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        header.addView(cards);

        LinearLayout sec = new LinearLayout(this);
        sec.setOrientation(LinearLayout.HORIZONTAL);
        sec.setPadding(dp(16), dp(16), dp(16), dp(4));
        section = Ui.text(this, "In the car", 14, true, Ui.accent(this));
        sec.addView(section, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        sectionCount = Ui.text(this, "", 14, false, Ui.text2(this));
        sec.addView(sectionCount);
        header.addView(sec);

        empty = emptyState();
        header.addView(empty);

        ListView list = new ListView(this);
        list.addHeaderView(header, null, false);
        list.setAdapter(adapter);
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setOnItemClickListener((parent, view, pos, id) -> {
            Apps.App a = (Apps.App) parent.getItemAtPosition(pos);
            if (a != null) tryApp(a);
        });

        Button choose = Ui.filled(this, "Choose apps");
        choose.setOnClickListener(v -> startActivity(new Intent(this, PickerActivity.class)));

        FrameLayout root = new FrameLayout(this);
        root.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48), Gravity.BOTTOM);
        root.addView(choose, bp);
        // the button sits 12 dp above the navigation bar; the list can scroll its last row clear of it
        // edge-to-edge (Android 15+): the top inset covers the status bar and the action bar
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars());
                top = i.top;
                bottom = i.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            bp.setMargins(dp(16), 0, dp(16), bottom + dp(12));
            choose.setLayoutParams(bp);
            list.setPadding(0, top, 0, bottom + dp(12 + 48 + 12));
            return insets;
        });
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Shell.addListener(this);
        Mirror.addCarListener(carChanged);
        Shell.connect();
        new Thread(() -> {
            List<Apps.App> apps = Apps.chosen(this);
            runOnUiThread(() -> {
                chosen = apps;
                refresh();
            });
        }, "anyauto-apps").start();
        refresh();
        // only here, while AnyAuto is open; skipped when turned off or checked within the hour
        Updater.check(this, false, r -> refresh());
    }

    @Override
    protected void onPause() {
        Shell.removeListener(this);
        Mirror.removeCarListener(carChanged);
        super.onPause();
    }

    @Override
    public void onShellChanged() {
        refresh();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, MENU_FULL, 0, "Full screen in the car").setCheckable(true)
                .setChecked(Prefs.fullScreen(this));
        menu.add(0, MENU_PHONE_ON, 1, "Keep the phone's screen on").setCheckable(true)
                .setChecked(Prefs.keepPhoneOn(this));
        menu.add(0, MENU_KEYBOARD, 2, "Keyboard");
        menu.add(0, MENU_NAV_SIDE, 3, "Navigation bar side");
        menu.add(0, MENU_SPLIT, 3, "Split view: second app");
        menu.add(0, MENU_SPLIT_WIDTH, 3, "Split view: width of the second app");
        menu.add(0, MENU_NAV_BUTTON, 3, "Show/hide button in the car").setCheckable(true)
                .setChecked(Prefs.navButton(this));
        menu.add(0, MENU_POINTER, 3, "Pointer buttons (knob)").setCheckable(true)
                .setChecked(Prefs.pointerButtons(this));
        menu.add(0, MENU_SHARP, 3, "Sharp rendering for every app (slower)").setCheckable(true)
                .setChecked(Prefs.sharpAll(this));
        menu.add(0, MENU_AUTO_UPDATE, 4, "Check for updates automatically").setCheckable(true)
                .setChecked(Prefs.autoUpdate(this));
        menu.add(0, MENU_CHECK_UPDATE, 5, "Check for updates now");
        menu.add(0, MENU_CAR_LOG, 6, "Car screen log");
        menu.add(0, MENU_HELP, 6, "Help");
        menu.add(0, MENU_INSTALL, 7, "Install for the car");
        return true;
    }

    /** Everything the car screen logged, as one text file handed to the share sheet. */
    private void shareLog() {
        StringBuilder sb = new StringBuilder();
        String version = "?";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignore) {
            // unknown
        }
        sb.append("Rico Auto ").append(version).append(", ").append(android.os.Build.MANUFACTURER).append(' ')
                .append(android.os.Build.MODEL).append(", Android ").append(android.os.Build.VERSION.RELEASE)
                .append("\n\n== Car screen log\n").append(Prefs.carLog(this))
                .append("\n\n== Waze\n").append(Mirror.wazeDiag(this))
                .append("\n\n== Events\n").append(EventLog.read(this));
        try {
            java.io.File dir = new java.io.File(getCacheDir(), "logs");
            dir.mkdirs();
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.ROOT).format(new java.util.Date());
            java.io.File f = new java.io.File(dir, "rico-auto-log-" + stamp + ".txt");
            try (java.io.FileWriter w = new java.io.FileWriter(f)) {
                w.write(sb.toString());
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, f.getName())
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share the car log"));
        } catch (Exception e) {
            android.widget.Toast.makeText(this, "Can't share the log: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == MENU_FULL) {
            boolean on = !item.isChecked();
            item.setChecked(on);
            Prefs.setFullScreen(this, on);
            Mirror.settingsChanged();
            return true;
        }
        if (item.getItemId() == MENU_SHARP) {
            boolean on = !item.isChecked();
            item.setChecked(on);
            Prefs.setSharpAll(this, on);
            Mirror.settingsChanged();
            return true;
        }
        if (item.getItemId() == MENU_PHONE_ON) {
            boolean on = !item.isChecked();
            item.setChecked(on);
            Prefs.setKeepPhoneOn(this, on);
            Mirror.settingsChanged();
            return true;
        }
        if (item.getItemId() == MENU_SPLIT) {
            java.util.List<Apps.App> apps = Apps.chosen(this);
            String[] names = new String[apps.size() + 1];
            names[0] = "None";
            int sel = 0;
            ComponentName cur = Prefs.splitApp(this);
            for (int i = 0; i < apps.size(); i++) {
                names[i + 1] = apps.get(i).label;
                if (apps.get(i).component.equals(cur)) sel = i + 1;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Second app, in a narrow pane beside the first")
                    .setSingleChoiceItems(names, sel, (d, which) -> {
                        Prefs.setSplitApp(this, which == 0 ? null : apps.get(which - 1).component);
                        Prefs.setSplitOn(this, which != 0);
                        Prefs.setSplitPhase(this, which == 0 ? 0 : 1);
                        Mirror.settingsChanged();
                        d.dismiss();
                    })
                    .setNegativeButton("Close", null)
                    .show();
            return true;
        }
        if (item.getItemId() == MENU_SPLIT_WIDTH) {
            int[] shares = {25, 33, 40, 50};
            String[] names = {"25 %", "33 %", "40 %", "50 %"};
            int sel = 1;
            for (int i = 0; i < shares.length; i++) if (shares[i] == Prefs.splitShare(this)) sel = i;
            new AlertDialog.Builder(this)
                    .setTitle("Width of the second app")
                    .setSingleChoiceItems(names, sel, (d, which) -> {
                        Prefs.setSplitShare(this, shares[which]);
                        Mirror.settingsChanged();
                        d.dismiss();
                    })
                    .setNegativeButton("Close", null)
                    .show();
            return true;
        }
        if (item.getItemId() == MENU_NAV_BUTTON) {
            boolean on = !item.isChecked();
            item.setChecked(on);
            Prefs.setNavButton(this, on);
            Mirror.settingsChanged();
            return true;
        }
        if (item.getItemId() == MENU_POINTER) {
            boolean on = !item.isChecked();
            item.setChecked(on);
            Prefs.setPointerButtons(this, on);
            Mirror.settingsChanged();
            if (on) {
                new AlertDialog.Builder(this)
                        .setTitle("Pointer buttons")
                        .setMessage("For cars with a knob where Android Auto shows no pan button (✥). "
                                + "Android Auto's buttons on the car screen get Pointer: press it, then use the arrows "
                                + "to move the ring and Tap to click there. Done brings the usual buttons back.")
                        .setPositiveButton("OK", null)
                        .show();
            }
            return true;
        }
        if (item.getItemId() == MENU_AUTO_UPDATE) {
            boolean on = !item.isChecked();
            item.setChecked(on);
            Prefs.setAutoUpdate(this, on);
            return true;
        }
        if (item.getItemId() == MENU_CHECK_UPDATE) {
            android.widget.Toast.makeText(this, "Checking for updates…", android.widget.Toast.LENGTH_SHORT).show();
            Updater.check(this, true, r -> {
                String m = r.error != null ? "Couldn't check for updates: " + r.error
                        : r.version != null ? "AnyAuto " + r.version + " is ready to install"
                        : "AnyAuto is up to date";
                android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_LONG).show();
                refresh();
            });
            return true;
        }
        if (item.getItemId() == MENU_KEYBOARD) {
            String[] choices = {"On the car screen", "On the phone (its screen then stays on)"};
            new AlertDialog.Builder(this)
                    .setTitle("Where the keyboard opens")
                    .setSingleChoiceItems(choices, Prefs.keyboardOnCar(this) ? 0 : 1, (d, which) -> {
                        Prefs.setKeyboardOnCar(this, which == 0);
                        Mirror.settingsChanged();
                        d.dismiss();
                    })
                    .setNegativeButton("Close", null)
                    .show();
            return true;
        }
        if (item.getItemId() == MENU_NAV_SIDE) {
            String[] choices = {"Left", "Right"};
            new AlertDialog.Builder(this)
                    .setTitle("Navigation bar on the car screen")
                    .setSingleChoiceItems(choices, Prefs.navRight(this) ? 1 : 0, (d, which) -> {
                        Prefs.setNavRight(this, which == 1);
                        Mirror.settingsChanged();
                        d.dismiss();
                    })
                    .setNegativeButton("Close", null)
                    .show();
            return true;
        }
        if (item.getItemId() == MENU_CAR_LOG) {
            String log = Prefs.carLog(this);
            if (log.isEmpty()) log = "Nothing yet: it fills in once the car has shown Rico Auto.";
            String diag = Mirror.wazeDiag(this);
            if (!diag.isEmpty()) log += "\n\n" + diag;
            String events = EventLog.read(this);
            int n = events.isEmpty() ? 0 : events.split("\n").length;
            log += "\n\nEvent log: " + n + " lines (taps, drags, apps). Share sends everything as a file.";
            new AlertDialog.Builder(this)
                    .setTitle("Car screen log")
                    .setMessage(log)
                    .setPositiveButton("Share", (d, w) -> shareLog())
                    .setNeutralButton("Clear", (d, w) -> {
                        EventLog.clear(this);
                        Prefs.clearCarLog(this);
                    })
                    .setNegativeButton("Close", null)
                    .show();
            return true;
        }
        if (item.getItemId() == MENU_HELP) {
            startActivity(new Intent(this, HelpActivity.class));
            return true;
        }
        if (item.getItemId() == MENU_INSTALL) {
            new AlertDialog.Builder(this)
                    .setTitle(installedForCar(this) ? "Installed for the car" : "Not installed for the car")
                    .setMessage(installedForCar(this)
                            ? "AnyAuto was installed in a way Android Auto accepts. After an update, install it with UnknownAuto again."
                            : INSTALL_BODY)
                    .setPositiveButton(unknownAutoLabel(this), (d, w) -> openUnknownAuto(this))
                    .setNegativeButton("Close", null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private static final String INSTALL_BODY = "Android Auto only runs apps installed from Google Play. "
            + "Reinstall AnyAuto with UnknownAuto before using it in a car. The desktop head unit works either way.";

    // ------------------------------------------------------------------ status cards

    private void refresh() {
        cards.removeAllViews();
        boolean onCar = Mirror.carShowing();
        if (onCar) {
            cards.addView(card(R.drawable.ic_car, "On the car screen",
                    Prefs.phoneGroup(this) == 0 || Prefs.keepPhoneOn(this)
                            ? "The car is using the display. Try is unavailable meanwhile."
                            : "The car is using the display. The phone stays awake with its screen off. Try is unavailable meanwhile."));
        }
        Shell.State st = Shell.state();
        // "Shizuku", or the fork the phone has instead ("Shevery")
        String shizuku = Shell.managerLabel();
        switch (st) {
            case READY:
                if (Shell.rootOnOldAndroid()) {
                    cards.addView(card(R.drawable.ic_shell, shizuku + " runs as root",
                            "On Android 13 and older, Android won't give root the car display. In " + shizuku + ", start it with Wireless debugging instead.",
                            Ui.filled(this, "Open " + shizuku), v -> openShizuku()));
                    break;
                }
                cards.addView(slim(Ui.icon(this, R.drawable.ic_check, Ui.accent(this)), null, shizuku + " is running"));
                break;
            case CONNECTING:
                ProgressBar p = new ProgressBar(this);
                p.setIndeterminate(true);
                cards.addView(slim(null, p, "Connecting to " + shizuku + "…"));
                break;
            case NO_SHIZUKU:
                cards.addView(card(R.drawable.ic_shell, "Shizuku isn't installed",
                        "AnyAuto needs Shizuku or a Shizuku fork. It gives the app the rights adb has, without root.",
                        Ui.filled(this, "Get Shizuku"), v -> openStore()));
                break;
            case NOT_RUNNING:
                cards.addView(card(R.drawable.ic_shell, shizuku + " isn't running",
                        "Start it in " + shizuku + ": Wireless debugging, then Start. It stops at every reboot.",
                        Ui.filled(this, "Open " + shizuku), v -> openShizuku()));
                break;
            case OLD_SHIZUKU:
                cards.addView(card(R.drawable.ic_shell, "Shizuku is too old",
                        "Update Shizuku to version 11 or newer.",
                        Ui.filled(this, "Update Shizuku"), v -> openStore()));
                break;
            case NO_PERMISSION:
                cards.addView(card(R.drawable.ic_shell, "Allow AnyAuto in " + shizuku,
                        shizuku + " asks once. Choose Allow all the time.",
                        Ui.filled(this, "Allow"), v -> Shell.requestPermission()));
                break;
        }
        String update = Updater.readyVersion(this);
        if (update != null) {
            boolean ua = isUnknownAutoInstalled(this);
            View c = card(R.drawable.ic_check, "AnyAuto " + update + " is ready",
                    ua ? "Tap Update, then Install in UnknownAuto. UnknownAuto keeps AnyAuto installed the way Android Auto accepts."
                            : "Updates install with UnknownAuto, so Android Auto keeps accepting AnyAuto. Get UnknownAuto first.",
                    Ui.filled(this, ua ? "Update" : "Get UnknownAuto"),
                    v -> {
                        if (ua) Updater.install(this);
                        else openUnknownAuto(this);
                    });
            Button news = Ui.textButton(this, "What's new");
            news.setOnClickListener(v -> Updater.openReleasePage(this));
            ((LinearLayout) c.findViewWithTag("buttons")).addView(news, 0);
            cards.addView(c);
        }
        long version = versionCode();
        if (!installedForCar(this) && !Prefs.installCardHidden(this, version)) {
            View c = card(R.drawable.ic_car, "Not installed for the car", INSTALL_BODY,
                    Ui.filled(this, unknownAutoLabel(this)), v -> openUnknownAuto(this));
            Button hide = Ui.textButton(this, "Hide");
            hide.setOnClickListener(v -> {
                Prefs.hideInstallCard(this, version);
                refresh();
            });
            LinearLayout buttons = c.findViewWithTag("buttons");
            buttons.addView(hide, 0);
            cards.addView(c);
        }

        // before the first drives: a black phone is on purpose, not a crash
        int group = Prefs.phoneGroup(this);
        if (!onCar && group != 0 && !Prefs.keepPhoneOn(this) && !Prefs.darkNoteHidden(this)) {
            View c = card(R.drawable.ic_phone_sleep,
                    group == 1 ? "The phone's screen goes dark in the car" : "The phone's screen may go dark in the car",
                    (group == 1 ? "On this phone, the car screen only runs while the phone is awake. So while"
                            : "On some phones, the car screen only runs while the phone is awake. On those, while")
                            + " the car shows AnyAuto, the phone stays awake with its screen off. That's on purpose, "
                            + "not a crash: the screen comes back when you leave AnyAuto in the car. "
                            + "To keep it on, turn on ⋮ → Keep the phone's screen on.",
                    Ui.textButton(this, "Got it"), v -> {
                        Prefs.hideDarkNote(this);
                        refresh();
                    });
            cards.addView(c);
        }

        boolean none = chosen.isEmpty();
        section.setVisibility(none ? View.GONE : View.VISIBLE);
        sectionCount.setVisibility(none ? View.GONE : View.VISIBLE);
        sectionCount.setText(chosen.size() == 1 ? "1 app" : chosen.size() + " apps");
        empty.setVisibility(none ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private View card(int icon, String title, String body) {
        return card(icon, title, body, null, null);
    }

    /** A card: icon + title, body, buttons right-aligned (the fixing one filled). */
    private View card(int icon, String title, String body, Button button, View.OnClickListener action) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(button != null ? 8 : 16));
        c.setBackground(Ui.round(Ui.card(this), dp(16)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(16), dp(12), dp(16), 0);
        c.setLayoutParams(lp);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(Ui.icon(this, icon, Ui.text(this)));
        top.addView(iv, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView t = Ui.text(this, title, 16, true, Ui.text(this));
        t.setPadding(dp(12), 0, 0, 0);
        top.addView(t);
        c.addView(top);
        TextView bt = Ui.text(this, body, 14, false, Ui.text2(this));
        bt.setPadding(0, dp(8), 0, 0);
        c.addView(bt);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setTag("buttons");
        buttons.setGravity(Gravity.END);
        if (button != null) {
            button.setOnClickListener(action);
            buttons.addView(button);
            buttons.setPadding(0, dp(8), 0, 0);
            c.addView(buttons);
        }
        return c;
    }

    /** A slim status row without a card: ready, connecting. */
    private View slim(android.graphics.drawable.Drawable icon, View leading, String text) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(8), dp(16), 0);
        r.setMinimumHeight(dp(40));
        if (leading != null) {
            r.addView(leading, new LinearLayout.LayoutParams(dp(20), dp(20)));
        } else {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            r.addView(iv, new LinearLayout.LayoutParams(dp(20), dp(20)));
        }
        TextView t = Ui.text(this, text, 14, false, Ui.text2(this));
        t.setPadding(dp(12), 0, 0, 0);
        r.addView(t);
        return r;
    }

    private View emptyState() {
        LinearLayout e = new LinearLayout(this);
        e.setOrientation(LinearLayout.VERTICAL);
        e.setGravity(Gravity.CENTER_HORIZONTAL);
        e.setPadding(dp(32), dp(72), dp(32), dp(24));
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(Ui.icon(this, R.drawable.ic_car, Ui.text2(this)));
        e.addView(iv, new LinearLayout.LayoutParams(dp(64), dp(64)));
        TextView t = Ui.text(this, "No apps in the car yet", 18, true, Ui.text(this));
        t.setPadding(0, dp(16), 0, dp(8));
        t.setGravity(Gravity.CENTER);
        e.addView(t);
        TextView b = Ui.text(this, "Choose the phone apps to show on the car screen.", 14, false, Ui.text2(this));
        b.setGravity(Gravity.CENTER);
        e.addView(b);
        return e;
    }

    // ------------------------------------------------------------------ actions

    private void tryApp(Apps.App a) {
        if (Mirror.carShowing()) return;
        startActivity(new Intent(this, PreviewActivity.class).putExtra(PreviewActivity.EXTRA_APP, a.component));
    }

    private void openStore() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + Shell.SHIZUKU_PACKAGE)));
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")));
        }
    }

    private void openShizuku() {
        String pkg = Shell.manager();
        Intent i = pkg == null ? null : getPackageManager().getLaunchIntentForPackage(pkg);
        if (i != null) startActivity(i);
        else openStore();
    }

    static boolean isUnknownAutoInstalled(Context c) {
        return c.getPackageManager().getLaunchIntentForPackage(UNKNOWNAUTO) != null;
    }

    static String unknownAutoLabel(Context c) {
        return c.getPackageManager().getLaunchIntentForPackage(UNKNOWNAUTO) != null ? "Open UnknownAuto" : "Get UnknownAuto";
    }

    static void openUnknownAuto(Context c) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(UNKNOWNAUTO);
        if (i == null) i = new Intent(Intent.ACTION_VIEW, Uri.parse(UNKNOWNAUTO_RELEASES));
        c.startActivity(i);
    }

    /** Installed as if from Google Play (UnknownAuto): the only install Android Auto runs in a car. */
    static boolean installedForCar(Context c) {
        try {
            PackageManager pm = c.getPackageManager();
            String installer = Build.VERSION.SDK_INT >= 30
                    ? pm.getInstallSourceInfo(c.getPackageName()).getInstallingPackageName()
                    : pm.getInstallerPackageName(c.getPackageName());
            return "com.android.vending".equals(installer);
        } catch (Exception e) {
            return false;
        }
    }

    private long versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ chosen apps

    private final class AppAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return chosen.size();
        }

        @Override
        public Apps.App getItem(int i) {
            return chosen.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public boolean isEnabled(int i) {
            return !Mirror.carShowing();
        }

        @Override
        public View getView(int i, View v, ViewGroup parent) {
            Row r;
            if (v == null) {
                r = new Row();
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(16), dp(8), dp(8), dp(8));
                r.icon = new ImageView(MainActivity.this);
                row.addView(r.icon, new LinearLayout.LayoutParams(dp(40), dp(40)));
                r.label = Ui.text(MainActivity.this, "", 16, false, Ui.text(MainActivity.this));
                r.label.setPadding(dp(16), 0, dp(8), 0);
                row.addView(r.label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                // the whole row is the target; the button only names it
                r.tryIt = Ui.textButton(MainActivity.this, "Try");
                r.tryIt.setClickable(false);
                r.tryIt.setFocusable(false);
                row.addView(r.tryIt);
                row.setTag(r);
                v = row;
            } else {
                r = (Row) v.getTag();
            }
            Apps.App a = chosen.get(i);
            r.icon.setImageDrawable(a.icon(getPackageManager()));
            r.label.setText(a.label);
            r.tryIt.setAlpha(Mirror.carShowing() ? 0.38f : 1f);
            return v;
        }
    }

    private static final class Row {
        ImageView icon;
        TextView label;
        Button tryIt;
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }
}
