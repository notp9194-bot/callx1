package com.callx.app.backup;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;
import androidx.work.*;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.MessageMergePolicy;
import com.callx.app.db.dao.MessageDao;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.utils.E2EEncryptionManager;
import com.callx.app.utils.GroupE2EManager;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.common.api.Scope;
import com.google.firebase.auth.FirebaseAuth;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Text-message backup and restore. All methods block: call off the main thread. */
public final class BackupEngine {

    static AuthorizationRequest authRequest() {
        return AuthorizationRequest.builder().setRequestedScopes(Collections.singletonList(
                new Scope("https://www.googleapis.com/auth/drive.appdata"))).build();
    }

    static String uid() {
        return FirebaseAuth.getInstance().getCurrentUser().getUid();
    }

    static String fileName() { return "callx_" + uid() + ".cxb"; }

    static SharedPreferences prefs(Context c) throws Exception {
        MasterKey mk = new MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build();
        return EncryptedSharedPreferences.create(c, "cloud_backup", mk,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM);
    }

    /** Keeps the derived key (never the password) so the daily backup can run, and schedules it. */
    static void remember(Context c, byte[] key, byte[] salt) throws Exception {
        prefs(c).edit().putString("uid", uid())
                .putString("key", Base64.encodeToString(key, Base64.NO_WRAP))
                .putString("salt", Base64.encodeToString(salt, Base64.NO_WRAP)).apply();
        WorkManager.getInstance(c).enqueueUniquePeriodicWork("cloud_backup", ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(BackupWorker.class, 24, TimeUnit.HOURS)
                        .setInitialDelay(24, TimeUnit.HOURS)
                        .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                                .setRequiresBatteryNotLow(true).build())
                        .build());
    }

    static boolean unreadable(String t) { return MessageMergePolicy.isUnreadableText(t); }

    /** @param onlyIfChanged the daily run: skip the upload when nothing differs. Returns the message count. */
    static synchronized int backup(Context c, String token, byte[] key, byte[] salt, boolean onlyIfChanged)
            throws Exception {
        MessageDao dao = AppDatabase.getInstance(c).messageDao();
        File temp = File.createTempFile("backup", ".cxb", c.getCacheDir());
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(uid().getBytes("UTF-8"));
            int count = 0;
            try (Writer w = new BufferedWriter(new OutputStreamWriter(
                    BackupCrypto.encryptTo(temp, key, salt), "UTF-8"))) {
                w.write(new JSONObject().put("uid", uid()).toString());
                w.write('\n');
                String after = "";
                while (true) {
                    List<MessageEntity> page = dao.getTextMessagesForBackup(after, 500);
                    for (MessageEntity m : page) {
                        if (unreadable(m.text)) continue;
                        String line = toJson(m).toString();   // JSON escapes newlines
                        digest.update(line.getBytes("UTF-8"));
                        w.write(line);
                        w.write('\n');
                        count++;
                    }
                    if (page.size() < 500) break;
                    after = page.get(page.size() - 1).id;
                }
            }
            if (count == 0) throw new IllegalStateException("Backup karne ke liye koi message nahi mila");
            String hash = Base64.encodeToString(digest.digest(), Base64.NO_WRAP);
            DriveStore drive = new DriveStore(token);
            if (onlyIfChanged && hash.equals(prefs(c).getString("hash", ""))
                    && drive.list(fileName()).length() > 0) return count;
            drive.upload(fileName(), temp);
            JSONArray files = drive.list(fileName());
            for (int i = 2; i < files.length(); i++) drive.delete(files.getJSONObject(i).getString("id")); // keep 2
            prefs(c).edit().putLong("last", System.currentTimeMillis()).putString("hash", hash).apply();
            return count;
        } finally {
            temp.delete();
        }
    }

    private static JSONObject toJson(MessageEntity m) throws Exception {
        return new JSONObject()
                .put("id", m.id).putOpt("chatId", m.chatId).putOpt("senderId", m.senderId)
                .putOpt("senderName", m.senderName).put("text", m.text)
                .putOpt("timestamp", m.timestamp).putOpt("status", m.status)
                .putOpt("isGroup", m.isGroup).putOpt("replyToId", m.replyToId)
                .putOpt("replyToText", unreadable(m.replyToText) ? null : m.replyToText)
                .putOpt("replyToSenderName", m.replyToSenderName).putOpt("replyToType", m.replyToType)
                .putOpt("edited", m.edited).putOpt("editedAt", m.editedAt);
    }

    private static MessageEntity fromJson(JSONObject o) throws Exception {
        MessageEntity m = new MessageEntity();
        m.id = o.getString("id");
        m.type = "text";
        m.chatId = o.optString("chatId", null);
        m.senderId = o.optString("senderId", null);
        m.senderName = o.optString("senderName", null);
        m.timestamp = o.has("timestamp") ? o.getLong("timestamp") : null;
        m.status = o.optString("status", null);
        m.isGroup = o.optBoolean("isGroup");
        m.replyToId = o.optString("replyToId", null);
        m.replyToText = o.optString("replyToText", null);
        m.replyToSenderName = o.optString("replyToSenderName", null);
        m.replyToType = o.optString("replyToType", null);
        if (o.has("edited")) m.edited = o.getBoolean("edited");
        if (o.has("editedAt")) m.editedAt = o.getLong("editedAt");
        m.text = o.getString("text");
        return m;
    }

    /** Keeps only the newest entries: the plaintext caches are bounded anyway. */
    private static Map<String, String> newest(final int max) {
        return new LinkedHashMap<String, String>() {
            @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > max; }
        };
    }

    /** Adds missing messages and fills "unable to decrypt" rows. Never overwrites readable text. */
    static int restore(Context c, BufferedReader in) throws Exception {
        if (!uid().equals(new JSONObject(in.readLine()).getString("uid")))
            throw new IllegalStateException("Ye backup dusre account ka hai");
        AppDatabase db = AppDatabase.getInstance(c);
        Map<String, String> own = newest(E2EEncryptionManager.MAX_CACHED_SENT_PLAINTEXT);
        Map<String, String> ownGroup = newest(GroupE2EManager.MAX_CACHED_PLAINTEXT);
        Map<String, String> recv = newest(E2EEncryptionManager.MAX_CACHED_RECV_PLAINTEXT);
        Map<String, String> recvGroup = newest(GroupE2EManager.MAX_CACHED_PLAINTEXT);
        List<MessageEntity> batch = new ArrayList<>(500);
        int restored = 0;
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            MessageEntity m = fromJson(new JSONObject(line));
            boolean mine = uid().equals(m.senderId), group = Boolean.TRUE.equals(m.isGroup);
            (mine ? (group ? ownGroup : own) : (group ? recvGroup : recv)).put(m.id, m.text);
            batch.add(m);
            if (batch.size() == 500) restored += insert(db, batch);
        }
        restored += insert(db, batch);
        // one write per cache, so a later server resync can still read sent and received messages
        E2EEncryptionManager.getInstance(c).cacheRecvPlaintexts(recv);
        GroupE2EManager.getInstance(c).cacheRecvPlaintexts(recvGroup);
        E2EEncryptionManager.getInstance(c).cacheOwnPlaintexts(own);
        GroupE2EManager.getInstance(c).cacheOwnPlaintexts(ownGroup);
        return restored;
    }

    /** One transaction per 500 messages. Empties the batch. */
    private static int insert(AppDatabase db, List<MessageEntity> batch) {
        if (batch.isEmpty()) return 0;
        final int[] count = {0};
        db.runInTransaction(() -> {
            MessageDao dao = db.messageDao();
            List<String> ids = new ArrayList<>(batch.size());
            for (MessageEntity m : batch) ids.add(m.id);
            Map<String, MessageEntity> local = new HashMap<>();
            for (MessageEntity l : dao.getMessagesByIds(ids)) local.put(l.id, l);
            List<MessageEntity> write = new ArrayList<>(batch.size());
            for (MessageEntity m : batch) {
                MessageEntity old = local.get(m.id);
                if (old == null) { write.add(m); continue; }
                if (!unreadable(old.text) || Boolean.TRUE.equals(old.deleted)
                        || "hidden_me".equals(old.viewOnceState)) continue;
                old.text = m.text;
                write.add(old);
            }
            dao.insertMessages(write);
            count[0] = write.size();
        });
        batch.clear();
        return count[0];
    }
}
