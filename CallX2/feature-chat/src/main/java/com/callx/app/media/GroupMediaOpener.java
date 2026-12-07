package com.callx.app.media;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.ChatMediaFreshness;
import com.callx.app.db.ChatMediaRow;
import com.callx.app.db.dao.MessageDao;
import com.callx.app.utils.ChatMediaGalleryBuilder;
import com.callx.app.utils.GalleryIntentHolder;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Opens MediaViewerActivity for a shared-media cell with the same Telegram-style swipe gallery
 * the 1:1 / group chat bubble uses (windowed list from the in-memory ChatMediaGalleryBuilder cache,
 * handed over via GalleryIntentHolder — no Intent serialization).
 *
 * Falls back to the single-item viewer when the tapped message isn't in Room yet (Firebase-only
 * back-filled history) or it's the only media item. Files open via ACTION_VIEW.
 * MediaViewerActivity reads "url"/"type"/"thumbUrl" (the old Info screen sent "mediaUrl"/"mediaType",
 * so the viewer opened blank).
 */
public final class GroupMediaOpener {

    private GroupMediaOpener() {}

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    public static void open(final Activity a, final String groupId, final SharedMediaItem item) {
        if (a == null || item == null) return;
        if ("file".equals(item.type)) {
            try {
                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(item.url)));
            } catch (Exception e) {
                Toast.makeText(a, "Can't open this file", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        final Context app = a.getApplicationContext();
        EXEC.execute(() -> {
            ChatMediaGalleryBuilder.Window win = null;
            try {
                MessageDao dao = AppDatabase.getInstance(app).messageDao();
                ChatMediaFreshness fr = dao.getChatMediaFreshness(groupId);
                int sub = subIndex(item.id);
                ChatMediaGalleryBuilder.Result res =
                        ChatMediaGalleryBuilder.peek(groupId, fr, item.msgId, sub);
                if (res == null) {
                    List<ChatMediaRow> rows = dao.getChatMediaRows(groupId);
                    res = ChatMediaGalleryBuilder.resolve(groupId, rows, fr, item.msgId, sub);
                }
                win = ChatMediaGalleryBuilder.window(res);
            } catch (Throwable t) {
                win = null;
            }
            final ChatMediaGalleryBuilder.Window w = win;
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                try {
                    Intent i = new Intent().setClassName(a.getPackageName(),
                            "com.callx.app.activities.MediaViewerActivity");
                    // Single-item fallbacks (always set — a missed gallery token degrades to this).
                    i.putExtra("url", item.url);
                    i.putExtra("type", item.type);
                    if (item.thumbUrl != null) i.putExtra("thumbUrl", item.thumbUrl);
                    if (w != null && w.localStartIndex >= 0 && w.items.size() > 1) {
                        i.putExtra("galleryItemsToken", GalleryIntentHolder.put(w.items));
                        i.putExtra("startIndex", w.localStartIndex);
                        i.putExtra("galleryChatId", groupId);
                        i.putExtra("galleryWindowStart", w.windowStartGlobal);
                        i.putExtra("galleryTotalCount", w.totalCount);
                    }
                    a.startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(a, "Can't open this item", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private static int subIndex(String cellId) {
        int h = cellId.lastIndexOf('#');
        if (h < 0) return 0;
        try { return Integer.parseInt(cellId.substring(h + 1)); } catch (NumberFormatException e) { return 0; }
    }
}
