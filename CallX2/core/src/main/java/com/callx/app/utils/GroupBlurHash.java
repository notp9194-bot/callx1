package com.callx.app.utils;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.util.Log;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.FutureTarget;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Blur placeholder for group photos / videos. Group media is not E2E, so the hash goes in Message#blurHash
 * (1:1 carries it inside the key envelope instead).
 */
public final class GroupBlurHash {
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);

    private GroupBlurHash() {}

    /** Runs beside the upload / other files. The result is null if there is no preview. */
    public static Future<String> start(Context context, Uri uri) {
        final Context app = context.getApplicationContext();
        return POOL.submit(() -> of(app, uri));
    }

    /** Waits for the hash; null on failure. Off the main thread unless {@code f.isDone()}. */
    public static String get(Future<String> f) {
        if (f == null) return null;
        try {
            return f.get();
        } catch (Exception e) {
            return null;
        }
    }

    /** Blocking; call off the main thread. null if the file cannot be read in time. */
    public static String of(Context context, Uri uri) {
        final Context app = context.getApplicationContext();
        FutureTarget<Bitmap> target = null;
        try {
            // Glide handles photo rotation and takes a frame from videos.
            target = Glide.with(app).asBitmap().load(uri).disallowHardwareConfig().override(64, 64).fitCenter().submit();
            return ThumbHash.encode(target.get(2, TimeUnit.SECONDS));
        } catch (Exception e) {
            Log.w("GroupBlurHash", "no preview", e);
            return null;
        } finally {
            if (target != null) Glide.with(app).clear(target);
        }
    }
}
