package com.callx.app.backup;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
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
import com.callx.app.utils.MediaCache;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.common.api.Scope;
import com.google.firebase.auth.FirebaseAuth;
import java.io.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;
import org.json.JSONArray;
import org.json.JSONObject;

/** Chat backup and restore (messages, plus media files when turned on). All methods block: call off the main thread. */
public final class BackupEngine {

    interface Progress { void at(String what, int done, int total); }

    /** Result of a run: messages handled, and media files that could not be copied. */
    static final class Outcome {
        int messages, mediaFailed;
        /** restore only: media still to be downloaded, handled after the chats are in. */
        Set<String> media = new LinkedHashSet<>();
    }

    static AuthorizationRequest authRequest(Context c) {
        AuthorizationRequest.Builder b = AuthorizationRequest.builder().setRequestedScopes(Collections.singletonList(
                new Scope("https://www.googleapis.com/auth/drive.appdata")));
        String account = settings(c).getString("account", "");
        if (!account.isEmpty()) b.setAccount(new android.accounts.Account(account, "com.google"));
        return b.build();
    }

    /** Called when the Google account changes. The password key is kept. */
    static synchronized void forgetDrive(Context c, String email) throws Exception {
        Manifest.clear(c);
        pendingFile(c).delete();
        c.getSharedPreferences("backup_sessions", Context.MODE_PRIVATE).edit().clear().apply();
        prefs(c).edit().putString("email", email).remove("last").remove("count").remove("chats").remove("used")
                .remove("chatBytes").remove("mediaBytes").remove("mediaState").remove("error").apply();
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

    private static final int MAX_CHANGE_FILES = 20;

    /** Uploads only what changed since the last run; a full file when that is not possible or not worth it. */
    static synchronized Outcome backup(Context c, String token, byte[] key, byte[] salt, Progress progress)
            throws Exception {
        StepTimer timer = new StepTimer(c, "backup");
        MessageDao dao = AppDatabase.getInstance(c).messageDao();
        byte[] mediaKey = mediaKey(c);
        DriveStore drive = new DriveStore(token);
        String recovery = prefs(c).getString("recovery", null);
        if (recovery == null) recovery = RecoveryKey.create();
        String passkey = prefs(c).getString("pksecret", null);
        String identity = sha(Base64.encodeToString(salt, Base64.NO_WRAP) + recovery + passkey
                + Base64.encodeToString(mediaKey, Base64.NO_WRAP));
        JSONObject extras = ChatExtras.collect(c);
        String extrasHash = sha(extras.toString());

        // 1: hash every message and compare with what Drive already has
        Manifest now = new Manifest();
        Manifest old = Manifest.load(c);
        Set<String> urls = new LinkedHashSet<>();
        List<String> changed = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> waiting = new ArrayList<>();   // media key not known yet
        ChangeLog log = new ChangeLog(AppDatabase.getInstance(c));
        boolean tracked = log.ready();
        List<String> touched = log.claim();
        // a full read once a week repairs anything the change log could have missed
        boolean full = !tracked || old == null
                || System.currentTimeMillis() - settings(c).getLong("fullScanAt", 0) > TimeUnit.DAYS.toMillis(7);
        boolean withMedia = settings(c).getBoolean("media", false);
        String prefix = mediaPrefix(mediaKey);
        // media not on Drive yet; null = unknown, look at every message
        Set<String> pending = withMedia ? loadPending(c, prefix) : null;
        if (!withMedia) pendingFile(c).delete();
        boolean allMedia = full || pending == null;
        if (!allMedia) urls.addAll(pending);
        if (full) {
            final int total = dao.countMessagesForBackup();
            String after = "";
            while (true) {
                List<MessageEntity> page = dao.getTextMessagesForBackup(after, 500);
                for (MessageEntity m : page) {
                    if (skip(m)) continue;
                    String hash = rowHash(c, m);
                    now.rows.put(m.id, hash);
                    collectUrls(m, urls);
                    if (waitsForKey(c, m)) waiting.add(m.id);
                    if (old == null || !hash.equals(old.rows.get(m.id))) changed.add(m.id);
                }
                progress.at("Badlaav dekh rahe hain", now.rows.size(), total);
                if (page.size() < 500) break;
                after = page.get(page.size() - 1).id;
            }
            if (old != null) for (String id : old.rows.keySet()) if (!now.rows.containsKey(id)) removed.add(id);
        } else {
            now.rows.putAll(old.rows);
            List<String> ids = log.included();
            Set<String> kept = new HashSet<>();
            for (int i = 0; i < ids.size(); i += 500) {
                for (MessageEntity m : dao.getMessagesByIds(ids.subList(i, Math.min(i + 500, ids.size())))) {
                    if (skip(m)) continue;
                    kept.add(m.id);
                    String hash = rowHash(c, m);
                    now.rows.put(m.id, hash);
                    if (waitsForKey(c, m)) waiting.add(m.id);
                    if (!hash.equals(old.rows.get(m.id))) {
                        changed.add(m.id);
                        collectUrls(m, urls);
                    }
                }
                progress.at("Badlaav dekh rahe hain", Math.min(i + 500, ids.size()), ids.size());
            }
            for (String id : touched) if (!kept.contains(id) && now.rows.remove(id) != null) removed.add(id);
            if (withMedia && allMedia) {
                try (android.database.Cursor cur = log.mediaColumns()) {
                    MessageEntity m = new MessageEntity();
                    while (cur.moveToNext()) {
                        m.mediaUrl = cur.getString(0);
                        m.voiceUrl = cur.getString(1);
                        m.mediaItemsJson = cur.getString(2);
                        collectUrls(m, urls);
                    }
                }
            }
        }
        if (now.rows.isEmpty()) throw new IllegalStateException("Backup karne ke liye koi message nahi mila");
        timer.step("scan", (full ? "full, " : "changes only, ") + now.rows.size() + " messages, "
                + changed.size() + " changed");

        ExecutorService side = Executors.newSingleThreadExecutor();
        Future<Integer> changeFiles = old == null ? null
                : side.submit(() -> drive.listPrefix(changePrefix(old.baseId)).size());
        side.shutdown();   // the submitted listing still runs
        JSONArray bases = drive.list(fileName());
        boolean delta = old != null && bases.length() > 0 && bases.getJSONObject(0).getString("id").equals(old.baseId)
                && old.identity.equals(identity) && old.seq < MAX_CHANGE_FILES
                && changed.size() + removed.size() <= Math.max(200, now.rows.size() * 3 / 10)
                && changeFiles.get() == old.seq;

        timer.step("drive check", delta ? "incremental" : "full");
        Outcome out = new Outcome();
        out.messages = now.rows.size();
        now.identity = identity;
        now.extras = extrasHash;
        if (delta) {
            now.baseId = old.baseId;
            now.seq = old.seq;
        }
        long sent = 0;   // bytes of the change file added by this run
        boolean nothing = delta && changed.isEmpty() && removed.isEmpty() && old.extras.equals(extrasHash);
        if (pending != null) {
            Set<String> wanted = new LinkedHashSet<>(pending);
            wanted.addAll(urls);
            savePending(c, prefix, wanted);
        }
        if (!nothing) {
            File temp = File.createTempFile("backup", ".cxb", c.getCacheDir());
            try {
                try (Writer w = new BufferedWriter(new OutputStreamWriter(
                        BackupCrypto.encryptTo(temp, key, salt), "UTF-8"))) {
                    w.write(new JSONObject().put("uid", uid()).put("v", 3).put("count", now.rows.size())
                            .put("mk", Base64.encodeToString(mediaKey, Base64.NO_WRAP))
                            .put("extras", extras).toString());
                    w.write('\n');
                    if (delta) {
                        for (int i = 0; i < changed.size(); i += 500) {
                            writeRows(c, w, dao.getMessagesByIds(
                                    changed.subList(i, Math.min(i + 500, changed.size()))), now);
                        }
                        for (String id : removed) w.write(new JSONObject().put("del", id).toString() + "\n");
                    } else {
                        int written = 0;
                        String after = "";
                        while (true) {
                            List<MessageEntity> page = dao.getTextMessagesForBackup(after, 500);
                            writeRows(c, w, page, now);
                            written += page.size();
                            progress.at("Messages taiyar ho rahe hain", Math.min(written, now.rows.size()), now.rows.size());
                            if (page.size() < 500) break;
                            after = page.get(page.size() - 1).id;
                        }
                    }
                }
                timer.step("write+encrypt", temp.length() / 1024 + " KB");
                progress.at("Messages upload ho rahe hain", 0, 0);
                if (delta) {
                    now.seq = old.seq + 1;
                    drive.upload(changePrefix(now.baseId) + String.format(Locale.ROOT, "%04d", now.seq),
                            temp, new JSONObject());
                    sent = temp.length();
                } else {
                    JSONObject props = new JSONObject().put("rk", RecoveryKey.wrap(key, recovery));
                    if (passkey != null) props.put("pk", RecoveryKey.wrap(key, passkey));
                    drive.upload(fileName(), temp, props);
                    JSONArray files = drive.list(fileName());
                    now.baseId = files.getJSONObject(0).getString("id");
                    prune(drive, files);
                }
                prefs(c).edit().putString("recovery", recovery).apply();
                if (!delta || prefs(c).getString("email", "").isEmpty())
                    prefs(c).edit().putString("email", drive.accountEmail()).apply();
                now.save(c);
                timer.step("upload messages", "");
            } finally {
                temp.delete();
            }
        }
        SharedPreferences.Editor counts = prefs(c).edit().putInt("count", now.rows.size());
        if (full || !changed.isEmpty() || !removed.isEmpty() || !prefs(c).contains("chats"))
            counts.putInt("chats", log.chatCount());
        counts.apply();
        // messages are safe at this point; media files follow
        log.finish(waiting);
        if (full) settings(c).edit().putLong("fullScanAt", System.currentTimeMillis()).apply();
        boolean onPhone = false;
        if (withMedia) for (String url : urls) {
            if (MediaCache.getCached(c, url) != null) { onPhone = true; break; }
        }
        long chatBytes = prefs(c).getLong("chatBytes", -1), mediaBytes = prefs(c).getLong("mediaBytes", -1);
        if (delta && chatBytes >= 0 && mediaBytes >= 0 && (!withMedia || (!allMedia && !onPhone))) {
            chatBytes += sent;
            timer.step("drive list", "skipped, no new media");
        } else {
            ExecutorService sizes = Executors.newSingleThreadExecutor();
            Future<Long> chats = sizes.submit(() -> drive.sizeOf("callx_" + uid()));
            sizes.shutdown();
            // one listing serves both the upload check and the size shown on screen
            List<JSONObject> media = drive.files("m_" + uid() + "_");
            chatBytes = chats.get();
            AtomicLong mediaSize = new AtomicLong();
            Set<String> there = Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
            for (JSONObject f : media) {
                mediaSize.addAndGet(f.optLong("size"));
                there.add(f.getString("name"));
            }
            timer.step("drive list", media.size() + " media files");
            if (withMedia) out.mediaFailed = uploadMedia(c, drive, mediaKey, urls, there, mediaSize, progress);
            mediaBytes = mediaSize.get();
            if (withMedia) {   // keep only what Drive still lacks
                Set<String> left = new LinkedHashSet<>();
                for (String url : urls) if (!there.contains(mediaName(prefix, url))) left.add(url);
                savePending(c, prefix, left);
            }
        }
        // after a failure the state is not kept, so the next run checks Drive again
        prefs(c).edit().putLong("last", System.currentTimeMillis())
                .putLong("used", chatBytes + mediaBytes)
                .putLong("chatBytes", chatBytes).putLong("mediaBytes", mediaBytes).apply();
        timer.step("upload media", out.mediaFailed + " failed");
        timer.total();
        return out;
    }

    private static File pendingFile(Context c) { return new File(c.getFilesDir(), "backup_media_pending"); }

    /** First line: the media prefix the list belongs to. null when missing or for another key or account. */
    private static Set<String> loadPending(Context c, String prefix) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(pendingFile(c)), "UTF-8"))) {
            if (!prefix.equals(in.readLine())) return null;
            Set<String> urls = new LinkedHashSet<>();
            for (String line = in.readLine(); line != null; line = in.readLine()) urls.add(line);
            return urls;
        } catch (IOException e) {
            return null;
        }
    }

    private static void savePending(Context c, String prefix, Set<String> urls) throws IOException {
        File temp = new File(c.getFilesDir(), "backup_media_pending.tmp");
        try (Writer w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(temp), "UTF-8"))) {
            w.write(prefix + "\n");
            for (String url : urls) w.write(url + "\n");
        }
        if (!temp.renameTo(pendingFile(c))) throw new IOException("Media list save nahi hui");
    }

    private static final ThreadLocal<MessageDigest> SHA = new ThreadLocal<MessageDigest>() {
        @Override protected MessageDigest initialValue() {
            try { return MessageDigest.getInstance("SHA-256"); }
            catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }
    };

    private static String sha(String text) throws Exception {
        return hex(SHA.get().digest(text.getBytes("UTF-8"))).substring(0, 24);
    }

    /** Keys already found once: each lookup otherwise decrypts from encrypted storage. */
    private static final Set<String> knownKeys = Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private static boolean hasKey(Context c, String wire) {
        if (wire == null) return false;
        if (knownKeys.contains(wire)) return true;
        if (KeyArchive.find(c, wire) == null) return false;
        knownKeys.add(wire);
        return true;
    }

    private static boolean waitsForKey(Context c, MessageEntity m) {
        return (m.mediaKeyEnc != null && !m.mediaKeyEnc.isEmpty() && !hasKey(c, m.mediaKeyEnc))
                || (m.voiceKeyEnc != null && !m.voiceKeyEnc.isEmpty() && !hasKey(c, m.voiceKeyEnc));
    }

    /** Changes when the message changes, or when its media key has become known. */
    private static String rowHash(Context c, MessageEntity m) throws Exception {
        boolean mk = hasKey(c, m.mediaKeyEnc);
        boolean vk = hasKey(c, m.voiceKeyEnc);
        return sha(toJson(m).toString() + mk + vk);
    }

    private static void writeRows(Context c, Writer w, List<MessageEntity> rows, Manifest now) throws Exception {
        for (MessageEntity m : rows) {
            if (skip(m)) continue;
            JSONObject row = toJson(m);
            if (m.mediaUrl != null || m.voiceUrl != null || m.mediaItemsJson != null) addKeys(c, m, row);
            w.write(row.toString());   // JSON escapes newlines
            w.write('\n');
            // hash again only if addKeys may have learnt a key, or the message arrived mid-run
            if (m.mediaKeyEnc != null || m.voiceKeyEnc != null || !now.rows.containsKey(m.id))
                now.rows.put(m.id, rowHash(c, m));
        }
    }

    static String changePrefix(String baseId) { return fileName() + ".d." + baseId + "."; }

    /** Keeps the newest 2 full backups plus the biggest one, each with its change files. */
    private static void prune(DriveStore drive, JSONArray files) throws Exception {
        String keep = files.getJSONObject(largest(files)).getString("id");
        for (int i = 2; i < files.length(); i++) {
            String id = files.getJSONObject(i).getString("id");
            if (id.equals(keep)) continue;
            for (String change : drive.listPrefix(changePrefix(id)).values()) drive.delete(change);
            drive.delete(id);
        }
    }

    /** Removes this account's backup from Drive and stops the daily run. */
    static synchronized int delete(Context c, String token, Progress progress) throws Exception {
        DriveStore drive = new DriveStore(token);
        Set<String> ids = new LinkedHashSet<>(drive.listPrefix("m_" + uid() + "_").values());
        ids.addAll(drive.listPrefix("callx_" + uid()).values());
        // full backups share one name, so the by-name map above holds only one of them
        JSONArray bases = drive.list(fileName());
        for (int i = 0; i < bases.length(); i++) ids.add(bases.getJSONObject(i).getString("id"));
        int failed = parallel(ids, "Backup delete ho raha hai", progress, drive::delete);
        if (failed > 0) throw new IOException(failed + " files delete nahi hui, dobara try karo");
        Manifest.clear(c);
        pendingFile(c).delete();
        c.getSharedPreferences("backup_sessions", Context.MODE_PRIVATE).edit().clear().apply();
        prefs(c).edit().remove("key").remove("salt").remove("last").remove("count").remove("used")
                .remove("chatBytes").remove("mediaBytes").remove("mediaState")
                .remove("error").remove("chats").apply();
        return ids.size();
    }

    private static boolean skip(MessageEntity m) {
        return m.mediaUrl == null && m.voiceUrl == null && m.mediaItemsJson == null && unreadable(m.text);
    }

    interface Item { void run(String url) throws Exception; }

    private static final int PARALLEL = 4;

    /** Runs the work on a few files at once. Returns how many failed. */
    static int parallel(Set<String> urls, String what, Progress progress, Item item) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL);
        try {
            CompletionService<Boolean> results = new ExecutorCompletionService<>(pool);
            for (String url : urls) results.submit(() -> {
                try { item.run(url); return true; }
                catch (Exception e) { return false; }
            });
            int failed = 0;
            for (int done = 1; done <= urls.size(); done++) {
                if (!results.take().get()) failed++;
                progress.at(what, done, urls.size());   // throws when the work was cancelled
            }
            return failed;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Random key for the media copies. It travels inside the encrypted backup, so a password change keeps them. */
    private static byte[] mediaKey(Context c) throws Exception {
        String saved = prefs(c).getString("mmk", null);
        if (saved != null) return Base64.decode(saved, Base64.NO_WRAP);
        byte[] fresh = new byte[32];
        new SecureRandom().nextBytes(fresh);
        prefs(c).edit().putString("mmk", Base64.encodeToString(fresh, Base64.NO_WRAP)).apply();
        return fresh;
    }

    private static String hex(byte[] bytes) {
        StringBuilder s = new StringBuilder();
        for (byte b : bytes) s.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return s.toString();
    }

    private static String mediaPrefix(byte[] mediaKey) throws Exception {
        return "m_" + uid() + "_" + hex(MessageDigest.getInstance("SHA-256").digest(mediaKey)).substring(0, 8) + "_";
    }

    private static String mediaName(String prefix, String url) throws Exception {
        return prefix + hex(MessageDigest.getInstance("SHA-256").digest(url.getBytes("UTF-8"))).substring(0, 32);
    }

    private static void collectUrls(MessageEntity m, Set<String> into) {
        if (m.mediaUrl != null && m.mediaUrl.startsWith("http")) into.add(m.mediaUrl);
        if (m.voiceUrl != null && m.voiceUrl.startsWith("http")) into.add(m.voiceUrl);
        if (m.mediaItemsJson == null) return;
        try {
            JSONArray items = new JSONArray(m.mediaItemsJson);
            for (int i = 0; i < items.length(); i++) {
                String url = items.getJSONObject(i).optString("url");
                if (url.startsWith("http")) into.add(url);
            }
        } catch (Exception ignored) {}
    }

    /** Copies the media files present on this phone that Drive does not have yet. Returns the failures. */
    private static int uploadMedia(Context c, DriveStore drive, byte[] mediaKey, Set<String> urls,
            Set<String> there, AtomicLong used, Progress progress) throws Exception {
        String prefix = mediaPrefix(mediaKey);
        File dir = new File(c.getCacheDir(), "backup_upload");
        dir.mkdirs();
        SharedPreferences sessions = c.getSharedPreferences("backup_sessions", Context.MODE_PRIVATE);
        Set<String> missing = new LinkedHashSet<>();
        for (String url : urls) {
            if (!there.contains(mediaName(prefix, url)) && MediaCache.getCached(c, url) != null) missing.add(url);
        }
        return parallel(missing, "Media files upload ho rahi hain", progress, url -> {
            String name = mediaName(prefix, url);
            File local = MediaCache.getCached(c, url);
            if (local == null) return;
            // the sealed copy stays until Drive has it: an interrupted big file continues next time
            File sealed = new File(dir, name), partial = new File(dir, name + ".tmp");
            if (!sealed.exists()) {
                sessions.edit().remove(name).apply();
                try (InputStream in = new FileInputStream(local);
                     OutputStream out = BackupCrypto.encryptTo(partial, mediaKey, new byte[16],
                             Deflater.NO_COMPRESSION)) {
                    copy(in, out);
                }
                if (!partial.renameTo(sealed)) throw new IOException("File taiyar nahi hui");
            }
            drive.upload(name, sealed, new JSONObject(), new DriveStore.Session() {
                @Override public String load() { return sessions.getString(name, null); }
                @Override public void save(String session) { sessions.edit().putString(name, session).apply(); }
            });
            used.addAndGet(sealed.length());
            there.add(name);
            sealed.delete();
            sessions.edit().remove(name).apply();
        });
    }

    /** Puts the Drive copies back into the media cache, so chats open even if the server dropped the file. */
    static int restoreMedia(Context c, String token, Set<String> urls, Progress progress) throws Exception {
        StepTimer timer = new StepTimer(c, "restore media");
        DriveStore drive = new DriveStore(token);
        byte[] mediaKey = mediaKey(c);
        String prefix = mediaPrefix(mediaKey);
        Map<String, String> there = drive.listPrefix(prefix);
        Set<String> missing = new LinkedHashSet<>();
        for (String url : urls) {
            if (there.containsKey(mediaName(prefix, url)) && MediaCache.getCached(c, url) == null) missing.add(url);
        }
        timer.step("drive list", missing.size() + " to download");
        int failed = parallel(missing, "Media files wapas aa rahi hain", progress, url -> {
            File sealed = File.createTempFile("media", ".cxb", c.getCacheDir());
            File plain = File.createTempFile("media", ".bin", c.getCacheDir());
            try {
                drive.download(there.get(mediaName(prefix, url)), sealed);
                try (InputStream in = BackupCrypto.decryptFrom(sealed, mediaKey);
                     OutputStream out = new FileOutputStream(plain)) {
                    copy(in, out);
                }
                CountDownLatch moved = new CountDownLatch(1);
                MediaCache.adopt(c, url, plain, () -> {
                    MediaCache.pin(c, url);   // protects it from cache eviction
                    moved.countDown();
                });
                if (!moved.await(60, TimeUnit.SECONDS)) throw new IOException("File save nahi hui");
            } finally {
                sealed.delete();
                plain.delete();
            }
        });
        timer.step("download", failed + " failed");
        timer.total();
        return failed;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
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
                .putOpt("edited", m.edited).putOpt("editedAt", m.editedAt)
                .putOpt("senderPhoto", m.senderPhoto)
                .putOpt("eventUid", m.eventUid)
                .putOpt("eventPhoto", m.eventPhoto)
                .putOpt("blurHash", m.blurHash)
                .putOpt("forwardedFrom", m.forwardedFrom)
                .putOpt("reactionsJson", m.reactionsJson)
                .putOpt("editHistoryJson", m.editHistoryJson)
                .putOpt("replyToMediaUrl", m.replyToMediaUrl)
                .putOpt("replyToThumbBase64", m.replyToThumbBase64)
                .putOpt("reelId", m.reelId)
                .putOpt("reelThumbUrl", m.reelThumbUrl)
                .putOpt("reelThumbBase64", m.reelThumbBase64)
                .putOpt("reelOwnerUid", m.reelOwnerUid)
                .putOpt("statusOwnerUid", m.statusOwnerUid)
                .putOpt("statusOwnerName", m.statusOwnerName)
                .putOpt("statusThumbUrl", m.statusThumbUrl)
                .putOpt("statusThumbBase64", m.statusThumbBase64)
                .putOpt("reelShareUrl", m.reelShareUrl)
                .putOpt("reelShareThumb", m.reelShareThumb)
                .putOpt("reelShareThumbBase64", m.reelShareThumbBase64)
                .putOpt("reelShareCaption", m.reelShareCaption)
                .putOpt("reelShareUsername", m.reelShareUsername)
                .putOpt("reelShareOwnerPhoto", m.reelShareOwnerPhoto)
                .putOpt("pollQuestion", m.pollQuestion)
                .putOpt("pollOptionsJson", m.pollOptionsJson)
                .putOpt("pollVotesJson", m.pollVotesJson)
                .putOpt("contactName", m.contactName)
                .putOpt("contactPhone", m.contactPhone)
                .putOpt("contactPhone2", m.contactPhone2)
                .putOpt("contactPhotoUrl", m.contactPhotoUrl)
                .putOpt("locationAddress", m.locationAddress)
                .putOpt("groupDeliveredByJson", m.groupDeliveredByJson)
                .putOpt("groupReadByJson", m.groupReadByJson)
                .putOpt("topicId", m.topicId)
                .putOpt("topicName", m.topicName)
                .putOpt("wave", m.wave)
                .putOpt("starred", m.starred)
                .putOpt("pinned", m.pinned)
                .putOpt("isAnonymous", m.isAnonymous)
                .putOpt("pollAnonymous", m.pollAnonymous)
                .putOpt("pollClosed", m.pollClosed)
                .putOpt("pollMultiChoice", m.pollMultiChoice)
                .putOpt("broadcast", m.broadcast)
                .putOpt("seq", m.seq)
                .putOpt("deliveredAt", m.deliveredAt)
                .putOpt("readAt", m.readAt)
                .putOpt("voiceDuration", m.voiceDuration)
                .putOpt("locationLat", m.locationLat)
                .putOpt("locationLng", m.locationLng)
                .putOpt("mediaAspectRatio", m.mediaAspectRatio).put("fontStyle", m.fontStyle)
                .putOpt("mediaItemsJson", portableItems(m.mediaItemsJson));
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
        m.senderPhoto = o.optString("senderPhoto", null);
        m.eventUid = o.optString("eventUid", null);
        m.eventPhoto = o.optString("eventPhoto", null);
        m.blurHash = o.optString("blurHash", null);
        m.forwardedFrom = o.optString("forwardedFrom", null);
        m.reactionsJson = o.optString("reactionsJson", null);
        m.editHistoryJson = o.optString("editHistoryJson", null);
        m.replyToMediaUrl = o.optString("replyToMediaUrl", null);
        m.replyToThumbBase64 = o.optString("replyToThumbBase64", null);
        m.reelId = o.optString("reelId", null);
        m.reelThumbUrl = o.optString("reelThumbUrl", null);
        m.reelThumbBase64 = o.optString("reelThumbBase64", null);
        m.reelOwnerUid = o.optString("reelOwnerUid", null);
        m.statusOwnerUid = o.optString("statusOwnerUid", null);
        m.statusOwnerName = o.optString("statusOwnerName", null);
        m.statusThumbUrl = o.optString("statusThumbUrl", null);
        m.statusThumbBase64 = o.optString("statusThumbBase64", null);
        m.reelShareUrl = o.optString("reelShareUrl", null);
        m.reelShareThumb = o.optString("reelShareThumb", null);
        m.reelShareThumbBase64 = o.optString("reelShareThumbBase64", null);
        m.reelShareCaption = o.optString("reelShareCaption", null);
        m.reelShareUsername = o.optString("reelShareUsername", null);
        m.reelShareOwnerPhoto = o.optString("reelShareOwnerPhoto", null);
        m.pollQuestion = o.optString("pollQuestion", null);
        m.pollOptionsJson = o.optString("pollOptionsJson", null);
        m.pollVotesJson = o.optString("pollVotesJson", null);
        m.contactName = o.optString("contactName", null);
        m.contactPhone = o.optString("contactPhone", null);
        m.contactPhone2 = o.optString("contactPhone2", null);
        m.contactPhotoUrl = o.optString("contactPhotoUrl", null);
        m.locationAddress = o.optString("locationAddress", null);
        m.groupDeliveredByJson = o.optString("groupDeliveredByJson", null);
        m.groupReadByJson = o.optString("groupReadByJson", null);
        m.topicId = o.optString("topicId", null);
        m.topicName = o.optString("topicName", null);
        m.wave = o.optString("wave", null);
        if (o.has("starred")) m.starred = o.getBoolean("starred");
        if (o.has("pinned")) m.pinned = o.getBoolean("pinned");
        if (o.has("isAnonymous")) m.isAnonymous = o.getBoolean("isAnonymous");
        if (o.has("pollAnonymous")) m.pollAnonymous = o.getBoolean("pollAnonymous");
        if (o.has("pollClosed")) m.pollClosed = o.getBoolean("pollClosed");
        if (o.has("pollMultiChoice")) m.pollMultiChoice = o.getBoolean("pollMultiChoice");
        if (o.has("broadcast")) m.broadcast = o.getBoolean("broadcast");
        if (o.has("seq")) m.seq = o.getLong("seq");
        if (o.has("deliveredAt")) m.deliveredAt = o.getLong("deliveredAt");
        if (o.has("readAt")) m.readAt = o.getLong("readAt");
        if (o.has("voiceDuration")) m.voiceDuration = o.getLong("voiceDuration");
        if (o.has("locationLat")) m.locationLat = o.getDouble("locationLat");
        if (o.has("locationLng")) m.locationLng = o.getDouble("locationLng");
        if (o.has("mediaAspectRatio")) m.mediaAspectRatio = (float) o.getDouble("mediaAspectRatio");
        m.fontStyle = o.optInt("fontStyle");
        m.mediaItemsJson = o.optString("mediaItemsJson", null);
        return m;
    }

    /** Album items without this phone's file paths, which mean nothing after a reinstall. */
    private static String portableItems(String json) {
        if (json == null) return null;
        try {
            JSONArray items = new JSONArray(json);
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                item.remove("localPath");
                item.remove("uploading");
                String thumb = item.optString("thumbUrl");
                if (thumb.startsWith("file:") || thumb.startsWith("content:")) item.remove("thumbUrl");
            }
            return items.toString();
        } catch (Exception e) {
            return json;
        }
    }

    /** Fills details an older restore left empty. Never replaces a value this phone already has. */
    private static boolean fillMissing(MessageEntity old, MessageEntity m) {
        boolean changed = false;
        if (old.mediaItemsJson == null && m.mediaItemsJson != null) { old.mediaItemsJson = m.mediaItemsJson; changed = true; }
        if (old.pollOptionsJson == null && m.pollOptionsJson != null) {
            old.pollQuestion = m.pollQuestion; old.pollOptionsJson = m.pollOptionsJson; old.pollVotesJson = m.pollVotesJson;
            old.pollAnonymous = m.pollAnonymous; old.pollClosed = m.pollClosed; old.pollMultiChoice = m.pollMultiChoice;
            changed = true;
        }
        if (old.contactPhone == null && m.contactPhone != null) {
            old.contactName = m.contactName; old.contactPhone = m.contactPhone; old.contactPhone2 = m.contactPhone2;
            old.contactPhotoUrl = m.contactPhotoUrl; changed = true;
        }
        if (old.locationLat == null && m.locationLat != null) {
            old.locationLat = m.locationLat; old.locationLng = m.locationLng; old.locationAddress = m.locationAddress;
            changed = true;
        }
        return changed;
    }

    /** Keeps only the newest entries: the plaintext caches are bounded anyway. */
    private static Map<String, String> newest(final int max) {
        return new LinkedHashMap<String, String>() {
            @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > max; }
        };
    }

    /** Adds missing messages and fills "unable to decrypt" rows. Never overwrites readable text. */
    /** @param files the change files newest first, then the full backup */
    static synchronized Outcome restore(Context c, List<File> files, byte[] key, Progress progress) throws Exception {
        StepTimer timer = new StepTimer(c, "restore");
        long insertMs = 0;
        JSONObject header = null;
        AppDatabase db = AppDatabase.getInstance(c);
        Map<String, String> own = newest(E2EEncryptionManager.MAX_CACHED_SENT_PLAINTEXT);
        Map<String, String> ownGroup = newest(GroupE2EManager.MAX_CACHED_PLAINTEXT);
        Map<String, String> recv = newest(E2EEncryptionManager.MAX_CACHED_RECV_PLAINTEXT);
        Map<String, String> recvGroup = newest(GroupE2EManager.MAX_CACHED_PLAINTEXT);
        List<MessageEntity> batch = new ArrayList<>(500);
        Map<String, String> keys = new HashMap<>();
        int restored = 0, total = 0, read = 0;
        Map<String, Long> mediaTimes = new HashMap<>();
        Set<String> found = new LinkedHashSet<>();
        Set<String> newer = new HashSet<>();   // ids already settled by a change file
        for (int i = 0; i < files.size(); i++) {
          try (BufferedReader in = new BufferedReader(new InputStreamReader(
                  BackupCrypto.decryptFrom(files.get(i), key), "UTF-8"))) {
            JSONObject head = new JSONObject(in.readLine());
            if (!uid().equals(head.getString("uid")))
                throw new IllegalStateException("Ye backup dusre account ka hai");
            if (header == null) {   // the newest file has the newest settings
                header = head;
                total = head.optInt("count");
                if (head.has("mk")) prefs(c).edit().putString("mmk", head.getString("mk")).apply();
            }
            boolean change = i < files.size() - 1;
            for (String line = in.readLine(); line != null; line = in.readLine()) {
            JSONObject row = new JSONObject(line);
            if (row.has("del")) { newer.add(row.getString("del")); continue; }
            String id = row.getString("id");
            if (newer.contains(id)) continue;
            if (change) newer.add(id);
            MessageEntity m = fromJson(row);
            if (m.mediaKeyEnc != null && row.has("mediaKey")) keys.put(m.mediaKeyEnc, row.getString("mediaKey"));
            if (m.voiceKeyEnc != null && row.has("voiceKey")) keys.put(m.voiceKeyEnc, row.getString("voiceKey"));
            boolean mine = uid().equals(m.senderId), group = Boolean.TRUE.equals(m.isGroup);
            if (m.text != null) (mine ? (group ? ownGroup : own) : (group ? recvGroup : recv)).put(m.id, m.text);
            batch.add(m);
            found.clear();
            collectUrls(m, found);
            long at = m.timestamp == null ? 0 : m.timestamp;
            for (String url : found) {
                Long seen = mediaTimes.get(url);
                if (seen == null || at > seen) mediaTimes.put(url, at);
            }
            read++;
            if (batch.size() == 500) {
                long began = SystemClock.elapsedRealtime();
                restored += insert(db, batch);
                insertMs += SystemClock.elapsedRealtime() - began;
                progress.at("Messages wapas aa rahe hain", read, total);
            }
            }
          }
        }
        long began = SystemClock.elapsedRealtime();
        restored += insert(db, batch);
        insertMs += SystemClock.elapsedRealtime() - began;
        timer.step("read+insert", read + " rows, database " + insertMs + " ms");
        ChatExtras.apply(c, header.optJSONObject("extras"));
        Manifest.clear(c);
        KeyArchive.noteAll(c, keys);
        // one write per cache, so a later server resync can still read sent and received messages
        E2EEncryptionManager.getInstance(c).cacheRecvPlaintexts(recv);
        GroupE2EManager.getInstance(c).cacheRecvPlaintexts(recvGroup);
        E2EEncryptionManager.getInstance(c).cacheOwnPlaintexts(own);
        GroupE2EManager.getInstance(c).cacheOwnPlaintexts(ownGroup);
        timer.step("settings+keys", "");
        timer.total();
        Outcome out = new Outcome();
        out.messages = restored;
        if (header.has("mk")) {   // newest chats get their files first
            List<String> ordered = new ArrayList<>(mediaTimes.keySet());
            Collections.sort(ordered, (a, b) -> Long.compare(mediaTimes.get(b), mediaTimes.get(a)));
            out.media = new LinkedHashSet<>(ordered);
        }
        return out;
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
                if (Boolean.TRUE.equals(old.deleted) || "hidden_me".equals(old.viewOnceState)) continue;
                boolean changed = fillMissing(old, m);
                if (unreadable(old.text) && m.text != null) { old.text = m.text; changed = true; }
                if (changed) write.add(old);
            }
            dao.insertMessages(write);
            count[0] = write.size();
        });
        batch.clear();
        return count[0];
    }
}
