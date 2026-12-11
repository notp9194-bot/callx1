package com.callx.app.conversation.controllers;

import android.widget.Toast;


import com.callx.app.cache.LastMessagesCache;
import com.callx.app.cache.LastMessagesDiskCache;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.models.Message;
import com.callx.app.utils.ChatPrivacyManager;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.PushNotify;
import com.callx.app.utils.AppBgExecutor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Handles text-message sending, Firebase push, local-first Room insert,
 * and retry of pending messages on reconnect.
 */
public class ChatMessageSender {

    private static final java.util.concurrent.ExecutorService SEND_IO =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "chat-send-io");
                t.setPriority(Thread.NORM_PRIORITY + 1);
                return t;
            });

    private final ChatActivityDelegate delegate;

    public ChatMessageSender(ChatActivityDelegate delegate) {
        this.delegate = delegate;
    }

    // ── Push message (local-first) ────────────────────────────────────────

    /**
     * Saves message to Room as "pending", then pushes to Firebase if online.
     * If offline, the message stays pending until retryPendingMessages() is called.
     */
    private ChatPrivacyManager privacyManagerCache;
    private String privacyManagerChatId;

    private ChatPrivacyManager privacyManager() {
        final String chatId = delegate.getChatId();
        if (privacyManagerCache == null || chatId == null || !chatId.equals(privacyManagerChatId)) {
            privacyManagerCache = new ChatPrivacyManager(delegate.getActivity(), chatId, false);
            privacyManagerChatId = chatId;
        }
        return privacyManagerCache;
    }

    public void pushMessage(Message m, String previewText) {
        String key = delegate.getMessagesRef().push().getKey();
        if (key == null) return;
        m.id = key;
        m.messageId = key;

        // v1416: one manager per sender (it only wraps the chat's SharedPreferences and reads the value live,
        // so the disappearing-timer setting is still picked up the moment it changes) — not one per send tap.
        long disappearMs = privacyManager().getDisappearingMs();
        if (disappearMs > 0) m.expiresAt = m.timestamp + disappearMs;

        // Feature 13: View Once — if caller tagged this message as view-once,
        // ensure state is "sent". ChatViewOnceController.tagMessageAsViewOnce()
        // sets viewOnce=true before pushMessage() is called.
        if (Boolean.TRUE.equals(m.viewOnce) && m.viewOnceState == null) {
            m.viewOnceState = com.callx.app.conversation.controllers.ChatViewOnceController.STATE_SENT;
        }

        // Feature 2: schedule expiry WorkManager job now that we have the real key.
        // m.viewOnceExpiresAt is already set by ChatActivity.pushMessage() if sender
        // picked a duration. We schedule here (not in ChatActivity) because this is
        // the first place the Firebase key (m.id) is known.
        if (Boolean.TRUE.equals(m.viewOnce)
                && m.viewOnceExpiresAt != null && m.viewOnceExpiresAt > 0) {
            long delayMs = m.viewOnceExpiresAt - System.currentTimeMillis();
            if (delayMs > 0) {
                // v1372: Data/Request building + WorkManager.getInstance()/enqueue() moved off the main
                // thread (send tap path). Only cheap values are captured here.
                final String chatId = delegate.getChatId();
                final android.content.Context appCtx = delegate.getActivity().getApplicationContext();
                final String workKey = key;
                final long workDelayMs = delayMs;
                com.callx.app.utils.AppBgExecutor.execute(() -> {
                    try {
                        androidx.work.Data inputData = new androidx.work.Data.Builder()
                                .putString("messageId", workKey)
                                .putString("chatId", chatId)
                                .build();
                        androidx.work.OneTimeWorkRequest req =
                                new androidx.work.OneTimeWorkRequest.Builder(
                                        com.callx.app.conversation.workers.ViewOnceExpiryWorker.class)
                                .setInitialDelay(workDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .setInputData(inputData)
                                .addTag("view_once_expiry_" + workKey)
                                .build();
                        androidx.work.WorkManager.getInstance(appCtx).enqueue(req);
                    } catch (Throwable ignored) { }
                });
            }
        }

        MessageEntity entity = messageToEntity(m, "pending");

        // Room is written asynchronously. Keep the instant-reopen snapshot in
        // lockstep with the optimistic local bubble as well; otherwise a
        // process kill immediately after Send can resurrect the conversation
        // without the message even though it was already visible locally.
        updateWarmCache(m);

        // BUG FIX: this insertMessage() write happens IMMEDIATELY on send —
        // before any Firebase round-trip — and bypasses ChatActivity's
        // buffered flushPendingRoomWrites() entirely (this is a separate,
        // direct write on its own executor). It needs the SAME sever-
        // before-write / reanchor-after-write protection, or sending a
        // message still triggers the old top-jump bug even though
        // receiving is now fixed. See ChatActivity#severPagingIfAtBottom().
        boolean willReanchor = delegate.severPagingIfAtBottom();
        // Dedicated single thread: the optimistic bubble's Room insert no longer
        // queues behind unrelated work on the shared 3-thread AppBgExecutor pool.
        SEND_IO.execute(() -> {
            AppDatabase.getInstance(delegate.getActivity()).messageDao().insertMessage(entity);
            if (willReanchor) delegate.reanchorPagingToBottom();
        });

        // Journal before attempting the network write. The foreground path
        // remains instant, while the journal closes the process-kill window
        // between the optimistic Room insert and Firebase's callback.
        com.callx.app.sync.OfflineOutbox.enqueueSend(delegate.getActivity(), entity);
        if (delegate.isOnline()) {
            firebasePushMessage(m, key, previewText);
        } else {
            // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
        }
    }

    /** Push to Firebase and update Room status to "sent". */
    public void firebasePushMessage(Message m, String key, String previewText) {
        // E2EE: if ChatActivity attached an encrypted wire copy, send THAT
        // to Firebase instead of the plaintext — but only for the instant
        // of this write. m.text is restored to plaintext immediately after
        // so nothing downstream (Room, LastMessagesCache, our own bubble
        // re-render on a later listener callback) ever sees ciphertext.
        String plainTextBackup = m.text;
        boolean sentEncrypted = m.e2eWireText != null;
        if (sentEncrypted) m.text = m.e2eWireText;
        // v873: keep device-local video poster data (file:// thumb, E2E inline
        // JPEG mirror) off the wire — restored right after setValue snapshots m.
        final String[] thumbBackup = com.callx.app.utils.VideoInlineThumb.stripForWire(m);

        // Reply-quote thumbnail: its own ratchet envelope on the wire (never clear-text). Own plaintext is
        // cached for the echo (see MessageDecryptor). If it can't be encrypted it is dropped, not leaked.
        final String replyThumbPlain = m.replyToThumbBase64;
        if (replyThumbPlain != null && !replyThumbPlain.isEmpty()
                && !com.callx.app.utils.E2EEncryptionManager.isEncrypted(replyThumbPlain)) {
            String wireThumb = null;
            final String partner = delegate.getPartnerUid();
            if (partner != null && !partner.isEmpty()) {
                try {
                    com.callx.app.utils.E2EEncryptionManager mgr =
                            com.callx.app.utils.E2EEncryptionManager.getInstance(delegate.getActivity());
                    wireThumb = mgr.encrypt(replyThumbPlain, partner);
                    mgr.cacheOwnPlaintext(key + ":rt", replyThumbPlain);
                } catch (Exception e) {
                    wireThumb = null;
                }
            }
            m.replyToThumbBase64 = wireThumb;
        }

        delegate.getMessagesRef().child(key).setValue(m)
                .addOnSuccessListener(unused -> {
                    // TICK ADVANCE #3: drop a small index entry the backend
                    // cron can scan as a fallback for messages that never get
                    // a client-side delivered/read ACK at all (see index.js).
                    try {
                        com.callx.app.utils.MessageStatusSync.markPendingDelivery(
                                delegate.getChatId(), key, delegate.getPartnerUid());
                    } catch (Exception ignored) {}

                    AppBgExecutor.execute(() -> {
                        AppDatabase db = AppDatabase.getInstance(delegate.getActivity());
                        db.messageDao().updateStatus(key, "sent");
                        db.outboxOperationDao().delete("send:" + delegate.getChatId() + ":" + key);
                        // Delivery ticks are a payload-only update. The
                        // pending insert already owns the one tail refresh;
                        // invalidating again here rebuilt the visible page.
                        delegate.updateMessageStatus(key, "sent");
                    });
                    m.status = "sent";
                    updateWarmCache(m);

                    // ULTRA-OPT (local optimistic tick prediction): the real
                    // delivered tick only lands once the recipient's device
                    // has received the push AND written the ack back to
                    // Firebase AND our listener has heard about it — a full
                    // round trip. If we already know from presence (see
                    // ChatActivity#partnerOnlineCached, kept warm by a single
                    // chat-lifetime listener) that the partner is online right
                    // now, show the delivered tick immediately instead of
                    // waiting on that round trip. This is UI-only — nothing
                    // is written to Firebase here — so the live per-message
                    // status listener stays attached and remains the sole
                    // source of truth for the eventual "read" tick, and for
                    // correcting this guess if it turns out to be wrong.
                    if (Boolean.TRUE.equals(delegate.isPartnerOnlineCached())) {
                        delegate.markOptimisticDelivered(key);
                    }
                })
                .addOnFailureListener(e -> {
                    AppBgExecutor.execute(() -> {
                        AppDatabase db = AppDatabase.getInstance(delegate.getActivity());
                        db.messageDao().updateStatus(key, "failed");
                        com.callx.app.sync.OfflineOutbox.enqueueSend(
                                delegate.getActivity(), db.messageDao().getMessageById(key));
                    });
                    m.status = "failed";
                    updateWarmCache(m);
                });

        // setValue() above serializes m's fields synchronously at call time
        // (Firebase snapshots the object before returning), so it's safe to
        // restore plaintext immediately here — nothing after this point
        // should ever read m.text as ciphertext.
        if (sentEncrypted) m.text = plainTextBackup;
        com.callx.app.utils.VideoInlineThumb.restoreAfterWire(m, thumbBackup);
        m.replyToThumbBase64 = replyThumbPlain;   // local copy stays plain

        long ts = m.timestamp;
        String currentUid = delegate.getCurrentUid();
        String partnerUid = delegate.getPartnerUid();

        // v1144: one root multi-path update (my row + partner row + atomic unread +1)
        // instead of 2 updateChildren + a read-modify-write unread round trip.
        Map<String, Object> rowUpd = new HashMap<>(8);
        rowUpd.put("lastMessage", previewText);
        rowUpd.put("lastMessageAt", ts);
        // v22: chat-list read receipts (ticks) + media label support — see
        // User.lastMessageType/Status/SenderUid/Id and ChatListAdapter.
        rowUpd.put("lastMessageType", m.type != null ? m.type : "text");
        rowUpd.put("lastMessageSenderUid", currentUid);
        rowUpd.put("lastMessageStatus", "sent");
        rowUpd.put("lastMessageId", key);
        FirebaseUtils.pushContactRows(currentUid, partnerUid, rowUpd, true);

        if (!delegate.isMuted()) {
            PushNotify.notifyMessage(partnerUid, currentUid, delegate.getCurrentName(),
                    delegate.getChatId(), m.id, previewText,
                    m.type != null ? m.type : "text",
                    m.mediaUrl != null ? m.mediaUrl : "");
        }
    }

    // ── Send button state ─────────────────────────────────────────────────

    public void updateSendButtonState(boolean online) {
        com.callx.app.chat.databinding.ActivityChatBinding binding = delegate.getBinding();
        if (binding == null) return;
        // Text messages are local-first and have an offline outbox. Keep Send
        // available without a network; only live voice recording needs it.
        binding.chatIconBar.setSendEnabled(true);
        binding.chatIconBar.setMicEnabled(online);
    }

    // ── Retry pending on reconnect ─────────────────────────────────────────

    public void retryPendingMessages() {
        AppBgExecutor.execute(() -> {
            AppDatabase db = AppDatabase.getInstance(delegate.getActivity());
            List<MessageEntity> pending = db.messageDao().getRetryableMessages(delegate.getChatId());
            if (pending == null || pending.isEmpty()) return;
            for (MessageEntity pe : pending) {
                if (pe.mediaLocalPath != null && !pe.mediaLocalPath.isEmpty()
                        && (pe.mediaUrl == null || pe.mediaUrl.isEmpty())) {
                    com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(
                            delegate.getActivity(), pe);
                    continue;
                }
                com.callx.app.sync.OfflineOutbox.enqueueSend(delegate.getActivity(), pe);
                Message m = new Message();
                m.id              = pe.id;
                m.senderId        = pe.senderId;
                m.senderName      = pe.senderName;
                m.text            = pe.text;
                m.e2eWireText     = pe.wireText;
                m.type            = pe.type;
                m.mediaUrl        = pe.mediaUrl;
                m.thumbnailUrl    = pe.thumbnailUrl;
                m.fileName        = pe.fileName;
                m.fileSize        = pe.fileSize;
                m.duration        = pe.duration;
                m.timestamp       = pe.timestamp;
                m.status          = "sent";
                // BUG FIX (v43): carry these through retry too — see
                // AppDatabase.MIGRATION_42_43 / MessageEntity#mediaWidth.
                m.mediaWidth      = pe.mediaWidth;
                m.mediaHeight     = pe.mediaHeight;
                m.mediaLocalPath  = pe.mediaLocalPath;
                m.mediaResourceType = pe.mediaResourceType;
                m.voiceLocalPath  = pe.voiceLocalPath;
                m.replyToId       = pe.replyToId;
                m.replyToText     = pe.replyToText;
                m.replyToSenderName = pe.replyToSenderName;
                m.replyToType       = pe.replyToType;
                m.replyToMediaUrl   = pe.replyToMediaUrl;
                m.replyToThumbBase64 = pe.replyToThumbBase64;
                m.fontStyle       = pe.fontStyle;
                m.pollQuestion    = pe.pollQuestion;
                m.pollOptions     = com.callx.app.utils.PollJsonUtil.optionsFromJson(pe.pollOptionsJson);
                m.pollVotes       = com.callx.app.utils.PollJsonUtil.votesFromJson(pe.pollVotesJson);
                m.pollAnonymous       = pe.pollAnonymous;
                m.pollClosed          = pe.pollClosed;
                m.pollMultiChoice     = pe.pollMultiChoice;
                m.reelShareUrl        = pe.reelShareUrl;
                m.reelShareThumb      = pe.reelShareThumb;
                m.reelShareThumbBase64 = pe.reelShareThumbBase64;
                m.reelShareCaption    = pe.reelShareCaption;
                m.reelShareUsername   = pe.reelShareUsername;
                m.reelShareOwnerPhoto = pe.reelShareOwnerPhoto;
                String preview = "reel_share".equals(pe.type) ? "📹 Reel"
                               : pe.text != null ? pe.text : "[" + pe.type + "]";
                delegate.runOnMain(() -> firebasePushMessage(m, pe.id, preview));
            }
        });
    }

    // ── E2EE security-code-change alert (WhatsApp-style) ────────────────────

    /**
     * Checks whether E2EEncryptionManager has a pending "security code
     * changed" alert for {@code partnerUid} (set when a message decrypts
     * with a DIFFERENT identity key than the one previously trusted for an
     * already-established session — see E2EEncryptionManager#persistSecurityAlert)
     * and, if so, inserts it as a local-only system bubble (type=
     * "security_event") into the conversation. Never pushed to Firebase —
     * each side detects and reports this independently from its own ratchet
     * state, exactly like WhatsApp's per-device security-code notice.
     *
     * Safe to call defensively any time a chat screen becomes visible
     * (ChatActivity#onResume) and right after any incoming message is
     * decrypted (ChatActivity#decryptIncomingIfNeeded) — it's a cheap
     * SharedPreferences check when there's nothing pending.
     */
    public void insertSecurityEventIfPending(String partnerUid, String partnerDisplayName) {
        if (partnerUid == null || partnerUid.isEmpty()) return;
        AppBgExecutor.execute(() -> {
            com.callx.app.utils.E2EEncryptionManager e2e =
                    com.callx.app.utils.E2EEncryptionManager.getInstance(delegate.getActivity());
            if (!e2e.hasPendingSecurityAlert(partnerUid)) return;
            String alertText = e2e.consumeSecurityAlertMessage(partnerUid, partnerDisplayName);
            if (alertText == null) return;

            Message m = new Message();
            m.id = "sec_" + partnerUid + "_" + System.currentTimeMillis();
            m.messageId = m.id;
            m.type = "security_event";
            m.text = alertText;
            m.timestamp = System.currentTimeMillis();
            m.senderId = "system";
            m.status = "sent";

            MessageEntity entity = messageToEntity(m, "sent");

            boolean willReanchor = delegate.severPagingIfAtBottom();
            AppDatabase.getInstance(delegate.getActivity()).messageDao().insertMessage(entity);
            if (willReanchor) delegate.reanchorPagingToBottom();
        });
    }

    // ── Entity builder ────────────────────────────────────────────────────

    public MessageEntity messageToEntity(Message m, String status) {
        MessageEntity e         = new MessageEntity();
        e.id                    = m.id;
        e.chatId                = delegate.getChatId();
        e.senderId              = m.senderId;
        e.senderName            = m.senderName;
        e.text                  = m.text;
        e.type                  = m.type;
        e.mediaUrl              = m.mediaUrl;
        e.thumbnailUrl          = m.thumbnailUrl;
        e.fileName              = m.fileName;
        e.fileSize              = m.fileSize;
        e.duration              = m.duration;
        e.timestamp             = m.timestamp;
        e.status                = status;
        e.wireText              = m.e2eWireText;
        e.replyToId             = m.replyToId;
        e.replyToText           = m.replyToText;
        e.replyToSenderName     = m.replyToSenderName;
        e.replyToType           = m.replyToType;
        e.replyToMediaUrl       = m.replyToMediaUrl;
        e.replyToThumbBase64    = m.replyToThumbBase64;
        e.isGroup               = false;
        e.syncedAt              = System.currentTimeMillis();
        e.fontStyle             = m.fontStyle;
        e.expiresAt             = m.expiresAt;
        // Feature 13: View Once
        e.viewOnce              = m.viewOnce;
        e.viewOnceState         = m.viewOnceState;
        e.openedAt              = m.openedAt;
        e.viewOnceExpiresAt     = m.viewOnceExpiresAt;
        e.pollQuestion          = m.pollQuestion;
        e.pollOptionsJson       = com.callx.app.utils.PollJsonUtil.optionsToJson(m.pollOptions);
        e.pollVotesJson         = com.callx.app.utils.PollJsonUtil.votesToJson(m.pollVotes);
        e.pollAnonymous         = m.pollAnonymous;
        e.pollClosed            = m.pollClosed;
        e.pollMultiChoice       = m.pollMultiChoice;
        e.reelId              = m.reelId;
        e.reelThumbUrl        = m.reelThumbUrl;
        e.reelOwnerUid        = m.reelOwnerUid;
        e.statusOwnerUid      = m.statusOwnerUid;
        e.statusOwnerName     = m.statusOwnerName;
        e.statusThumbUrl      = m.statusThumbUrl;
        e.reelShareUrl        = m.reelShareUrl;
        e.reelShareThumb      = m.reelShareThumb;
        e.reelShareThumbBase64 = m.reelShareThumbBase64;
        e.reelShareCaption    = m.reelShareCaption;
        e.reelShareUsername   = m.reelShareUsername;
        e.reelShareOwnerPhoto = m.reelShareOwnerPhoto;
        e.mediaItemsJson      = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(m.mediaItems);
        e.caption             = m.caption;
        // BUG FIX (v44): blurHash — see AppDatabase.MIGRATION_43_44.
        e.blurHash            = m.blurHash;
        e.thumbInlineData     = m.inlineThumbB64; // v873 inline video poster
        // v46: Media E2E (image) — see AppDatabase.MIGRATION_45_46.
        e.mediaKeyEnc         = m.mediaKeyEnc;
        e.contactName         = m.contactName;
        e.contactPhone        = m.contactPhone;
        e.contactPhone2       = m.contactPhone2;
        e.contactPhotoUrl     = m.contactPhotoUrl;
        e.locationLat         = m.locationLat;
        e.locationLng         = m.locationLng;
        e.locationAddress     = m.locationAddress;
        // BUG FIX (v43): see AppDatabase.MIGRATION_42_43 — these previously
        // had no Room column and were silently dropped on every round-trip.
        e.mediaWidth          = m.mediaWidth;
        e.mediaHeight         = m.mediaHeight;
        // v48: Voice Caption on Photo — see MessageEntity#voiceUrl.
        e.voiceUrl            = m.voiceUrl;
        e.voiceLocalPath      = m.voiceLocalPath;
        e.voiceDuration       = m.voiceDuration;
        // v68: Media E2E (voice caption) — see MessageEntity#voiceKeyEnc.
        e.voiceKeyEnc         = m.voiceKeyEnc;
        e.wave                = m.wave;   // v1247
        return e;
    }

    // ── Local-first media send (WhatsApp-style) ─────────────────────────────
    //
    // Mirrors WhatsApp's own flow: pick media → local bubble appears
    // instantly (correct aspect ratio, from the local file) → upload runs
    // in the background with a spinner/percentage inside the bubble → the
    // SAME row is finalized in place once the real URL is known, or flipped
    // to a tap-to-retry state on failure. Never a second bubble, never the
    // old single global uploadProgress bar.
    //
    // Three steps, one Firebase key reused throughout:
    //   1. insertLocalPendingMedia() — status "uploading", mediaLocalPath set,
    //      no mediaUrl yet. Row inserted immediately, before any network call.
    //   2. finalizeMediaMessage()    — called once Cloudinary upload succeeds;
    //      updates the SAME row (REPLACE by primary key id) with the real
    //      mediaUrl/thumbnailUrl/dimensions, flips status to "pending", then
    //      pushes to Firebase exactly like a normal send (status → "sent" on
    //      ack, same as pushMessage()).
    //   3. markMediaFailed()         — called if compression/upload errors out;
    //      flips status to "failed" so the bubble shows the existing ⚠
    //      tap-to-retry affordance (same tick renderer as failed text sends).

    /**
     * Inserts a local-only "uploading" bubble the instant media is picked —
     * before compression or any network call. Assigns the real Firebase key
     * up front so the SAME row can be finalized later without a second insert.
     *
     * @param m must have type/mediaLocalPath (and ideally mediaWidth/mediaHeight
     *          from a cheap local bounds-only decode) already set by the caller.
     * @return the assigned message id, or null if a Firebase key couldn't be
     *         allocated (e.g. Firebase SDK not ready) — caller should abort.
     */
    public String insertLocalPendingMedia(Message m) {
        String key = delegate.getMessagesRef().push().getKey();
        if (key == null) return null;
        m.id = key;
        m.messageId = key;
        m.status = "uploading";

        MessageEntity entity = messageToEntity(m, "uploading");
        entity.mediaLocalPath = m.mediaLocalPath;
        updateWarmCache(m);

        // Same sever-before-write / reanchor-after-write protection as
        // pushMessage() — this is a direct Room write outside the buffered
        // flushPendingRoomWrites() path. See ChatActivity#severPagingIfAtBottom().
        boolean willReanchor = delegate.severPagingIfAtBottom();
        AppBgExecutor.execute(() -> {
            AppDatabase.getInstance(delegate.getActivity()).messageDao().insertMessage(entity);
            if (willReanchor) delegate.reanchorPagingToBottom();
        });

        return key;
    }

    /**
     * Called once the background compress/upload pipeline succeeds. `m` must
     * be the SAME Message object returned from insertLocalPendingMedia (same
     * id), now carrying the real mediaUrl/thumbnailUrl/mediaWidth/mediaHeight/
     * fileSize. Replaces the local-pending row in place (REPLACE-by-id, no
     * second bubble), then pushes to Firebase exactly like a normal send.
     *
     * WhatsApp-style local-first rendering: mediaLocalPath is deliberately
     * KEPT on the row (not nulled out) once the upload succeeds. As long as
     * the original file is still on the phone, the sent bubble (and the
     * full-screen viewer) render straight from it — full quality, no
     * network — and only fall back to mediaUrl once the user deletes it
     * from their device. See LocalMediaAvailability.
     */
    public void finalizeMediaMessage(Message m, String previewText) {
        if (m == null || m.id == null) return;
        m.status = "pending"; // → "sent" once firebasePushMessage's ack lands

        MessageEntity entity = messageToEntity(m, "pending");
        entity.mediaLocalPath = m.mediaLocalPath; // kept for local-first render, see doc above
        updateWarmCache(m);

        boolean willReanchor = delegate.severPagingIfAtBottom();
        AppBgExecutor.execute(() -> {
            AppDatabase.getInstance(delegate.getActivity()).messageDao().insertMessage(entity);
            if (willReanchor) delegate.reanchorPagingToBottom();
        });

        if (delegate.isOnline()) {
            firebasePushMessage(m, m.id, previewText);
        } else {
            com.callx.app.sync.OfflineOutbox.enqueueSend(delegate.getActivity(), entity);
            // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
        }
    }

    /**
     * Called if compression or upload fails. Flips the local-pending row to
     * "failed" — reuses the existing ⚠ tap-to-retry tick affordance
     * (MessagePagingAdapter's bindStatusTick / ActionListener#onRetry).
     * mediaLocalPath is left untouched on the row so retry can re-read it.
     */
    public void markMediaFailed(String messageId) {
        if (messageId == null) return;
        updateWarmCacheStatus(messageId, "failed");
        AppBgExecutor.execute(() ->
                AppDatabase.getInstance(delegate.getActivity())
                        .messageDao().updateStatus(messageId, "failed"));
    }

    /** Updates both process and process-death snapshots for local-first sends. */
    private void updateWarmCache(Message m) {
        if (m == null || m.id == null) return;
        LastMessagesCache cache = LastMessagesCache.getInstance();
        cache.upsert(delegate.getChatId(), m);
        LastMessagesDiskCache.saveAsync(
                delegate.getActivity(),
                delegate.getCurrentUid(),
                delegate.getChatId(),
                cache.get(delegate.getChatId()));
    }

    private void updateWarmCacheStatus(String messageId, String status) {
        LastMessagesCache cache = LastMessagesCache.getInstance();
        for (Message cached : cache.get(delegate.getChatId())) {
            if (cached != null && messageId.equals(cached.id)) {
                cached.status = status;
                cache.upsert(delegate.getChatId(), cached);
                LastMessagesDiskCache.saveAsync(
                        delegate.getActivity(),
                        delegate.getCurrentUid(),
                        delegate.getChatId(),
                        cache.get(delegate.getChatId()));
                break;
            }
        }
    }
}
