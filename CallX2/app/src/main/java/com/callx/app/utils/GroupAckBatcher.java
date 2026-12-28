package com.callx.app.utils;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Collects group "delivered" acks for a moment and sends them to the server in one request. */
public final class GroupAckBatcher {
    private static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor();
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .callTimeout(8, TimeUnit.SECONDS).build();
    private static final List<Item> queue = new ArrayList<>();

    private static final class Item {
        final String groupId, msgId;
        final Runnable fallback;
        Item(String g, String m, Runnable f) { groupId = g; msgId = m; fallback = f; }
    }

    private GroupAckBatcher() {}

    public static synchronized void add(String groupId, String msgId, Runnable fallback) {
        queue.add(new Item(groupId, msgId, fallback));
        if (queue.size() == 1) EXEC.schedule(GroupAckBatcher::flush, 400, TimeUnit.MILLISECONDS);
    }

    private static void flush() {
        final List<Item> batch;
        synchronized (GroupAckBatcher.class) {
            int n = Math.min(queue.size(), 50);
            batch = new ArrayList<>(queue.subList(0, n));
            queue.subList(0, n).clear();
            if (!queue.isEmpty()) EXEC.execute(GroupAckBatcher::flush);
        }
        try {
            FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
            if (user == null) return;
            String token = Tasks.await(user.getIdToken(false), 5, TimeUnit.SECONDS).getToken();
            JSONArray items = new JSONArray();
            for (Item i : batch) {
                items.put(new JSONObject().put("groupId", i.groupId).put("msgId", i.msgId));
            }
            String base = Constants.SERVER_URL.replaceAll("/+$", "");
            Request req = new Request.Builder()
                    .url(base + "/group/ackDelivered")
                    .header("Authorization", "Bearer " + token)
                    .post(RequestBody.create(new JSONObject().put("items", items).toString(),
                            MediaType.get("application/json")))
                    .build();
            try (Response res = HTTP.newCall(req).execute()) {
                if (res.isSuccessful()) return;
            }
        } catch (Exception ignored) {}
        for (Item i : batch) i.fallback.run();
    }
}
