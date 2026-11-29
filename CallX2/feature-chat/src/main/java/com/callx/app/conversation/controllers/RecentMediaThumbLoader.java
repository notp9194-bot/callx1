package com.callx.app.conversation.controllers;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.CancellationSignal;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Priority;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.data.DataFetcher;
import com.bumptech.glide.load.model.ModelLoader;
import com.bumptech.glide.load.model.ModelLoaderFactory;
import com.bumptech.glide.load.model.MultiModelLoaderFactory;
import com.bumptech.glide.signature.ObjectKey;

import java.io.IOException;

/**
 * Serves grid thumbnails from MediaStore's own pre-generated thumbnails
 * ({@code ContentResolver#loadThumbnail}, API 29+) instead of Glide decoding every full-size JPEG /
 * extracting a video frame itself. On any failure the request's {@code error()} fallback (the plain
 * uri load) takes over, see RecentMediaGridAdapter#thumbRequest.
 */
public final class RecentMediaThumbLoader implements ModelLoader<RecentMediaThumb, Bitmap> {

    private final Context app;

    private RecentMediaThumbLoader(Context app) { this.app = app; }

    @Nullable @Override
    public LoadData<Bitmap> buildLoadData(@NonNull RecentMediaThumb model, int width, int height,
                                          @NonNull Options options) {
        return new LoadData<>(new ObjectKey(model), new Fetcher(app, model));
    }

    @Override public boolean handles(@NonNull RecentMediaThumb model) {
        return Build.VERSION.SDK_INT >= 29;
    }

    public static final class Factory implements ModelLoaderFactory<RecentMediaThumb, Bitmap> {
        private final Context app;
        public Factory(Context context) { this.app = context.getApplicationContext(); }
        @NonNull @Override
        public ModelLoader<RecentMediaThumb, Bitmap> build(@NonNull MultiModelLoaderFactory f) {
            return new RecentMediaThumbLoader(app);
        }
        @Override public void teardown() { }
    }

    private static final class Fetcher implements DataFetcher<Bitmap> {
        private final Context app;
        private final RecentMediaThumb model;
        private final CancellationSignal cancel = new CancellationSignal();

        Fetcher(Context app, RecentMediaThumb model) { this.app = app; this.model = model; }

        @Override
        public void loadData(@NonNull Priority priority, @NonNull DataCallback<? super Bitmap> callback) {
            if (Build.VERSION.SDK_INT < 29) {
                callback.onLoadFailed(new IOException("loadThumbnail needs API 29"));
                return;
            }
            try {
                final int s = Math.max(1, model.size);
                Bitmap b = app.getContentResolver().loadThumbnail(model.uri, new Size(s, s), cancel);
                if (b == null) callback.onLoadFailed(new IOException("null thumbnail"));
                else callback.onDataReady(b);
            } catch (Exception e) {
                callback.onLoadFailed(e); // -> request.error() fallback loads the uri the old way
            }
        }

        @Override public void cleanup() { }
        @Override public void cancel() { cancel.cancel(); }
        @NonNull @Override public Class<Bitmap> getDataClass() { return Bitmap.class; }
        @NonNull @Override public DataSource getDataSource() { return DataSource.LOCAL; }
    }
}
