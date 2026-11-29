package com.callx.app.conversation.controllers;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;

import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;

/**
 * Live typing PREVIEW — separate from ChatPresenceController's plain
 * boolean "typing"/{chatId}/{uid} flag (which only drives the 3-dot
 * ll_typing_strip pill). This controller mirrors the partner's actual
 * in-progress draft text, character by character, into
 * ll_live_typing_preview / tv_live_typing_preview — including deletions,
 * so the box updates live as they type AND as they erase.
 *
 * Firebase path: typingContent/{chatId}/{uid} = "<current draft text>"
 * Cleared (set to "") on send, on text-empty, and on screen leave.
 */
public class ChatLiveTypingController {

    // PERF: 150ms was a pure trailing debounce — it only skips a write while
    // the gap between keystrokes is UNDER 150ms. Real typing cadence is
    // usually slower than that (150-400ms/char is normal, more with
    // thinking pauses), so in practice almost every keystroke still landed
    // its own Firebase write once the timer caught up — no other feature in
    // the app pushes on every keystroke like this. TRAILING_DEBOUNCE_MS
    // keeps the same "feels live" responsiveness once typing pauses;
    // MIN_WRITE_INTERVAL_MS adds a floor so a fast, uninterrupted typing
    // burst can't write more often than that, regardless of per-char gaps.
    private static final long TRAILING_DEBOUNCE_MS = 150;
    private static final long MIN_WRITE_INTERVAL_MS = 400;
    private static final String NODE = "typingContent";

    private final ChatActivityDelegate delegate;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private ValueEventListener partnerPreviewListener;
    private String lastWrittenValue = null;
    private long lastWriteAtMs = 0L;
    // v958: trailing debounce WITHOUT a per-keystroke String copy / Runnable / remove+post: the caller hands us
    // the live CharSequence, keystrokes only stamp a time, ONE tick re-posts itself for the remaining slack and
    // only then (once per actual write) turns the text into a String.
    private CharSequence latestSource = null;
    private long lastEditMs = 0L;
    private boolean tickPosted = false;
    private final Runnable writeTick = this::onWriteTick;

    public ChatLiveTypingController(ChatActivityDelegate delegate) {
        this.delegate = delegate;
    }

    // ── Init / teardown ─────────────────────────────────────────────────

    public void init() {
        watchPartnerLivePreview();
    }

    public void destroy() {
        if (partnerPreviewListener != null && delegate.getChatId() != null) {
            contentRef().removeEventListener(partnerPreviewListener);
            partnerPreviewListener = null;
        }
        cancelPendingWrite();
        // Best-effort clear so we don't leave a stale draft visible to the
        // partner after we leave the screen.
        clearOurPreview();
    }

    // ── Outgoing: push OUR current draft text (debounced) ───────────────

    /** Call this from the input bar's TextWatcher.onTextChanged, alongside
     *  the existing presenceController.setOurTypingStatus() call. */
    public void onOurTextChanged(String currentText) {
        onOurTextChanged((CharSequence) currentText);
    }

    /** v958: allocation-free variant — pass the EditText's live text; it is read only when a write is due. */
    public void onOurTextChanged(CharSequence live) {
        latestSource = live;
        lastEditMs = SystemClock.elapsedRealtime();
        if (!tickPosted) {
            tickPosted = true;
            handler.postDelayed(writeTick, requiredDelayMs());
        }
    }

    // PERF: same throttle + trailing-debounce rule as before — wait max(150ms quiet, 400ms since last write),
    // measured from the latest keystroke.
    private long requiredDelayMs() {
        return Math.max(TRAILING_DEBOUNCE_MS, MIN_WRITE_INTERVAL_MS - (lastEditMs - lastWriteAtMs));
    }

    private void onWriteTick() {
        final long idle = SystemClock.elapsedRealtime() - lastEditMs;
        final long required = requiredDelayMs();
        if (idle < required) {
            handler.postDelayed(writeTick, required - idle);
            return;
        }
        tickPosted = false;
        final CharSequence src = latestSource;
        writeOurPreview(src == null ? "" : src.toString());
    }

    private void cancelPendingWrite() {
        handler.removeCallbacks(writeTick);
        tickPosted = false;
        latestSource = null;
    }

    /** Call on send / clear-input so the partner's box empties immediately
     *  instead of lingering until the next debounce tick. */
    public void clearOurPreview() {
        cancelPendingWrite();
        // Deliberately bypasses the throttle floor — clearing should always
        // be instant, never delayed behind MIN_WRITE_INTERVAL_MS.
        writeOurPreviewNow("");
    }

    private void writeOurPreview(String text) {
        writeOurPreviewNow(text);
    }

    private void writeOurPreviewNow(String text) {
        if (delegate.getChatId() == null || delegate.getCurrentUid() == null) return;
        // Avoid redundant writes (e.g. repeated empty-string clears).
        if (text != null && text.equals(lastWrittenValue)) return;
        lastWrittenValue = text;
        lastWriteAtMs = SystemClock.elapsedRealtime();
        contentRef().setValue(text == null ? "" : text);
    }

    // ── Incoming: mirror PARTNER's live draft text into the preview box ─

    private void watchPartnerLivePreview() {
        if (delegate.getChatId() == null || delegate.getPartnerUid() == null) return;
        partnerPreviewListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                String text = snapshot.getValue(String.class);
                showPartnerPreview(text);
            }

            @Override
            public void onCancelled(DatabaseError error) { }
        };
        FirebaseUtils.db().getReference(NODE)
                .child(delegate.getChatId())
                .child(delegate.getPartnerUid())
                .addValueEventListener(partnerPreviewListener);
    }

    private void showPartnerPreview(String text) {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding == null || binding.llLiveTypingPreview == null) return;

        if (text == null || text.isEmpty()) {
            binding.llLiveTypingPreview.setVisibility(View.GONE);
            binding.llLiveTypingPreview.clearPreview();
            return;
        }
        binding.llLiveTypingPreview.setPreviewText(text);
        binding.llLiveTypingPreview.setVisibility(View.VISIBLE);
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private DatabaseReference contentRef() {
        return FirebaseUtils.db().getReference(NODE)
                .child(delegate.getChatId())
                .child(delegate.getCurrentUid());
    }
}
