package com.callx.app.models;
import com.google.firebase.database.Exclude;
public class User {
    public String uid;
    public String email;
    public String name;
    public String emoji;
    public String callxId;
    // Step 3/5: the real Instagram-style @handle (never the phone-derived
    // callxId) — matches Firebase's users/{uid}/username child by field
    // name, so getValue(User.class) auto-populates it like every other
    // plain field here.
    public String username;
    public String about;
    public String bio;           // Reel profile bio (short tagline)
    public String phone;         // Phone / WhatsApp number
    public String photoUrl;
    public String thumbUrl;      // 100×100 WebP — chat list / notification avatars
    /** Mirrors users/{uid}/avatarVersion — auto-populated by Firebase's
     *  reflection-based getValue(User.class) deserialization since the field
     *  name matches the Firebase child exactly. See AvatarUrlBuilder#build /
     *  buildResponsive (appends this as a cache-busting ?v= param) and
     *  AvatarVersionSyncManager (targeted live watch on this same child). */
    public long avatarVersion;
    public String fcmToken;
    public Long lastSeen;
    // WhatsApp style chat list metadata
    public String lastMessage;
    public Long lastMessageAt;
    public Long unread;
    // Chat-list v22: read receipts (ticks) + media label support.
    // lastMessageType   -> "text"/"image"/"video"/"audio"/"gif"/"sticker"/
    //                      "poll"/"contact"/"location"/"multi_media"/
    //                      "reel_share"/"document"/"file". Drives the
    //                      emoji label shown in the chat list row instead
    //                      of trusting free-text lastMessage for media.
    // lastMessageStatus -> "sent"/"delivered"/"read". Only rendered as
    //                      ticks when lastMessageSenderUid == the viewer's
    //                      own uid (i.e. the viewer sent it).
    // lastMessageSenderUid -> uid of whoever sent the last message.
    // lastMessageId     -> Firebase message key, used to target status
    //                      (delivered/read) updates at the correct row.
    public String lastMessageType;
    public String lastMessageStatus;
    public String lastMessageSenderUid;
    public String lastMessageId;
    // Latest emoji reaction on this 1:1 chat; shown only while newer than lastMessageAt.
    public String reactionPreview;
    public Long reactionAt;
    public String reactionMsgId;
    // Social links
    public String whatsapp;      // WhatsApp number or link
    public String instagram;     // Instagram handle or URL
    public String youtube;       // YouTube channel URL
    public String otherLink;     // Any other link (website, Twitter, etc.)
    // WhatsApp-level pin-to-top for the Chats tab (mirrors Group.localPinned).
    // Local-only — never written to/read from Firebase.
    @Exclude public boolean localPinned;
    // ── Unified Chats list: a group is shown as a User-shaped row ─────────
    // (uid = "g:" + groupId so it can never collide with a real user uid).
    // All of these are local/view-only — never read from or written to Firebase.
    @Exclude public boolean isGroup;
    @Exclude public String groupId;
    @Exclude public boolean localMuted;      // group mute (viewer's mutedBy entry)
    @Exclude public String lastSenderName;   // group: "who sent the last message"
    @Exclude public int memberCount;         // group: for the empty-preview fallback
    public User() {}
}
