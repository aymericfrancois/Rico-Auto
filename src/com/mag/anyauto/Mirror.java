package com.mag.anyauto;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One screen that shows the virtual display: the car's surface (car/MirrorScreen) or the phone
 * preview. Keeps what should be shown (screen surface, its usable area, the app) and pushes it to
 * {@link DisplayService} whenever it changes or the service (re)connects. All service calls run on
 * one worker thread, in order; input goes through {@link Touch} on the same thread.
 *
 * <p>The display draws into a {@link Compositor}, which puts it into the <b>content rect</b>: the
 * part of the screen surface the user can see. That is the car's stable area (not covered by the
 * action strip, and the dashboard card's slice when AnyAuto is in the map card), else its visible
 * area, else the whole surface. The display is sized to the content rect, and car coordinates
 * are moved into it before they reach {@link Touch}.
 *
 * <p>On the car, AnyAuto's <b>navigation bar</b> (Back, Apps, Keyboard, Close, Hide) takes a band
 * at the left (or, by the setting, the right) of the full-width view, beside the app; taps in it
 * are AnyAuto's, not the app's.
 *
 * <p>Cars without a touch screen (a rotary knob, a touchpad) get the <b>pointer</b>. Their only way
 * into the surface is Android Auto's pan mode: the pan button (which touch screens don't show)
 * turns it on, a nudge of the knob then arrives as a scroll of a fixed distance (75 px on the
 * desktop head unit) and a touchpad as finger distances; turning the knob sends nothing, and a
 * press of the knob just ends pan mode (the car's Back does not). So in pan mode the pointer
 * moves, pushing on against an edge scrolls the app (mouse-wheel events), and the end of pan mode
 * is a tap at the pointer, on the app or on the navigation bar. On the bar the pointer goes from
 * button to button. Pressing the pan button again brings the pointer back where it was.
 *
 * <p>Some cars with a knob reach Android Auto as a touch screen (wireless boxes that put Android
 * Auto on the car's own screen), so the pan button never shows and the knob only reaches Android
 * Auto's buttons. With the setting "Pointer buttons" those get Pointer, which swaps them for
 * arrows, Tap and Done ({@link #pointerButtons(boolean)}): a press of an arrow is a nudge, Tap
 * taps at the pointer, and the pointer stays until Done.
 *
 * <p>Android Auto doesn't end pan mode when the user goes idle (10 s): it only hides its own
 * buttons, nudges then move the knob's focus instead, and the next press of the pan button ends
 * the pan mode that is still on. So after {@value #PAN_IDLE_MS} ms without the knob the pointer
 * hides, and that press doesn't tap.
 *
 * <p>The display outlives the screen surface: without one (another app in front, the apps grid)
 * it is paused, and the app is still there when the surface comes back. {@link #release()}
 * closes the display; its tasks move back to the phone screen.
 */
public final class Mirror implements Touch.Sink, Shell.Listener {
    private static final String TAG = "AnyAuto";
    // the car sends the visible and the stable area one after the other: resize once
    private static final long CONTENT_SETTLE_MS = 150;
    // while the car shows AnyAuto: how often to ask whether the phone refused to stay dark
    private static final long FIGHT_CHECK_MS = 10_000;

    public interface Listener {
        /** Main thread: {@link #problem()} or the navigation bar setting may have changed. */
        void onMirrorChanged();
    }

    /** What the car screen does for the navigation bar (main thread). */
    public interface Nav {
        /** The Apps button: show the apps grid. */
        void apps();

        /** A short message for the driver (a toast). */
        void message(String text, boolean longer);
    }

    // drives on which the car says that the phone's dark screen is on purpose
    private static final int DARK_TELL_TIMES = 3;

    // the pointer (knob and touchpad cars), sizes in dp: a nudge moves it one step, quick nudges
    // the same way up to POINTER_MAX_SPEED steps; at most a 48 dp touch target apart, so any
    // button can be reached
    private static final float POINTER_STEP_DP = 32;
    private static final int POINTER_MAX_SPEED = 4;
    private static final long POINTER_ACCEL_MS = 600;
    // a knob's nudge: along one axis, at least this far (touchpad finger distances are not)
    private static final float NUDGE_MIN_DP = 30;
    // a touchpad finger pushing this far past an edge scrolls once
    private static final float EDGE_PUSH_DP = 48;
    // an edge push scrolls this share of the app's height (or width)
    private static final float SCROLL_SHARE = 0.45f;
    // a press ends pan mode; wait this long before the tap, so leaving the screen cancels it
    private static final long PAN_CLICK_MS = 150;
    private static final long POINTER_HIDE_MS = 2000;
    // Android Auto's own idle time: after it, the end of pan mode is not a click
    private static final long PAN_IDLE_MS = 10_000;
    // the pointer keeps this far inside the screen, so its dot stays visible
    private static final float POINTER_INSET_DP = 4;
    // drives on which the car explains the pointer
    private static final int POINTER_TELL_TIMES = 3;
    /** Directions of a nudge, for {@link #pointerStep}. */
    public static final int UP = 0, DOWN = 1, LEFT = 2, RIGHT = 3;

    /** What keeps the app off the screen: a short title and one sentence with the fix. */
    public static final class Problem {
        public final String title, text;

        Problem(String title, String text) {
            this.title = title;
            this.text = text;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Problem && ((Problem) o).title.equals(title)
                    && Objects.equals(((Problem) o).text, text);
        }

        @Override
        public int hashCode() {
            return title.hashCode();
        }
    }

    private final HandlerThread thread = new HandlerThread("anyauto-io");
    private final Handler io;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    // the car: its surfaces are ours to release (a SurfaceView's are not), and the phone is kept
    // awake with its screen dark while AnyAuto is in use on the car screen (PhonePower)
    private final boolean car;
    private final Touch touch;
    private final Compositor compositor;
    private final Context context;

    // worker thread state
    private Surface screen;           // the car's (or the preview's) surface, or null
    private int screenW, screenH, dpi;
    private final Rect stable = new Rect(), visible = new Rect();
    private Rect forced;              // the preview's simulated dashboard card
    private final Rect content = new Rect();
    // the split view: a second app in a pane at the right of the first (empty: no split)
    private final Rect content2 = new Rect();
    private final Touch touch2;
    private ComponentName app2;
    private volatile ComponentName launched2;
    private int displayId2 = -1;
    private int pushed2W, pushed2H, pushed2Dpi;
    private boolean pushed2On;
    // the apps grid chooses an app for: 0 the selected pane, 1 the big one, 2 the narrow one
    private volatile int pickTarget;
    private long lastBack;
    private int backCount, backPane;
    // Back pressed this many times, each within BACK_SPAM_MS of the last: the apps grid for that pane
    private static final long BACK_SPAM_MS = 1500;
    private static final int BACK_SPAM_COUNT = 3;
    // the selected pane's blue outline shows this long
    private static final long HIGHLIGHT_MS = 2500;
    // the bar's dock (its Apps button): Back, Options, the recent apps, All apps instead of the options
    private boolean navDock;
    private ComponentName[] navDockApps = new ComponentName[0];
    private String navDockKey = "";
    private final Runnable unflash = this::unflash;
    private volatile boolean pane2Active;      // the last tap was in the pane: scrolls and Back go there
    private final Rect navBar = new Rect(); // the car's navigation bar, or empty
    private int navSkip;                    // px at its top without buttons (under Android Auto's button)
    private boolean navRight;
    private volatile Nav nav;
    private boolean darkTold;         // this drive was told that the phone's screen is dark on purpose
    private boolean panning;          // Android Auto's pan mode: knob and touchpad move the pointer
    private boolean stepping;         // pointer buttons: Android Auto's arrows move the pointer
    private volatile boolean buttonsOn; // the same, for the car screen's template (main thread)
    private boolean panTouched;       // a touch-screen tap came during this pan mode: no click at its end
    private boolean panIdle;          // no knob for PAN_IDLE_MS: Android Auto went idle, no click at the end
    private boolean knobFound;        // pan mode showed this drive that the car has a knob or touchpad
    private boolean pointerTold;      // this drive explained the pointer
    private float px = -1, py = -1;   // the pointer in screen-surface pixels (-1: not placed yet)
    private boolean pointerShown;
    private int lastDir = -1, streak;
    private long lastNudge;
    private float pushX, pushY;       // a touchpad finger's distance past the edge
    private boolean hold;             // the car shows AnyAuto's apps grid
    private ComponentName app;        // what should be on the display
    private IDisplayService pushedTo; // the service the state below belongs to
    private boolean pushedOn;
    private static final int SPLIT_GAP_PX = 4; // black line between the two apps
    private static final float PORTRAIT_ASPECT = 0.5f; // the portrait box: width / height
    private static final double RENDER_MAX_PIXELS = 4_000_000;
    private static final int AA_BUTTON_DP = 64;       // the band under Android Auto's show/hide button
    private static final int PANE_DP = 360;           // the second pane's width in dp at zoom 100 %
    private static final int PANE_PHONE_MAX_DP = 560;  // the pane's phone layout: at most this wide
    private static final int PORTRAIT_DP = 392;        // its width in dp: an ordinary phone
    private int pushedW, pushedH, pushedDpi;
    private float renderScale = 1f;
    private float pane2Scale = 1f;
    private boolean pushedKeep;
    private Boolean pushedKeyboard;   // keyboard on the display (true) or on the phone (false)
    private Boolean pushedPhoneOn;    // "Keep the phone's screen on"
    private int displayId = -1;
    private volatile ComponentName launched;
    private volatile Problem problem;
    private final Runnable applyContent = this::applyContent;
    // a car Mirror has the display right now; the phone preview stays out of its way
    private static volatile Mirror carShowing;
    private static final CopyOnWriteArrayList<Runnable> carListeners = new CopyOnWriteArrayList<>();

    public Mirror(Context context, Listener listener, boolean car) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.car = car;
        compositor = new Compositor(this.context);
        thread.start();
        io = new Handler(thread.getLooper());
        EventLog.init(this.context);
        touch = new Touch(io, this, "app");
        touch2 = new Touch(io, this::inject2, "pane");
        Shell.addListener(this);
    }

    /** A new or changed screen surface (size or dpi), from the main thread. */
    public void surface(Surface s, int w, int h, int d) {
        io.post(() -> {
            if (screen != s) {
                compositor.detach();
                drop(screen);
            }
            screen = s;
            screenW = w;
            screenH = h;
            dpi = d;
            compositor.attach(s, w, h);
            io.removeCallbacks(applyContent);
            applyContent();
            // back from the apps grid with the pointer buttons still on: the ring comes back too
            if (stepping) showPointer(true);
        });
    }

    /** The car's visible area (not covered right now) changed. */
    public void visibleArea(Rect r) {
        Rect c = new Rect(r);
        io.post(() -> {
            visible.set(c);
            contentChanged();
        });
    }

    /** The car's stable area (never covered) changed. */
    public void stableArea(Rect r) {
        Rect c = new Rect(r);
        io.post(() -> {
            stable.set(c);
            contentChanged();
        });
    }

    /** The preview's simulated dashboard card (null: the whole surface). */
    void forceContent(Rect r) {
        Rect c = r == null ? null : new Rect(r);
        io.post(() -> {
            forced = c;
            contentChanged();
        });
    }

    /**
     * The surface is going away. Blocks (up to a second) until the display and the compositor
     * have let go of it, because the host may destroy it as soon as this returns.
     */
    public void surfaceGone() {
        touch.cancel();
        CountDownLatch done = new CountDownLatch(1);
        io.post(() -> {
            compositor.detach();
            drop(screen);
            screen = null;
            // the template is gone, and pan mode with it: no tap at the pointer
            panning = false;
            io.removeCallbacks(pointerClick);
            io.removeCallbacks(panIdleNow);
            showPointer(false);
            sync();
            done.countDown();
        });
        try {
            done.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The car shows AnyAuto's apps grid: AnyAuto is still in use, keep the phone dark. */
    public void hold(boolean on) {
        io.post(() -> {
            hold = on;
            sync();
        });
    }

    /**
     * Shows this app (starting it, or moving its task to the display). In the split view it goes
     * into the pane the apps grid was opened for, else the selected one (blue outline).
     */
    public void open(ComponentName c) {
        // read now: the grid's onStop (cancelPick) runs before the worker gets to this
        int target = pickTarget;
        pickTarget = 0;
        io.post(() -> openIn(c, target));
    }

    /** What the apps grid is choosing for: 0 the selected pane, 1 the big one, 2 the narrow one. */
    public int pickingFor() {
        return pickTarget;
    }

    public void cancelPick() {
        pickTarget = 0;
    }

    /** Worker thread: puts the app into pane 1 (the big one, display 1) or 2 (the narrow one). */
    private void openIn(ComponentName c, int target) {
        EventLog.add("open " + c.flattenToShortString() + " into " + (target == 0 ? "selected" : target == 1 ? "big" : "narrow") + " pane");
        boolean split = Prefs.splitOn(context) && Prefs.splitApp(context) != null;
        if (target == 0) target = split && pane2Active ? 2 : 1;
        ComponentName other = Prefs.splitApp(context);
        Prefs.addRecent(context, c);
        if (target == 2) {
            if (c.equals(other) && Prefs.splitOn(context)) {
                pane2Active = true;
                if (launched2 == null) relayout(); // it quit: start it again
                flash();
                return; // already there
            }
            if (c.equals(app)) {
                if (other == null) {
                    say("Choose another app for the second pane", false);
                    return;
                }
                setApp(other); // the big app chosen for the pane: the two swap
            }
            Prefs.setSplitApp(context, c);
            if (!Prefs.splitOn(context)) {
                Prefs.setSplitOn(context, true);
                Prefs.setSplitPhase(context, 1);
            }
            pane2Active = true;
        } else {
            if (c.equals(app)) {
                if (launched == null) relayout();
                flash();
                return;
            }
            if (c.equals(other)) {
                // the other app chosen for the big pane: the two swap
                Prefs.setSplitApp(context, app);
                if (app == null) Prefs.setSplitOn(context, false);
                int ph = Prefs.splitPhase(context);
                Prefs.setSplitPhase(context, Prefs.splitOn(context) ? (ph == 1 ? 2 : 1) : (ph == 0 ? 3 : 0));
            }
            setApp(c);
            pane2Active = false;
        }
        relayout(); // a hidden navigation bar goes once an app is open
        flash();
        main.post(listener::onMirrorChanged);
    }

    /** The big pane's app (display 1), remembered for the next drive. */
    private void setApp(ComponentName c) {
        app = c;
        launched = null;
        if (c != null) Prefs.setLast(context, c);
        else Prefs.clearLast(context);
    }

    /** The selected pane's blue outline, for a moment (worker thread). Split view only. */
    private void flash() {
        io.removeCallbacks(unflash);
        if (content2.isEmpty()) {
            compositor.highlight(new Rect());
            return;
        }
        compositor.highlight(pane2Active ? content2 : content);
        io.postDelayed(unflash, HIGHLIGHT_MS);
    }

    private void unflash() {
        compositor.highlight(new Rect());
    }

    /** The apps grid, choosing an app for this pane (worker thread). */
    private void pickFor(int pane, String why) {
        pickTarget = pane;
        if (why != null) say(why, false);
        main.post(() -> {
            Nav n = nav;
            if (n != null) n.apps();
        });
    }

    /** The car screen's handler for the navigation bar's Apps button and messages. */
    public void setNav(Nav n) {
        nav = n;
    }

    /** Android Auto's own button: shows or hides the navigation bar. */
    public void toggleNav() {
        Prefs.setNavBar(context, !Prefs.navBar(context));
        io.post(this::applyContent);
        main.post(listener::onMirrorChanged);
    }

    // ---- input in screen-surface coordinates (the car's or the preview's)

    public void click(float x, float y) {
        io.post(() -> {
            // a touch screen as well (some cars have both): its taps aren't the end of pan mode
            if (panning) panTouched = true;
            tap(x, y);
        });
    }

    /** A tap at a point of the screen surface: the navigation bar's, or the app's (worker thread). */
    private void tap(float x, float y) {
        EventLog.add("tap " + Math.round(x) + "," + Math.round(y) + " -> "
                + (navBar.contains((int) x, (int) y) ? "bar button " + Compositor.navButton(navBar, navSkip, dpi, y)
                : content2.contains((int) x, (int) y) ? "pane" : content.contains((int) x, (int) y) ? "app" : "nothing"));
        if (navBar.contains((int) x, (int) y)) navTap(Compositor.navButton(navBar, navSkip, dpi, y));
        else if (content2.contains((int) x, (int) y)) {
            select(true);
            touch2.click(x - content2.left, y - content2.top);
        } else if (content.contains((int) x, (int) y)) {
            select(false);
            touch.click(x - content.left, y - content.top);
        }
    }

    /** A tap in a pane selects it: Back, Close, the zoom and the apps grid act on it then. */
    private void select(boolean pane2) {
        if (pane2Active == pane2) return;
        pane2Active = pane2;
        flash();
    }

    /**
     * The bar's dock (worker thread): the recent apps that aren't on the screen, as the bar's
     * buttons between Options and All apps. Rendered again only when the list changes.
     */
    private void refreshDock() {
        if (!navDock) {
            if (!navDockKey.isEmpty()) {
                navDockKey = "";
                navDockApps = new ComponentName[0];
                compositor.navDock(null, null);
            }
            return;
        }
        ComponentName other = content2.isEmpty() ? null : app2;
        java.util.List<ComponentName> list = new java.util.ArrayList<>();
        java.util.Set<String> chosen = Prefs.carApps(context);
        int max = Compositor.navCount() - Compositor.DOCK_FIRST_APP - 1;
        for (ComponentName c : Prefs.recent(context)) {
            if (list.size() >= max) break;
            if (c.equals(app) || c.equals(other) || !chosen.contains(c.flattenToString())) continue;
            list.add(c);
        }
        String key = "dock " + list;
        if (key.equals(navDockKey)) return;
        navDockKey = key;
        int n = list.size();
        android.graphics.Bitmap[] icons = new android.graphics.Bitmap[n];
        String[] labels = new String[n];
        PackageManager pm = context.getPackageManager();
        int px = Math.max(16, Math.round(40 * dpi / 160f));
        for (int i = 0; i < n; i++) {
            ComponentName c = list.get(i);
            labels[i] = label(c);
            try {
                icons[i] = Apps.bitmap(pm.getActivityIcon(c), px);
            } catch (PackageManager.NameNotFoundException e) {
                icons[i] = null;
            }
        }
        navDockApps = list.toArray(new ComponentName[0]);
        compositor.navDock(icons, labels);
    }

    /** A button of the bar's dock (worker thread): Back, Options, an app, All apps. */
    private void dockTap(int button) {
        if (button == Compositor.DOCK_BACK) {
            flash();
            backNow();
        } else if (button == Compositor.DOCK_OPTIONS) {
            navDock = false;
            refreshDock();
        } else if (button == Compositor.navCount() - 1) {
            pickFor(0, null); // the apps grid, for the selected pane
        } else {
            int k = button - Compositor.DOCK_FIRST_APP;
            if (k >= 0 && k < navDockApps.length) openIn(navDockApps[k], 0);
        }
    }

    /**
     * Android Auto's pan mode came on or went off (main thread). Only cars without a touch screen
     * show the pan button, so this is the knob's or touchpad's way in: on, the pointer shows; off,
     * which is how a press of the knob arrives, it taps where the pointer is.
     */
    public void panMode(boolean on) {
        io.post(() -> {
            EventLog.add("pan mode " + on);
            if (on == panning) return;
            panning = on;
            io.removeCallbacks(hidePointer);
            io.removeCallbacks(pointerClick);
            io.removeCallbacks(panIdleNow);
            if (on) {
                panTouched = false;
                panActive();
                pushX = pushY = 0;
                lastDir = -1;
                if (!Prefs.carKnob(context)) {
                    Prefs.setCarKnob(context);
                    knobFound = true;
                }
                showPointer(true);
                tellPointer("Move the ring, then press to click there. Push past an edge to scroll.");
            } else {
                if (!panTouched && !panIdle) io.postDelayed(pointerClick, PAN_CLICK_MS);
                else Log.d(TAG, "pan mode ended without a click (" + (panIdle ? "idle" : "touch") + ")");
                io.postDelayed(hidePointer, POINTER_HIDE_MS);
                // the action strip gets Apps; refreshed only now, so pan mode isn't disturbed
                if (knobFound) {
                    knobFound = false;
                    main.post(listener::onMirrorChanged);
                }
            }
        });
    }

    /**
     * The pointer buttons came on (Android Auto's Pointer) or went off (Done), from the main
     * thread. On, the pointer shows where it was (in the middle the first time) and stays.
     */
    public void pointerButtons(boolean on) {
        buttonsOn = on;
        io.post(() -> {
            if (on == stepping) return;
            stepping = on;
            io.removeCallbacks(hidePointer);
            if (on) {
                lastDir = -1;
                wake();
                showPointer(true);
                tellPointer("Use the arrows to move the ring, then Tap. An arrow at the edge scrolls.");
            } else if (!panning) {
                showPointer(false);
            }
        });
    }

    /** True while the pointer buttons are on (any thread). */
    public boolean pointerButtons() {
        return buttonsOn;
    }

    /** An arrow of the pointer buttons: a knob's nudge that way ({@link #UP} and so on). */
    public void pointerStep(int dir) {
        io.post(() -> {
            if (!stepping || screen == null) return;
            wake();
            float d = 2 * NUDGE_MIN_DP * dpi / 160f;
            movePointer(dir == RIGHT ? d : dir == LEFT ? -d : 0, dir == DOWN ? d : dir == UP ? -d : 0);
        });
    }

    /** Tap of the pointer buttons: a tap where the pointer is. */
    public void pointerTap() {
        io.post(() -> {
            if (stepping) pointerClick();
        });
    }

    /**
     * A press of one of Android Auto's buttons, like a finger on the app: wakes the phone again if
     * it went to sleep (worker thread). A knob car has no other way to do it.
     */
    private void wake() {
        if (car && pushedKeep) call(s -> s.keepRunning(true));
    }

    private final Runnable pointerClick = this::pointerClick;
    private final Runnable hidePointer = this::hidePointer;
    private final Runnable panIdleNow = this::panIdleNow;

    /** The knob was used in pan mode: the pointer is live (again) for PAN_IDLE_MS. */
    private void panActive() {
        io.removeCallbacks(panIdleNow);
        io.postDelayed(panIdleNow, PAN_IDLE_MS);
        if (panIdle) {
            panIdle = false;
            showPointer(true);
        }
    }

    /** Android Auto went idle: its pan mode is dead until the pan button is pressed again. */
    private void panIdleNow() {
        if (!panning) return;
        panIdle = true;
        if (!stepping) showPointer(false);
    }

    /** The end of pan mode: a tap where the pointer is, unless the screen went away meanwhile. */
    private void pointerClick() {
        if (screen == null || px < 0) return;
        Log.d(TAG, "pointer click " + Math.round(px) + "," + Math.round(py));
        compositor.cursorPressed();
        tap(px, py);
    }

    private void hidePointer() {
        if (!panning && !stepping) showPointer(false);
    }

    /** Shows or hides the pointer, placing it first: in the middle the first time, else where it was. */
    private void showPointer(boolean on) {
        pointerShown = on;
        if (on) placePointer();
        if (px >= 0) compositor.cursor(px, py, on);
    }

    /** The pointer goes over the app and the navigation bar, a little inside the screen's edges. */
    private Rect pointerArea() {
        Rect r = new Rect(content);
        if (!navBar.isEmpty()) r.union(navBar);
        if (!content2.isEmpty()) r.union(content2);
        int in = Math.round(POINTER_INSET_DP * dpi / 160f);
        if (r.width() > 4 * in && r.height() > 4 * in) {
            r.inset(r.left <= 0 ? in : 0, r.top <= 0 ? in : 0);
            if (r.right >= screenW) r.right -= in;
            if (r.bottom >= screenH) r.bottom -= in;
        }
        return r;
    }

    private void placePointer() {
        Rect a = pointerArea();
        if (a.isEmpty()) return;
        if (px < 0) {
            px = content.exactCenterX();
            py = content.exactCenterY();
        }
        px = clamp(px, a.left, a.right - 1);
        py = clamp(py, a.top, a.bottom - 1);
    }

    /**
     * Pan mode's scroll (worker thread). The distances point the way the knob was pushed (the
     * opposite of a finger drag's). A knob's nudge moves the pointer by a step; quick nudges the
     * same way take bigger steps. A touchpad's finger distances move it as they are. Pushing on
     * against an edge scrolls the app instead.
     */
    private void movePointer(float dx, float dy) {
        Rect a = pointerArea();
        if (a.isEmpty()) return;
        if (panning) panActive();
        placePointer();
        float s = dpi / 160f;
        boolean nudge = (dx == 0) != (dy == 0) && Math.max(Math.abs(dx), Math.abs(dy)) >= NUDGE_MIN_DP * s;
        if (nudge) {
            int dir = dx > 0 ? RIGHT : dx < 0 ? LEFT : dy > 0 ? DOWN : UP;
            long now = SystemClock.uptimeMillis();
            streak = dir == lastDir && now - lastNudge < POINTER_ACCEL_MS ? Math.min(streak + 1, POINTER_MAX_SPEED - 1) : 0;
            lastDir = dir;
            lastNudge = now;
            if (!navBar.isEmpty() && navNudge(dir, POINTER_STEP_DP * s * (1 + streak), a)) {
                compositor.cursor(px, py, true);
                return;
            }
            boolean atEdge = dir == RIGHT ? px >= a.right - 1 : dir == LEFT ? px <= a.left
                    : dir == DOWN ? py >= a.bottom - 1 : py <= a.top;
            if (atEdge) {
                edgeScroll(dir);
                return;
            }
            float step = POINTER_STEP_DP * s * (1 + streak);
            px = clamp(px + Math.signum(dx) * step, a.left, a.right - 1);
            py = clamp(py + Math.signum(dy) * step, a.top, a.bottom - 1);
        } else {
            float nx = px + dx, ny = py + dy;
            px = clamp(nx, a.left, a.right - 1);
            py = clamp(ny, a.top, a.bottom - 1);
            pushX = nx != px ? pushX + nx - px : 0;
            pushY = ny != py ? pushY + ny - py : 0;
            float limit = EDGE_PUSH_DP * s;
            if (Math.abs(pushY) >= limit) {
                edgeScroll(pushY > 0 ? DOWN : UP);
                pushY = 0;
            }
            if (Math.abs(pushX) >= limit) {
                edgeScroll(pushX > 0 ? RIGHT : LEFT);
                pushX = 0;
            }
        }
        compositor.cursor(px, py, true);
    }

    /**
     * A knob's nudge where the navigation bar is (worker thread): on the bar the pointer sits on a
     * button, up and down go to the next one, towards the app leaves the bar (towards the screen's
     * edge does nothing); a nudge that would end on the bar lands on the button at that height.
     * False when the bar has nothing to do with this nudge.
     */
    private boolean navNudge(int dir, float step, Rect a) {
        int n = Compositor.navCount();
        boolean onBar = navBar.contains((int) px, (int) py);
        if (onBar) {
            int i = navButtonNear(py);
            if (dir == UP || dir == DOWN) {
                i = Math.max(0, Math.min(n - 1, i + (dir == DOWN ? 1 : -1)));
                py = Compositor.navCentreY(navBar, navSkip, dpi, i);
            } else if (navRight ? dir == LEFT : dir == RIGHT) {
                px = clamp(navRight ? navBar.left - step : navBar.right + step, a.left, a.right - 1);
            }
            return true;
        }
        if (dir != (navRight ? RIGHT : LEFT)) return false;
        float nx = px + (navRight ? step : -step);
        if (navRight ? nx < navBar.left : nx >= navBar.right) return false;
        px = navBar.exactCenterX();
        py = Compositor.navCentreY(navBar, navSkip, dpi, navButtonNear(py));
        return true;
    }

    /** The bar's button at this height, or the nearest one above or below the buttons. */
    private int navButtonNear(float y) {
        int i = Compositor.navButton(navBar, navSkip, dpi, y);
        if (i >= 0) return i;
        return y < Compositor.navCentreY(navBar, navSkip, dpi, 0) ? 0 : Compositor.navCount() - 1;
    }

    /**
     * Scrolls the app by about half a screen with the mouse wheel: up or down at the pointer's x and
     * the app's middle height (so a bar at the very top or bottom doesn't catch it), left or right
     * at the pointer's y and the middle width.
     */
    private void edgeScroll(int dir) {
        if (content.isEmpty()) return;
        boolean vertical = dir == UP || dir == DOWN;
        float notch = 64f * dpi / 160f;
        int n = Math.max(1, Math.round(SCROLL_SHARE * (vertical ? content.height() : content.width()) / notch));
        float x = vertical ? clamp(px, content.left, content.right - 1) : content.exactCenterX();
        float y = vertical ? content.exactCenterY() : clamp(py, content.top, content.bottom - 1);
        float v = dir == DOWN ? -n : dir == UP ? n : 0;
        float h = dir == RIGHT ? n : dir == LEFT ? -n : 0;
        Log.d(TAG, "pointer scroll " + (vertical ? "v " + v : "h " + h));
        inject(Touch.wheel(x - content.left, y - content.top, v, h));
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** The first few drives with the pointer: how it works, once per drive. */
    private void tellPointer(String how) {
        if (pointerTold || Prefs.pointerTold(context) >= POINTER_TELL_TIMES) return;
        pointerTold = true;
        Prefs.addPointerTold(context);
        say(how, true);
    }

    /** A tap on the navigation bar (worker thread). All but Apps need an open app. */
    /** The density the apps are laid out at: the car screen's own, times the zoom setting. */
    private int appDpi() {
        int d = Math.round(dpi * Prefs.zoom(context) / 100f);
        ComponentName a = app;
        // the portrait layout: a phone-shaped box at a phone's width in dp, so the app picks its
        // phone layout, upright
        if (a != null && Prefs.isPhoneLayout(context, a) && content.width() > 0) {
            d = Math.round(content.width() * 160f / PORTRAIT_DP * Prefs.zoom(context) / 100f);
        }
        return Math.max(60, d);
    }

    /**
     * The portrait layout renders at a phone's own pixel density (some apps, ABRP among them, size
     * their widgets from the phone's density and not the display's) and the compositor scales it
     * down into the box: the display is this many times the box.
     */
    private float renderK(Rect box) {
        ComponentName a = app;
        if (a == null || box.isEmpty()) return 1f;
        // the phone layout only (ABRP), unless the setting asks for every app: 4 times the pixels
        // to draw made everything slower
        if (!Prefs.isPhoneLayout(context, a) && !Prefs.sharpAll(context)) return 1f;
        int phone = Math.max(160, context.getResources().getDisplayMetrics().densityDpi);
        // the density the app is laid out at before the zoom: the portrait box's, else the car's
        float base = Prefs.isPhoneLayout(context, a) ? box.width() * 160f / PORTRAIT_DP : dpi;
        float k = phone / Math.max(1f, base);
        // not past what the GPU draws comfortably
        k = Math.min(k, (float) Math.sqrt(RENDER_MAX_PIXELS / ((double) box.width() * box.height())));
        return k < 1.1f ? 1f : Math.min(k, 2f);
    }

    /** The pane renders at the phone's density too, like the first app (see {@link #renderK}). */
    private float renderK2(Rect pane) {
        if (pane.isEmpty() || app2 == null) return 1f;
        if (!Prefs.isPhoneLayout(context, app2) && !Prefs.sharpAll(context)) return 1f;
        int phone = Math.max(160, context.getResources().getDisplayMetrics().densityDpi);
        float k = phone / Math.max(1f, pane.width() * 160f / PANE_DP);
        k = Math.min(k, (float) Math.sqrt(RENDER_MAX_PIXELS / ((double) pane.width() * pane.height())));
        return k < 1.1f ? 1f : Math.min(k, 2f);
    }

    /** The pane's density: the car's, times the zoom; narrow, so it is a phone layout anyway. */
    private int paneDpi() {
        // laid out like a phone of PANE_DP dp wide at zoom 100 %: a narrow pane at the car's density
        // is under 300 dp, where apps like ABRP cram and cut their widgets
        float base = content2.width() > 0 ? content2.width() * 160f / PANE_DP : dpi;
        int d = Math.max(60, Math.round(base * Prefs.paneZoom(context) / 100f));
        // the phone layout (Layout button, per app): the pane's shorter side stays under 600 dp,
        // where apps switch to their tablet layout; a smaller zoom stops there
        ComponentName a = app2;
        if (a != null && Prefs.isPhoneLayout(context, a) && !content2.isEmpty()) {
            int side = Math.min(content2.width(), content2.height());
            d = Math.max(d, (int) Math.ceil(side * 160f / PANE_PHONE_MAX_DP));
        }
        return d;
    }

    /** The zoom of what the zoom buttons act on: the pane after a tap in it, else the first app. */
    public int activeZoom() {
        return pane2Active && !content2.isEmpty() ? Prefs.paneZoom(context) : Prefs.zoom(context);
    }

    /** The layout button (worker thread): this app gets the phone layout, or the tablet one again. */
    private void toggleLayout() {
        boolean pane = pane2Active && !content2.isEmpty() && app2 != null;
        ComponentName a = pane ? app2 : app;
        if (a == null) return;
        boolean phone = !Prefs.isPhoneLayout(context, a);
        Prefs.setPhoneLayout(context, a, phone);
        say((phone ? "Phone layout: " : "Tablet layout: ") + label(a), false);
        if (pane) {
            applyContent(); // the pane's density, and whether it renders at the phone's
            touch2.area(content2.width(), content2.height(), paneDpi(), null);
        } else {
            applyContent(); // the app's box changes shape
        }
    }

    /** For the preview's rail: zoom a step (+1 or -1), and the layout switch of the open app. */
    public void zoomStep(int dir) {
        io.post(() -> zoomBy(dir * Prefs.ZOOM_STEP));
    }

    public void layoutSwitch() {
        io.post(this::toggleLayout);
    }

    /** The zoom buttons (worker thread): a step more or less, kept for next time. */
    private void zoomBy(int delta) {
        boolean pane = pane2Active && !content2.isEmpty(); // the zoom buttons act on the pane last touched
        int was = pane ? Prefs.paneZoom(context) : Prefs.zoom(context);
        if (pane) Prefs.setPaneZoom(context, was + delta);
        else Prefs.setZoom(context, was + delta);
        int now = pane ? Prefs.paneZoom(context) : Prefs.zoom(context);
        String who = pane ? " (second app)" : "";
        if (now == was) {
            say("Zoom " + now + " %" + who + " (limit)", false);
            return;
        }
        if (pane) touch2.area(content2.width(), content2.height(), paneDpi(), null);
        else touch.area(content.width(), content.height(), appDpi(), null);
        say("Zoom " + now + " %" + who, false);
        sync(); // the display is laid out again at the new density
        carLog();
    }

    private void navTap(int button) {
        if (button < 0) return;
        boolean open = launched != null;
        if (navDock) {
            if (button == Compositor.DOCK_BACK && !open) return;
            compositor.navPressed(button);
            if (car && pushedKeep) call(s -> s.keepRunning(true));
            dockTap(button);
            return;
        }
        if (!open && button != Compositor.NAV_APPS) return;
        compositor.navPressed(button);
        // like a finger on the app: wakes the phone again if the user had put it to sleep
        if (car && pushedKeep) call(s -> s.keepRunning(true));
        if (button != Compositor.NAV_SPLIT && button != Compositor.NAV_HIDE) flash(); // what the button acts on
        switch (button) {
            case Compositor.NAV_BACK:
                back(); // the last-touched pane, and the apps after three in a row or when the app quits
                break;
            case Compositor.NAV_APPS: // the bar shows the dock instead of its options
                navDock = true;
                refreshDock();
                break;
            case Compositor.NAV_SPLIT:
                splitStep();
                break;
            case Compositor.NAV_CLOSE:
                closeSelected();
                break;
            case Compositor.NAV_ZOOM_OUT:
                zoomBy(-Prefs.ZOOM_STEP);
                break;
            case Compositor.NAV_ZOOM_IN:
                zoomBy(Prefs.ZOOM_STEP);
                break;
            case Compositor.NAV_LAYOUT:
                toggleLayout();
                break;
            case Compositor.NAV_HIDE:
                if (!Prefs.navButton(context)) break; // no button to bring the bar back: it stays
                Prefs.setNavBar(context, false);
                applyContent();
                main.post(listener::onMirrorChanged);
                break;
        }
    }

    /**
     * Close (worker thread). In the split view it closes the selected app only, and the other one
     * gets the whole screen. With one app on the screen and another one kept for the split, that
     * other one comes back full screen. Otherwise the display is left empty ({@link #closeApp()}).
     */
    private void closeSelected() {
        ComponentName other = Prefs.splitApp(context);
        if (other == null || app == null || other.equals(app)) {
            Prefs.setSplitApp(context, null);
            closeApp();
            return;
        }
        boolean split = Prefs.splitOn(context) && !content2.isEmpty();
        ComponentName gone = split && pane2Active ? other : app;
        String[] r = {null};
        call(s -> r[0] = s.closePackage(gone.getPackageName()));
        Log.i(TAG, "close " + gone.flattenToShortString() + ": " + r[0]);
        if (r[0] != null && !"ok".equals(r[0]) && !"none".equals(r[0])) {
            say("Can't close the app: " + (r[0].startsWith("close: ") ? r[0].substring(7) : r[0]), false);
            return;
        }
        if (gone.equals(app)) setApp(other);
        Prefs.setSplitApp(context, null);
        Prefs.setSplitOn(context, false);
        Prefs.setSplitPhase(context, 0);
        pane2Active = false;
        say(label(gone) + " closed", false);
        relayout();
        flash();
        main.post(listener::onMirrorChanged);
    }

    /**
     * The Split button (worker thread): no second app yet, the grid chooses one; else the next of
     * full screen A, A | B, B | A, full screen B.
     */
    private void splitStep() {
        ComponentName other = Prefs.splitApp(context);
        if (app == null) return;
        if (other == null || other.equals(app)) {
            pickFor(2, "Choose the second app");
            return;
        }
        boolean on = Prefs.splitOn(context);
        int phase = Prefs.splitPhase(context);
        if (on && phase != 1 && phase != 2) phase = 1;
        if (!on && phase != 0 && phase != 3) phase = 0;
        switch (phase) {
            case 0: // full screen A -> A | B
                Prefs.setSplitOn(context, true);
                break;
            case 1: // A | B -> B | A
            case 3: // full screen B -> full screen A
                Prefs.setSplitApp(context, app);
                setApp(other);
                launched2 = null;
                break;
            case 2: // B | A -> full screen B
                Prefs.setSplitOn(context, false);
                break;
        }
        int next = (phase + 1) & 3;
        Prefs.setSplitPhase(context, next);
        pane2Active = false;
        ComponentName second = Prefs.splitApp(context);
        say(next == 1 || next == 2 ? label(app) + " | " + label(second) : "Full screen: " + label(app), false);
        relayout();
        flash();
        main.post(listener::onMirrorChanged);
    }

    /**
     * Closes the app on the display (its tasks are removed, as a swipe in Recents does) and
     * leaves the display empty; the next drive starts at the apps grid.
     */
    public void closeApp() {
        io.post(() -> {
            ComponentName was = launched;
            String[] r = {null};
            call(s -> r[0] = s.closeApp());
            Log.i(TAG, "close " + (was == null ? "-" : was.flattenToShortString()) + ": " + r[0]);
            if (r[0] == null) return; // no service: nothing is shown anyway
            if (!"ok".equals(r[0]) && !"none".equals(r[0])) {
                say("Can't close the app: " + (r[0].startsWith("close: ") ? r[0].substring(7) : r[0]), false);
                return;
            }
            setApp(null);
            relayout();
            main.post(listener::onMirrorChanged);
        });
    }

    private void say(String text, boolean longer) {
        if (text == null) return;
        main.post(() -> {
            Nav n = nav;
            if (n != null) n.message(text, longer);
        });
    }

    /** A drag's distances; in pan mode, the knob's or touchpad's (they move the pointer). */
    public void scroll(float dx, float dy) {
        io.post(() -> {
            EventLog.add("scroll " + Math.round(dx) + "," + Math.round(dy) + " -> "
                    + (panning ? "pointer" : pane2Active && !content2.isEmpty() ? "pane" : "app"));
            if (panning) movePointer(dx, dy);
            else if (pane2Active && !content2.isEmpty()) touch2.scroll(dx, dy);
            else touch.scroll(dx, dy);
        });
    }

    public void fling(float vx, float vy) {
        io.post(() -> {
            EventLog.add("fling " + Math.round(vx) + "," + Math.round(vy) + (panning ? " (ignored: pointer)" : ""));
            if (panning) return;
            if (pane2Active && !content2.isEmpty()) touch2.fling(vx, vy);
            else touch.fling(vx, vy);
        });
    }

    public void scale(float fx, float fy, float factor) {
        io.post(() -> {
            EventLog.add("scale " + Math.round(fx) + "," + Math.round(fy) + " x" + String.format(java.util.Locale.ROOT, "%.3f", factor));
            float x = fx, y = fy;
            if (x < 0 || y < 0) {
                // no focal point (the car has no touch screen): the pointer's, or the app's middle
                if ((panning || stepping) && px >= 0) {
                    x = px;
                    y = py;
                } else {
                    x = content.exactCenterX();
                    y = content.exactCenterY();
                }
            }
            if (content2.contains((int) x, (int) y)) {
                select(true);
                touch2.scale(x - content2.left, y - content2.top, factor);
            } else {
                if (content.contains((int) x, (int) y)) select(false);
                touch.scale(x - content.left, y - content.top, factor);
            }
        });
    }

    /** A real touch, passed through as it is (the preview's "Direct" mode). */
    void raw(MotionEvent e) {
        MotionEvent copy = MotionEvent.obtain(e);
        copy.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        io.post(() -> {
            if (!content2.isEmpty() && copy.getX() >= content2.left) {
                copy.offsetLocation(-content2.left, -content2.top);
                inject2(copy);
            } else {
                copy.offsetLocation(-content.left, -content.top);
                inject(copy);
            }
        });
    }

    /**
     * The keyboard button (car action strip, preview rail). {@code done} gets the service's
     * answer on the main thread; {@link #keyboardMessage} turns it into a short message.
     */
    public void toggleKeyboard(java.util.function.Consumer<String> done) {
        io.post(() -> {
            String[] r = {"error: no display"};
            call(s -> r[0] = s.toggleKeyboard());
            main.post(() -> done.accept(r[0]));
        });
    }

    /** A short message for the keyboard button's answer, or null when the screen says enough. */
    public static String keyboardMessage(String r) {
        if (r == null) return null;
        switch (r) {
            case "shown":
            case "hidden":
                return null;
            case "no field":
                return "Tap a text field first";
            case "old android":
                return "The keyboard button needs Android 11 or newer";
            default:
                return "Keyboard: " + (r.startsWith("error: ") ? r.substring(7) : r);
        }
    }

    /** A setting changed (keyboard, full screen, phone screen, pointer buttons): the car's Mirror applies it now. */
    public static void settingsChanged() {
        Mirror m = carShowing;
        if (m == null) return;
        if (m.buttonsOn && !Prefs.pointerButtons(m.context)) m.pointerButtons(false);
        m.io.post(m::applyContent);
        m.main.post(m.listener::onMirrorChanged); // Android Auto's buttons (Pointer)
    }

    /**
     * The app's Back (the car's Back button, the preview's rail, the bar), for the selected pane.
     * Pressed three times in a row, or when the app quits on it, the apps grid opens to choose
     * another app for that pane.
     */
    public void back() {
        io.post(this::backNow);
    }

    private void backNow() {
        EventLog.add("back (" + (pane2Active && !content2.isEmpty() ? "pane" : "app") + ")");
        int pane = pane2Active && !content2.isEmpty() ? 2 : 1;
        long now = SystemClock.uptimeMillis();
        backCount = pane == backPane && now - lastBack < BACK_SPAM_MS ? backCount + 1 : 1;
        backPane = pane;
        lastBack = now;
        if (backCount >= BACK_SPAM_COUNT) {
            backCount = 0;
            pickFor(pane, content2.isEmpty() ? null
                    : pane == 2 ? "Choose the app for the narrow pane" : "Choose the app for the big pane");
            return;
        }
        // like a finger on the app: wakes the phone again if the user had put it to sleep
        if (car && pushedKeep) call(s -> s.keepRunning(true));
        if (pane == 2) call(s -> s.key2(KeyEvent.KEYCODE_BACK));
        else call(s -> s.key(KeyEvent.KEYCODE_BACK));
        // the app may have quit on that Back: show the apps for that pane then
        io.postDelayed(() -> checkAppGone(pane), 800);
    }

    /** The preview's Split button: the next step of the split cycle. */
    void splitSwap() {
        io.post(() -> {
            if (Prefs.splitApp(context) != null && app != null) splitStep();
            else say("Choose the second app in the menu: Split view", false);
        });
    }

    /** After a Back: did the pane's app quit (or go behind another one)? Then the grid for that pane. */
    private void checkAppGone(int pane) {
        ComponentName expect = pane == 2 ? Prefs.splitApp(context) : app;
        if (expect == null || (pane == 1 && launched == null) || (pane == 2 && launched2 == null)) return;
        if (pickTarget != 0) return; // the grid is open already
        String[] top = {"?"};
        call(s -> top[0] = s.topPackage(pane));
        if ("?".equals(top[0]) || expect.getPackageName().equals(top[0])) return;
        Log.i(TAG, "pane " + pane + ": " + expect.getPackageName() + " quit (top: "
                + (top[0].isEmpty() ? "none" : top[0]) + ")");
        if (pane == 1) launched = null; // choosing it again starts it again
        else launched2 = null;
        if (pane == 1 && content2.isEmpty() && top[0].isEmpty()) {
            // nothing left on the screen: "No app open" behind the grid
            setApp(null);
            relayout();
            main.post(listener::onMirrorChanged);
        }
        pickFor(pane, null);
    }

    /** Closes the display and stops the worker. */
    public void release() {
        Shell.removeListener(this);
        if (carShowing == this) setCarShowing(null);
        io.post(() -> {
            touch.cancel();
            IDisplayService s = pushedTo;
            if (s != null) {
                try {
                    s.close();
                } catch (RemoteException ignore) {
                    // the service is gone, and the display with it
                }
            }
            compositor.detach();
            compositor.release();
            drop(screen);
            screen = null;
            thread.quitSafely();
        });
    }

    /** Stops the worker without touching the display (a preview that never used it). */
    public void releaseQuietly() {
        Shell.removeListener(this);
        compositor.release();
        thread.quitSafely();
    }

    /** True while AnyAuto is on the car screen: the one display is the car's then. */
    public static boolean carShowing() {
        return carShowing != null;
    }

    /** Called on the main thread whenever {@link #carShowing()} changes. */
    public static void addCarListener(Runnable r) {
        carListeners.addIfAbsent(r);
    }

    public static void removeCarListener(Runnable r) {
        carListeners.remove(r);
    }

    private static void setCarShowing(Mirror m) {
        if (carShowing == m) return;
        carShowing = m;
        new Handler(Looper.getMainLooper()).post(() -> {
            for (Runnable r : carListeners) r.run();
        });
    }

    /** What keeps the app off the screen; null when it is shown. */
    public Problem problem() {
        return problem;
    }

    /** The app on the display now, or null. */
    public ComponentName currentApp() {
        return launched;
    }

    @Override
    public void onShellChanged() {
        io.post(this::sync);
    }

    @Override
    public void inject(MotionEvent e) {
        IDisplayService s = pushedTo;
        if (s == null || displayId < 0) {
            e.recycle();
            return;
        }
        try {
            // a finger on the car screen wakes the phone again if the user had put it to sleep
            if (car && e.getActionMasked() == MotionEvent.ACTION_DOWN) s.keepRunning(true);
            if (renderScale != 1f) {
                android.graphics.Matrix m = new android.graphics.Matrix();
                m.setScale(renderScale, renderScale);
                e.transform(m);
            }
            s.touch(e);
        } catch (RemoteException ex) {
            lost(s);
        } finally {
            e.recycle();
        }
    }

    private void inject2(MotionEvent e) {
        IDisplayService s = pushedTo;
        if (s == null || displayId2 < 0) {
            e.recycle();
            return;
        }
        try {
            if (car && e.getActionMasked() == MotionEvent.ACTION_DOWN) s.keepRunning(true);
            if (pane2Scale != 1f) {
                android.graphics.Matrix m = new android.graphics.Matrix();
                m.setScale(pane2Scale, pane2Scale);
                e.transform(m);
            }
            s.touch2(e);
        } catch (RemoteException ex) {
            lost(s);
        } finally {
            e.recycle();
        }
    }

    // ------------------------------------------------------------------ worker thread

    /** The navigation bar may come or go: lay out again, or just sync before the first surface. */
    private void relayout() {
        if (screenW > 0 && screenH > 0) applyContent();
        else sync();
    }

    private void contentChanged() {
        io.removeCallbacks(applyContent);
        io.postDelayed(applyContent, CONTENT_SETTLE_MS);
    }

    /** Stable area, else visible area, else the whole surface (an area must fit the surface). */
    private void applyContent() {
        Rect full = new Rect(0, 0, screenW, screenH);
        Rect r;
        if (forced != null && full.contains(forced) && !forced.isEmpty()) r = forced;
        else if (!stable.isEmpty() && full.contains(stable)) r = car && Prefs.fullScreen(context) ? fullScreen(stable) : stable;
        else if (!visible.isEmpty() && full.contains(visible)) r = visible;
        else r = full;
        if (r.isEmpty()) return;
        Rect bar = new Rect();
        int skip = 0;
        boolean right = Prefs.navRight(context);
        // full-width view only; with no app open there is nothing to cover, so the bar stays
        if (car && (Prefs.navBar(context) || !Prefs.navButton(context) || app == null) && r.width() >= screenW * 0.8f) {
            int bw = Compositor.navWidth(screenW, dpi);
            if (right) {
                // Android Auto's own button floats at the top right: the buttons start below it,
                // where the stable area starts (in full screen the bar itself goes to the top)
                if (stable.isEmpty()) skip = Math.round(80 * dpi / 160f);
                else if (stable.top > r.top) skip = stable.top - r.top;
                bar.set(r.right - bw, r.top, r.right, r.bottom);
                r = new Rect(r.left, r.top, r.right - bw, r.bottom);
            } else {
                bar.set(r.left, r.top, r.left + bw, r.bottom);
                r = new Rect(r.left + bw, r.top, r.right, r.bottom);
            }
        }
        // Android Auto's show/hide button floats at the top right of the surface and cannot be
        // moved: with the bar on the left (or hidden) it would sit on the app's own top-right
        // buttons (YouTube's settings). Keep that band free, the app starts below it.
        if (car && app != null && !(right && !bar.isEmpty()) && r.width() >= screenW * 0.5f
                && Prefs.navButton(context)) {
            int band = Math.round(AA_BUTTON_DP * dpi / 160f);
            if (r.top < band && r.height() > band * 3) r = new Rect(r.left, r.top + (band - r.top), r.right, r.bottom);
        }
        if (!bar.equals(navBar) || skip != navSkip || right != navRight) {
            navBar.set(bar);
            navSkip = skip;
            navRight = right;
            Log.i(TAG, "navigation bar " + (bar.isEmpty() ? "hidden" : bar.toShortString()
                    + (right ? " (right, buttons from +" + skip + ")" : " (left)")));
        }
        // the split view: the second app's pane takes the right of the area, if it is wide enough
        Rect pane = new Rect();
        app2 = Prefs.splitOn(context) ? Prefs.splitApp(context) : null;
        if (app2 != null && app2.equals(app)) app2 = null;
        if (app2 != null && app != null && r.width() >= screenW * 0.5f) {
            int w2 = Math.round(r.width() * Prefs.splitShare(context) / 100f);
            pane.set(r.right - w2, r.top, r.right, r.bottom);
            r = new Rect(r.left, r.top, r.right - w2 - SPLIT_GAP_PX, r.bottom);
        }
        float k2 = renderK2(pane);
        if (!pane.equals(content2) || k2 != pane2Scale) {
            content2.set(pane);
            pane2Scale = k2;
            Log.i(TAG, "pane " + (pane.isEmpty() ? "off" : pane.toShortString()));
            EventLog.add("pane " + (pane.isEmpty() ? "off" : pane.toShortString() + " k " + k2));
            compositor.content2(pane, pane2Scale);
            if (pane.isEmpty()) pane2Active = false;
            unflash(); // the outline was for the old layout
            touch2.area(Math.max(1, pane.width()), Math.max(1, pane.height()), paneDpi(), null);
        }
        // the portrait layout (the nav bar's Portrait button): the app gets a phone-shaped box, centred
        if (app != null && Prefs.isPhoneLayout(context, app) && r.width() > r.height() * PORTRAIT_ASPECT) {
            int w = Math.round(r.height() * PORTRAIT_ASPECT);
            int left = r.left + (r.width() - w) / 2;
            r = new Rect(left, r.top, left + w, r.bottom);
        }
        compositor.nav(navBar, navSkip, navRight, launched != null);
        float k = renderK(r);
        if (!r.equals(content) || k != renderScale) {
            content.set(r);
            renderScale = k;
            Log.i(TAG, "content " + content.toShortString() + " of " + screenW + "x" + screenH);
            EventLog.add("app box " + content.toShortString() + " of " + screenW + "x" + screenH + "@" + dpi + " k " + renderScale);
            compositor.content(content, dpi, renderScale);
            touch.area(content.width(), content.height(), appDpi(), null);
        }
        if (px >= 0) showPointer(pointerShown); // still inside the app and the bar
        refreshDock(); // the apps on the screen aren't in it
        compositor.navSplit(!content2.isEmpty());
        carLog();
        sync();
    }

    /**
     * The setting "Full screen in the car": the app gets the whole surface, edge to edge, the way
     * Google Maps draws its map. The stable area leaves a margin all round (12 px on the desktop
     * head unit, plus the band Android Auto keeps for Apps and Back), which showed as a black frame.
     * The buttons float over the app while shown and hide by themselves, and Android Auto rounds the
     * surface's corners. Fixed, so the app never jumps when the buttons show and hide. Only for
     * the full-width view: the dashboard and launcher cards keep their card.
     */
    private Rect fullScreen(Rect s) {
        if (s.width() < screenW * 0.8f) return s;
        return new Rect(0, 0, screenW, screenH);
    }

    /**
     * The flicker guard's memory (PhonePower): a phone that would not stay dark keeps its screen
     * on in later drives too, by turning on "Keep the phone's screen on" (the user can turn it off
     * again in the menu). Asked every FIGHT_CHECK_MS while the car shows AnyAuto.
     */
    private final Runnable checkFights = this::checkFights;

    private void checkFights() {
        IDisplayService s = pushedTo;
        if (s == null || !car || !pushedKeep) return;
        try {
            if (s.phoneScreenFights()) {
                if (!Prefs.keepPhoneOn(context)) {
                    Prefs.setKeepPhoneOn(context, true);
                    Log.i(TAG, "the phone does not stay dark: Keep the phone's screen on is now on");
                    applyContent(); // pushes the setting
                }
                return;
            }
        } catch (RemoteException e) {
            lost(s);
            return;
        }
        io.postDelayed(checkFights, FIGHT_CHECK_MS);
    }

    private void sync() {
        IDisplayService s = Shell.service();
        if (s == null) {
            pushedTo = null;
            displayId = -1;
            setProblem(shellProblem(Shell.state()));
            return;
        }
        if (s != pushedTo) {
            // a new service process: nothing of ours is on it yet
            pushedTo = s;
            pushedOn = false;
            pushedKeep = false;
            pushedKeyboard = null;
            pushedPhoneOn = null;
            displayId = -1;
            launched = null;
            displayId2 = -1;
            launched2 = null;
        }
        try {
            if (content.isEmpty()) {
                setProblem(null); // no surface yet
                return;
            }
            boolean on = screen != null;
            int w = Math.round(content.width() * renderScale), h = Math.round(content.height() * renderScale);
            int rd = Math.round(appDpi() * renderScale);
            if (displayId < 0 || on != pushedOn || w != pushedW || h != pushedH || rd != pushedDpi) {
                // without a screen the display gets no surface: it pauses instead of drawing for nobody
                displayId = s.show(on ? compositor.input() : null, w, h, rd);
                pushedOn = on;
                pushedW = w;
                pushedH = h;
                pushedDpi = rd;
                if (displayId < 0) {
                    setProblem(Shell.rootOnOldAndroid()
                            ? new Problem("Shizuku runs as root",
                                    "On Android 13 and older, start Shizuku with Wireless debugging instead.")
                            : new Problem("Can't make the car display", s.lastError()));
                    return;
                }
                pushedKeyboard = null; // a new display, or a new size: say it again
                Log.i(TAG, s.info());
                // for the phone's Home screen: does this phone's screen go dark in the car?
                Prefs.setPhoneGroup(context, s.phoneGroup());
            }
            // the car: where the setting says; the preview: on the phone, since a finger on the
            // phone takes the focus and would close a keyboard on the display (DisplayService)
            Boolean keyboard = car && Prefs.keyboardOnCar(context);
            if (!keyboard.equals(pushedKeyboard)) {
                s.keyboardHere(keyboard);
                pushedKeyboard = keyboard;
            }
            Boolean phoneOn = car && Prefs.keepPhoneOn(context);
            if (!phoneOn.equals(pushedPhoneOn)) {
                s.phoneScreenOn(phoneOn);
                pushedPhoneOn = phoneOn;
            }
            boolean keep = screen != null || hold;
            if (car && pushedKeep != keep) {
                pushedKeep = keep;
                s.keepRunning(keep);
                if (keep) setCarShowing(this);
                else if (carShowing == this) setCarShowing(null);
                io.removeCallbacks(checkFights);
                if (keep) io.postDelayed(checkFights, FIGHT_CHECK_MS);
                if (keep) tellDark(s);
            }
            if (app != null && !app.equals(launched)) {
                detachFromCar(s, app);
                String r = s.launch(app);
                if (!"ok".equals(r)) {
                    setProblem(new Problem("Can't open " + label(app), r + ". Try again from Apps."));
                    return;
                }
                launched = app;
                Log.i(TAG, "opened " + app.flattenToShortString() + " on display " + displayId);
                diagLater(app);
                compositor.nav(navBar, navSkip, navRight, true);
            }
            if (launched == null) compositor.nav(navBar, navSkip, navRight, false);
            sync2(s);
            setProblem(null);
        } catch (DeadObjectException e) {
            lost(s);
        } catch (RemoteException e) {
            setProblem(new Problem("Can't reach the display service", String.valueOf(e)));
        }
    }

    /** The split view's second display and app (worker thread); no pane: the display goes. */
    private void sync2(IDisplayService s) throws RemoteException {
        if (content2.isEmpty() || app2 == null) {
            if (displayId2 >= 0) {
                s.close2();
                displayId2 = -1;
                launched2 = null;
                pane2Active = false;
            }
            return;
        }
        boolean on = screen != null;
        int w = Math.round(content2.width() * pane2Scale), h = Math.round(content2.height() * pane2Scale);
        int d = Math.round(paneDpi() * pane2Scale);
        if (displayId2 < 0 || on != pushed2On || w != pushed2W || h != pushed2H || d != pushed2Dpi) {
            displayId2 = s.show2(on ? compositor.input2() : null, w, h, d);
            pushed2On = on;
            pushed2W = w;
            pushed2H = h;
            pushed2Dpi = d;
            if (displayId2 < 0) {
                Log.w(TAG, "pane: " + s.lastError());
                return;
            }
        }
        if (!app2.equals(launched2)) {
            detachFromCar(s, app2);
            String r = s.launch2(app2);
            if ("ok".equals(r)) {
                launched2 = app2;
                Log.i(TAG, "opened " + app2.flattenToShortString() + " in the pane, display " + displayId2);
                diagLater(app2);
            } else {
                Log.w(TAG, "pane: " + r);
            }
        }
    }

    /**
     * The first few drives: the car says that the phone's dark screen is on purpose, once per
     * drive, when this phone's screen does go dark (it shares the car display's group, and no
     * setting keeps it on). New users otherwise take the black phone for a crash.
     */
    private void tellDark(IDisplayService s) throws RemoteException {
        if (darkTold || Prefs.darkTold(context) >= DARK_TELL_TIMES) return;
        if (s.phoneGroup() != 1 || Prefs.keepPhoneOn(context) || !Prefs.keyboardOnCar(context)) return;
        darkTold = true;
        Prefs.addDarkTold(context);
        say("Your phone's screen is off on purpose while AnyAuto runs. It comes back when you leave AnyAuto.", true);
    }

    private static final String WAZE = "com.waze";
    private boolean wazeChecked; // this drive wrote Waze's diagnostic
    private int wazeRestarts;    // this drive's restarts of Waze to detach it from Android Auto
    private static final int WAZE_RESTARTS_MAX = 2;

    /**
     * Android Auto keeps Waze's car service bound, so Waze believes it runs on the car screen and
     * shows only its turn-by-turn list. Before Waze opens on a display: if Android Auto holds it,
     * Waze is force-stopped, which drops that binding, and then starts fresh on the display. A few
     * seconds later the binding is checked again (the car screen log says what happened); if
     * Android Auto took it back, Waze is restarted once more (at most WAZE_RESTARTS_MAX a drive).
     */
    private void detachFromCar(IDisplayService s, ComponentName c) throws RemoteException {
        if (!car || c == null || !WAZE.equals(c.getPackageName()) || wazeRestarts >= WAZE_RESTARTS_MAX) return;
        String r = s.detachFromCar(WAZE, true);
        Log.i(TAG, "waze before launch: " + r);
        if ("stopped".equals(r)) {
            wazeRestarts++;
            Prefs.addCarLog(context, stamp() + " Waze: bound by Android Auto, restarted");
        }
        io.removeCallbacks(checkWaze);
        io.postDelayed(checkWaze, 6000);
    }

    private final Runnable checkWaze = this::checkWaze;

    private void checkWaze() {
        String[] r = {null};
        call(s -> r[0] = s.detachFromCar(WAZE, false));
        if (r[0] == null) return;
        boolean bound = "bound".equals(r[0]);
        Prefs.addCarLog(context, stamp() + " Waze: " + (bound ? "Android Auto bound it again" : "free of Android Auto"));
        if (!bound || wazeRestarts >= WAZE_RESTARTS_MAX) return;
        // restart it where it is
        if (app != null && WAZE.equals(app.getPackageName())) launched = null;
        else if (app2 != null && WAZE.equals(app2.getPackageName())) launched2 = null;
        else return;
        relayout();
    }

    private static String stamp() {
        return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date());
    }
    private String carLogLast = "";

    /**
     * The car screen log (phone: menu, Car screen log): the screen, the apps' boxes and the
     * densities they are laid out at, each time they change. Enough to size things without adb.
     */
    private void carLog() {
        if (!car || screenW <= 0) return;
        int phone = context.getResources().getDisplayMetrics().densityDpi;
        StringBuilder sb = new StringBuilder();
        sb.append("car ").append(screenW).append('x').append(screenH).append('@').append(dpi)
                .append(" phone@").append(phone);
        if (app != null) {
            sb.append(" | big ").append(content.width()).append('x').append(content.height())
                    .append(" dpi ").append(appDpi()).append(" k ").append(String.format(java.util.Locale.ROOT, "%.2f", renderScale))
                    .append(" zoom ").append(Prefs.zoom(context)).append('%');
        }
        if (!content2.isEmpty()) {
            sb.append(" | pane ").append(content2.width()).append('x').append(content2.height())
                    .append(" dpi ").append(paneDpi()).append(" (").append(Math.round(content2.width() * 160f / Math.max(1, paneDpi())))
                    .append(" dp wide) k ").append(String.format(java.util.Locale.ROOT, "%.2f", pane2Scale))
                    .append(" zoom ").append(Prefs.paneZoom(context)).append('%');
        }
        String line = sb.toString();
        if (line.equals(carLogLast)) return;
        carLogLast = line;
        Prefs.addCarLog(context, new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT)
                .format(new java.util.Date()) + " " + line);
    }

    /**
     * Waze shows only its turn-by-turn list while it believes Android Auto runs it. Once per drive,
     * a few seconds after it opens in the car, the shell side writes who binds Waze's services and
     * the UI mode to waze_diag.txt (shown under the phone's car screen log).
     */
    private void diagLater(ComponentName c) {
        if (!car || wazeChecked || c == null || !WAZE.equals(c.getPackageName())) return;
        wazeChecked = true;
        io.postDelayed(() -> {
            String[] r = {null};
            call(s -> r[0] = s.diag(WAZE));
            if (r[0] == null) return;
            String text = "Waze diagnostic " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                    java.util.Locale.ROOT).format(new java.util.Date()) + "\n" + r[0];
            try {
                java.io.File dir = context.getExternalFilesDir(null);
                if (dir != null) {
                    try (java.io.FileWriter w = new java.io.FileWriter(new java.io.File(dir, "waze_diag.txt"))) {
                        w.write(text);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "waze diag: " + e);
            }
            Log.i(TAG, text);
        }, 6000);
    }

    /** The last Waze diagnostic, or "". */
    static String wazeDiag(Context c) {
        try {
            java.io.File f = new java.io.File(c.getExternalFilesDir(null), "waze_diag.txt");
            if (!f.exists()) return "";
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private String label(ComponentName c) {
        try {
            PackageManager pm = context.getPackageManager();
            return String.valueOf(pm.getActivityInfo(c, 0).loadLabel(pm));
        } catch (PackageManager.NameNotFoundException e) {
            return c.getPackageName();
        }
    }

    private interface Call {
        void call(IDisplayService s) throws RemoteException;
    }

    private void call(Call c) {
        IDisplayService s = pushedTo;
        if (s == null || displayId < 0) return;
        try {
            c.call(s);
        } catch (RemoteException e) {
            lost(s);
        }
    }

    private void lost(IDisplayService s) {
        Log.w(TAG, "display service died");
        pushedTo = null;
        displayId = -1;
        Shell.lost(s);
        setProblem(shellProblem(Shell.state()));
    }

    private void drop(Surface s) {
        if (s != null && car) s.release();
    }

    private void setProblem(Problem p) {
        updateOverlay(p);
        if (Objects.equals(p, problem)) return;
        problem = p;
        if (p != null) Log.i(TAG, "car screen: " + p.title + " (" + p.text + ")");
        main.post(listener::onMirrorChanged);
    }

    /** What the surface shows when there is no app frame. */
    private void updateOverlay(Problem p) {
        if (p != null) {
            // the car shows the text in its own message box; the phone preview has only this
            compositor.overlay(Compositor.PROBLEM, p.title, car ? null : p.text);
        } else if (pushedTo == null && Shell.state() == Shell.State.CONNECTING) {
            compositor.overlay(Compositor.CONNECTING, "Connecting to Shizuku…", null);
        } else if (app == null) {
            compositor.overlay(Compositor.IDLE, "No app open", car ? "Choose Apps to open one" : null);
        } else {
            compositor.overlay(Compositor.NONE, null, null);
        }
    }

    /** The car's and the phone's wording for a Shizuku state (no problem while connecting). */
    static Problem shellProblem(Shell.State st) {
        switch (st) {
            case NO_SHIZUKU:
                return new Problem("Shizuku isn't installed", "Install Shizuku on the phone, then start it.");
            case NOT_RUNNING: {
                String name = Shell.managerLabel();
                return new Problem(name + " isn't running", "Start it in " + name + " on the phone.");
            }
            case OLD_SHIZUKU:
                return new Problem("Shizuku is too old", "Update Shizuku on the phone.");
            case NO_PERMISSION:
                return new Problem("AnyAuto isn't allowed in " + Shell.managerLabel(), "Open AnyAuto on the phone and tap Allow.");
            default:
                return null;
        }
    }
}
