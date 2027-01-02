package com.callx.app.official;

import android.content.Context;
import android.content.Intent;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.util.AttributeSet;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.callx.app.chat.R;
import com.callx.app.lock.ChatLockManager;
import com.google.firebase.messaging.FirebaseMessaging;
import java.util.List;

/** Pinned "CallX ✔" row above the chat list. Stays hidden until a message exists. */
public class OfficialRowView extends LinearLayout {
    private final TextView preview, time, badge;
    private static final java.util.concurrent.ExecutorService IO =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static String subscribedUid;
    private final OfficialStore.Listener listener = list -> { messages = list; render(); };
    private OfficialStore store;
    private Boolean locked;   // null until read off the main thread
    private List<OfficialStore.Msg> messages;
    private boolean searching;
    private final Runnable connect = () -> {
        store = OfficialStore.get();
        store.subscribe(listener);
        subscribeTopicOnce();
    };
    private final Runnable afterFrame = () -> post(connect);

    public OfficialRowView(Context c, AttributeSet a) {
        super(c, a);
        int p = OfficialUi.dp(c, 16);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(p, p / 2, p, p / 2);
        addView(OfficialUi.avatar(c, 52), OfficialUi.dp(c, 52), OfficialUi.dp(c, 52));
        LinearLayout mid = new LinearLayout(c);
        mid.setOrientation(VERTICAL);
        mid.setPadding(p, 0, p / 2, 0);
        mid.addView(OfficialUi.text(c, OfficialStore.NAME + " ✔", 16, false));
        preview = OfficialUi.text(c, "", 14, true);
        preview.setSingleLine(true);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(preview);
        addView(mid, new LayoutParams(0, -2, 1));
        LinearLayout end = new LinearLayout(c);
        end.setOrientation(VERTICAL);
        end.setGravity(Gravity.END);
        time = OfficialUi.text(c, "", 12, true);
        badge = OfficialUi.text(c, "", 12, false);
        badge.setTextColor(android.graphics.Color.WHITE);
        badge.setBackground(OfficialUi.round(OfficialUi.BRAND, p));
        badge.setPadding(p / 2, 0, p / 2, 0);
        end.addView(time);
        end.addView(badge, -2, -2);
        addView(end);
        setVisibility(GONE);
        setOnClickListener(v -> c.startActivity(new Intent(c, OfficialChatActivity.class)));
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        EditText search = getRootView().findViewById(R.id.et_chat_search);
        if (search != null && getTag() == null) {
            setTag(Boolean.TRUE);
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void afterTextChanged(Editable s) {
                    searching = s.length() > 0;
                    render();
                }
            });
        }
        render();                    // saved preview, so the list does not jump later
        readLock();
        postOnAnimation(afterFrame); // Firebase work after the first frame
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(afterFrame);
        removeCallbacks(connect);
        if (store != null) store.unsubscribe(listener);
        super.onDetachedFromWindow();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {   // unread / lock may have changed in another screen
            render();
            readLock();
        }
    }

    private void subscribeTopicOnce() {
        String uid = com.google.firebase.auth.FirebaseAuth.getInstance().getUid();
        if (uid == null || uid.equals(subscribedUid)
                || OfficialStore.prefs(getContext()).getBoolean("blocked", false)) return;
        subscribedUid = uid;
        FirebaseMessaging.getInstance().subscribeToTopic(OfficialStore.TOPIC);
    }

    /** The first lock read builds encrypted prefs (Keystore), so never on the main thread. */
    private void readLock() {
        android.content.Context app = getContext().getApplicationContext();
        IO.execute(() -> {
            boolean now = ChatLockManager.getInstance(app).isLocked(OfficialStore.CHAT_ID);
            post(() -> {
                if (locked != null && locked == now) return;
                locked = now;
                render();
            });
        });
    }

    private void render() {
        android.content.SharedPreferences prefs = OfficialStore.prefs(getContext());
        long read = prefs.getLong("lastRead", 0);
        String text;
        long at;
        String count;
        if (messages == null) {      // not loaded yet: what the row showed last time
            text = prefs.getString("lastText", "");
            at = prefs.getLong("lastAt", 0);
            count = at > read ? prefs.getString("lastCount", "") : "";
        } else if (messages.isEmpty()) {
            prefs.edit().remove("lastText").remove("lastAt").remove("lastCount").apply();
            text = "";
            at = 0;
            count = "";
        } else {
            OfficialStore.Msg last = messages.get(messages.size() - 1);
            text = last.title.isEmpty() ? last.body : last.title;
            at = last.createdAt;
            int unread = 0;
            for (OfficialStore.Msg m : messages) if (m.createdAt > read) unread++;
            count = unread == 0 ? "" : unread == messages.size() && store.hasMore()
                    ? unread + "+" : String.valueOf(unread);
            prefs.edit().putString("lastText", text).putLong("lastAt", at)
                    .putString("lastCount", count).apply();
        }
        if (at == 0 || searching) { setVisibility(GONE); return; }
        setVisibility(VISIBLE);
        boolean blocked = prefs.getBoolean("blocked", false);
        preview.setText(blocked ? "Blocked" : locked == null ? "" : locked ? "🔒 Locked chat" : text);
        time.setText(DateUtils.getRelativeTimeSpanString(at));
        badge.setText(count);
        badge.setVisibility(count.isEmpty() || blocked ? GONE : VISIBLE);
    }
}
