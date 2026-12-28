package com.callx.app.utils;

import android.content.Context;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.work.*;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import org.json.JSONObject;

/** v1590: retries a failed message push once the network is back. Calls are never retried. */
public class PushRetryWorker extends Worker {
    private static final int MAX_ATTEMPTS = 8;

    public PushRetryWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    static void enqueue(String url, JSONObject body) {
        try {
            if (!url.endsWith("/notify") && !url.endsWith("/notify/group")) return;
            String messageId = body.optString("messageId");
            String type = body.optString("type");
            if (messageId.isEmpty() || type.contains("call")) return;
            String json = body.toString();
            if (json.getBytes("UTF-8").length > 9000) {   // WorkManager Data limit is 10 KB
                JSONObject small = new JSONObject(json);
                small.put("text", "\uD83D\uDD12 Message");   // receiver treats this as a placeholder
                json = small.toString();
            }
            OneTimeWorkRequest work = new OneTimeWorkRequest.Builder(PushRetryWorker.class)
                    .setInputData(new Data.Builder().putString("url", url).putString("body", json).build())
                    .setConstraints(new Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                    .build();
            String name = "push_" + type + "_" + body.optString("toUid", body.optString("groupId"))
                    + "_" + messageId;
            WorkManager.getInstance(FirebaseApp.getInstance().getApplicationContext())
                    .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work);
        } catch (Exception e) {
            Log.w("PushNotify", "retry not queued: " + e.getMessage());
        }
    }

    @NonNull @Override public Result doWork() {
        String url = getInputData().getString("url");
        String body = getInputData().getString("body");
        if (url == null || body == null) return Result.failure();
        try {
            Request.Builder rb = new Request.Builder().url(url)
                    .post(RequestBody.create(body, MediaType.parse("application/json")));
            FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
            if (user != null) {
                String token = Tasks.await(user.getIdToken(false), 15, TimeUnit.SECONDS).getToken();
                rb.header("Authorization", "Bearer " + token);
            }
            try (Response r = PushNotify.client.newCall(rb.build()).execute()) {
                if (r.isSuccessful()) return Result.success();
                if (r.code() < 500 && r.code() != 429) return Result.failure();
            }
        } catch (Exception e) {
            Log.w("PushNotify", "retry failed: " + e.getMessage());
        }
        return getRunAttemptCount() + 1 >= MAX_ATTEMPTS ? Result.failure() : Result.retry();
    }
}
