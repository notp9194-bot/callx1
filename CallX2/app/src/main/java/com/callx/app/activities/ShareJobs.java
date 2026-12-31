package com.callx.app.activities;

import android.content.Context;
import android.util.Log;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import com.callx.app.models.Group;
import com.callx.app.models.User;
import com.callx.app.utils.PendingGroupShares;
import com.callx.app.utils.ShareRowState;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** A share written to disk when Send is tapped, so it survives the app being closed or the network dropping. */
final class ShareJobs {
    private static final String TAG = "ShareTiming";
    private static final String DIR = "share_jobs";
    private static final long GIVE_UP_MS = TimeUnit.DAYS.toMillis(1);
    /** Copies still running in this process, started by the picker. */
    private static final Map<String, Future<ArrayList<String>>> COPIES = new ConcurrentHashMap<>();
    private static final Map<String, java.util.concurrent.BlockingQueue<String>> ARRIVALS = new ConcurrentHashMap<>();
    private static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();

    private ShareJobs() {}

    static final class Job {
        String id, me, text = "";
        long at;
        boolean hasFiles, textDone;
        volatile boolean groupsDone;
        final Set<String> sent = new java.util.HashSet<>();   // files already queued for the contacts
        Future<ArrayList<String>> copy;                       // only in the process that started it
        java.util.concurrent.BlockingQueue<String> arrivals;  // copies, in the order they finish
        /** One contact: file URI -> message id, fixed so the early bubble and the queued message are one row. */
        final Map<String, String> ids = new ConcurrentHashMap<>();

        /** Waits for the copy. false = nothing could be copied. */
        boolean awaitFiles(Context app) {
            if (!hasFiles) return true;
            if (files == null && copy != null) {
                try {
                    files = copy.get();
                } catch (Exception e) {
                    Log.w(TAG, "copy failed", e);
                }
                save(app);
            }
            return files != null && !files.isEmpty();
        }

        ArrayList<String> files;   // null until copied
        final List<User> users = new ArrayList<>();
        final List<Group> groups = new ArrayList<>();

        synchronized void save(Context app) {
            try {
                final JSONArray u = new JSONArray();
                for (User x : users) u.put(new JSONObject().put("id", x.uid).put("name", x.name));
                final JSONArray g = new JSONArray();
                for (Group x : groups) g.put(new JSONObject().put("id", x.id).put("name", x.name));
                final JSONObject o = new JSONObject().put("me", me).put("text", text).put("at", at)
                        .put("hasFiles", hasFiles).put("textDone", textDone).put("groupsDone", groupsDone)
                        .put("sent", new JSONArray(new ArrayList<>(sent))).put("users", u).put("groups", g)
                        .put("ids", new JSONObject(ids));
                if (files != null) o.put("files", new JSONArray(files));
                final File out = file(app, id);
                final File tmp = new File(out.getPath() + ".tmp");
                out.getParentFile().mkdirs();
                try (OutputStream os = new FileOutputStream(tmp)) {
                    os.write(o.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (!tmp.renameTo(out)) Log.w(TAG, "share job not saved");
            } catch (JSONException | IOException e) {
                Log.w(TAG, "share job not saved", e);
            }
        }
    }

    private static File file(Context app, String id) {
        return new File(new File(app.getFilesDir(), DIR), id + ".json");
    }

    private static Job load(Context app, String id) {
        final File f = file(app, id);
        if (!f.isFile()) return null;
        try (InputStream is = new FileInputStream(f)) {
            final byte[] buf = new byte[(int) f.length()];
            for (int off = 0, n; off < buf.length && (n = is.read(buf, off, buf.length - off)) != -1; off += n) { }
            final JSONObject o = new JSONObject(new String(buf, StandardCharsets.UTF_8));
            final Job j = new Job();
            j.id = id;
            j.me = o.getString("me");
            j.text = o.getString("text");
            j.at = o.getLong("at");
            j.hasFiles = o.getBoolean("hasFiles");
            j.textDone = o.getBoolean("textDone");
            j.groupsDone = o.getBoolean("groupsDone");
            final JSONArray sent = o.getJSONArray("sent");
            for (int i = 0; i < sent.length(); i++) j.sent.add(sent.getString(i));
            final JSONObject ids = o.optJSONObject("ids");
            if (ids != null) {
                for (java.util.Iterator<String> k = ids.keys(); k.hasNext(); ) {
                    final String uri = k.next();
                    j.ids.put(uri, ids.getString(uri));
                }
            }
            final JSONArray files = o.optJSONArray("files");
            if (files != null) {
                j.files = new ArrayList<>();
                for (int i = 0; i < files.length(); i++) j.files.add(files.getString(i));
            }
            final JSONArray u = o.getJSONArray("users");
            for (int i = 0; i < u.length(); i++) {
                final User x = new User();
                x.uid = u.getJSONObject(i).getString("id");
                x.name = u.getJSONObject(i).optString("name");
                j.users.add(x);
            }
            final JSONArray g = o.getJSONArray("groups");
            for (int i = 0; i < g.length(); i++) {
                final Group x = new Group();
                x.id = g.getJSONObject(i).getString("id");
                x.name = g.getJSONObject(i).optString("name");
                j.groups.add(x);
            }
            return j;
        } catch (JSONException | IOException e) {
            Log.w(TAG, "share job unreadable", e);
            f.delete();
            return null;
        }
    }

    /** Moves chats that could not be checked into a new job with the same progress. */
    static void split(Context app, Job from, List<User> users, List<Group> groups) {
        final Job j = new Job();
        j.id = java.util.UUID.randomUUID().toString();
        j.me = from.me;
        j.text = from.text;
        j.at = from.at;
        j.hasFiles = from.hasFiles;
        j.files = from.files;
        j.textDone = from.textDone;
        j.groupsDone = from.groupsDone;
        j.sent.addAll(from.sent);
        j.ids.putAll(from.ids);
        j.users.addAll(users);
        j.groups.addAll(groups);
        j.save(app);
        scheduleRetry(app, j.id);
    }

    static void expectCopy(String id, Future<ArrayList<String>> copy,
                           java.util.concurrent.BlockingQueue<String> arrivals) {
        COPIES.put(id, copy);
        ARRIVALS.put(id, arrivals);
    }

    /** Safety net: runs later if this process dies or the first attempt cannot finish. */
    static void scheduleRetry(Context app, String id) {
        WorkManager.getInstance(app).enqueueUniqueWork("share_" + id, ExistingWorkPolicy.KEEP,
                new OneTimeWorkRequest.Builder(ShareJobWorker.class)
                        .setInputData(new Data.Builder().putString("job", id).build())
                        .setConstraints(new Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .setInitialDelay(1, TimeUnit.MINUTES)
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                        .build());
    }

    /** Blocking. true = job finished (or given up). */
    static boolean run(Context app, String id) {
        if (!RUNNING.add(id)) return false;
        try {
            final Job job = load(app, id);
            if (job == null) return true;
            if (job.hasFiles && job.files == null) {
                job.copy = COPIES.remove(id);
                job.arrivals = ARRIVALS.remove(id);
                // No copy left (process died mid-copy): the read permission is gone too.
                if (job.copy == null) return giveUp(app, job);
            }
            if (System.currentTimeMillis() - job.at > GIVE_UP_MS) return giveUp(app, job);
            final boolean done = HeadlessShare.run(app, job);
            if (done) file(app, id).delete();
            else job.save(app);
            return done;
        } finally {
            RUNNING.remove(id);
        }
    }

    /** Runs shares still waiting on disk. Blocking, background thread. */
    static void retryPending(Context app) {
        final File[] all = new File(app.getFilesDir(), DIR).listFiles();
        if (all == null) return;
        for (File f : all) {
            final String name = f.getName();
            if (!name.endsWith(".json")) continue;
            // Just saved: its own service is about to run it.
            if (System.currentTimeMillis() - f.lastModified() < 15_000L) continue;
            final String id = name.substring(0, name.length() - 5);
            if (!COPIES.containsKey(id)) run(app, id);
        }
    }

    static void toast(Context app, String message) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show());
    }

    static boolean giveUp(Context app, Job job) {
        if (job.users.size() + job.groups.size() == 1) toast(app, "Share nahi ho paya, dobara try karo");
        for (User u : job.users) ShareRowState.failed(job.me, u.uid);
        HeadlessShare.failBubbles(app, job);
        for (Group g : job.groups) PendingGroupShares.failed(app, g.id);
        file(app, job.id).delete();
        return true;
    }
}
