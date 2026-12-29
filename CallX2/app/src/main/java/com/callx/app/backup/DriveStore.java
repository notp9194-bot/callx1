package com.callx.app.backup;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** The app's hidden folder in the user's Google Drive (scope drive.appdata). */
final class DriveStore {
    private static final String FILES = "https://www.googleapis.com/drive/v3/files";
    private final OkHttpClient http = new OkHttpClient.Builder()
            .readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build();
    private final String auth;

    DriveStore(String accessToken) { auth = "Bearer " + accessToken; }

    private Response run(Request.Builder r) throws IOException {
        Response res = http.newCall(r.header("Authorization", auth).build()).execute();
        if (!res.isSuccessful()) {
            int code = res.code();
            String why = "";
            try {   // Google says which setting is missing
                why = new JSONObject(res.body().string()).getJSONObject("error").getString("message");
            } catch (Exception ignored) {}
            res.close();
            throw new IOException("Drive error " + code + (why.isEmpty() ? "" : ": " + why));
        }
        return res;
    }

    /** Backups of this user, newest first. */
    JSONArray list(String name) throws Exception {
        HttpUrl url = HttpUrl.get(FILES).newBuilder()
                .addQueryParameter("spaces", "appDataFolder")
                .addQueryParameter("q", "name='" + name + "'")
                .addQueryParameter("orderBy", "createdTime desc")
                .addQueryParameter("fields", "files(id,createdTime,size,appProperties)").build();
        try (Response res = run(new Request.Builder().url(url))) {
            return new JSONObject(res.body().string()).getJSONArray("files");
        }
    }

    void upload(String name, java.io.File data, JSONObject props) throws Exception {
        JSONObject meta = new JSONObject().put("name", name)
                .put("parents", new JSONArray().put("appDataFolder"));
        meta.put("appProperties", props);
        String session;
        try (Response res = run(new Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable")
                .post(RequestBody.create(meta.toString(), MediaType.get("application/json; charset=utf-8"))))) {
            session = res.header("Location");
        }
        if (session == null) throw new IOException("Upload start nahi hua");
        run(new Request.Builder().url(session)
                .put(RequestBody.create(data, MediaType.get("application/octet-stream")))).close();
    }

    void download(String id, java.io.File into) throws Exception {
        try (Response res = run(new Request.Builder().url(FILES + "/" + id + "?alt=media"));
             java.io.InputStream in = res.body().byteStream();
             java.io.OutputStream out = new java.io.FileOutputStream(into)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
    }

    String accountEmail() {
        try (Response res = run(new Request.Builder()
                .url("https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)"))) {
            return new JSONObject(res.body().string()).getJSONObject("user").optString("emailAddress");
        } catch (Exception e) {
            return "";   // only for display
        }
    }

    void delete(String id) throws Exception {
        run(new Request.Builder().url(FILES + "/" + id).delete()).close();
    }
}
