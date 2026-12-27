package com.callx.app.utils;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.bumptech.glide.Glide;
import com.callx.app.core.R;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Share / Download / Set-as-wallpaper for the avatar-zoom dialog. Nothing here runs until
 * the user taps. The bytes come from Glide's disk cache (the viewer has just loaded the
 * same url), so the network is used only if that entry is missing.
 */
final class AvatarPhotoActions {

    private AvatarPhotoActions() {}

    private interface FileJob {
        /** Runs on a background thread; returns what to run on the main thread. */
        Runnable run(File source, String mime, String ext) throws Exception;
    }

    /** One action at a time: repeated taps while one is running are ignored. */
    private static volatile boolean busy;

    static void share(Context ctx, String url) {
        withFile(ctx, url, (source, mime, ext) -> {
            Uri uri = shareableCopy(ctx, source, url, ext);
            Intent send = new Intent(Intent.ACTION_SEND)
                .setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(android.content.ClipData.newRawUri(null, uri));
            return () -> ctx.startActivity(Intent.createChooser(send, null));
        });
    }

    /** Hands the photo to the system's "set as" chooser (crop + wallpaper), no permission needed. */
    static void setAsWallpaper(Context ctx, String url) {
        withFile(ctx, url, (source, mime, ext) -> {
            Uri uri = shareableCopy(ctx, source, url, ext);
            Intent attach = new Intent(Intent.ACTION_ATTACH_DATA)
                .addCategory(Intent.CATEGORY_DEFAULT)
                .setDataAndType(uri, mime)
                .putExtra("mimeType", mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            attach.setClipData(android.content.ClipData.newRawUri(null, uri));
            return () -> ctx.startActivity(Intent.createChooser(attach, null));
        });
    }

    static void download(Context ctx, String url) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            Activity activity = activityOf(ctx);
            if (activity != null) {
                ActivityCompat.requestPermissions(activity,
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 0);
                toast(ctx, R.string.avatar_zoom_allow_storage);
            }
            return;
        }
        final Context app = ctx.getApplicationContext();
        withFile(ctx, url, (source, mime, ext) -> {
            save(app, source, mime, "CallX2_" + System.currentTimeMillis() + "." + ext);
            return () -> toast(app, R.string.avatar_zoom_saved);
        });
    }

    private static void save(Context app, File source, String mime, String name) throws IOException {
        ContentResolver resolver = app.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CallX2");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri dest = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (dest == null) throw new IOException("MediaStore insert failed");
            try (OutputStream out = resolver.openOutputStream(dest)) {
                copy(source, out);
            } catch (IOException e) {
                resolver.delete(dest, null, null);
                throw e;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(dest, done, null, null);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES), "CallX2");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("No Pictures folder");
            File dest = new File(dir, name);
            try (OutputStream out = new FileOutputStream(dest)) {
                copy(source, out);
            }
            MediaScannerConnection.scanFile(app, new String[]{dest.getPath()}, new String[]{mime}, null);
        }
    }

    private static void withFile(Context ctx, String url, FileJob job) {
        if (busy) return;
        busy = true;
        final Context app = ctx.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        ChatIoExecutor.execute(() -> {
            try {
                File source = Glide.with(app).asFile().load(url).submit().get();
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true; // header only, no bitmap
                BitmapFactory.decodeFile(source.getPath(), bounds);
                String mime = bounds.outMimeType != null ? bounds.outMimeType : "image/jpeg";
                String ext = "image/png".equals(mime) ? "png"
                    : "image/webp".equals(mime) ? "webp" : "jpg";
                Runnable onMain = job.run(source, mime, ext);
                main.post(() -> {
                    busy = false;
                    try {
                        Activity activity = activityOf(ctx);
                        if (activity != null && (activity.isFinishing() || activity.isDestroyed())) return;
                        onMain.run();
                    } catch (RuntimeException e) {
                        toast(app, R.string.avatar_zoom_action_failed);
                    }
                });
            } catch (Exception e) {
                main.post(() -> {
                    busy = false;
                    toast(app, R.string.avatar_zoom_action_failed);
                });
            }
        });
    }

    /** Copy under cacheDir so FileProvider can expose it (Glide's cache files have no image name). */
    private static Uri shareableCopy(Context ctx, File source, String url, String ext) throws IOException {
        File dir = new File(ctx.getCacheDir(), "avatar_share");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("No cache folder");
        File copy = new File(dir, "avatar_" + Integer.toHexString(url.hashCode()) + "." + ext);
        try (OutputStream out = new FileOutputStream(copy)) {
            copy(source, out);
        }
        return FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", copy);
    }

    private static void copy(File source, OutputStream out) throws IOException {
        if (out == null) throw new IOException("No output stream");
        try (InputStream in = new FileInputStream(source)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    private static Activity activityOf(Context ctx) {
        while (ctx instanceof ContextWrapper) {
            if (ctx instanceof Activity) return (Activity) ctx;
            ctx = ((ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }

    private static void toast(Context ctx, int res) {
        Toast.makeText(ctx.getApplicationContext(), res, Toast.LENGTH_SHORT).show();
    }
}
