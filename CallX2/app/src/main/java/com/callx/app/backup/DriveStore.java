package com.callx.app.backup;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** The app's hidden folder in the user's Google Drive (scope drive.appdata). */
final class DriveStore {
    private static final String FILES = "https://www.googleapis.com/drive/v3/files";
    private static final String UPLOAD = "https://www.googleapis.com/upload/drive/v3/files?uploadType=";
    private static final long SMALL = 5L * 1024 * 1024;   // Drive's limit for a one-request upload
    // shared: connections are reused across files and runs
    private static final OkHttpClient http = new OkHttpClient.Builder()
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

    /** Every file whose name starts with the prefix. */
    java.util.List<JSONObject> files(String prefix) throws Exception {
        java.util.List<JSONObject> found = new java.util.ArrayList<>();
        String page = null;
        do {
            HttpUrl.Builder url = HttpUrl.get(FILES).newBuilder()
                    .addQueryParameter("spaces", "appDataFolder")
                    .addQueryParameter("q", "name contains '" + prefix + "'")
                    .addQueryParameter("pageSize", "1000")
                    .addQueryParameter("fields", "nextPageToken,files(id,name,size)");
            if (page != null) url.addQueryParameter("pageToken", page);
            try (Response res = run(new Request.Builder().url(url.build()))) {
                JSONObject body = new JSONObject(res.body().string());
                JSONArray files = body.getJSONArray("files");
                for (int i = 0; i < files.length(); i++) found.add(files.getJSONObject(i));
                page = body.has("nextPageToken") ? body.getString("nextPageToken") : null;
            }
        } while (page != null);
        return found;
    }

    /** name -> id */
    java.util.Map<String, String> listPrefix(String prefix) throws Exception {
        java.util.Map<String, String> found = new java.util.HashMap<>();
        for (JSONObject f : files(prefix)) found.put(f.getString("name"), f.getString("id"));
        return found;
    }

    long sizeOf(String prefix) throws Exception {
        long sum = 0;
        for (JSONObject f : files(prefix)) sum += f.optLong("size");
        return sum;
    }

    /** Remembers an upload session, so a later run can continue the same sealed file. */
    interface Session { String load(); void save(String url); }

    void upload(String name, java.io.File data, JSONObject props) throws Exception {
        upload(name, data, props, null);
    }

    void upload(String name, java.io.File data, JSONObject props, Session saved) throws Exception {
        JSONObject meta = new JSONObject().put("name", name)
                .put("parents", new JSONArray().put("appDataFolder"));
        meta.put("appProperties", props);
        MediaType json = MediaType.get("application/json; charset=utf-8");
        MediaType binary = MediaType.get("application/octet-stream");
        if (data.length() <= SMALL) {
            run(new Request.Builder().url(UPLOAD + "multipart").post(new MultipartBody.Builder()
                    .setType(MediaType.get("multipart/related"))
                    .addPart(RequestBody.create(meta.toString(), json))
                    .addPart(RequestBody.create(data, binary)).build())).close();
            return;
        }
        String session = saved == null ? null : saved.load();
        long from = session == null ? 0 : uploaded(session, data.length());
        if (from < 0) { session = null; from = 0; }   // expired
        if (session == null) {
            try (Response res = run(new Request.Builder().url(UPLOAD + "resumable")
                    .post(RequestBody.create(meta.toString(), json)))) {
                session = res.header("Location");
            }
            if (session == null) throw new IOException("Upload start nahi hua");
            if (saved != null) saved.save(session);
        }
        for (int attempt = 1; from < data.length(); attempt++) {
            try {
                Request.Builder put = new Request.Builder().url(session).put(tail(data, from, binary));
                if (from > 0) put.header("Content-Range",
                        "bytes " + from + "-" + (data.length() - 1) + "/" + data.length());
                run(put).close();
                return;
            } catch (IOException e) {
                if (attempt >= 3) throw e;
                Thread.sleep(2000L * attempt);
                from = uploaded(session, data.length());   // continue where Drive stopped
                if (from < 0) throw e;
            }
        }
    }

    /** Bytes Drive already has for this session; -1 when the session is gone. */
    private long uploaded(String session, long total) throws IOException {
        try (Response res = http.newCall(new Request.Builder().url(session).header("Authorization", auth)
                .header("Content-Range", "bytes */" + total)
                .put(RequestBody.create(new byte[0], null)).build()).execute()) {
            if (res.isSuccessful()) return total;
            if (res.code() != 308) return -1;
            String range = res.header("Range");   // "bytes=0-12345"
            return range == null ? 0 : Long.parseLong(range.substring(range.lastIndexOf('-') + 1)) + 1;
        }
    }

    private static RequestBody tail(java.io.File file, long from, MediaType type) {
        return new RequestBody() {
            @Override public MediaType contentType() { return type; }
            @Override public long contentLength() { return file.length() - from; }
            @Override public void writeTo(okio.BufferedSink sink) throws IOException {
                try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(file, "r")) {
                    in.seek(from);
                    byte[] buf = new byte[65536];
                    for (int n; (n = in.read(buf)) > 0; ) sink.write(buf, 0, n);
                }
            }
        };
    }

    void download(String id, java.io.File into) throws Exception {
        try (Response res = run(new Request.Builder().url(FILES + "/" + id + "?alt=media"));
             java.io.InputStream in = res.body().byteStream();
             java.io.OutputStream out = new java.io.FileOutputStream(into)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
    }

    /** Account storage: "limit" (absent when unlimited) and "usage", in bytes. */
    JSONObject quota() throws Exception {
        try (Response res = run(new Request.Builder()
                .url("https://www.googleapis.com/drive/v3/about?fields=storageQuota"))) {
            return new JSONObject(res.body().string()).getJSONObject("storageQuota");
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
