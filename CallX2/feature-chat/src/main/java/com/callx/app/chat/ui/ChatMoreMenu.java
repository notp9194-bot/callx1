package com.callx.app.chat.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * v942 — the chat "⋮" (3-dot) menu, built ONCE and re-shown instantly.
 *
 * Why not android.widget.PopupMenu: every tap used to inflate chat_menu.xml (or add 12 items by hand),
 * build a MenuBuilder + MenuPopupHelper + a ListView, and MenuPopup then measures EVERY row's view just to
 * find the widest one — all on the main thread, all again on each tap, with a first-use emoji-font load on
 * top. This menu is a fixed-width {@link PopupWindow} around a plain ScrollView/LinearLayout of TextViews:
 *   • built once (idle-time, see the host activity) and reused for the life of the screen;
 *   • measured once (fixed width => no per-row width pass); re-measured only when a row's visibility changes;
 *   • show() = one showAsDropDown() call, zero allocation, zero inflation;
 *   • row/ripple/colour objects created once; theme colours come from the same sheet_* tokens as the sheets.
 *
 * Rows are plain (id, title) pairs, so the host keeps ONE action handler keyed by the same R.id values the
 * old menu used.
 */
public final class ChatMoreMenu {

    public interface Listener { void onItem(int id); }

    private static final class Row {
        final int id;
        final TextView tv;
        Group parent;
        boolean hidden;
        int icon;       // loaded on first show
        boolean danger;
        Row(int id, TextView tv) { this.id = id; this.tv = tv; }
    }

    private static final class Group {
        Group parent;
        TextView header, back;
        int icon;
    }

    private final ArrayList<Group> groups = new ArrayList<>(4);
    private Group open;   // null = first level
    private LinearLayout list;
    private final View anchor;
    private final Listener listener;
    private PopupWindow popup;
    private final MenuScroll scroll;
    private final ArrayList<Row> rows = new ArrayList<>(16);
    private final int widthPx, maxHeightPx, yOffPx;
    private boolean dirty = true;

    public ChatMoreMenu(@NonNull Context ctx, @NonNull View anchor,
                        @NonNull int[] ids, @NonNull String[] titles, @NonNull Listener listener) {
        this.anchor = anchor;
        this.listener = listener;
        final float d = ctx.getResources().getDisplayMetrics().density;
        final int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        final int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        widthPx = Math.min(Math.round(236f * d), screenW - Math.round(24f * d));
        maxHeightPx = Math.round(screenH * 0.72f);
        yOffPx = -Math.round(4f * d);

        final int text = ContextCompat.getColor(ctx, com.callx.app.core.R.color.sheet_text_primary);
        final int bg = ContextCompat.getColor(ctx, com.callx.app.core.R.color.sheet_grad_end);

        list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, Math.round(8f * d), 0, Math.round(8f * d));   // keeps ripples off the rounded corners

        final int padH = Math.round(18f * d), padV = Math.round(13f * d);
        final ColorStateList rippleColor = ColorStateList.valueOf(0x22808080);
        // v1062 PERF: ONE RippleDrawable (+ its ColorDrawable mask) is built; every row gets a cheap
        // newDrawable() clone off the shared ConstantState instead of 17 x (Ripple + ColorDrawable).
        final RippleDrawable rippleProto = new RippleDrawable(rippleColor, null, new ColorDrawable(Color.WHITE));
        final Drawable.ConstantState rippleState = rippleProto.getConstantState();
        // v1062 PERF: ONE click listener for all rows (row id travels in the view tag) instead of 17 lambdas.
        final View.OnClickListener rowClick = v -> {
            this.popup.dismiss();          // `this.` — popup is a blank final assigned below the loop
            this.listener.onItem((Integer) v.getTag());
        };
        for (int i = 0; i < ids.length; i++) {
            final int id = ids[i];
            final TextView tv = new TextView(ctx);
            tv.setText(titles[i]);
            tv.setTextSize(15f);
            tv.setTextColor(text);
            tv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setPadding(padH, padV, padH, padV);
            tv.setMinHeight(Math.round(46f * d));
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setBackground(rippleState != null ? rippleState.newDrawable(ctx.getResources()) : rippleProto);
            tv.setTag(id);
            tv.setOnClickListener(rowClick);
            list.addView(tv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            rows.add(new Row(id, tv));
        }

        scroll = new MenuScroll(ctx, () -> { if (open != null) go(open.parent, false); });
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final GradientDrawable bgDrawable = new GradientDrawable();
        bgDrawable.setColor(bg);
        bgDrawable.setCornerRadius(14f * d);
        bgDrawable.setStroke(Math.max(1, Math.round(d)), 0x22808080);

        popup = new PopupWindow(scroll, widthPx, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(bgDrawable);
        popup.setOutsideTouchable(true);
        popup.setElevation(10f * d);
        popup.setAnimationStyle(android.R.style.Animation_Dialog);
        popup.setOnDismissListener(() -> scroll.setInSubmenu(false));
    }

    /**
     * Turns the flat rows into nested menus. A node is a row id, or a group: {title, node, node...}.
     * Rows keep their ids, so the host's action handler does not change.
     */
    public void arrange(@NonNull Object[] tree) {
        list.removeAllViews();
        groups.clear();
        add(tree, 0, null);
        open(null);
    }

    private void add(Object[] nodes, int from, Group parent) {
        for (int i = from; i < nodes.length; i++) {
            if (nodes[i] instanceof Integer) {
                for (Row r : rows) if (r.id == (Integer) nodes[i]) { r.parent = parent; list.addView(r.tv); }
            } else {
                final Object[] node = (Object[]) nodes[i];
                final Group g = new Group();
                g.parent = parent;
                g.header = extra(node[0] + "  \u203A", v -> go(g, true));
                g.back = extra("\u2039  " + node[0], v -> go(g.parent, false));
                g.back.setTypeface(Typeface.DEFAULT_BOLD);
                groups.add(g);
                list.addView(g.header);
                list.addView(g.back);
                add(node, 1, g);
            }
        }
    }

    /** A group header or back row, styled like the other rows. */
    private TextView extra(String title, View.OnClickListener click) {
        final TextView model = rows.get(0).tv;
        final TextView tv = new TextView(model.getContext());
        tv.setText(title);
        tv.setTextSize(15f);
        tv.setTextColor(model.getTextColors());
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(model.getPaddingLeft(), model.getPaddingTop(), model.getPaddingRight(), model.getPaddingBottom());
        tv.setMinHeight(model.getMinHeight());
        tv.setBackground(model.getBackground().getConstantState().newDrawable());
        tv.setOnClickListener(click);
        return tv;
    }

    /** Icons by row id and by group title; danger rows are red. */
    public void style(@NonNull Object[] icons, int... danger) {
        for (int i = 0; i < icons.length; i += 2) {
            for (Row r : rows) if (icons[i].equals(r.id)) r.icon = (Integer) icons[i + 1];
            for (Group g : groups) {
                if (g.header.getText().toString().startsWith(icons[i].toString())) g.icon = (Integer) icons[i + 1];
            }
        }
        for (Row r : rows) for (int id : danger) if (r.id == id) r.danger = true;
        open(open);
    }

    private void go(Group group, boolean forward) {
        open(group);
        scroll.setInSubmenu(group != null);
        MenuScroll.slide(list, forward);
    }

    /** A group with nothing to show (all its rows hidden for this user) is left out. */
    private boolean hasRows(Group group) {
        for (Row r : rows) {
            if (r.hidden) continue;
            for (Group g = r.parent; g != null; g = g.parent) if (g == group) return true;
        }
        return false;
    }

    private void open(Group group) {
        open = group;
        for (Group g : groups) {
            g.header.setVisibility(g.parent == group && hasRows(g) ? View.VISIBLE : View.GONE);
            g.back.setVisibility(g == group ? View.VISIBLE : View.GONE);
            if (g.parent == group && g.icon != 0) {
                MenuScroll.style(g.header, g.icon, false);
                g.icon = 0;
            }
        }
        for (Row r : rows) {
            r.tv.setVisibility(!r.hidden && r.parent == group ? View.VISIBLE : View.GONE);
            if (r.parent == group && r.icon != 0) {
                MenuScroll.style(r.tv, r.icon, r.danger);
                r.icon = 0;
            }
        }
        dirty = true;
        if (popup != null && popup.isShowing()) {
            remeasure();
            scroll.scrollTo(0, 0);
            popup.update(widthPx, popup.getHeight());
        }
    }

    /** Dynamic title (e.g. Mute / Unmute). No re-measure: titles are single-line in a fixed-width row. */
    public void setTitle(int id, @NonNull CharSequence title) {
        for (int i = 0; i < rows.size(); i++) {
            final Row r = rows.get(i);
            if (r.id == id) {
                if (!TextUtils.equals(r.tv.getText(), title)) r.tv.setText(title);
                return;
            }
        }
    }

    /** Show/hide a row (admin-only items etc.). Only triggers a re-measure when something really changed. */
    public void setVisible(int id, boolean visible) {
        for (int i = 0; i < rows.size(); i++) {
            final Row r = rows.get(i);
            if (r.id == id) {
                r.hidden = !visible;
                final int want = visible && r.parent == open ? View.VISIBLE : View.GONE;
                if (r.tv.getVisibility() != want) { r.tv.setVisibility(want); dirty = true; }
                return;
            }
        }
    }

    private void remeasure() {
        scroll.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST));
        popup.setHeight(Math.min(scroll.getMeasuredHeight(), maxHeightPx));
        dirty = false;
    }

    public boolean isShowing() { return popup.isShowing(); }

    public void show() {
        if (popup.isShowing() || !anchor.isAttachedToWindow()) return;
        if (!groups.isEmpty()) open(null);   // also re-checks which groups have rows
        if (dirty) remeasure();
        scroll.scrollTo(0, 0);
        popup.showAsDropDown(anchor, 0, yOffPx, Gravity.END);
    }

    /** Call from the host's onPause/onDestroy so a visible popup never leaks its window. */
    public void dismiss() {
        if (popup.isShowing()) popup.dismiss();
    }

    // ─────────────────────────────────────────────────────────────────────
    // Warm-up (off main thread, once per process + once per chat)
    // ─────────────────────────────────────────────────────────────────────

    private static final AtomicBoolean WARMED = new AtomicBoolean(false);

    /** Every emoji glyph the menu + its sheets draw — measuring them loads the colour-emoji fallback font. */
    private static final String EMOJI_SAMPLE =
            "👤✏️🔍⭐🖼️🔔🔕🚫🗑📁🛡🔒📤💾🗔🖥️🐞📊ℹ⚙🔗🎨👑🤖⏳⏱🎨❌💬";

    /**
     * Pre-pays the main-thread costs of the menu and its screens on a low-priority thread:
     * emoji font, the encrypted SecurityManager singleton (Security sheet), the avatar / display-mode prefs
     * files, and this chat's privacy prefs file. Idempotent and best-effort; safe to call on every chat open.
     */
    public static void warm(@NonNull Context ctx, @Nullable String chatId) {
        // v1063 PERF: process-wide part already done and no per-chat file to warm -> no Runnable, no executor hop.
        final boolean hasChat = chatId != null && !chatId.isEmpty();
        if (WARMED.get() && !hasChat) return;
        final Context app = ctx.getApplicationContext();
        final float sd = WARMED.get() ? 0f : app.getResources().getDisplayMetrics().scaledDensity;
        WARM_EXEC.execute(() -> {
            try {
                if (WARMED.compareAndSet(false, true)) {
                    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    p.setTextSize(15f * sd);
                    p.measureText(EMOJI_SAMPLE);
                    com.callx.app.conversation.ChatAvatarPrefs.ensureLoaded(app);
                    com.callx.app.utils.ChatDisplayModePrefs.getMode(app);
                    // v1480: class-load (+ static init) of the Display Mode sheet's Material classes off the main thread, so the
                    // first sheet open does not pay it between the menu tap and the first frame
                    try {
                        Class.forName("com.google.android.material.bottomsheet.BottomSheetDialog");
                        Class.forName("com.google.android.material.bottomsheet.BottomSheetBehavior");
                        Class.forName("com.callx.app.chat.ui.ChatDisplayModeBottomSheet");
                    } catch (Throwable ignored) { /* best-effort */ }
                    // EncryptedSharedPreferences build (~100-300 ms) — the Security sheet used to pay this on main.
                    com.callx.app.utils.SecurityManager.get(app);
                }
                if (chatId != null && !chatId.isEmpty()) {
                    new com.callx.app.utils.ChatPrivacyManager(app, chatId, false).getDisappearingMs();
                }
            } catch (Throwable ignored) { /* best-effort warm-up */ }
        });
    }

    /**
     * v1062 PERF: ONE shared low-priority worker (idle-timeout 60 s) instead of a brand-new Thread (stack alloc +
     * kernel clone) on every chat open. Reopening chats within a minute reuses the same thread; core=0 means
     * nothing stays alive when the app is idle. Tasks are tiny and idempotent, so a single worker is enough.
     */
    private static final java.util.concurrent.ThreadPoolExecutor WARM_EXEC = newWarmExecutor();

    private static java.util.concurrent.ThreadPoolExecutor newWarmExecutor() {
        final java.util.concurrent.ThreadPoolExecutor e = new java.util.concurrent.ThreadPoolExecutor(
                0, 1, 60L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                r -> {
                    final Thread t = new Thread(r, "chat-menu-warm");
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY + 1);
                    return t;
                });
        return e;
    }
}
