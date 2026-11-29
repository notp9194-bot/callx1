package com.callx.app.chat.ui;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

import androidx.appcompat.content.res.AppCompatResources;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * Flat replacement for one attach-sheet chip (was LinearLayout > FrameLayout > ImageView + TextView:
 * 4 views, a per-view circle drawable and a measure/layout pass for each). Draws the colored circle,
 * the icon and the label itself in a single onDraw — 1 view, 0 allocations while drawing.
 *
 * Keeps the host's contract: it is a normal clickable View with the same android:id, weight, padding,
 * margin and ripple background, so setOnClickListener / setVisibility / hidden-id logic are unchanged.
 */
public class AttachChipView extends View {

    private static final float CIRCLE_DP = 52f;
    private static final float ICON_DP = 24f;
    private static final float GAP_DP = 6f;
    private static final float TEXT_SP = 11f;

    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float circlePx, iconPx, gapPx;
    private Drawable icon;
    private String label = "";
    private CharSequence drawnLabel = "";

    public AttachChipView(Context c) { this(c, null); }

    public AttachChipView(Context c, AttributeSet a) {
        super(c, a);
        final float d = getResources().getDisplayMetrics().density;
        circlePx = CIRCLE_DP * d;
        iconPx = ICON_DP * d;
        gapPx = GAP_DP * d;
        textPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, TEXT_SP, getResources().getDisplayMetrics()));
        textPaint.setColor(ContextCompat.getColor(c, R.color.text_primary));
        textPaint.setTextAlign(Paint.Align.CENTER);
        if (a != null) {
            TypedArray t = c.obtainStyledAttributes(a, R.styleable.AttachChipView);
            try {
                circlePaint.setColor(t.getColor(R.styleable.AttachChipView_attachChipColor, 0xFF6C63FF));
                int iconRes = t.getResourceId(R.styleable.AttachChipView_attachChipIcon, 0);
                if (iconRes != 0) icon = AppCompatResources.getDrawable(c, iconRes);
                String l = t.getString(R.styleable.AttachChipView_attachChipLabel);
                if (l != null) label = l;
            } finally {
                t.recycle();
            }
        }
        drawnLabel = label;
        setContentDescription(label);
        setClickable(true);
        setFocusable(true);
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        final Paint.FontMetrics fm = textPaint.getFontMetrics();
        final int content = Math.round(circlePx + gapPx + (fm.descent - fm.ascent));
        final int w = resolveSize(Math.round(circlePx) + getPaddingLeft() + getPaddingRight(), wSpec);
        final int h = resolveSize(content + getPaddingTop() + getPaddingBottom(), hSpec);
        setMeasuredDimension(w, h);
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        final int avail = w - getPaddingLeft() - getPaddingRight();
        drawnLabel = avail > 0
                ? TextUtils.ellipsize(label, textPaint, avail, TextUtils.TruncateAt.END)
                : label;
    }

    @Override protected void onDraw(Canvas canvas) {
        final float cx = getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight()) / 2f;
        final float top = getPaddingTop();
        final float cy = top + circlePx / 2f;
        canvas.drawCircle(cx, cy, circlePx / 2f, circlePaint);
        if (icon != null) {
            final int half = Math.round(iconPx / 2f);
            icon.setBounds(Math.round(cx) - half, Math.round(cy) - half, Math.round(cx) + half, Math.round(cy) + half);
            icon.draw(canvas);
        }
        final float baseline = top + circlePx + gapPx - textPaint.getFontMetrics().ascent;
        canvas.drawText(drawnLabel, 0, drawnLabel.length(), cx, baseline, textPaint);
    }
}
