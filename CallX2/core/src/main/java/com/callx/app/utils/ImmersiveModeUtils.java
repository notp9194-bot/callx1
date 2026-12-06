package com.callx.app.utils;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Color;
import android.view.View;
import android.view.Window;
import android.view.animation.OvershootInterpolator;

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
        // runtime switch (user picked another mode in the sheet): the header's padding was computed for the
        // OLD regime, so re-dispatch insets once (one pass; not done on first apply, the view isn't attached yet)
        if (last != null && last != immersive) ViewCompat.requestApplyInsets(activity.getWindow().getDecorView());
    }

    private static boolean barsAlreadyInState(Activity activity, boolean immersive) {
        WindowInsetsCompat root = ViewCompat.getRootWindowInsets(activity.getWindow().getDecorView());
        if (root == null) return false;   // not attached yet: apply for real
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

    public static void applyTopInsetPadding(View topBar) {
        if (topBar == null) return;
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
     * underneath the IME — but with a spring/overshoot bounce instead of
     * an instant jump (Feature: capsule bottom-margin spring animation on
     * keyboard open/close).
     *
     * We deliberately DON'T track the real per-frame WindowInsetsAnimation
     * curve here: on API 30+ the system already delivers a smooth (but
     * plain, non-bouncy) animation, which is what {@link #applyImeBottomPadding}
     * gives you. Instead, {@link WindowInsetsAnimationCompat.Callback#onStart}
     * is used purely as a trigger — it fires exactly once per show/hide
     * gesture and hands us the final target inset via its bounds — and we
     * drive the padding ourselves with a single {@link ValueAnimator} using
     * {@link OvershootInterpolator} for the bounce. This also works on
     * pre-R devices, where the compat shim still calls onStart once (with
     * no real per-frame animation to fight over).
     */
    public static void applyImeBottomPaddingAnimated(View root) {
        if (root == null) return;
        final int baseLeft   = root.getPaddingLeft();
        final int baseTop    = root.getPaddingTop();
        final int baseRight  = root.getPaddingRight();
        final int baseBottom = root.getPaddingBottom();
        final long SPRING_DURATION_MS = 380L;

        final ValueAnimator[] activeAnim = new ValueAnimator[1];

        ViewCompat.setWindowInsetsAnimationCallback(root,
                new WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_STOP) {

                    @NonNull
                    @Override
                    public WindowInsetsAnimationCompat.BoundsCompat onStart(
                            @NonNull WindowInsetsAnimationCompat animation,
                            @NonNull WindowInsetsAnimationCompat.BoundsCompat bounds) {

                        if ((animation.getTypeMask() & WindowInsetsCompat.Type.ime()) == 0) {
                            return bounds;
                        }

                        int startPadding  = root.getPaddingBottom();
                        // bounds.getUpperBound() is NOT "the end state" — it's
                        // always the larger (keyboard-open) inset regardless of
                        // whether the keyboard is opening or closing. Using it
                        // directly meant a CLOSING keyboard would spring the
                        // capsule's padding back up to the open height instead
                        // of down to baseline. By the time onStart fires, the
                        // window has already recalculated insets for the real
                        // target state, so read the actual target from the
                        // view's current window insets instead.
                        WindowInsetsCompat current = ViewCompat.getRootWindowInsets(root);
                        int targetImeBottom = current != null
                                ? current.getInsets(WindowInsetsCompat.Type.ime()).bottom
                                : bounds.getUpperBound().bottom;
                        int endPadding    = baseBottom + targetImeBottom;

                        if (activeAnim[0] != null && activeAnim[0].isRunning()) activeAnim[0].cancel();

                        ValueAnimator anim = ValueAnimator.ofInt(startPadding, endPadding);
                        anim.setDuration(SPRING_DURATION_MS);
                        anim.setInterpolator(new OvershootInterpolator(1.1f));
                        anim.addUpdateListener(a ->
                                root.setPadding(baseLeft, baseTop, baseRight, (int) a.getAnimatedValue()));
                        anim.start();
                        activeAnim[0] = anim;

                        return bounds;
                    }

                    @NonNull
                    @Override
                    public WindowInsetsCompat onProgress(
                            @NonNull WindowInsetsCompat insets,
                            @NonNull List<WindowInsetsAnimationCompat> runningAnimations) {
                        // Real IME progress is intentionally ignored — our own
                        // ValueAnimator (started in onStart) owns the padding
                        // for the whole gesture so it can bounce/overshoot
                        // instead of following the system's plain curve.
                        return insets;
                    }
                });

        ViewCompat.requestApplyInsets(root);
    }
}
