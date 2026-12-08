package com.callx.app.chatlist;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * v1099 — one Chats-tab filter chip (All / Unread / Groups / Archived), built in code.
 *
 * Replaces LayoutInflater.inflate(item_chat_filter_chip) x4 per Chats screen build. The XML <TextView> was
 * swapped by AppCompat's inflater for an AppCompatTextView (background/tint/text/auto-size helpers + several
 * obtainStyledAttributes per chip); this is a plain framework TextView:
 *  - no XML parse, no AppCompat helpers, no style resolution; paddings/margins/height are px values computed ONCE
 *    per density (static) and every chip shares the same sizes;
 *  - filter mode lives in a final int field (was Integer tag + instanceof/unboxing on every click and refresh);
 *  - hasOverlappingRendering() = false (single draw pass, no offscreen layer when alpha/animations touch it);
 *  - background = selector bg_chat_chip (state_selected flips it; resource cache shares the ConstantStates),
 *    text colour = ColorStateList chat_chip_text -> theme-aware (see v1098), setSelected() is a no-op when unchanged.
 */
final class ChatFilterChipView extends TextView {

    final int mode;

    // sizes in px, resolved once per density
    private static int sDensityKey = -1;
    private static int sHeightPx, sPadPx, sMarginPx;

    ChatFilterChipView(@NonNull Context c, int mode, @NonNull CharSequence label) {
        super(c);
        this.mode = mode;
        ensureSizes(c);
        setLayoutParams(newLayoutParams());
        setPadding(sPadPx, 0, sPadPx, 0);
        setGravity(Gravity.CENTER);
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        if (com.callx.app.ui.NeonTheme.ON) {
        setTextColor(neonText(c.getColor(com.callx.app.core.R.color.neon_text)));
        final int icon = mode == ChatsFragment.FILTER_UNREAD ? R.drawable.dot_chip_unread
                : mode == ChatsFragment.FILTER_ARCHIVED ? 0 : R.drawable.ic_chip_people;
        if (icon != 0) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(chipIcon(c, icon), null, null, null);
            setCompoundDrawableTintList(mode == ChatsFragment.FILTER_UNREAD ? null : getTextColors());
            setCompoundDrawablePadding(Math.round(8f * c.getResources().getDisplayMetrics().density));
        }
        } else {
        setTextColor(com.callx.app.ui.DefaultDrawables.csl(c, R.color.chat_chip_text));   // parsed once
        }
        setMaxLines(1);
        setEllipsize(android.text.TextUtils.TruncateAt.END);
        setClickable(true);
        setFocusable(true);
        if (com.callx.app.ui.NeonTheme.ON) setBackground(com.callx.app.ui.NeonDrawables.chip(c));
        else setBackground(com.callx.app.ui.DefaultDrawables.res(c, R.drawable.bg_chat_chip));   // selector parsed once, shared state
        setText(label);
    }

    // v1197: vector icon is parsed once per (resource, uiMode); each chip gets a cheap ConstantState clone.
    private static final android.util.SparseArray<android.graphics.drawable.Drawable.ConstantState> sIcons = new android.util.SparseArray<>();
    private static int sIconUiMode = -1;

    private static android.graphics.drawable.Drawable chipIcon(Context c, int res) {
        final int ui = c.getResources().getConfiguration().uiMode;
        if (ui != sIconUiMode) { sIcons.clear(); sIconUiMode = ui; }
        android.graphics.drawable.Drawable.ConstantState cs = sIcons.get(res);
        if (cs == null) {
            final android.graphics.drawable.Drawable d = ContextCompat.getDrawable(c, res);
            if (d == null) return null;
            cs = d.getConstantState();
            if (cs == null) return d;
            sIcons.put(res, cs);
        }
        return cs.newDrawable(c.getResources()).mutate();
    }

    private static android.content.res.ColorStateList sNeonText;
    private static int sNeonTextColor;

    /** Shared by all chips; rebuilt only when the palette changes. UI thread only. */
    private static android.content.res.ColorStateList neonText(int idle) {
        if (sNeonText == null || sNeonTextColor != idle) {
            sNeonTextColor = idle;
            sNeonText = new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_selected}, {}}, new int[]{0xFFFFFFFF, idle});
        }
        return sNeonText;
    }

    private static synchronized void ensureSizes(Context c) {
        final float d = c.getResources().getDisplayMetrics().density;
        final int key = Math.round(d * 100f);
        if (sDensityKey == key) return;
        sHeightPx = Math.round((com.callx.app.ui.NeonTheme.ON ? 35f : 30f) * d);
        sPadPx = Math.round((com.callx.app.ui.NeonTheme.ON ? 16f : 12f) * d);
        sMarginPx = Math.round(4f * d);
        sDensityKey = key;
    }

    private static LinearLayout.LayoutParams newLayoutParams() {
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, sHeightPx);
        lp.setMargins(sMarginPx, 0, sMarginPx, 0);   // start/end margins were symmetric (6dp / 6dp)
        lp.setMarginStart(sMarginPx);
        lp.setMarginEnd(sMarginPx);
        return lp;
    }

    @Override
    public boolean hasOverlappingRendering() { return false; }
}
