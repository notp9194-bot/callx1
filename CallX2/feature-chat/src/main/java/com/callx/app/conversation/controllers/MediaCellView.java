package com.callx.app.conversation.controllers;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.util.TypedValue;
import android.widget.ImageView;

import androidx.appcompat.widget.AppCompatImageView;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * One Recents-grid cell drawn as a SINGLE view (was FrameLayout + 6 children: thumb, camera icon,
 * duration pill, selection scrim, badge + badge text). It is an ImageView so Glide loads straight
 * into it; the 1dp grid line is the view background + 1dp padding (same look as the old XML), and
 * everything else (placeholder, camera tile, duration pill, scrim, numbered badge) is painted in
 * onDraw after the image. Setters only invalidate — no child visibility flips, no extra layout.
 */
final class MediaCellView extends AppCompatImageView {

    private static final int SCRIM_COLOR = 0x4D0F4C3A;

    private final float d;
    private final int pad;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint durPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final int placeholderColor;
    private final int cameraTileColor;

    private boolean camera;
    private String duration;          // null = photo
    private int selectionOrder;       // 0 = not selected
    private String badgeText = "";
    private Drawable cameraTile, cameraIcon, pill, badge;

    MediaCellView(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        pad = Math.max(1, Math.round(d));                     // the 1dp grid line
        setScaleType(ScaleType.CENTER_CROP);
        setPadding(pad, pad, pad, pad);
        setBackgroundColor(ContextCompat.getColor(c, R.color.attach_grid_line));
        placeholderColor = ContextCompat.getColor(c, R.color.attach_thumb_placeholder);
        cameraTileColor = placeholderColor;
        durPaint.setColor(0xFFFFFFFF);
        durPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, c.getResources().getDisplayMetrics()));
        badgePaint.setColor(0xFFFFFFFF);
        badgePaint.setFakeBoldText(true);
        badgePaint.setTextAlign(Paint.Align.CENTER);
        badgePaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, c.getResources().getDisplayMetrics()));
    }

    /** Camera tile (position 0): themed tile + camera glyph, no image. */
    void bindCamera() {
        camera = true;
        duration = null;
        setImageDrawable(null);
        invalidate();
    }

    /** Media cell: durationText == null for photos. */
    void bindMedia(String durationText) {
        camera = false;
        duration = durationText;
        invalidate();
    }

    /** order > 0 = selected with that badge number; 0 = not selected. */
    void setSelectionOrder(int order) {
        if (order == selectionOrder && (order == 0 || badgeText.equals(String.valueOf(order)))) return;
        selectionOrder = order;
        badgeText = order > 0 ? String.valueOf(order) : "";
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        final int w = getWidth(), h = getHeight();
        if (getDrawable() == null) {                           // placeholder / camera tile, inset like the old thumb
            Drawable tile = null;
            if (camera) {
                if (cameraTile == null) cameraTile = ContextCompat.getDrawable(getContext(), R.drawable.bg_media_thumb_camera);
                tile = cameraTile;
            }
            if (tile != null) {
                tile.setBounds(pad, pad, w - pad, h - pad);
                tile.draw(canvas);
            } else {
                fill.setColor(camera ? cameraTileColor : placeholderColor);
                canvas.drawRect(pad, pad, w - pad, h - pad, fill);
            }
        }
        super.onDraw(canvas);

        if (camera) {
            if (cameraIcon == null) cameraIcon = ContextCompat.getDrawable(getContext(), R.drawable.ic_camera);
            if (cameraIcon != null) {
                final int half = Math.round(13f * d);          // 26dp glyph
                final int cx = w / 2, cy = h / 2;
                cameraIcon.setBounds(cx - half, cy - half, cx + half, cy + half);
                cameraIcon.draw(canvas);
            }
            return;
        }

        if (duration != null) {                                // bottom|end pill, 4dp margin, 5dp/1dp padding
            if (pill == null) pill = ContextCompat.getDrawable(getContext(), R.drawable.bg_video_duration_pill);
            final float tw = durPaint.measureText(duration);
            final Paint.FontMetrics fm = durPaint.getFontMetrics();
            final int pw = Math.round(tw + 10f * d), ph = Math.round(fm.descent - fm.ascent + 2f * d);
            final int right = w - Math.round(4f * d), bottom = h - Math.round(4f * d);
            if (pill != null) {
                pill.setBounds(right - pw, bottom - ph, right, bottom);
                pill.draw(canvas);
            }
            canvas.drawText(duration, right - pw + 5f * d, bottom - d - fm.descent, durPaint);
        }

        if (selectionOrder > 0) {
            fill.setColor(SCRIM_COLOR);
            canvas.drawRect(pad, pad, w - pad, h - pad, fill);
            if (badge == null) badge = ContextCompat.getDrawable(getContext(), R.drawable.bg_selection_badge);
            final int bs = Math.round(22f * d), m = Math.round(6f * d);
            final int bl = w - m - bs, bt = m;
            if (badge != null) {
                badge.setBounds(bl, bt, bl + bs, bt + bs);
                badge.draw(canvas);
            }
            final Paint.FontMetrics fm = badgePaint.getFontMetrics();
            canvas.drawText(badgeText, bl + bs / 2f, bt + bs / 2f - (fm.ascent + fm.descent) / 2f, badgePaint);
        }
    }
}
