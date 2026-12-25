package com.callx.app.utils;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * Long-press, then drag: up = brightness; on a video, a drag that starts downwards = volume.
 * The first direction picks what is adjusted, then the value follows the finger both ways.
 * Needs no permission and no network; idle cost is one posted Runnable per touch.
 * Brightness applies to this window only, so it resets when the viewer closes.
 */
public final class HoldDragAdjuster {

    public interface Sink { boolean dispatch(MotionEvent ev); }

    public interface Host {
        boolean enabled();
        boolean isVideo();
        /** Held and released without dragging. */
        void onPlainLongPress();
    }

    private static final int NONE = 0, BRIGHTNESS = 1, VOLUME = 2;

    private final Window window;
    private final Host host;
    private final int slop;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private float downX, downY, anchorY, startValue;
    private int viewHeight = 1, mode = NONE;
    private boolean armed, swallow;
    private Sink sink;
    private TextView label;
    // Cached so a drag only calls into the system when the value really changes.
    private AudioManager audioManager;
    private int maxVolume = 1, lastStep = -1, lastPercent = -1;

    public HoldDragAdjuster(Window window, Host host) {
        this.window = window;
        this.host = host;
        this.slop = ViewConfiguration.get(window.getContext()).getScaledTouchSlop();
    }

    private final Runnable arm = this::onHeld;

    private void onHeld() {
        armed = true;
        swallow = true;
        // Cancel scrolling, swipe-to-close, tap and the child's own long press.
        MotionEvent cancel = MotionEvent.obtain(0, android.os.SystemClock.uptimeMillis(),
                MotionEvent.ACTION_CANCEL, downX, downY, 0);
        sink.dispatch(cancel);
        cancel.recycle();
        window.getDecorView().performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    }

    public boolean dispatch(MotionEvent ev, Sink next) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                reset();
                swallow = false;
                sink = next;
                downX = ev.getX();
                downY = ev.getY();
                viewHeight = Math.max(1, window.getDecorView().getHeight());
                // Leave the top bar and the bottom controls / seek bar alone.
                if (host.enabled() && downY > viewHeight * 0.12f && downY < viewHeight * 0.82f) {
                    handler.postDelayed(arm, ViewConfiguration.getLongPressTimeout());
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (!armed) handler.removeCallbacks(arm);   // pinch zoom
                break;
            case MotionEvent.ACTION_MOVE:
                if (armed) { drag(ev.getY()); return true; }
                if (Math.abs(ev.getX() - downX) > slop || Math.abs(ev.getY() - downY) > slop) {
                    handler.removeCallbacks(arm);
                }
                break;
            case MotionEvent.ACTION_UP:
                if (armed && mode == NONE) host.onPlainLongPress();
                // fall through
            case MotionEvent.ACTION_CANCEL: {
                final boolean consumed = swallow;
                reset();
                swallow = false;
                if (consumed) return true;
                break;
            }
            default:
                break;
        }
        return swallow || next.dispatch(ev);
    }

    private void reset() {
        handler.removeCallbacks(arm);
        armed = false;
        mode = NONE;
        if (label != null) label.setVisibility(View.GONE);
    }

    private void drag(float y) {
        if (mode == NONE) {
            if (Math.abs(y - downY) <= slop) return;
            mode = (y > downY && host.isVideo()) ? VOLUME : BRIGHTNESS;
            anchorY = y;
            lastStep = -1;
            lastPercent = -1;
            startValue = mode == VOLUME ? volume() : brightness();
        }
        final float moved = (mode == VOLUME ? y - anchorY : anchorY - y) / (viewHeight * 0.5f);
        final float value = Math.max(0f, Math.min(1f, startValue + moved));
        final int percent = Math.round(value * 100);
        if (mode == VOLUME) setVolume(value);   // skips itself until the volume step changes
        if (percent == lastPercent) return;
        lastPercent = percent;
        if (mode == BRIGHTNESS) setBrightness(Math.max(0.02f, value));
        show((mode == VOLUME ? "Volume " : "Brightness ") + percent + "%");
    }

    private float brightness() {
        float b = window.getAttributes().screenBrightness;
        if (b >= 0f) return b;
        return Math.min(1f, Settings.System.getInt(window.getContext().getContentResolver(),
                Settings.System.SCREEN_BRIGHTNESS, 128) / 255f);
    }

    private void setBrightness(float value) {
        WindowManager.LayoutParams lp = window.getAttributes();
        lp.screenBrightness = value;
        window.setAttributes(lp);
    }

    private AudioManager audio() {
        if (audioManager == null) {
            audioManager = (AudioManager) window.getContext().getSystemService(Context.AUDIO_SERVICE);
            maxVolume = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        }
        return audioManager;
    }

    private float volume() {
        AudioManager a = audio();
        return a.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) maxVolume;
    }

    private void setVolume(float value) {
        final int step = Math.round(value * maxVolume);
        if (step == lastStep) return;
        lastStep = step;
        try {
            audio().setStreamVolume(AudioManager.STREAM_MUSIC, step, 0);
        } catch (SecurityException ignored) {
            // Do Not Disturb can block volume changes.
        }
    }

    private void show(String text) {
        if (label == null) {
            Context ctx = window.getContext();
            float dp = ctx.getResources().getDisplayMetrics().density;
            label = new TextView(ctx);
            label.setTextColor(Color.WHITE);
            label.setTextSize(15);
            label.setPadding((int) (18 * dp), (int) (10 * dp), (int) (18 * dp), (int) (10 * dp));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xB3000000);
            bg.setCornerRadius(22 * dp);
            label.setBackground(bg);
            ((ViewGroup) window.getDecorView()).addView(label, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        }
        label.setText(text);
        label.setVisibility(View.VISIBLE);
    }
}
