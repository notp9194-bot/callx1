package com.callx.app.official;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.TextView;

final class OfficialUi {
    static final int BRAND = Color.rgb(91, 63, 211);

    /** Asks Cloudinary for a screen-sized copy instead of the original. */
    static String sized(String url, boolean video) {
        if (!url.contains("/upload/")) return url;
        String transform = video ? "so_0,q_auto,w_720,c_limit/" : "f_auto,q_auto,w_720,c_limit/";
        String out = url.replaceFirst("/upload/", "/upload/" + transform);
        return video ? out.replaceAll("\\.[A-Za-z0-9]+$", ".jpg") : out;
    }

    static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    static int color(Context c, int attr) {
        TypedValue t = new TypedValue();
        c.getTheme().resolveAttribute(attr, t, true);
        return t.resourceId != 0 ? c.getColor(t.resourceId) : t.data;
    }

    static TextView text(Context c, String s, int sp, boolean secondary) {
        TextView v = new TextView(c);
        v.setText(s);
        v.setTextSize(sp);
        v.setTextColor(color(c, secondary ? android.R.attr.textColorSecondary : android.R.attr.textColorPrimary));
        return v;
    }

    static GradientDrawable round(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    static TextView avatar(Context c, int sizeDp) {
        TextView v = new TextView(c);
        v.setText("C");
        v.setTextColor(Color.WHITE);
        v.setTextSize(sizeDp / 2.4f);
        v.setGravity(Gravity.CENTER);
        v.setBackground(round(BRAND, dp(c, sizeDp)));
        return v;
    }
}
