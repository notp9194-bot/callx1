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
import com.callx.app.utils.KeyArchive;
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

    private static SharedPreferences cachedPrefs;

    static synchronized SharedPreferences prefs(Context c) throws Exception {
        if (cachedPrefs != null) return cachedPrefs;
        c = c.getApplicationContext();
        MasterKey mk = new MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build();
        return cachedPrefs = EncryptedSharedPreferences.create(c, "cloud_backup", mk,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM);
    }

    /** Keeps the derived key (never the password) so the daily backup can run, and schedules it. */
    static void remember(Context c, byte[] key, byte[] salt) throws Exception {
        prefs(c).edit().putString("uid", uid())
                .putString("key", Base64.encodeToString(key, Base64.NO_WRAP))
                .putString("salt", Base64.encodeToString(salt, Base64.NO_WRAP)).apply();
        schedule(c, false);
    }

    static SharedPreferences settings(Context c) {
        return c.getSharedPreferences("backup_settings", Context.MODE_PRIVATE);
    }

    /** Applies the chosen frequency (1 = daily, 7 = weekly, 0 = off) and network rule. */
    static void schedule(Context c, boolean changed) {
        int days = settings(c).getInt("days", 1);
        WorkManager wm = WorkManager.getInstance(c);
        if (days == 0) { wm.cancelUniqueWork("cloud_backup"); return; }
        NetworkType net = settings(c).getBoolean("wifi", true) ? NetworkType.UNMETERED : NetworkType.CONNECTED;
        wm.enqueueUniquePeriodicWork("cloud_backup",
                changed ? ExistingPeriodicWorkPolicy.REPLACE : ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(BackupWorker.class, days, TimeUnit.DAYS)
                        .setInitialDelay(days, TimeUnit.DAYS)
                        .setConstraints(new Constraints.Builder().setRequiredNetworkType(net)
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
                        boolean media = m.mediaUrl != null || m.voiceUrl != null;
                        if (!media && unreadable(m.text)) continue;
                        JSONObject row = toJson(m);
                        if (media) addKeys(c, m, row);
                        String line = row.toString();   // JSON escapes newlines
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
            String recovery = prefs(c).getString("recovery", null);
            if (recovery == null) recovery = RecoveryKey.create();
            JSONObject props = new JSONObject().put("rk", RecoveryKey.wrap(key, recovery));
            String passkey = prefs(c).getString("pksecret", null);
            if (passkey != null) props.put("pk", RecoveryKey.wrap(key, passkey));
            drive.upload(fileName(), temp, props);
            prefs(c).edit().putString("recovery", recovery).putString("email", drive.accountEmail())
                    .putLong("size", temp.length()).putInt("count", count).apply();
            JSONArray files = drive.list(fileName());
            String keep = files.getJSONObject(largest(files)).getString("id");
            for (int i = 2; i < files.length(); i++) {   // newest 2, plus the biggest ever
                String id = files.getJSONObject(i).getString("id");
                if (!id.equals(keep)) drive.delete(id);
            }
            prefs(c).edit().putLong("last", System.currentTimeMillis()).putString("hash", hash).apply();
            return count;
        } finally {
            temp.delete();
        }
    }

    static int largest(JSONArray files) throws Exception {
        int best = 0;
        for (int i = 1; i < files.length(); i++) {
            if (files.getJSONObject(i).optLong("size") > files.getJSONObject(best).optLong("size")) best = i;
        }
        return best;
    }

    /** Puts the opened media keys next to the message, so a new install can open the files. */
    private static void addKeys(Context c, MessageEntity m, JSONObject row) throws Exception {
        String[][] pairs = {{m.mediaKeyEnc, "mediaKey", ":mk"}, {m.voiceKeyEnc, "voiceKey", ":voice:mk"}};
        for (String[] p : pairs) {
            if (p[0] == null || p[0].isEmpty()) continue;
            String plain = KeyArchive.find(c, p[0]);
            if (plain == null && !uid().equals(m.senderId)) {   // never opened here: open it now
                if (Boolean.TRUE.equals(m.isGroup) && GroupE2EManager.isEncrypted(p[0]))
                    GroupE2EManager.getInstance(c).decryptGroupMessage(p[0], m.chatId, m.senderId, m.id + p[2]);
                else E2EEncryptionManager.getInstance(c).decrypt(p[0], m.senderId, m.id + p[2]);
                plain = KeyArchive.find(c, p[0]);
            }
            if (plain != null) row.put(p[1], plain);
        }
    }

    private static JSONObject toJson(MessageEntity m) throws Exception {
        return new JSONObject()
                .put("id", m.id).putOpt("type", m.type).putOpt("chatId", m.chatId).putOpt("senderId", m.senderId)
                .putOpt("senderName", m.senderName).putOpt("text", unreadable(m.text) ? null : m.text)
                .putOpt("mediaUrl", m.mediaUrl).putOpt("thumbnailUrl", m.thumbnailUrl)
                .putOpt("mediaKeyEnc", m.mediaKeyEnc).putOpt("voiceUrl", m.voiceUrl)
                .putOpt("voiceKeyEnc", m.voiceKeyEnc).putOpt("fileName", m.fileName)
                .putOpt("fileSize", m.fileSize).putOpt("duration", m.duration).putOpt("caption", m.caption)
                .putOpt("mediaResourceType", m.mediaResourceType).putOpt("thumbInlineData", m.thumbInlineData)
                .putOpt("mediaWidth", m.mediaWidth).putOpt("mediaHeight", m.mediaHeight)
                .putOpt("timestamp", m.timestamp).putOpt("status", m.status)
                .putOpt("isGroup", m.isGroup).putOpt("replyToId", m.replyToId)
                .putOpt("replyToText", unreadable(m.replyToText) ? null : m.replyToText)
                .putOpt("replyToSenderName", m.replyToSenderName).putOpt("replyToType", m.replyToType)
                .putOpt("edited", m.edited).putOpt("editedAt", m.editedAt);
    }

    private static MessageEntity fromJson(JSONObject o) throws Exception {
        MessageEntity m = new MessageEntity();
        m.id = o.getString("id");
        m.type = o.optString("type", "text");
        m.mediaUrl = o.optString("mediaUrl", null);
        m.thumbnailUrl = o.optString("thumbnailUrl", null);
        m.mediaKeyEnc = o.optString("mediaKeyEnc", null);
        m.voiceUrl = o.optString("voiceUrl", null);
        m.voiceKeyEnc = o.optString("voiceKeyEnc", null);
        m.fileName = o.optString("fileName", null);
        m.fileSize = o.has("fileSize") ? o.getLong("fileSize") : null;
        m.duration = o.has("duration") ? o.getLong("duration") : null;
        m.caption = o.optString("caption", null);
        m.mediaResourceType = o.optString("mediaResourceType", null);
        m.thumbInlineData = o.optString("thumbInlineData", null);
        m.mediaWidth = o.has("mediaWidth") ? o.getInt("mediaWidth") : null;
        m.mediaHeight = o.has("mediaHeight") ? o.getInt("mediaHeight") : null;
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
        m.text = o.optString("text", null);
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
        Map<String, String> keys = new HashMap<>();
        int restored = 0;
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            JSONObject row = new JSONObject(line);
            MessageEntity m = fromJson(row);
            if (m.mediaKeyEnc != null && row.has("mediaKey")) keys.put(m.mediaKeyEnc, row.getString("mediaKey"));
            if (m.voiceKeyEnc != null && row.has("voiceKey")) keys.put(m.voiceKeyEnc, row.getString("voiceKey"));
            boolean mine = uid().equals(m.senderId), group = Boolean.TRUE.equals(m.isGroup);
            if (m.text != null) (mine ? (group ? ownGroup : own) : (group ? recvGroup : recv)).put(m.id, m.text);
            batch.add(m);
            if (batch.size() == 500) restored += insert(db, batch);
        }
        restored += insert(db, batch);
        KeyArchive.noteAll(c, keys);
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
