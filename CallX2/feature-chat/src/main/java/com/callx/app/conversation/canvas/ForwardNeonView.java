package com.callx.app.conversation.canvas;

import android.content.Context;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.widget.ImageButton;

import com.callx.app.ui.NeonExec;

/**
 * Legacy (View-based bubble) quick-forward button. Draws the exact same neon
 * animation as the canvas bubble by reusing {@link ForwardNeonButton}.
 * Extends ImageButton so it stays a drop-in replacement for the old layout tag.
 *
 * Usage: setOnClickListener(v -> view.play(() -> doForward()));
 * The action fires at ForwardNeonButton.ACTION_AT_MS (= end of the animation); extra taps while playing
 * are ignored; animation + pending action are cancelled on detach / cancel().
 */
public class ForwardNeonView extends ImageButton {

    private ForwardNeonButton neon;          // v1193: lazy — only built when the animation actually plays
    private android.graphics.Bitmap idleBmp; // v1193: shared static idle bitmap, re-resolved only on size/theme change
    private float idleSize = -1f;
    private boolean idleDark;
    private long animStart = -1L;
    private boolean darkCached = true;   // refreshed on attach / config change
    private Runnable pendingAction;
    private final Runnable fire = new Runnable() {
        @Override public void run() {
            Runnable a = pendingAction;
            pendingAction = null;
            if (a != null) a.run();
        }
    };

    public ForwardNeonView(Context c) { super(c); init(); }
    public ForwardNeonView(Context c, AttributeSet a) { super(c, a); init(); }
    public ForwardNeonView(Context c, AttributeSet a, int d) { super(c, a, d); init(); }

    private static final String PREF = "fwd_neon_size";
    private static float sPersisted = -1f;

    // v1206: uiMode -> dark flag cached process-wide (attach / config change only compare one int).
    private static int sUiMode = -1;
    private static boolean sDark;

    private static boolean isDark(Context c) {
        final int ui = c.getResources().getConfiguration().uiMode;
        if (ui != sUiMode) {
            sDark = (ui & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            sUiMode = ui;
        }
        return sDark;
    }

    /** v1194: call from Application.onCreate. Bakes the idle bitmaps (dark + light) for the size the button had on the
     *  last run, on a background thread, so the first chat open draws it with zero raster work. */
    public static void prewarm(final Context app) {
        // v1376: size comes from the canvas button formula (same 46dp the layout resolves to), not only from a
        // SharedPreferences value that does not exist on a fresh install.
        final float canvasSize = MessageBubbleCanvasView.FORWARD_BTN_SIZE_DP
                * app.getResources().getDisplayMetrics().density;
        NeonExec.io().execute(() -> {
            try {
                ForwardNeonButton.shared();
                ForwardNeonButton.staticBitmap(canvasSize, true);
                ForwardNeonButton.staticBitmap(canvasSize, false);
                final float size = app.getSharedPreferences(PREF, 0).getFloat("s", -1f);
                if (size <= 0f) return;
                sPersisted = size;
                if (Math.round(size * 10f) == Math.round(canvasSize * 10f)) return;   // already warmed
                ForwardNeonButton.staticBitmap(size, true);
                ForwardNeonButton.staticBitmap(size, false);
            } catch (Throwable ignored) { }
        });
    }

    private void persistSize(float size) {
        if (size == sPersisted) return;
        sPersisted = size;
        final Context app = getContext().getApplicationContext();
        if (app == null) return;
        NeonExec.io().execute(() -> {
            try { app.getSharedPreferences(PREF, 0).edit().putFloat("s", size).apply(); }
            catch (Throwable ignored) { }
        });
    }

    private void init() {
        setBackground(null);
        setContentDescription("Forward");
    }

    /** Play the animation, then run {@code action} at ACTION_AT_MS. */
    public void play(Runnable action) {
        if (animStart >= 0 || pendingAction != null) return;   // already running (or waiting to fire at the end)
        if (ForwardNeonButton.motionReduced(getContext())) {
            if (action != null) action.run();             // animations off: act now
            return;
        }
        pendingAction = action;
        animStart = SystemClock.uptimeMillis();
        removeCallbacks(fire);
        postDelayed(fire, ForwardNeonButton.ACTION_AT_MS);
        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
        postInvalidateOnAnimation();
    }

    /** Stop animation and drop the pending action (rebind / recycle). */
    public void cancel() {
        removeCallbacks(fire);
        pendingAction = null;
        if (animStart >= 0) { animStart = -1L; invalidate(); }
    }

    @Override
    public void setPressed(boolean pressed) {
        boolean changed = pressed != isPressed();
        super.setPressed(pressed);
        if (changed) invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final float size = Math.min(getWidth() - getPaddingLeft() - getPaddingRight(),
                getHeight() - getPaddingTop() - getPaddingBottom());
        if (size <= 0f) return;
        final float left = getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight() - size) / 2f;
        final float top  = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom() - size) / 2f;
        final boolean dark = darkCached;

        long el = -1L;
        if (animStart >= 0) {
            el = SystemClock.uptimeMillis() - animStart;
            if (el >= ForwardNeonButton.DURATION_MS) { animStart = -1L; el = -1L; }
        }
        final boolean pressedLook = isPressed() && el < 0;
        if (pressedLook) {
            canvas.save();
            canvas.scale(0.88f, 0.88f, getWidth() / 2f, getHeight() / 2f);
        }
        if (el < 0) {
            // idle / pressed: one drawBitmap of the shared cached raster (no path, no paint work)
            if (idleBmp == null || idleSize != size || idleDark != dark) {
                idleBmp = ForwardNeonButton.staticBitmap(size, dark);
                idleSize = size; idleDark = dark;
                persistSize(size);
            }
            canvas.drawBitmap(idleBmp, left, top, null);
        } else {
            if (neon == null) neon = ForwardNeonButton.shared();   // v1376: shared painter
            neon.draw(canvas, left, top, size, el, dark);
        }
        if (pressedLook) canvas.restore();
        if (el >= 0) postInvalidateOnAnimation();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        darkCached = isDark(getContext());
    }

    @Override
    protected void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        darkCached = isDark(getContext());
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        cancel();
        super.onDetachedFromWindow();
    }
}
