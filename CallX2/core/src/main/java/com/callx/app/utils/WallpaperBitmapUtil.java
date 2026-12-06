package com.callx.app.utils;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;

import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * v1072 — wallpaper decode / save helpers (background-thread only).
 *
 * Decode strategy: read bounds first, pick a power-of-two inSampleSize so the decoded bitmap is at most
 * {@code maxDim} on its long side (a 12 MP gallery photo never lands in memory at full size), then
 * apply the EXIF rotation so portrait phone photos are not shown sideways. The result is only used
 * for the crop preview and the one-time bake; the chat itself loads the small baked JPEG.
 */
public final class WallpaperBitmapUtil {

    private WallpaperBitmapUtil() {}

    /** Decodes {@code uri} downsampled to ~{@code maxDim} px (long side) with EXIF rotation applied, or null. */
    public static Bitmap decode(Context ctx, Uri uri, int maxDim) {
        final Context app = ctx.getApplicationContext();
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            // v1073: one pass, native scaled decode (JPEG DCT scaling), EXIF orientation handled by the
            // decoder itself — replaces 3 stream opens + a separate rotate copy. Software allocator
            // because the bitmap is drawn on a Canvas for the bake (hardware bitmaps can't be).
            try {
                final android.graphics.ImageDecoder.Source src =
                        android.graphics.ImageDecoder.createSource(app.getContentResolver(), uri);
                return android.graphics.ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                    final int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    final float k = Math.min(1f, maxDim / (float) Math.max(w, h));
                    if (k < 1f) decoder.setTargetSize(Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)));
                    decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
                });
            } catch (Throwable ignored) { /* fall through to the BitmapFactory path */ }
        }
        try {
            final BitmapFactory.Options b = new BitmapFactory.Options();
            b.inJustDecodeBounds = true;
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                BitmapFactory.decodeStream(in, null, b);
            }
            if (b.outWidth <= 0 || b.outHeight <= 0) return null;
            int sample = 1;
            while ((Math.max(b.outWidth, b.outHeight) / (sample * 2)) >= maxDim) sample *= 2;

            final BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp;
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                bmp = BitmapFactory.decodeStream(in, null, o);
            }
            if (bmp == null) return null;

            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in != null) {
                    orientation = new ExifInterface(in).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                }
            } catch (Throwable ignored) { /* no EXIF -> as is */ }

            final Matrix m = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90:  m.postRotate(90);  break;
                case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); break;
                case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); break;
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL:   m.postScale(1, -1); break;
                case ExifInterface.ORIENTATION_TRANSPOSE:  m.postRotate(90);  m.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_TRANSVERSE: m.postRotate(270); m.postScale(-1, 1); break;
                default: return bmp;
            }
            final Bitmap rot = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rot != bmp) bmp.recycle();
            return rot;
        } catch (Throwable t) {
            return null;   // OOM / revoked permission / corrupt file -> caller shows a toast
        }
    }

    /** Writes {@code bmp} as a JPEG to exactly {@code f}; true on success. */
    public static boolean saveJpegTo(File f, Bitmap bmp, int quality) {
        try (java.io.BufferedOutputStream out =
                     new java.io.BufferedOutputStream(new FileOutputStream(f), 64 * 1024)) {
            return bmp.compress(Bitmap.CompressFormat.JPEG, quality, out);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Writes {@code bmp} as a JPEG into the wallpaper dir; returns the file or null. */
    public static File saveJpeg(Context ctx, Bitmap bmp, int quality) {
        try {
            final File dir = ChatWallpaperManager.wallpaperDir(ctx);
            final File f = new File(dir, "wp_" + System.currentTimeMillis() + ".jpg");
            try (java.io.BufferedOutputStream out =
                         new java.io.BufferedOutputStream(new FileOutputStream(f), 64 * 1024)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out);
            }
            return f;
        } catch (Throwable t) {
            return null;
        }
    }
}
