package com.callx.app.chat.performance;

import android.view.View;

import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;

/**
 * SwipeOptimizer — small helpers for the swipe-reply row.
 * springBack() now settles a displaced row with a SpringAnimation (damping 0.7); a row that is
 * already at rest (the normal case: the gesture engine has animated it home) costs nothing.
 */
public final class SwipeOptimizer {

    private SwipeOptimizer() {}

    public static void setTranslationXSafe(View view, float dx) {
        view.setTranslationX(dx);
    }

    /** Spring a displaced row back to 0. No-op when it is already at rest. */
    public static void springBack(final View view) {
        if (view.getTranslationX() == 0f) return;
        if (!view.isAttachedToWindow()) { view.setTranslationX(0f); return; }
        final SpringAnimation a = new SpringAnimation(view, DynamicAnimation.TRANSLATION_X, 0f);
        a.getSpring().setDampingRatio(0.7f).setStiffness(SpringForce.STIFFNESS_MEDIUM);
        a.setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_PIXELS);
        a.addEndListener((anim, canceled, value, velocity) -> view.setTranslationX(0f));
        a.start();
    }

    public static void disableChangeAnimations(RecyclerView rv) {
        RecyclerView.ItemAnimator animator = rv.getItemAnimator();
        if (animator instanceof SimpleItemAnimator) {
            ((SimpleItemAnimator) animator).setSupportsChangeAnimations(false);
        }
    }

    /** Kept for other callers; the swipe handler itself no longer uses a layer. */
    public static void enableHardwareLayer(View v) {
        v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
    }

    public static void clearHardwareLayer(View v) {
        v.setLayerType(View.LAYER_TYPE_NONE, null);
    }
}
