package com.callx.app.chat.ui;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.utils.DraftStore;

/**
 * One draft engine for every chat composer (1:1 ChatActivity, GroupChatActivity, GroupTopicChatActivity).
 *
 * Per chat open: one in-memory SharedPreferences read ({@link #read()}) and, if a draft exists, one setText.
 * Short link-free drafts go in silently (no watcher pass, no auto-list/capitalize, no "typing…").
 * While typing: keystrokes only stamp a time; ONE posted tick re-posts itself for the remaining slack
 * (no Runnable allocation / removeCallbacks churn). Saves are skipped when the field still equals what was
 * last persisted (TextUtils.equals — no String copy), and the actual SharedPreferences edit runs on
 * DraftStore's serial background queue. Main thread only.
 */
public final class ChatDraftController {

    public static final long DEFAULT_DEBOUNCE_MS = 1500L;

    private final Context app;
    @Nullable private final String key;
    private final EditText field;
    private final long debounceMs;
    /** v1400: created on the first keystroke only — opening a chat (with or without a draft) allocates neither. */
    private Handler handler;
    private Runnable tick;
    private boolean tickPosted;
    private long lastEditMs;
    /** What DraftStore holds for {@link #key} right now (main thread only). */
    private String lastPersisted = "";

    public ChatDraftController(@NonNull Context context, @Nullable String key, @NonNull EditText field) {
        this(context, key, field, DEFAULT_DEBOUNCE_MS);
    }

    public ChatDraftController(@NonNull Context context, @Nullable String key, @NonNull EditText field,
                               long debounceMs) {
        this.app = context.getApplicationContext();
        this.key = TextUtils.isEmpty(key) ? null : key;
        this.field = field;
        this.debounceMs = debounceMs;
    }

    /** Pre-loads the drafts file on IO (once per process). Call before inflate. */
    public static void warm(@NonNull Context context) {
        DraftStore.warm(context);
    }

    /** Synchronous, in-memory. Null when there is no draft. */
    @Nullable
    public String read() {
        if (key == null) return null;
        final String d = DraftStore.get(app, key);
        return (d == null || d.isEmpty()) ? null : d;
    }

    /**
     * Puts a saved draft into the field ALWAYS silently on the chat composer (GifAwareEditText): no text-change
     * dispatch, so a restore never reads as "user is typing" (no presence write, no live-typing preview write,
     * no draft re-save) — also for long / URL drafts. The caller then runs only the UI bits a draft needs
     * (char counter, link preview). A plain EditText (topic chat, no composer watcher) gets a normal setText.
     *
     * @return true when the text went in silently (caller must do the follow-up UI itself)
     */
    public boolean apply(@NonNull String draft) {
        lastPersisted = draft;
        final boolean silent = field instanceof GifAwareEditText;
        if (silent) ((GifAwareEditText) field).setTextSilently(draft);
        else field.setText(draft);
        field.setSelection(draft.length());
        return silent;
    }

    /** Host hooks for {@link #restore}; both are optional pieces of UI work a restored draft needs. */
    public interface RestoreCallback {
        /** The draft has visible text: sync any host-side "has text" flags BEFORE the field is filled. */
        void onHasText();
        /** The draft went in silently (no watcher pass): run only the UI a draft itself needs (counter, link card). */
        void onRestoredSilently(@NonNull String draft);
    }

    /**
     * v1401: THE one open-path restore for every composer (1:1, group; topic passes nulls). One in-memory read;
     * returns immediately when there is no draft. Order matters and is the same everywhere: icon bar snaps to the
     * has-text state (no animation) -> capsule pre-decides single/multi row from the draft width -> silent setText.
     *
     * @return the restored draft, or null when there was none
     */
    @Nullable
    public String restore(@Nullable ChatIconBarView iconBar, @Nullable ChatInputBarContainer capsule,
                          @Nullable RestoreCallback cb) {
        final String draft = read();
        if (draft == null) return null;
        if (TextUtils.getTrimmedLength(draft) > 0) {
            if (cb != null) cb.onHasText();
            if (iconBar != null) iconBar.snapTextState(true);
        }
        if (capsule != null) capsule.presetMultiModeFor(draft);
        if (apply(draft) && cb != null) cb.onRestoredSilently(draft);
        return draft;
    }

    /** Call from the (frame-coalesced) text-change path. Cost: one clock read; one post per idle burst. */
    public void onTextChanged() {
        if (key == null) return;
        // Field emptied and store already empty (e.g. right after send): nothing will ever need saving.
        if (field.length() == 0 && lastPersisted.isEmpty()) {
            cancelTick();
            return;
        }
        lastEditMs = SystemClock.uptimeMillis();
        if (!tickPosted) {
            if (handler == null) { handler = new Handler(Looper.getMainLooper()); tick = this::onTick; }
            tickPosted = true;
            handler.postDelayed(tick, debounceMs);
        }
    }

    private void onTick() {
        final long idle = SystemClock.uptimeMillis() - lastEditMs;
        if (idle < debounceMs) {
            handler.postDelayed(tick, debounceMs - idle);
            return;
        }
        tickPosted = false;
        saveNow();
    }

    /** Persist the latest field value now (pause / destroy). No-op when unchanged. */
    public void flush() {
        cancelTick();
        saveNow();
    }

    /** Draft gone (message sent / scheduled). */
    public void clear() {
        cancelTick();
        if (key == null || lastPersisted.isEmpty()) return;
        lastPersisted = "";
        DraftStore.clearAsync(app, key);
    }

    /** Drop the pending tick (onDestroy, after the final flush). */
    public void release() {
        cancelTick();
    }

    private void cancelTick() {
        if (tickPosted) {
            handler.removeCallbacks(tick);
            tickPosted = false;
        }
    }

    private void saveNow() {
        if (key == null) return;
        final CharSequence cur = field.getText();
        if (TextUtils.equals(cur != null ? cur : "", lastPersisted)) return;
        final String text = cur != null ? cur.toString() : "";
        lastPersisted = text;
        DraftStore.saveAsync(app, key, text);
    }
}
