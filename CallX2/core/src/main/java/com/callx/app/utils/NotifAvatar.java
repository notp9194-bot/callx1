package com.callx.app.utils;

import android.content.Context;
import android.graphics.*;
import android.net.ConnectivityManager;
import android.util.LruCache;
import androidx.annotation.Nullable;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.FutureTarget;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.ChatListRow;
import com.callx.app.db.entity.GroupEntity;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** v1591: round notification avatar, cached in memory and on disk (Glide). Blocking: never call on main. */
public final class NotifAvatar {
    private static final LruCache<String, Bitmap> MEMORY = new LruCache<>(30);   // about 2.5 MB at 144 px

    private NotifAvatar() {}

    @Nullable public static Bitmap get(Context context, @Nullable String url, boolean allowNetwork) {
        if (url == null || url.isEmpty()) return null;
        Bitmap hit = MEMORY.get(url);
        if (hit != null) return hit;
        Context app = context.getApplicationContext();
        final String small = smallUrl(url);
        Bitmap bmp = load(app, url, false);   // full copy the app already has on disk: free
        if (bmp == null && !small.equals(url)) bmp = load(app, small, false);
        if (bmp == null && allowNetwork) {
            bmp = load(app, small, true);
            if (bmp == null && !small.equals(url)) bmp = load(app, url, true);
        }
        if (bmp != null) MEMORY.put(url, bmp);
        return bmp;
    }

    /** Cloudinary thumbnail (a few KB) instead of the full-size photo / group icon. */
    private static String smallUrl(String url) {
        if (url.startsWith("https://res.cloudinary.com/") && url.contains("/image/upload/")) {
            return url.replaceFirst("/image/upload/", "/image/upload/c_fill,w_144,h_144,q_auto,f_jpg/");
        }
        return url;
    }

    @Nullable private static Bitmap load(Context app, String url, boolean allowNetwork) {
        FutureTarget<Bitmap> target = null;
        try {
            target = Glide.with(app).asBitmap().load(url)
                    .diskCacheStrategy(DiskCacheStrategy.ALL)
                    .onlyRetrieveFromCache(!allowNetwork)
                    .disallowHardwareConfig()
                    .override(144, 144).centerCrop()
                    .submit();
            return circle(target.get(6, TimeUnit.SECONDS));
        } catch (Exception e) {
            return null;
        } finally {
            if (target != null) Glide.with(app).clear(target);
        }
    }

    /** v1593: put recent chats' avatars in Glide's disk cache while the app is open. Unmetered network only. */
    public static void prefetchRecent(Context context) {
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(5000);   // let the first screen paint
                ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm == null) return;
                AppDatabase db = AppDatabase.getInstance(app);
                List<String> urls = new ArrayList<>();
                for (ChatListRow row : db.chatDao().getChatListRowsSync(30)) {
                    urls.add(row.partnerThumb != null && !row.partnerThumb.isEmpty()
                            ? row.partnerThumb : row.partnerPhoto);
                }
                int groups = 0;   // v1594: icons of the 20 most recent groups (already newest first)
                for (GroupEntity g : db.groupDao().getAllGroupsSync()) {
                    if (groups++ >= 20) break;
                    urls.add(g.iconUrl);
                }
                for (String url : urls) {
                    if (cm.isActiveNetworkMetered()) return;
                    if (url == null || url.isEmpty()) continue;
                    FutureTarget<File> target = Glide.with(app).downloadOnly().load(smallUrl(url)).submit();
                    try {
                        target.get(8, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    } finally {
                        Glide.with(app).clear(target);
                    }
                }
            } catch (Exception ignored) {
            }
        }, "notif-avatar-prefetch");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static Bitmap circle(Bitmap src) {
        int size = Math.min(src.getWidth(), src.getHeight());
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        RectF r = new RectF(0, 0, size, size);
        canvas.drawOval(r, paint);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
        int x = (src.getWidth() - size) / 2, y = (src.getHeight() - size) / 2;
        canvas.drawBitmap(src, new Rect(x, y, x + size, y + size), r, paint);
        return out;
    }
}
