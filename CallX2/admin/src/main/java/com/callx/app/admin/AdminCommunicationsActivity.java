package com.callx.app.admin;

import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.util.HashMap;
import java.util.Map;

/** Composer for the official CallX chat (all users or a single uid). */
public class AdminCommunicationsActivity extends AppCompatActivity {
    private EditText title, body, uid, buttonText, buttonLink;
    private TextView mediaStatus;
    private Button sendButton;
    private AdminMediaUpload.Result media;
    private boolean uploading;

    private final ActivityResultLauncher<String[]> picker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), this::upload);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = AdminUi.screen(this);
        root.addView(AdminUi.toolbar(this, "Official messages"),
            new LinearLayout.LayoutParams(-1, AdminUi.dp(this, 56)));
        android.widget.ScrollView scroll = AdminUi.scroll(this);
        LinearLayout content = AdminUi.column(this);
        scroll.addView(content, new ViewGroup.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        content.addView(AdminUi.title(this, "Post in the CallX chat"));
        title = AdminUi.field(this, "Title");
        body = AdminUi.field(this, "Message");
        body.setMinLines(4);
        uid = AdminUi.field(this, "User UID (empty = all users)");
        buttonText = AdminUi.field(this, "Button text (optional)");
        buttonLink = AdminUi.field(this, "Button link, https:// (optional)");
        content.addView(title);
        content.addView(body);
        content.addView(uid);
        content.addView(buttonText);
        content.addView(buttonLink);
        content.addView(AdminUi.button(this, "Attach image / video",
            v -> picker.launch(new String[]{"image/*", "video/*"})));
        mediaStatus = AdminUi.label(this, "No media");
        content.addView(mediaStatus);
        content.addView(AdminUi.button(this, "Remove media", v -> {
            if (uploading) return;
            media = null;
            mediaStatus.setText("No media");
        }));
        sendButton = AdminUi.button(this, "Send", v -> send());
        content.addView(sendButton);
        setContentView(root);
    }

    private void upload(Uri uri) {
        if (uri == null || uploading) return;
        uploading = true;
        media = null;
        mediaStatus.setText("Uploading…");
        AdminMediaUpload.upload(getApplicationContext(), uri, new AdminMediaUpload.Callback() {
            @Override public void onDone(AdminMediaUpload.Result result) {
                uploading = false;
                media = result;
                mediaStatus.setText("Attached: " + result.type);
            }
            @Override public void onError(String message) {
                uploading = false;
                mediaStatus.setText("Upload failed: " + message);
            }
        });
    }

    private static String value(EditText e) {
        return e.getText().toString().trim();
    }

    private void send() {
        String t = value(title), b = value(body), u = value(uid);
        String bt = value(buttonText), bl = value(buttonLink);
        if (uploading) { AdminUi.toast(this, "Wait for the upload to finish"); return; }
        if (t.isEmpty() || b.isEmpty()) { AdminUi.toast(this, "Title and message are required"); return; }
        if (bt.isEmpty() != bl.isEmpty()) { AdminUi.toast(this, "Give both button text and link"); return; }
        AdminUi.confirm(this, "Send message",
            "Send to " + (u.isEmpty() ? "ALL users" : u) + "?\n\n" + t + "\n" + b,
            "Send", () -> {
                Map<String, Object> p = new HashMap<>();
                p.put("title", t);
                p.put("body", b);
                p.put("targetUid", u);
                p.put("buttonText", bt);
                p.put("buttonLink", bl);
                if (media != null) {
                    p.put("mediaUrl", media.url);
                    p.put("mediaType", media.type);
                    p.put("duration", media.durationSeconds);
                }
                sendButton.setEnabled(false);
                AdminApi.call("sendAnnouncement", p, new AdminApi.Callback() {
                    @Override public void onSuccess(Object value) {
                        sendButton.setEnabled(true);
                        Object pushed = AdminApi.map(value).get("pushed");
                        AdminUi.toast(AdminCommunicationsActivity.this, Boolean.TRUE.equals(pushed)
                            ? "Posted and notification sent" : "Posted (no notification sent)");
                        title.setText("");
                        body.setText("");
                        media = null;
                        mediaStatus.setText("No media");
                    }
                    @Override public void onError(String error) {
                        sendButton.setEnabled(true);
                        AdminUi.toast(AdminCommunicationsActivity.this, error);
                    }
                });
            });
    }
}
