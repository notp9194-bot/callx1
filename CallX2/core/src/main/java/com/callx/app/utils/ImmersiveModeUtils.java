package com.callx.app.utils;

import android.app.Activity;
import android.graphics.Color;
import android.view.View;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsAnimationCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.List;

/**
 * Small reusable helper that gives a chat screen a clean, fully edge-to-edge
 * look: BOTH the status bar and the navigation bar are hidden completely
 * (no icons, no bar — just clean space), same as the reference screenshot.
 * User can still swipe from an edge to reveal a bar temporarily.
 *
 * Used by chat screens (ChatActivity / GroupChatActivity) so opening a
 * conversation feels full-screen and clean top-to-bottom.
 */
public final class ImmersiveModeUtils {

    private ImmersiveModeUtils() {}

    /**
     * v1078: which regime the chat window is in RIGHT NOW. Immersive = edge-to-edge (decorFitsSystemWindows
     * false: content draws under the bars, so the header must add the status-bar inset itself, e.g. while the
     * bar is swiped back in). Normal = decorFitsSystemWindows(true): the system ALREADY pushes the whole content
     * below the status bar, so the header must add NOTHING — adding the inset again was the "header too low in
     * Normal mode" bug (inset counted twice). Set at the very top of enter/exitImmersive so it is correct
     * before the next inset dispatch.
     */
    private static volatile boolean sImmersive;

    /** Fully hides status bar + nav bar for this activity's window. */
    public static void enterImmersive(Activity activity) {
        if (activity == null || activity.getWindow() == null) return;
        sImmersive = true;
        Window window = activity.getWindow();

        WindowCompat.setDecorFitsSystemWindows(window, false);

        // Without this, many devices (esp. ones with a notch/camera-cutout —
        // MIUI/Xiaomi in particular) keep reserving the cutout-safe area and
        // paint it solid black even after the status bar is "hidden", instead
        // of letting our content draw all the way to the true top edge.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            android.view.WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.layoutInDisplayCutoutMode =
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                            ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                            : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attrs);
        }

        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) {
            controller.hide(WindowInsetsCompat.Type.statusBars()
                    | WindowInsetsCompat.Type.navigationBars());
            controller.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }

        // Legacy flags too — some OEM skins (MIUI, ColorOS, etc.) don't
        // reliably honor WindowInsetsController alone; setting both is the
        // standard belt-and-suspenders approach for sticky immersive mode.
        final int enterBarColor = androidx.core.content.ContextCompat.getColor(
                activity, com.callx.app.core.R.color.chat_unified_bg);
        final boolean enterLight = isLightBar(enterBarColor);
        window.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | legacyLightFlags(enterLight));   // light bits in the SAME call: nothing to clobber, no 2nd dispatch

        // Explicit color (not TRANSPARENT) so the system status/nav bars are
        // *guaranteed* to match the header/chat-background/input-bar color
        // exactly (see ChatThemeManager's unified chat_unified_bg (theme-aware)), rather
        // than depending on whichever content happens to sit behind a
        // transparent bar. Content still draws edge-to-edge underneath
        // (decorFitsSystemWindows(false) above), so this only changes what's
        // visible in the ~1px sliver during a swipe-reveal — brief and now
        // color-matched instead of see-through.
        applyBarColors(window, enterBarColor);
    }

    /**
     * Reverses {@link #enterImmersive(Activity)} — restores normal system
     * chrome: status bar AND navigation bar both visible, content no longer
     * draws edge-to-edge behind them. Used for chat's "Normal" display mode
     * (see ChatDisplayModePrefs) so the user can opt out of the full-screen
     * look on a per-preference basis, same as Reels' display-mode toggle.
     */
    public static void exitImmersive(Activity activity) {
        if (activity == null || activity.getWindow() == null) return;
        sImmersive = false;
        Window window = activity.getWindow();

        WindowCompat.setDecorFitsSystemWindows(window, true);

        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) {
            controller.show(WindowInsetsCompat.Type.statusBars()
                    | WindowInsetsCompat.Type.navigationBars());
            controller.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_DEFAULT);
        }

        final int exitBarColor = androidx.core.content.ContextCompat.getColor(
                activity, com.callx.app.core.R.color.chat_unified_bg);
        final boolean exitLight = isLightBar(exitBarColor);
        // R+: the controller above owns visibility + appearance, so the legacy write (which used to wipe the
        // light-bar bits and force a 2nd inset dispatch) is skipped. < R: one write carrying the light bits.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE | legacyLightFlags(exitLight));
        }

        // Same reasoning as enterImmersive(): explicit color instead of
        // TRANSPARENT. It matters even more here since decorFitsSystemWindows
        // is true in this mode, so content does NOT draw behind the bars —
        // TRANSPARENT would show the OS's own default rather than matching
        // the header/chat background/input bar.
        applyBarColors(window, exitBarColor);
    }

    private static boolean isLightBar(int barColor) {
        return androidx.core.graphics.ColorUtils.calculateLuminance(barColor) > 0.5;
    }

    /** Legacy (pre-R) light status/nav bits; SDK-gated so older devices never get unknown flags. */
    private static int legacyLightFlags(boolean light) {
        if (!light) return 0;
        int f = 0;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) f |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        return f;
    }

    /**
     * Bar colours + icon contrast (dark icons on a light bar, light icons on a dark bar; by luminance, not
     * uiMode, so a custom/unified chat bg is always right). Every setter is skipped when the window already
     * has that value: each one invalidates the decor and costs a frame, and this runs on every focus change.
     */
    private static void applyBarColors(Window window, int barColor) {
        if (window.getStatusBarColor() != barColor) window.setStatusBarColor(barColor);
        if (window.getNavigationBarColor() != barColor) window.setNavigationBarColor(barColor);
        final boolean light = isLightBar(barColor);
        final Boolean last = LAST_CONTRAST.get(window);
        if (last != null && last == light) return;
        LAST_CONTRAST.put(window, light);
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(window, window.getDecorView());
        if (c != null) {
            c.setAppearanceLightStatusBars(light);
            c.setAppearanceLightNavigationBars(light);
        }
    }

    private static final java.util.WeakHashMap<Window, Boolean> LAST_CONTRAST = new java.util.WeakHashMap<>();

    // PERF/BUG: applyMode() is called from onCreate, onResume, EVERY onWindowFocusChanged(true) and on config
    // changes. exitImmersive()/enterImmersive() each re-set decorFitsSystemWindows + show/hide + legacy flags +
    // both bar colors, which re-dispatches insets and re-lays-out the whole chat window even when nothing
    // changed (visible as the chat "re-adjusting" every time a media viewer / dialog / shade closed in Normal mode).
    // Now: remember what was applied per activity and skip when the bars are already in that state.
    private static final java.util.WeakHashMap<Activity, Boolean> LAST_MODE = new java.util.WeakHashMap<>();

    /** Convenience: applies immersive or normal chrome based on a single flag (no-op if already in that state). */
    public static void applyMode(Activity activity, boolean immersive) {
        applyMode(activity, immersive, false);
    }

    /**
     * @param force true after a config change (day/night recolours the bars) or anything else that needs a
     *              real re-apply even though the bar visibility already matches.
     */
    public static void applyMode(Activity activity, boolean immersive, boolean force) {
        if (activity == null || activity.getWindow() == null) return;
        final Boolean last = LAST_MODE.get(activity);
        sImmersive = immersive;
        if (!force && last != null && last == immersive && barsAlreadyInState(activity, immersive)) return;
        LAST_MODE.put(activity, immersive);
        if (immersive) enterImmersive(activity);
        else exitImmersive(activity);
        // v1478: headers created while in Normal mode skipped their inset listener (see applyTopInsetPadding) -> hook them up now
        if (immersive && !DEFERRED_TOP.isEmpty()) installDeferredTopInset(activity);
        // runtime switch (user picked another mode in the sheet): the header's padding was computed for the
        // OLD regime, so re-dispatch insets once (one pass; not done on first apply, the view isn't attached yet)
        if (last != null && last != immersive) ViewCompat.requestApplyInsets(activity.getWindow().getDecorView());
    }

    private static boolean barsAlreadyInState(Activity activity, boolean immersive) {
        WindowInsetsCompat root = ViewCompat.getRootWindowInsets(activity.getWindow().getDecorView());
        // v1478 PERF: not attached yet = we are still inside onCreate/first onResume, and the caller only gets here when
        // this very activity already applied this mode (LAST_MODE). The insets controller queues that request until the
        // window attaches, so repeating it (decorFitsSystemWindows + show/hide + bar colours) is pure waste on cold open.
        // The first onWindowFocusChanged(true) re-checks against the real bar state anyway.
        if (root == null) return true;
        final boolean status = root.isVisible(WindowInsetsCompat.Type.statusBars());
        final boolean nav = root.isVisible(WindowInsetsCompat.Type.navigationBars());
        return immersive ? (!status && !nav) : (status && nav);
    }

    /**
     * Pads {@code topBar} (the chat header) by the status-bar inset height —
     * this is 0 once the bar is fully hidden, but keeps the header correctly
     * placed on the brief moments a user swipes the status bar back into view.
     * Safe to call once in onCreate; re-applies automatically on every inset
     * change (rotation, cutout, etc).
     */
    /** Last status-bar inset seen by applyTopInsetPadding (-1 = unknown yet). */
    private static volatile int sStatusBarTop = -1;

    /** v1478: header bars that skipped the inset listener because the chat opened in Normal mode (inset is always 0 there). */
    private static final java.util.WeakHashMap<View, Boolean> DEFERRED_TOP = new java.util.WeakHashMap<>();

    private static void installDeferredTopInset(Activity a) {
        final View decor = a.getWindow().getDecorView();
        java.util.ArrayList<View> hit = null;
        for (View v : DEFERRED_TOP.keySet()) {
            if (v != null && v.getRootView() == decor) {
                if (hit == null) hit = new java.util.ArrayList<>(2);
                hit.add(v);
            }
        }
        if (hit == null) return;
        for (View v : hit) { DEFERRED_TOP.remove(v); applyTopInsetPadding(v); }
    }

    public static void applyTopInsetPadding(View topBar) {
        if (topBar == null) return;
        // v1478 PERF: Normal mode = the system already fits the content below the status bar, the inset this listener
        // would add is always 0 -> no listener (it fired on every keyboard-animation frame), no requestApplyInsets, no
        // lambda / holder allocation. Installed later by applyMode() if the user switches to full screen.
        if (!sImmersive) { DEFERRED_TOP.put(topBar, Boolean.TRUE); return; }
        DEFERRED_TOP.remove(topBar);
        final int baseLeft   = topBar.getPaddingLeft();
        final int baseTop    = topBar.getPaddingTop();
        final int baseRight  = topBar.getPaddingRight();
        final int baseBottom = topBar.getPaddingBottom();

        // v1062 PERF: this listener fires on EVERY inset dispatch (keyboard animation = every frame). setPadding()
        // requests a layout pass even when the value is identical, so only touch it when the status-bar inset
        // actually changed. int[1] holder = per-view state without a new field/class.
        final int[] lastTop = { Integer.MIN_VALUE };
        // v1064 PERF: the status-bar height is the same for every screen of the process. Apply the last known value
        // NOW (before the first layout) so the first inset dispatch finds an unchanged value -> no extra
        // setPadding/requestLayout pass on the header right after the first frame.
        final int known = sImmersive ? sStatusBarTop : 0;    // Normal mode: correct value is known up-front (0)
        if (known >= 0) {
            lastTop[0] = known;
            topBar.setPadding(baseLeft, baseTop + known, baseRight, baseBottom);
        }
        ViewCompat.setOnApplyWindowInsetsListener(topBar, (v, insets) -> {
            // Normal mode: the system already fitted the content below the status bar -> add nothing.
            final int top = sImmersive ? insets.getInsets(WindowInsetsCompat.Type.statusBars()).top : 0;
            if (sImmersive) sStatusBarTop = top;
            if (top != lastTop[0]) {
                lastTop[0] = top;
                v.setPadding(baseLeft, baseTop + top, baseRight, baseBottom);
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(topBar);
    }

    /**
     * Manually replicates windowSoftInputMode="adjustResize" for a screen
     * that has gone edge-to-edge (setDecorFitsSystemWindows(false) stops the
     * system from auto-resizing the window for the keyboard, so the message
     * input row would otherwise sit underneath the IME). Pads {@code root}
     * by the keyboard height whenever it opens/closes, and by nothing when
     * it's hidden — the nav bar itself stays hidden/overlaying, same as Reels.
     */
    public static void applyImeBottomPadding(View root) {
        if (root == null) return;
        final int baseLeft   = root.getPaddingLeft();
        final int baseTop    = root.getPaddingTop();
        final int baseRight  = root.getPaddingRight();
        final int baseBottom = root.getPaddingBottom();

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            int imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            v.setPadding(baseLeft, baseTop, baseRight, baseBottom + imeBottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    /**
     * Same job as {@link #applyImeBottomPadding(View)} — pads {@code root}
     * by the keyboard height so the floating input capsule never sits
     * underneath the IME — but driven by the REAL per-frame
     * WindowInsetsAnimation progress (v1414).
     *
     * History: this used to run its own 380ms ValueAnimator with an
     * OvershootInterpolator, started from onStart and fully independent of the
     * system keyboard. That made the capsule/list overshoot past the keyboard
     * and drift out of sync with it (newest messages briefly peeked behind /
     * jumped over the input bar) and always cost 380ms of per-frame relayout.
     * Now the padding simply follows the system's own insets each frame, so the
     * bar, the list and the keyboard move together and the animation lasts
     * exactly as long as the keyboard's own. The final value is re-applied in
     * onEnd from the real root insets, so the resting padding is always exact.
     * Works pre-R too: the compat shim drives onProgress there as well.
     */
    public static void applyImeBottomPaddingAnimated(View root) {
        applyImeBottomPaddingAnimated(root, null);
    }

    /**
     * v1415: lets a screen move its bottom-anchored content with a plain
     * {@code translationY} while the keyboard animates, instead of re-measuring
     * the whole screen (RecyclerView + every visible bubble) on every frame.
     */
    /**
     * v1447: the chat wallpaper is match_parent inside the padded root, so with the keyboard's final padding it would
     * re-scale (centerCrop). Pinned to the keyboard-closed height it ignores the padding change and the translate-only
     * path is safe. Returns true when the wallpaper is pinned (fast path allowed). Pins (and returns false) when it is
     * not yet, or when the pin is stale (rotation / insets change) - see {@link #keepWallpaperPinned}.
     */
    public static boolean wallpaperPinnedForShift(@NonNull View root, @NonNull View wall) {
        final android.view.ViewGroup.LayoutParams lp = wall.getLayoutParams();
        if (lp == null) return false;
        // BUG FIX (wallpaper stuck short/high after the keyboard closes): the keyboard-closed height must NOT be measured
        // from the CURRENT root padding. When a keyboard close starts, the insets already say "ime hidden" but the padding
        // still reflects the OPEN keyboard, so the wallpaper used to be pinned to the keyboard-open (short) height and
        // stayed that short after the keyboard left. The root's own height does not change with the keyboard, so
        // restH = height - paddingTop - BASE bottom padding is always the keyboard-closed height.
        final Integer base = BASE_BOTTOM.get(root);
        if (base == null) return false;
        final int restH = root.getHeight() - root.getPaddingTop() - base;
        if (restH <= 0) return false;
        if (lp.height == restH) return true;                 // correctly pinned: translate-only path is safe
        // Not pinned yet / stale (rotation, nav-bar change): (re)pin, but only while the layout really is the
        // keyboard-closed one, so a pin never changes the wallpaper mid keyboard animation.
        if (root.getPaddingBottom() == base) {
            lp.height = restH;
            wall.setLayoutParams(lp);
        }
        return false;
    }

    /**
     * v1447 PERF: pins the wallpaper as soon as it is laid out (and re-pins after rotation), instead of during the FIRST
     * keyboard animation - which then had to take the slow per-frame relayout path. Call once after inflating.
     */
    public static void keepWallpaperPinned(@NonNull final View root, @androidx.annotation.Nullable final View wall) {
        if (wall == null) return;
        final Runnable sync = () -> { if (wall.getVisibility() == View.VISIBLE) wallpaperPinnedForShift(root, wall); };
        // wallpaper laid out (first show / size change): the keyboard-closed layout is the moment to pin it
        wall.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (v.getVisibility() != View.VISIBLE) return;
            v.removeCallbacks(sync);
            v.post(sync);
        });
        // a pinned (fixed-height) wallpaper does not resize with its parent, so also watch the ROOT: keyboard closed
        // (padding back to base), rotation, immersive/nav-bar change -> re-pin to the new keyboard-closed height
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (wall.getVisibility() != View.VISIBLE) return;
            wall.removeCallbacks(sync);
            wall.post(sync);
        });
    }

    /** v1447: base (keyboard-closed) bottom padding of every root registered by applyImeBottomPaddingAnimated(). */
    private static final java.util.Map<View, Integer> BASE_BOTTOM =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Integer>());

    public interface ImeShiftHost {
        /** Asked once per keyboard animation: may this animation be done by translation only? */
        boolean canShift();

        /**
         * Called every frame (and with 0 at the end). The host translates its bottom-anchored content by
         * {@code -shiftPx}; {@code shiftPx} is how far the keyboard is from the state the layout currently reflects.
         */
        void onShift(int shiftPx);
    }

    /**
     * Fast path (host != null && host.canShift()):
     *  - OPENING: layout is NOT touched while the keyboard rises; the host's content is translated up with the
     *    keyboard (RenderNode-only, no measure/layout). The final padding is applied ONCE in onEnd.
     *  - CLOSING: the final (no-keyboard) padding is applied ONCE in onStart, then the content is translated
     *    from "keyboard height" down to 0 with the keyboard.
     * Otherwise (host == null, or canShift() == false e.g. wallpaper / empty state / shimmer visible) the padding
     * simply follows the real per-frame IME inset.
     */
    public static void applyImeBottomPaddingAnimated(View root, final ImeShiftHost host) {
        if (root == null) return;
        final int baseLeft   = root.getPaddingLeft();
        final int baseTop    = root.getPaddingTop();
        final int baseRight  = root.getPaddingRight();
        final int baseBottom = root.getPaddingBottom();
        BASE_BOTTOM.put(root, baseBottom);

        ViewCompat.setWindowInsetsAnimationCallback(root,
                new WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_STOP) {

                    private boolean shiftMode;
                    private int layoutIme;   // keyboard height the CURRENT layout already reflects (shift mode only)

                    @NonNull
                    @Override
                    public WindowInsetsAnimationCompat.BoundsCompat onStart(
                            @NonNull WindowInsetsAnimationCompat animation,
                            @NonNull WindowInsetsAnimationCompat.BoundsCompat bounds) {
                        if ((animation.getTypeMask() & WindowInsetsCompat.Type.ime()) == 0) return bounds;
                        shiftMode = host != null && host.canShift();
                        if (!shiftMode) return bounds;
                        final int current = root.getPaddingBottom() - baseBottom;   // what the layout reflects now
                        WindowInsetsCompat now = ViewCompat.getRootWindowInsets(root);
                        final int target = now != null
                                ? now.getInsets(WindowInsetsCompat.Type.ime()).bottom
                                : bounds.getUpperBound().bottom;
                        if (target < current) {
                            // closing: lay out the final state once, then animate the content down
                            setBottom(target);
                            layoutIme = target;
                            host.onShift(current - target);
                        } else {
                            layoutIme = current;     // opening: keep layout, shift follows the keyboard
                            host.onShift(0);
                        }
                        return bounds;
                    }

                    @NonNull
                    @Override
                    public WindowInsetsCompat onProgress(
                            @NonNull WindowInsetsCompat insets,
                            @NonNull List<WindowInsetsAnimationCompat> runningAnimations) {
                        boolean imeRunning = false;
                        for (int i = 0; i < runningAnimations.size(); i++) {
                            if ((runningAnimations.get(i).getTypeMask() & WindowInsetsCompat.Type.ime()) != 0) {
                                imeRunning = true;
                                break;
                            }
                        }
                        if (!imeRunning) return insets;
                        final int ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
                        if (shiftMode) host.onShift(ime - layoutIme);
                        else setBottom(ime);
                        return insets;
                    }

                    @Override
                    public void onEnd(@NonNull WindowInsetsAnimationCompat animation) {
                        if ((animation.getTypeMask() & WindowInsetsCompat.Type.ime()) == 0) return;
                        WindowInsetsCompat current = ViewCompat.getRootWindowInsets(root);
                        if (current != null) {
                            setBottom(current.getInsets(WindowInsetsCompat.Type.ime()).bottom);
                        }
                        if (shiftMode) {
                            shiftMode = false;
                            host.onShift(0);    // after the final layout: translation resets, positions already match
                        }
                    }

                    private void setBottom(int imeBottom) {
                        final int want = baseBottom + imeBottom;
                        if (root.getPaddingBottom() != want) {
                            root.setPadding(baseLeft, baseTop, baseRight, want);
                        }
                    }
                });

        ViewCompat.requestApplyInsets(root);
    }
}
