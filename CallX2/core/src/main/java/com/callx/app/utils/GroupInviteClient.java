package com.callx.app.utils;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * v1113/v1115 — thin client for the server's POST /group/invite-info (preview) and POST /group/join.
 *
 * Why: groups/{id} is member-read-only in the Firebase rules, so a person who
 * just tapped an invite link (not a member yet) can never validate the link
 * client-side. The server does token check + approval + member add in one
 * round trip with the Admin SDK.
 *
 * Perf: one shared OkHttpClient (connection pool + TLS session reused between
 * warmUp() and join()), non-blocking ID-token fetch (cached token = no network),
 * one automatic retry on transient network failure, callbacks on the main thread.
 */
public final class GroupInviteClient {

    private GroupInviteClient() {}

    public static final class Result {
        public static final int OK = 0, INVALID_LINK = 1, INVALID_TOKEN = 2, NOT_FOUND = 3,
                RATE_LIMITED = 4, NETWORK = 5, AUTH = 6, ERROR = 7;

        public final int code;
        /** join(): joined | already_member | requested | pending.  preview(): "preview". (only when code == OK) */
        @Nullable public final String status;
        @Nullable public final String groupName;
        @Nullable public final String groupPhoto;
        // ── preview() only ──
        public final String description;
        public final int memberCount;
        public final boolean approvalRequired, alreadyMember, requestPending;

        Result(int code, @Nullable String status, @Nullable String groupName, @Nullable String groupPhoto) {
            this(code, status, groupName, groupPhoto, "", 0, false, false, false);
        }

        Result(int code, @Nullable String status, @Nullable String groupName, @Nullable String groupPhoto,
               String description, int memberCount, boolean approvalRequired,
               boolean alreadyMember, boolean requestPending) {
            this.code = code; this.status = status; this.groupName = groupName; this.groupPhoto = groupPhoto;
            this.description = description; this.memberCount = memberCount;
            this.approvalRequired = approvalRequired; this.alreadyMember = alreadyMember;
            this.requestPending = requestPending;
        }
    }

    public interface Callback { void onResult(@NonNull Result result); }

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile OkHttpClient http;

    private static OkHttpClient http() {
        OkHttpClient c = http;
        if (c == null) {
            synchronized (GroupInviteClient.class) {
                c = http;
                if (c == null) {
                    // Render free instances can be asleep: be generous with the first call.
                    c = new OkHttpClient.Builder()
                            .connectTimeout(25, TimeUnit.SECONDS)
                            .readTimeout(40, TimeUnit.SECONDS)
                            .callTimeout(70, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true)
                            .build();
                    http = c;
                }
            }
        }
        return c;
    }

    /** Fire-and-forget GET /healthz — wakes a sleeping server and opens the TLS connection early. */
    public static void warmUp() {
        try {
            http().newCall(new Request.Builder().url(Constants.SERVER_URL + "/healthz").get().build())
                    .enqueue(new okhttp3.Callback() {
                        @Override public void onFailure(@NonNull Call call, @NonNull IOException e) {}
                        @Override public void onResponse(@NonNull Call call, @NonNull Response response) {
                            response.close();
                        }
                    });
        } catch (Throwable ignored) {}
    }

    /** WhatsApp-style: what the invite link points at (name/icon/members). Has NO side effects — never joins. */
    public static void preview(@NonNull String groupId, @Nullable String token, @NonNull Callback cb) {
        call("/group/invite-info", groupId, token, cb);
    }

    /** The explicit "Join group" tap. */
    public static void join(@NonNull String groupId, @Nullable String token, @NonNull Callback cb) {
        call("/group/join", groupId, token, cb);
    }

    private static void call(String path, @NonNull String groupId, @Nullable String token, @NonNull Callback cb) {
        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user == null) { deliver(cb, new Result(Result.AUTH, null, null, null)); return; }
        user.getIdToken(false).addOnCompleteListener(t -> {
            if (!t.isSuccessful() || t.getResult() == null || t.getResult().getToken() == null) {
                deliver(cb, new Result(Result.AUTH, null, null, null));
                return;
            }
            post(path, groupId, token, t.getResult().getToken(), cb, 0);
        });
    }

    private static void post(String path, String groupId, @Nullable String token, String idToken, Callback cb, int attempt) {
        String body;
        try {
            JSONObject o = new JSONObject().put("groupId", groupId);
            if (token != null && !token.isEmpty()) o.put("token", token);
            body = o.toString();
        } catch (Exception e) { deliver(cb, new Result(Result.ERROR, null, null, null)); return; }

        Request req = new Request.Builder()
                .url(Constants.SERVER_URL + path)
                .header("Authorization", "Bearer " + idToken)
                .post(RequestBody.create(body, JSON))
                .build();

        http().newCall(req).enqueue(new okhttp3.Callback() {
            @Override public void onFailure(@NonNull Call call, @NonNull IOException e) {
                if (attempt == 0) { // one quiet retry — covers a cold server / flaky first connection
                    MAIN.postDelayed(() -> post(path, groupId, token, idToken, cb, 1), 1200);
                } else {
                    deliver(cb, new Result(Result.NETWORK, null, null, null));
                }
            }
            @Override public void onResponse(@NonNull Call call, @NonNull Response resp) {
                try (Response r = resp) {
                    String txt = r.body() != null ? r.body().string() : "";
                    JSONObject j = txt.isEmpty() ? new JSONObject() : new JSONObject(txt);
                    if (r.isSuccessful()) {
                        deliver(cb, new Result(Result.OK, j.optString("status", ""),
                                j.optString("groupName", ""), j.optString("groupPhoto", ""),
                                j.optString("description", ""), j.optInt("memberCount", 0),
                                j.optBoolean("approvalRequired", false),
                                j.optBoolean("alreadyMember", false),
                                j.optBoolean("requestPending", false)));
                        return;
                    }
                    int code;
                    switch (r.code()) {
                        case 400: code = Result.INVALID_LINK; break;
                        case 401: code = Result.AUTH; break;
                        case 403: code = Result.INVALID_TOKEN; break;
                        case 404: code = Result.NOT_FOUND; break;
                        case 429: code = Result.RATE_LIMITED; break;
                        default:  code = Result.ERROR;
                    }
                    deliver(cb, new Result(code, null, null, null));
                } catch (Exception e) {
                    deliver(cb, new Result(Result.ERROR, null, null, null));
                }
            }
        });
    }

    private static void deliver(Callback cb, Result r) { MAIN.post(() -> cb.onResult(r)); }
}
