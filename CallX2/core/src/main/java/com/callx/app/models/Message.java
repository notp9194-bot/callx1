package com.callx.app.models;

import com.google.firebase.database.Exclude;
import com.google.firebase.database.IgnoreExtraProperties;

import java.util.Map;
import java.util.Objects;

/**
 * Represents a single chat message (1-on-1 or group).
 *
 * Fields added for new features are clearly annotated.
 * Firebase serialisation uses default no-arg constructor + public fields.
 *
 * BUG FIX: StatusSeenTracker#doWriteSeenBubble() writes an extra "seen" key
 * into the "messages/{chatId}/{id}" node that has no matching field here.
 * Without @IgnoreExtraProperties, Firebase's snapshot.getValue(Message.class)
 * THROWS a DatabaseException on any unknown key instead of skipping it — and
 * that throw is unhandled at every call site (ChatActivity's realtime
 * ChildEventListener, ChatRepository's delta sync). Net effect: the "seen
 * your status" bubble gets written to Firebase fine, but silently fails to
 * deserialize into a Message object, so it never reaches Room / the chat UI.
 * Every other model class in this codebase (ReelModel, StatusItem,
 * ReelComment, etc.) already carries this annotation — Message.java was the
 * one gap.
 */
@IgnoreExtraProperties
public class Message {

    // ── Core ──────────────────────────────────────────────
    public String id;
    /** Alias for id — used by adapters and converters */
    public String messageId;
    public String senderId;
    public String senderName;
    public String senderPhoto;   // used by status_seen bubble for circular avatar
    public String text;
    /** text | image | video | audio | file */
    public String type;

    // ── Feature 8: Join/leave system-row avatar ─────────────────────────────
    /** Set only on type="system" rows that are ABOUT a single member (someone
     *  joined or left) — the uid of that member, so the row can show their
     *  avatar. Null for every other system row (rename, icon change, admin
     *  promote/demote, add/remove) and for every regular message — those
     *  keep rendering exactly as before. See JoinRequestsBottomSheet#approve,
     *  GroupInfoActivity's self-leave flow, and NotificationActionReceiver's
     *  "Leave group" quick action for where this gets set at post time. */
    public String eventUid;
    /** Denormalized photo URL for {@link #eventUid}, captured at the moment
     *  the system message was posted (mirrors the app's existing
     *  denormalization pattern — see v301 view-count work) so the row keeps
     *  showing the right face even after that member leaves the group and
     *  drops out of the live groupMemberPhotos map. Null if the member had
     *  no photo at post time. */
    public String eventPhoto;

    // ── PERF (ultra-advanced pass, Feature 2's run-tail/run-head check) ──────
    /**
     * Scratch cache slot for {@code MessagePagingAdapter#viewTypeOf()} — NOT a
     * real message field (never read/written by Firebase, Room, or any model
     * code outside that one adapter method). {@code transient} so Firebase's
     * reflection-based POJO mapper (and Room, if this class is ever mapped
     * there directly) silently skips it — it plays no part in equality,
     * serialization, or {@code DiffUtil}'s {@code areContentsTheSame()}.
     *
     * Why here instead of an adapter-side {@code IdentityHashMap<Message,Integer>}:
     * every group row's bind path resolves its own view type (via
     * {@code getItemViewType()}) AND has that exact same computation repeated
     * by its PREVIOUS row's {@code isGroupAvatarRunTail()} neighbor-peek
     * (needs to know "would the NEXT row draw a group avatar"), AND — for a
     * user's own sent rows — again on every "seen by" strip rebind
     * ({@code canShowSeenBy()}). {@code viewTypeOf()} is a real branch chain
     * (half a dozen {@code String#equals} checks plus {@code isCanvasEligible()}'s
     * own type-string switch) and is a pure function of this object's own
     * fields + the adapter's (session-constant) current-user uid — so once
     * computed for a given Message instance it can never change for that
     * instance. A plain int field on the object itself is a direct slot read
     * (no hashing, no map bucket walk) and needs no explicit invalidation:
     * whenever this message's content actually changes, {@code DiffUtil}
     * hands the adapter a brand-new {@code Message} instance (see the
     * "fresh objects" note on {@code DIFF.areContentsTheSame}) with this field
     * at its default 0 — never a mutation of this one in place.
     *
     * 0 = not yet computed (every real {@code MessagePagingAdapter.TYPE_*}
     * constant is >= 1, so 0 is a safe, unambiguous sentinel).
     */
    // v1256 PERF: song-bubble bind memo (isMusic() scans the 40-char wave on every call; title/seed were rebuilt per bind).
    // Validated by reference identity of the source strings, so a changed fileName/wave/duration recomputes. transient = Firebase/Room skip.
    public transient byte cachedAudioKind = 0;            // 0 unknown, 1 music, 2 voice
    public transient String cachedAudioKindFile, cachedAudioKindWave, cachedAudioKindType;
    public transient String cachedMusicTitle, cachedMusicDurText, cachedMusicSeed, cachedMusicFileRef;
    public transient long cachedMusicDurKey = -1L;
    public transient int cachedAdapterViewType = 0;

    /** v829: memo for "text contains http(s)://" (bind-time quick-forward check).
     *  0 = unknown, 1 = no link, 2 = has link. Valid only while cachedUrlSrc == text. */
    public transient byte cachedHasUrl = 0;
    public transient String cachedUrlSrc = null;

    /** v1056: memo owned by {@code MessagePagingAdapter} for multi_media rows (GridItem list + per-cell decode px),
     *  keyed inside by the identity of {@link #mediaItems} + density. Typed Object so core needn't know the adapter's class. */
    public transient Object cachedGroupBind = null;

    /**
     * v443: scratch slots owned by {@code MessagePagingAdapter#bindSeenByAvatars}
     * — the memoized "Seen by" strip result for this row and the adapter epoch
     * it was computed under (0 = never). {@code transient} so Firebase/Room skip
     * them; typed Object so core needn't know the adapter's private class.
     */
    public transient int cachedSeenByEpoch = 0;
    public transient Object cachedSeenBy;
    /** v444: memoized reaction badge/reactor strip + poll-voter strip (adapter-private types). */
    public transient Object cachedReactionBound;
    public transient Object cachedPollVoterBound;
    /** v988: memoized poll vote tally (adapter-private type) — see MessagePagingAdapter#pollCounts. */
    public transient Object cachedPollTally;
    /** v989: per-message poll StaticLayouts + card geometry (canvas-package PollLayoutSet) — see its javadoc. */
    public transient Object cachedPollLayouts;

    public String mediaUrl;
    /** Cloudinary URL for a low-res preview. Populated for video messages
     *  (VideoCompressor's extracted poster frame — needed since a video
     *  can't itself serve as an instant thumbnail) and for legacy image
     *  messages sent before the WebP-thumb stage was removed. New image
     *  sends leave this null — {@link #blurHash} (now a ThumbHash string)
     *  is the receiver's only pre-download preview for photos; see
     *  ChatMediaController#doStartImageUpload / MessagePagingAdapter. */
    public String thumbnailUrl;
    public String fileName;
    public Long   fileSize;
    public Long   duration;     // ms — audio/video
    public Long   timestamp;
    // GAP FIX (#1 — true server cursor): server-assigned, monotonically
    // increasing per-chat sequence number. Written by the
    // `assignMessageSeq` Cloud Function (functions/index.js) via an atomic
    // RTDB transaction on `chatSeqCounters/{chatId}` moments after the
    // message node is created — NOT set by the client at send time, and
    // deliberately excluded from client writes (see MessageSender). Unlike
    // `timestamp`, which is set by whichever device sent the message and
    // can collide or arrive out of order under clock skew/offline queuing,
    // `seq` has a genuine total order handed out by one authority. Null on:
    //  - messages sent before this Cloud Function was deployed (never
    //    backfilled — see functions/index.js migration note), and
    //  - a message in the brief window between creation and the function's
    //    async onCreate trigger actually landing (typically well under a
    //    second) — ChatRepository/ChatActivity fall back to the existing
    //    (timestamp, id) cursor whenever a chat's stored cursor has no seq
    //    yet, and pick up seq-based sync the moment the function catches up.
    public Long   seq;
    /** Legacy field kept for backward compatibility */
    public String imageUrl;
    // Pixel dimensions of the original image/video-thumbnail, captured once
    // at send time (see ChatMediaController's inJustDecodeBounds read) and
    // carried in the message payload itself — lets both the sender's own
    // bubble and the receiver's bubble size the chat bubble correctly on
    // the very FIRST layout pass, with zero dependency on when Glide
    // actually finishes decoding the bitmap (mirrors WhatsApp/Telegram,
    // which always know a photo's aspect ratio up front). Null on messages
    // sent before this field existed — those fall back to the old
    // decode-then-relayout behavior (MessageBubbleCanvasView's
    // MEDIA_ASPECT_CACHE path) for backward compatibility.
    public Integer mediaWidth;
    public Integer mediaHeight;
    /**
     * Advance #6 — precomputed {@code mediaWidth / mediaHeight}. Populated
     * from Room by {@link com.callx.app.utils.MessageEntityMapper#toModel}
     * (the value was computed once, at insert time, by that class's
     * {@code fromModel} — see MessageEntity#mediaAspectRatio for the full
     * rationale). Null under the exact same conditions mediaWidth/
     * mediaHeight are null. Callers that need a ratio right now (e.g. a
     * bind before this Message has ever round-tripped through Room —
     * ChatMediaController's own optimistic local-send object) should fall
     * back to computing it from mediaWidth/mediaHeight directly rather
     * than assume this is always set.
     */
    public Float mediaAspectRatio;

    // ── WhatsApp-style GIF delivery ─────────────────────────────────────────
    /**
     * Present only on type="gif" messages. True when mediaUrl points at a
     * small looping mp4 (Tenor's tinymp4/mp4 rendition) instead of a raw
     * .gif — see ChatGifPickerActivity's class doc for why: an mp4 of the
     * same clip is a fraction of the .gif's bytes and is hardware-decoded
     * instead of Glide software-decoding it frame by frame. The in-bubble
     * thumbnail path (MessagePagingAdapter's isGif branch) doesn't care —
     * it always downloads to a local file first and lets Glide decode a
     * single still frame from it either way — but MediaViewerActivity's
     * fullscreen tap-to-view needs this flag to know whether to hand the
     * file to ExoPlayer (looped, muted, no controls) or to Glide's
     * animated-GIF drawable. Null/false on messages sent before this field
     * existed (or on the rare result with no video rendition at all) —
     * those fall back to the old raw-gif viewer path.
     */
    public Boolean gifIsVideo;

    // ── ThumbHash placeholder (migrated from BlurHash) ──────────────────────
    /**
     * ThumbHash string (base64, ~30-45 chars) encoding a tiny color-accurate,
     * aspect-ratio-aware preview of the image/video thumbnail. Set by the
     * sender's ChatMediaController from the locally-decoded compressed thumb
     * bitmap — no network round-trip needed either to generate or to show it —
     * so the receiver sees a color preview the instant the message bubble
     * appears while the real image/video downloads in background. Field name
     * kept as "blurHash" (not renamed to "thumbHash") to avoid a Room/Firebase
     * schema migration; the VALUE is a ThumbHash string as of this migration.
     * Null on messages sent before either placeholder scheme existed (those
     * fall back to a grey placeholder). Old messages sent before the
     * ThumbHash migration may still carry a BlurHash-format string here —
     * {@link ThumbHashPlaceholder#get} returns null for those instead of
     * crashing, same graceful-fallback contract BlurHashPlaceholder had.
     * @see ThumbHashPlaceholder
     */
    public String blurHash;

    /**
     * v873 — inline JPEG poster for VIDEO bubbles (WhatsApp-style): a tiny
     * (~160px, ~3-6 KB) Base64 JPEG frame that rides INSIDE the message doc,
     * so the receiver sees the real first frame instantly with ZERO extra
     * upload / download / Cloudinary call (previously a separate thumb file
     * was uploaded and then re-downloaded via thumbnailUrl).
     *
     * Wire rules (see VideoInlineThumb#stripForWire):
     *  - plaintext chat : sent in the clear in this field.
     *  - E2E chat       : NOT sent in the clear; it rides inside the
     *                     encrypted key envelope (MediaE2ECrypto "jt").
     *                     The sender keeps this field LOCALLY only (Room
     *                     column thumbInlineData) so its own bubble can render.
     * Persisted in Room column {@code thumbInlineData} (no schema change).
     */
    public String inlineThumbB64;

    /**
     * v877 — legacy (non-inline) video thumb upload only: the sender keeps its LOCAL first frame
     * (file://) in {@link #thumbnailUrl} so its bubble never flips file:// -> https (that flip
     * forced a full rebind + extra record). The uploaded https url rides here and
     * {@code VideoInlineThumb#stripForWire} swaps it into thumbnailUrl for the wire only.
     * {@code transient}/@Exclude: never persisted, never serialised by Firebase.
     */
    @Exclude
    public transient String thumbnailUrlRemote;

    // ── Media E2E (image) ───────────────────────────────────────────────────
    /**
     * Present only on 1:1 IMAGE messages sent through the media-E2E path
     * (see ChatMediaController#doStartImageUpload / uploadFullImage). When
     * non-null, mediaUrl points to an AES-256-GCM ciphertext blob (uploaded
     * to Cloudinary as resource_type=raw — the server only ever stores/
     * serves random bytes, never a decodable image). thumbnailUrl is null
     * on these messages as of the WebP-thumb-stage removal — the preview is
     * the ThumbHash placeholder alone (see {@link #blurHash}), not a
     * separately-uploaded/inlined ciphertext thumb.
     *
     * This field itself is an E2EEncryptionManager-encrypted envelope (same
     * Double Ratchet session used for 1:1 text) carrying the random
     * per-message AES key plus the ThumbHash placeholder string — see
     * MediaE2ECrypto#buildKeyEnvelopeJson/parseKeyEnvelopeJson. blurHash is
     * intentionally left null on these messages (see field above) so no
     * plaintext content preview travels outside the encrypted envelope.
     *
     * Null on every other message type and on all group-chat media —
     * group media E2E is out of scope here, matching E2EEncryptionManager's
     * own 1:1-only, text-only scope.
     */
    public String mediaKeyEnc;

    // ── Local-first media send (WhatsApp-style) ───────────────────────────
    /**
     * Local file URI/path of a picked-but-not-yet-uploaded image, set by
     * ChatMediaController.uploadAndSend() the instant the user picks media —
     * lets the bubble render immediately from the local file while the
     * compress/upload pipeline runs in the background (see
     * ChatMessageSender#insertLocalPendingMedia). Cleared once the real
     * mediaUrl is known (see #finalizeMediaMessage). @Exclude so this
     * on-device-only path is never written to Firebase.
     */
    @Exclude
    public transient String mediaLocalPath;
    /** Local-only, set on synthetic date_separator rows: timestamp of the real message
     *  just BEFORE the separator (null = none loaded). Lets the unread-divider pass decide
     *  the "first unread" boundary across a day change. Never persisted/synced. */
    @Exclude
    public transient Long prevTimestamp;

    /** Local-only, date_separator rows: LOCAL day number (see PagingDateLabels). Long.MIN_VALUE = not a day row.
     *  Lets "Today"/"Yesterday" be resolved at bind time instead of being baked into {@link #text}. */
    @Exclude
    public transient long sepDayKey = Long.MIN_VALUE;

    /** Local-only memo of this message's LOCAL day number (see PagingDateLabels#dayKeyOf); valid while
     *  {@link #dayKeyEpoch} equals the current zone epoch. Never persisted/synced. */
    @Exclude
    public transient long dayKey = Long.MIN_VALUE;
    @Exclude
    public transient int dayKeyEpoch = -1;

    /** Memo of the chip-row kind for TYPE_DATE_SEPARATOR rows (see MessagePagingAdapter#computeViewTypeOf):
     *  0 = not computed / not a chip row, 1 = unread_divider, 2 = date_separator, 3 = security_event, 4 = system. */
    @Exclude
    public transient int chipKind = 0;

    /** Memo for MessagePagingAdapter#isNonGroupingRow: 0 = not computed, 1 = groups normally, 2 = never groups
     *  (date/system/status/reel/view-once rows). Reset whenever {@link #type} is mutated in place. */
    @Exclude
    public transient byte nonGroupingMemo = 0;

    /** Local-only upload resource type retained across Room round-trips. */
    @Exclude
    public transient String mediaResourceType;

    // ── Feature 1: Read Receipts ──────────────────────────
    /** sent | delivered | read */
    public String status;
    /** TICK ADVANCE #5: server timestamps for status transitions — set by
     *  MessageStatusSync (and the batched read-flush in ChatPresenceController).
     *  Nullable: absent for messages sent before this field existed. */
    public Long deliveredAt;
    public Long readAt;

    /**
     * GROUP TICK SYSTEM: per-member receipts for group messages — uid → server
     * timestamp when that member's device received (deliveredBy) / opened
     * (readBy) this message. 1:1 chats keep using the single status/
     * deliveredAt/readAt fields above since there's only one recipient;
     * groups need one timestamp per member so the shared `status` field can
     * only advance to "delivered"/"read" once EVERY other member has acked
     * (WhatsApp-style group ticks). See GroupMessageStatusSync.
     * Firebase path: groupMessages/{groupId}/{msgId}/deliveredBy|readBy/{uid}.
     */
    public Map<String, Long> deliveredBy;
    public Map<String, Long> readBy;

    // ── Feature 2: Reply / Quote ──────────────────────────
    public String replyToId;
    public String replyToText;
    public String replyToSenderName;
    public String replyToType;       // Added: type of original message
    public String replyToMediaUrl;   // Added: media URL of original (for thumbnail)
    // WhatsApp-level self-contained reply thumbnail: small Base64 JPEG embedded
    // directly in the message at send time (see StatusReplyBottomSheet#embedReplyThumbnail),
    // so the quote-box thumbnail keeps rendering even if the original status later
    // expires, gets deleted, or moves into a Highlight. Preferred over replyToMediaUrl
    // when present; replyToMediaUrl stays as a fallback for older messages.
    public String replyToThumbBase64;

    // ── Feature 3: Emoji Reactions ────────────────────────
    /** Map of uid → emoji.  Firebase path: messages/{id}/reactions/{uid} */
    public Map<String, String> reactions;

    // ── Feature 4: Message Editing ────────────────────────
    public Boolean edited;
    public Long    editedAt;
    /** Prior text versions, oldest first. Each entry: {"text":..,"editedAt":..}.
     *  Null/empty for never-edited messages. Current text always lives in
     *  {@link #text} — this list only holds what it WAS before each edit.
     *  Firebase path: messages/{id}/editHistory. Room: editHistoryJson
     *  (see EditHistoryJsonUtil for the List ↔ JSON-string conversion). */
    public java.util.List<Map<String, Object>> editHistory;

    // ── Feature 5: Delete for Everyone ───────────────────
    public Boolean deleted;

    // ── Feature 6: Forward ───────────────────────────────
    /** Display name of original sender if message was forwarded */
    public String forwardedFrom;

    // ── Feature 7: Starred ───────────────────────────────
    public Boolean starred;

    // ── Feature 8: Pinned ────────────────────────────────
    public Boolean pinned;


    // ── Feature: Reel Share (Instagram reel shared into chat) ────────────────
    /** Shared Instagram reel URL — set when type = "reel_share". */
    public String reelShareUrl;
    /** Instagram username of the reel creator — shown in the card header. */
    public String reelShareUsername;
    /** Caption/description of the reel — shown below the thumbnail. */
    public String reelShareCaption;
    /** Thumbnail URL for the reel card — may be blank if not available. */
    public String reelShareThumb;
    // WhatsApp-level fix (same rationale as replyToThumbBase64): a
    // self-contained small JPEG of the shared reel's thumbnail, embedded
    // as Base64 at write-time so the card keeps rendering even if the
    // original reel is later deleted or reelShareThumb's CDN link
    // changes. Preferred over reelShareThumb when present; reelShareThumb
    // stays as a fallback for older messages/clients.
    public String reelShareThumbBase64;
    /** Owner profile photo URL — shown as circular avatar in card header. */
    public String reelShareOwnerPhoto;

    // ── Feature 9: Reel Seen Bubble ──────────────────────────────
    /** Reel ID — set when type = "reel_seen". Used to open reel on tap. */
    public String reelId;
    /** Reel thumbnail URL — shown in the reel_seen bubble. */
    public String reelThumbUrl;
    // WhatsApp-level fix (same rationale as replyToThumbBase64 above): a
    // self-contained small JPEG of the watched reel's thumbnail, embedded
    // as Base64 at write-time so the bubble keeps rendering even if the
    // reel is later deleted/expired or reelThumbUrl's CDN link changes.
    // Preferred over reelThumbUrl when present; reelThumbUrl stays as a
    // fallback for older messages/clients.
    public String reelThumbBase64;
    /** UID of the reel's owner — set when type = "reel_seen". The bubble
     *  must render ONLY for this user (the person whose reel was watched),
     *  never for the viewer who watched it. See MessageAdapter /
     *  MessagePagingAdapter getItemViewType(). */
    public String reelOwnerUid;

    // ── Feature 10: Status Seen Bubble ───────────────────────────
    /** Status owner UID — passed to StatusViewerActivity to load their statuses. */
    public String statusOwnerUid;
    /** Status owner name — passed to StatusViewerActivity. */
    public String statusOwnerName;
    /** Status thumbnail URL — shown in the status_seen bubble (image/video statuses). */
    public String statusThumbUrl;
    // WhatsApp-level fix (same rationale as replyToThumbBase64 above): a
    // self-contained small JPEG of the seen status's thumbnail, embedded
    // as Base64 at write-time so the bubble keeps rendering even after the
    // status expires/gets deleted or statusThumbUrl's CDN link changes.
    // Preferred over statusThumbUrl when present; statusThumbUrl stays as
    // a fallback for older messages/clients.
    public String statusThumbBase64;

    // ── Group flag ───────────────────────────────────────
    /** True if this message belongs to a group chat */
    public boolean isGroup;

    // ── Broadcast flag ───────────────────────────────────
    /**
     * True when this message was delivered to the recipient as part of a
     * broadcast list (set by BroadcastDeliveryWorker). Recipients see a
     * 📢 indicator in ChatActivity so they know it is a broadcast.
     */
    public Boolean broadcast;

    // ── Feature 11: Disappearing Messages ────────────────────────────────
    /**
     * Epoch ms at which this message should auto-delete.
     * Set by sender = timestamp + disappearingMs from ChatPrivacyManager.
     * 0 or null = no expiry.
     */
    public Long expiresAt;

    // ── E2E Encryption (1:1 text only) ─────────────────────────────────────
    /**
     * Set by ChatActivity#doSendTextMessage() when E2EEncryptionManager
     * successfully encrypts the outgoing text. NOT serialized to Firebase
     * (@Exclude) — ChatMessageSender#firebasePushMessage() swaps this in for
     * {@link #text} for the duration of the actual network write, then
     * restores {@link #text} to plaintext so local Room storage / our own
     * bubble are never affected. Null when this message isn't (or couldn't
     * be) encrypted, in which case {@link #text} is sent as-is.
     */
    @Exclude
    public transient String e2eWireText;

    // ── Feature: Typing Font Style ────────────────────────────────────────
    /**
     * Font style ID used when this message was typed.
     * Maps to TypingStyleManager.STYLE_* constants (0–19).
     * 0 = Normal (default). Stored in Firebase & Room so receiver sees same style.
     */
    public int fontStyle;

    // ── Feature 12: Polls ─────────────────────────────────────────
    /** Set when type = "poll". The poll question text. */
    public String pollQuestion;
    /** Poll answer options, in display order. Firebase path: messages/{id}/pollOptions */
    public java.util.List<String> pollOptions;
    /** Map of uid → list of ticked option indices. A single-choice poll just
     *  keeps a one-element list per voter; a multi-choice poll (see
     *  {@link #pollMultiChoice}) can have several indices per voter. */
    public Map<String, java.util.List<Integer>> pollVotes;
    /** If true, voter identities + results are hidden until the poll creator reveals them. */
    public Boolean pollAnonymous;
    /** If true, voting is closed — no further votes accepted. */
    public Boolean pollClosed;
    /** Advanced polls: if true, voters may tick more than one option (checkbox
     *  style); if false/null, voting is single-choice (radio style, default). */
    public Boolean pollMultiChoice;


    // ── Feature 13: View Once / Secret Message ───────────────────────────
    /**
     * True if this message can be viewed only once.
     * Supported for type: text | image | video | audio | file.
     * Set by sender before push. Never mutated after send.
     */
    public Boolean viewOnce;

    /**
     * Current state of a view-once message lifecycle.
     * Values: "sent" | "opened" | "deleted"
     * See ChatViewOnceController.STATE_* constants.
     * Only meaningful when viewOnce == true.
     */
    public String viewOnceState;

    /**
     * Epoch ms when receiver first opened this view-once message.
     * Set server-side via ServerValue.TIMESTAMP for accuracy.
     * 0 / null = not yet opened.
     */
    public Long openedAt;

    /**
     * Feature 2 (Expiry timer): Unix timestamp (ms) after which the view-once message
     * auto-expires even if the receiver hasn't opened it.
     * 0 / null = no expiry (message stays until receiver opens it).
     */
    public Long viewOnceExpiresAt;

    // ── Feature: Multi Media ──────────────────────────────────────────────
    /** Set when type = "multi_media". Each entry has keys:
     *  "url" (CDN URL), "thumbUrl" (optional), "mediaType" ("image" or "video") */
    public java.util.List<java.util.Map<String, Object>> mediaItems;
    /** Optional caption attached to a multi_media message. */
    public String caption;

    // ── Feature: Contact Card Share ───────────────────────────────────────
    /** Set when type = "contact". Display name of the shared contact. */
    public String contactName;
    /** Phone number of the shared contact (E.164 or raw, as picked from device). */
    public String contactPhone;
    /** Optional secondary phone number, if the contact has more than one. */
    public String contactPhone2;
    /** Optional photo URI/URL of the shared contact (device content:// URI is NOT
     *  portable across devices, so this is best-effort — may be null). */
    public String contactPhotoUrl;

    // ── Feature: Voice Caption on Photo (image + attached voice note) ──────
    /**
     * Present only on 1:1 IMAGE messages that also carry a short voice note
     * (walkie-talkie style — recorded on MediaEditActivity's preview screen
     * via the same mic-hold gesture used for standalone voice messages).
     * {@link #type} stays "image" — this is deliberately just an optional
     * extra field on a normal image message (NOT a new msgType) so every
     * existing image code path (canvas rendering gate, forwarding, replies,
     * "📷 Photo" preview text, etc.) keeps working unchanged. Only
     * MessagePagingAdapter#isCanvasEligible() checks this field, to route
     * image+voice messages to the legacy View-based bubble (which has room
     * for the extra play-badge overlay) instead of the Canvas-only image path.
     * Null on every plain image message. See ChatMediaController#finishImageUploadSuccess.
     */
    public String voiceUrl;
    /** Duration of {@link #voiceUrl} in ms — shown on the play-badge pill. */
    public Long voiceDuration;
    /**
     * E2E key envelope for {@link #voiceUrl}, mirroring {@link #mediaKeyEnc}
     * but for the ATTACHED VOICE CLIP specifically — deliberately a
     * separate field, since {@link #mediaKeyEnc} belongs to the photo's
     * own envelope and is set/unset independently of whether a voice
     * caption is attached. Null means the voice clip at {@link #voiceUrl}
     * is plaintext (no E2E session with the partner at record time — see
     * ChatMediaController#uploadVoiceCaptionThenFinalize's fallback).
     */
    public String voiceKeyEnc;
    /**
     * v1247: real waveform of a standalone voice note (type "audio"): 28 chars, one per bar, each char a
     * 0..63 level from the VoiceWave alphabet. Null for picked audio files and for old messages - the bubble then
     * falls back to the old URL-seeded shape. Sent to Firebase (small, plaintext, carries no audio content).
     */
    public String wave;
    /** Local file path of a recorded-but-not-yet-uploaded voice caption, set
     *  by MediaEditActivity's mic button. Never sent to Firebase (@Exclude);
     *  ChatMediaController reads this once, after the image itself finishes
     *  uploading, to kick off the voice upload (see finishImageUploadSuccess). */
    @Exclude
    public transient String voiceLocalPath;

    // ── Feature: Location Share (pin-drop) ──────────────────────────────────
    /** Set when type = "location". Latitude of the shared point. */
    public Double locationLat;
    /** Longitude of the shared point. */
    public Double locationLng;
    /** Reverse-geocoded human readable address — may be null if geocoding failed. */
    public String locationAddress;

    public Message() {}

    /**
     * Fast structural equality — used by DiffUtil's areContentsTheSame().
     * Map fields (reactions, pollVotes) use their own equals() which iterates
     * entries; keeping this method here ensures the comparison happens once
     * per diff cycle, not scattered across anonymous DiffUtil callbacks.
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof Message)) return false;
        Message o = (Message) obj;
        // Fast-exit on the most commonly-changing field first
        if (!java.util.Objects.equals(status, o.status))       return false;
        if (!java.util.Objects.equals(mediaUrl, o.mediaUrl))   return false;
        if (!java.util.Objects.equals(text, o.text))           return false;
        if (!java.util.Objects.equals(type, o.type))           return false;
        if (!java.util.Objects.equals(messageId, o.messageId)) return false;
        if (!java.util.Objects.equals(id, o.id))               return false;
        if (!java.util.Objects.equals(edited, o.edited))       return false;
        if (!java.util.Objects.equals(deleted, o.deleted))     return false;
        if (!java.util.Objects.equals(starred, o.starred))     return false;
        if (!java.util.Objects.equals(pinned, o.pinned))       return false;
        if (!java.util.Objects.equals(pollClosed, o.pollClosed)) return false;
        // Expensive map comparisons last — only reached if scalar fields match
        if (!java.util.Objects.equals(reactions, o.reactions))  return false;
        if (!java.util.Objects.equals(pollVotes, o.pollVotes))  return false;
        return true;
    }

    @Override
    public int hashCode() {
        String key = (messageId != null ? messageId : (id != null ? id : "")) + status;
        return key.hashCode();
    }

    // ── Group Topics / Threads ───────────────────────────────────────────
    /** If non-null, this message belongs to the given topic thread. */
    public String topicId;
    /** Display name of the topic, cached for quick rendering without a lookup. */
    public String topicName;

    // ── Anonymous Posting ────────────────────────────────────────────────
    /**
     * True when a group member chose "Post anonymously".
     * When true, GroupChatActivity replaces senderName with "Anonymous"
     * and clears senderPhoto before pushing to Firebase.
     * The original senderId is still recorded (for admin audit) but is
     * never exposed in the UI when isAnonymous = true.
     */
    public boolean isAnonymous;
}
