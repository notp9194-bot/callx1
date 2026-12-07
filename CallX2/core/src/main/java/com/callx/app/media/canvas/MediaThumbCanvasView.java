package com.callx.app.media.canvas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;

/**
 * MediaThumbCanvasView — Canvas replacement for the ImageView cell in
 * item_media_thumb.xml (GroupInfoActivity's "Media, Links & Docs" grid).
 *
 * WHY THIS EXISTS
 * ─────────────────
 * The old row was a FrameLayout > ImageView pair: Glide.into(ImageView) sets
 * an internal Drawable (a BitmapDrawable, or a placeholder Drawable while
 * loading), and every bind swaps that Drawable out — each swap is a
 * setImageDrawable() call that invalidates the ImageView and triggers a full
 * Drawable draw pass (matrix setup, since ImageView's own scaleType=centerCrop
 * math runs inside the Drawable/Matrix machinery on every draw call, not
 * once). For a 3-column grid that's up to 9 ImageViews alive at once, each
 * carrying its own Drawable + Matrix state.
 *
 * This view instead asks Glide for the decoded Bitmap directly (asBitmap(),
 * no .centerCrop() transform needed — the crop math is done once here in
 * onSizeChanged()/onBitmapReady(), not per-frame) and draws it straight with
 * canvas.drawBitmap(bitmap, matrix, paint). The center-crop Matrix is
 * computed once per (bitmap, view-size) pair and cached — onDraw() itself
 * does zero math, just a single drawBitmap call.
 *
 * A grid of 9 canvas cells with cached Matrices is materially cheaper to
 * scroll/lay out than 9 ImageViews each carrying independent Drawable state,
 * and it drops the redundant FrameLayout wrapper (this View draws its own
 * placeholder background, so no extra layer is needed).
 */
public class MediaThumbCanvasView extends View {

    private static final int PLACEHOLDER_BG = 0xFFE5E7EB; // matches @color/surface_input intent

    public interface OnThumbClickListener { void onThumbClick(); }

    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint placeholderPaint = new Paint();
    private final Matrix cropMatrix = new Matrix();
    private final RectF drawBounds = new RectF();

    private Bitmap bitmap;
    private boolean matrixDirty = true;

    // Square cell mode (GroupInfo / GroupMediaViewer grids): height = width, so the
    // adapter needs no measured-parent-width guess (was parent.getMeasuredWidth()/3,
    // which is 0 before the first layout pass).
    private boolean square = false;
    // Optional overlays: play badge for videos, file label (ext + name) for documents.
    private boolean playBadge = false;
    private String  label;
    private Paint overlayPaint;
    private Paint labelPaint;
    private android.graphics.Path playPath;

    private String pendingUrl;
    private CustomTarget<Bitmap> pendingTarget;

    // CRASH FIX: cache the RequestManager obtained while the load was
    // actually issued (view attached, activity alive) instead of calling
    // Glide.with(getContext()) again later purely to clear() — a fresh
    // Glide.with() call during teardown (onDetachedFromWindow racing
    // Activity#onDestroy — see stack trace: handleDestroyActivity ->
    // removeViewImmediate -> dispatchDetachedFromWindow) asks
    // RequestManagerRetriever for a manager for an activity that Android
    // has already marked destroyed, which throws
    // IllegalArgumentException("You cannot start a load for a destroyed
    // activity") instead of just clearing. Reusing the manager instance we
    // already hold sidesteps that lookup entirely — clear() on an existing
    // RequestManager doesn't re-check the activity's lifecycle state.
    private com.bumptech.glide.RequestManager requestManager;

    private OnThumbClickListener clickListener;

    public MediaThumbCanvasView(Context context) { super(context); init(); }
    public MediaThumbCanvasView(Context context, @Nullable AttributeSet attrs) { super(context, attrs); init(); }
    public MediaThumbCanvasView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        placeholderPaint.setColor(PLACEHOLDER_BG);
        setWillNotDraw(false);
        setClickable(true);
        setFocusable(true);
        setOnClickListener(v -> {
            if (clickListener != null) clickListener.onThumbClick();
        });
    }

    public void setOnThumbClickListener(OnThumbClickListener l) {
        this.clickListener = l;
    }

    /** Make the cell a perfect square (height follows measured width). */
    public void setSquare(boolean sq) {
        if (square == sq) return;
        square = sq;
        requestLayout();
    }

    /** Draw a centered play badge (video cells). */
    public void setPlayBadge(boolean show) {
        if (playBadge == show) return;
        playBadge = show;
        invalidate();
    }

    /** Document label drawn on the placeholder when there is no bitmap (files tab). */
    public void setLabel(@Nullable String text) {
        String t = (text == null || text.isEmpty()) ? null : text;
        if (t == null ? label == null : t.equals(label)) return;
        label = t;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (square) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            if (w > 0) {
                setMeasuredDimension(w, w);
                return;
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    private int decodePx() {
        int w = getWidth();
        if (w <= 0) w = getResources().getDisplayMetrics().widthPixels / 3;
        return Math.max(96, w);
    }

    /**
     * Loads (or reuses) the thumbnail for {@code url}. Cheap no-op if the
     * same URL is already loaded/loading, so re-binds during scroll
     * (partial adapter refresh, config change, etc.) don't re-decode.
     */
    public void setImageUrl(@Nullable String url) {
        if (url != null && url.equals(pendingUrl) && bitmap != null) return;
        pendingUrl = url;

        if (pendingTarget != null) {
            clearPendingTarget();
        }
        bitmap = null;
        matrixDirty = true;
        invalidate();

        if (url == null || url.isEmpty()) return;

        pendingTarget = new CustomTarget<Bitmap>() {
            @Override public void onResourceReady(@androidx.annotation.NonNull Bitmap resource,
                                                    @Nullable Transition<? super Bitmap> transition) {
                bitmap = resource;
                matrixDirty = true;
                invalidate();
            }

            @Override public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) {
                bitmap = null;
                invalidate();
            }
        };
        // Grab the manager HERE, while the view is attached and the activity
        // is alive, and hold onto it — see the field doc above for why we
        // never call Glide.with(getContext()) again just to clear later.
        requestManager = Glide.with(getContext());
        requestManager
                .asBitmap()
                .load(url)
                .format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565)
                .override(decodePx())
                .dontAnimate()
                .into(pendingTarget);
    }

    /** Clears pendingTarget via the RequestManager captured when the load
     *  was issued — never re-acquires one via Glide.with(). Safe to call
     *  even if the owning activity has since been destroyed. */
    private void clearPendingTarget() {
        if (pendingTarget == null) return;
        if (requestManager != null) {
            try {
                requestManager.clear(pendingTarget);
            } catch (Exception ignored) {
                // Belt-and-suspenders: teardown ordering edge cases across
                // OEMs shouldn't crash a thumbnail cell.
            }
        }
        pendingTarget = null;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        matrixDirty = true;
    }

    /**
     * Recomputes the center-crop Matrix once per (bitmap, size) change — not
     * per draw. Content area respects the View's own padding (this view
     * replaces a FrameLayout>ImageView pair where the padding lived on the
     * FrameLayout, so it's honored here manually).
     */
    private void rebuildCropMatrixIfNeeded() {
        if (!matrixDirty || bitmap == null) return;
        int left = getPaddingLeft(), top = getPaddingTop();
        int vw = getWidth() - left - getPaddingRight();
        int vh = getHeight() - top - getPaddingBottom();
        if (vw <= 0 || vh <= 0) return;

        int bw = bitmap.getWidth();
        int bh = bitmap.getHeight();
        if (bw <= 0 || bh <= 0) return;

        float scale = Math.max(vw / (float) bw, vh / (float) bh);
        float scaledW = bw * scale;
        float scaledH = bh * scale;
        float dx = left + (vw - scaledW) / 2f;
        float dy = top + (vh - scaledH) / 2f;

        cropMatrix.reset();
        cropMatrix.setScale(scale, scale);
        cropMatrix.postTranslate(dx, dy);
        matrixDirty = false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int left = getPaddingLeft(), top = getPaddingTop();
        int right = getWidth() - getPaddingRight();
        int bottom = getHeight() - getPaddingBottom();
        if (right <= left || bottom <= top) return;

        if (bitmap == null || bitmap.isRecycled()) {
            drawBounds.set(left, top, right, bottom);
            canvas.drawRect(drawBounds, placeholderPaint);
            drawLabel(canvas, left, top, right, bottom);
            drawPlayBadge(canvas, left, top, right, bottom);
            return;
        }

        rebuildCropMatrixIfNeeded();
        int save = canvas.save();
        canvas.clipRect(left, top, right, bottom);
        canvas.drawBitmap(bitmap, cropMatrix, bitmapPaint);
        canvas.restore();
        drawPlayBadge(canvas, left, top, right, bottom);
    }

    private void drawPlayBadge(Canvas canvas, int l, int t, int r, int b) {
        if (!playBadge) return;
        if (overlayPaint == null) {
            overlayPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            playPath = new android.graphics.Path();
        }
        float cx = (l + r) / 2f, cy = (t + b) / 2f;
        float rad = Math.min(r - l, b - t) * 0.18f;
        overlayPaint.setColor(0x99000000);
        canvas.drawCircle(cx, cy, rad, overlayPaint);
        playPath.reset();
        float tri = rad * 0.5f;
        playPath.moveTo(cx - tri * 0.6f, cy - tri);
        playPath.lineTo(cx - tri * 0.6f, cy + tri);
        playPath.lineTo(cx + tri, cy);
        playPath.close();
        overlayPaint.setColor(Color.WHITE);
        canvas.drawPath(playPath, overlayPaint);
    }

    private void drawLabel(Canvas canvas, int l, int t, int r, int b) {
        if (label == null) return;
        if (labelPaint == null) {
            labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            labelPaint.setColor(0xFF6B7280);
            labelPaint.setTextAlign(Paint.Align.CENTER);
        }
        float w = r - l;
        String ext = "";
        int dot = label.lastIndexOf('.');
        if (dot >= 0 && dot < label.length() - 1 && label.length() - dot <= 6) {
            ext = label.substring(dot + 1).toUpperCase(java.util.Locale.ROOT);
        }
        float cy = (t + b) / 2f;
        labelPaint.setFakeBoldText(true);
        labelPaint.setTextSize(w * 0.2f);
        if (!ext.isEmpty()) canvas.drawText(ext, (l + r) / 2f, cy, labelPaint);
        labelPaint.setFakeBoldText(false);
        labelPaint.setTextSize(w * 0.1f);
        CharSequence name = android.text.TextUtils.ellipsize(label, new android.text.TextPaint(labelPaint),
                w - 12f, android.text.TextUtils.TruncateAt.MIDDLE);
        canvas.drawText(name.toString(), (l + r) / 2f, cy + w * 0.16f, labelPaint);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        clearPendingTarget();
    }
}
