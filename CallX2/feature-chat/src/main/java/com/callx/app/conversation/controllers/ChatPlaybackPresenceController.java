package com.callx.app.conversation.controllers;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;

import java.util.Collections;
import java.util.Set;

/**
 * Playback presence — Instagram-DM-style "listening…/watching…" indicator.
 * Sibling of ChatPresenceController's per-message viewing dot, but driven by
 * actual audio/video PLAYBACK instead of scroll position:
 *
 * Firebase path: chatPlayback/{chatId}/{uid} = messageId currently playing
 * (removed the instant playback pauses, finishes, errors out, or the
 * Activity is torn down). See FirebaseUtils#getChatPlaybackRef.
 *
 * Wiring:
 *  • OUTGOING — MessagePagingAdapter calls back through
 *    ActionListener#onPlaybackStateChanged(Message, boolean) whenever ITS
 *    own MediaPlayer starts/stops a voice note; MediaViewerActivity (full-
 *    screen video) writes directly via the same FirebaseUtils ref since it
 *    lives outside the chat screen. Both funnel into publishPlaybackState().
 *  • INCOMING — watchPartnerPlayback() mirrors the partner's node into a
 *    single-element (or empty) Set<messageId>, fed straight into
 *    MessagePagingAdapter#setPlayingMessageIds so the exact bubble being
 *    played lights up with a small "🎧 listening…" badge.
 */
public class ChatPlaybackPresenceController {

    private final ChatActivityDelegate delegate;
    private ValueEventListener partnerPlaybackListener;

    /** Last messageId we actually wrote — guards against redundant writes
     *  (e.g. the seekbar progress tick firing far more often than the
     *  play/pause state actually changes). */
    private String lastWrittenMessageId;

    // v1277 PERF: play/pause used to fire 3 RTDB ops straight from the tap (main thread). Now the wanted state is coalesced:
    //  - start/switch is written ~250 ms later (never inside the tap frame),
    //  - pause is written ~1 s later, so pause -> resume of the same clip inside that window writes NOTHING,
    //  - onDisconnect().removeValue() is armed once per controller, not on every play.
    private static final long WRITE_DELAY_MS = 250L;
    private static final long CLEAR_DELAY_MS = 1000L;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String desiredMessageId;           // what the partner SHOULD see once the debounce fires
    private boolean onDisconnectArmed;
    private final Runnable flushRunnable = new Runnable() {
        @Override public void run() { flushNow(); }
    };

    public ChatPlaybackPresenceController(ChatActivityDelegate delegate) {
        this.delegate = delegate;
    }

    // ── Init / teardown ──────────────────────────────────────────────────

    public void init() {
        if (partnerPlaybackListener != null) return;   // v1278: lazy + idempotent
        watchPartnerPlayback();
    }

    public void release() {
        if (partnerPlaybackListener != null && delegate.getChatId() != null
                && delegate.getPartnerUid() != null) {
            FirebaseUtils.getChatPlaybackRef(delegate.getChatId())
                    .child(delegate.getPartnerUid())
                    .removeEventListener(partnerPlaybackListener);
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRES_DETACH);
            partnerPlaybackListener = null;
        }
        // Activity is going away for good — flush immediately, no debounce,
        // so we don't leave a stale "listening" badge on the partner's screen.
        handler.removeCallbacks(flushRunnable);
        desiredMessageId = null;
        flushNow();
        disarmOnDisconnect();
    }

    // ── Outgoing: publish what WE are currently playing ─────────────────

    /** Call with the messageId + true when our own MediaPlayer/ExoPlayer
     *  starts a voice note or video, and with playing=false (messageId is
     *  ignored) the moment it pauses, finishes, errors, or we switch to a
     *  different bubble. Safe to call redundantly. */
    public void publishPlaybackState(String messageId, boolean playing) {
        final String want = playing ? messageId : null;
        desiredMessageId = want;
        handler.removeCallbacks(flushRunnable);
        if (java.util.Objects.equals(want, lastWrittenMessageId)) return;   // already what the partner sees (e.g. pause -> resume)
        handler.postDelayed(flushRunnable, want == null ? CLEAR_DELAY_MS : WRITE_DELAY_MS);
    }

    private void flushNow() {
        final String messageId = desiredMessageId;
        String chatId = delegate.getChatId();
        String uid = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;
        if (messageId != null && messageId.equals(lastWrittenMessageId)) return;
        if (messageId == null && lastWrittenMessageId == null) return;
        lastWrittenMessageId = messageId;

        DatabaseReference ref = FirebaseUtils.getChatPlaybackRef(chatId).child(uid);
        if (messageId == null) {
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRES_CLEAR);
            ref.removeValue();
        } else {
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRES_SET);
            ref.setValue(messageId);
            // Safety net: if the app dies mid-playback (process killed, connection drop), Firebase clears the badge for us.
            // Armed once - the server keeps it until it fires or we cancel it in release().
            if (!onDisconnectArmed) {
                com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRES_ONDISC);
                ref.onDisconnect().removeValue();
                onDisconnectArmed = true;
            }
        }
    }

    private void disarmOnDisconnect() {
        if (!onDisconnectArmed) return;
        onDisconnectArmed = false;
        String chatId = delegate.getChatId();
        String uid = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;
        FirebaseUtils.getChatPlaybackRef(chatId).child(uid).onDisconnect().cancel();
    }

    // ── Incoming: mirror the PARTNER's playback into the bubble badge ───

    private void watchPartnerPlayback() {
        String chatId = delegate.getChatId();
        String partnerUid = delegate.getPartnerUid();
        if (chatId == null || partnerUid == null || partnerUid.isEmpty()) return;

        partnerPlaybackListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot s) {
                com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRES_EVENT);
                String messageId = s.getValue(String.class);
                Set<String> ids = (messageId == null || messageId.isEmpty())
                        ? Collections.emptySet()
                        : Collections.singleton(messageId);
                if (delegate.getPagingAdapter() != null) {
                    delegate.getPagingAdapter().setPlayingMessageIds(ids);
                }
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRES_ATTACH);
        FirebaseUtils.getChatPlaybackRef(chatId)
                .child(partnerUid)
                .addValueEventListener(partnerPlaybackListener);
    }
}
