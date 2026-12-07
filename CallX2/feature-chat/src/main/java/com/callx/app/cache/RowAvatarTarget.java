package com.callx.app.cache;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;

import androidx.annotation.DrawableRes;
import androidx.annotation.Nullable;

/**
 * v1124 — avatar for a RecyclerView member row (Message info sheet, Seen-by screen) on the SAME bitmap
 * pipeline the chat list uses (ChatAvatarBinder.rowUrl / peekRow / bindRow):
 *  - plain ImageView: the pipeline bitmap is already circle-cropped, so no CircleImageView BitmapShader and no
 *    second circle draw per image set;
 *  - zero Glide request per bind: an L1/L2 hit is a synchronous setImageBitmap, a miss is one deduped HIGH
 *    bindRow() (joins a warmRow() that is already in flight);
 *  - same row-tier key as the chat list / group member screens, so their warm bitmaps hit here.
 * One instance per ViewHolder. All methods are main-thread only.
 */
public final class RowAvatarTarget {

    private static final ViewOutlineProvider OVAL = new ViewOutlineProvider() {
        @Override public void getOutline(View v, Outline o) { o.setOval(0, 0, v.getWidth(), v.getHeight()); }
    };

    private final ImageView iv;
    private final int placeholderRes;
    @Nullable private String curUrl;          // url currently shown or loading
    @Nullable private Bitmap shown;           // bitmap currently set (null = placeholder)
    private boolean loading;
    @Nullable private AvatarBitmapPipeline.Cancelable handle;

    private final AvatarBitmapPipeline.Callback cb = new AvatarBitmapPipeline.Callback() {
        @Override public void onBitmap(@Nullable Bitmap b) {
            loading = false;
            handle = null;
            if (b == null || b.isRecycled() || curUrl == null) return;
            shown = b;
            iv.setImageBitmap(b);
        }
    };

    public RowAvatarTarget(ImageView iv, @DrawableRes int placeholderRes) {
        this.iv = iv;
        this.placeholderRes = placeholderRes;
        // One-time GPU oval clip: makes the placeholder drawable round too (the loaded bitmap already is).
        iv.setOutlineProvider(OVAL);
        iv.setClipToOutline(true);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
    }

    /** {@code rowUrl} = ChatAvatarBinder.rowUrl(...) computed ONCE when the row was built (null/empty = no photo). */
    public void set(Context ctx, @Nullable String rowUrl) {
        if (rowUrl == null || rowUrl.isEmpty()) {
            cancel();
            if (curUrl != null || shown != null) { curUrl = null; shown = null; iv.setImageResource(placeholderRes); }
            return;
        }
        if (rowUrl.equals(curUrl) && (shown != null || loading)) return;   // same url already shown / loading

        cancel();
        curUrl = rowUrl;
        final Bitmap hit = ChatAvatarBinder.peekRow(ctx, rowUrl);          // L1/L2 memory, no allocation
        if (hit != null && !hit.isRecycled()) {
            shown = hit;
            iv.setImageBitmap(hit);
            return;
        }
        if (shown != null) { shown = null; iv.setImageResource(placeholderRes); }
        else if (iv.getDrawable() == null) iv.setImageResource(placeholderRes);
        loading = true;
        handle = ChatAvatarBinder.bindRow(ctx, rowUrl, cb);
        if (!loading) handle = null;                                       // delivered synchronously
    }

    /** RecyclerView recycle: stop the in-flight load. Current url/bitmap are kept for a free same-user rebind. */
    public void cancel() {
        final AvatarBitmapPipeline.Cancelable h = handle;
        handle = null;
        if (loading) {
            loading = false;
            if (h != null) h.cancel();
        }
    }
}
