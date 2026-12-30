package com.callx.app.conversation.controllers;

import android.view.View;

import androidx.annotation.NonNull;

import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.models.Message;
import com.callx.app.utils.ChatPresenceRepo;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.SecurityManager;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;

/**
 * Handles typing indicator, online/last-seen status, mute, mark-read logic,
 * and the "watching banner" — an animated avatar + name strip that pops in
 * when the partner currently has THIS chat screen open & foregrounded
 * (as opposed to having navigated away to another screen/app). This is
 * fully separate from — and never overrides — the normal online/last-seen
 * status line.
 */
public class ChatPresenceController {
    /** ONE shared main-thread Handler (was 6 separate allocations per chat open). Only removeCallbacks(Runnable) is used on it. */
    private static final android.os.Handler MAIN_H = new android.os.Handler(android.os.Looper.getMainLooper());

    /** v1070: the one shared main-thread Handler for all presence controllers (callers only removeCallbacks(own Runnable)). */
    public static android.os.Handler sharedMainHandler() { return MAIN_H; }

    // ── v1070: privacy flags cached (EncryptedSharedPreferences decrypts key+value on EVERY read) ──
    private volatile Boolean cachedReadReceipts;
    private volatile Boolean cachedWatchingPresence;
    private volatile boolean released;

    private void refreshPrivacyFlagsAsync() {
        final android.app.Activity act = delegate.getActivity();
        if (act == null) return;
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            SecurityManager sm = SecurityManager.get(act);
            cachedReadReceipts = sm.isReadReceiptsEnabled();
            cachedWatchingPresence = sm.isWatchingPresenceEnabled();
        });
    }

    private boolean readReceiptsEnabled() {
        Boolean v = cachedReadReceipts;
        if (v == null) { // only if init's background refresh hasn't landed yet: read once, then cached
            v = SecurityManager.get(delegate.getActivity()).isReadReceiptsEnabled();
            cachedReadReceipts = v;
        }
        return v;
    }

    private boolean watchingPresenceEnabled() {
        Boolean v = cachedWatchingPresence;
        if (v == null) {
            v = SecurityManager.get(delegate.getActivity()).isWatchingPresenceEnabled();
            cachedWatchingPresence = v;
        }
        return v;
    }


    // Presence path is centralized in FirebaseUtils.getChatPresenceRef(id) —
    // shared with GroupWatchingController so both 1:1 and group chats use
    // the same chatPresence/{id}/{uid}=true node.

    private final ChatActivityDelegate delegate;

    // ULTRA-OPT: voice-recording-strip view refs cached on first lookup
    // instead of calling findViewById() on every showVoiceRecordingStrip()/
    // hideVoiceRecordingStrip() call — same pattern documented in
    // RecordingPreviewController ("cached on attach instead of findViewById
    // walk"). binding is stable for the Activity's lifetime, so a
    // one-time lookup is always safe to reuse.
    private View cachedRecordingStrip;
    private com.callx.app.conversation.canvas.RecordingStripCanvasView cachedRecordingCanvas;

    /**
     * PERF: ll_voice_recording_strip is now a lazily-inflated ViewStub
     * (stub_voice_recording_strip) rather than always-inflated inline XML.
     * RecordingPreviewController independently resolves the same waveform
     * view (R.id.waveform_recording_preview, a child of this strip) off a
     * separate Firebase listener, so the two controllers can race on who
     * inflates first — this checks the stub's own inflated state
     * (getParent() == null once inflate() has run) before ever calling
     * inflate(), so whichever controller gets here first inflates it and
     * the other one just finds the already-inflated view. Calling
     * ViewStub#inflate() a second time throws, so this guard is required,
     * not just a micro-optimization.
     */
    private View ensureVoiceRecordingStrip(ActivityChatBinding binding) {
        View strip = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.ll_voice_recording_strip);
        if (strip == null && binding.stubVoiceRecordingStrip != null
                && binding.stubVoiceRecordingStrip.getParent() != null) {
            strip = binding.stubVoiceRecordingStrip.inflate();
        }
        return strip;
    }

    // ── PERF FIX: batch Firebase "status=read"/"status=delivered" writes ────
    // markRead(m) used to fire ONE setValue("read") network call PER message
    // the instant chat opened — with 5 unread messages that's invisible, but
    // with 80-100 unread messages (a chat you haven't opened in a while) that
    // was 80-100 separate Firebase round-trips fired back to back, which is
    // exactly what made "chat khulna slow" scale with message count. All of
    // these are now buffered into pendingReadFirebaseIds and flushed together
    // as ONE multi-path updateChildren() call.
    //
    // PERF FIX v25: the "delivered" half used to be a SEPARATE per-message
    // MessageStatusSync.upgradeStatus() call fired straight from ChatActivity's
    // onChildAdded — a real Firebase runTransaction() PLUS a synchronous
    // SharedPreferences read-modify-write (PendingAckQueue) on the main thread,
    // for every single incoming message. On a chat with a big unread backlog
    // that was N transactions + N disk writes racing the very first
    // RecyclerView layout/scroll frames. pendingDeliveredFirebaseIds folds that
    // into the SAME batched flush as the read receipts below — kept as a
    // separate (ungated) queue because "delivered" must still happen even when
    // the user has read receipts turned OFF (WhatsApp-style: grey delivered
    // tick always shows; blue read tick is the one privacy hides).
    // PERF ADV: 150ms -> 300ms. A fast burst of incoming messages (e.g.
    // reopening a chat with a big unread backlog, or the other side sending
    // several messages back-to-back) was often split across 2-3 flushes
    // instead of 1, because 150ms wasn't always enough to catch the whole
    // burst before the timer fired. 300ms is still imperceptible to the user
    // (ticks update well under the time it takes to notice) but comfortably
    // covers a realistic burst window, so more messages land in a single
    // updateChildren() call instead of triggering a second network round-trip.
    private static final long READ_FLUSH_DEBOUNCE_MS = 300;
    private final LinkedHashSet<String> pendingDeliveredFirebaseIds = new LinkedHashSet<>();
    private final LinkedHashSet<String> pendingReadFirebaseIds = new LinkedHashSet<>();
    private final android.os.Handler readFlushHandler = MAIN_H;
    private final Runnable readFlushRunnable = this::flushPendingReadStatus;

    // PERF FIX: these used to be raw ValueEventListener fields, each
    // attached directly to Firebase in its watch*() method below and torn
    // down in release(). Now every one of them is subscribed through
    // ChatPresenceRepo instead — see that class's doc for why (shared,
    // grace-period-debounced listener per path instead of one fresh
    // subscription per chat open). Each field below is the Runnable
    // ChatPresenceRepo hands back; calling it unsubscribes this
    // controller specifically without necessarily detaching the real
    // Firebase listener (that only happens once every subscriber for the
    // path has left AND the grace window has elapsed).
    private Runnable typingUnsub;
    private Runnable statusUnsub;
    private Runnable inChatUnsub;
    private Runnable viewingUnsub;
    private Runnable typingReplyUnsub;

    public ChatPresenceController(ChatActivityDelegate delegate) {
        this.delegate = delegate;
    }

    // ── Init ──────────────────────────────────────────────────────────────

    /**
     * FIX #7: Stagger the 7 Firebase listeners across 3 dispatch slots.
     *
     * Old: all 7 listeners attach in the same frame → 7 concurrent Firebase
     * subscriptions open on the network thread at once, competing with the
     * initial message fetch from startRealtimeListener().
     *
     * Fix: attach the 2 most critical listeners immediately (status + typing),
     * then 2 more at +80ms (after the first frame renders), then 3 more at
     * +160ms (fully deferred). Total wall-clock delay is 160ms — imperceptible
     * to the user but lets the message pager start first.
     */
    public void init() {
        // Batch 1 — immediately: the two listeners that visibly affect the toolbar
        // and typing strip on first open. User sees these on the very first frame.
        watchPartnerStatus();
        watchTyping();
        // v1242: markMessagesRead() is NOT called here any more. ChatActivity.onDbReady() already calls it (via
        // markMessagesReadOnOpen) right after the first pager attaches - with the DB guaranteed ready. This early
        // call ran too (before the DB on a cold open, so its Room update was silently skipped) and sent a SECOND
        // contacts/{me}/{partner}/unread = 0 write for every open with unread > 0.
        setupBannerTap();
        refreshPrivacyFlagsAsync();

        // v1070: batches 2/3 are no longer fixed +80/+160ms timers — they run right AFTER the first frame is
        // drawn (+ a short tail for batch 3), so listener attach/replay never competes with the first
        // measure/layout/draw of the chat. Fallback to the old timers if the root isn't attached yet.
        final android.os.Handler h = MAIN_H;
        final Runnable batch2 = () -> {
            if (released) return;
            // v1413: the reply-target glow listener is no longer attached on every open — it is driven by the
            // typing watcher (setReplyTargetWatchActive), because the glow only exists while the partner types.
            watchPartnerInChatScreen();
        };
        final Runnable batch3 = () -> {
            if (released) return;
            watchPartnerViewingMessage();
            watchPartnerRecording();
            watchMute();
        };
        runAfterFirstDraw(() -> { h.post(batch2); h.postDelayed(batch3, 100); }, () -> {
            h.postDelayed(batch2, 80);
            h.postDelayed(batch3, 160);
        });

        // v1068: pre-inflate the recording-strip ViewStub when the main thread is idle (~1.2s after open),
        // so the partner's FIRST recording doesn't pay a LinearLayout + 2 custom-view inflate on the spot.
        // (Before: watchPartnerRecording's initial "not recording" callback inflated it at +160ms, i.e. in the
        // middle of chat open, just to hide it again — hideVoiceRecordingStrip() no longer inflates.)
        h.postDelayed(() -> android.os.Looper.myQueue().addIdleHandler(() -> {
            prewarmRecordingStrip();
            return false;
        }), 1200);
    }

    private boolean partnerRecordingActive = false;

    private void runAfterFirstDraw(Runnable onDrawn, Runnable fallback) {
        ActivityChatBinding binding = delegate.getBinding();
        final View root = binding == null ? null : binding.getRoot();
        if (root == null || !root.getViewTreeObserver().isAlive()) { fallback.run(); return; }
        final boolean[] done = {false};
        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (root.getViewTreeObserver().isAlive()) root.getViewTreeObserver().removeOnPreDrawListener(this);
                if (!done[0]) { done[0] = true; onDrawn.run(); }
                return true;
            }
        });
        // Safety net: never leave presence unattached if no draw happens (e.g. immediately backgrounded).
        MAIN_H.postDelayed(() -> { if (!done[0]) { done[0] = true; fallback.run(); } }, 600);
    }

    private void prewarmRecordingStrip() {
        if (partnerRecordingActive || cachedRecordingStrip != null) return;
        ActivityChatBinding binding = delegate.getBinding();
        if (binding == null) return;
        View strip = ensureVoiceRecordingStrip(binding);
        if (strip == null) return;
        cachedRecordingStrip = strip;
        // v1070: also prime name + avatar now, so the partner's first recording needs no text measure / avatar decode / relayout.
        if (cachedRecordingCanvas == null) {
            cachedRecordingCanvas = binding.getRoot().findViewById(com.callx.app.chat.R.id.recording_strip_canvas);
        }
        if (cachedRecordingCanvas != null) {
            String name = delegate.getPartnerName();
            cachedRecordingCanvas.setName((name != null ? name : "") + " recording… \uD83C\uDF99\uFE0F");
            String photo = delegate.getPartnerPhoto();
            if (photo != null && !photo.isEmpty()) cachedRecordingCanvas.setAvatarUrl(photo);
        }
        if (!partnerRecordingActive && strip.getVisibility() == View.VISIBLE) strip.setVisibility(View.GONE);
    }

    // ── Tap banner → jump to whatever message the partner is currently
    // viewing ("scroll-to-their-position"). Falls back to a toast if we
    // don't have a specific message yet (they just have the screen open,
    // haven't settled on a bubble, or are on a chat with no messages). ──

    private void setupBannerTap() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null) return;
        binding.llWatchingBanner.setClickable(true);
        binding.llWatchingBanner.setFocusable(true);
        binding.llWatchingBanner.setOnClickListener(v -> jumpToPartnerPosition());
    }

    private void jumpToPartnerPosition() {
        if (lastPartnerViewingMessageId == null || lastPartnerViewingMessageId.isEmpty()) {
            String name = delegate.getPartnerName();
            delegate.showToast((name != null ? name : "Partner")
                    + " has the chat open but isn't on a specific message yet");
            return;
        }
        delegate.navigateToOriginal(lastPartnerViewingMessageId);
    }

    // ── Typing ────────────────────────────────────────────────────────────
    // Drives ll_typing_strip — a floating bottom-left pill (partner's avatar
    // + name + animated dots) over the message list. Fully independent of
    // tv_status now: online/last-seen always stays visible in the header,
    // typing never hides it and never shares a view with it.

    /** Last known "is the partner typing" state from Firebase, independent of
     *  whether the strip/animator is currently running — lets onResume()
     *  know whether to restart the dots loop without re-querying Firebase. */
    private boolean lastPartnerTypingState = false;
    /** True while this screen is paused/backgrounded — the dots loop is kept
     *  stopped during this window even if lastPartnerTypingState is true, so
     *  it never burns battery animating a view nobody can see. */
    private boolean screenPaused = false;

    /** Last value we actually wrote to Firebase for OUR typing/{chatId}/{uid}
     *  node. ChatActivity's TextWatcher calls setOurTypingStatus(true) on
     *  every keystroke (it has its own separate 2s "went quiet" timeout that
     *  calls setOurTypingStatus(false) — see onStopTypingTimeout()), so
     *  without this guard every single character typed would fire a Firebase
     *  write even though the value never actually changes from `true`. */
    private Boolean lastWrittenTypingValue = null;
    private long lastInboxDisconnectArmedAt = -120_000L;

    /** True when our typing flag was last written as true (lets callers skip per-keystroke calls). */
    public boolean isOurTypingActive() {
        return Boolean.TRUE.equals(lastWrittenTypingValue);
    }

    public void setOurTypingStatus(boolean typing) {
        if (lastWrittenTypingValue != null && lastWrittenTypingValue == typing) {
            // No-op write avoided — still re-publish the reply target below
            // in case the user switched which message they're replying to
            // without the typing state itself flipping.
            publishTypingReplyTarget();
            return;
        }
        lastWrittenTypingValue = typing;
        // v1070: ONE multi-path write (typing + typingInbox) instead of 2-3 separate network ops per flip.
        // v967: also publish to the partner's typing inbox, so their Chats tab needs ONE listener
        // (typingInbox/{partnerUid}) instead of one per visible row. The legacy node above stays
        // (chat screen + older app versions read it). onDisconnect clears a stuck "typing".
        final String partnerUid = delegate.getPartnerUid();
        final String myUid = delegate.getCurrentUid();
        final String chatId = delegate.getChatId();
        Map<String, Object> multi = new HashMap<>(4);
        multi.put("typing/" + chatId + "/" + myUid, typing);
        final boolean hasInbox = partnerUid != null && !partnerUid.isEmpty() && myUid != null;
        if (hasInbox) multi.put("typingInbox/" + partnerUid + "/" + myUid, typing ? (Object) Boolean.TRUE : null);
        FirebaseUtils.db().getReference().updateChildren(multi);
        if (hasInbox && typing) {
            // onDisconnect survives until the connection drops, so re-arm at most once a minute, not on every flip.
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastInboxDisconnectArmedAt > 60_000L) {
                lastInboxDisconnectArmedAt = now;
                FirebaseUtils.db().getReference("typingInbox").child(partnerUid).child(myUid)
                        .onDisconnect().removeValue();
            }
        }
        publishTypingReplyTarget();
    }

    public void clearOurTypingStatus() {
        // Reuse the strict transition guard: repeated lifecycle cleanup,
        // send, and empty-state callbacks must not write false again.
        setOurTypingStatus(false);
        clearTypingReplyTarget();
    }

    private void watchTyping() {
        String chatId = delegate.getChatId();
        DatabaseReference ref = FirebaseUtils.db().getReference("typing").child(chatId);
        // PERF FIX ("bar bar bing"): routed through ChatPresenceRepo instead
        // of a raw listener attached fresh on every chat open — see that
        // class's doc.
        typingUnsub = ChatPresenceRepo.get().observe("typing:" + chatId, ref, s -> {
            boolean typing = false;
            for (DataSnapshot child : s.getChildren()) {
                if (child.getKey() != null
                        && !child.getKey().equals(delegate.getCurrentUid())
                        && Boolean.TRUE.equals(child.getValue(Boolean.class))) {
                    typing = true;
                    break;
                }
            }
            lastPartnerTypingState = typing;
            if (typing) showTypingStrip(); else hideTypingStrip();
            setReplyTargetWatchActive(typing);   // v1413: listener only while the partner is typing
        });
    }

    /**
     * v1413 PERF: chatTypingReply/{chat}/{partner} is only ever non-null while the partner is typing with a reply
     * bar open, so listening to it on every chat open is a listener + initial read that is idle ~always. Attach it
     * when typing starts (the initial snapshot delivers the current target), drop it + clear the glow when it ends.
     * ChatPresenceRepo keeps the shared listener warm for its grace window, so typing flapping stays cheap.
     */
    private void setReplyTargetWatchActive(boolean active) {
        if (active) {
            if (typingReplyUnsub == null && !released) watchPartnerTypingReplyTarget();
            return;
        }
        if (typingReplyUnsub != null) { typingReplyUnsub.run(); typingReplyUnsub = null; }
        if (lastPartnerReplyTargetId != null) {
            lastPartnerReplyTargetId = null;
            if (delegate.getPagingAdapter() != null) {
                delegate.getPagingAdapter().setReplyTargetMessageIds(java.util.Collections.emptySet());
            }
        }
    }

    /** Call from the Activity's onPause(). Stops the dots loop (the strip
     *  itself stays visible/laid out — only the bouncing animation halts) so
     *  it isn't burning frames while the screen is invisible. We deliberately
     *  do NOT touch the underlying Firebase listener or lastPartnerTypingState
     *  here — that keeps tracking in the background exactly like the watching
     *  banner does, so the strip is correctly shown/hidden the instant we
     *  resume, just without an animation loop running while paused. */
    public void onScreenPaused() {
        screenPaused = true;
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llTypingStrip != null) binding.llTypingStrip.stopDots();
    }

    /** Call from the Activity's onResume(). Restarts the dots loop if the
     *  partner is (still) typing — covers the common case of "they were
     *  typing when I backgrounded the app and are still typing now". */
    public void onScreenResumed() {
        screenPaused = false;
        refreshPrivacyFlagsAsync(); // user may have toggled privacy while we were away
        if (lastPartnerTypingState) {
            ActivityChatBinding binding = delegate.getBinding();
            if (binding.llTypingStrip != null
                    && binding.llTypingStrip.getVisibility() == View.VISIBLE) {
                binding.llTypingStrip.startDots();
            }
        }
    }

    private void showTypingStrip() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llTypingStrip == null) return;

        binding.llTypingStrip.setName(
                (delegate.getPartnerName() != null ? delegate.getPartnerName() : "") + " typing");
        binding.llTypingStrip.setAvatarUrl(delegate.getPartnerPhoto());

        // Don't start the bounce loop while the screen is paused/backgrounded
        // — onScreenResumed() will start it once we're visible again.
        if (!screenPaused) binding.llTypingStrip.startDots();

        if (binding.llTypingStrip.getVisibility() == View.VISIBLE) {
            // Already showing — still make sure the watching banner reflects
            // current priority (e.g. it could have freshly appeared after
            // typing started).
            com.callx.app.chat.ui.BannerPriorityCoordinator.onTypingStripShown(
                    binding.llWatchingBanner, binding.llTypingStrip);
            return;
        }

        binding.llTypingStrip.setAlpha(1f);
        binding.llTypingStrip.setScaleX(1f);
        binding.llTypingStrip.setScaleY(1f);
        binding.llTypingStrip.setVisibility(View.VISIBLE);
        com.callx.app.chat.ui.BannerPriorityCoordinator.onTypingStripShown(
                binding.llWatchingBanner, binding.llTypingStrip);
    }

    private void hideTypingStrip() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llTypingStrip == null) return;
        if (binding.llTypingStrip.getVisibility() != View.VISIBLE) return;

        binding.llTypingStrip.stopDots();
        binding.llTypingStrip.setVisibility(View.GONE);
        binding.llTypingStrip.setAlpha(1f);
        binding.llTypingStrip.setScaleX(1f);
        binding.llTypingStrip.setScaleY(1f);
        com.callx.app.chat.ui.BannerPriorityCoordinator.onTypingStripHidden(
                binding.llWatchingBanner);
    }

    // ── Per-message "replying to this" glow ─────────────────────────────────
    // chatTypingReply/{chatId}/{uid} = messageId, written alongside the plain
    // typing/{chatId}/{uid} flag above. Only set while BOTH typing is active
    // AND a reply bar is open targeting a specific message — gives the exact
    // bubble being replied to a highlight, distinct from "they have the
    // chat open" (watching banner) or "this message is in view" (seen dot).

    private String lastWrittenReplyTargetId = null;
    private String lastPartnerReplyTargetId;

    /** Re-publishes (or clears) the reply-target highlight against whatever
     *  setOurTypingStatus last wrote for the plain typing flag. Public so
     *  ChatActivity#clearReply() can call this immediately when the reply
     *  bar is dismissed, instead of waiting for the next keystroke. */
    public void publishTypingReplyTarget() {
        String chatId = delegate.getChatId();
        String uid = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;

        String targetId = Boolean.TRUE.equals(lastWrittenTypingValue)
                ? delegate.getCurrentReplyTargetId()
                : null;

        // Same value as last write (including both-null) — skip the round trip.
        if (targetId == null ? lastWrittenReplyTargetId == null : targetId.equals(lastWrittenReplyTargetId)) {
            return;
        }
        lastWrittenReplyTargetId = targetId;

        DatabaseReference ref = FirebaseUtils.getChatTypingReplyRef(chatId).child(uid);
        if (targetId == null) {
            ref.removeValue();
            ref.onDisconnect().cancel();
        } else {
            ref.setValue(targetId);
            ref.onDisconnect().removeValue();
        }
    }

    private void clearTypingReplyTarget() {
        if (lastWrittenReplyTargetId == null) return; // nothing to clear
        lastWrittenReplyTargetId = null;
        String chatId = delegate.getChatId();
        String uid = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;
        DatabaseReference ref = FirebaseUtils.getChatTypingReplyRef(chatId).child(uid);
        ref.removeValue();
        ref.onDisconnect().cancel();
    }

    private void watchPartnerTypingReplyTarget() {
        String chatId = delegate.getChatId();
        String partnerUid = delegate.getPartnerUid();
        if (chatId == null || partnerUid == null || partnerUid.isEmpty()) return;

        DatabaseReference ref = FirebaseUtils.getChatTypingReplyRef(chatId).child(partnerUid);
        typingReplyUnsub = ChatPresenceRepo.get().observe(
                "typingReply:" + chatId + ":" + partnerUid, ref, s -> {
            lastPartnerReplyTargetId = s.getValue(String.class);
            java.util.Set<String> ids = lastPartnerReplyTargetId == null
                    ? java.util.Collections.emptySet()
                    : java.util.Collections.singleton(lastPartnerReplyTargetId);
            if (delegate.getPagingAdapter() != null) {
                delegate.getPagingAdapter().setReplyTargetMessageIds(ids);
            }
        });
    }

    // ── Online / last-seen status ─────────────────────────────────────────

    private void watchPartnerStatus() {
        String partnerUid = delegate.getPartnerUid();
        if (partnerUid == null || partnerUid.isEmpty()) return;

        // PERF FIX ("bar bar bing"): routed through ChatPresenceRepo — the
        // most-reopened chat's online/last-seen listener is shared and kept
        // warm for GRACE_MS instead of re-subscribing (and re-fetching the
        // whole users/{uid} node) on every single chat open. See its doc.
        statusUnsub = com.callx.app.utils.PartnerPresence.observe(partnerUid, (online, lastSeen, partnerGhost, partnerIncognito, lastSeenVis) -> {
            ActivityChatBinding binding = delegate.getBinding();
            if (binding.chatHeaderText == null) return;

            if (Boolean.TRUE.equals(partnerGhost)) {
                setHeaderStatusText(binding, "", false);
                setHeaderOnlineDotVisible(binding, false);
                return;
            }

            boolean hideLastSeen = SecurityManager.VIS_NOBODY.equals(lastSeenVis);

            boolean showAsOnline = Boolean.TRUE.equals(online) && !Boolean.TRUE.equals(partnerIncognito);

            String statusText;
            if (Boolean.TRUE.equals(online)) {
                statusText = Boolean.TRUE.equals(partnerIncognito) ? "" : "online";
            } else if (!hideLastSeen && lastSeen != null && lastSeen > 0) {
                statusText = formatLastSeenRelative(lastSeen);
            } else {
                statusText = "";
            }

            setHeaderStatusText(binding, statusText, statusText.length() > 0);
            // FIX (missing symbol): showAsOnline was computed but never
            // applied anywhere — wire it to the header avatar's dot, same
            // as the ghost-mode branch above already tried to.
            setHeaderOnlineDotVisible(binding, showAsOnline);
        });
    }

    // PERF FIX (header re-bind on every unrelated snapshot): watchPartnerStatus()'s
    // callback replays on ANY change to users/{partnerUid} — not just
    // online/lastSeen. A partner updating their photo, bio, or any other
    // profile field re-fires this with the exact same statusText, and
    // tvStatus.setText()/setVisibility() used to run unconditionally every
    // time, forcing a needless relayout+redraw of the header text. Same
    // "unchanged -> skip" guard as updateHeaderStoryRing() in ChatActivity.
    private String  lastHeaderStatusText    = null;
    private Boolean lastHeaderStatusVisible = null;

    private void setHeaderStatusText(ActivityChatBinding binding, String statusText, boolean visible) {
        boolean unchanged = statusText.equals(lastHeaderStatusText)
                && Boolean.valueOf(visible).equals(lastHeaderStatusVisible);
        if (unchanged) return;
        lastHeaderStatusText    = statusText;
        lastHeaderStatusVisible = visible;
        // v1062: canvas header — empty text == status line hidden; setStatus() only invalidates (fixed height,
        // no layout pass), so presence changes never re-measure the header any more.
        binding.chatHeaderText.setStatus(visible ? statusText : "");
    }

    /** The header's online dot (view_header_online_dot in activity_chat.xml)
     *  has been retired — tvStatus already shows "online" text right below
     *  the name, so the dot was a redundant second signal for the same
     *  state. View is removed from the layout; this is now a no-op kept so
     *  call sites above don't need to change. */
    private void setHeaderOnlineDotVisible(ActivityChatBinding binding, boolean visible) {
    }

    // ── PERF (WhatsApp-level formatter caching) ─────────────────────────────
    // formatLastSeenRelative() used to build 3 fresh SimpleDateFormat
    // instances (pattern parse + locale resolution) EVERY call — and this
    // isn't a "once per chat open" call site: ChatPresenceRepo replays this
    // callback for every change to the shared users/{partnerUid} node, so
    // an unrelated field flipping (e.g. the partner going online/offline)
    // re-invokes this with the exact same, unchanged lastSeen timestamp,
    // over and over, for as long as the chat stays open. Static final
    // formatters (built once ever, not per ChatPresenceController instance)
    // plus a minute-bucketed result cache — same exact pattern as
    // MessagePagingAdapter#formatTime() — turns a repeat call with the same
    // lastSeen value into a single LongSparseArray lookup: no formatter
    // work, no Date allocation.
    private static final SimpleDateFormat TIME_FMT     = new SimpleDateFormat("h:mm a", Locale.getDefault());
    private static final SimpleDateFormat DAY_TIME_FMT = new SimpleDateFormat("EEE, h:mm a", Locale.getDefault());
    private static final SimpleDateFormat DATE_FMT     = new SimpleDateFormat("dd MMM", Locale.getDefault());
    private static final Date REUSE_DATE = new Date();
    // Composite key packs which of the 3 patterns above was used together
    // with the minute-bucketed timestamp, so cache entries from the 3
    // different date-format branches below can never collide with each other.
    private static final android.util.LongSparseArray<String> lastSeenCache =
            new android.util.LongSparseArray<>(32);

    private String formatLastSeenRelative(long ts) {
        long diff = System.currentTimeMillis() - ts;
        if (diff < 0) diff = 0;
        if (diff < 60_000L) {
            return "last seen just now";
        } else if (diff < 3_600_000L) {
            long mins = diff / 60_000L;
            return "last seen " + mins + " min" + (mins == 1 ? "" : "s") + " ago";
        } else if (diff < 86_400_000L) {
            return "last seen at " + cachedFormat(1, ts, TIME_FMT);
        } else if (diff < 7 * 86_400_000L) {
            return "last seen " + cachedFormat(2, ts, DAY_TIME_FMT);
        } else {
            return "last seen " + cachedFormat(3, ts, DATE_FMT);
        }
    }

    /**
     * Main-thread only — REUSE_DATE and the SimpleDateFormat fields above
     * are shared mutable state, which is fine here for the same reason
     * every other Firebase snapshot callback in this class already runs
     * unsynchronized: ChatPresenceRepo (like the Firebase SDK itself)
     * always delivers these callbacks on the main thread.
     */
    private static String cachedFormat(int branch, long ts, SimpleDateFormat fmt) {
        long minuteBucket = ts / 60_000L;
        long key = (((long) branch) << 48) | (minuteBucket & 0xFFFFFFFFFFFFL);
        String cached = lastSeenCache.get(key);
        if (cached != null) return cached;
        REUSE_DATE.setTime(ts);
        String s = fmt.format(REUSE_DATE);
        if (lastSeenCache.size() >= 256) lastSeenCache.clear();
        lastSeenCache.put(key, s);
        return s;
    }

    // ── In-chat-screen presence ("watching banner") ───────────────────────
    // Tracks whether the partner currently has THIS chat screen open & in
    // foreground. Purely additive — never touches tv_status or the
    // separate ll_typing_strip.

    private final android.os.Handler presenceDebounceHandler =
            MAIN_H;
    private Runnable pendingOffWrite;
    /** Last effective chat-presence value written to Firebase. */
    private volatile Boolean lastWrittenInChatPresence = null;
    /** Quick away-and-back navigation (e.g. rotation, brief app-switch) within
     *  this window won't flicker the "watching" banner for the partner. */
    private static final long PRESENCE_OFF_DEBOUNCE_MS = 1500;

    /** How long after the partner leaves the chat we keep showing a soft
     *  "active Xm ago" strip before fading the banner out completely. */
    private static final long JUST_LEFT_GRACE_MS = 90_000;
    private long lastSeenActiveAt = 0L;
    private final android.os.Handler justLeftTickHandler =
            MAIN_H;
    private Runnable justLeftTickRunnable;

    /** Called by the Activity on resume/pause to publish our own in-chat presence. */
    public void setOurInChatScreen(boolean active) {
        // Cancel any pending "going offline" write — we either just came back
        // (active=true) or we're scheduling a fresh one below (active=false).
        if (pendingOffWrite != null) {
            presenceDebounceHandler.removeCallbacks(pendingOffWrite);
            pendingOffWrite = null;
        }

        if (active) {
            // Becoming active: publish immediately so the banner shows promptly.
            // v835g: measured 114-235ms ON MAIN in onResume (SecurityManager encrypted
            // prefs read + Firebase setValue/onDisconnect). Nothing visual depends on it.
            com.callx.app.utils.AppBgExecutor.execute(() -> writePresence(true));
        } else {
            // Becoming inactive: debounce. If the user comes right back
            // (e.g. screen rotation, quick app-switcher peek) before this
            // fires, it gets cancelled above and the partner never sees a flicker.
            pendingOffWrite = () -> {
                writePresence(false);
                pendingOffWrite = null;
            };
            presenceDebounceHandler.postDelayed(pendingOffWrite, PRESENCE_OFF_DEBOUNCE_MS);
        }
    }

    private void writePresence(boolean active) {
        String chatId = delegate.getChatId();
        String uid = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;

        // Respect the "Chat Activity Status" privacy toggle — if the user has
        // turned this off, we never publish true (always clear instead).
        if (active && delegate.getActivity() != null) {
            if (!watchingPresenceEnabled()) active = false;
        }

        if (lastWrittenInChatPresence != null
                && lastWrittenInChatPresence == active) {
            return;
        }
        lastWrittenInChatPresence = active;

        DatabaseReference ref = FirebaseUtils.getChatPresenceRef(chatId).child(uid);
        ref.setValue(active);
        if (active) {
            // Safety net: if the app/connection dies without onPause firing
            // (process killed, network drop), Firebase clears this for us.
            ref.onDisconnect().setValue(false);
        } else {
            ref.onDisconnect().cancel();
        }
    }

    private void watchPartnerInChatScreen() {
        String chatId = delegate.getChatId();
        String partnerUid = delegate.getPartnerUid();
        if (chatId == null || partnerUid == null || partnerUid.isEmpty()) return;

        DatabaseReference ref = FirebaseUtils.getChatPresenceRef(chatId).child(partnerUid);
        inChatUnsub = ChatPresenceRepo.get().observe(
                "inchat:" + chatId + ":" + partnerUid, ref, s -> {
            boolean inChat = Boolean.TRUE.equals(s.getValue(Boolean.class));
            if (inChat) {
                lastSeenActiveAt = System.currentTimeMillis();
                showWatchingBanner();
            } else {
                beginJustLeftWindow();
            }
        });
    }

    // ── Per-message viewing ("seen-this-bubble" dot) ────────────────────────
    // Separate, finer-grained sibling of the chatPresence screen-open node:
    // chatViewing/{chatId}/{uid} = messageId of whatever message is currently
    // scrolled into view. Lets a single bubble show a tiny live dot exactly
    // while the partner is looking at THAT message, not just "screen open".

    private final android.os.Handler viewingDebounceHandler =
            MAIN_H;
    private Runnable pendingViewingWrite;
    private static final long VIEWING_DEBOUNCE_MS = 400;
    private String lastPublishedViewingId;
    /** Partner's most recently published "currently viewing" messageId —
     *  what the watching-banner tap jumps to. Null until they settle on
     *  a bubble (or once they scroll away / leave, depending on the last
     *  event received). */
    private String lastPartnerViewingMessageId;

    /** Call from the Activity's RecyclerView scroll-idle callback with the
     *  messageId of the topmost (or otherwise "focused") visible message. */
    public void publishViewingMessage(String messageId) {
        if (pendingViewingWrite != null) {
            viewingDebounceHandler.removeCallbacks(pendingViewingWrite);
            pendingViewingWrite = null;
        }
        if (messageId != null && messageId.equals(lastPublishedViewingId)) return;
        pendingViewingWrite = () -> {
            writeViewingMessage(messageId);
            pendingViewingWrite = null;
        };
        viewingDebounceHandler.postDelayed(pendingViewingWrite, VIEWING_DEBOUNCE_MS);
    }

    private void writeViewingMessage(String messageId) {
        String chatId = delegate.getChatId();
        String uid = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;

        if (messageId != null && delegate.getActivity() != null) {
            if (!watchingPresenceEnabled()) messageId = null;
        }

        // Nothing published -> nothing to clear: skips removeValue + onDisconnect().cancel() (2 network ops) on every pause.
        if (messageId == null && lastPublishedViewingId == null) return;
        DatabaseReference ref = FirebaseUtils.getChatViewingRef(chatId).child(uid);
        lastPublishedViewingId = messageId;
        if (messageId == null) {
            ref.removeValue();
            ref.onDisconnect().cancel();
        } else {
            ref.setValue(messageId);
            ref.onDisconnect().removeValue();
        }
    }

    /** Stops publishing which message we're looking at (chat left/paused). */
    public void clearViewingMessage() {
        if (pendingViewingWrite != null) {
            viewingDebounceHandler.removeCallbacks(pendingViewingWrite);
            pendingViewingWrite = null;
        }
        writeViewingMessage(null);
    }

    private void watchPartnerViewingMessage() {
        String chatId = delegate.getChatId();
        String partnerUid = delegate.getPartnerUid();
        if (chatId == null || partnerUid == null || partnerUid.isEmpty()) return;

        DatabaseReference ref = FirebaseUtils.getChatViewingRef(chatId).child(partnerUid);
        viewingUnsub = ChatPresenceRepo.get().observe(
                "viewing:" + chatId + ":" + partnerUid, ref, s -> {
            String messageId = s.getValue(String.class);
            lastPartnerViewingMessageId = messageId;
            java.util.Set<String> ids = messageId == null
                    ? java.util.Collections.emptySet()
                    : java.util.Collections.singleton(messageId);
            if (delegate.getPagingAdapter() != null) {
                delegate.getPagingAdapter().setViewingMessageIds(ids);
            }
        });
    }

    private String watchingLabel;

    private void showWatchingBanner() {
        // Coming back (or first time showing) cancels any pending "just left" fade.
        cancelJustLeftWindow();

        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null) return;

        String label = watchingLabel;
        if (label == null) {
            String name = delegate.getPartnerName();
            label = (name != null ? name : "") + " aapko dekh rha hai";
            if (name != null && !name.isEmpty()) watchingLabel = label;   // cache only once the real name is known
        }
        binding.llWatchingBanner.setName(label);

        // FIX (avatar optimization — reuse core pipeline): was a flat,
        // hardcoded-720px Glide load with no tier/L2/L3 reuse — same
        // partner as the chat list row / header / recording strip, now
        // routed through ChatAvatarBinder.bindBitmap() (via the canvas
        // view's own setAvatarUrl()) so this shares those cache entries
        // instead of decoding its own 720px copy.
        String photo = delegate.getPartnerPhoto();
        binding.llWatchingBanner.setAvatarUrl(photo);

        boolean alreadyShowing = binding.llWatchingBanner.getVisibility() == View.VISIBLE;
        if (!alreadyShowing) {
            // Fresh pop-in: alpha/scale belong to the entrance animation below,
            // not the priority system — full prominence by default, then
            // immediately deferred to applyCurrentPriority() if typing is
            // already active (avoids a one-frame flash at full opacity).
            binding.llWatchingBanner.setAlpha(1f);
            binding.llWatchingBanner.setScaleX(1f);
            binding.llWatchingBanner.setScaleY(1f);
        }

        if (alreadyShowing) {
            // Quick return during the "just left" fade: it was dimmed to 0.6 -> restore (name already reset above),
            // then let the priority coordinator re-apply typing precedence. Otherwise leave alpha/scale alone.
            if (binding.llWatchingBanner.getAlpha() < 1f) {
                binding.llWatchingBanner.setAlpha(1f);
                com.callx.app.chat.ui.BannerPriorityCoordinator.applyCurrentPriority(
                        binding.llWatchingBanner, binding.llTypingStrip);
            }
            return;
        }

        binding.llWatchingBanner.setVisibility(View.VISIBLE);

        // New arrival — immediately yield to typing if it's already showing,
        // instead of waiting for the next typing Firebase tick.
        com.callx.app.chat.ui.BannerPriorityCoordinator.applyCurrentPriority(
                binding.llWatchingBanner, binding.llTypingStrip);
    }

    /**
     * Partner just navigated away. Instead of snapping the banner away
     * instantly, swap its text to a soft "active Xm ago" strip (same avatar,
     * dimmed) for a short grace window, ticking every 20s, then fade out for
     * real. A quick return (caught by showWatchingBanner's cancel above)
     * cancels this with no flicker at all.
     */
    private void beginJustLeftWindow() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null) return;
        if (binding.llWatchingBanner.getVisibility() != View.VISIBLE) return; // wasn't shown anyway

        cancelJustLeftWindow();
        String name = delegate.getPartnerName();
        final String label = name != null ? name : "";
        final long leftAt = lastSeenActiveAt > 0 ? lastSeenActiveAt : System.currentTimeMillis();

        binding.llWatchingBanner.setAlpha(0.6f);

        justLeftTickRunnable = new Runnable() {
            @Override public void run() {
                long elapsed = System.currentTimeMillis() - leftAt;
                if (elapsed >= JUST_LEFT_GRACE_MS) {
                    hideWatchingBanner();
                    return;
                }
                ActivityChatBinding b = delegate.getBinding();
                if (b.llWatchingBanner == null || b.llWatchingBanner.getVisibility() != View.VISIBLE) return;
                long mins = elapsed / 60_000L;
                String agoText = mins < 1 ? "abhi tak active tha" : ("active " + mins + "m pehle");
                b.llWatchingBanner.setName(label.isEmpty() ? agoText : (label + " " + agoText));
                justLeftTickHandler.postDelayed(this, 20_000);
            }
        };
        justLeftTickHandler.post(justLeftTickRunnable);
    }

    private void cancelJustLeftWindow() {
        if (justLeftTickRunnable != null) {
            justLeftTickHandler.removeCallbacks(justLeftTickRunnable);
            justLeftTickRunnable = null;
        }
    }

    private void hideWatchingBanner() {
        cancelJustLeftWindow();
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null) return;
        if (binding.llWatchingBanner.getVisibility() != View.VISIBLE) return;

        binding.llWatchingBanner.setVisibility(View.GONE);
        binding.llWatchingBanner.setAlpha(1f);
    }

    // ── Voice Recording Indicator ─────────────────────────────────────────
    // Mirrors the typing indicator concept but for voice notes: shows an
    // animated waveform pill + mic icon + partner name when the partner is
    // actively holding the mic button and recording a voice message.
    //
    // Firebase path: chatRecording/{chatId}/{uid} = true while recording,
    // removed immediately on release/cancel/send or disconnect.
    //
    // OUTGOING: ChatActivity calls publishOurRecordingState(true) when the
    //   user presses-and-holds the mic button, and false on release/cancel/send.
    // INCOMING: watchPartnerRecording() listens and drives ll_voice_recording_strip.

    private Runnable recordingUnsub;
    private Runnable muteUnsub;

    // NOTE: the old fake 5-bar staggered-scale waveform (WAVE_BAR_IDS /
    // WAVE_PEAK_SCALES, animator already disabled for perf) has been
    // replaced by a REAL amplitude-driven waveform — see
    // RecordingPreviewController + R.id.waveform_recording_preview.
    private final android.os.Handler waveHandler = MAIN_H;
    private Runnable waveRunnable;
    private boolean waveAnimRunning = false;

    /** Called by ChatActivity when the user presses (recording=true) or
     *  releases/cancels/sends (recording=false) their own voice note mic. */
    public void publishOurRecordingState(boolean recording) {
        String chatId = delegate.getChatId();
        String uid = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;
        DatabaseReference ref = FirebaseUtils.getChatRecordingRef(chatId).child(uid);
        if (recording) {
            ref.setValue(true);
            ref.onDisconnect().removeValue(); // safety net: process killed mid-recording
        } else {
            ref.removeValue();
            ref.onDisconnect().cancel();
        }
        // Separate write for the partner's Chats list: if its rule is not deployed yet,
        // the chat-screen indicator above still works.
        String partnerUid = delegate.getPartnerUid();
        if (partnerUid == null || partnerUid.isEmpty()) return;
        DatabaseReference inbox = FirebaseUtils.db().getReference("recordingInbox").child(partnerUid).child(uid);
        if (recording) {
            inbox.setValue(true);
            inbox.onDisconnect().removeValue();
        } else {
            inbox.removeValue();
            inbox.onDisconnect().cancel();
        }
    }

    private void watchPartnerRecording() {
        String chatId = delegate.getChatId();
        String partnerUid = delegate.getPartnerUid();
        if (chatId == null || partnerUid == null || partnerUid.isEmpty()) return;

        DatabaseReference ref = FirebaseUtils.getChatRecordingRef(chatId).child(partnerUid);
        recordingUnsub = ChatPresenceRepo.get().observe(
                "recording:" + chatId + ":" + partnerUid, ref, s -> {
            boolean recording = Boolean.TRUE.equals(s.getValue(Boolean.class));
            partnerRecordingActive = recording;
            final PartnerRecordingListener l = partnerRecordingListener;
            if (l != null) l.onChanged(recording);   // v1388: RecordingPreviewController rides this one observer
            if (recording) showVoiceRecordingStrip(); else hideVoiceRecordingStrip();
        });
    }

    /** minSdk 23: own interface instead of java.util.function.Consumer (API 24). */
    public interface PartnerRecordingListener { void onChanged(boolean recording); }
    private PartnerRecordingListener partnerRecordingListener;

    /** v1388: lets RecordingPreviewController reuse this controller's chatRecording observer instead of attaching a
     *  second Firebase listener to the same node. Delivers the current state immediately. */
    public void setPartnerRecordingListener(PartnerRecordingListener l) {
        partnerRecordingListener = l;
        if (l != null && partnerRecordingActive) l.onChanged(true);
    }

    private void showVoiceRecordingStrip() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding == null) return;
        if (cachedRecordingStrip == null) {
            cachedRecordingStrip = ensureVoiceRecordingStrip(binding);
        }
        android.view.View strip = cachedRecordingStrip;
        if (strip == null) return;

        // Populate avatar + name — RecordingStripCanvasView (avatar+mic+name
        // combined into one Canvas draw, see that class) replaces the old
        // separate TextView/CircleImageView lookups.
        if (cachedRecordingCanvas == null) {
            cachedRecordingCanvas = binding.getRoot().findViewById(
                    com.callx.app.chat.R.id.recording_strip_canvas);
        }
        if (cachedRecordingCanvas != null) {
            String name = delegate.getPartnerName();
            cachedRecordingCanvas.setName((name != null ? name : "") + " recording… \uD83C\uDF99\uFE0F");
            String photo = delegate.getPartnerPhoto();
            if (photo != null && !photo.isEmpty()) {
                cachedRecordingCanvas.setAvatarUrl(photo);
            }
        }

        if (strip.getVisibility() == android.view.View.VISIBLE) {
            return; // already showing — don't re-animate
        }

        strip.setAlpha(1f);
        strip.setScaleX(1f);
        strip.setScaleY(1f);
        strip.setVisibility(android.view.View.VISIBLE);
    }

    private void hideVoiceRecordingStrip() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding == null) return;
        if (cachedRecordingStrip == null) {
            // v1068: hide must NEVER inflate the stub (nothing to hide if it was never shown).
            cachedRecordingStrip = binding.getRoot().findViewById(
                    com.callx.app.chat.R.id.ll_voice_recording_strip);
        }
        android.view.View strip = cachedRecordingStrip;
        if (strip == null || strip.getVisibility() != android.view.View.VISIBLE) return;

        stopWaveformAnimation();
        strip.setVisibility(android.view.View.GONE);
        strip.setAlpha(1f);
        strip.setScaleX(1f);
        strip.setScaleY(1f);
    }

    private void startWaveformAnimation(android.view.View root) {
        // Animation removed for performance
    }

    private void stopWaveformAnimation() {
        waveAnimRunning = false;
        if (waveRunnable != null) {
            waveHandler.removeCallbacks(waveRunnable);
            waveRunnable = null;
        }
    }

    private void startMicPulse(android.view.View root) {
        // Animation removed for performance
    }

    // ── Mute ─────────────────────────────────────────────────────────────

    private void watchMute() {
        String currentUid = delegate.getCurrentUid();
        String partnerUid = delegate.getPartnerUid();
        if (currentUid == null || currentUid.isEmpty() || partnerUid == null || partnerUid.isEmpty()) return;

        // BUG FIX + PERF FIX: this listener used to be attached anonymously
        // and never stored anywhere, so it was NEVER removed in release() —
        // every chat open leaked one more live "muted" listener forever
        // (each still holding this controller's `delegate`, i.e. the old
        // destroyed Activity, alive for the rest of the process's life).
        // Routed through ChatPresenceRepo fixes both problems at once: it's
        // now properly unsubscribed in release()/teardown, and reopening
        // the same chat within the grace window reuses the same listener
        // instead of piling up another one.
        DatabaseReference ref = FirebaseUtils.db().getReference("muted").child(currentUid).child(partnerUid);
        muteUnsub = ChatPresenceRepo.get().observe("muted:" + currentUid + ":" + partnerUid, ref, s -> {
            delegate.setMuted(Boolean.TRUE.equals(s.getValue(Boolean.class)));
            delegate.invalidateMenu();
        });
    }

    public void toggleMute() {
        FirebaseUtils.db().getReference("muted")
                .child(delegate.getCurrentUid()).child(delegate.getPartnerUid())
                .setValue(!delegate.isMuted());
    }

    // ── Mark read ─────────────────────────────────────────────────────────

    public void markMessagesRead() {
        // v1146: opened from a chat-list row whose live unread counter was already 0 -> nothing to reset: no Room
        // update and no Firebase write (rules evaluation + round trip) per open. Notification / deep-link opens
        // carry no hint (-1) and still reset exactly like before.
        try {
            android.app.Activity a = delegate.getActivity();
            if (a != null && a.getIntent() != null
                    && a.getIntent().getLongExtra("unreadHint", -1L) == 0L) return;
        } catch (Throwable ignored) { /* fall through to the normal reset */ }
        delegate.getIoExecutor().execute(() -> {
            if (delegate.getDb() != null && delegate.getChatId() != null) {
                delegate.getDb().chatDao().updateUnread(delegate.getChatId(), 0);
            }
        });
        if (delegate.isOnline()) {
            FirebaseUtils.getContactsRef(delegate.getCurrentUid())
                    .child(delegate.getPartnerUid()).child("unread").setValue(0);
            FirebaseUtils.markChatRead(delegate.getChatId(), delegate.getCurrentUid());
        } else {
            delegate.getIoExecutor().execute(() -> {
                if (delegate.getDb() != null && delegate.getChatId() != null) {
                    delegate.getDb().chatDao().queueMarkRead(delegate.getChatId());
                }
            });
        }
    }

    private boolean unreadDirty;

    /** v1458: messages that arrived while the chat was open also bumped my counter — clear it on leaving. */
    public void resetUnreadOnLeave() {
        if (!unreadDirty) return;
        unreadDirty = false;
        final String me = delegate.getCurrentUid(), partner = delegate.getPartnerUid(), chatId = delegate.getChatId();
        if (me == null || partner == null || chatId == null) return;
        delegate.getIoExecutor().execute(() -> {
            if (delegate.getDb() != null) delegate.getDb().chatDao().updateUnread(chatId, 0);
        });
        // Offline: the Firebase SDK queues both writes and sends them on reconnect.
        FirebaseUtils.getContactsRef(me).child(partner).child("unread").setValue(0);
        FirebaseUtils.markChatRead(chatId, me);
    }

    public void markRead(Message m) {
        if (m == null || m.id == null) return;
        if (delegate.getCurrentUid().equals(m.senderId)) return; // own message, nothing to ack
        if ("read".equals(m.status)) return; // already fully read, nothing left to do
        unreadDirty = true; // v1458: the sender's +1 for this message is cleared on pause

        // Delivered ack is ALWAYS queued the FIRST time — regardless of the
        // read-receipts privacy toggle — matching WhatsApp-style behavior
        // where the grey "delivered" double-tick is independent of the blue
        // "read" tick. Guarded on m.status so a LATER markRead() call for the
        // same message (e.g. the Firebase listener re-attaching when the chat
        // is reopened, which re-fires onChildAdded for messages still inside
        // the query window) doesn't re-stamp deliveredAt with a fresh
        // timestamp — that was overwriting the true original delivered time
        // with whatever time "read" happened to fire at, so Message Info
        // showed identical Delivered/Seen times even though delivery had
        // actually happened much earlier.
        if (!"delivered".equals(m.status)) {
            pendingDeliveredFirebaseIds.add(m.id);
            scheduleReadFlush();
        }

        if (!readReceiptsEnabled()) return;

        // PERF FIX: don't fire a Firebase write per message — buffer the
        // id and flush ALL pending ids in one updateChildren() call after
        // a short debounce. See pendingReadFirebaseIds above.
        pendingReadFirebaseIds.add(m.id);
        scheduleReadFlush();
        // PERF FIX: was a per-message ioExecutor.execute(updateStatus(...))
        // here, i.e. one Room write (→ one PagingSource invalidation) per
        // historical unread message on chat open. Now buffered and applied
        // together with the rest of the initial sync in one transaction.
        delegate.queueMarkRead(m.id);
    }

    private void scheduleReadFlush() {
        readFlushHandler.removeCallbacks(readFlushRunnable);
        readFlushHandler.postDelayed(readFlushRunnable, READ_FLUSH_DEBOUNCE_MS);
    }

    private void flushPendingReadStatus() {
        if (pendingDeliveredFirebaseIds.isEmpty() && pendingReadFirebaseIds.isEmpty()) return;
        DatabaseReference messagesRef = delegate.getMessagesRef();
        if (messagesRef == null) {
            pendingDeliveredFirebaseIds.clear();
            pendingReadFirebaseIds.clear();
            return;
        }

        // v22: snapshot before clearing below — needed after the network
        // call resolves, to decide whether this flush touched the message
        // that's currently shown as the "last message" in the SENDER's chat
        // list (see updateSenderChatListTicks()).
        final java.util.Set<String> deliveredSnapshot = new LinkedHashSet<>(pendingDeliveredFirebaseIds);
        final java.util.Set<String> readSnapshot = new LinkedHashSet<>(pendingReadFirebaseIds);

        Map<String, Object> updates = new HashMap<>();

        // Delivered stamp — only ever queued the first time a message leaves
        // "sent" (see markRead()'s !"delivered".equals(m.status) guard), so
        // this is written at most once per message and never clobbers the
        // true original deliveredAt on a later, separate read flush.
        for (String id : pendingDeliveredFirebaseIds) {
            updates.put(id + "/status", "delivered");
            updates.put(id + "/deliveredAt", com.google.firebase.database.ServerValue.TIMESTAMP);
        }

        // Read stamp — the final state. Only touches "status" + "readAt";
        // deliveredAt (already set above, either in this same flush or an
        // earlier one) is left untouched so it keeps recording the real
        // delivery moment instead of getting overwritten with the read time.
        for (String id : pendingReadFirebaseIds) {
            updates.put(id + "/status", "read");
            // TICK ADVANCE #5: readAt timestamp, same field MessageStatusSync
            // stamps on the single-message transaction path — lets a future
            // "message info" screen show exactly when each message was read.
            updates.put(id + "/readAt", com.google.firebase.database.ServerValue.TIMESTAMP);
        }

        pendingDeliveredFirebaseIds.clear();
        pendingReadFirebaseIds.clear();
        // ONE network round-trip for the whole batch instead of one per message.
        messagesRef.updateChildren(updates)
                .addOnSuccessListener(unused -> {
                    for (String id : updates.keySet()) {
                        if (!id.endsWith("/status")) continue;
                        String msgId = id.substring(0, id.indexOf("/status"));
                        com.callx.app.utils.FirebaseUtils.getDeliveryPendingRef()
                                .child(msgId).removeValue();
                    }
                    // v22: bump the ticks the SENDER sees on their own chat
                    // list, if the message we just acked is still their
                    // chat's last message.
                    updateSenderChatListTicks(deliveredSnapshot, readSnapshot);
                });
    }

    // v22: chat-list read receipts (ticks). We (the receiver) just marked
    // some of the partner's messages delivered/read — reflect that on the
    // ORIGINAL SENDER's own contacts-list row so their chat list shows
    // ✓ → ✓✓ (grey) → ✓✓ (blue) without needing to reopen the chat.
    // Guarded by lastMessageId so an older message being acked late doesn't
    // clobber the tick state of a NEWER last message sent meanwhile.
    private void updateSenderChatListTicks(java.util.Set<String> deliveredIds, java.util.Set<String> readIds) {
        String senderUid = delegate.getPartnerUid(); // whose messages we just acked
        String myUid = delegate.getCurrentUid();
        if (senderUid == null || myUid == null) return;
        DatabaseReference row = FirebaseUtils.getContactsRef(senderUid).child(myUid);
        // My own row carries the same id (rows are written together); the sender's is not readable to me.
        FirebaseUtils.getContactsRef(myUid).child(senderUid).child("lastMessageId").addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                String lastId = snap.getValue(String.class);
                if (lastId == null) return;
                if (readIds.contains(lastId)) {
                    row.child("lastMessageStatus").setValue("read");
                } else if (deliveredIds.contains(lastId)) {
                    row.child("lastMessageStatus").setValue("delivered");
                }
            }
            @Override public void onCancelled(@NonNull DatabaseError error) {}
        });
    }

    // ── Cleanup ───────────────────────────────────────────────────────────

    public void release() {
        released = true;
        readFlushHandler.removeCallbacks(readFlushRunnable);
        flushPendingReadStatus();
        // PERF FIX ("bar bar bing"): these no longer detach the real
        // Firebase listener synchronously — each Runnable just tells
        // ChatPresenceRepo "this controller instance is done with this
        // path". The shared listener itself is only actually torn down
        // once every subscriber has left AND the grace window has
        // elapsed with nobody reopening the chat — see ChatPresenceRepo.
        if (typingUnsub != null)      { typingUnsub.run();      typingUnsub = null; }
        if (statusUnsub != null)      { statusUnsub.run();      statusUnsub = null; }
        if (inChatUnsub != null)      { inChatUnsub.run();      inChatUnsub = null; }
        if (viewingUnsub != null)     { viewingUnsub.run();     viewingUnsub = null; }
        if (typingReplyUnsub != null) { typingReplyUnsub.run(); typingReplyUnsub = null; }
        if (recordingUnsub != null)   { recordingUnsub.run();   recordingUnsub = null; }
        if (muteUnsub != null)        { muteUnsub.run();        muteUnsub = null; }
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llTypingStrip != null) binding.llTypingStrip.stopDots();
        stopWaveformAnimation();
        cancelJustLeftWindow();
        clearOurTypingStatus();
        clearViewingMessage();
        publishOurRecordingState(false); // flush immediately on destroy
        // Activity is being destroyed for good — flush immediately, skip debounce.
        if (pendingOffWrite != null) {
            presenceDebounceHandler.removeCallbacks(pendingOffWrite);
            pendingOffWrite = null;
        }
        writePresence(false);
    }
}
