package com.callx.app.utils;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.exifinterface.media.ExifInterface;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Front-camera stills: make the SAVED photo match the (mirrored) preview the user composed it in.
 * <p>
 * CameraX shows a mirrored preview for the front lens but saves the un-mirrored sensor image, so left/right appeared
 * swapped the moment the capture came back. CameraX's own fix (ImageCapture.Metadata#setReversedHorizontal) only writes an
 * EXIF FLIP tag; the app's send path (ImageCompressor re-decodes with BitmapFactory and honours only EXIF rotation) drops it,
 * so the mirror would be lost on send. We therefore bake the flip into the pixels (rotate per EXIF → mirror → save with
 * normal orientation). Run OFF the main thread: ~0.2–0.4 s for a 12 MP photo.
 */
public final class FrontPhotoMirror {

    private static final String TAG = "FrontPhotoMirror";
    private static final int MAX_SIDE = 4096;     // bounds decode memory for very high-MP sensors

    private FrontPhotoMirror() {}

    /** @return true if the file now holds the mirrored pixels; false = left untouched (caller just uses it as-is). */
    public static boolean flipInPlace(@NonNull ContentResolver cr, @NonNull Uri uri) {
        Bitmap src = null, out = null;
        try {
            int degrees = 0;
            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) return false;
                switch (new ExifInterface(in).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    case ExifInterface.ORIENTATION_ROTATE_90:  degrees = 90;  break;
                    case ExifInterface.ORIENTATION_ROTATE_180: degrees = 180; break;
                    case ExifInterface.ORIENTATION_ROTATE_270: degrees = 270; break;
                    default: degrees = 0;
                }
            }
            final BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) return false;
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false;
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2;

            final BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) return false;
                src = BitmapFactory.decodeStream(in, null, o);
            }
            if (src == null) return false;

            final Matrix m = new Matrix();
            if (degrees != 0) m.postRotate(degrees);   // bake EXIF rotation …
            m.postScale(-1f, 1f);                      // … then mirror in DISPLAY orientation
            out = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);

            // "wt" truncates: the new (EXIF-less, upright) JPEG fully replaces the original.
            try (OutputStream os = cr.openOutputStream(uri, "wt")) {
                if (os == null) return false;
                if (!out.compress(Bitmap.CompressFormat.JPEG, 95, os)) return false;
            }
            return true;
        } catch (Throwable t) {                         // incl. OOM: keep the un-mirrored original rather than lose the photo
            Log.w(TAG, "front mirror skipped: " + t);
            return false;
        } finally {
            if (src != null && src != out) src.recycle();
            if (out != null) out.recycle();
        }
    }
}
