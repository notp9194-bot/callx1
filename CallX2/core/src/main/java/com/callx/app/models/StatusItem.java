package com.callx.app.models;

import com.google.firebase.database.Exclude;
import com.google.firebase.database.IgnoreExtraProperties;
import java.util.*;

/**
 * StatusItem v25 — Full-featured status data model.
 *
 * Original fields: id, ownerUid, ownerName, ownerPhoto, type, text, caption,
 *   mediaUrl, thumbnailUrl, bgColor, fontStyle, textColor, timestamp,
 *   expiresAt, deleted, privacy, seenBy, reactions, viewCount.
 *
 * New fields added:
 *   reactions       — Map<viewerUid, emoji> (replaces old Map<uid, boolean>)
 *   viewDurations   — Map<viewerUid, durationMs>
 *   mentionNames    — Map<username, uid>
 *   privacyList     — List<String> (except/only UIDs)
 *   isCloseFriends  — boolean
 *   expiryHours     — int (1/3/6/12/24/48/72)
 *   isHighlighted   — boolean
 *   highlightAlbumId, highlightAlbumName
 *   isArchived      — boolean
 *   archivedAt      — Long
 *   forwardCount    — int
 *   gifUrl          — String
 *   stickerUrl      — String
 *   linkUrl/Title/Description/ImageUrl/Domain — link preview fields
 *   gradientColors  — List<String>
 *   textAlign       — "left"/"center"/"right"
 *   textSize        — float
 *   locationName, locationLat, locationLng
 *   bgColor2        — for gradient end
 *   durationSec     — video duration hint
 *   mediaWidth/Height
 *   caption
 *   closeFriendsOnly (deprecated → use isCloseFriends)
 */
@IgnoreExtraProperties
public class StatusItem {

    // ── Core identity ──────────────────────────────────────────────────
    public String  id;
    public String  ownerUid;
    public String  ownerName;
    public String  ownerPhoto;

    // ── Type ──────────────────────────────────────────────────────────
    /** "text", "image", "video", "link", "gif", "sticker", "reel_story", "reel_clip" */
    public String  type;

    // ── Content ───────────────────────────────────────────────────────
    public String  text;
    public String  caption;
    public String  mediaUrl;
    public String  thumbnailUrl;
    /** v557: ~25-byte ThumbHash (base64) of the media, shown as an instant blurred placeholder on the carousel card. */
    public String  thumbHash;
    public int     mediaWidth;
    public int     mediaHeight;
    public int     durationSec;      // video duration hint in seconds
    /** How long a photo/text status plays in the viewer (ms). 0 = default (5s). Videos use their own length. */
    public int     displayMs;

    // ── Text style ────────────────────────────────────────────────────
    public String  bgColor;          // hex, e.g. "#6200EE"
    public String  bgColor2;         // gradient end color (null = solid)
    public List<String> gradientColors; // multi-stop gradient
    public String  fontStyle;        // "default"/"bold"/"italic"/"handwriting"/"condensed"/"serif"
    public String  textColor;        // hex
    public float   textSize;         // sp, 0 = default
    public String  textAlign;        // "left"/"center"/"right"

    // ── Timing ────────────────────────────────────────────────────────
    public Long    timestamp;
    public Long    expiresAt;
    public int     expiryHours;      // 1/3/6/12/24/48/72 — default 24

    // ── Scheduling (v27) ─────────────────────────────────────────────
    /** > 0 if this status is scheduled for future auto-publish; 0 once live. */
    public long    scheduledAt;

    // ── State ────────────────────────────────────────────────────────
    public Boolean deleted;

    // ── Privacy ───────────────────────────────────────────────────────
    /** "everyone"/"contacts"/"except"/"only"/"close_friends" */
    public String       privacy;
    public List<String> privacyList;     // UIDs for except/only
    public boolean      isCloseFriends;  // post to close friends only

    // ── Seen / reactions / analytics ─────────────────────────────────
    /** seenBy: Map<viewerUid, timestampMs> */
    public Map<String, Long>    seenBy;
    /** reactions: Map<viewerUid, emoji> e.g. "❤️","😂","🔥" */
    public Map<String, String>  reactions;
    /** viewDurations: Map<viewerUid, durationMs> */
    public Map<String, Long>    viewDurations;
    /**
     * replies: Map<pushId, ReplyPreview> — public copy of every text reply this
     * status has received (see FirebaseUtils#getStatusRepliesRef). A pushId key
     * (not viewerUid) is used, unlike reactions/seenBy, since one viewer can send
     * several separate comments and Instagram-style each one should be kept, not
     * overwritten by the next.
     */
    public Map<String, ReplyPreview> replies;

    /** One replier's public comment preview on this status. */
    @IgnoreExtraProperties
    public static class ReplyPreview {
        public String uid;
        public String name;
        public String avatarUrl;
        public String text;
        public Long   timestamp;
        public ReplyPreview() {}
        public ReplyPreview(String uid, String name, String avatarUrl, String text, Long timestamp) {
            this.uid = uid; this.name = name; this.avatarUrl = avatarUrl;
            this.text = text; this.timestamp = timestamp;
        }
    }

    /** Most recent reply (by timestamp), or null if none — drives the owner-only
     *  bottom-left "who just commented" overlay in StatusViewerActivity. */
    @Exclude
    public ReplyPreview getLatestReply() {
        if (replies == null || replies.isEmpty()) return null;
        ReplyPreview latest = null;
        for (ReplyPreview r : replies.values()) {
            if (r == null) continue;
            long ts = r.timestamp != null ? r.timestamp : 0;
            long bestTs = latest != null && latest.timestamp != null ? latest.timestamp : -1;
            if (latest == null || ts > bestTs) latest = r;
        }
        return latest;
    }

    // ── Mentions ──────────────────────────────────────────────────────
    /** mentionNames: Map<username, uid> */
    public Map<String, String>  mentionNames;

    // ── Highlights / Archive ─────────────────────────────────────────
    public boolean isHighlighted;
    /** Most-recently-added-to album — kept for backward compat / quick display. */
    public String  highlightAlbumId;
    public String  highlightAlbumName;
    /** All albums (Instagram-style: a status can live in multiple highlight albums).
     *  Map<albumId, true> — Firebase-friendly instead of a List (no read-modify-write races
     *  when adding/removing a single album membership). */
    public Map<String, Boolean> highlightAlbumIds;
    public boolean isArchived;
    public Long    archivedAt;

    // ── Stats ─────────────────────────────────────────────────────────
    public int forwardCount;

    // ── GIF / Sticker ─────────────────────────────────────────────────
    public String gifUrl;
    public String stickerUrl;

    // ── Interactive stickers (v26) ─────────────────────────────────────
    /** JSON array of all interactive sticker configs added to this status.
     *  Format: [{"type":"music","song":"..."},{"type":"countdown",...},...]
     *  Each element is a sticker produced by StatusStickerPickerSheet. */
    public String stickersJson;

    /** v738: photo-slot template (JSON {v,slots:[{base}|{cx,cy,w,h,rot}]}); set when the poster tapped "Make template". */
    public String templateJson;
    /** v740: set on a status made FROM a template — who/what it came from ("Template by @name"). */
    public String templateFromUid, templateFromId, templateFromName;
    /** v750: slot geometry (a copy of the template's templateJson, ≤ 8000 chars) kept on a status made FROM a template so the viewer can play the box-by-box reveal. Never makes the status a usable template. */
    public String templateLayoutJson;

    // ── Link preview ──────────────────────────────────────────────────
    public String linkUrl;
    public String linkTitle;
    public String linkDescription;
    public String linkImageUrl;
    public String linkDomain;

    // ── Location ──────────────────────────────────────────────────────
    public String locationName;
    public double locationLat;
    public double locationLng;

    // ── Legacy / Deprecated (keep for backward compat) ────────────────
    /** @deprecated use isCloseFriends */
    @Deprecated public boolean closeFriendsOnly;

    // ── Computed helpers (excluded from Firebase) ─────────────────────

    @Exclude
    public int getViewCount() {
        return seenBy != null ? seenBy.size() : 0;
    }

    @Exclude
    public double getAvgViewDurationSec() {
        if (viewDurations == null || viewDurations.isEmpty()) return 0;
        long sum = 0;
        for (long d : viewDurations.values()) sum += d;
        return (double) sum / viewDurations.size() / 1000.0;
    }

    @Exclude
    public boolean hasReaction(String uid) {
        return uid != null && reactions != null && reactions.containsKey(uid);
    }

    @Exclude
    public String getReaction(String uid) {
        if (uid == null || reactions == null) return null;
        return reactions.get(uid);
    }

    @Exclude
    public int getReactionCount(String emoji) {
        if (emoji == null || reactions == null) return 0;
        int count = 0;
        for (String e : reactions.values()) if (emoji.equals(e)) count++;
        return count;
    }

    @Exclude
    public int getTotalReactionCount() {
        return reactions != null ? reactions.size() : 0;
    }

    /** WhatsApp-style default lifetime: a status with no explicit expiry still dies 24h after posting. */
    public static final long DEFAULT_TTL_MS = 24L * 3_600_000L;

    /**
     * Single source of truth for "when does this status die".
     * expiresAt if set (> 0), else timestamp + 24h. A status with neither is treated as
     * already expired (fail closed) — null must never mean "lives forever".
     */
    @Exclude
    public long effectiveExpiry() {
        return effectiveExpiry(expiresAt, timestamp);
    }

    /** Same rule for raw Firebase values (snapshots that are not parsed into a StatusItem). */
    public static long effectiveExpiry(Long expiresAt, Long timestamp) {
        if (expiresAt != null && expiresAt > 0) return expiresAt;
        if (timestamp != null && timestamp > 0) return timestamp + DEFAULT_TTL_MS;
        return 0L;
    }

    /** Live = not deleted and not past effectiveExpiry(). Use this everywhere instead of raw expiresAt checks. */
    @Exclude
    public boolean isLive(long now) {
        return !Boolean.TRUE.equals(deleted) && now < effectiveExpiry();
    }

    /** Audience rule (only / except / close friends). Same as the server's statusFeedVisibleTo. */
    @Exclude
    public boolean isVisibleTo(String viewerUid) {
        if (viewerUid != null && viewerUid.equals(ownerUid)) return true;
        if ("only".equals(privacy)) return privacyList != null && privacyList.contains(viewerUid);
        if ("except".equals(privacy)) return privacyList == null || !privacyList.contains(viewerUid);
        if (isCloseFriends) return privacyList != null && privacyList.contains(viewerUid);
        if ("contacts".equals(privacy) && privacyList != null && !privacyList.isEmpty())
            return privacyList.contains(viewerUid);
        return true;
    }

    /** Null-safe static form of {@link #isLive(long)}. */
    @Exclude
    public static boolean isLive(StatusItem s, long now) {
        return s != null && s.isLive(now);
    }

    /** Human-readable expiry label: "Expires in 2h", "Expired", etc. */
    @Exclude
    public String getExpiryLabel() {
        long diff = effectiveExpiry() - System.currentTimeMillis();
        if (diff <= 0) return "Expired";
        long hours = diff / 3_600_000L;
        long mins  = (diff % 3_600_000L) / 60_000L;
        if (hours >= 24) return "Expires in " + (hours / 24) + "d";
        if (hours >= 1)  return "Expires in " + hours + "h";
        return "Expires in " + mins + "m";
    }

    // ── Story Reshare fields ────────────────────────────────────────────────
    /** "reel", "post", or "channel_post" — what content was reshared */
    public String resharedFromType       = "";
    /** ID of the original reel/post that was reshared */
    public String resharedFromId         = "";
    /** UID of the original content creator */
    public String resharedFromOwnerUid   = "";
    /** Display name of the original creator */
    public String resharedFromOwnerName  = "";
    /** Avatar URL of the original creator */
    public String resharedFromOwnerAvatar= "";
    /** @username of the original owner (resharedFromOwnerName is the display name). Empty on older reshares. */
    public String resharedFromOwnerUsername = "";
    /** Chain repost (A -> B -> C): who the repost was taken FROM directly (B). Empty for a first-level repost. */
    public String resharedViaUid  = "";
    public String resharedViaName = "";
    /** Thumbnail URL of the original content for the card sticker */
    public String resharedThumbnailUrl   = "";
    /** Reel the status was made from (reel_story / reel_clip) — lets the viewer resolve the reel owner for old rows. */
    public String reelId                 = "";
    /** Old reel_clip rows (ReelShareToStory) stored only videoUrl — the viewer plays it as mediaUrl. */
    public String videoUrl               = "";
    /** Attribution text e.g. "Originally posted by @username" */
    public String attribution            = "";
    /** Text overlay typed by the resharer on top of story background */
    public String stickerText            = "";
    /** Relative X position of the card sticker (0.0–1.0 fraction of width) */
    public float  cardStickerX           = 0.1f;
    /** Relative Y position of the card sticker (0.0–1.0 fraction of height) */
    public float  cardStickerY           = 0.35f;
    /** Background hex color chosen for a text/card-style reshare story */
    public String reshareBackgroundColor = "";
    /**
     * "video" or "image" — the ORIGINAL content's real media type, set by
     * StoryReshareActivity at repost time. Needed because a reshare's own
     * "type" is always "status_reshare"/"reel_reshare"/etc regardless of
     * whether the underlying media is a photo or a video, so the viewer
     * can't tell from "type" alone whether to open an ExoPlayer or an
     * ImageView for s.mediaUrl. Empty for reshares created before this
     * field existed — viewer falls back to a URL-extension guess for those.
     */
    public String resharedMediaType = "";

    // ── Status Repost / Allow-Sharing ──────────────────────────────────────
    /**
     * When true (default), viewers may repost this status to their own story.
     * Owner sets this toggle in NewStatusActivity before posting.
     * Mirrors WhatsApp's "Allow sharing" status privacy option.
     */
    public boolean allowSharing = true;

    // ── Story level-stabilizer (per-story creator control) ──────────────────
    /**
     * When true, viewers see THIS specific story with the level-stabilizer
     * active (StorySpinViewController counter-rotates the media so it stays
     * level as the viewer's phone rolls). OPT-IN, default false: the owner
     * must explicitly flip this toggle in NewStatusActivity before posting
     * for that one story. Every other story from this owner, and this
     * story's own entry in Highlights once saved there, stay off — see
     * StatusViewerActivity#startSpinViewIfAllowed(), which additionally
     * forces this off whenever isHighlightMode is true regardless of what
     * this flag says.
     */
    public boolean stabilizerEnabled = false;

    // ── Custom avatar ring color (mirrors the Highlights ring-color-picker) ──
    /**
     * Optional custom ring color/mode for THIS status, picked in
     * NewStatusActivity via HighlightRingColorPickerBottomSheet — same sheet
     * used for highlight albums. When set, viewers see this color as the
     * ring around the owner's avatar on the status-tab card instead of the
     * default seen/unseen ring. Empty string ("") = use the default ring.
     */
    public String ringColor = "";
    /** {@link com.callx.app.utils.HighlightRingDrawable#MODE_SOLID} or
     *  {@link com.callx.app.utils.HighlightRingDrawable#MODE_DOMINANT};
     *  only meaningful when ringColor is non-empty. */
    public String ringMode = "";

    /** Convert to Firebase Map (preserves all fields, excludes nulls). */
    @Exclude
    public Map<String, Object> toMap() {
        Map<String, Object> m = new HashMap<>();
        if (id != null)               m.put("id", id);
        if (ownerUid != null)         m.put("ownerUid", ownerUid);
        if (ownerName != null)        m.put("ownerName", ownerName);
        if (ownerPhoto != null)       m.put("ownerPhoto", ownerPhoto);
        if (type != null)             m.put("type", type);
        if (text != null)             m.put("text", text);
        if (caption != null)          m.put("caption", caption);
        if (mediaUrl != null)         m.put("mediaUrl", mediaUrl);
        if (thumbnailUrl != null)     m.put("thumbnailUrl", thumbnailUrl);
        if (thumbHash != null)        m.put("thumbHash", thumbHash);
        if (mediaWidth != 0)          m.put("mediaWidth", mediaWidth);
        if (mediaHeight != 0)         m.put("mediaHeight", mediaHeight);
        if (durationSec != 0)         m.put("durationSec", durationSec);
        if (displayMs > 0)            m.put("displayMs", displayMs);
        if (bgColor != null)          m.put("bgColor", bgColor);
        if (bgColor2 != null)         m.put("bgColor2", bgColor2);
        if (gradientColors != null)   m.put("gradientColors", gradientColors);
        if (fontStyle != null)        m.put("fontStyle", fontStyle);
        if (textColor != null)        m.put("textColor", textColor);
        if (textSize != 0)            m.put("textSize", textSize);
        if (textAlign != null)        m.put("textAlign", textAlign);
        if (timestamp != null)        m.put("timestamp", timestamp);
        if (expiresAt != null)        m.put("expiresAt", expiresAt);
        if (expiryHours != 0)         m.put("expiryHours", expiryHours);
        if (scheduledAt != 0)         m.put("scheduledAt", scheduledAt);
        if (deleted != null)          m.put("deleted", deleted);
        if (privacy != null)          m.put("privacy", privacy);
        if (privacyList != null)      m.put("privacyList", privacyList);
        m.put("isCloseFriends",       isCloseFriends);
        if (seenBy != null)           m.put("seenBy", seenBy);
        if (reactions != null)        m.put("reactions", reactions);
        if (viewDurations != null)    m.put("viewDurations", viewDurations);
        if (replies != null)          m.put("replies", replies);
        if (mentionNames != null)     m.put("mentionNames", mentionNames);
        m.put("isHighlighted",        isHighlighted);
        if (highlightAlbumId != null) m.put("highlightAlbumId", highlightAlbumId);
        if (highlightAlbumName != null) m.put("highlightAlbumName", highlightAlbumName);
        if (highlightAlbumIds != null) m.put("highlightAlbumIds", highlightAlbumIds);
        m.put("isArchived",           isArchived);
        if (archivedAt != null)       m.put("archivedAt", archivedAt);
        if (forwardCount != 0)        m.put("forwardCount", forwardCount);
        if (gifUrl != null)           m.put("gifUrl", gifUrl);
        if (stickerUrl != null)       m.put("stickerUrl", stickerUrl);
        if (stickersJson != null && !stickersJson.isEmpty()) m.put("stickersJson", stickersJson);
        if (templateJson != null && !templateJson.isEmpty()) m.put("templateJson", templateJson);
        if (templateFromUid != null && !templateFromUid.isEmpty() && templateFromId != null && !templateFromId.isEmpty()) {
            m.put("templateFromUid", templateFromUid); m.put("templateFromId", templateFromId);
            if (templateFromName != null) m.put("templateFromName", com.callx.app.utils.StatusTemplateUses.capName(templateFromName));
        }
        if (templateLayoutJson != null && !templateLayoutJson.isEmpty()
                && templateLayoutJson.length() <= com.callx.app.utils.StatusTemplateUses.MAX_LAYOUT_JSON)
            m.put("templateLayoutJson", templateLayoutJson);
        if (linkUrl != null)          m.put("linkUrl", linkUrl);
        if (linkTitle != null)        m.put("linkTitle", linkTitle);
        if (linkDescription != null)  m.put("linkDescription", linkDescription);
        if (linkImageUrl != null)     m.put("linkImageUrl", linkImageUrl);
        if (linkDomain != null)       m.put("linkDomain", linkDomain);
        if (locationName != null)     m.put("locationName", locationName);
        if (locationLat != 0)         m.put("locationLat", locationLat);
        if (locationLng != 0)         m.put("locationLng", locationLng);
        m.put("allowSharing",         allowSharing);
        m.put("stabilizerEnabled",    stabilizerEnabled);
        if (ringColor != null && !ringColor.isEmpty()) m.put("ringColor", ringColor);
        if (ringMode  != null && !ringMode.isEmpty())  m.put("ringMode",  ringMode);
        // Reshare fields (only written when non-empty)
        if (resharedFromType != null && !resharedFromType.isEmpty())
            m.put("resharedFromType", resharedFromType);
        if (resharedFromId != null && !resharedFromId.isEmpty())
            m.put("resharedFromId", resharedFromId);
        if (reelId != null && !reelId.isEmpty())
            m.put("reelId", reelId);
        if (resharedFromOwnerUid != null && !resharedFromOwnerUid.isEmpty())
            m.put("resharedFromOwnerUid", resharedFromOwnerUid);
        if (resharedFromOwnerName != null && !resharedFromOwnerName.isEmpty())
            m.put("resharedFromOwnerName", resharedFromOwnerName);
        if (resharedFromOwnerAvatar != null && !resharedFromOwnerAvatar.isEmpty())
            m.put("resharedFromOwnerAvatar", resharedFromOwnerAvatar);
        if (resharedFromOwnerUsername != null && !resharedFromOwnerUsername.isEmpty())
            m.put("resharedFromOwnerUsername", resharedFromOwnerUsername);
        if (resharedViaUid != null && !resharedViaUid.isEmpty())
            m.put("resharedViaUid", resharedViaUid);
        if (resharedViaName != null && !resharedViaName.isEmpty())
            m.put("resharedViaName", resharedViaName);
        if (resharedThumbnailUrl != null && !resharedThumbnailUrl.isEmpty())
            m.put("resharedThumbnailUrl", resharedThumbnailUrl);
        if (attribution != null && !attribution.isEmpty())
            m.put("attribution", attribution);
        if (stickerText != null && !stickerText.isEmpty())
            m.put("stickerText", stickerText);
        if (cardStickerX != 0.1f) m.put("cardStickerX", cardStickerX);
        if (cardStickerY != 0.35f) m.put("cardStickerY", cardStickerY);
        if (reshareBackgroundColor != null && !reshareBackgroundColor.isEmpty())
            m.put("reshareBackgroundColor", reshareBackgroundColor);
        if (resharedMediaType != null && !resharedMediaType.isEmpty())
            m.put("resharedMediaType", resharedMediaType);
        return m;
    }
}
