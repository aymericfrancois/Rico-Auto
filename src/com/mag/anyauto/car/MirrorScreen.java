package com.mag.anyauto.car;

import android.graphics.Rect;
import android.util.Log;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.car.app.AppManager;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.MessageInfo;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import com.mag.anyauto.Mirror;
import com.mag.anyauto.Prefs;
import com.mag.anyauto.R;

/**
 * The car screen: a NavigationTemplate whose surface the virtual display draws into. The controls
 * are AnyAuto's own navigation bar on the surface (Back, Apps, Keyboard, Close, Hide; drawn by
 * the compositor, tapped through {@link Mirror}). Android Auto's action strip, which floats over
 * the app and must hold at least one button, has only the one that shows or hides that bar; the
 * map action strip has the pan button, which only cars without a touch screen show: it starts
 * AnyAuto's pointer for the knob or touchpad ({@link Mirror#panMode}). Once a car has used it,
 * the action strip has Apps too, since the knob can reach Android Auto's buttons but not
 * AnyAuto's bar without the pointer. The car's Back button is the app's Back. When the app cannot
 * be shown, the reason goes in the template's message card.
 *
 * <p>With the setting "Pointer buttons" (knob cars that Android Auto takes for a touch screen, so
 * no pan button) the action strip has Pointer and Apps as well. Pointer swaps the strips for the
 * pointer's own buttons: Tap and Done at the top, the four arrows in the map action strip, until
 * Done ({@link Mirror#pointerButtons(boolean)}).
 *
 * <p>The surface callbacks arrive on the main thread. They are forwarded to {@link Mirror}; the
 * gestures are logged ({@code adb logcat -s AnyAuto.car}) to check what the host sends.
 */
final class MirrorScreen extends Screen implements SurfaceCallback, Mirror.Nav {
    private static final String TAG = "AnyAuto.car";
    private final Mirror mirror;

    MirrorScreen(CarContext c, Mirror mirror) {
        super(c);
        this.mirror = mirror;
        c.getCarService(AppManager.class).setSurfaceCallback(this);
        mirror.setNav(this);
        // the car's own Back button (knob cars, some steering wheels): the app's Back. Only while
        // this screen is on top; the apps grid keeps its own Back
        c.getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                Log.d(TAG, "back");
                mirror.back();
            }
        });
        getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override
            public void onDestroy(@NonNull LifecycleOwner owner) {
                c.getCarService(AppManager.class).setSurfaceCallback(null);
                mirror.setNav(null);
            }
        });
    }

    @NonNull
    @Override
    public Template onGetTemplate() {
        boolean buttons = Prefs.pointerButtons(getCarContext());
        if (buttons && mirror.pointerButtons()) return pointerTemplate();
        ActionStrip.Builder strip = new ActionStrip.Builder();
        if (buttons) {
            strip.addAction(new Action.Builder().setIcon(icon(R.drawable.ic_pointer))
                    .setOnClickListener(() -> pointer(true))
                    .build());
        }
        if (buttons || Prefs.carKnob(getCarContext())) {
            strip.addAction(new Action.Builder().setIcon(icon(R.drawable.ic_apps))
                    .setOnClickListener(this::apps)
                    .build());
        }
        if (Prefs.navButton(getCarContext())) {
            strip.addAction(new Action.Builder().setIcon(icon(R.drawable.ic_nav_bar))
                    .setOnClickListener(mirror::toggleNav)
                    .build());
        }
        NavigationTemplate.Builder b = new NavigationTemplate.Builder()
                .setActionStrip(strip.build())
                .setMapActionStrip(new ActionStrip.Builder().addAction(Action.PAN).build())
                .setPanModeListener(on -> {
                    Log.d(TAG, "pan mode " + on);
                    mirror.panMode(on);
                });
        problem(b);
        return b.build();
    }

    /**
     * The pointer buttons: Tap and Done in the action strip, the arrows in the map action strip.
     * The knob turns from button to button in that order and presses them. Tap comes first because
     * after 10 s without input Android Auto puts the focus back on the first button and the next
     * press presses it: after a pause that is most likely the click the ring was moved for (Done
     * there would end the pointer instead).
     */
    private Template pointerTemplate() {
        ActionStrip strip = new ActionStrip.Builder()
                .addAction(new Action.Builder().setTitle("Tap").setIcon(icon(R.drawable.ic_touch))
                        .setOnClickListener(mirror::pointerTap)
                        .build())
                .addAction(new Action.Builder().setTitle("Done").setIcon(icon(R.drawable.ic_check))
                        .setOnClickListener(() -> pointer(false))
                        .build())
                .build();
        ActionStrip arrows = new ActionStrip.Builder()
                .addAction(arrow(R.drawable.ic_arrow_up, Mirror.UP))
                .addAction(arrow(R.drawable.ic_arrow_down, Mirror.DOWN))
                .addAction(arrow(R.drawable.ic_arrow_left, Mirror.LEFT))
                .addAction(arrow(R.drawable.ic_arrow_right, Mirror.RIGHT))
                .build();
        NavigationTemplate.Builder b = new NavigationTemplate.Builder()
                .setActionStrip(strip)
                .setMapActionStrip(arrows)
                .setPanModeListener(on -> {
                    Log.d(TAG, "pan mode " + on);
                    mirror.panMode(on);
                });
        problem(b);
        return b.build();
    }

    private Action arrow(int res, int dir) {
        return new Action.Builder().setIcon(icon(res))
                .setOnClickListener(() -> {
                    Log.d(TAG, "pointer arrow " + dir);
                    mirror.pointerStep(dir);
                })
                .build();
    }

    /** Pointer (on) or Done (off) of the pointer buttons. */
    private void pointer(boolean on) {
        Log.d(TAG, "pointer buttons " + on);
        mirror.pointerButtons(on);
        invalidate();
    }

    /** Problems only: a title and one sentence with the fix. */
    private void problem(NavigationTemplate.Builder b) {
        Mirror.Problem p = mirror.problem();
        if (p != null) {
            b.setNavigationInfo(new MessageInfo.Builder(p.title).setText(p.text)
                    .setImage(icon(R.drawable.ic_phone_alert)).build());
        }
    }

    // ------------------------------------------------------------------ Mirror.Nav (main thread)

    @Override
    public void apps() {
        getScreenManager().push(new AppsScreen(getCarContext(), mirror));
    }

    @Override
    public void message(String text, boolean longer) {
        CarToast.makeText(getCarContext(), text, longer ? CarToast.LENGTH_LONG : CarToast.LENGTH_SHORT).show();
    }

    private CarIcon icon(int res) {
        return new CarIcon.Builder(IconCompat.createWithResource(getCarContext(), res)).build();
    }

    // ------------------------------------------------------------------ SurfaceCallback (main thread)

    @Override
    public void onSurfaceAvailable(@NonNull SurfaceContainer s) {
        Log.i(TAG, "surface " + s.getWidth() + "x" + s.getHeight() + "@" + s.getDpi());
        com.mag.anyauto.EventLog.add("surface " + s.getWidth() + "x" + s.getHeight() + "@" + s.getDpi());
        if (s.getSurface() == null) return;
        Prefs.setCarSize(getCarContext(), s.getWidth(), s.getHeight());
        mirror.surface(s.getSurface(), s.getWidth(), s.getHeight(), s.getDpi());
    }

    @Override
    public void onVisibleAreaChanged(@NonNull Rect r) {
        Log.d(TAG, "visible area " + r.toShortString());
        com.mag.anyauto.EventLog.add("visible area " + r.toShortString());
        mirror.visibleArea(r);
    }

    @Override
    public void onStableAreaChanged(@NonNull Rect r) {
        Log.d(TAG, "stable area " + r.toShortString());
        com.mag.anyauto.EventLog.add("stable area " + r.toShortString());
        mirror.stableArea(r);
    }

    @Override
    public void onSurfaceDestroyed(@NonNull SurfaceContainer s) {
        Log.i(TAG, "surface destroyed");
        com.mag.anyauto.EventLog.add("surface destroyed");
        mirror.surfaceGone();
    }

    @Override
    public void onClick(float x, float y) {
        Log.d(TAG, "click " + x + "," + y);
        mirror.click(x, y);
    }

    @Override
    public void onScroll(float dx, float dy) {
        Log.d(TAG, "scroll " + dx + "," + dy);
        mirror.scroll(dx, dy);
    }

    @Override
    public void onFling(float vx, float vy) {
        Log.d(TAG, "fling " + vx + "," + vy);
        mirror.fling(vx, vy);
    }

    @Override
    public void onScale(float fx, float fy, float factor) {
        Log.d(TAG, "scale " + fx + "," + fy + " x" + factor);
        mirror.scale(fx, fy, factor);
    }
}
