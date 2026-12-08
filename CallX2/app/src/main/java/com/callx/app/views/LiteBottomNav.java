package com.callx.app.views;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.util.SparseArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.DrawableRes;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;

import com.callx.app.R;

/**
 * v1162: lightweight replacement for Material BottomNavigationView (4 fixed tabs).
 * No indicator / label animations, no BadgeDrawable, no menu inflation: a tap = 3 property flips
 * (pill background, icon drawable + tint, label colour). Same public contract MainActivity used:
 * setSelectedItemId / getSelectedItemId (fires the listener like Material), item selected/reselected
 * listeners, per-tab badge, per-tab icon override (Reels avatar).
 */
public class LiteBottomNav extends LinearLayout {

    public interface OnSelected   { boolean onSelected(int itemId); }
    public interface OnReselected { void onReselected(int itemId); }

    private static final class Item {
        int id;
        View root;
        FrameLayout pill;
        ImageView icon;
        TextView label;
        TextView badge;
        @DrawableRes int iconOn, iconOff;
        Drawable override;      // e.g. Reels avatar: drawn as-is, never tinted
        Drawable neonSelected, neonIdle;
        Drawable dOn, dOff;     // v1170: pre-resolved vector drawables (idle preload) -> no XML inflate on first tap
        String badgeText;
        // v1194: last-applied state, so render() only touches a View property when it really changes
        Drawable pillBg;                 // this tab's own pill (built once, reused on every select)
        int lastColor; boolean colorSet;
        ColorStateList lastTint; boolean tintSet;
        int shownRes;                    // res id currently inflated into the icon when no cached drawable exists yet
    }

    private final SparseArray<Item> items = new SparseArray<>(4);
    private final int[] order = new int[4];
    private int count = 0;
    private int selectedId = View.NO_ID;
    private OnSelected selectedListener;
    private OnReselected reselectedListener;

    private final int colActive, colInactive;
    private boolean neon;
    private int neonOn, neonOff;
    private ColorStateList neonTintOn, neonTintOff;
    private Drawable plainBackground;
    private Drawable neonBar;      // v1193: built once, reused on every Chats<->other switch
    private boolean neonReady;     // v1193: colours/tints + per-item drawables built once
    private final Drawable.ConstantState pillState;
    private final ColorStateList tintActive, tintInactive;
    private final int dp;

    public LiteBottomNav(Context c) { this(c, null); }

    public LiteBottomNav(Context c, @Nullable AttributeSet a) {
        super(c, a);
        setOrientation(HORIZONTAL);
        dp = Math.round(getResources().getDisplayMetrics().density);
        colActive = ContextCompat.getColor(c, R.color.nav_active);
        colInactive = ContextCompat.getColor(c, R.color.nav_inactive);
        tintActive = ColorStateList.valueOf(colActive);
        tintInactive = ColorStateList.valueOf(colInactive);
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(ContextCompat.getColor(c, R.color.nav_indicator));
        pill.setCornerRadius(16 * dp);
        pillState = pill.getConstantState();
    }

    /** Adds a tab. Call once per tab, in display order, right after inflate. */
    public void addItem(int id, int labelRes, @DrawableRes int iconOffRes, @DrawableRes int iconOnRes) {
        if (count >= order.length) return;
        final Context c = getContext();
        final Item it = new Item();
        it.id = id; it.iconOff = iconOffRes; it.iconOn = iconOnRes;

        LinearLayout root = new LinearLayout(c);
        root.setOrientation(VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setId(id);
        root.setClickable(true);
        root.setFocusable(true);
        TypedValue tv = new TypedValue();
        if (c.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true))
            root.setBackgroundResource(tv.resourceId);
        root.setContentDescription(c.getString(labelRes));
        root.setOnClickListener(v -> onItemClick(id));

        FrameLayout pill = new FrameLayout(c);
        it.pill = pill;
        ImageView icon = new ImageView(c);
        icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(24 * dp, 24 * dp, Gravity.CENTER);
        pill.addView(icon, ilp);
        it.icon = icon;

        TextView badge = new TextView(c);
        badge.setTextColor(0xFFFFFFFF);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        badge.setGravity(Gravity.CENTER);
        badge.setIncludeFontPadding(false);
        badge.setMinWidth(16 * dp);
        badge.setMinHeight(16 * dp);
        badge.setPadding(4 * dp, 0, 4 * dp, 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(com.callx.app.ui.NeonTheme.ON ? com.callx.app.ui.NeonTheme.BADGE_COLOR : ContextCompat.getColor(c, R.color.nav_badge));
        bg.setCornerRadius(999 * dp);
        badge.setBackground(bg);
        badge.setVisibility(INVISIBLE);   // INVISIBLE: toggling never relayouts
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        blp.topMargin = 0; blp.setMarginEnd(4 * dp);
        pill.addView(badge, blp);
        it.badge = badge;

        root.addView(pill, new LinearLayout.LayoutParams(64 * dp, 32 * dp));

        TextView label = new TextView(c);
        label.setText(labelRes);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        label.setMaxLines(1);
        label.setIncludeFontPadding(false);
        label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = 4 * dp;
        root.addView(label, llp);
        it.label = label;
        it.root = root;

        addView(root, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        items.put(id, it);
        order[count++] = id;
        if (count == order.length) scheduleIconPreload();
        render(it, false);
        if (selectedId == View.NO_ID) {           // first tab starts selected (listener not set yet)
            selectedId = id;
            render(it, true);
        }
    }

    /** v1170: once all tabs exist and the main thread is idle, resolve every tab's on/off vector once, so the first tap
     *  on each tab swaps an already-inflated drawable (setImageResource would inflate the vector XML on that tap). */
    private void scheduleIconPreload() {
        android.os.Looper.myQueue().addIdleHandler(() -> {
            try {
                final Context c = getContext();
                for (int i = 0; i < count; i++) {
                    final Item it = items.get(order[i]);
                    if (it == null) continue;
                    if (it.dOn == null)  it.dOn  = ContextCompat.getDrawable(c, it.iconOn);
                    if (it.dOff == null) it.dOff = ContextCompat.getDrawable(c, it.iconOff);
                }
            } catch (Throwable ignored) { }
            return false;
        });
    }

    private void onItemClick(int id) {
        if (id == selectedId) {
            if (reselectedListener != null) reselectedListener.onReselected(id);
        } else {
            setSelectedItemId(id);
        }
    }

    /** Same contract as Material: updates the UI, then fires the selected listener. */
    public void setSelectedItemId(int id) {
        if (id == selectedId) return;
        Item next = items.get(id);
        if (next == null) return;
        Item prev = items.get(selectedId);
        selectedId = id;
        if (prev != null) render(prev, false);
        render(next, true);
        if (selectedListener != null) selectedListener.onSelected(id);
    }

    public int getSelectedItemId() { return selectedId; }

    public void setOnItemSelectedListener(@Nullable OnSelected l) { selectedListener = l; }
    public void setOnItemReselectedListener(@Nullable OnReselected l) { reselectedListener = l; }

    /** Draws this drawable as-is (no tint, same for both states) — Reels avatar. */
    public void setIconOverride(int id, @Nullable Drawable d) {
        Item it = items.get(id);
        if (it == null) return;
        it.override = d;
        render(it, id == selectedId);
    }

    /** count <= 0 hides the badge. Text and visibility are only touched when they change. */
    public void setBadge(int id, int n) {
        Item it = items.get(id);
        if (it == null) return;
        if (n <= 0) {
            if (it.badge.getVisibility() != INVISIBLE) it.badge.setVisibility(INVISIBLE);
            it.badgeText = null;
            return;
        }
        String t = com.callx.app.ui.BadgeLabels.of(n);
        if (t != it.badgeText) { it.badgeText = t; it.badge.setText(t); }
        if (it.badge.getVisibility() != VISIBLE) it.badge.setVisibility(VISIBLE);
    }

    /** Floating dark pill with a green glow on the selected tab (Chats tab look). Height is unchanged. */
    public void setNeon(boolean on) {
        if (on == neon) return;
        neon = on;
        if (on) {
            ensureNeon();
            plainBackground = getBackground();
            setBackground(neonBar);
            setPadding(9 * dp, 0, 9 * dp, 4 * dp);
        } else {
            setBackground(plainBackground);
            setPadding(0, 0, 0, 0);
        }
        for (int i = 0; i < count; i++) {
            Item it = items.get(order[i]);
            render(it, it.id == selectedId);
        }
    }

    /** v1193: one-time build of the neon bar, tints and every item's selected/idle background. */
    private void ensureNeon() {
        if (!neonReady) {
            final Context c = getContext();
            neonOn = c.getColor(com.callx.app.core.R.color.neon_accent);
            neonOff = c.getColor(com.callx.app.core.R.color.neon_text);
            neonTintOn = ColorStateList.valueOf(neonOn);
            neonTintOff = ColorStateList.valueOf(neonOff);
            // v1195: baked once per size (shared bitmap) instead of a stroked rounded GradientDrawable
            neonBar = new android.graphics.drawable.InsetDrawable(com.callx.app.ui.NeonDrawables.navBar(c), 9 * dp, 0, 9 * dp, 4 * dp);
            neonReady = true;
        }
        for (int i = 0; i < count; i++) buildNeonItem(items.get(order[i]));
    }

    private void buildNeonItem(Item it) {
        if (it == null) return;
        if (it.neonSelected == null) {
            it.neonSelected = com.callx.app.ui.NeonDrawables.navSelected(getContext());
        }
        if (it.neonIdle == null) {
            TypedValue tv = new TypedValue();
            if (getContext().getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true))
                it.neonIdle = getContext().getDrawable(tv.resourceId);
        }
    }

    private void renderNeonRoot(Item it, boolean selected) {
        if (!neon) return;   // default theme keeps its own item backgrounds
        if (it.neonSelected == null || it.neonIdle == null) buildNeonItem(it);
        final Drawable want = selected ? it.neonSelected : it.neonIdle;
        if (it.root.getBackground() != want) it.root.setBackground(want);
    }

    private void render(Item it, boolean selected) {
        renderNeonRoot(it, selected);
        final int color = neon ? (selected ? neonOn : neonOff) : (selected ? colActive : colInactive);
        final Drawable wantPill;
        if (selected && !neon) {
            if (it.pillBg == null) it.pillBg = pillState.newDrawable();
            wantPill = it.pillBg;
        } else {
            wantPill = null;
        }
        if (it.pill.getBackground() != wantPill) it.pill.setBackground(wantPill);
        if (!it.colorSet || it.lastColor != color) {
            it.lastColor = color; it.colorSet = true;
            it.label.setTextColor(color);
        }
        if (it.root.isSelected() != selected) it.root.setSelected(selected);
        final ColorStateList wantTint;
        if (it.override != null) {
            if (it.icon.getDrawable() != it.override) it.icon.setImageDrawable(it.override);
            it.shownRes = 0;
            wantTint = null;
        } else {
            final Drawable cached = selected ? it.dOn : it.dOff;
            if (cached != null) {
                if (it.icon.getDrawable() != cached) it.icon.setImageDrawable(cached);
                it.shownRes = 0;
            } else {
                final int res = selected ? it.iconOn : it.iconOff;
                if (it.shownRes != res || it.icon.getDrawable() == null) {
                    it.icon.setImageResource(res);
                    it.shownRes = res;
                }
            }
            wantTint = neon ? (selected ? neonTintOn : neonTintOff) : selected ? tintActive : tintInactive;
        }
        if (!it.tintSet || it.lastTint != wantTint) {
            it.lastTint = wantTint; it.tintSet = true;
            ImageViewCompat.setImageTintList(it.icon, wantTint);
        }
    }
}
