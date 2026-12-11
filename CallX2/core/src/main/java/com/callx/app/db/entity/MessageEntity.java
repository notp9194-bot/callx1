package com.callx.app.db.entity;

import androidx.room.Entity;
import androidx.room.ColumnInfo;
import androidx.room.Index;
import androidx.room.PrimaryKey;

import androidx.annotation.NonNull;

/**
 * Room DB entity for cached messages.
 * Indexed on chatId + timestamp for fast query performance.
 */
@Entity(
    tableName = "messages",
    indices = {
        @Index(value = {"chatId", "timestamp"}),
        // Keyset chat paging orders by the complete (timestamp, id) cursor.
        // Including the primary-key tie breaker keeps SQLite from sorting
        // same-millisecond rows outside the index.
        @Index(value = {"chatId", "timestamp", "id"}),
        @Index(value = {"chatId", "starred"}),
        @Index(value = {"syncedAt"}),
        // PERF FIX: Speeds up getPendingMessages() and getAllPendingMessages()
        // queries that filter by status='pending'. Without this index SQLite
        // does a full table scan of every message in the DB on every retry call.
        @Index(value = {"chatId", "status"}),
        @Index(value = {"status"}),
        @Index(value = {"chatId", "topicId", "timestamp"}),
        // Covers pending outgoing tick lookups and unread-receipt scans:
        // both filter by chat/sender/status and then order by timestamp.
        @Index(value = {"chatId", "senderId", "status", "timestamp"}),
        // Media/links/docs gallery filters by message type inside one chat.
        @Index(value = {"chatId", "type", "timestamp"}),
        // BUG FIX: MIGRATION_54_55 creates index_messages_chatId_seq in the
        // actual DB (for seq-anchored delta-sync cursor lookups) but this
        // @Index was never declared here, so Room's expected-schema check
        // always disagreed with the real on-disk schema.
        @Index(value = {"chatId", "seq"})
    }
)
public class MessageEntity {
    /** v1408: UI model built by the paging source on its load thread. Not persisted. */
    @androidx.room.Ignore
    public transient Object uiModel;


    @PrimaryKey
    @NonNull
    public String id = "";

    public String chatId;
    public String senderId;
    public String senderName;
    public String senderPhoto;    // avatar URL — used by status_seen bubble
    public String text;
    public String type;           // text | image | video | audio | file | status_seen

    // Feature 8: join/leave system-row avatar — see Message#eventUid/eventPhoto doc.
    public String eventUid;
    public String eventPhoto;

    public String mediaUrl;

    // BUG FIX: this field used to have @PropertyName("thumbUrl") — meant to
    // paper over a claimed writer/reader key mismatch — but the actual
    // sender (ChatMessageSender#firebasePushMessage / GroupChatActivity)
    // writes the Message POJO directly via setValue(m), and Message#thumbnailUrl
    // has no annotation, so the REAL JSON key on the wire is "thumbnailUrl".
    // The @PropertyName("thumbUrl") annotation below was telling the
    // Firebase SDK to look for a "thumbUrl" key instead — which never
    // exists on a chat message — so every direct
    // snapshot.getValue(MessageEntity.class) deserialization (see
    // MessageRepository#deltaSync, used by ChatListViewModel to background-
    // sync recent chats) silently dropped the real thumbnailUrl and wrote
    // Room's cached copy back out as null. That null then persisted (Room
    // insertMessage is a REPLACE upsert) even for chats whose ChatActivity/
    // GroupChatActivity listener HAD parsed the correct value moments
    // earlier via snapshot.getValue(Message.class) (no annotation there,
    // so it read the real "thumbnailUrl" key fine) — the next background
    // deltaSync pass could clobber it back to null. Net effect: photo
    // itself (mediaUrl, unaffected by this mismatch) always loaded fine,
    // but the low-res preview intermittently/eventually went missing and
    // the bubble fell back to the plain download-gate placeholder. Removed
    // the incorrect annotation so this field reads/writes the SAME key
    // ("thumbnailUrl") on both ends, matching every other unannotated
    // field on this entity. No DB migration needed — the Room column name
    // ("thumbnailUrl") is unchanged.
    public String thumbnailUrl;

    // BUG FIX (v44): blurHash field was present on Message model and
    // populated at send time (ChatMediaController), but had no matching
    // field in MessageEntity — so it was silently dropped on every
    // Firebase → Room round-trip. Receivers never saw BlurHash placeholders.
    // See AppDatabase.MIGRATION_43_44 for the matching column migration.
    // (Column name kept as "blurHash" post-ThumbHash-migration — see
    // Message#blurHash — no schema change needed since it's just a string.)
    public String blurHash;

    // v46: Media E2E (image) — passthrough copy of Message#mediaKeyEnc.
    // Deliberately kept as the still-E2E-encrypted envelope here (NOT the
    // decrypted AES key) — Room is on-device storage, not the trust
    // boundary, but there's no reason to ever persist a raw decrypted
    // media key to disk when the encrypted envelope is enough; the AES key
    // itself is decrypted in memory only, on demand, at render time (see
    // MessagePagingAdapter's image bind + MediaCache's decrypting
    // download). See AppDatabase.MIGRATION_45_46.
    public String mediaKeyEnc;

    // v873: this previously-unused column (added in v67) now stores
    // Message#inlineThumbB64 — the inline Base64 JPEG poster of a video
    // bubble. Reusing it means NO Room migration / schema bump is needed.
    // MessageMergePolicy already preserves it across server echoes.
    public String thumbInlineData;

    public String fileName;
    public Long   fileSize;
    public Long   duration;
    public Long   timestamp;
    // GAP FIX (#1 — true server cursor): mirrors Message#seq — see that
    // field's doc. Persisted so a seq-anchored delta-sync cursor survives
    // app restart without needing to re-derive it from Firebase.
    public Long   seq;
    public String status;         // sent | delivered | read
    /** Encrypted wire copy for durable offline sends. Never shown in the UI. */
    public String wireText;
    /** Local retry metadata; the durable operation itself lives in outbox_operations. */
    @ColumnInfo(defaultValue = "0")
    public int retryCount;
    @ColumnInfo(defaultValue = "0")
    public long nextRetryAt;
    public String lastError;
    /** Server timestamps for status transitions — mirrors Message.deliveredAt/readAt
     *  (TICK ADVANCE #5 / v25 fix). Needed so the Message Info dialog and read-receipt
     *  ticks survive the Room cache round-trip instead of always reading null. */
    public Long   deliveredAt;
    public Long   readAt;
    public String replyToId;
    public String replyToText;
    public String replyToSenderName;
    public String replyToType;       // type of original message
    public String replyToMediaUrl;   // media URL of original for thumbnail
    public String replyToThumbBase64; // embedded self-contained thumbnail — see Message#replyToThumbBase64
    public Boolean edited;
    public Long   editedAt;
    /** JSON array string of prior text versions, oldest first. See
     *  EditHistoryJsonUtil for the List<Map<String,Object>> ↔ JSON
     *  conversion. Null for never-edited messages. */
    public String editHistoryJson;
    public Boolean deleted;
    public Boolean isAnonymous;
    public String forwardedFrom;
    public Boolean starred;
    public Boolean pinned;
    public Boolean isGroup;

    /** Map<uid, emoji> serialized as JSON object string — see
     *  ReactionJsonUtil / ChatReactionController. Null = no reactions yet. */
    public String reactionsJson;


    /** Last delta sync timestamp — used for incremental sync. */
    public long syncedAt;


    /** Reel ID — for reel_seen bubble; used to open reel on tap. */
    public String reelId;
    /** Reel thumbnail URL — shown in reel_seen bubble. */
    public String reelThumbUrl;
    /** Embedded self-contained thumbnail — see Message#reelThumbBase64. */
    public String reelThumbBase64;
    /** UID of the reel owner — the bubble renders ONLY for this user. */
    public String reelOwnerUid;

    // ── Status Seen Bubble (type = "status_seen") ─────────────────────────
    /** UID of the status owner — mirrors reelOwnerUid: the "Seen your
     *  status" bubble renders ONLY for this user, never for the viewer
     *  who watched the status. BUG FIX v76: this column was missing
     *  entirely, so it never survived the Firebase → Room round-trip;
     *  MessagePagingAdapter's owner-check silently fell back to
     *  senderId (the viewer), which flipped the bubble onto the wrong
     *  side — viewer saw it, owner didn't. */
    public String statusOwnerUid;
    /** Display name of the status owner — shown in the bubble. */
    public String statusOwnerName;
    /** Thumbnail URL of the viewed status — shown in the bubble. */
    public String statusThumbUrl;
    /** Embedded self-contained thumbnail — see Message#statusThumbBase64. */
    public String statusThumbBase64;

    // ── Reel Share Card (type = "reel_share") ─────────────────────────────
    public String reelShareUrl;
    public String reelShareThumb;
    /** Embedded self-contained thumbnail — see Message#reelShareThumbBase64. */
    public String reelShareThumbBase64;
    public String reelShareCaption;
    public String reelShareUsername;
    public String reelShareOwnerPhoto;

    /**
     * v18 IMPROVEMENT 5: Offline media upload queue.
     * Image/video/file bhejne ka try offline karo — CloudinaryUploader fail hoga.
     * Local file URI yahan store karo. SyncWorker ke HEAVY pass mein retry karega:
     *   mediaLocalPath != null && mediaUrl == null → re-upload aur Firebase push.
     */
    public String mediaLocalPath;

    /**
     * v18 IMPROVEMENT 5: Media resource type — retry ke liye zaroori.
     * "image" | "video" | "raw" | "auto"
     */
    public String mediaResourceType;

    /**
     * Font style ID — TypingStyleManager.STYLE_* (0–19).
     * Sender ke selected typing style ko receiver pe bhi render karo.
     * Default 0 = Normal.
     */
    public int fontStyle;

    /**
     * Disappearing messages — epoch ms at which this message auto-deletes.
     * 0 / null = no expiry. Set by sender at push time.
     */
    public Long expiresAt;

    // ── Feature 12: Polls ─────────────────────────────────────────
    /** Set when type = "poll". The poll question text. */
    public String pollQuestion;
    /** Poll options serialized as JSON array string, e.g. ["Yes","No"]. */
    public String pollOptionsJson;
    /** Poll votes serialized as JSON object string, e.g. {"uid1":[0],"uid2":[0,2]}
     *  — each voter maps to a list of ticked option indices (see PollJsonUtil). */
    public String pollVotesJson;
    public Boolean pollAnonymous;
    public Boolean pollClosed;
    /** Advanced polls: true = voters may tick multiple options (checkbox style). */
    public Boolean pollMultiChoice;


    // ── Feature 13: View Once / Secret Message ───────────────────────────
    /**
     * True = this message is view-once.
     * Indexed alongside messageId for fast lookup in softDelete / state queries.
     */
    public Boolean viewOnce;

    /**
     * State: "sent" | "opened" | "deleted"
     * SENT      → message exists, badge shows "View Once"
     * OPENED    → receiver tapped; hard-delete pipeline triggered
     * DELETED   → wiped from Firebase; local tombstone only
     */
    public String viewOnceState;

    /**
     * Epoch ms when receiver first opened the message.
     * Populated from Firebase ServerValue.TIMESTAMP for clock accuracy.
     */
    public Long openedAt;

    /**
     * Feature 2: Unix timestamp (ms) when this view-once message expires automatically.
     * Null / 0 means no expiry.
     */
    public Long viewOnceExpiresAt;

    // ── Feature: Multi Media (type = "multi_media") ───────────────────────
    /** JSON array string of mediaItems — see MediaItemsJsonUtil for the
     *  List<Map<String,Object>> ↔ JSON conversion. Null for non-grouped messages. */
    public String mediaItemsJson;
    /** Optional caption attached to a multi_media message. */
    public String caption;

    // ── Feature: Contact Card Share (type = "contact") ─────────────────────
    public String contactName;
    public String contactPhone;
    public String contactPhone2;
    public String contactPhotoUrl;

    // ── Feature: Location Share (type = "location") ────────────────────────
    public Double locationLat;
    public Double locationLng;
    public String locationAddress;

    // ── Broadcast flag (v24) ──────────────────────────────────────────────
    /**
     * True when this message was delivered via a broadcast list.
     * Persisted so ChatActivity can show a 📢 badge even after a cold start.
     * Added in Room migration v23 → v24.
     */
    public Boolean broadcast;

    // ── Group tick system (v26) ────────────────────────────────────────────
    /** JSON object string of Message#deliveredBy (uid → epoch ms), see
     *  GroupReceiptJsonUtil. Null outside group chats / before any member acks. */
    public String groupDeliveredByJson;
    /** JSON object string of Message#readBy (uid → epoch ms), see
     *  GroupReceiptJsonUtil. Null outside group chats / before any member acks. */
    public String groupReadByJson;

    // ── Group topics / threads ─────────────────────────────────────────────
    /** Firebase topic/thread id, retained for offline thread rendering. */
    public String topicId;
    /** Cached topic title so the thread header does not need a network read. */
    public String topicName;

    // ── Voice Caption on Photo (v48) ──────────────────────────────────────
    /** Mirrors Message#voiceUrl — set only on 1:1 image messages that also
     *  carry a short attached voice note. Null for every plain image. See
     *  AppDatabase.MIGRATION_47_48. */
    public String voiceUrl;
    /** Local voice-caption source retained until its queued upload succeeds. */
    public String voiceLocalPath;
    /** Mirrors Message#voiceDuration (ms). */
    public Long voiceDuration;
    /** Mirrors Message#voiceKeyEnc — E2E envelope for the voice clip
     *  itself, separate from mediaKeyEnc (the photo's own envelope). See
     *  AppDatabase.MIGRATION_67_68. */
    public String voiceKeyEnc;
    /** Mirrors Message#wave (v1247 - real voice-note waveform, 28 chars). See AppDatabase.MIGRATION_74_75. */
    public String wave;

    // ── Media dimensions (v43) ──────────────────────────────────────────────
    /**
     * Pixel dimensions of the original image / video-thumbnail — mirrors
     * Message#mediaWidth/mediaHeight. BUG FIX: these existed on the Message
     * model and were populated at send time (see ChatMediaController), but
     * had no matching Room column, so they were silently dropped on every
     * Firebase → Room round-trip. Paged/reloaded history fell back to the
     * old decode-then-relayout square-placeholder flash. Added in Room
     * migration v42 → v43 — see AppDatabase.MIGRATION_42_43.
     */
    public Integer mediaWidth;
    public Integer mediaHeight;

    /**
     * Advance #6 — precomputed {@code mediaWidth / mediaHeight}, stored so
     * every reader (MessagePagingAdapter's knownRatio/vKnownRatio) gets an
     * already-divided float straight off the Room row instead of
     * recomputing the same division on every single bind/rebind during
     * scroll. Written exactly once, in MessageEntityMapper.fromModel() —
     * the single choke point every send/receive/sync path already routes
     * a Message through before it reaches Room — so this is guaranteed to
     * be populated (or correctly left null) consistently no matter which
     * path inserted the row. Null exactly when mediaWidth/mediaHeight are
     * (no dimensions known, or a message from before v43). See
     * AppDatabase.MIGRATION_70_71, which also backfills this for existing
     * rows that already had mediaWidth/mediaHeight.
     */
    public Float mediaAspectRatio;

    public MessageEntity() {}
}
