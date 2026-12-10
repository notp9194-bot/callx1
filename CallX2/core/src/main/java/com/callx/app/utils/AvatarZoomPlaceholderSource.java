package com.callx.app.utils;

import android.graphics.Bitmap;

import androidx.annotation.Nullable;

/**
 * Implemented by custom (non-ImageView) avatar views so the avatar-zoom dialog can start on the avatar's already
 * decoded pixels instead of a generic person icon while the full-size photo loads.
 * See DialogFullscreenHelper.showAvatarZoom().
 */
public interface AvatarZoomPlaceholderSource {
    /**
     * The avatar bitmap currently shown by this view, or null if it only shows a placeholder.
     * The bitmap may be shared with a cache: the caller must treat it as read-only and must not recycle it.
     */
    @Nullable Bitmap getZoomPlaceholderBitmap();
}
