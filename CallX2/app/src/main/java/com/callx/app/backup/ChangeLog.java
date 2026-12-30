package com.callx.app.backup;

import android.database.Cursor;
import androidx.sqlite.db.SupportSQLiteDatabase;
import com.callx.app.db.AppDatabase;
import java.util.ArrayList;
import java.util.List;

/**
 * SQLite triggers note the id of every message that is added, edited or removed, so a backup reads
 * only those rows. Ids move to backup_work for a run and are dropped only when the run succeeds.
 */
final class ChangeLog {
    /** Same filter as MessageDao.getTextMessagesForBackup. */
    static final String INCLUDED = "((text IS NOT NULL AND text != '') OR mediaUrl IS NOT NULL "
            + "OR voiceUrl IS NOT NULL OR mediaItemsJson IS NOT NULL) "
            + "AND (deleted IS NULL OR deleted = 0) AND (viewOnce IS NULL OR viewOnce = 0) "
            + "AND (expiresAt IS NULL OR expiresAt = 0) "
            + "AND (status IS NULL OR status NOT IN ('pending','uploading','failed')) "
            + "AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me')";

    private final SupportSQLiteDatabase db;

    ChangeLog(AppDatabase room) { db = room.getOpenHelper().getWritableDatabase(); }

    /** false when the triggers were missing (first run, or the table was rebuilt): scan everything. */
    boolean ready() {
        db.execSQL("CREATE TABLE IF NOT EXISTS backup_dirty (id TEXT PRIMARY KEY NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS backup_work (id TEXT PRIMARY KEY NOT NULL)");
        try (Cursor c = db.query("SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' "
                + "AND name IN ('backup_ai','backup_au','backup_ad')")) {
            if (c.moveToFirst() && c.getInt(0) == 3) return true;
        }
        trigger("backup_ai", "INSERT", note("new.id"));
        trigger("backup_au", "UPDATE", note("new.id") + note("old.id"));
        trigger("backup_ad", "DELETE", note("old.id"));
        return false;
    }

    // NOT EXISTS, not OR IGNORE: the outer statement's conflict rule would override it and could abort a write
    private static String note(String id) {
        return "INSERT INTO backup_dirty(id) SELECT " + id
                + " WHERE NOT EXISTS (SELECT 1 FROM backup_dirty WHERE id = " + id + "); ";
    }

    private void trigger(String name, String event, String body) {
        db.execSQL("DROP TRIGGER IF EXISTS " + name);
        db.execSQL("CREATE TRIGGER " + name + " AFTER " + event + " ON messages BEGIN " + body + "END");
    }

    /** Ids changed since the last successful run. */
    List<String> claim() {
        db.beginTransaction();
        try {
            db.execSQL("INSERT OR IGNORE INTO backup_work SELECT id FROM backup_dirty");
            db.execSQL("DELETE FROM backup_dirty");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return strings("SELECT id FROM backup_work");
    }

    /** The claimed ids that still belong in a backup. */
    List<String> included() {
        return strings("SELECT id FROM messages WHERE " + INCLUDED + " AND id IN (SELECT id FROM backup_work)");
    }

    /** The run succeeded. Rows still waiting for a media key are looked at again next time. */
    void finish(List<String> waiting) {
        db.beginTransaction();
        try {
            db.execSQL("DELETE FROM backup_work");
            for (String id : waiting) {
                db.execSQL("INSERT OR IGNORE INTO backup_dirty(id) VALUES (?)", new Object[]{id});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    int chatCount() {
        try (Cursor c = db.query("SELECT COUNT(DISTINCT chatId) FROM messages WHERE " + INCLUDED)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    /** mediaUrl, voiceUrl, mediaItemsJson of every backed-up message that has media. */
    Cursor mediaColumns() {
        return db.query("SELECT mediaUrl, voiceUrl, mediaItemsJson FROM messages WHERE " + INCLUDED
                + " AND (mediaUrl IS NOT NULL OR voiceUrl IS NOT NULL OR mediaItemsJson IS NOT NULL)");
    }

    private List<String> strings(String sql) {
        List<String> out = new ArrayList<>();
        try (Cursor c = db.query(sql)) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }
}
