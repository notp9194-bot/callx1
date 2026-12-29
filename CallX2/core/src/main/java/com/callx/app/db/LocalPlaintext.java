package com.callx.app.db;

import android.content.Context;
import com.callx.app.db.entity.MessageEntity;

/** Readable text already stored for a message (sent here earlier, or restored from backup). */
public final class LocalPlaintext {
    private LocalPlaintext() {}

    /** Null if there is none, or when called on the main thread (Room refuses the query). */
    public static String find(Context c, String messageId) {
        if (messageId == null) return null;
        try {
            MessageEntity m = AppDatabase.getInstance(c).messageDao().getMessageById(messageId);
            if (m == null || Boolean.TRUE.equals(m.deleted) || MessageMergePolicy.isUnreadableText(m.text)) return null;
            return m.text;
        } catch (Exception e) {
            return null;
        }
    }
}
