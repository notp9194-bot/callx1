package com.callx.app.conversation;

import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ImageSpan;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * Status icons for the legacy (non-canvas) rows: same shape as the canvas tick instead of the
 * device-dependent text glyphs. Cached per icon / colour / size, so a rebind allocates nothing new.
 * Main thread only.
 */
final class StatusGlyphs {

    static final int SENT = 0, DOUBLE = 1, PENDING = 2, FAILED = 3;

    private static final int[] RES = {
            R.drawable.ic_msg_tick_sent, R.drawable.ic_msg_tick_double,
            R.drawable.ic_msg_tick_pending, R.drawable.ic_msg_tick_failed};
    private static final String[] LABEL = {"Sent", "Delivered", "Sending", "Not sent. Tap to retry"};
    private static final android.util.LruCache<String, CharSequence> CACHE = new android.util.LruCache<>(16);

    private StatusGlyphs() { }

    static void show(TextView tv, int kind, int color) {
        final int h = Math.round(12f * tv.getResources().getDisplayMetrics().density);   // = canvas TICK_SIZE_DP
        final String key = kind + ":" + color + ":" + h;
        CharSequence cs = CACHE.get(key);
        if (cs == null) {
            final Drawable d = ContextCompat.getDrawable(tv.getContext(), RES[kind]).mutate();
            d.setTint(color);
            d.setBounds(0, 0, Math.round(h * d.getIntrinsicWidth() / (float) d.getIntrinsicHeight()), h);
            final SpannableString s = new SpannableString(" ");
            s.setSpan(new ImageSpan(d, ImageSpan.ALIGN_BASELINE), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            CACHE.put(key, cs = s);
        }
        tv.setText(cs);
        tv.setContentDescription(LABEL[kind]);
    }
}
