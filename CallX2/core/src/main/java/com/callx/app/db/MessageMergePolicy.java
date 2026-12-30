package com.callx.app.db;

import androidx.annotation.Nullable;

import com.callx.app.db.entity.MessageEntity;

/**
 * Pure merge rules for ONE incoming (server / cache) message row against the row already in Room.
 * Extracted from MessageDao.mergeIncomingMessages so the rules can be unit-tested on the JVM.
 */
public final class MessageMergePolicy {
    private MessageMergePolicy() {}

    /** MessageEntity.viewOnceState sentinel written by MessageDao.hideForMe()/hideForMeAll(). */
    public static final String HIDDEN_FOR_ME = "hidden_me";

    public static int statusRank(@Nullable String status) {
        if ("read".equals(status)) return 4;
        if ("delivered".equals(status)) return 3;
        if ("sent".equals(status)) return 2;
        if ("failed".equals(status)) return 1;
        return 0;
    }

    /**
     * @param local    the row currently in Room, or null if the message is new
     * @param incoming the server/cache copy (mutated and returned)
     * @return the row to write, or null when the incoming copy must be ignored
     */
    @Nullable
    public static MessageEntity merge(@Nullable MessageEntity local, MessageEntity incoming) {
        if (local == null) return incoming;
        // v977: delete-for-me marker is final - no server/cache replay may resurrect or rewrite the hidden row.
        if (HIDDEN_FOR_ME.equals(local.viewOnceState)) return null;
        // Local delete-for-me is a durable tombstone. A later cached snapshot must never make that message visible again.
        if (Boolean.TRUE.equals(local.deleted) && !Boolean.TRUE.equals(incoming.deleted)) return null;
        // v974: a deleted (non view-once) row is a FINAL tombstone - softDelete() already wiped its content and
        // nothing a later Firebase replay carries is ever shown on it (fixed placeholder + time). Re-writing it
        // (INSERT OR REPLACE) on every chat open still fired a Room table invalidation -> Paging re-query ->
        // remap/diff -> the deleted bubble re-bound/re-drawn each time the chat opened. Ignore the replay.
        if (Boolean.TRUE.equals(local.deleted) && Boolean.TRUE.equals(incoming.deleted)
                && !Boolean.TRUE.equals(local.viewOnce) && !Boolean.TRUE.equals(incoming.viewOnce)) {
            return null;
        }
        // A server replay this install cannot decrypt must not erase text we already hold (restore).
        if (!Boolean.TRUE.equals(incoming.deleted) && isUnreadableText(incoming.text)
                && !isUnreadableText(local.text)) {
            incoming.text = local.text;
        }
        // Delete wins over edit/status updates.
        if (Boolean.TRUE.equals(incoming.deleted)) {
            incoming.text = "";
            incoming.mediaUrl = null;
            incoming.thumbnailUrl = null;
            incoming.fileName = null;
            // v975: same columns softDelete() wipes, so a remote delete leaves the same tombstone (no caption /
            // inline thumb / edit history / reactions kept for a deleted message).
            incoming.caption = null;
            incoming.thumbInlineData = null;
            incoming.blurHash = null;
            incoming.mediaItemsJson = null;
            incoming.reactionsJson = null;
            incoming.editHistoryJson = null;
            incoming.voiceUrl = null;
            incoming.voiceKeyEnc = null;
            incoming.mediaKeyEnc = null;
            incoming.replyToText = null;
            incoming.replyToMediaUrl = null;
            incoming.replyToThumbBase64 = null;
        }
        // Last-write-wins for edits, with local optimistic edits winning when the server callback is older.
        if (local.editedAt != null && incoming.editedAt != null && local.editedAt > incoming.editedAt) {
            incoming.text = local.text;
            incoming.edited = local.edited;
            incoming.editedAt = local.editedAt;
            incoming.editHistoryJson = local.editHistoryJson;
        }
        // Firebase can replay a stale "sent" value after a local delivered/read tick. Never regress the tick state.
        if (statusRank(local.status) > statusRank(incoming.status)) {
            incoming.status = local.status;
            incoming.deliveredAt = local.deliveredAt;
            incoming.readAt = local.readAt;
        }
        // Keep the local file available for offline media rendering.
        if (notEmpty(local.mediaLocalPath) && isEmpty(incoming.mediaLocalPath)) {
            incoming.mediaLocalPath = local.mediaLocalPath;
        }
        // v873: the sender's device-local video poster (file://) is never sent to the server
        // (VideoInlineThumb#stripForWire), so the echo has an empty thumbnailUrl — keep ours.
        if (!Boolean.TRUE.equals(incoming.deleted) && isEmpty(incoming.thumbnailUrl)
                && local.thumbnailUrl != null && local.thumbnailUrl.startsWith("file://")) {
            incoming.thumbnailUrl = local.thumbnailUrl;
        }
        // v877: legacy thumb upload echo carries the https url; keep the sender's local first frame so the
        // bubble's thumbnailUrl never flips file:// -> https (flip = full rebind + extra canvas record).
        if (!Boolean.TRUE.equals(incoming.deleted) && notEmpty(incoming.thumbnailUrl)
                && !incoming.thumbnailUrl.startsWith("file://")
                && local.thumbnailUrl != null && local.thumbnailUrl.startsWith("file://")
                && new java.io.File(local.thumbnailUrl.substring(7)).exists()) {
            incoming.thumbnailUrl = local.thumbnailUrl;
        }
        // Keep the encrypted wire copy until the durable send is acknowledged.
        if (notEmpty(local.wireText) && isEmpty(incoming.wireText)) {
            incoming.wireText = local.wireText;
        }
        // Columns the server copy never carries (set only on this device) must not be wiped by REPLACE.
        // Reactions / poll votes / status are server-driven and deliberately NOT null-filled, otherwise a
        // removed reaction would stay forever.
        if (incoming.starred == null && local.starred != null) incoming.starred = local.starred;
        if (incoming.pinned == null && local.pinned != null) incoming.pinned = local.pinned;
        if (incoming.viewOnceState == null && local.viewOnceState != null) incoming.viewOnceState = local.viewOnceState;
        if (!Boolean.TRUE.equals(incoming.deleted) && isEmpty(incoming.editHistoryJson) && notEmpty(local.editHistoryJson)) {
            incoming.editHistoryJson = local.editHistoryJson;
        }
        if (!Boolean.TRUE.equals(incoming.deleted) && isEmpty(incoming.thumbInlineData) && notEmpty(local.thumbInlineData)) {
            incoming.thumbInlineData = local.thumbInlineData;
        }
        // Contact / invite card snapshot: a replay that carries none of it must not blank the card we already hold.
        if (!Boolean.TRUE.equals(incoming.deleted)) {
            // v1676: a partial "text" replay must not turn a stored card back into a link.
            if ("text".equals(incoming.type)
                    && ("invite_share".equals(local.type) || "contact".equals(local.type))) {
                incoming.type = local.type;
            }
            if (isEmpty(incoming.contactName) && notEmpty(local.contactName)) incoming.contactName = local.contactName;
            if (isEmpty(incoming.contactPhone) && notEmpty(local.contactPhone)) incoming.contactPhone = local.contactPhone;
            if (isEmpty(incoming.contactPhone2) && notEmpty(local.contactPhone2)) incoming.contactPhone2 = local.contactPhone2;
            if (isEmpty(incoming.contactPhotoUrl) && notEmpty(local.contactPhotoUrl)) incoming.contactPhotoUrl = local.contactPhotoUrl;
        }
        incoming.retryCount = Math.max(local.retryCount, incoming.retryCount);
        incoming.nextRetryAt = Math.max(local.nextRetryAt, incoming.nextRetryAt);
        if (incoming.lastError == null) incoming.lastError = local.lastError;
        return incoming;
    }

    /** Ciphertext or one of the placeholders shown when a message cannot be decrypted. */
    public static boolean isUnreadableText(@Nullable String t) {
        return t == null || t.isEmpty() || "🔒 Sent message".equals(t)
                || "🔒 Unable to decrypt message".equals(t)
                || com.callx.app.utils.GroupE2EManager.WAITING_FOR_KEY_MARKER.equals(t)
                || com.callx.app.utils.E2EEncryptionManager.isEncrypted(t)
                || com.callx.app.utils.GroupE2EManager.isEncrypted(t);
    }

    private static boolean isEmpty(@Nullable String s) { return s == null || s.isEmpty(); }
    private static boolean notEmpty(@Nullable String s) { return s != null && !s.isEmpty(); }
}
