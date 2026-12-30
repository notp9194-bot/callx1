package com.callx.app.chat.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;

/** Popup menu body: Back returns from a submenu, plus the shared row styling. */
public final class MenuScroll extends ScrollView {
    private final Runnable back;
    private boolean inSubmenu;
    private Object dispatcher, callback;   // Android 13+ predictive back

    public MenuScroll(Context c, Runnable back) {
        super(c);
        this.back = back;
        setFocusableInTouchMode(true);
    }

    public void setInSubmenu(boolean sub) {
        inSubmenu = sub;
        if (sub) requestFocus();
        if (Build.VERSION.SDK_INT < 33) return;
        if (sub && callback == null) {
            android.window.OnBackInvokedDispatcher d = findOnBackInvokedDispatcher();
            if (d == null) return;
            android.window.OnBackInvokedCallback cb = back::run;
            d.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb);
            dispatcher = d;
            callback = cb;
        } else if (!sub && callback != null) {
            ((android.window.OnBackInvokedDispatcher) dispatcher)
                    .unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) callback);
            callback = null;
        }
    }

    @Override public boolean dispatchKeyEventPreIme(KeyEvent e) {
        if (inSubmenu && e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP) back.run();
            return true;
        }
        return super.dispatchKeyEventPreIme(e);
    }

    public static void style(TextView row, int icon, boolean danger) {
        if (danger) row.setTextColor(0xFFE5484D);
        if (icon == 0) return;
        float d = row.getResources().getDisplayMetrics().density;
        Drawable i = row.getContext().getDrawable(icon).mutate();
        i.setTintList(ColorStateList.valueOf(row.getCurrentTextColor()));
        i.setBounds(0, 0, Math.round(22 * d), Math.round(22 * d));
        row.setCompoundDrawablesRelative(i, null, null, null);
        row.setCompoundDrawablePadding(Math.round(14 * d));
    }

    /** A vector in the middle of a view that used to show an emoji; the view type stays the same. */
    public static void center(TextView v, int icon) {
        Drawable i = v.getContext().getDrawable(icon).mutate();
        i.setTintList(ColorStateList.valueOf(v.getCurrentTextColor()));
        v.setText("");
        v.setForeground(i);
        v.setForegroundGravity(android.view.Gravity.CENTER);
    }

    /** Text with a small vector in front, sized to the text. */
    public static void label(TextView v, CharSequence text, int icon) {
        v.setText(text);
        Drawable i = v.getContext().getDrawable(icon).mutate();
        i.setTintList(ColorStateList.valueOf(v.getCurrentTextColor()));
        int size = Math.round(v.getTextSize() * 1.15f);
        i.setBounds(0, 0, size, size);
        v.setCompoundDrawablesRelative(i, null, null, null);
        v.setCompoundDrawablePadding(size / 3);
    }

    public static void slide(View v, boolean forward) {
        float d = v.getResources().getDisplayMetrics().density;
        v.setTranslationX((forward ? 40 : -40) * d);
        v.setAlpha(0.3f);
        v.animate().translationX(0).alpha(1f).setDuration(140).start();
    }
}
