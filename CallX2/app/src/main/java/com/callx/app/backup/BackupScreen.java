package com.callx.app.backup;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import com.callx.app.R;
import com.google.android.material.bottomsheet.BottomSheetDialog;

/** Views of the backup screen. Built in code: no XML parsing, one pass, shallow tree. */
final class BackupScreen {
    final AppCompatActivity a;
    private final float d;
    final int card, ink, sub, line, tint, accent, bg;
    final ScrollView root;
    private final LinearLayout body;

    BackupScreen(AppCompatActivity a) {
        this.a = a;
        d = a.getResources().getDisplayMetrics().density;
        bg = a.getColor(R.color.bk_bg); card = a.getColor(R.color.bk_card); ink = a.getColor(R.color.bk_ink);
        sub = a.getColor(R.color.bk_sub); line = a.getColor(R.color.bk_line); tint = a.getColor(R.color.bk_tint);
        accent = a.getColor(R.color.bk_accent);
        body = column();
        body.setPadding(dp(16), dp(8), dp(16), dp(24));
        root = new ScrollView(a);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(bg);
        root.addView(body);
    }

    int dp(int v) { return Math.round(v * d); }

    LinearLayout column() {
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout line() {
        LinearLayout l = new LinearLayout(a);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        return t;
    }

    GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    void press(View v, Drawable content, int radius, Runnable run) {
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x225B14D9), content, round(Color.WHITE, radius)));
        v.setOnClickListener(x -> run.run());
    }

    ImageView icon(int res, int color, int size, int pad, Drawable back) {
        ImageView i = new ImageView(a);
        i.setImageResource(res);
        if (color != 0) i.setImageTintList(ColorStateList.valueOf(color));
        i.setPadding(dp(pad), dp(pad), dp(pad), dp(pad));
        i.setBackground(back);
        i.setLayoutParams(new LinearLayout.LayoutParams(dp(size), dp(size)));
        return i;
    }

    static LinearLayout.LayoutParams grow() { return new LinearLayout.LayoutParams(0, -2, 1); }

    private LinearLayout.LayoutParams gap(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(top);
        return p;
    }

    LinearLayout card() {
        LinearLayout c = column();
        GradientDrawable g = round(card, 20);
        g.setStroke(dp(1), line);
        c.setBackground(g);
        c.setClipToOutline(true);
        body.addView(c, gap(12));
        return c;
    }

    void section(String title) {
        TextView t = text(title, 13, sub, true);
        t.setPadding(dp(12), dp(8), 0, 0);
        body.addView(t, gap(10));
    }

    void header(Runnable back, Runnable help) {
        LinearLayout h = line();
        ImageView b = icon(R.drawable.ic_chevron_back_ios, accent, 44, 10, null);
        press(b, round(tint, 22), 22, back);
        b.setContentDescription("Back");
        h.addView(b);
        TextView title = text("Backup", 22, ink, true);
        title.setGravity(Gravity.CENTER);
        h.addView(title, grow());
        TextView q = text("?", 20, accent, true);
        q.setGravity(Gravity.CENTER);
        q.setContentDescription("Help");
        press(q, round(tint, 22), 22, help);
        h.addView(q, new LinearLayout.LayoutParams(dp(44), dp(44)));
        body.addView(h);
    }

    void hero() {
        LinearLayout h = line();
        h.setPadding(dp(20), dp(22), dp(16), dp(22));
        h.setBackground(round(tint, 24));
        h.addView(icon(R.drawable.ic_backup_cloud, accent, 100, 2, null));
        LinearLayout words = column();
        words.setPadding(dp(18), 0, 0, 0);
        words.addView(text("Chat Backup", 22, ink, true));
        words.addView(text("Keep your chats safe and restore them anytime.", 14, sub, false));
        h.addView(words, grow());
        body.addView(h, gap(12));
    }

    /** Icon, title, subtitle, then the given view or a chevron. Returns the subtitle. */
    TextView row(LinearLayout card, int res, int iconColor, String title, String badge, String subtitle,
            View end, Runnable run) {
        if (card.getChildCount() > 0) {
            View divider = new View(a);
            divider.setBackgroundColor(line);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(1));
            p.leftMargin = dp(72);
            card.addView(divider, p);
        }
        LinearLayout r = line();
        r.setPadding(dp(12), dp(11), dp(14), dp(11));
        r.addView(icon(res, iconColor, 46, 11, round(tint, 23)));
        LinearLayout words = column();
        words.setPadding(dp(14), 0, dp(8), 0);
        LinearLayout top = line();
        top.addView(text(title, 16, ink, true));
        if (badge != null) {
            TextView b = text(badge, 10, Color.WHITE, true);
            b.setBackground(round(0xFF9B5CF6, 10));
            b.setPadding(dp(7), dp(1), dp(7), dp(1));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
            p.leftMargin = dp(8);
            top.addView(b, p);
        }
        words.addView(top);
        TextView s = text(subtitle, 13, sub, false);
        words.addView(s);
        r.addView(words, grow());
        r.addView(end != null ? end : icon(R.drawable.ic_chevron_right, sub, 24, 0, null));
        press(r, null, 0, run);
        card.addView(r);
        return s;
    }

    SwitchCompat toggle() {
        SwitchCompat s = new SwitchCompat(a);
        s.setShowText(false);
        GradientDrawable thumb = round(Color.WHITE, 16);
        thumb.setSize(dp(31), dp(31));
        thumb.setStroke(dp(2), Color.TRANSPARENT);
        StateListDrawable track = new StateListDrawable();
        for (boolean on : new boolean[]{true, false}) {
            GradientDrawable g = round(on ? accent : 0xFFC9C5D6, 16);
            g.setSize(dp(52), dp(31));
            track.addState(on ? new int[]{android.R.attr.state_checked} : new int[0], g);
        }
        s.setThumbTintList(null);
        s.setTrackTintList(null);
        s.setThumbDrawable(thumb);
        s.setTrackDrawable(track);
        s.setSwitchMinWidth(dp(52));
        return s;
    }

    /** iOS-style action sheet. */
    void sheet(String title, String message, String[] items, Runnable[] runs) {
        BottomSheetDialog dialog = new BottomSheetDialog(a);
        LinearLayout box = column();
        box.setPadding(dp(16), dp(20), dp(16), dp(20));
        box.setBackgroundColor(card);
        box.addView(text(title, 19, ink, true));
        if (message != null) box.addView(text(message, 14, sub, false), gap(6));
        for (int i = 0; i < items.length; i++) {
            final Runnable run = runs[i];
            TextView t = text(items[i], 16, accent, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(12), dp(14), dp(12), dp(14));
            press(t, round(tint, 14), 14, () -> { dialog.dismiss(); run.run(); });
            box.addView(t, gap(10));
        }
        ScrollView scroll = new ScrollView(a);
        scroll.addView(box);
        dialog.setContentView(scroll);
        dialog.show();
    }
}
