package com.callx.app.chat.performance;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

/**
 * Chat list with a long, soft glide: a small velocity boost on release, then our own
 * exponential deceleration run through smoothScrollBy(). No reflection.
 * Reports user flings and the launch velocity so the host can size prefetch and layers.
 */
public class FastFlingRecyclerView extends RecyclerView {

    // Cap on the *relative* boost a soft flick can get (≈+55% at v→0).
    private static final float BOOST_GAIN = 0.55f;
    // Speed (px/s) at which the boost has fallen to half its small-flick
    // value. Tuned around a typical medium flick on a ~2400px-tall 6.5"
    // display; a light "nudge" scroll sits well below this, a hard corner-
    // to-corner fling sits well above it.
    private static final float REF_VELOCITY = 6000f;

    // Exponential deceleration: speed falls by about 63% every TAU seconds, so the list keeps
    // sliding gently before it stops. Bigger TAU = longer slide, smaller = stops sooner.
    private static final float TAU_SECONDS = 0.55f;
    private static final float STOP_VELOCITY = 60f; // px/s at which the slide ends

    private int maxFlingVelocity;
    private boolean userGestureInProgress = false;
    private OnUserFlingListener flingListener;
    // v3: launch velocity of the in-flight fling, 0 while idle/dragging.
    // Read by the host LayoutManager to size its pre-layout buffer to the
    // actual glide, not a fixed worst-case constant — see javadoc point 4.
    private int lastFlingVelocityY = 0;
    private int minFlingVelocity;
    private static final float SLOW_VELOCITY = 2000f; // px/s: slow enough to start loading images
    private long glideStartMs;
    private Runnable slowedListener;
    private final Runnable slowedRunnable = () -> {
        if (getScrollState() == SCROLL_STATE_SETTLING && slowedListener != null) slowedListener.run();
    };

    /** Called once per glide, when a user fling has slowed down but not yet stopped. */
    public void setOnFlingSlowedListener(Runnable listener) {
        this.slowedListener = listener;
    }

    public interface OnUserFlingListener {
        /** Fired only when the boosted fling was triggered by a real touch release. */
        void onUserFlingStarted(int boostedVelocityY);
    }

    public FastFlingRecyclerView(Context context) {
        super(context);
        init(context);
    }

    public FastFlingRecyclerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public FastFlingRecyclerView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        init(context);
    }

    private void init(Context context) {
        maxFlingVelocity = ViewConfiguration.get(context).getScaledMaximumFlingVelocity();
        // v3: self-registered listener (public API, no reflection needed)
        // purely to clear lastFlingVelocityY the instant the glide ends —
        // keeps the field meaningful as "how fast is THIS glide" rather than
        // "how fast was the last one that ever ran".
        addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    lastFlingVelocityY = 0;
                    removeCallbacks(slowedRunnable);
                }
            }
        });
        minFlingVelocity = ViewConfiguration.get(context).getScaledMinimumFlingVelocity();
    }

    public void setOnUserFlingListener(OnUserFlingListener listener) {
        this.flingListener = listener;
    }

    /** Boosted launch velocity (px/s) of the fling currently in flight; 0 if idle/dragging. */
    public int getLastFlingVelocityY() {
        if (lastFlingVelocityY == 0) return 0;
        // current speed of the exponential glide, not the launch speed
        float t = (android.view.animation.AnimationUtils.currentAnimationTimeMillis() - glideStartMs) / 1000f;
        return Math.round(lastFlingVelocityY * (float) Math.exp(-Math.max(0f, t) / TAU_SECONDS));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            userGestureInProgress = true;
            removeCallbacks(slowedRunnable);
        }
        // super.onTouchEvent() is what may synchronously invoke fling()
        // below when this ACTION_UP is the release of a flung gesture —
        // userGestureInProgress must still be true for that call.
        boolean handled = super.onTouchEvent(e);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            userGestureInProgress = false;
        }
        return handled;
    }

    @Override
    public boolean fling(int velocityX, int velocityY) {
        boolean isUserGestureFling = userGestureInProgress;
        int boostedY = clampToMax(applyBoostCurve(velocityY));
        boolean handled = startGlide(boostedY);
        if (handled) {
            lastFlingVelocityY = boostedY;
            glideStartMs = android.view.animation.AnimationUtils.currentAnimationTimeMillis();
            removeCallbacks(slowedRunnable);
            if (isUserGestureFling && flingListener != null) {
                flingListener.onUserFlingStarted(boostedY);
            }
            if (isUserGestureFling) {
                float ratio = Math.abs((float) boostedY) / SLOW_VELOCITY;
                long delayMs = ratio > 1f ? (long) (TAU_SECONDS * Math.log(ratio) * 1000) : 0L;
                postDelayed(slowedRunnable, delayMs);
            }
        }
        return handled;
    }

    /** Own fling: smoothScrollBy keeps RecyclerView's scroll states, prefetch and touch-to-stop. */
    private boolean startGlide(int velocityY) {
        float speed = Math.abs((float) velocityY);
        LayoutManager lm = getLayoutManager();
        if (speed < minFlingVelocity || lm == null || !lm.canScrollVertically()
                || !canScrollVertically(velocityY > 0 ? 1 : -1)) {
            return false;
        }
        final float k = Math.max(2f, (float) Math.log(speed / STOP_VELOCITY));
        final float norm = 1f - (float) Math.exp(-k);
        int distance = Math.round(velocityY * TAU_SECONDS * norm);
        int durationMs = Math.round(k * TAU_SECONDS * 1000f);
        // Starts at the finger's speed and decays smoothly to the end.
        smoothScrollBy(0, distance, p -> (1f - (float) Math.exp(-k * p)) / norm, durationMs);
        return true;
    }

    /** Diminishing-gain boost: soft flicks get relatively more than hard ones. */
    private int applyBoostCurve(int v) {
        float absV = Math.abs((float) v);
        float boosted = v + (BOOST_GAIN * v) / (1f + absV / REF_VELOCITY);
        return (int) boosted;
    }

    private int clampToMax(int velocity) {
        if (velocity > maxFlingVelocity) return maxFlingVelocity;
        if (velocity < -maxFlingVelocity) return -maxFlingVelocity;
        return velocity;
    }
}
