package com.callx.app.conversation.canvas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.callx.app.cache.ChatAvatarBinder;

/**
 * TypingStripCanvasView — Canvas-rendered typing pill (avatar + name + 3 bouncing dots) in ONE view.
 *
 * v1068 — ZERO main-thread cost while the partner types:
 *  • DOTS = AnimatedVectorDrawable (R.drawable.avd_typing_dots). The infinite staggered bounce runs on the
 *    RenderThread; onDraw() is recorded ONCE and never re-recorded per frame. The old Choreographer loop +
 *    invalidate(rect) re-recorded the whole RenderNode (avatar bitmap, name text, background) and ran a
 *    ViewRootImpl traversal on EVERY vsync — canvas.getClipBounds() inside a hardware-recorded onDraw is the
 *    full view, not the dirty rect, so the old "clip-skip" never actually skipped anything.
 *  • FIXED size (max name width): setName()/avatar changes never requestLayout(); the pill is drawn by this view at
 *    the content's real width, so no background drawable has to be inflated on first show either.
 *  • GONE is mapped to INVISIBLE (hide/show = no layout pass); hasOverlappingRendering()=false (no saveLayer when
 *    BannerPriorityCoordinator dims things); touches outside the pill fall through to the message list.
 */
public class TypingStripCanvasView extends View {

    private static final float AVATAR_SIZE_DP = 22f;
    private static final float AVATAR_BORDER_DP = 1f;
    private static final float NAME_TEXT_SP = 12f;
    private static final float DOT_SIZE_DP = 5f;
    private static final float DOT_GAP_DP = 3f;
    private static final float GAP_DP = 6f;
    private static final float NAME_DOTS_GAP_DP = 6f;
    private static final float MAX_NAME_WIDTH_DP = 180f;
    private static final float BOUNCE_HEIGHT_DP = 3f;
    private static final float DOTS_VECTOR_HEIGHT_DP = 11f;

    private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint avatarBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF avatarRect = new RectF();
    private final RectF pillRect = new RectF();
    private final Paint.FontMetrics nameFontMetrics = new Paint.FontMetrics();

    private final Rect avatarBoundsInt = new Rect();
    private final Rect nameBoundsInt = new Rect();
    private final Rect dotsBoundsInt = new Rect();

    private int avatarSizePx, borderPx, gapPx, nameDotsGapPx, dotSizePx, dotGapPx, maxNameWidthPx;
    private int bounceHeightPx, dotsWidthPx, dotsHeightPx, pillRadiusPx;

    private Bitmap avatarBitmap; // already circleCrop()-ped by the avatar pipeline
    private String pendingAvatarUrl;

    private String nameText = "";
    private CharSequence nameEllipsized = "";
    private float nameWidth;
    private boolean nameLayoutDirty = true;

    private Drawable dotsDrawable;   // AnimatedVectorDrawable, created lazily on first draw/start
    private boolean dotsRunning = false;

    public TypingStripCanvasView(Context context) { super(context); init(); }
    public TypingStripCanvasView(Context context, @Nullable AttributeSet attrs) { super(context, attrs); init(); }
    public TypingStripCanvasView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) { super(context, attrs, defStyleAttr); init(); }

    /** GONE -> INVISIBLE: fixed-size view, hiding must not trigger a layout pass (see class doc). */
    @Override public void setVisibility(int visibility) {
        super.setVisibility(visibility == GONE ? INVISIBLE : visibility);
    }

    @Override public boolean hasOverlappingRendering() { return false; }

    private void init() {
        float density = getResources().getDisplayMetrics().density;
        avatarSizePx = (int) (AVATAR_SIZE_DP * density);
        borderPx = (int) (AVATAR_BORDER_DP * density);
        gapPx = (int) (GAP_DP * density);
        nameDotsGapPx = (int) (NAME_DOTS_GAP_DP * density);
        dotSizePx = (int) (DOT_SIZE_DP * density);
        dotGapPx = (int) (DOT_GAP_DP * density);
        maxNameWidthPx = (int) (MAX_NAME_WIDTH_DP * density);
        bounceHeightPx = (int) Math.ceil(BOUNCE_HEIGHT_DP * density);
        pillRadiusPx = (int) (BannerShared.PILL_RADIUS_DP * density);
        dotsWidthPx = dotSizePx * 3 + dotGapPx * 2;
        dotsHeightPx = (int) Math.ceil(DOTS_VECTOR_HEIGHT_DP * density);

        namePaint.setColor(Color.WHITE);
        namePaint.setFakeBoldText(true);
        namePaint.setTextSize(spToPx(NAME_TEXT_SP));
        namePaint.getFontMetrics(nameFontMetrics);

        avatarBorderPaint.setStyle(Paint.Style.STROKE);
        avatarBorderPaint.setStrokeWidth(borderPx);
        avatarBorderPaint.setColor(0x80FFFFFF);

        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
    }

    private float spToPx(float sp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics());
    }

    // ── Content setters (never requestLayout — size is fixed) ───────────

    /** @param name already-formatted label, e.g. "Asha typing" or "Asha, Ravi typing" */
    public void setName(String name) {
        if (name == null) name = "";
        if (name.equals(nameText)) return;
        nameText = name;
        nameLayoutDirty = true;
        if (getWidth() > 0) {
            rebuildNameLayout();
            recomputeCachedBounds();
        }
        invalidate();
    }

    /** Loads the circle-cropped avatar through the shared pipeline; no-op if unchanged. */
    public void setAvatarUrl(@Nullable String url) {
        if (url != null && url.equals(pendingAvatarUrl) && avatarBitmap != null) return;
        pendingAvatarUrl = url;
        if (url == null || url.isEmpty()) {
            avatarBitmap = null;
            invalidate();
            return;
        }
        final String requestedUrl = url;
        ChatAvatarBinder.bindBitmap(getContext(), url, 0L, resource -> {
            if (!requestedUrl.equals(pendingAvatarUrl)) return; // stale
            avatarBitmap = resource;
            if (avatarBoundsInt.isEmpty()) invalidate();
            else invalidate(avatarBoundsInt);
        });
    }

    // ── Dots — AnimatedVectorDrawable on the RenderThread ───────────────

    private void ensureDotsDrawable() {
        if (dotsDrawable != null) return;
        Drawable d = ContextCompat.getDrawable(getContext(), com.callx.app.chat.R.drawable.avd_typing_dots);
        if (d == null) return;
        dotsDrawable = d.mutate();
        dotsDrawable.setCallback(this);
        if (!dotsBoundsInt.isEmpty()) dotsDrawable.setBounds(dotsBoundsInt);
    }

    @Override protected boolean verifyDrawable(@NonNull Drawable who) {
        return who == dotsDrawable || super.verifyDrawable(who);
    }

    public void startDots() {
        if (dotsRunning) return;
        ensureDotsDrawable();
        if (dotsDrawable instanceof Animatable) {
            dotsRunning = true;
            ((Animatable) dotsDrawable).start();
        }
    }

    public void stopDots() {
        if (!dotsRunning) return;
        dotsRunning = false;
        if (dotsDrawable instanceof Animatable) ((Animatable) dotsDrawable).stop();
    }

    // ── Measure / layout (fixed) ─────────────────────────────────────────

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int contentWidth = avatarSizePx + gapPx + maxNameWidthPx + nameDotsGapPx + dotsWidthPx;
        int contentHeight = Math.max(avatarSizePx, dotSizePx) + bounceHeightPx;

        int width = getPaddingLeft() + contentWidth + getPaddingRight();
        int height = getPaddingTop() + contentHeight + getPaddingBottom();
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (nameLayoutDirty) rebuildNameLayout();
        recomputeCachedBounds();
    }

    private void recomputeCachedBounds() {
        int left = getPaddingLeft();
        int centerY = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom()) / 2;

        avatarBoundsInt.set(left, centerY - avatarSizePx / 2, left + avatarSizePx, centerY + avatarSizePx / 2);

        int nameLeft = left + avatarSizePx + gapPx;
        int nameTop = centerY - (int) Math.ceil((nameFontMetrics.descent - nameFontMetrics.ascent) / 2f);
        int nameRight = nameLeft + (int) Math.ceil(nameWidth);
        int nameBottom = nameTop + (int) Math.ceil(nameFontMetrics.descent - nameFontMetrics.ascent);
        nameBoundsInt.set(nameLeft, nameTop, nameRight, nameBottom);

        int dotsLeft = nameRight + nameDotsGapPx;
        dotsBoundsInt.set(dotsLeft, centerY - dotsHeightPx / 2, dotsLeft + dotsWidthPx, centerY - dotsHeightPx / 2 + dotsHeightPx);
        if (dotsDrawable != null) dotsDrawable.setBounds(dotsBoundsInt);
    }

    private void rebuildNameLayout() {
        nameEllipsized = TextUtils.ellipsize(nameText, namePaint, maxNameWidthPx, TextUtils.TruncateAt.END);
        nameWidth = namePaint.measureText(nameEllipsized, 0, nameEllipsized.length());
        nameLayoutDirty = false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (nameLayoutDirty) { rebuildNameLayout(); recomputeCachedBounds(); }
        if (dotsBoundsInt.isEmpty()) recomputeCachedBounds();
        ensureDotsDrawable();

        int centerY = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom()) / 2;

        // Pill: from x=0 to the REAL content width (view box is the max width).
        int pillRight = dotsBoundsInt.right + getPaddingRight();
        pillRect.set(0, 0, Math.min(pillRight, getWidth()), getHeight());
        canvas.drawRoundRect(pillRect, pillRadiusPx, pillRadiusPx, BannerShared.PILL);

        float avatarCx = avatarBoundsInt.left + avatarSizePx / 2f;
        float avatarRadius = avatarSizePx / 2f;
        if (avatarBitmap != null && !avatarBitmap.isRecycled()) {
            avatarRect.set(avatarCx - avatarRadius, centerY - avatarRadius,
                    avatarCx + avatarRadius, centerY + avatarRadius);
            canvas.drawBitmap(avatarBitmap, null, avatarRect, null);
        } else {
            canvas.drawCircle(avatarCx, centerY, avatarRadius, BannerShared.PLACEHOLDER);
        }
        canvas.drawCircle(avatarCx, centerY, avatarRadius - borderPx / 2f, avatarBorderPaint);

        float nameBaseline = centerY - (nameFontMetrics.ascent + nameFontMetrics.descent) / 2f;
        canvas.drawText(nameEllipsized, 0, nameEllipsized.length(), nameBoundsInt.left, nameBaseline, namePaint);

        if (dotsDrawable != null) dotsDrawable.draw(canvas);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (dotsRunning) {
            dotsRunning = false;
            if (dotsDrawable instanceof Animatable) ((Animatable) dotsDrawable).stop();
        }
        pendingAvatarUrl = null;
    }
}
