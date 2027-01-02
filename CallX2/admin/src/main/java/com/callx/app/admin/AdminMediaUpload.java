package com.callx.app.admin;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.callx.app.corelite.RenderActionClient;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import okio.Okio;
import okio.Source;

/** Signed Cloudinary upload (signature from the server's /cloudinary/sign). */
final class AdminMediaUpload {
    static final class Result {
        String url, type;
        long durationSeconds;
    }

    interface Callback {
        void onDone(Result result);
        void onError(String message);
    }

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .readTimeout(3, TimeUnit.MINUTES).writeTimeout(3, TimeUnit.MINUTES).build();

    static void upload(Context c, Uri uri, Callback callback) {
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            try {
                String mime = c.getContentResolver().getType(uri);
                String type = mime != null && mime.startsWith("video/") ? "video" : "image";

                JSONObject ask = new JSONObject().put("folder", "callx/official").put("resource_type", type);
                JSONObject sign = json(new Request.Builder()
                        .url(RenderActionClient.SERVER_URL + "/cloudinary/sign")
                        .post(RequestBody.create(ask.toString(), MediaType.get("application/json")))
                        .build());

                RequestBody file = new RequestBody() {
                    @Override public MediaType contentType() {
                        return MediaType.parse(mime == null ? "application/octet-stream" : mime);
                    }
                    @Override public void writeTo(BufferedSink sink) throws IOException {
                        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                            if (in == null) throw new IOException("Cannot open file");
                            try (Source source = Okio.source(in)) { sink.writeAll(source); }
                        }
                    }
                };
                RequestBody form = new MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("file", "official", file)
                        .addFormDataPart("api_key", sign.getString("api_key"))
                        .addFormDataPart("timestamp", sign.getString("timestamp"))
                        .addFormDataPart("signature", sign.getString("signature"))
                        .addFormDataPart("folder", sign.getString("folder"))
                        .build();
                JSONObject done = json(new Request.Builder()
                        .url("https://api.cloudinary.com/v1_1/" + sign.getString("cloud_name")
                                + "/" + type + "/upload")
                        .post(form).build());

                Result r = new Result();
                r.url = done.getString("secure_url");
                r.type = type;
                r.durationSeconds = Math.round(done.optDouble("duration", 0));
                main.post(() -> callback.onDone(r));
            } catch (Exception e) {
                main.post(() -> callback.onError(String.valueOf(e.getMessage())));
            }
        }).start();
    }

    private static JSONObject json(Request request) throws Exception {
        try (Response response = HTTP.newCall(request).execute()) {
            String raw = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code() + " " + raw);
            return new JSONObject(raw);
        }
    }
}
