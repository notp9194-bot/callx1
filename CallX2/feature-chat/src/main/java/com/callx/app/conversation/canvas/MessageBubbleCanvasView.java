package com.callx.app.conversation.canvas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.chat.util.MarkdownFormatter;
import com.callx.app.utils.ChatThemeManager;

/**
 * MessageBubbleCanvasView — Phase 1 of the Telegram-style rendering rewrite.
 *
 * WHY THIS EXISTS
 * ────────────────
 * Every item_message_sent/received.xml bind currently pays Android's normal
 * View cost even after all the RecyclerView-level tuning (Paging3, DiffUtil,
 * RecycledViewPool, item-view cache, prefetch, etc.):
 *   • inflate (first bind of a fresh holder)
 *   • measure + layout of the whole ConstraintLayout > LinearLayout(bubble)
 *     > TextView/TextView(footer) subtree, on every single bind
 *   • a TextView draw path (its own internal layout cache, but still a full
 *     View in the hierarchy with its own dispatch overhead)
 *
 * Telegram's message list never pays any of that: a message row is ONE
 * custom View whose onDraw() paints the bubble background, the message
 * text (via a plain StaticLayout — no child TextView at all), and the
 * timestamp/tick directly onto the Canvas. There is nothing to inflate and
 * nothing to measure-and-layout for the two most expensive parts (the bubble
 * shape and the text block) — they're computed once in onMeasure() and then
 * just drawn.
 *
 * SCOPE OF THIS FILE
 * ──────────────────
 * This view handles:
 *   • plain-text bubbles — sender's own text + timestamp + read/delivered tick
 *   • the reply-preview strip (quoted sender name + quoted text + optional
 *     thumbnail, matching ll_reply_preview in item_message_sent/received.xml)
 *   • a single fixed-size (180dp square) IMAGE bubble with optional caption,
 *     matching iv_image in item_message_sent/received.xml — rounded corners,
 *     centerCrop-equivalent scaling, optional caption text below the image,
 *     and (for captionless images) a translucent timestamp/tick pill
 *     overlaid on the image itself, WhatsApp-style.
 *   • a multi-image/video grid (bindMediaGroup, both SENT and RECEIVED) —
 *     mirrors MediaGroupLayoutHelper's 1/2/3/4/5-9/10+ layout rules, video
 *     play-icon + duration badge, "+N" overflow on the last cell, and (when
 *     captioned) a Telegram-style caption row BELOW the grid — never an
 *     overlay on the images — followed by a normal text-bubble
 *     timestamp/tick footer; captionless groups keep the translucent
 *     corner pill instead. See isCanvasEligible() in MessagePagingAdapter
 *     for exactly what qualifies
 *     (plain image/video cells only, no per-item captions).
 *   • for RECEIVED groups specifically: the same manual download-gate
 *     treatment as MediaGroupLayoutHelper's old grid — a full-grid dim
 *     scrim + centered "Download N photos" pill while any image cell is
 *     still un-cached (setGroupDownloadGate), and a small per-cell
 *     dim+icon badge for an individual cell's in-flight download
 *     (setGroupCellDownloading/markGroupCellDownloaded) once the master
 *     pill has been dismissed. Video cells never gate (they stream
 *     directly, same precedent as the old helper).
 *   • a reaction badge (setReactions/clearReactions) — mirrors ll_reactions/
 *     tv_reactions: plain-emoji text floating over the bubble's bottom-end
 *     corner, no background box. Works alongside any of the modes above.
 *   • a pinned label (setPinned) — "📌 Pinned" text above the bubble's
 *     top-end corner, works for sent and received alike.
 *   • a group-chat sender-name row (setGroupSender/clearGroupSender) —
 *     mirrors tv_sender_name (11sp bold, brand_primary) above the bubble's
 *     top-start corner, received messages only. The sender AVATAR
 *     (iv_sender_avatar) is NOT modeled — it's dead markup in the legacy
 *     layout too, never actually bound anywhere. This same row is also
 *     used for the 📢 broadcast badge (either "📢 Broadcast" in a 1:1
 *     chat, or a "📢 " prefix on the group sender name) — the caller
 *     (MessagePagingAdapter) composes whichever string applies and passes
 *     it through setGroupSender(), same as the legacy tv_sender_name path.
 *   • a forwarded-message label (setForwardedFrom/clearForwarded) — mirrors
 *     tv_forwarded ("↪ Forwarded from X", 11sp italic, #888888), stacked
 *     directly below the pinned-label/group-sender row, same corner.
 *   • a deleted-message placeholder (setDeletedStyle) — once the caller
 *     substitutes "This message was deleted"/"You deleted this message"
 *     as the bind() text, this switches the text paint italic + 60% alpha
 *     to match bindMessage()'s tvMessage.setAlpha(0.6f) treatment.
 *   • a disappearing-message countdown (setExpiryText/clearExpiry) — mirrors
 *     tv_expiry ("⏳ mm:ss", 9sp, gold) inside the footer row, just before
 *     the timestamp. The caller re-calls this once a second via the shared
 *     ExpiryTickManager, same cadence as the legacy TextView path.
 *
 * It intentionally does NOT (yet) handle:
 *   • audio/file cells inside a media group, or per-item captions
 *   • GIF, file, or poll bubbles (contact and location are now modeled — see below)
 *   • long-press action menu (long-press itself is wired — see
 *     OnBubbleClickListener.onBubbleLongClick — the menu it opens is the
 *     caller's job)
 *
 * It DOES now also handle:
 *   • a live download-progress overlay for a RECEIVED single-image bubble
 *     not yet cached locally — setMediaDownloadGate()/setMediaDownloadProgress()
 *     draw a dim scrim + centered pill (idle "⬇ <label>" or a real
 *     spinner/percentage ring while in flight), mirroring the legacy
 *     fl_download_overlay/pb_download_spinner treatment. The same live
 *     ring (drawProgressRing) also now drives the media-GROUP per-cell
 *     badge (setGroupCellProgress) instead of the old static partial-arc.
 *   • swipe-to-reply gesture — a horizontal drag past a threshold reveals a
 *     reply glyph and reports the gesture back via
 *     OnBubbleClickListener.onSwipeToReply(), same trigger point as a
 *     long-press → "Reply" menu action, just via a gesture instead.
 *   • a reel-share card (bindReelShare) — mirrors layout_msg_reel_share.xml
 *     exactly: a bubbleless 165×293dp (9:16) Instagram-style card (no chat-bubble
 *     background at all — the only mode this view has that skips
 *     bubbleDrawable entirely), with an avatar+username header over a top
 *     gradient, a centered play glyph, a caption + "⬡ Reels" label over a
 *     bottom gradient, and the usual timestamp/tick pill in the bottom-end
 *     corner (always shown here, unlike the image bubble's caption-gated
 *     version). Tapping anywhere on the card fires onImageClick(), same as
 *     the legacy ll_reel_share click listener.
 *   • a single "video" message (bindVideo) — reuses bindMedia()'s exact
 *     180dp-square slot/mediaRect/footer-pill machinery, just with a
 *     play-circle+triangle glyph centered on the thumbnail and a duration
 *     badge in the bottom-left corner (drawVideoPlayOverlay), mirroring
 *     the legacy fl_video/iv_video_thumb bubble. Supports a caption below
 *     the thumbnail same as a single image does. Tapping the thumbnail
 *     fires onImageClick(), same trigger point as tapping an image bubble.
 *   • a link-preview card (setLinkPreview/setLinkPreviewThumbBitmap/
 *     clearLinkPreview) — mirrors layout_msg_link_preview.xml
 *     (stub_link_preview): optional OG-image thumbnail, domain label,
 *     and bold 2-line title, stacked below the message text. Only
 *     meaningful for the plain-text bind() mode. Tapping the card fires
 *     onLinkClick(url), same as the legacy ll_link_preview click
 *     listener that opens the URL in a browser.
 *   • a contact-share card (bindContact) — mirrors item_msg_contact.xml:
 *     a bubbleless 165dp-wide card, circular avatar (or ic_person
 *     placeholder) + name/phone on a dark #1C1C1E top section, a thin
 *     divider, and a "View Contact" action row below. No timestamp/tick
 *     footer at all (the legacy layout has none for this type). Only the
 *     "View Contact" row is tappable (onContactViewClick()) — the rest of
 *     the card has no click listener in the legacy path either, just
 *     long-press for the action sheet, same as every other mode here.
 *   • a location-share card (bindLocation) — mirrors item_msg_location.xml:
 *     a bubbleless 165dp-wide card, same shape family as the contact card —
 *     a purple map-thumbnail header (Google Static Maps bitmap if supplied,
 *     else a placeholder pin drawn straight on the Canvas), a translucent
 *     purple address strip (up to 2 lines), and an "Open in Maps" action
 *     row. No timestamp/tick footer at all (matches item_msg_location.xml
 *     having none). Only the "Open in Maps" row is tappable
 *     (onLocationOpenMapsClick()) — same precedent as bindContact()'s
 *     "View Contact" row.
 *
 * Those all still render through the existing item_message_sent/received.xml
 * + MessagePagingAdapter path.
 *
 * HOW TO WIRE THIS IN
 * ────────────────────
 * This class is intentionally standalone (not yet plugged into
 * MessagePagingAdapter). To use it for a message, MessagePagingAdapter would
 * need a new view-type branch that, for messages whose shape this view
 * covers (plain text or single-image, with or without a reply, no
 * forward/pin/reactions/multi-image/video/etc.), inflates/reuses a
 * MessageBubbleCanvasView instead of item_message_sent/received.xml, and
 * falls back to the existing ViewHolder path for every other message shape.
 * Per bind: call bind(...) OR bindMedia(...) first (whichever matches the
 * message), then EITHER setReply(sender, text, thumb) for replies OR
 * clearReply() for non-replies — always call one of the two, every bind,
 * since this view is reused across scroll and a recycled instance still
 * holds whatever state the previous message left in it. For images loaded
 * asynchronously (Glide), call setMediaBitmap(bitmap) once decoded instead
 * of a full rebind.
 * That branch is the next real step — ask when ready and it can be added
 * as its own reviewable change.
 */
public class MessageBubbleCanvasView extends View {

    // PERF/UX (EmojiCompat): process MarkdownFormatter's output through
    // EmojiCompat so emoji clusters get replaced with EmojiSpans (bitmap
    // glyphs) before StaticLayout ever measures/breaks the text — same
    // result Telegram/WhatsApp get from their own bitmap emoji fonts:
    // identical look across OEMs, and no per-cluster system-font-fallback
    // shaping cost during layout.
    //
    // EmojiCompat.get() throws IllegalStateException if the library's
    // androidx.startup Initializer hasn't finished configuring yet (e.g.
    // very first frames right after process start, or if Play
    // Services/the font provider is unavailable and it never finishes) —
    // caught here so every call site below stays crash-proof and just
    // falls back to plain system-rendered emoji for that bind; later
    // binds pick it up correctly once EmojiCompat becomes ready.
    static CharSequence applyEmojiCompat(CharSequence text) {
        try {
            androidx.emoji2.text.EmojiCompat emojiCompat = androidx.emoji2.text.EmojiCompat.get();
            if (emojiCompat.getLoadState() == androidx.emoji2.text.EmojiCompat.LOAD_STATE_SUCCEEDED) {
                return emojiCompat.process(text);
            }
        } catch (IllegalStateException notReadyYet) {
            // EmojiCompat not configured yet (or ever) — fall through.
        }
        return text;
    }

    // v425 PERF: Markdown->Spannable + EmojiCompat.process() used to re-run on
    // EVERY bind of every text / image-caption / album-caption bubble — i.e.
    // for every visible row on each chat open, and again on every scroll
    // rebind. The result is a pure function of the raw string, and consumers
    // (StaticLayout.Builder) only read it, so a small LRU is safe. Only cached
    // once EmojiCompat has actually finished loading — a pre-ready fallback
    // (plain text) must never get frozen into the cache.
    private static final android.util.LruCache<String, CharSequence> BODY_SPAN_CACHE =
            new android.util.LruCache<>(heapScaledEntries(256, 1024));
    private static final int BODY_SPAN_CACHE_MAX_LEN = 2000;
    /** v829: markdown-only results (EmojiCompat not ready yet, i.e. chat opened right after cold start).
     *  Avoids re-running MarkdownFormatter per bind; emoji pass is applied on top once EmojiCompat loads. */
    private static final android.util.LruCache<String, CharSequence> BODY_MD_CACHE =
            new android.util.LruCache<>(heapScaledEntries(256, 1024));

    /** PERF: entry-count LRU sizing scaled to the VM heap (maxMemory/ (1MB*4) entries),
     *  clamped to [min, max] so low-RAM devices keep the old size and big-heap devices get more hits. */
    static int heapScaledEntries(int min, int max) {
        long heapMb = Runtime.getRuntime().maxMemory() >> 20;
        long n = heapMb * 4L;   // 256MB heap -> 1024
        return (int) Math.max(min, Math.min(max, n));
    }

    static CharSequence formatBody(String raw) {
        if (raw == null || raw.isEmpty()) return raw == null ? "" : raw;
        final boolean cacheable = raw.length() <= BODY_SPAN_CACHE_MAX_LEN;
        if (cacheable) {
            CharSequence hit = BODY_SPAN_CACHE.get(raw);
            if (hit != null) return hit;
        }
        CharSequence md = cacheable ? BODY_MD_CACHE.get(raw) : null;
        if (md == null) {
            md = MarkdownFormatter.format(raw);
            if (cacheable && md != null) BODY_MD_CACHE.put(raw, md);
        }
        CharSequence out = md;
        boolean emojiReady = false;
        try {
            androidx.emoji2.text.EmojiCompat ec = androidx.emoji2.text.EmojiCompat.get();
            if (ec.getLoadState() == androidx.emoji2.text.EmojiCompat.LOAD_STATE_SUCCEEDED) {
                out = ec.process(md);
                emojiReady = true;
            }
        } catch (IllegalStateException notReadyYet) {
            // EmojiCompat not configured yet — plain text this bind, uncached.
        }
        if (cacheable && emojiReady && out != null) BODY_SPAN_CACHE.put(raw, out);
        return out;
    }

    // v1452: 12 -> 8. At ~32dp for a one-line bubble 12dp read as a pill; 8dp keeps it soft but clearly a rounded rect
    // (draw cost is independent of the radius: single drawRoundRect). Media/album corners are decoupled (MEDIA_CORNER_RADIUS_DP).
    static final float CORNER_RADIUS_DP = 16f;
    static final float TAIL_RADIUS_DP    = 4f;
    static final float H_PADDING_DP      = 10f;
    // TELEGRAM-STYLE COMPACT PASS: was 8f. Telegram's bubble text padding
    // reads tighter/denser than WhatsApp's — smaller per-bubble height means
    // more messages fit in the same viewport, so scrolling covers more
    // content per frame's worth of layout/bind work (fewer bind calls per
    // screenful during a fling). Kept modest (8→6) so tap targets and text
    // legibility aren't hurt.
    static final float V_PADDING_DP      = 7f;
    static final float FOOTER_BOTTOM_GAP_DP = 7f; // time baseline above bubble bottom, same in every bubble
    static final float TEXT_SIZE_SP      = 14.5f;
    /** Message body weight 350 (slightly lighter than Regular). Every body-text paint must use this. */
    static final Typeface BODY_FACE = android.os.Build.VERSION.SDK_INT >= 28
            ? Typeface.create(Typeface.DEFAULT, 350, false)
            : Typeface.DEFAULT;

    // ── Read-more / Read-less collapse feature ───────────────────────────
    // Messages longer than MAX_COLLAPSED_LINES are truncated with an
    // ellipsis and a tappable "Read more ▼" link at the bottom of the
    // bubble — mirrors WhatsApp's long-message collapse behaviour.
    static final int   MAX_COLLAPSED_LINES      = 10;
    static final float READ_MORE_ROW_HEIGHT_DP  = 22f;
    static final float READ_MORE_TEXT_SP        = 13f;
    static final float FOOTER_GAP_DP     = 4f;
    static final float FOOTER_TEXT_SP    = 12f;
    /** Inline footer (time+tick) drops this far below the last text baseline. Draw-only: bubble measure/size untouched.
     *  Max safe ~6dp (text descent + vPad below the baseline). */
    static final int   FILE_FOOTER_TIME_ALPHA = 179; // 0.70 * 255 — matches the file meta line
    static final int   FOOTER_TIME_ALPHA = 191; // v1582: 0.75 * 255 — muted but readable time
    static final float TICK_GAP_DP       = 3f;
    static final float TICK_SIZE_DP      = 12f;
    static final float TICK_OVERLAP_STEP = 0.4f;   // second check offset, fraction of size
    static final float TICK_STROKE       = 0.13f;  // stroke width (and bitmap pad), fraction of size
    static final float TICK_SPLIT        = 0.07f;  // clear space around the front check, fraction of size
    static final float TICK_SLOT_DP      = TICK_SIZE_DP * (1f + TICK_OVERLAP_STEP); // double-tick width
    private boolean tickOnDarkSurface;               // set while drawing on a dark media pill
    static final float MAX_BUBBLE_WIDTH_FRACTION = 0.78f;
    /** v1460: per-view bubble width (channels use a wider bubble). Set once at view creation, before the first bind. */
    float maxBubbleWidthFraction = MAX_BUBBLE_WIDTH_FRACTION;
    /** v1465: channel posts only — media slot fills the bubble width instead of the 260dp chat cap. */
    static final float WIDE_MEDIA_MAX_HEIGHT_DP = 420f;
    boolean wideMedia;
    // ── v1469: channel-only look (neutral bubble, reserved forward-button lane, small muted footer) ──
    // Everything is per-view flags + 2 static drawables + 1 cached text colour: nothing is allocated in onDraw/onMeasure,
    // and chat / group bubbles never touch any of it (channelStyle == false).
    boolean channelStyle;
    static final float CHANNEL_FOOTER_TEXT_SP = 10.5f;
    static final int   CHANNEL_FOOTER_ALPHA   = 128;   // 0.50 -- quieter than chat's 0.60 so the post text leads
    private static final BubbleTailDrawable[] CHANNEL_POOL = new BubbleTailDrawable[2];   // [tail]
    private static boolean sChannelPoolNight;
    private static float   sChannelPoolDensity = -1f;
    private static boolean sChannelColorsNight;
    private static int     sChannelTextColor, sChannelBubbleColor;
    private static boolean sChannelColorsReady;

    // v1470: WhatsApp-channel forward pill: "↪ 3" in a small chip UNDER the bubble (left), reactions chip to its right.
    static final float CH_PILL_H_DP = 26f, CH_PILL_PAD_H_DP = 9f, CH_PILL_ICON_DP = 16f, CH_PILL_GAP_DP = 4f, CH_PILL_TO_REACT_DP = 6f;
    private long channelFwdCount = 0;
    private android.graphics.drawable.Drawable channelFwdIcon;
    private int channelFwdIconColor;
    private final RectF channelPillRect = new RectF();
    private String channelFwdCountText = "";
    private static final Paint sChannelPillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Forward count shown inside the pill (0 = icon only). Width-only change: overlay repaint, never a re-measure. */
    public void setChannelForwardCount(long count) {
        if (!channelStyle || count == channelFwdCount) return;
        channelFwdCount = count;
        channelFwdCountText = count > 0 ? (count < 1000 ? String.valueOf(count) : (count / 1000) + "K") : "";
        if (showForwardBtn && isAttachedToWindow()) invalidate();
    }

    /** Pill geometry (also moves the reactions chip right of it). Cheap: a few float ops, no allocation. */
    private void placeChannelPill() {
        final float h = CH_PILL_H_DP * density;
        float w = CH_PILL_PAD_H_DP * density * 2f + CH_PILL_ICON_DP * density;
        if (!channelFwdCountText.isEmpty()) w += CH_PILL_GAP_DP * density + footerPaint.measureText(channelFwdCountText);
        final float left = bubbleRect.left + REACTION_CHIP_MARGIN_START_DP * density;
        final float top  = bubbleRect.bottom + REACTION_CHIP_GAP_DP * density;
        channelPillRect.set(left, top, left + w, top + h);
        forwardBtnRect.set(channelPillRect);
        final float slop = 6f * density;   // never above the pill: the bubble's own taps stay untouched
        forwardHitRect.set(left - slop, top, channelPillRect.right + slop, channelPillRect.bottom + slop);
    }

    private void drawChannelPill(Canvas canvas) {
        placeChannelPill();
        sChannelPillPaint.setColor((footerPaint.getColor() & 0x00FFFFFF) | 0x26000000);
        final float r = channelPillRect.height() / 2f;
        if (fwdPressed) { canvas.save(); canvas.scale(0.94f, 0.94f, channelPillRect.centerX(), channelPillRect.centerY()); }
        canvas.drawRoundRect(channelPillRect, r, r, sChannelPillPaint);
        if (channelFwdIcon == null) {
            channelFwdIcon = androidx.core.content.ContextCompat.getDrawable(getContext(), com.callx.app.chat.R.drawable.ic_forward_msg);
            if (channelFwdIcon != null) channelFwdIcon = channelFwdIcon.mutate();
            channelFwdIconColor = 0;
        }
        if (channelFwdIcon != null) {
            final int tint = (textPaint.getColor() & 0x00FFFFFF) | 0xB3000000;
            if (tint != channelFwdIconColor) { channelFwdIcon.setTint(tint); channelFwdIconColor = tint; }
            final float is = CH_PILL_ICON_DP * density;
            final float il = channelPillRect.left + CH_PILL_PAD_H_DP * density;
            final float it = channelPillRect.centerY() - is / 2f;
            channelFwdIcon.setBounds((int) il, (int) it, (int) (il + is), (int) (it + is));
            channelFwdIcon.draw(canvas);
            if (!channelFwdCountText.isEmpty()) {
                final float x = il + is + CH_PILL_GAP_DP * density;
                final float y = channelPillRect.centerY() - (footerPaint.ascent() + footerPaint.descent()) / 2f;
                canvas.drawText(channelFwdCountText, x, y, footerPaint);
            }
        }
        if (fwdPressed) canvas.restore();
    }

    public void setChannelStyle(boolean on) {
        if (on == channelStyle) return;
        channelStyle = on;
        footerPaint.setTextSize(footerTextPx());
        footerPaint.getFontMetrics(footerFmScratch);
        requestLayout();
    }

    /** Footer text size in px: 12sp in chat, 10.5sp in a channel. */
    private float footerTextPx() { return spToPx(channelStyle ? CHANNEL_FOOTER_TEXT_SP : FOOTER_TEXT_SP); }

    private static void ensureChannelColors(Context ctx) {
        final boolean night = ChatThemeManager.isDarkMode(ctx);
        if (sChannelColorsReady && sChannelColorsNight == night) return;
        sChannelTextColor   = androidx.core.content.ContextCompat.getColor(ctx, com.callx.app.core.R.color.channel_text);
        sChannelBubbleColor = androidx.core.content.ContextCompat.getColor(ctx, com.callx.app.core.R.color.channel_bubble);
        sChannelColorsNight = night;
        sChannelColorsReady = true;
    }

    /** Post text colour: fixed channel colours in a channel, the user's chat theme everywhere else. */
    private int themeTextColor(Context ctx, boolean isSent) {
        if (channelStyle) { ensureChannelColors(ctx); return sChannelTextColor; }
        return ChatThemeManager.get(ctx).getTextColor(ctx, isSent);
    }

    private BubbleTailDrawable channelBubbleDrawable(Context ctx, boolean tail, float density) {
        ensureChannelColors(ctx);
        if (sChannelPoolNight != sChannelColorsNight || sChannelPoolDensity != density) {
            java.util.Arrays.fill(CHANNEL_POOL, null);
            sChannelPoolNight = sChannelColorsNight;
            sChannelPoolDensity = density;
        }
        final int idx = tail ? 1 : 0;
        BubbleTailDrawable gd = CHANNEL_POOL[idx];
        if (gd == null) {
            gd = new BubbleTailDrawable(false, tail);
            gd.configure(sChannelBubbleColor, CORNER_RADIUS_DP * density, TAIL_W_DP * density, TAIL_H_DP * density, density);
            CHANNEL_POOL[idx] = gd;
        }
        return gd;
    }

    /** v1466: channel posts — reactions sit in a chip row BELOW the bubble instead of hanging off its corner (which covers the footer). */
    boolean reactionsBelow;
    static final float REACTION_CHIP_PAD_H_DP = 8f, REACTION_CHIP_PAD_V_DP = 2f,
            REACTION_CHIP_GAP_DP = 3f, REACTION_CHIP_MARGIN_START_DP = 6f, REACTION_CHIP_BOTTOM_DP = 2f;
    private static final Paint sReactionChipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    public void setReactionsBelow(boolean below) {
        if (below == reactionsBelow) return;
        reactionsBelow = below;
        requestLayout();
    }

    /** Sets {@link #reactionsRect} from the current bubbleRect (both placements). */
    private void placeReactionsRect() {
        if (reactionsTextFM == null) reactionsTextFM = reactionsTextPaint.getFontMetrics();
        final float textH = reactionsTextFM.descent - reactionsTextFM.ascent;
        final float textW = reactionsTextPaint.measureText(reactionsText) + reactionAvatarsExtraWidth();
        if (reactionsBelow) {
            final float padH = REACTION_CHIP_PAD_H_DP * density, padV = REACTION_CHIP_PAD_V_DP * density;
            float left = bubbleRect.left + REACTION_CHIP_MARGIN_START_DP * density;
            float top  = bubbleRect.bottom + REACTION_CHIP_GAP_DP * density;
            if (channelStyle && showForwardBtn) {   // v1470: same row as the forward pill, to its right, vertically centred on it
                placeChannelPill();
                left = channelPillRect.right + CH_PILL_TO_REACT_DP * density;
                top  = channelPillRect.centerY() - (textH + padV * 2f) / 2f;
            }
            reactionsRect.set(left, top, left + textW + padH * 2f, top + textH + padV * 2f);
        } else {
            final float right  = bubbleRect.right - REACTIONS_MARGIN_END_DP * density;
            final float bottom = bubbleRect.bottom + REACTIONS_OVERLAP_DP * density;
            reactionsRect.set(right - textW, bottom - textH, right, bottom);
        }
    }
    private int measuredMediaH;
    public void setWideMedia(boolean wide) {
        if (wide == wideMedia) return;
        wideMedia = wide;
        requestLayout();
    }
    public void setMaxBubbleWidthFraction(float f) {
        f = Math.max(0.5f, Math.min(1f, f));
        if (f == maxBubbleWidthFraction) return;
        maxBubbleWidthFraction = f;
        requestLayout();
    }

    // ── Reply-preview strip — mirrors ll_reply_preview in
    // item_message_sent/received.xml exactly (margins, sizes, colors) ──
    static final float REPLY_MARGIN_DP       = 4f;   // outer margin around the whole strip
    static final float REPLY_BAR_WIDTH_DP    = 3f;   // colored left bar
    static final float REPLY_PADDING_H_DP    = 8f;   // inner horizontal padding (text column)
    static final float REPLY_PADDING_V_DP    = 4f;   // inner vertical padding (text column)
    static final float REPLY_MIN_HEIGHT_DP   = 36f;
    static final float REPLY_CORNER_RADIUS_DP = 6f;   // v1452: 8 -> 6, stays inside the 8dp bubble corner

    // ── v926 PERF: corner radii in px, computed once per density (not dp*density on every draw) ──
    private static float sCpxDensity = -1f, sCpxReply, sCpxMedia;
    private static int sCpxInsetEpoch = -1;   // v1426/27: media corner = bubble radius - media gap (concentric); keyed on the gap epoch
    static float replyCornerPx(float density) {
        if (density != sCpxDensity) refreshCornerPx(density);
        return sCpxReply;
    }
    static float mediaCornerPx(float density) {
        if (density != sCpxDensity || sCpxInsetEpoch != com.callx.app.utils.BubbleColorStore.sInsetEpoch) refreshCornerPx(density);
        return sCpxMedia;
    }
    private static void refreshCornerPx(float density) {
        // values first, key last: a racing reader only ever sees the same density's values
        sCpxReply = REPLY_CORNER_RADIUS_DP * density;
        sCpxMedia = MEDIA_CORNER_RADIUS_DP * density;   // v1452: fixed 8dp (was CORNER - inset, which would be 4dp now)
        sCpxInsetEpoch = com.callx.app.utils.BubbleColorStore.sInsetEpoch;
        sCpxDensity = density;
    }

    static final float REPLY_SENDER_SIZE_SP  = 12f;
    static final float REPLY_TEXT_SIZE_SP    = 13f;
    static final float REPLY_THUMB_SIZE_DP   = 40f;
    static final float REPLY_THUMB_MARGIN_DP = 4f;
    static final float REPLY_GAP_TO_MESSAGE_DP = 2f; // gap between reply strip and message text below it

    static final int SENT_REPLY_BG     = 0x33000000;
    static final int SENT_REPLY_BAR    = 0xFFFFD700;
    static final int SENT_REPLY_SENDER = 0xFFFFD54F;
    static final int SENT_REPLY_TEXT   = 0xDDFFFFFF;
    static final int RECEIVED_REPLY_BG = 0x22000000;

    // ── Image media bubble — mirrors iv_image (bg_media_card, corner
    // radius) in item_message_sent/received.xml. As of the WhatsApp/
    // Telegram-style sizing fix, the slot is no longer a fixed square: its
    // width/height are derived from the real image's aspect ratio (see
    // mediaAspectRatio + computeMediaSize()) and only clamped between
    // MEDIA_MIN_*_DP/MEDIA_MAX_*_DP. The real ratio is now known
    // synchronously for every message carrying Message.mediaWidth/
    // mediaHeight (captured once at send time — see ChatMediaController /
    // ImageCompressor / VideoCompressor), so the vast majority of binds —
    // including a message's very first-ever appearance — size correctly on
    // the first layout pass with zero placeholder flash. Only messages
    // sent before that metadata existed, whose image also isn't already in
    // MEDIA_ASPECT_CACHE, fall back to FALLBACK_ASPECT_RATIO (4:3, see
    // computeMediaSize()) for one layout pass until setMediaBitmap()
    // supplies the real decoded Bitmap. MEDIA_SIZE_DP is no longer read by
    // computeMediaSize() and is kept only for reference/back-compat.
    static final float MEDIA_SIZE_DP           = 180f;
    static final float MEDIA_MAX_WIDTH_DP      = 286f;  // WhatsApp-style cap so a wide landscape photo doesn't swallow the whole row
    static final float MEDIA_MIN_WIDTH_DP      = 120f;  // floor for a very tall/narrow portrait photo
    static final float MEDIA_MAX_HEIGHT_DP     = 330f;  // cap for a very tall portrait photo
    static final float MEDIA_MIN_HEIGHT_DP     = 120f;  // floor for a very wide/short landscape photo
    // Media corner: FIXED 8dp (v1452), same size as the bubble's CORNER_RADIUS_DP (8dp), so image/video reads as the
    // same rounded-shape family as the bubble. It is no longer derived from "bubble radius - media inset" (that would
    // be 4dp now). Pill/badge treatment is the softer "glass" look. Keep MediaViewerActivity.BUBBLE_MEDIA_CORNER_RADIUS_DP
    // in sync (8dp).
    static final float MEDIA_CORNER_RADIUS_DP  = 15f;   // v1452: fixed 8dp, independent of CORNER_RADIUS_DP and the media inset
    static final float MEDIA_MARGIN_DP         = 2f;   // unused (kept for reference) — the real media/bubble-edge gap is MEDIA_TIGHT_INSET_DP, applied where mediaRect is set
    // v34: WhatsApp-level approach — the image/video itself now sits
    // almost flush against the bubble edge (2dp, just enough for the
    // rounded-corner clip to read cleanly) instead of the old 12dp/8dp
    // H_PADDING_DP/V_PADDING_DP text-style gap. Only applied to the media
    // rect itself; a caption's text (if any) still uses the normal
    // hPad/vPad padding, same as a text bubble.
    static final float MEDIA_TIGHT_INSET_DP    = 4f;   // v1426: DEFAULT only — the live value is BubbleColorStore.sMediaInsetDp (user-adjustable 0..8dp)
    // v33: single image/video bubbles get a near-square tail corner (vs.
    // the 4dp TAIL_RADIUS_DP every other bubble type uses) so that corner
    // visibly "pokes out" past the media's own rounded corner — the
    // premium chat-bubble-pointer look requested alongside the wall gap
    // below. Only used for isMedia (bindMedia/bindVideo); every other
    // bubble type keeps the normal TAIL_RADIUS_DP.
    static final float MEDIA_TAIL_RADIUS_DP    = 1f;
    // v33: single image/video bubbles no longer sit flush against the
    // screen edge — matches the small wall gap every other messaging app
    // uses for media bubbles. Only applied when isMedia is true.
    static final float MEDIA_ROW_EDGE_MARGIN_DP = 8f;
    static final float MEDIA_CAPTION_GAP_DP    = 6f;   // gap between image and caption text
    static final float MEDIA_PILL_PADDING_H_DP = 7f;
    static final float MEDIA_PILL_PADDING_V_DP = 4f;
    static final float MEDIA_PILL_MARGIN_DP    = 6f;   // pill inset from image's bottom-right corner
    static final float MEDIA_PILL_CORNER_DP    = 14f;  // fully-rounded "glass" pill, was a boxy 8dp
    static final int   MEDIA_PILL_BG           = 0x73000000; // slightly deeper than the old 0x66 for crisper contrast on bright photos
    static final int   MEDIA_PILL_BORDER_COLOR = 0x33FFFFFF; // hairline glass edge on the pill
    static final float MEDIA_PILL_BORDER_DP    = 0.75f;
    static final int   MEDIA_PILL_TEXT         = 0xFFFFFFFF;
    static final int   MEDIA_PLACEHOLDER_COLOR_LIGHT = 0xFFE1E4E8; // cooler, softer skeleton tone for light mode
    static final int   MEDIA_PLACEHOLDER_COLOR_DARK  = 0xFF2A2C2E; // dark-mode placeholder — the old fixed light-grey box was glaring on a dark chat background
    // v35: the old fixed 0x24FFFFFF (white-based) border was invisible
    // against a light/white bubble in light mode and barely visible in
    // dark mode. Now resolved once per bind (isDarkMode check, same cost
    // as the existing text/tick color resolution already done in
    // bindMedia — no added per-frame cost) instead of a single hardcoded
    // hex, so the hairline "glass" edge actually reads in both themes.
    static final int   MEDIA_BORDER_COLOR_LIGHT = 0x33000000; // dark hairline — reads against light bubbles/bright photos
    static final int   MEDIA_BORDER_COLOR_DARK  = 0x40FFFFFF; // light hairline — reads against dark bubbles/dark photos
    static final float MEDIA_BORDER_WIDTH_DP   = 1f;

    // ── Audio (voice message) bubble — mirrors layout_msg_audio.xml
    // exactly: a 40dp circular play/pause button (circle_primary bg,
    // white glyph), a flexible waveform track, and a small elapsed-time
    // label, all in one row; the usual timestamp/tick footer sits below
    // the row (like the plain-text bubble's footer — an audio bubble is
    // never captioned, so there's no pill-overlay mode like the image
    // bubble has). The "waveform" itself is generated once from a stable
    // seed (the audio URL) exactly like AudioWaveformView's placeholder
    // bars — no real PCM amplitude extraction — so the same voice note
    // always renders the same bar shape across rebinds/recycling. ──
    static final float AUDIO_CONTENT_WIDTH_DP = 224f; // fixed row content width (excludes hPad)
    // v1261 COMPACT voice note: two lines - [play 34][waveform 26dp, full width] over [m:ss ....... pill  time tick]. The 36dp
    // right-hand duration column and the separate footer line are gone: bubble height ~72dp -> ~53dp, waveform ~108 -> ~158dp wide.
    static final float AUDIO_BTN_SIZE_DP       = 34f;
    static final float AUDIO_ROW_GAP_DP        = 8f;  // button<->waveform gap
    // v1267: voice note = [mic disc 34][play glyph slot][waveform]. Mic disc is static (cached node), glyph is plain like the song row.
    static final float AUDIO_VOICE_GLYPH_SLOT_DP = 22f;  // play/pause glyph slot (glyph itself 17dp, same as song row)
    static final float AUDIO_VOICE_GLYPH_GAP_DP  = 2f;   // mic disc -> glyph slot
    static final float AUDIO_DUR_WIDTH_DP      = 0f;  // v1261: no right-hand duration column any more
    static final float AUDIO_DUR_TEXT_SP       = 11f;
    static final float AUDIO_WAVEFORM_HEIGHT_DP = 26f;
    static final float AUDIO_VOICE_LINE_GAP_DP  = 1f;   // waveform -> bottom line
    static final float AUDIO_VOICE_LINE_H_DP    = 14f;  // bottom line (m:ss left, pill + time/tick right)
    static final float AUDIO_VOICE_VPAD_DP      = 6f;
    static final int   AUDIO_BAR_COUNT         = 28;
    static final float AUDIO_BAR_GAP_RATIO     = 0.45f; // fraction of each bar's slot left as gap
    static final int   AUDIO_BTN_BG_COLOR      = 0xFFD4AF37; // COLOR/SIGNATURE: champagne-gold play button (was WhatsApp teal 0xFF008069) — waveform played-portion shares this same constant, so both stay in lockstep
    static final int   AUDIO_BTN_ICON_COLOR    = 0xFFFFFFFF;
    static final float AUDIO_PLAY_TRIANGLE_DP  = 14f;
    static final float AUDIO_PAUSE_BAR_W_DP    = 3.5f;
    static final float AUDIO_PAUSE_BAR_H_DP    = 14f;
    static final float AUDIO_PAUSE_BAR_GAP_DP  = 4f;

    // ── Reaction badge — mirrors ll_reactions/tv_reactions in
    // item_message_sent/received.xml: a plain-emoji badge (no background
    // box) floating outside the bubble's bottom-end corner, pulled down by
    // a negative margin so it overlaps without covering the text/footer.
    // Same treatment for sent and received (both layouts constrain it
    // identically to the bubble's end/bottom). ──
    static final float REACTIONS_TEXT_SP      = 24f;
    static final float REACTIONS_MARGIN_END_DP = 4f;
    static final float REACTIONS_OVERLAP_DP   = 14f; // how far the badge hangs below the bubble's bottom edge (matches layout_marginBottom="-14dp")
    static final int   REACTIONS_SHADOW_COLOR = 0x66000000;

    // ── Pinned label — mirrors tv_pinned_label's text/size/color from
    // item_message_sent.xml ("📌 Pinned", 10sp, #E65100). That XML view was
    // never actually bound anywhere in MessagePagingAdapter (dead markup,
    // sent-layout-only, aligned to the parent row's end rather than the
    // bubble), so rather than reproduce that half-finished/sent-only
    // placement, this anchors the label to the BUBBLE's own top-end corner
    // — works symmetrically for sent and received alike. ──
    static final float PINNED_LABEL_TEXT_SP = 11f;
    static final int   PINNED_LABEL_COLOR   = 0xFFE65100;
    static final String PINNED_LABEL_TEXT   = "📌 Pinned";
    static final float PINNED_LABEL_GAP_DP  = 2f; // gap between label and bubble top
    static final float GROUP_SENDER_TEXT_SP = 12f; // matches tv_sender_name in item_message_received.xml

    // ── Group-chat sender avatar (WhatsApp-style, received-only) — a small
    // circular avatar bottom-aligned to the bubble's start edge, mirrors
    // iv_sender_avatar in item_message_received.xml (dead in that legacy
    // layout since it was never bound) and reuses the exact draw-a-Bitmap-
    // into-an-oval-via-cached-BitmapShader technique SeenBubbleRenderer
    // already uses for the reel/status-seen avatar, just at a smaller size
    // and positioned relative to bubbleRect instead of seenCardRect. Shifts
    // bubbleLeft/maxTextWidth right by AVATAR_SIZE+AVATAR_GAP so the bubble
    // itself never overlaps the avatar column — same reservation the legacy
    // XML's ll_bubble-constraintStart_toEndOf-iv_sender_avatar gave it. ──
    // v806: now used for EVERY chat (1:1 + group) and BOTH sides — received avatar
    // sits left of the bubble, sent avatar right of it (bottom-aligned, run tail).
    // 28dp still fits the shared TINY (32dp) avatar tier, so no extra decode/cache entry.
    // The gap is measured from the avatar to the TAIL ZONE (tailInset is added on top).
    static final float GROUP_AVATAR_SIZE_DP = 28f;
    /** v1328: avatar -> bubble gap, same 8dp for EVERY bubble type (media, text, file, audio, cards...). */
    static final float AVATAR_BUBBLE_GAP_DP = 8f;
    static final float GROUP_AVATAR_GAP_DP  = 0f;   // v808: avatar touches the tail zone (was 4dp)
    static final int   GROUP_AVATAR_PLACEHOLDER_COLOR = 0xFFBDBDBD;

    // ── Reactor avatars on the reaction badge + poll-voters strip (v439). Both
    // use MiniAvatarStrip; sizes are their own so they can be tuned apart. ──
    static final float REACTION_AVATAR_SIZE_DP    = 14f;
    static final float REACTION_AVATAR_OVERLAP_DP = 5f;
    static final float REACTION_AVATAR_GAP_DP     = 4f;  // emoji text → first avatar
    static final float POLL_VOTER_AVATAR_SIZE_DP    = 14f;
    static final float POLL_VOTER_AVATAR_OVERLAP_DP = 5f;
    static final float POLL_VOTER_TOUCH_SLOP_DP     = 8f;

    // ── "Seen by" avatar strip (v437) — a row of small overlapping reader
    // circles under one of MY sent group bubbles, right-aligned to the
    // bubble's end edge (Messenger/Telegram style). Own row below the
    // bubble/reactions badge, so it reserves height only while it exists
    // (presence keyed in computeSizeSignature — the number/photos of the
    // circles never change the measured size, only what gets drawn). ──
    static final int   SEEN_BY_MAX_AVATARS       = 5;    // circle slots (avatars + optional "+N" chip share this budget in the adapter)
    static final float SEEN_BY_AVATAR_SIZE_DP    = 18f;
    static final float SEEN_BY_AVATAR_OVERLAP_DP = 4f;
    static final float SEEN_BY_TOP_GAP_DP        = 3f;
    static final float SEEN_BY_BOTTOM_GAP_DP     = 1f;
    static final float SEEN_BY_END_MARGIN_DP     = 6f;
    static final float SEEN_BY_CHIP_TEXT_SP      = 10f;
    static final float SEEN_BY_TOUCH_SLOP_DP     = 8f;   // hit-target padding around the (tiny) strip
    static final int   SEEN_BY_RING_COLOR        = 0xB3FFFFFF;
    static final int   SEEN_BY_CHIP_COLOR        = 0xFF9E9E9E;

    // ── Forwarded label — mirrors tv_forwarded's text/size/color/style from
    // item_message_received.xml ("↪ Forwarded from X", 11sp italic, #888888).
    // Stacked directly below the pinned-label/group-sender row (same
    // constraintTop_toBottomOf relationship the legacy layout uses). ──
    static final float FORWARDED_LABEL_TEXT_SP = 12f;
    static final int   FORWARDED_LABEL_COLOR   = 0xFFB89B4A; // COLOR: muted champagne-gold tint (ties into the gold signature, softer than the full-strength accent so it doesn't compete with ticks/waveform)

    // ── Deleted-message placeholder — mirrors bindMessage()'s
    // tvMessage.setAlpha(0.6f) treatment for "This message was deleted" /
    // "You deleted this message"; italic added for the same "ghost text"
    // effect most chat apps use. ──
    static final int DELETED_TEXT_ALPHA = 153; // ~0.6 * 255

    // ── Disappearing-message countdown — mirrors tv_expiry's text/size/color
    // from item_message_sent/received.xml ("⏳ mm:ss", 9sp, gold), drawn in
    // the footer row just before the timestamp. ──
    static final float EXPIRY_TEXT_SP = 11f;
    static final int   EXPIRY_COLOR   = 0xFFFFCC00;
    static final float EXPIRY_GAP_DP  = 4f;

    // ── Media GROUP (multi-image/video grid) — mirrors MediaGroupLayoutHelper's
    // layout rules/constants exactly for visual parity, but is an entirely
    // separate mode from the single-image `isMedia` path above (own state,
    // own measure/draw/hit-test) so the already-working single-image path
    // can't regress. See MessagePagingAdapter.isCanvasEligible(): only
    // SENT groups of plain image/video items (no audio/file cells, no
    // per-item captions) reach this — received groups keep the manual
    // download-gate UI on the old path, same precedent as single images. ──
    // Cell geometry now comes from MediaGroupLayout (aspect-ratio driven, cached per bind).
    static final int GROUP_GAP         = 2;
    static final int GROUP_CORNER_R    = 4; // per-cell radius (matches buildCell's 4dp)
    static final int GROUP_MAX_VISIBLE = MediaGroupLayout.MAX_VISIBLE; // hybrid cap; beyond this, last cell shows "+N"
    static final float GROUP_CAPTION_SCRIM_H_DP = 40f;
    static final float GROUP_CAPTION_TEXT_SP    = 14f;
    // PREMIUM REDESIGN (v32): the play glyph is now a "glass" disc (soft
    // shadow + translucent white fill + hairline ring) instead of a flat
    // 60%-black circle, and it's a touch larger so it reads as a deliberate
    // control rather than a small icon lost in the middle of the thumbnail.
    static final int   GROUP_PLAY_CIRCLE_DP      = 36;  // grid-cell size, unchanged — cells run as small as 78dp, a bigger disc would swallow them
    static final int   GROUP_PLAY_TRIANGLE_DP    = 20;
    // PREMIUM REDESIGN (v32): the single "video" bubble (bindVideo) gets its
    // own, bigger play-disc sizing — its slot is never smaller than
    // MEDIA_MIN_WIDTH_DP/MEDIA_MIN_HEIGHT_DP (120dp), so a larger glass disc
    // reads as a deliberate control there without the grid-cell crowding
    // problem above.
    static final int   SINGLE_VIDEO_PLAY_CIRCLE_DP   = 46;
    static final int   SINGLE_VIDEO_PLAY_TRIANGLE_DP  = 22;
    static final int   GROUP_PLAY_RING_COLOR     = 0xB3FFFFFF;
    static final float GROUP_PLAY_RING_WIDTH_DP  = 1.5f;
    static final int   GROUP_PLAY_FILL_COLOR     = 0x40FFFFFF; // frosted-glass disc instead of flat dark circle
    static final int   GROUP_PLAY_SHADOW_COLOR   = 0x4D000000;
    static final float GROUP_PLAY_SHADOW_DP      = 8f;
    static final int   GROUP_DURATION_TEXT_SP    = 10;
    static final float GROUP_DURATION_CORNER_DP  = 8f;  // rounded pill, was a near-square 3dp radius
    static final int   GROUP_DURATION_BG         = 0xA6000000;
    static final int   GROUP_DURATION_BORDER     = 0x26FFFFFF;
    static final float GROUP_DURATION_BORDER_DP  = 0.75f;
    // ── Per-item caption strip — mirrors MediaGroupLayoutHelper's per-cell
    // caption exactly: a 22dp gradient scrim pinned to the cell's bottom
    // edge, single-line ellipsized 10sp white text. When a video cell also
    // has a caption, its duration badge moves to the cell's top-end corner
    // instead (same conflict-avoidance the legacy helper uses). ──
    static final float GROUP_ITEM_CAPTION_STRIP_H_DP = 22f;
    static final float GROUP_ITEM_CAPTION_TEXT_SP    = 10f;
    static final float GROUP_ITEM_CAPTION_MARGIN_DP  = 4f;
    static final float GROUP_ITEM_CAPTION_BOTTOM_DP  = 2f;

    // ── Received-group manual download-gate — mirrors MediaGroupLayoutHelper's
    // addMasterDownloadOverlay()/buildCellDownloadOverlay() visuals exactly
    // (same colors/sizes), just Canvas-drawn instead of View-built. Only
    // reachable for RECEIVED groups — see setGroupDownloadGate(). ──
    static final int   GROUP_GATE_SCRIM_COLOR      = 0x59000000; // dims whole grid while gate is up (~35%; was ~18% — too faint on bright photos)
    static final int   GROUP_GATE_PILL_BG          = 0xB3000000; // ~70%, was ~54% — keeps pill text readable over bright/blurred previews
    static final float GROUP_GATE_PILL_CORNER_DP   = 24f;
    static final float GROUP_GATE_PILL_PAD_H_DP    = 14f;
    static final float GROUP_GATE_PILL_PAD_V_DP    = 8f;
    static final float GROUP_GATE_PILL_ICON_DP     = 18f;
    static final float GROUP_GATE_PILL_ICON_GAP_DP = 8f;
    static final float GROUP_GATE_PILL_TEXT_SP     = 13f;
    static final int   GROUP_CELL_GATE_DIM_COLOR   = 0x40000000; // per-cell badge once master pill dismissed
    static final int   GROUP_CELL_GATE_BADGE_BG    = 0x99000000;
    static final float GROUP_CELL_GATE_BADGE_DP    = 26f;
    static final float GROUP_CELL_GATE_ICON_DP     = 14f;

    // ── Live download-progress ring — shared by the single-media gate pill
    // and the per-cell group badge (see drawProgressRing()). Determinate
    // (percent 0-100): a clockwise arc from 12 o'clock. Indeterminate
    // (percent < 0, no progress events yet): a short arc that rotates on
    // wall-clock time via postInvalidateOnAnimation() — no Handler/
    // ValueAnimator bookkeeping needed, and every visible instance across
    // the RecyclerView stays in sync since they all read the same clock. ──
    static final long  INDETERMINATE_PERIOD_MS = 900L;
    static final float INDETERMINATE_SWEEP_DEG = 100f;

    // ── Single-media manual download gate — mirrors the legacy
    // fl_download_overlay/pb_download_spinner treatment for a RECEIVED
    // "image" message not yet cached locally: a dim scrim over the image
    // slot with a centered pill, idle "⬇ <label>" (tap to start) or a live
    // spinner/percentage while a download is in flight. Visually reuses the
    // GROUP_GATE_PILL_* constants above for parity with the group version. ──
    static final int MEDIA_GATE_SCRIM_COLOR = 0x59000000; // ~35%, was ~18%

    // ── Reel-share card — mirrors layout_msg_reel_share.xml exactly: a
    // bubbleless 165×293dp (9:16) Instagram-style reel card (NOT the normal chat
    // bubble shape — no bubbleDrawable is drawn for this mode at all, just
    // the card itself), with a header (avatar+username) over a top
    // gradient, a centered play glyph, and a caption + "⬡ Reels" label
    // over a bottom gradient. The timestamp/tick pill reuses the same
    // translucent-pill treatment as a captionless image
    // (MEDIA_PILL_*/mediaPillRect), pinned to the card's bottom-end corner
    // exactly like ll_msg_footer's bottom|end FrameLayout gravity in the
    // legacy layout — always shown regardless of caption presence, since
    // the caption is a separate overlay inside the bottom gradient. ──
    // Card size: width stays the previous 165dp (same thumbnail-crop width
    // as before, keeps the header/pill paddings below untouched), height is
    // derived from an exact 9:16 aspect ratio (was 9:19, which read as too
    // tall/elongated). 165 * 16/9 ≈ 293.3dp.
    static final float REEL_CARD_ASPECT_W        = 9f;
    static final float REEL_CARD_ASPECT_H        = 16f;
    // public: ReelSharePeekBridge (com.callx.app.conversation, a different
    // package from this class's .canvas package) reads these directly so
    // the chat's auto-peek mini player is always pixel-identical in size to
    // this card — see ReelSharePeekBridge's CARD_WIDTH_DP/CARD_HEIGHT_DP.
    public static final float REEL_CARD_WIDTH_DP  = 165f;
    public static final float REEL_CARD_HEIGHT_DP = REEL_CARD_WIDTH_DP * (REEL_CARD_ASPECT_H / REEL_CARD_ASPECT_W);
    // MODERNIZE: was 12f — fairly tight/subtle rounding that read as dated
    // next to the app's other cards (link-preview, seen-bubble thumb, media
    // bubbles all sit closer to 16-20dp). Bumped to 20dp for a softer,
    // more "pill-ish" modern card look on the reel-share bubble.
    static final float REEL_CORNER_RADIUS_DP     = 14f;
    static final float REEL_TOP_GRADIENT_DP      = 60f;
    static final float REEL_BOTTOM_GRADIENT_DP   = 80f;
    static final float REEL_HEADER_PAD_H_DP      = 8f;
    static final float REEL_HEADER_PAD_TOP_DP    = 7f;
    static final float REEL_AVATAR_SIZE_DP       = 24f;
    static final float REEL_AVATAR_TEXT_GAP_DP   = 5f;
    static final float REEL_USERNAME_TEXT_SP     = 10f;
    static final float REEL_PLAY_ICON_SP         = 28f;
    static final int   REEL_PLAY_ICON_COLOR      = 0xDDFFFFFF;
    static final float REEL_BOTTOM_PAD_H_DP      = 8f;
    static final float REEL_BOTTOM_PAD_END_DP    = 36f; // room for the footer pill, matches legacy paddingEnd
    static final float REEL_BOTTOM_PAD_BOTTOM_DP = 7f;
    static final float REEL_CAPTION_TEXT_SP      = 10f;
    static final float REEL_LABEL_TEXT_SP        = 9f;
    static final float REEL_LABEL_GAP_TOP_DP     = 2f;
    static final int   REEL_CAPTION_COLOR        = 0xEEFFFFFF;
    static final int   REEL_LABEL_COLOR          = 0xCCFFFFFF;
    static final String REEL_LABEL_TEXT          = "\u2B21  Reels";
    static final String REEL_PLAY_GLYPH          = "\u25B6";
    static final String REEL_DEFAULT_USERNAME    = "@callx_reel";
    static final int   REEL_SHADOW_COLOR         = 0xAA000000;
    static final int   REEL_CARD_BG_COLOR        = 0xFF1A1A1A; // matches thumbnail's #1A1A1A placeholder bg
    static final int   REEL_AVATAR_PLACEHOLDER_COLOR = 0xFF3A3A3A;

    // ── Contact-share card — mirrors item_msg_contact.xml exactly: a
    // bubbleless 165dp-wide, wrap_content-height card (no chat-bubble
    // background, same precedent as the reel-share card) with a dark
    // (#1C1C1E) top section holding a circular avatar + name/phone, a
    // thin divider, and a "View Contact" action row below. No timestamp/
    // tick footer at all — item_msg_contact.xml has none, unlike the reel
    // card's always-shown pill. ──
    static final float CONTACT_CARD_WIDTH_DP    = 160f;
    static final float CONTACT_TOP_HEIGHT_DP    = 38f;
    static final float CONTACT_DIVIDER_HEIGHT_DP = 0.5f;
    static final float CONTACT_BUTTON_HEIGHT_DP = 24f;
    static final float CONTACT_CORNER_RADIUS_DP = 12f;
    static final float CONTACT_AVATAR_SIZE_DP   = 32f;
    static final float CONTACT_PAD_H_DP         = 8f;
    static final float CONTACT_TEXT_GAP_DP      = 6f;
    static final float CONTACT_NAME_TEXT_SP     = 12f;
    static final float CONTACT_PHONE_TEXT_SP    = 10f;
    static final float CONTACT_PHONE_GAP_DP     = 0f;
    static final float CONTACT_BUTTON_TEXT_SP   = 11f;
    static final int   CONTACT_BG_COLOR         = 0xFF1C1C1E;
    static final int   CONTACT_DIVIDER_COLOR    = 0x33FFFFFF;
    static final int   CONTACT_NAME_COLOR       = 0xFFFFFFFF;
    static final int   CONTACT_PHONE_COLOR      = 0xCCFFFFFF;
    static final int   CONTACT_BUTTON_TEXT_COLOR = 0xFF4FC3F7;
    static final int   CONTACT_AVATAR_PLACEHOLDER_COLOR = 0xFF3A3A3A;
    static final int   CONTACT_TEXT_SHADOW_COLOR = 0xAA000000; // matches shadowColor on tvContactName/tvContactPhone
    static final String CONTACT_DEFAULT_NAME     = "Contact";
    static final String CONTACT_BUTTON_TEXT      = "View Contact";

    // v1671: the invite card keeps its own avatar/padding - the compact values above are contact-only.
    static final float INVITE_AVATAR_SIZE_DP   = 38f;
    static final float INVITE_PAD_H_DP         = 10f;
    static final float INVITE_TEXT_GAP_DP      = 8f;

    // ── Group/channel invite: same card, wider and as short as the content allows (avatar size unchanged).
    // Name + subtitle on top; button label left, time + tick right, sharing one row.
    static final float INVITE_CARD_WIDTH_DP    = 240f;
    static final float INVITE_TOP_HEIGHT_DP    = 44f;   // 38dp avatar + 3dp above/below
    static final float INVITE_BUTTON_HEIGHT_DP = 28f;
    static final float INVITE_NAME_TEXT_SP     = 14f;
    static final float INVITE_SUB_TEXT_SP      = 11.5f;
    static final float INVITE_BUTTON_TEXT_SP   = 12.5f;
    static final float INVITE_EXPIRY_RESERVE_DP = 52f;
    // Invite colours follow the bubble (theme / custom colour); these are only the preferred button blues.
    static final int   INVITE_ACCENT_ON_DARK   = 0xFF4FC3F7;
    static final int   INVITE_ACCENT_ON_LIGHT  = 0xFF01579B;

    // ── Location-share card — mirrors item_msg_location.xml exactly: same
    // bubbleless 165dp-wide card shape family as the contact card, but with
    // a purple map-thumbnail header (Google Static Maps bitmap if supplied,
    // else a placeholder pin drawn straight on the Canvas), a translucent
    // purple address strip (up to 2 lines), and an "Open in Maps" action
    // row. No timestamp/tick footer, same precedent as the contact card. ──
    static final float LOCATION_CARD_WIDTH_DP        = 165f;
    static final float LOCATION_MAP_HEIGHT_DP        = 110f;
    static final float LOCATION_DIVIDER_HEIGHT_DP    = 0.5f;
    static final float LOCATION_BUTTON_HEIGHT_DP     = 32f;
    static final float LOCATION_CORNER_RADIUS_DP     = 12f;
    static final float LOCATION_PIN_SIZE_DP          = 28f;
    static final float LOCATION_ADDRESS_PAD_H_DP     = 10f;
    static final float LOCATION_ADDRESS_PAD_TOP_DP   = 6f;
    static final float LOCATION_ADDRESS_PAD_BOTTOM_DP = 4f;
    static final float LOCATION_ADDRESS_TEXT_SP      = 10f;
    static final float LOCATION_BUTTON_TEXT_SP       = 11f;
    static final int   LOCATION_MAP_BG_COLOR         = 0xFF4A148C;
    static final int   LOCATION_PIN_COLOR            = 0xFFEF9A9A;
    static final int   LOCATION_DIVIDER_COLOR        = 0xFF7B1FA2;
    static final int   LOCATION_ADDRESS_BG_COLOR     = 0xFF6A1B9A;
    static final int   LOCATION_ADDRESS_TEXT_COLOR   = 0xFFF3E5F5;
    static final int   LOCATION_BUTTON_TEXT_COLOR    = 0xFFCE93D8;
    static final String LOCATION_DEFAULT_ADDRESS     = "Location";
    static final String LOCATION_BUTTON_TEXT         = "Open in Maps";

    // ── View-once bubbles — mirrors item_view_once_bubble.xml /
    // item_view_once_sent_waiting.xml / item_view_once_expired.xml: a
    // normal chat-bubble-shaped solid-color card (reuses the standard
    // bubbleDrawable auto-draw path, just with a per-state colour instead
    // of the sent/received theme colour), icon glyph + label/sublabel
    // stacked start-aligned, and a small timestamp bottom-end. Three
    // variants share this one mode via viewOnceVariant. ──
    public static final int VIEW_ONCE_RECEIVED = 0; // receiver, not yet opened — "🔒 View Once / Tap to open"
    public static final int VIEW_ONCE_WAITING  = 1; // sender, receiver hasn't opened yet — "🔒 Waiting to be opened"
    public static final int VIEW_ONCE_EXPIRED  = 2; // opened/expired/removed — "👁 Opened|Expired|Removed"
    static final float VO_CORNER_RADIUS_DP     = 16f;
    static final float VO_WIDTH_RECEIVED_DP    = 200f;
    static final float VO_WIDTH_WAITING_DP     = 200f;
    static final float VO_WIDTH_EXPIRED_DP     = 220f;
    static final float VO_PAD_RECEIVED_DP      = 9f;
    static final float VO_PAD_WAITING_DP       = 8f;
    static final float VO_PAD_EXPIRED_DP       = 8f;
    static final float VO_ICON_TEXT_SP         = 22f;
    static final float VO_ICON_WAITING_SP      = 18f;
    static final float VO_ICON_EXPIRED_SP      = 18f;
    static final float VO_LABEL_TEXT_SP        = 15f;
    static final float VO_SUBLABEL_TEXT_SP     = 12f;
    static final float VO_WAITING_LABEL_SP     = 13f;
    static final float VO_EXPIRED_LABEL_SP     = 14f;
    static final float VO_OPENED_AT_SP         = 10f;
    static final float VO_TIME_SP              = 9f;
    static final float VO_ICON_TEXT_GAP_DP     = 10f;
    static final float VO_LABEL_SUBLABEL_GAP_DP = 2f;
    static final float VO_ROW_GAP_TOP_DP       = 2f;
    static final float VO_OPENED_AT_GAP_DP     = 2f;
    static final int   VO_COLOR_RECEIVED       = 0xFF00897B;
    static final int   VO_COLOR_WAITING        = 0xFF1A5C4A;
    static final int   VO_COLOR_EXPIRED        = 0xFF555555;
    static final int   VO_LABEL_COLOR          = 0xFFFFFFFF;
    static final int   VO_SUBLABEL_COLOR       = 0xCCFFFFFF;
    static final int   VO_WAITING_LABEL_COLOR  = 0xCCFFFFFF;
    static final int   VO_EXPIRED_LABEL_COLOR  = 0x99FFFFFF;
    static final int   VO_OPENED_AT_COLOR      = 0x77FFFFFF;
    static final int   VO_TIME_COLOR           = 0xAAFFFFFF;
    static final int   VO_TIME_WAITING_COLOR   = 0x88FFFFFF;
    static final String VO_LOCK_GLYPH          = "\uD83D\uDD12"; // 🔒
    static final String VO_EYE_GLYPH           = "\uD83D\uDC41"; // 👁
    static final String VO_LABEL_TEXT          = "View Once";
    static final String VO_WAITING_LABEL_TEXT  = "Waiting to be opened";

    // ── "Watched your reel" / "Seen your status" system bubbles — mirrors
    // item_reel_seen_bubble.xml / item_status_seen_bubble.xml: unlike every
    // other mode this view supports, these have a circular avatar sitting
    // OUTSIDE/left of the bubble itself (not a card-internal avatar like
    // reelAvatarBitmap/contactAvatarBitmap), always left-aligned (these
    // system rows only ever render on the "received" side — the reel/
    // status owner's side). The bubble that follows is a normal rounded
    // card (own solid colour, not the sent/received theme) containing an
    // optional thumbnail + play/eye overlay, an icon+label row, an
    // optional sender name (groups), and a time line. ──
    static final float SEEN_AVATAR_SIZE_DP       = 36f;
    static final float SEEN_AVATAR_GAP_DP        = 8f;
    static final float SEEN_CARD_CORNER_DP       = 14f;
    static final float SEEN_CARD_PAD_H_DP        = 12f;
    static final float SEEN_CARD_PAD_END_DP      = 14f;
    static final float SEEN_CARD_PAD_TOP_DP      = 8f;
    static final float SEEN_CARD_PAD_BOTTOM_DP   = 4f;
    static final float SEEN_CARD_MIN_WIDTH_DP    = 160f;
    static final float SEEN_THUMB_W_DP           = 120f;
    static final float SEEN_THUMB_H_DP           = 80f;
    static final float SEEN_THUMB_MARGIN_BOTTOM_DP = 6f;
    // MODERNIZE: thumbnail used to be drawn as a hard-cornered rectangle —
    // every other card/thumbnail in the app (link-preview, reel-share,
    // media bubbles) rounds its corners; this was the one holdout that
    // read as visually outdated next to them. Matches the same corner
    // radius family as the link-preview thumb band (LINK_PREVIEW_CORNER_DP).
    static final float SEEN_THUMB_CORNER_DP       = 10f;
    static final float SEEN_OVERLAY_ICON_SP      = 22f;
    static final float SEEN_ICON_TEXT_SP         = 14f;
    static final float SEEN_ICON_LABEL_GAP_DP    = 5f;
    static final float SEEN_LABEL_TEXT_SP        = 14f;
    static final float SEEN_NAME_TEXT_SP         = 11f;
    static final float SEEN_NAME_GAP_TOP_DP      = 1f;
    static final float SEEN_TIME_TEXT_SP         = 10f;
    static final float SEEN_TIME_GAP_TOP_DP      = 3f;
    static final int   SEEN_REEL_BG_COLOR        = 0xFF7F1D1D;
    static final int   SEEN_STATUS_BG_COLOR      = 0xFF4C1D95;
    // MODERNIZE: dog-ear folded-corner look (top-right corner clipped
    // diagonally + a small darker "flap" drawn over the cut, like a
    // folded note/bookmark) instead of a plain 4-corner rounded card —
    // see SeenBubbleRenderer.draw().
    static final float SEEN_CARD_FOLD_DP         = 15f;

    // ── Call-entry pill — mirrors item_call_entry_bubble.xml: a small
    // rounded pill (same solid purple as the seen-bubble card, 14dp
    // corner) holding an icon glyph + italic-free label + " • " dot +
    // timestamp all on one row, no reply/reactions/pinned/footer-tick —
    // it's a plain system row, aligned to the caller's side via the
    // normal bubbleLeft/sent convention (sent = "I placed this call"). ──
    static final float CALL_ENTRY_PAD_H_DP          = 16f;
    static final float CALL_ENTRY_PAD_V_DP           = 7f;
    static final float CALL_ENTRY_MIN_WIDTH_DP       = 180f;
    static final float CALL_ENTRY_ICON_LABEL_GAP_DP  = 6f;
    static final float CALL_ENTRY_ICON_SP            = 15f;
    static final float CALL_ENTRY_LABEL_SP           = 13f;
    static final float CALL_ENTRY_DOT_SP             = 10f;
    static final float CALL_ENTRY_TIME_SP            = 10f;
    static final String CALL_ENTRY_DOT_TEXT          = "  \u2022  ";
    static final int   CALL_ENTRY_TIME_COLOR         = 0xFF94A3B8; // text_muted
    static final int   SEEN_THUMB_BG_COLOR       = 0xFF2A2A2A;
    static final int   SEEN_LABEL_COLOR          = 0xFFFFFFFF;
    static final int   SEEN_NAME_COLOR           = 0xFF4FC3F7; // brand_primary-ish accent
    static final int   SEEN_TIME_COLOR           = 0xB3CCCCCC;
    static final int   SEEN_AVATAR_PLACEHOLDER_COLOR = 0xFF3A3A3A;
    static final int   SEEN_OVERLAY_ICON_COLOR   = 0xFFFFFFFF;
    static final String SEEN_REEL_ICON_GLYPH     = "\uD83C\uDFAC"; // 🎬
    static final String SEEN_STATUS_ICON_GLYPH   = "\uD83D\uDC41"; // 👁
    static final String SEEN_REEL_LABEL_TEXT     = "Watched your reel";
    static final String SEEN_STATUS_LABEL_TEXT   = "Seen your status";
    static final String SEEN_REEL_PLAY_GLYPH     = "\u25B6";
    static final String SEEN_STATUS_EYE_GLYPH    = "\uD83D\uDC41"; // 👁

    // ── Poll-card — mirrors layout_msg_poll.xml exactly: a dark card
    // rendered inside the normal bubble background. Header row (poll icon
    // + "POLL" label + open/closed chip), question StaticLayout, subtitle,
    // N option rows (fill bar + radio icon + text + pct), total-votes footer. ──
    static final float POLL_CARD_WIDTH_DP         = 220f;
    static final float POLL_PADDING_H_DP          = 12f;
    static final float POLL_PADDING_TOP_DP        = 10f;
    static final float POLL_PADDING_BOTTOM_DP     = 10f;
    static final float POLL_HEADER_ICON_SIZE_DP   = 15f;
    static final float POLL_HEADER_ICON_MARGIN_DP = 6f;
    static final float POLL_HEADER_TEXT_SP        = 10f;
    static final float POLL_CHIP_PAD_H_DP         = 6f;
    static final float POLL_CHIP_PAD_V_DP         = 2f;
    static final float POLL_CHIP_CORNER_DP        = 9f;
    static final float POLL_CHIP_TEXT_SP          = 9f;
    static final float POLL_QUESTION_TEXT_SP      = 13.5f;
    static final float POLL_QUESTION_GAP_DP       = 6f;
    static final float POLL_SUBTITLE_TEXT_SP      = 10f;
    static final float POLL_SUBTITLE_GAP_DP       = 2f;
    static final float POLL_OPTION_GAP_DP         = 5f;
    static final float POLL_OPTION_PAD_H_DP       = 9f;
    static final float POLL_OPTION_PAD_V_DP       = 8f;
    static final float POLL_OPTION_CORNER_DP      = 10f;
    static final float POLL_OPTION_ICON_SIZE_DP   = 14f;
    static final float POLL_OPTION_ICON_MARGIN_DP = 7f;
    static final float POLL_OPTION_TEXT_SP        = 12.5f;
    static final float POLL_OPTION_PCT_SP         = 11f;
    static final float POLL_OPTIONS_GAP_DP        = 8f;
    static final float POLL_FOOTER_GAP_DP         = 8f;
    static final float POLL_FOOTER_TEXT_SP        = 10f;
    static final int   POLL_HEADER_ICON_COLOR     = 0xB3FFFFFF;
    static final int   POLL_CHIP_NEUTRAL_BG       = 0x26FFFFFF;
    static final int   POLL_CHIP_CLOSED_BG        = 0x40EF4444;
    static final int   POLL_CHIP_TEXT_COLOR       = 0xFFFFFFFF;
    static final int   POLL_QUESTION_COLOR        = 0xFFFFFFFF;
    static final int   POLL_SUBTITLE_COLOR        = 0x99FFFFFF;
    static final int   POLL_OPTION_BG             = 0x1AFFFFFF;
    static final int   POLL_OPTION_VOTED_BG       = 0x1F5B5BF6;
    static final int   POLL_OPTION_FILL_COLOR     = 0x3D5B5BF6;
    static final int   POLL_OPTION_FILL_LEADER    = 0x59D4AF37; // COLOR/SIGNATURE: gold "leading option" accent — ties to the same gold used for read-ticks/waveform, reads as a trophy/winner cue
    static final int   POLL_LEADER_STROKE_COLOR   = 0xFFD4AF37; // COLOR: matching gold border for the leading option
    static final int   POLL_OPTION_FILL_NEUTRAL   = 0x26FFFFFF;
    static final int   POLL_OPTION_TEXT_COLOR     = 0xFFFFFFFF;
    static final int   POLL_OPTION_PCT_COLOR      = 0xCCFFFFFF;
    static final int   POLL_FOOTER_TEXT_COLOR     = 0x99FFFFFF;
    static final int   POLL_STROKE_COLOR          = 0x1FFFFFFF;
    static final int   POLL_VOTED_STROKE_COLOR    = 0xFF4CAF50;
    static final float POLL_STROKE_WIDTH_DP        = 1.0f;


    // ── Link-preview card — mirrors layout_msg_link_preview.xml
    // (stub_link_preview): optional OG-image thumbnail (match-width ×
    // 120dp, centerCrop) on top, then a padded text column with the
    // domain (10sp, caps, gold) and a bold 2-line title below it. Only
    // meaningful alongside the plain-text bind() mode — stacks directly
    // below the message text, above the footer row (see onMeasure's
    // plain-text branch and drawLinkPreview). Unlike the legacy
    // ViewStub's fixed 280dp (@dimen/msg_bubble_max_width) width, the
    // card here is sized to this view's own maxTextWidth column so it
    // never forces the bubble wider than the screen actually allows. ──
    static final float LINK_PREVIEW_GAP_TOP_DP      = 6f; // gap between message text and the card
    static final float LINK_PREVIEW_CORNER_DP       = 6f; // matches bg_reply_preview_sent/received's 6dp radius
    static final float LINK_PREVIEW_THUMB_HEIGHT_DP = 120f;
    static final float LINK_PREVIEW_PAD_H_DP        = 10f;
    static final float LINK_PREVIEW_PAD_TOP_DP      = 8f;
    static final float LINK_PREVIEW_PAD_BOTTOM_DP   = 8f;
    static final float LINK_PREVIEW_DOMAIN_SP       = 10f;
    static final float LINK_PREVIEW_TITLE_SP        = 12f;
    static final float LINK_PREVIEW_DESC_SP         = 10.5f;
    static final float LINK_PREVIEW_TITLE_GAP_DP    = 2f; // gap between domain and title lines
    static final int   LINK_PREVIEW_DOMAIN_COLOR    = 0xFFFFD54F;
    static final int   LINK_PREVIEW_TITLE_COLOR     = 0xFFFFFFFF;
    static final int   LINK_PREVIEW_THUMB_PLACEHOLDER_COLOR = 0xFF2A2A2A;

    // OnBubbleClickListener and GridItem now live in their own files
    // (OnBubbleClickListener.java / GridItem.java, same package) — feature-
    // based file split, no behavior change.

    final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint footerPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // PERF ADV: style/strokeCap never change per-bubble, and strokeWidth
    // only depends on density (constant for the view's lifetime) — only the
    // COLOR changes per-bind (grey/gold, set via setDeliveryStatus()/bind()).
    // These three used to be re-set inside drawTick() on EVERY single
    // onDraw() call for EVERY visible tick — real wasted work during fast
    // scroll for values that never actually change. Set once in the
    // constructor instead (needs `density`, so can't be a field initializer
    // here — see the constructor body below).
    final RectF bubbleRect = new RectF();

    // ── In-chat search highlight (ChatSearchController) ─────────────────
    // Drawn straight on this Canvas behind the message glyphs — no child
    // TextView, no Spannable, no extra measure/layout pass. Set via
    // setSearchHighlight() from MessagePagingAdapter's PAYLOAD_SEARCH fast
    // path, which only touches currently-bound (visible) holders and just
    // calls invalidate() here, never notifyDataSetChanged()/requestLayout()
    // — so typing in the search box costs a few repaints of on-screen
    // bubbles, not a rebind of the whole chat or a scroll-position jump.
    private String searchHighlightQuery = null;
    private final Paint searchHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.Path searchHighlightPathScratch = new android.graphics.Path();
    {
        searchHighlightPaint.setColor(0x99FFEB3B); // v826: translucent yellow (drawn over cached glyphs in overlay layer)
        searchHighlightPaint.setStyle(Paint.Style.FILL);
    }

    /**
     * Sets (or clears, with null/empty) the search query whose occurrences
     * in this bubble's plain text should be painted with a yellow highlight
     * behind the glyphs. No-ops (skips the invalidate()) when the query
     * hasn't actually changed, so re-binding an already-highlighted row
     * during Prev/Next navigation doesn't repaint it for nothing.
     */
    public void setSearchHighlight(@Nullable String query) {
        String norm = (query != null && !query.isEmpty()) ? query : null;
        if (java.util.Objects.equals(norm, searchHighlightQuery)) return;
        searchHighlightQuery = norm;
        // v826: highlight now lives in the dynamic overlay layer, so toggling
        // it must NOT mark the cached bubble display list dirty. super.invalidate()
        // bypasses the overridden invalidate() (which sets fullBubbleDirty).
        super.invalidate();
    }

    /**
     * Paints one yellow rectangle (per line, for wrapped matches) behind
     * every occurrence of the active search query in {@code messageText}.
     * Uses {@link StaticLayout#getSelectionPath} against the already-built
     * {@link #textLayout} — the same primitive TextView itself uses to draw
     * text selection — so a match that wraps across two lines gets two
     * correctly-split rectangles for free, no manual line math needed.
     * MUST be called from inside the same canvas.translate() the text
     * itself draws in, and BEFORE textLayout.draw(canvas), so the glyphs
     * paint on top of the highlight instead of being covered by it.
     */
    private void drawSearchHighlight(Canvas canvas) {
        if (searchHighlightQuery == null || textLayout == null || messageText.isEmpty()) return;
        String lq = searchHighlightQuery.toLowerCase(java.util.Locale.getDefault());
        String lt = messageText.toLowerCase(java.util.Locale.getDefault());
        int idx = 0;
        while ((idx = lt.indexOf(lq, idx)) != -1) {
            int end = idx + lq.length();
            searchHighlightPathScratch.reset();
            textLayout.getSelectionPath(idx, end, searchHighlightPathScratch);
            canvas.drawPath(searchHighlightPathScratch, searchHighlightPaint);
            idx = end;
        }
    }

    // ── PERF: background-precomputed plain-text StaticLayout cache ─────
    //
    // ChatActivity#entityToModel() runs on ioExecutor (see
    // PagingDataTransforms.map(...) in attachPagerWithKey()) — i.e. off
    // the UI thread, before a message ever reaches the adapter. That's a
    // free window to build a plain-text message's StaticLayout ahead of
    // time so onMeasure() below can skip StaticLayout.Builder...build()
    // (the actual text-shaping/line-breaking cost) during a fast fling
    // and just reuse the cached result — a plain synchronized HashMap
    // lookup instead.
    //
    // SAFETY — this deliberately avoids the exact bug class described in
    // MessagePagingAdapter's `asyncTextEnabled` javadoc (a swapped-in
    // layout disagreeing with what was already on screen): the cache is
    // only ever populated BEFORE a message reaches the adapter, never
    // after a view has been bound/shown, and onMeasure() makes exactly
    // one synchronous choice per bind — cache hit or a fresh build — with
    // no second pass, ever. The key includes the exact target width, so
    // a stale/mismatched entry (e.g. the screen rotated between
    // precompute and bind) is simply a cache miss, which falls back to
    // the identical StaticLayout.Builder call this code has always used.
    // Worst case is "no speedup," never wrong content.
    //
    // The cache doesn't key on message ID at all — two different messages
    // with identical text and identical width legitimately produce the
    // identical StaticLayout, so keying purely on (text, width) is both
    // simpler and correct, and sidesteps ever having to thread a message
    // ID through bind()'s signature.
    //
    // Each entry owns its own dedicated TextPaint (built fresh, never the
    // view's shared per-instance `textPaint` field, which elsewhere in
    // this class doubles as scratch space for file-card name/meta
    // measurement and the deleted-message italic override) so a cached
    // layout's appearance can never be affected by an unrelated Paint
    // mutation happening on some other view or some other code path.
    // Only plain, non-deleted text bubbles use this cache.
    // PERF: bumped from 150 — this cache now also serves single-image/video
    // and media-group captions (see isMedia/isMediaGroup measure branches),
    // not just plain text bubbles, so it holds more distinct entries per
    // screenful of chat than before.
    // v1442 PERF: 220 -> 512 (shared by text + captions; group chats also bake 2 widths per received message)
    // and LinkedHashMap(accessOrder) + one global lock -> 4 striped LruCaches, so the UI-thread get() no longer
    // queues behind every background put() on a single monitor (only 1 in 4 collide).
    private static final int TEXT_LAYOUT_CACHE_CAPACITY = 512;
    private static final class TextLayoutLru {
        private static final int STRIPES = 4;   // power of two
        private final android.util.LruCache<Long, CachedTextLayout>[] stripes;
        @SuppressWarnings("unchecked")
        TextLayoutLru(int capacity) {
            stripes = new android.util.LruCache[STRIPES];
            final int per = Math.max(8, capacity / STRIPES);
            for (int i = 0; i < STRIPES; i++) stripes[i] = new android.util.LruCache<>(per);
        }
        private android.util.LruCache<Long, CachedTextLayout> stripe(long key) {
            int h = (int) (key ^ (key >>> 32));
            h ^= (h >>> 16);
            return stripes[h & (STRIPES - 1)];
        }
        CachedTextLayout get(long key) { return stripe(key).get(key); }
        void put(long key, CachedTextLayout v) { stripe(key).put(key, v); }
        void clear() { for (android.util.LruCache<Long, CachedTextLayout> c : stripes) c.evictAll(); }
        /** Keeps only the hottest quarter of every stripe. */
        void trimToQuarter() {
            for (android.util.LruCache<Long, CachedTextLayout> c : stripes) c.trimToSize(Math.max(1, c.size() / 4));
        }
    }
    private static final TextLayoutLru sTextLayoutCache = new TextLayoutLru(TEXT_LAYOUT_CACHE_CAPACITY);

    /**
     * v1442: cache read that also verifies the source text. textLayoutKey() is only a 32-bit hash + length + width,
     * so two different messages could collide and show the wrong text; String.equals short-circuits on identity
     * (the common case: same String instance) and on length, so the check is effectively free.
     */
    private static CachedTextLayout getCachedText(long key, String text) {
        final CachedTextLayout c = sTextLayoutCache.get(key);
        if (c == null) return null;
        final String src = c.src;
        return (src != null && src.equals(text)) ? c : null;
    }

    // ── v971 DELETED-BUBBLE PERF ─────────────────────────────────────────────
    // A deleted bubble only ever shows one of TWO fixed strings, but it used to bypass the layout cache
    // entirely (a fresh StaticLayout + italic Typeface.create() on every measure) and could never take the
    // identical-rebind fast path in bind() (alpha 153 made the colour compare fail), so it was re-measured,
    // re-recorded and re-drawn on every chat open. Now: one static italic Typeface, a tiny dedicated layout
    // cache (never evicted by the 220-entry text LRU) prewarmed off the UI thread, and a stable layout/text
    // identity so every deleted bubble of the same side/width shares ONE recorded RenderNode.
    static final String DELETED_TEXT_SENT = "You deleted this message";
    static final String DELETED_TEXT_RECV = "This message was deleted";
    private static final Typeface DELETED_TYPEFACE = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC);
    private static final int DELETED_LAYOUT_CACHE_CAPACITY = 16;
    private static final Object sDeletedLayoutLock = new Object();
    private static final java.util.LinkedHashMap<Long, CachedTextLayout> sDeletedLayoutCache =
            new java.util.LinkedHashMap<Long, CachedTextLayout>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<Long, CachedTextLayout> eldest) {
                    return size() > DELETED_LAYOUT_CACHE_CAPACITY;
                }
            };

    private static CachedTextLayout buildDeletedEntry(String text, int width, TextPaint paint) {
        try {
            StaticLayout l = StaticLayout.Builder
                    .obtain(text, 0, text.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1f)
                    .setIncludePad(false)
                    .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build();
            return new CachedTextLayout(l);
        } catch (Exception ex) {
            return null;   // caller falls back to the plain synchronous build
        }
    }

    /** Call off the UI thread: warms the (sent / received) deleted-placeholder layout at the calibrated width. */
    public static void precomputeDeletedLayoutIfPossible(boolean sent) {
        precomputeDeletedLayoutIfPossible(sent, false);
    }

    /** v1442: group variant — a received group bubble also measures at (base - avatar gutter), so bake that too. */
    public static void precomputeDeletedLayoutIfPossible(boolean sent, boolean group) {
        final int base = sBaseTextWidth > 0 ? sBaseTextWidth : sLastKnownMaxTextWidth;
        if (base <= 0) return;
        bakeDeletedLayout(sent, base);
        final int gut = sTextGutterPx;
        if (group && !sent && gut > 0 && base - gut > 0) bakeDeletedLayout(false, base - gut);
    }

    private static void bakeDeletedLayout(boolean sent, int width) {
        final String t = sent ? DELETED_TEXT_SENT : DELETED_TEXT_RECV;
        final long key = textLayoutKey(t, width, sent);
        synchronized (sDeletedLayoutLock) {
            if (sDeletedLayoutCache.containsKey(key)) return;
        }
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(sp2pxStatic(TEXT_SIZE_SP));
        p.setTypeface(DELETED_TYPEFACE);
        p.setAlpha(DELETED_TEXT_ALPHA);
        CachedTextLayout e = buildDeletedEntry(t, width, p);
        if (e == null) return;
        synchronized (sDeletedLayoutLock) { sDeletedLayoutCache.put(key, e); }
    }

    /**
     * PERF: allocation-free cache key (was a String concat "len_hash_width" built on every
     * onMeasure of every text/caption bubble). 32-bit hash | 16-bit length | 16-bit width.
     */
    static long textLayoutKey(String text, int width, boolean sent) {
        // v891: 32-bit hash | 15-bit length | 1 sent bit | 16-bit width. The sent bit keeps a sent and a
        // received bubble of the same text from sharing ONE layout (whose paint colour is overwritten per measure).
        return ((long) text.hashCode() << 32)
                | ((long) (Math.min(text.length(), 0x7FFF)) << 17)
                | (sent ? (1L << 16) : 0L)
                | (long) (width & 0xFFFF);
    }

    private static final class CachedTextLayout {
        final StaticLayout layout;
        /** v1442: original message text this layout was built for (collision check in getCachedText). */
        String src;
        // v891 PERF: O(1) onMeasure — line stats are computed ONCE here (background thread), not per measure
        // (maxLineWidth() used to loop over every line of the layout on every measure; 100+ lines when expanded).
        final int lineCount, maxLineW, lastLineW;
        // v891 PERF: the collapsed ("Read more") layout is built lazily, only for bubbles that are really measured
        // collapsed, instead of eagerly for every long message in the paging window.
        private StaticLayout collapsed;
        private int collapsedMaxLineW, collapsedLastLineW;
        private boolean collapsedTried;
        private boolean collapsedUsed;      // a real measure consumed it -> never dropped by the prewarm LRU
        CachedTextLayout(StaticLayout layout) {
            this.layout = layout;
            final int n = layout.getLineCount();
            int m = 0;
            for (int i = 0; i < n; i++) m = Math.max(m, (int) Math.ceil(layout.getLineWidth(i)));
            this.lineCount = n;
            this.maxLineW = m;
            this.lastLineW = n > 0 ? (int) Math.ceil(layout.getLineWidth(n - 1)) : 0;
        }
        /** Lazily built collapsed layout (same paint as {@link #layout}); null when the text is short. */
        synchronized StaticLayout collapsed() {
            if (!collapsedTried) {
                collapsedTried = true;
                if (lineCount > MAX_COLLAPSED_LINES) {
                    collapsed = buildCollapsedLayout(layout.getText(), layout.getPaint(), layout.getWidth(), layout);
                    if (collapsed != null) {
                        final int n = collapsed.getLineCount();
                        int m = 0;
                        for (int i = 0; i < n; i++) m = Math.max(m, (int) Math.ceil(collapsed.getLineWidth(i)));
                        collapsedMaxLineW = m;
                        collapsedLastLineW = n > 0 ? (int) Math.ceil(collapsed.getLineWidth(n - 1)) : 0;
                    }
                }
            }
            return collapsed;
        }
        /** Measure-side accessor: same as collapsed() but pins the entry against prewarm-LRU drops. */
        synchronized StaticLayout collapsedUsed() { collapsedUsed = true; return collapsed(); }
        synchronized void dropPrewarmedCollapsed() {
            if (collapsedUsed) return;
            collapsed = null; collapsedTried = false;
        }
        synchronized int collapsedMaxLineW() { return collapsedMaxLineW; }
        synchronized int collapsedLastLineW() { return collapsedLastLineW; }
    }

    /**
     * v891: builds the ellipsized "Read more" layout from the FULL layout's first MAX_COLLAPSED_LINES+1 lines only.
     * Greedy line breaking (BREAK_STRATEGY_SIMPLE) makes lines 1..MAX identical to the full layout, and keeping the
     * start of line MAX+1 in range keeps the END-ellipsis behaviour identical, but the text that gets shaped/measured
     * is a few hundred chars instead of the whole (possibly multi-thousand-char) message.
     * @return null on any failure (callers fall back to the old full-text build)
     */
    static StaticLayout buildCollapsedLayout(CharSequence src, TextPaint paint, int width, StaticLayout full) {
        try {
            int end = src.length();
            if (full != null && full.getLineCount() > MAX_COLLAPSED_LINES) {
                end = Math.min(end, full.getLineEnd(MAX_COLLAPSED_LINES));
            }
            return StaticLayout.Builder.obtain(src, 0, end, paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1f)
                    .setIncludePad(false)
                    .setMaxLines(MAX_COLLAPSED_LINES)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build();
        } catch (Exception e) {
            return null;
        }
    }

    /** v891: sent/received flag for off-UI-thread precompute (same uid source the chat screens use). */
    static boolean isSentByCurrentUser(String senderId) {
        try {
            String uid = com.google.firebase.auth.FirebaseAuth.getInstance().getUid();
            return uid != null && uid.equals(senderId);
        } catch (Throwable t) {
            return false;
        }
    }

    // ── PERF/STABILITY: onTrimMemory hook for all four static layout caches ──
    // Previously these four LinkedHashMaps were ONLY size-bounded (LRU via
    // removeEldestEntry) — capacity, not memory pressure, was the sole
    // eviction trigger. Every StaticLayout/float[] entry lives for the rest
    // of the process regardless of what Android is telling the app about
    // available memory, so on a real low-memory signal (background app
    // getting killed for RAM, or a foreground RUNNING_CRITICAL warning) this
    // was pure dead weight competing with everything else for the same
    // headroom — no different from the exact class of bug already fixed for
    // Glide/video caches in CallxApp#onTrimMemory. Wired into that same
    // dispatch (see CallxApp#onTrimMemory) so this follows the identical
    // MODERATE=partial / COMPLETE=full convention used there and in
    // LastMessagesCache#trimMemory. Nothing here is a correctness
    // dependency — every entry is trivially rebuilt (StaticLayout.Builder /
    // generateAudioLevels) the next time that row binds, so clearing is
    // always safe, just a one-frame cost on next bind for whatever was
    // evicted.
    public static void trimMemory(int level) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            trimSharedNodesOnMain(true);
            sTextLayoutCache.clear();
            synchronized (sDeletedLayoutLock) { sDeletedLayoutCache.clear(); }
            synchronized (sPollOptionLayoutCacheLock) { sPollOptionLayoutCache.clear(); }
            synchronized (sReplyLayoutCacheLock) { sReplyLayoutCache.clear(); }
            synchronized (sAudioLevelsCacheLock) { sAudioLevelsCache.clear(); }
            synchronized (sAudioWaveformMaskCacheLock) { sAudioWaveformMaskCache.clear(); }
            synchronized (sPollQuestionLayoutCacheLock) { sPollQuestionLayoutCache.clear(); }
            synchronized (sReelCaptionLayoutCacheLock) { sReelCaptionLayoutCache.clear(); }
            synchronized (sLocationAddressLayoutCacheLock) { sLocationAddressLayoutCache.clear(); }
            synchronized (sLinkTitleLayoutCacheLock) { sLinkTitleLayoutCache.clear(); }
        } else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            trimSharedNodesOnMain(false);
            sTextLayoutCache.trimToQuarter();
            trimToQuarter(sPollOptionLayoutCacheLock, sPollOptionLayoutCache, POLL_OPTION_LAYOUT_CACHE_CAPACITY);
            trimToQuarter(sReplyLayoutCacheLock, sReplyLayoutCache, REPLY_LAYOUT_CACHE_CAPACITY);
            trimToQuarter(sAudioLevelsCacheLock, sAudioLevelsCache, AUDIO_LEVELS_CACHE_CAPACITY);
            trimToQuarter(sPollQuestionLayoutCacheLock, sPollQuestionLayoutCache, POLL_QUESTION_LAYOUT_CACHE_CAPACITY);
            trimToQuarter(sReelCaptionLayoutCacheLock, sReelCaptionLayoutCache, REEL_CAPTION_LAYOUT_CACHE_CAPACITY);
            trimToQuarter(sLocationAddressLayoutCacheLock, sLocationAddressLayoutCache, LOCATION_ADDRESS_LAYOUT_CACHE_CAPACITY);
            trimToQuarter(sLinkTitleLayoutCacheLock, sLinkTitleLayoutCache, LINK_TITLE_LAYOUT_CACHE_CAPACITY);
            // Even after the grayscale-mask revision (1 byte/pixel, no
            // RGB), these are still the largest individual entries of any
            // of these five caches, so on real memory pressure (not just
            // COMPLETE) trim them down to an eighth rather than a quarter
            // — same trimToQuarter() helper, just called with a
            // pre-halved target capacity.
            trimToQuarter(sAudioWaveformMaskCacheLock, sAudioWaveformMaskCache,
                    Math.max(4, AUDIO_WAVEFORM_MASK_CACHE_CAPACITY / 2));
        }
    }

    /** Drops the least-recently-used 3/4 of a bounded access-ordered LinkedHashMap, keeping only its hottest quarter. */
    private static void trimToQuarter(Object lock, java.util.LinkedHashMap<?, ?> map, int fullCapacity) {
        synchronized (lock) {
            int target = Math.max(1, fullCapacity / 4);
            java.util.Iterator<?> it = map.entrySet().iterator();
            int toRemove = map.size() - target;
            while (toRemove-- > 0 && it.hasNext()) { it.next(); it.remove(); }
        }
    }

    // Self-calibrating: updated from the real onMeasure() below every time
    // any canvas bubble is actually measured, so background precompute
    // always targets the width real bubbles are really being built at —
    // no guessing at padding/margin math from raw display metrics. Stays
    // -1 (precompute disabled) until at least one real bubble has been
    // measured this process.
    private static volatile int sLastKnownMaxTextWidth = -1;
    // v1442: NON-flapping text column (no group-avatar gutter) + the gutter itself. sLastKnownMaxTextWidth flaps
    // between (base) and (base - gutter) in group chats, so precompute bakes both explicitly.
    private static volatile int sBaseTextWidth = -1;
    private static volatile int sTextGutterPx = 0;

    // ── Self-calibrated inputs for precomputeAudioWaveformBitmapsIfPossible()
    // below — same "-1 until a real bubble has actually been measured
    // this process" convention as sLastKnownMaxTextWidth just above.
    // Width/height are seeded from the real audioWaveformRect the very
    // first time an audio bubble lays out (see the isAudio branch further
    // down onMeasure/layout). No color calibration is needed here at all
    // — the shared mask cache stores a colorless coverage mask and tints
    // it at DRAW time (see sAudioWaveformMaskCache below), so a single
    // (width, height) pair covers every bubble regardless of side/theme.
    private static volatile int sLastKnownAudioWaveformWidthPx = -1;
    private static volatile int sLastKnownAudioWaveformHeightPx = -1;

    static {
        // v376 PERF: seed an estimate immediately at class-load time instead
        // of waiting for the first real bubble to be measured. Without this,
        // the very FIRST chat opened after a cold app start got zero benefit
        // from the whole background-precompute machinery below: its initial
        // page of messages finishes entityToModel() (where precompute runs,
        // off the UI thread) before any MessageBubbleCanvasView has ever
        // been measured, so every precompute call silently no-ops on
        // sLastKnownMaxTextWidth still being -1 — and onMeasure() then
        // builds every StaticLayout synchronously on exactly the screen
        // where a smooth first impression matters most.
        //
        // Approximated from the real device screen width via
        // Resources.getSystem() (same Context-free source sp2pxStatic()
        // already uses) run through the IDENTICAL formula onMeasure() uses
        // below (maxBubbleWidth = parentWidth * MAX_BUBBLE_WIDTH_FRACTION,
        // minus H_PADDING_DP*density on each side). A chat RecyclerView row
        // is essentially always full device width, so this matches the
        // real onMeasure() call in the overwhelming majority of cases.
        // When it doesn't (split-screen, a resized/rotated window before
        // this chat's first bind, an unusual density bucket) the cache key
        // simply won't match and onMeasure() falls back to a synchronous
        // build exactly as it always has — worst case no speedup, never
        // wrong content, same safety invariant documented on the cache
        // itself just above.
        try {
            android.util.DisplayMetrics dm = android.content.res.Resources.getSystem().getDisplayMetrics();
            int maxBubbleWidth = Math.round(dm.widthPixels * MAX_BUBBLE_WIDTH_FRACTION);
            int hPad = Math.round(H_PADDING_DP * dm.density);
            sLastKnownMaxTextWidth = Math.max(1, maxBubbleWidth - hPad * 2);
            sBaseTextWidth = sLastKnownMaxTextWidth;
            sTextGutterPx = Math.round((GROUP_AVATAR_SIZE_DP + GROUP_AVATAR_GAP_DP) * dm.density);
            // v979: same for the voice-note waveform. onMeasure sizes an idle audio row to
            // round(AUDIO_CONTENT_WIDTH_DP*d) and lays the waveform out as
            // contentWidth - btn - 2*gap - durSlot (layout branch: audioWaveformRect), height AUDIO_WAVEFORM_HEIGHT_DP.
            // Seeding it here lets precomputeAudioWaveformBitmapsIfPossible() bake the mask off the UI thread from
            // the very first message of a cold start (it used to wait for a real audio bubble to be laid out ->
            // the first voice note per process always built its mask synchronously inside the first draw).
            // v1267+: clamp to the real max content width (narrow phones) so the seeded mask size equals the laid-out one
            sLastKnownAudioWaveformWidthPx = Math.round(Math.min(Math.round(AUDIO_CONTENT_WIDTH_DP * dm.density), sLastKnownMaxTextWidth)
                    - (AUDIO_BTN_SIZE_DP + AUDIO_VOICE_GLYPH_GAP_DP + AUDIO_VOICE_GLYPH_SLOT_DP + AUDIO_ROW_GAP_DP + AUDIO_DUR_WIDTH_DP) * dm.density);
            sLastKnownAudioWaveformHeightPx = Math.round(AUDIO_WAVEFORM_HEIGHT_DP * dm.density);
            AudioRenderer.prewarmVoiceMicAsync(dm.density);   // v1267+: mic disc baked off-main
            AudioRenderer.prewarmMusicTileAsync(dm.density);   // v1278 (#5): song tile too
            FileTypeIcons.prewarmAsync(dm.density, Math.round(MessageBubbleCanvasView.FILE_ACTION_COL_DP * 0.76f * dm.density));   // v1284: file icons too (v1298: qualified - this static block runs before the constant's declaration)
        } catch (Exception ignored) {
            // Leave at -1 — precompute simply stays disabled until the
            // first real bind, exactly like before this fix.
        }
    }

    /**
     * Call off the UI thread — see the cache javadoc above. Safe to call
     * for every message unconditionally; it no-ops (and never throws
     * outward) for anything not eligible.
     */
    /**
     * v1129: warm the group sender-name width cache for these display names on the background executor, so
     * the first bind/measure of a run-head bubble is a cache hit. Main thread: copies the names (cheap) and returns.
     */
    public static void precomputeGroupSenderNames(@Nullable java.util.Collection<String> names) {
        if (names == null || names.isEmpty()) return;
        final java.util.ArrayList<String> copy = new java.util.ArrayList<>(names);
        final float size = sp2pxStatic(GROUP_SENDER_TEXT_SP);
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try { GroupSenderTextMetrics.warm(copy, size); } catch (Throwable ignored) {}
        });
    }

    public static void precomputeTextLayoutIfPossible(String text, boolean deleted, String senderId) {
        precomputeTextLayoutIfPossible(text, deleted, senderId, false);
    }

    /**
     * v1442: {@code group} = the message is shown in a group chat. A received group bubble can be measured with the
     * avatar gutter taken off, a sent one never is, and the single self-calibrated width flaps between the two, so
     * for received group messages BOTH columns are baked (the cache key carries the width, so a layout that is not
     * the one onMeasure() asks for is simply never used). 1:1 chats and sent bubbles bake one width only.
     */
    public static void precomputeTextLayoutIfPossible(String text, boolean deleted, String senderId, boolean group) {
        final boolean sentFlag = isSentByCurrentUser(senderId);
        if (deleted) { precomputeDeletedLayoutIfPossible(sentFlag, group); return; }
        if (text == null || text.isEmpty()) return;
        // PERF: warm the markdown + EmojiCompat span caches off the UI thread so bind()'s
        // formatBody() is a cache hit instead of a main-thread format/emoji pass (13 ms spike).
        CharSequence body = text;
        try { body = formatBody(text); } catch (Throwable ignored) {}
        final int base = sBaseTextWidth > 0 ? sBaseTextWidth : sLastKnownMaxTextWidth;
        if (base <= 0) return; // no real bubble measured yet this session
        // The cached layout must be built from the SAME spanned text bind() draws (markdown spans +
        // EmojiCompat), else a cache hit shows literal *markers* / different emoji widths and line breaks.
        // EmojiCompat not ready yet + non-ASCII text -> don't cache a layout that would differ later.
        if (body == null) body = text;
        if (!emojiCompatReady() && hasNonAscii(text)) return;
        bakeTextLayout(text, body, base, sentFlag);
        final int gut = sTextGutterPx;
        if (group && !sentFlag && gut > 0 && base - gut > 0) bakeTextLayout(text, body, base - gut, false);
    }

    private static void bakeTextLayout(String text, CharSequence body, int width, boolean sentFlag) {
        long key = textLayoutKey(text, width, sentFlag);
        if (getCachedText(key, text) != null) return;
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(sp2pxStatic(TEXT_SIZE_SP));
        paint.setTypeface(BODY_FACE);
        StaticLayout layout;
        try {
            layout = StaticLayout.Builder
                    .obtain(body, 0, body.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1f)
                    .setIncludePad(false)
                    // PERF: chat bubbles don't need justified-text quality —
                    // BREAK_STRATEGY_SIMPLE (greedy) skips the optimal-fit
                    // line-breaking pass, and HYPHENATION_FREQUENCY_NONE
                    // skips hyphenation analysis entirely. Telegram/WhatsApp
                    // use the same combo for message bubbles. Must stay
                    // identical to the sync-fallback build in onMeasure so a
                    // cache hit never differs from a cache miss.
                    .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build();
        } catch (Exception ex) {
            // Never let a background precompute failure affect anything —
            // onMeasure() simply won't find a cache entry and builds synchronously.
            return;
        }
        // v891: collapsed layout is NOT built here any more (lazy, see CachedTextLayout#collapsed()).
        final CachedTextLayout entry = new CachedTextLayout(layout);   // line stats computed off the UI thread
        entry.src = text;
        sTextLayoutCache.put(key, entry);
        // v892: bounded background prewarm of the collapsed layout for the most recently precomputed long messages
        // (the chat-open window), so their first collapsed measure is a hit instead of a main-thread build.
        if (entry.lineCount > MAX_COLLAPSED_LINES) {
            entry.collapsed();
            CachedTextLayout evicted = null;
            synchronized (sPrewarmLock) {
                sPrewarmQ.addLast(entry);
                if (sPrewarmQ.size() > PREWARM_COLLAPSED_MAX) evicted = sPrewarmQ.pollFirst();
            }
            if (evicted != null && evicted != entry) evicted.dropPrewarmedCollapsed();
        }
    }

    private static boolean emojiCompatReady() {
        try {
            return androidx.emoji2.text.EmojiCompat.get().getLoadState()
                    == androidx.emoji2.text.EmojiCompat.LOAD_STATE_SUCCEEDED;
        } catch (IllegalStateException e) { return false; }
    }

    private static boolean hasNonAscii(String t) {
        for (int i = 0, n = t.length(); i < n; i++) if (t.charAt(i) >= 0x2190) return true;
        return false;
    }

    private static final int PREWARM_COLLAPSED_MAX = 12;
    private static final Object sPrewarmLock = new Object();
    private static final java.util.ArrayDeque<CachedTextLayout> sPrewarmQ = new java.util.ArrayDeque<>();

    // PERF/CORRECTNESS: true sp conversion (TypedValue honours Android 14+ non-linear
    // font scaling; DisplayMetrics.scaledDensity is deprecated and goes stale there, which
    // made precomputed StaticLayouts break lines differently from onMeasure -> re-layout jank).
    // sAppMetrics is the app's own DisplayMetrics (captured by the first view instance);
    // Resources.getSystem() is only the fallback before any view exists. The object is
    // updated in place by the framework, and refreshed on onConfigurationChanged().
    private static volatile android.util.DisplayMetrics sAppMetrics;
    private static float sp2pxStatic(float sp) {
        android.util.DisplayMetrics dm = sAppMetrics;
        if (dm == null) dm = android.content.res.Resources.getSystem().getDisplayMetrics();
        return android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, sp, dm);
    }

    // Some paints in this view (reelCaptionPaint, locationAddressTextPaint,
    // linkTitlePaint) are sized at bind time with `TEXT_SP * density`
    // rather than true sp/scaledDensity scaling (pre-existing behavior,
    // unrelated to this cache work) — this mirrors that exactly so a
    // precomputed layout's line breaks match what onMeasure() would build.
    private static float dp2pxStatic(float dp) {
        return dp * android.content.res.Resources.getSystem().getDisplayMetrics().density;
    }

    // ── PERF: same idea as the plain-text cache above, for poll option
    // labels. Even lower-risk than the text-bubble case: pollOptionTextPaint
    // uses fixed, message-direction-independent colors (POLL_OPTION_TEXT_COLOR),
    // so a cached layout's appearance never needs any per-bind color fixup —
    // it's correct as built. The vote percentage/count next to each option
    // is drawn separately from this cached label layout, so caching the
    // label text can never show a stale vote count. ──
    private static final int POLL_OPTION_LAYOUT_CACHE_CAPACITY = 200;
    private static final Object sPollOptionLayoutCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, StaticLayout> sPollOptionLayoutCache =
            new java.util.LinkedHashMap<String, StaticLayout>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, StaticLayout> eldest) {
                    return size() > POLL_OPTION_LAYOUT_CACHE_CAPACITY;
                }
            };
    private static volatile int sLastKnownPollOptionWidth = -1;

    /** Cache key shared by precompute + onMeasure (same format as before). */
    private static String pollOptionKey(String text, int width) {
        return text.length() + "_" + text.hashCode() + "_" + width;
    }

    /**
     * v987: shared option-label builder (own fresh TextPaint, never the instance paint, because the
     * result goes into the STATIC cache). Used by the off-UI-thread precompute AND onMeasure()'s
     * miss path, so a miss is now stored and the next measure/rebind/scroll-back is a pure hit.
     */
    private static StaticLayout buildPollOptionLayout(String text, int width) {
        try {
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(POLL_OPTION_TEXT_COLOR);
            paint.setTextSize(sp2pxStatic(POLL_OPTION_TEXT_SP));
            return StaticLayout.Builder
                    .obtain(text, 0, text.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build();
        } catch (Exception ex) {
            return null;
        }
    }

    /** Call off the UI thread, same contract as precomputeTextLayoutIfPossible(). */
    public static void precomputePollOptionLayoutIfPossible(String optionText) {
        if (optionText == null || optionText.isEmpty()) return;
        int width = sLastKnownPollOptionWidth;
        if (width <= 0) return;
        String key = pollOptionKey(optionText, width);
        synchronized (sPollOptionLayoutCacheLock) {
            if (sPollOptionLayoutCache.containsKey(key)) return;
        }
        StaticLayout layout = buildPollOptionLayout(optionText, width);
        if (layout == null) return;
        synchronized (sPollOptionLayoutCacheLock) {
            sPollOptionLayoutCache.put(key, layout);
        }
    }

    // v987: "0%".."100%" built once; PollRenderer used to allocate `pct + "%"` per option per record.
    static final String[] POLL_PCT_STRINGS = new String[101];
    static {
        for (int i = 0; i <= 100; i++) POLL_PCT_STRINGS[i] = i + "%";
    }

    // ── PERF ADV: background-precomputed reply-preview StaticLayout cache ──
    //
    // Same technique as sTextLayoutCache above, applied to the reply-preview
    // strip (sender name + quoted text) that sits above a huge fraction of
    // real-world messages — replies are one of the most common message
    // shapes in this app, yet until now replySenderLayout/replyTextLayout
    // were always built synchronously in onMeasure(), on every bind.
    //
    // COLOR SAFETY — this is the one place a naive copy of the plain-text
    // pattern would be wrong: reply-preview color legitimately differs by
    // message direction (sent vs received uses different sender/text
    // colors), so two different messages with identical quoted text could
    // hash to the same cache entry but need different colors. Baking a
    // color into the cached layout at build/bind time (like the plain-text
    // cache does) would risk one view's color bleeding into another's, since
    // several RecyclerView rows may bind before any of them actually draws.
    //
    // Fix: cached layouts are built with their own dedicated TextPaint (an
    // arbitrary placeholder color, never drawn as-is), and the *real* color
    // is written onto that paint immediately before each draw() call — see
    // the reply-preview draw site below — never at measure/bind time. A
    // plain color mutation doesn't touch line-breaking/geometry, so this is
    // safe even when the exact same cached StaticLayout instance is shared
    // and drawn by several different rows (sequentially, same UI thread)
    // with different colors across a single frame.
    private static final int REPLY_LAYOUT_CACHE_CAPACITY = 200;
    private static final Object sReplyLayoutCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, CachedReplyLayout> sReplyLayoutCache =
            new java.util.LinkedHashMap<String, CachedReplyLayout>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, CachedReplyLayout> eldest) {
                    return size() > REPLY_LAYOUT_CACHE_CAPACITY;
                }
            };

    private static final class CachedReplyLayout {
        final StaticLayout senderLayout;
        final StaticLayout textLayout;
        CachedReplyLayout(StaticLayout senderLayout, StaticLayout textLayout) {
            this.senderLayout = senderLayout;
            this.textLayout = textLayout;
        }
    }

    // Self-calibrating, same idea as sLastKnownMaxTextWidth — two variants
    // because a reply thumbnail (image/video quoted) shrinks the available
    // text column width by REPLY_THUMB_SIZE_DP + margins.
    private static volatile int sLastKnownReplyWidthNoThumb = -1;
    private static volatile int sLastKnownReplyWidthWithThumb = -1;
    private static volatile int[] sReplySeedCols;   // v1412: see the seed block below

    static {
        // v1411 PERF: seed the reply text-column widths at class-load, exactly like sLastKnownMaxTextWidth above.
        // They used to stay -1 until a real reply bubble was measured, so on the FIRST chat open of a process
        // precomputeReplyLayoutIfPossible() silently no-opped and every visible reply strip built its two
        // StaticLayouts on the main thread inside onMeasure(). Same formula as the reply branch of onMeasure():
        //   colW = maxTextWidth - bar - 2*padH [- thumb - 2*thumbMargin].
        // Declared AFTER the two fields on purpose: their "= -1" initializers would otherwise overwrite the seed.
        // A mismatch (group avatar gutter, split-screen) only means a cache-key miss -> the old synchronous build.
        try {
            final int mtw = sLastKnownMaxTextWidth;
            if (mtw > 0) {
                final float d = android.content.res.Resources.getSystem().getDisplayMetrics().density;
                final int bar = Math.round(REPLY_BAR_WIDTH_DP * d);
                final int padH = Math.round(REPLY_PADDING_H_DP * d);
                final int thumb = Math.round(REPLY_THUMB_SIZE_DP * d);
                final int thumbM = Math.round(REPLY_THUMB_MARGIN_DP * d);
                sLastKnownReplyWidthNoThumb = Math.max(1, mtw - bar - padH * 2);
                sLastKnownReplyWidthWithThumb = Math.max(1, mtw - bar - padH * 2 - thumb - thumbM * 2);
                // v1412: group chats measure received bubbles with the avatar gutter taken off and sent bubbles
                // without it, so the self-calibrated widths above flap between the two. These are the fixed,
                // non-flapping columns used by precomputeReplyLayoutForGroupIfPossible():
                // {noThumb, noThumb+gutter, withThumb, withThumb+gutter}.
                final int gut = Math.round((GROUP_AVATAR_SIZE_DP + GROUP_AVATAR_GAP_DP) * d);
                final int noT = Math.max(1, mtw - bar - padH * 2);
                final int wT = Math.max(1, mtw - bar - padH * 2 - thumb - thumbM * 2);
                sReplySeedCols = new int[] {
                        noT, Math.max(1, mtw - gut - bar - padH * 2),
                        wT,  Math.max(1, mtw - gut - bar - padH * 2 - thumb - thumbM * 2) };
            }
        } catch (Exception ignored) {
            // stay -1: precompute simply waits for the first measured reply bubble, as before
        }
    }

    /**
     * v1411: single source of truth for "does this reply reserve a thumbnail slot" — MUST match the adapter's
     * replyHasThumbSrc (an E2E-encrypted base64 thumb is NOT drawable, so it must not count). Used by the
     * background precompute so its width variant (with/without thumb) equals the one onMeasure() will ask for.
     */
    public static boolean replyHasThumbSrc(@Nullable String mediaUrl, @Nullable String thumbBase64) {
        if (mediaUrl != null && !mediaUrl.isEmpty()) return true;
        return thumbBase64 != null && !thumbBase64.isEmpty()
                && !com.callx.app.utils.E2EEncryptionManager.isEncrypted(thumbBase64)
                && !com.callx.app.utils.GroupE2EManager.isEncrypted(thumbBase64);
    }

    /**
     * Call off the UI thread (see entityToModel()/PagingDataTransforms.map
     * call sites). Safe to call unconditionally for every message; no-ops
     * for anything not eligible (no reply, or no calibrated width yet).
     */
    public static void precomputeReplyLayoutIfPossible(String senderName, String text, boolean hasThumb) {
        if (text == null || text.isEmpty()) return;
        String sender = senderName != null ? senderName : "";
        int width = hasThumb ? sLastKnownReplyWidthWithThumb : sLastKnownReplyWidthNoThumb;
        if (width <= 0) return; // no real reply bubble measured yet this session
        String key = replyCacheKey(sender, text, width);
        synchronized (sReplyLayoutCacheLock) {
            if (sReplyLayoutCache.containsKey(key)) return;
        }
        CachedReplyLayout built = buildReplyLayoutPair(sender, text, width);
        if (built == null) return;
        synchronized (sReplyLayoutCacheLock) {
            sReplyLayoutCache.put(key, built);
        }
    }

    /** v1412: builds + caches one reply layout pair for (sender, text, width) unless it is already cached. */
    private static void putReplyLayoutIfAbsent(String sender, String text, int width) {
        if (width <= 0) return;
        final String key = replyCacheKey(sender, text, width);
        synchronized (sReplyLayoutCacheLock) {
            if (sReplyLayoutCache.containsKey(key)) return;
        }
        final CachedReplyLayout built = buildReplyLayoutPair(sender, text, width);
        if (built == null) return;
        synchronized (sReplyLayoutCacheLock) {
            sReplyLayoutCache.put(key, built);
        }
    }

    /**
     * v1412: group-chat variant of precomputeReplyLayoutIfPossible(). A group row's text width depends on whether
     * the bubble carries the sender-avatar gutter (received) or not (sent), and the single self-calibrated width
     * flaps between the two, so the plain precompute often targets the wrong one. Here BOTH columns are baked
     * (plus the currently calibrated one, e.g. split-screen). The cache key carries the width, so a layout that
     * is not the one onMeasure() asks for is simply never used. Call off the UI thread.
     */
    public static void precomputeReplyLayoutForGroupIfPossible(String senderName, String text, boolean hasThumb) {
        if (text == null || text.isEmpty()) return;
        final String sender = senderName != null ? senderName : "";
        final int[] cols = sReplySeedCols;
        int a = -1, b = -1;
        if (cols != null) {
            a = hasThumb ? cols[2] : cols[0];
            b = hasThumb ? cols[3] : cols[1];
        }
        final int cal = hasThumb ? sLastKnownReplyWidthWithThumb : sLastKnownReplyWidthNoThumb;
        putReplyLayoutIfAbsent(sender, text, a);
        if (b != a) putReplyLayoutIfAbsent(sender, text, b);
        if (cal != a && cal != b) putReplyLayoutIfAbsent(sender, text, cal);
    }

    private static String replyCacheKey(String sender, String text, int width) {
        return sender.length() + "_" + sender.hashCode()
                + "|" + text.length() + "_" + text.hashCode()
                + "_" + width;
    }

    // Builds both layouts with fresh, dedicated TextPaints — never an
    // instance's shared replySenderPaint/replyTextPaint field. Color is an
    // arbitrary placeholder (BLACK); real color is applied at draw time.
    private static CachedReplyLayout buildReplyLayoutPair(String sender, String text, int width) {
        try {
            TextPaint senderPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            senderPaint.setTextSize(sp2pxStatic(REPLY_SENDER_SIZE_SP));
            senderPaint.setFakeBoldText(true);
            senderPaint.setColor(Color.BLACK);
            StaticLayout senderLayout = StaticLayout.Builder
                    .obtain(sender, 0, sender.length(), senderPaint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(1)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build();

            TextPaint textPaintClone = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            textPaintClone.setTextSize(sp2pxStatic(REPLY_TEXT_SIZE_SP));
            textPaintClone.setColor(Color.BLACK);
            StaticLayout textLayout = StaticLayout.Builder
                    .obtain(text, 0, text.length(), textPaintClone, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build();

            return new CachedReplyLayout(senderLayout, textLayout);
        } catch (Exception ex) {
            // Never let a precompute/cache-fill failure affect anything —
            // callers simply fall back to building fresh, exactly as before.
            return null;
        }
    }

    // ── PERF ADV: background-precomputed caches for the four onMeasure()
    // StaticLayout sites that still build synchronously on every bind —
    // pollQuestionLayout, reelCaptionLayout, locationAddressLayout, and
    // linkTitleLayout. Same LinkedHashMap-LRU + self-calibrated-width
    // technique as sTextLayoutCache/sPollOptionLayoutCache/sReplyLayoutCache
    // above. Card widths (poll/reel/location) are fixed dp constants, so in
    // practice one calibrated width covers every instance of that card type
    // for the life of the process; linkTitleLayout's width tracks the same
    // maxTextWidth a plain text bubble uses, mirroring sLastKnownMaxTextWidth.
    //
    // NOTE — infra + precompute hooks only at this stage (see
    // entityToModel() in ChatActivity/GroupChatActivity for
    // poll/reel/location, and LinkPreviewFetcher's background executor for
    // link title). onMeasure() itself still builds synchronously; wiring
    // it to read from these caches is a follow-up pass, exactly like the
    // three caches above were landed in two steps.
    private static final int POLL_QUESTION_LAYOUT_CACHE_CAPACITY = 200;
    private static final Object sPollQuestionLayoutCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, StaticLayout> sPollQuestionLayoutCache =
            new java.util.LinkedHashMap<String, StaticLayout>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, StaticLayout> eldest) {
                    return size() > POLL_QUESTION_LAYOUT_CACHE_CAPACITY;
                }
            };
    private static volatile int sLastKnownPollQuestionWidth = -1;

    private static final int REEL_CAPTION_LAYOUT_CACHE_CAPACITY = 150;
    private static final Object sReelCaptionLayoutCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, StaticLayout> sReelCaptionLayoutCache =
            new java.util.LinkedHashMap<String, StaticLayout>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, StaticLayout> eldest) {
                    return size() > REEL_CAPTION_LAYOUT_CACHE_CAPACITY;
                }
            };
    private static volatile int sLastKnownReelCaptionWidth = -1;

    private static final int LOCATION_ADDRESS_LAYOUT_CACHE_CAPACITY = 150;
    private static final Object sLocationAddressLayoutCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, StaticLayout> sLocationAddressLayoutCache =
            new java.util.LinkedHashMap<String, StaticLayout>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, StaticLayout> eldest) {
                    return size() > LOCATION_ADDRESS_LAYOUT_CACHE_CAPACITY;
                }
            };
    private static volatile int sLastKnownLocationAddressWidth = -1;

    private static final int LINK_TITLE_LAYOUT_CACHE_CAPACITY = 150;
    private static final Object sLinkTitleLayoutCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, StaticLayout> sLinkTitleLayoutCache =
            new java.util.LinkedHashMap<String, StaticLayout>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, StaticLayout> eldest) {
                    return size() > LINK_TITLE_LAYOUT_CACHE_CAPACITY;
                }
            };
    private static volatile int sLastKnownLinkTitleWidth = -1;

    // ── Shared builders — used by BOTH the off-UI-thread precompute hooks
    // below AND onMeasure()'s cache-miss fallback (see the four call sites
    // further down). Each builds with a fresh, dedicated TextPaint — never
    // an instance's shared pollQuestionPaint/reelCaptionPaint/
    // locationAddressTextPaint/linkTitlePaint field — because the result
    // gets stored in a STATIC cache shared across every view instance. If
    // onMeasure()'s fallback built with the instance's own mutable paint
    // field instead, a later per-instance mutation of that field (color
    // theme change, recycled-view rebind, anything) would retroactively
    // change the appearance of every other view's cached hit for the same
    // text+width. Same reasoning already documented on buildReplyLayoutPair()
    // above. Return null on any failure — every caller already treats that
    // as "fall back exactly like before this cache existed."
    private static StaticLayout buildPollQuestionLayout(String question, int width) {
        try {
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(POLL_QUESTION_COLOR);
            paint.setTextSize(sp2pxStatic(POLL_QUESTION_TEXT_SP));
            paint.setFakeBoldText(true);
            return StaticLayout.Builder
                    .obtain(question, 0, question.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(3)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build();
        } catch (Exception ex) {
            return null;
        }
    }

    // NOTE: reelCaptionPaint is sized with `* density` at bind time (not
    // scaledDensity/true sp) and carries a drop shadow — both must match
    // exactly via dp2pxStatic(), not just size/bold,
    // since ReelShareRenderer draws this layout directly via
    // reelCaptionLayout.draw(canvas) using whatever paint it was built with.
    private static StaticLayout buildReelCaptionLayout(String caption, int width) {
        try {
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(REEL_CAPTION_COLOR);
            paint.setTextSize(dp2pxStatic(REEL_CAPTION_TEXT_SP));
            return StaticLayout.Builder
                    .obtain(caption, 0, caption.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build();
        } catch (Exception ex) {
            return null;
        }
    }

    // NOTE: same `* density` (not sp) sizing as reelCaptionPaint above; no
    // shadow layer on this one (confirmed against locationAddressTextPaint's
    // resolve call site).
    private static StaticLayout buildLocationAddressLayout(String address, int width) {
        try {
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(LOCATION_ADDRESS_TEXT_COLOR);
            paint.setTextSize(dp2pxStatic(LOCATION_ADDRESS_TEXT_SP));
            return StaticLayout.Builder
                    .obtain(address, 0, address.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build();
        } catch (Exception ex) {
            return null;
        }
    }

    // NOTE: same `* density` (not sp) sizing as linkTitlePaint's real
    // resolve call site — LINK_PREVIEW_TITLE_SP. setFakeBoldText matters
    // here for line-breaking too (unlike a plain color change): it changes
    // glyph widths.
    private static StaticLayout buildLinkTitleLayout(String title, int width) {
        try {
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(LINK_PREVIEW_TITLE_COLOR);
            paint.setTextSize(dp2pxStatic(LINK_PREVIEW_TITLE_SP));
            paint.setFakeBoldText(true);
            return StaticLayout.Builder
                    .obtain(title, 0, title.length(), paint, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build();
        } catch (Exception ex) {
            return null;
        }
    }

    /** Call off the UI thread, same contract as precomputeTextLayoutIfPossible(). */
    public static void precomputePollQuestionLayoutIfPossible(String question) {
        if (question == null || question.isEmpty()) return;
        int width = sLastKnownPollQuestionWidth;
        if (width <= 0) return;
        String key = question.length() + "_" + question.hashCode() + "_" + width;
        synchronized (sPollQuestionLayoutCacheLock) {
            if (sPollQuestionLayoutCache.containsKey(key)) return;
        }
        StaticLayout layout = buildPollQuestionLayout(question, width);
        if (layout == null) return;
        synchronized (sPollQuestionLayoutCacheLock) {
            sPollQuestionLayoutCache.put(key, layout);
        }
    }

    /** Call off the UI thread, same contract as precomputeTextLayoutIfPossible(). */
    public static void precomputeReelCaptionLayoutIfPossible(String caption) {
        if (caption == null || caption.isEmpty()) return;
        int width = sLastKnownReelCaptionWidth;
        if (width <= 0) return;
        String key = caption.length() + "_" + caption.hashCode() + "_" + width;
        synchronized (sReelCaptionLayoutCacheLock) {
            if (sReelCaptionLayoutCache.containsKey(key)) return;
        }
        StaticLayout layout = buildReelCaptionLayout(caption, width);
        if (layout == null) return;
        synchronized (sReelCaptionLayoutCacheLock) {
            sReelCaptionLayoutCache.put(key, layout);
        }
    }

    /** Call off the UI thread, same contract as precomputeTextLayoutIfPossible(). */
    public static void precomputeLocationAddressLayoutIfPossible(String address) {
        if (address == null || address.isEmpty()) return;
        int width = sLastKnownLocationAddressWidth;
        if (width <= 0) return;
        String key = address.length() + "_" + address.hashCode() + "_" + width;
        synchronized (sLocationAddressLayoutCacheLock) {
            if (sLocationAddressLayoutCache.containsKey(key)) return;
        }
        StaticLayout layout = buildLocationAddressLayout(address, width);
        if (layout == null) return;
        synchronized (sLocationAddressLayoutCacheLock) {
            sLocationAddressLayoutCache.put(key, layout);
        }
    }

    /**
     * Call off the UI thread — safe to call from LinkPreviewFetcher's
     * background executor once a Result resolves, ahead of the
     * mainHandler.post() that delivers it to the callback (see
     * LinkPreviewFetcher#fetch()'s javadoc). Unlike the other three hooks
     * here, link title text isn't known until the network fetch resolves,
     * so there's no entityToModel()-time call site for this one.
     */
    public static void precomputeLinkTitleLayoutIfPossible(String title) {
        if (title == null || title.isEmpty()) return;
        int width = sLastKnownLinkTitleWidth;
        if (width <= 0) return;
        String key = title.length() + "_" + title.hashCode() + "_" + width;
        synchronized (sLinkTitleLayoutCacheLock) {
            if (sLinkTitleLayoutCache.containsKey(key)) return;
        }
        StaticLayout layout = buildLinkTitleLayout(title, width);
        if (layout == null) return;
        synchronized (sLinkTitleLayoutCacheLock) {
            sLinkTitleLayoutCache.put(key, layout);
        }
    }

    String messageText = "";
    // Bold/italic/strikethrough-parsed version of messageText (see
    // MarkdownFormatter) — this, not messageText, is what actually gets
    // handed to StaticLayout.Builder.obtain() so *bold*/_italic_/~strike~
    // markers render as real styling instead of literal punctuation.
    // Recomputed alongside messageText every time it's assigned below.
    CharSequence messageTextSpanned = "";
    String footerTimeText = "";
    // PERF: pill time width memo — footerTimeText is the shared cached String instance, so identity compare is enough.
    private String pillTimeWStr; private float pillTimeWVal, pillTimeWSize;
    float pillTimeWidth() {
        final String t = footerTimeText;
        final float sz = mediaPillTextPaint.getTextSize();
        if (t != pillTimeWStr || sz != pillTimeWSize) {
            pillTimeWStr = t; pillTimeWSize = sz;
            pillTimeWVal = t.isEmpty() ? 0f : mediaPillTextPaint.measureText(t);
        }
        return pillTimeWVal;
    }
    // PERF: footerTimeText gets measured with footerPaint up to 3-4 times
    // in a single bind/measure/draw cycle (computeSizeSignature's footer
    // reserve, the branch's own footerReserveWidth/captionFooterReserve,
    // and twice inside drawFooter). measureText() walks every glyph, so
    // this is real repeated cost — cache it per distinct string instance
    // (a fresh formatted timestamp string arrives on essentially every
    // bind anyway, so this only dedupes WITHIN one bind's several call
    // sites, which is exactly where the redundancy actually lives).
    private String footerTimeTextWidthCacheRef;
    private float footerTimeTextWidthCache;
    float footerTimeTextWidth() {
        final String ref = footerTimeTextWidthCacheRef;
        if (ref == null || !footerTimeText.equals(ref)) {   // equals() short-circuits on identity
            footerTimeTextWidthCache = sharedFooterWidth(footerTimeText);
            footerTimeTextWidthCacheRef = footerTimeText;
        }
        return footerTimeTextWidthCache;
    }

    // PERF: process-wide (string -> measured width) cache so a recycled holder
    // that gets a new minute string doesn't re-run measureText() for a string
    // another bubble already measured. Keyed on text; invalidated when the
    // footer text size changes (font scale / density), so never stale.
    private static final java.util.HashMap<String, Float> sFooterWidthCache = new java.util.HashMap<>(64);
    private static float sFooterWidthCacheSize = -1f;
    private float sharedFooterWidth(String text) {
        final float size = footerPaint.getTextSize();
        synchronized (sFooterWidthCache) {
            if (size != sFooterWidthCacheSize) {
                sFooterWidthCache.clear();
                sFooterWidthCacheSize = size;
            }
            Float w = sFooterWidthCache.get(text);
            if (w != null) return w;
            float m = footerPaint.measureText(text);
            if (sFooterWidthCache.size() >= 256) sFooterWidthCache.clear();
            sFooterWidthCache.put(text, m);
            return m;
        }
    }
    // Reused across every drawFooter() call — see its PERF comment.
    final Paint.FontMetrics footerFmScratch = new Paint.FontMetrics();   // filled once in init (footer size never changes)
    float footerBottomGapPx;   // FOOTER_BOTTOM_GAP_DP in px
    // PERF: same zero-alloc pattern as footerFmScratch above, applied to the
    // 3 remaining onDraw() call sites that were still using the no-arg
    // getFontMetrics() (each allocates a fresh FontMetrics object every
    // single frame during a fling — drawCallEntry alone did 4 allocations
    // per draw for every visible call-entry row). getFontMetrics(FontMetrics)
    // fills these in place instead, so none of the three call sites below
    // allocate anything anymore.
    private final Paint.FontMetrics callEntryIconFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics callEntryLabelFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics callEntryDotFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics callEntryTimeFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics cornerExpiryFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics bigReactionFmScratch = new Paint.FontMetrics();
    // PERF: was readMorePaint.getFontMetrics() (no-arg) in drawReadMoreStrip()
    // — fresh FontMetrics alloc every single onDraw() for every visible
    // "Read more ▼" strip (fires per-frame during a fling). Same zero-alloc
    // scratch pattern as footer/call-entry/corner-expiry/big-reaction above.
    private final Paint.FontMetrics readMoreFmScratch = new Paint.FontMetrics();
    // PERF: same zero-alloc pattern, applied to the remaining no-arg
    // getFontMetrics() call sites — all inside onMeasure() rather than
    // onDraw(), so they only fire once per bind/relayout instead of once
    // per frame. Lower priority than the onDraw sites above, but still
    // real churn on fast scroll / bulk rebind (message-list paging,
    // rotation, new-data arrival), where many rows get remeasured in a
    // burst. getFontMetrics(FontMetrics) fills these in place instead.
    private final Paint.FontMetrics pinnedLabelFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics groupSenderFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics forwardedFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics viewOnceIconFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics viewOnceLabelFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics viewOnceSublabelFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics viewOnceTimeFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics seenIconFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics seenLabelFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics seenNameFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics seenTimeFmScratch = new Paint.FontMetrics();
    // Package-private (not `private`): PollRenderer.draw() reuses these same
    // scratch objects for its own getFontMetrics() calls — see PERF note
    // there. Was `private` while only onMeasure() used them; onMeasure()
    // and draw() computing FontMetrics for the same Paints never overlap
    // (measure then draw, never concurrently on the same thread), so one
    // scratch instance per Paint is safe to share across both.
    final Paint.FontMetrics pollHeaderFmScratch = new Paint.FontMetrics();
    final Paint.FontMetrics pollSubtitleFmScratch = new Paint.FontMetrics();
    final Paint.FontMetrics pollFooterFmScratch = new Paint.FontMetrics();
    // PERF: added for PollRenderer.draw() — pollChipPaint's FontMetrics used
    // to be fetched twice per frame (once for chipH, once for chipBaseline)
    // via two separate getFontMetrics() calls, each allocating fresh; now
    // one scratch instance, populated once, read twice.
    final Paint.FontMetrics pollChipFmScratch = new Paint.FontMetrics();
    // PERF: added for PollRenderer.draw() — pollOptionPctPaint's
    // getFontMetrics() used to allocate fresh once per option per frame
    // (n allocations per draw() call for an n-option poll, every scroll
    // frame it's on screen).
    final Paint.FontMetrics pollOptionPctFmScratch = new Paint.FontMetrics();
    private final Paint.FontMetrics linkDomainFmScratch = new Paint.FontMetrics();
    boolean sent = false;
    boolean read = false;
    boolean delivered = false;
    // ── "✏️ edited" tag hit-testing ──────────────────────────────────
    // footerTimeText already has the "  ✏️ edited" suffix baked in by the
    // caller when applicable; this flag just gates whether the footer's
    // bounding box (computed fresh in drawFooter() every draw) should be
    // treated as a tappable region in onTouchEvent.
    boolean isEdited = false;
    final RectF footerTextRect = new RectF();

    StaticLayout textLayout;
    // WhatsApp-style trailing footer: true when the time/tick fit on the
    // same visual row as the last text line (no separate footer row added
    // to bubbleHeight). False falls back to the old below-text footer row
    // (used when the last line is too full, or when a link preview card
    // sits between text and footer).
    boolean footerInlineWithText;
    /** v1454: media/album caption — time + tick share the caption's last line. Set in onMeasure(). */
    boolean captionFooterInline;

    // ── Read-more / Read-less state ──────────────────────────────────────
    // hasLongText: set in onMeasure() when the full text exceeds
    // MAX_COLLAPSED_LINES — causes a collapsed StaticLayout (max-lines
    // truncated) to be used instead of the full one, and adds a tappable
    // "Read more ▼" / "Read less ▲" link below the text block.
    boolean hasLongText = false;
    boolean isTextExpanded = false;
    // v1599: long messages open in chunks. 0 = collapsed, n = n chunks shown.
    static final int EXPAND_CHUNK_LINES = 50;
    private static final int EXPAND_MIN_TAIL_LINES = 10;   // never leave a tiny last chunk
    private int expandChunks = 0;
    boolean hasMoreChunks = false;
    private StaticLayout chunkSrc, chunkLayout;
    private int chunkLimit;

    private StaticLayout limitExpanded(StaticLayout full) {
        hasMoreChunks = false;
        if (!isTextExpanded || !hasLongText || full == null) return full;
        // Math.max: the idle pre-record flips isTextExpanded while expandChunks is still 0.
        final int limit = MAX_COLLAPSED_LINES + EXPAND_CHUNK_LINES * Math.max(1, expandChunks);
        if (full.getLineCount() <= limit + EXPAND_MIN_TAIL_LINES) return full;
        if (chunkSrc != full || chunkLimit != limit) {
            final CharSequence src = full.getText();
            int end = full.getLineEnd(limit - 1);
            if (end > 0 && src.charAt(end - 1) == '\n') end--;
            chunkLayout = StaticLayout.Builder.obtain(src, 0, end, full.getPaint(), full.getWidth())
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1f)
                    .setIncludePad(false)
                    .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .build();
            chunkSrc = full;
            chunkLimit = limit;
        }
        hasMoreChunks = true;
        return chunkLayout;
    }
    final RectF readMoreRect = new RectF();
    final TextPaint readMorePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    /** Callback fired when the user taps the "Read more" / "Read less" link. */
    public interface ReadMoreListener {
        void onReadMoreClick(int chunks);
    }
    private ReadMoreListener readMoreListener;

    public void setReadMoreListener(ReadMoreListener l) {
        this.readMoreListener = l;
    }

    /**
     * Sets the expanded state for this bubble.  Called by the adapter when
     * a recycled holder is bound to a message — keeps expand state in the
     * adapter (not in the view) so scroll recycling never loses it.
     */
    public void setTextExpanded(boolean expanded) {
        setExpandChunks(expanded ? 1 : 0);
    }

    public void setExpandChunks(int chunks) {
        if (this.expandChunks == chunks) return;
        this.expandChunks = chunks;
        this.isTextExpanded = chunks > 0;
        if (requestLayoutIfSizeChanged()) textLayout = null;
        markBubbleDirty();
        invalidate();
    }
    /**
     * Draws the "Read more ▼" / "Read less ▲" tappable link and records its
     * hit rect into {@link #readMoreRect} — shared by the plain-text bubble
     * path and the media/media-group caption paths (see MediaRenderer and
     * MediaGroupRenderer), all three of which reuse hasLongText/
     * isTextExpanded/readMoreRect since only one of them is ever active on
     * a given bind. `x` is the left edge to draw at, `rowTop` is the y
     * coordinate right where the (collapsed) text block ends.
     */
    /** v891: same geometry as drawReadMoreStrip() but no drawing (used when a cached node replays the strip). */
    void layoutReadMoreRect(float x, float rowTop) {
        readMorePaint.setTextSize(spToPx(READ_MORE_TEXT_SP));
        readMorePaint.setFakeBoldText(false);
        String rmLabel = isTextExpanded && !hasMoreChunks ? "Read less \u25B2" : "Read more \u25BC";
        float rowH = READ_MORE_ROW_HEIGHT_DP * density;
        float rmW = readMoreWidthCache.get(readMorePaint, rmLabel);
        readMoreRect.set(x, rowTop, x + rmW, rowTop + rowH);
    }

    // v1582: fill colour behind this bubble, and a 4.5:1 safe version of an accent on it (last result cached).
    private int accentBg, accentPreferred, accentResult;

    private int bubbleFillColor() {
        if (channelStyle) { ensureChannelColors(getContext()); return sChannelBubbleColor; }
        // v30: the theme default is a resource lookup, so read it once per (side, colour epoch).
        // The epoch is bumped on uiMode changes; a custom bubble colour is still read live below.
        final int epoch = sent ? com.callx.app.utils.BubbleColorStore.sEpochSent
                : com.callx.app.utils.BubbleColorStore.sEpochRecv;
        if (epoch != fillEpoch || sent != fillSent) {
            fillDefault = androidx.core.content.ContextCompat.getColor(getContext(), sent
                    ? com.callx.app.core.R.color.bubble_sent
                    : com.callx.app.core.R.color.bubble_received);
            fillEpoch = epoch;
            fillSent = sent;
        }
        return com.callx.app.utils.BubbleColorStore.bubbleColor(sent, fillDefault);
    }

    private int fillDefault, fillEpoch;   // epochs start at 1, so 0 = not read yet
    private boolean fillSent;

    private int groupSenderBaseColor;
    // v30: shared by all bubbles, so each (fill, member colour) pair is solved only once. UI thread only (draw).
    private static final android.util.LongSparseArray<Integer> sNameColorCache =
            new android.util.LongSparseArray<>();
    private static final int NAME_COLOR_CACHE_MAX = 64;

    /** Same hue, darkened (light fill) or lightened (dark fill) in small steps until 4.5:1. */
    private int readableNameColor(int preferred) {
        final int bg = bubbleFillColor();
        final long key = ((long) bg << 32) | (preferred & 0xFFFFFFFFL);
        final Integer hit = sNameColorCache.get(key);
        if (hit != null) return hit;
        final int target = com.callx.app.utils.BubbleColorStore.contrast(0xFF000000, bg)
                >= com.callx.app.utils.BubbleColorStore.contrast(0xFFFFFFFF, bg) ? 0xFF000000 : 0xFFFFFFFF;
        int out = preferred;
        for (int step = 1; step <= 20
                && com.callx.app.utils.BubbleColorStore.contrast(out, bg) < 4.5f; step++) {
            out = androidx.core.graphics.ColorUtils.blendARGB(preferred, target, step / 20f);
        }
        if (sNameColorCache.size() >= NAME_COLOR_CACHE_MAX) sNameColorCache.clear();
        sNameColorCache.put(key, out);
        return out;
    }

    private int readableAccent(int preferred) {
        final int bg = bubbleFillColor();
        if (bg == accentBg && preferred == accentPreferred) return accentResult;
        int out = preferred;
        if (com.callx.app.utils.BubbleColorStore.contrast(preferred, bg) < 4.5f) {
            out = sent ? 0xFF0F6B4F : 0xFF1565C0;
            if (com.callx.app.utils.BubbleColorStore.contrast(out, bg) < 4.5f) {
                out = com.callx.app.utils.BubbleColorStore.readableOn(bg);
            }
        }
        accentBg = bg;
        accentPreferred = preferred;
        accentResult = out;
        return out;
    }

    void drawReadMoreStrip(Canvas canvas, float x, float rowTop) {
        readMorePaint.setTextSize(spToPx(READ_MORE_TEXT_SP));
        // Gold (sent) / blue (received), swapped for a darker tone when the fill is too light.
        readMorePaint.setColor(readableAccent(sent ? 0xFFFFD54F : 0xFF64B5F6));
        readMorePaint.setFakeBoldText(false);
        String rmLabel = isTextExpanded && !hasMoreChunks ? "Read less ▲" : "Read more ▼";
        readMorePaint.getFontMetrics(readMoreFmScratch);
        Paint.FontMetrics rfm = readMoreFmScratch;
        // Centre the text vertically within the READ_MORE_ROW_HEIGHT_DP strip
        float rowH = READ_MORE_ROW_HEIGHT_DP * density;
        float rmBaseline = rowTop + (rowH - (rfm.descent - rfm.ascent)) * 0.5f - rfm.ascent;
        canvas.drawText(rmLabel, x, rmBaseline, readMorePaint);
        float rmW = readMoreWidthCache.get(readMorePaint, rmLabel);
        readMoreRect.set(x, rowTop, x + rmW, rowTop + rowH);
    }

    BubbleTailDrawable bubbleDrawable;
    // Tail state bubbleDrawable was resolved for — lets setReply() skip a redundant pool lookup.
    private boolean bubbleDrawableTail = false;
    // WhatsApp-style bubble tail: only the FIRST bubble of a run of consecutive messages
    // from one sender draws it (set by the adapter). Layout never depends on it — the
    // tail room is always reserved (see TAIL_W_DP in onMeasure) so bodies stay aligned.
    private boolean bubbleTailShown = false;
    static final float TAIL_W_DP = 9f;    // v1326: was 8 (v1323) / 12 (original)
    static final float TAIL_H_DP = 9f;    // v1583: was 12 (v1326) / 10 (v1325) / 18 (original)

    /** Public (adapter lives in another package; MediaRenderer also squares the media corner on the tail side while true. */
    public boolean isBubbleTailShown() { return bubbleTailShown; }

    /**
     * Bind-time variant: just records the flag. Every bind*() path resolves the shared
     * drawable right after this and already marks the static layer dirty + invalidates,
     * so doing it here too would be redundant work on every scroll rebind.
     */
    public void setBubbleTailForBind(boolean shown) {
        if (shown == bubbleTailShown) return;
        bubbleTailShown = shown;
        // Flags only (no drawable resolve / invalidate): the bind path that follows does both.
        staticPictureDirty = true;
        markBubbleDirty();
    }

    /** Show/hide the bubble tail (no re-measure: only the static bubble layer is redrawn). */
    public void setBubbleTailShown(boolean shown) {
        if (shown == bubbleTailShown) return;
        bubbleTailShown = shown;
        if (bubbleDrawable != null) {
            bubbleDrawable = sharedBubbleDrawable(getContext(), sent, false, density);
            staticPictureDirty = true;
            invalidate();
        }
    }
    // PERF: WhatsApp-level static pre-bake. Only 4 distinct bubble shapes
    // exist app-wide (sent × normal-or-media-tail radius) — every one of
    // them is identical across every message row and every chat screen,
    // so instead of a per-instance cache that still rebuilds on the first
    // bind of every freshly recycled/newly created holder, build each of
    // the 4 exactly once per process and hand out the same shared
    // GradientDrawable to whoever needs it. See sharedBubbleDrawable().
    private static final BubbleTailDrawable[] BUBBLE_DRAWABLE_POOL = new BubbleTailDrawable[4];
    // Density/colors the pool was last built for. Density is effectively
    // fixed for a process, but the bubble colors can change at runtime
    // (day/night theme switch without a process restart) — comparing
    // against these on every lookup means a theme change rebuilds the
    // pool lazily instead of leaving stale colors baked in forever.
    private static float sBubblePoolDensity = -1f;
    private static int sBubblePoolSentColor = 0;
    private int boundInsetEpoch = -1;                // v1427: per-view stamp of BubbleColorStore.sInsetEpoch (media rows only act on it)
    private int boundEpoch = -1;                      // v930: per-view stamp of BubbleColorStore.sEpoch (uiMode + colour version)
    private static int sBubblePoolEpoch = -1;     // v930: BubbleColorStore.sEpoch the pool was built for
    private static int sBubblePoolReceivedColor = 0;

    // ── Perf gap #5: requestLayout() skip-if-unchanged ──────────────────
    // Every bind*/set* method used to call requestLayout() unconditionally,
    // even when the new content measures to the exact same bubble size as
    // what's already laid out (e.g. bindMediaGroup() rebinding the same
    // grid, bindPoll() only refreshing vote counts, or setExpiryText()'s
    // once-a-second countdown tick where the "mm:ss" text's pixel width
    // rarely changes). That forced a full RecyclerView measure/layout pass
    // on every single tick/rebind. lastSizeSignature caches a compact key
    // of exactly the inputs onMeasure() actually reads to size the bubble
    // (see computeSizeSignature()) so requestLayoutIfSizeChanged() can
    // skip the requestLayout() call — and the measure pass it triggers —
    // whenever that key hasn't moved, while still always invalidate()-ing
    // so the new content actually draws. null means "never measured yet",
    // which always forces the first layout pass.
    long lastSizeSig;            // v892: allocation-free signature (was a String built on every bind)
    boolean hasLastSig;

    float density;
    int bubbleLeft, bubbleTop;
    float footerReserveWidth;

    // ── Reply-preview state ──────────────────────────────────────────
    boolean hasReply = false;
    String replySenderName = "";
    String replyText = "";
    Bitmap replyThumb;

    // v1410 PERF: the reply paints are allocated lazily on the FIRST setReply() of this view (most bubbles
    // never carry a reply, so a pooled holder no longer pays 4 Paint + Matrix + shader-paint allocations).
    // Every reader below is guarded by hasReply, which is only ever set after ensureReplyPaints().
    Paint replyBgPaint;
    Paint replyBarPaint;
    TextPaint replySenderPaint;
    TextPaint replyTextPaint;
    final Rect replyThumbSrcRect = new Rect();
    final RectF replyThumbDstRect = new RectF();
    android.graphics.BitmapShader replyThumbShader;
    Bitmap replyThumbShaderBmp;
    final RectF replyThumbSrcRectF = new RectF();
    android.graphics.Matrix replyThumbShaderMatrix;   // lazy: only thumb replies need it
    Paint replyThumbShaderPaint;                      // lazy: only thumb replies need it
    // v1410 PERF: shader matrix (crop->dst) only changes with the bitmap or the thumb slot geometry.
    private boolean replyShaderMatrixValid = false;
    // ── Reply decorations (status-reply polish) ──
    /** Reserve the 44dp thumbnail slot even before the bitmap has decoded (no layout jump on arrival). */
    boolean replyReserveSlot = false;
    boolean replyVideo = false;
    @Nullable String replyExpiredLabel = null;
    boolean replyPressed = false;
    float replyThumbAlpha = 1f;
    @Nullable android.animation.ValueAnimator replyFadeAnim;
    float bigReactionScale = 1f;
    /** v1523: while the pop runs the emoji is drawn over the cached bubble, so frames never re-record it. */
    private boolean bigReactionLive = false;
    private boolean bigReactionSlot = false;   // last recording had a reply thumbnail to anchor the emoji on
    @Nullable android.animation.ValueAnimator bigReactionPopAnim;
    final android.graphics.Path replyPlayPath = new android.graphics.Path();
    private float geomL = -1f, geomT = -1f, geomS = -1f, geomR = -1f;
    private boolean replyPlayPathValid = false;
    private float expiredBaselineDy = 0f;
    Paint replyPlaceholderPaint;
    Paint replyPressedPaint;
    Paint replyScrimPaint;
    Paint replyPlayBgPaint;
    Paint replyPlayFgPaint;
    TextPaint replyExpiredPaint;

    private boolean hasThumbSlot() { return replyThumb != null || replyReserveSlot; }

    // ── Big story/reel-reaction emoji badge (Instagram-style) ─────────
    // Set via setBigReactionEmoji() whenever this bubble is a "You
    // reacted 😍 to their story/reel" message (a normal text message
    // whose replyToId is "status_"+id and whose text is a single emoji
    // — see MessagePagingAdapter#isStoryReactionEmojiMessage). Instead of
    // the emoji only showing as small plain text under the tiny reply
    // quote box, it's additionally painted large, overlapping the bottom-
    // left corner of the quoted thumbnail — matching Instagram DM's
    // reacted-to-story bubble.
    boolean bigReactionBadge = false;
    String bigReactionEmoji;
    Paint bigReactionBadgeBgPaint;
    TextPaint bigReactionEmojiPaint;

    StaticLayout replySenderLayout;
    StaticLayout replyTextLayout;
    final RectF replyBoxRect = new RectF();

    private float pinnedSizeCache = -1f, pinnedWidthCache, fwSizeCache = -1f, fwWidthCache;
    private String fwTextCache;

    /** v1318: pinned-label metrics/width are read from native only when the text size changes. */
    private void ensurePinnedMetrics() {
        final float size = pinnedLabelPaint.getTextSize();
        if (size == pinnedSizeCache) return;
        pinnedLabelPaint.getFontMetrics(pinnedLabelFmScratch);
        pinnedWidthCache = pinnedLabelPaint.measureText(PINNED_LABEL_TEXT);
        pinnedSizeCache = size;
    }

    /** v1316: reply box -> content gap; 4dp on photo/album bubbles to match their frame. */
    private int replyGapPx() {
        if (!hasReply) return 0;
        return Math.round((isMedia || isMediaGroup ? com.callx.app.utils.BubbleColorStore.sMediaInsetDp : REPLY_GAP_TO_MESSAGE_DP) * density);
    }

    /** v1315: on photo/album bubbles the reply box lines up with the media's tight inset (2dp). */
    private int replyMarginPx() {
        return Math.round((isMedia || isMediaGroup ? com.callx.app.utils.BubbleColorStore.sMediaInsetDp : REPLY_MARGIN_DP) * density);
    }
    int replyBoxHeight = 0;
    /** v1335: Telegram-style name row INSIDE the bubble (top band). nameInH = band height (0 when not inside);
     *  headH = nameInH + replyBoxHeight = everything above the bubble's content (all content tops key on it). */
    boolean nameInside = false;
    int nameInH = 0;
    int headH = 0;
    /** v1335: bubble width (px) before the name row could widen it, from the last measure of THIS content. */
    private int nameBaseBubbleW = 0;
    /** v1335: last name-row need (px) the setters saw — lets a name change skip the full size signature. */
    private int nameLastNeedW = 0;
    static final float NAME_IN_TOP_PAD_DP = 4f;
    static final float NAME_IN_GAP_DP = 1f;
    private float groupNameX = 0f;                       // x of the name text (inside: bubble left + hPad)

    /** v1322: plain-text bubble under a reply box: the box's own 4dp bottom margin is the only gap (WhatsApp-style). */
    static final float REPLY_TEXT_TOP_PAD_DP = 4f;
    /** v1322: text-block top pad. 4dp below a reply box, normal vPad (8dp) otherwise. */
    private int textTopPadPx() {
        if (hasReply) return Math.round(REPLY_TEXT_TOP_PAD_DP * density);
        if (nameInside) return 0;   // v1335: the name band already carries the top pad
        return Math.round(V_PADDING_DP * density);
    }
    /** v1322: extra box->text gap for plain-text bubbles (0; was REPLY_GAP_TO_MESSAGE_DP = 2dp). */
    private int textReplyGapPx() { return 0; }

    // ── Media (image) bubble state ───────────────────────────────────
    boolean isMedia = false;
    boolean mediaHasCaption = false;
    Bitmap mediaBitmap;
    // True only while mediaBitmap is the small (32x32) ThumbHash-decoded
    // placeholder, never for a real decoded photo/video-frame — see
    // MediaRenderer's adaptive-blur block, which is the only reader of this
    // flag. Set via setMediaBitmap(bitmap, true); the plain
    // setMediaBitmap(bitmap) single-arg overload always clears it back to
    // false, so a real bitmap arriving right after a placeholder correctly
    // turns adaptive blur off again without a separate reset call.
    boolean mediaBitmapIsPlaceholder = false;
    // Feature: Voice Caption on Photo (Canvas). An image bubble (isMedia)
    // can also carry a short attached voice note — set via
    // setVoiceCaption() right after bindMedia(). null/empty voiceUrl means
    // this image has no attached voice note (the overwhelming majority).
    // Drawn by MediaRenderer.drawVoiceStrip() (photo + strip below it, v845+);
    // hit-tested against voiceBadgeRect in onTouchEvent. isVoicePlaying is driven by the same
    // public setAudioPlaying() the standalone audio bubble uses (see that
    // method's branch) so the caller's existing MediaPlayer wiring needs
    // no new plumbing.
    @Nullable String voiceUrl;
    @Nullable String voiceDuration;
    // v425 PERF: bindMedia() wipes voiceUrl/voiceDuration on every bind, so
    // setVoiceCaption()'s "same state as last time -> skip" guard could never
    // fire (it always saw null). bindMedia() now parks the values it is about
    // to wipe here, and setVoiceCaption() compares against them instead.
    @Nullable private String prevVoiceUrl;
    @Nullable private String prevVoiceDuration;
    boolean isVoicePlaying = false;
    /** Live "m:ss" elapsed position while a voice caption is playing — null/
     *  empty means "not currently playing" (badge shows just the total
     *  duration, same as before this field existed). Ticks every ~250ms
     *  via setVoiceElapsedText(), same cadence the standalone audio
     *  bubble's setAudioElapsedText() already uses. Cleared back to null
     *  on a genuine stop (resetAudioPlayback()) but deliberately left
     *  alone on a mid-track pause, so a paused clip keeps showing where
     *  it left off instead of snapping back to the total. */
    @Nullable String voiceElapsedText;
    final RectF voiceBadgeRect = new RectF();
    // v845: "voice on photo" layout = photo (NO overlay) + a separate opaque strip BELOW it
    // [play circle | static waveform | m:ss | time+ticks]. Strip is part of bubbleHeight.
    static final float VOICE_STRIP_HEIGHT_DP = 48f;
    final RectF voiceStripRect = new RectF();
    private final RectF prevVoiceStripRect = new RectF(); // v851
    /** 0..1 playback position — only ticks while the clip plays (see setVoiceProgress). */
    float voiceProgress = 0f;
    /** v846: while the clip plays, the strip is drawn LIVE in drawDynamicOverlayLayer() and is
     *  left out of the cached bubble node (same scheme as v828's audio row), so a 250 ms tick
     *  never re-records the whole bubble / photo — it only redraws the strip rect. */
    // v853: ALWAYS live (idle too), so a tick flip / expiry tick / play-state flip never re-records the photo.
    boolean voiceStripLive() {
        return !voiceStripRect.isEmpty();
    }
    boolean hasVoiceStrip() {
        return isMedia && !isVideoMedia && voiceUrl != null && !voiceUrl.isEmpty();
    }
    // v850: captionless single media (image/video/gif): time + ticks live in a slim strip BELOW the
    // photo (no translucent pill over the pixels). Voice strip already carries time/ticks itself,
    // and a caption puts them in the caption footer, so those two cases never get this strip.
    static final float MEDIA_FOOTER_STRIP_DP = 20f;
    final RectF mediaFooterRect = new RectF();
    /** Captionless photo/video with nothing above it (no reply/sender header): the media IS the bubble. */
    boolean isBubblelessMedia() {
        return isMedia && !mediaHasCaption && !hasVoiceStrip() && !isVideoNote && !isStickerBubble
                && !mediaRect.isEmpty() && mediaRect.top - bubbleRect.top
                <= com.callx.app.utils.BubbleColorStore.sMediaInsetDp * density + 1.5f;
    }
    boolean hasFooterStrip() {
        // v1059: captionless ALBUM gets the same live strip below the grid as single media.
        return (isMedia && !mediaHasCaption && !hasVoiceStrip()) || (isMediaGroup && !groupHasCaption);
    }
    // v853: every other footer (text / caption media / caption album / audio / file) is also drawn LIVE.
    // drawFooter() now only records where the footer goes (anchor); drawFooterLive() paints it from the
    // overlay layer. The cached bubble node therefore never contains time / expiry / tick.
    boolean footerLiveValid = false;
    float footerLiveBaseY, footerLiveRightX;
    // v1303: file bubbles draw the expiry countdown on the NAME line (right-aligned) so the size label keeps its room.
    float footerExpiryBaseY = Float.NaN, footerExpiryRightX;
    private float innerExpiryBaseY = Float.NaN, innerExpiryRightX;
    private String fileExpLiveStr; private float fileExpLiveW;
    // inner (media/file/group) cache keeps its own copy: an inner-cache hit does not re-run drawFooter()
    private boolean innerFooterValid;
    private float innerFooterBaseY, innerFooterRightX;
    private void saveInnerFooterAnchor() {
        innerFooterValid = footerLiveValid; innerFooterBaseY = footerLiveBaseY; innerFooterRightX = footerLiveRightX;
        innerExpiryBaseY = footerExpiryBaseY; innerExpiryRightX = footerExpiryRightX;
    }
    private void restoreInnerFooterAnchor() {
        footerLiveValid = innerFooterValid; footerLiveBaseY = innerFooterBaseY; footerLiveRightX = innerFooterRightX;
        footerExpiryBaseY = innerExpiryBaseY; footerExpiryRightX = innerExpiryRightX;
    }
    private final RectF liveFooterRectF = new RectF();
    // Feature: Playback speed control on the voice caption badge — mirrors
    // the standalone audio bubble's btnAudioSpeed chip (1x → 1.5x → 2x →
    // 0.5x → 1x). Drawn as a small tappable segment appended to the pill,
    // right of the duration text; hit-tested separately from
    // voiceBadgeRect (which stays the play/pause icon+duration segment
    // only) so a tap on either half does the right thing. See
    // MediaRenderer#drawVoiceBadge / setVoiceSpeedLabel.
    String voiceSpeedLabel = "1×";
    final RectF voiceSpeedRect = new RectF();
    // Feature: "downloading…" state on the voice caption badge — mirrors
    // mediaDownloading/mediaDownloadProgress's role for the photo itself.
    // True while the clip is being fetched/decrypted (MediaCache.get /
    // MediaStreamCache.preloadPartial) but hasn't actually started
    // playing yet, so the badge shows a neutral "fetching" state instead
    // of a misleading pause glyph. See setVoiceDownloading().
    boolean voiceDownloading = false;
    // Feature: separate "Save audio" button on the voice-caption badge —
    // lets the RECEIVER save just the voice clip to the device (Music/
    // CallX2, via MediaStore) independently of saving the photo itself
    // (MediaViewerActivity's existing Save-to-gallery only ever writes the
    // image/video). Appended as a 3rd segment on the pill, right of the
    // speed chip, reusing the same down-arrow-into-tray glyph as
    // ic_download_reel.xml (hand-drawn here via Path — same convention as
    // every other glyph on this badge, see drawVoiceBadge). Hit-tested
    // separately from voiceBadgeRect/voiceSpeedRect so a tap on any one of
    // the three segments does only that segment's thing. See
    // MediaRenderer#drawVoiceBadge / OnBubbleClickListener#onVoiceCaptionDownloadClick.
    final RectF voiceDownloadRect = new RectF();
    // Single "video" message reuses the whole isMedia/mediaRect/mediaBitmap
    // infrastructure (same fixed 180dp square, same footer pill) — this
    // flag just adds the play-glyph + duration-badge overlay on top,
    // mirroring the legacy fl_video/iv_video_thumb treatment. Never has a
    // caption (mediaHasCaption stays false for video, same as the legacy
    // "video" case never binding a caption). Reuses groupPlayCirclePaint/
    // groupPlayTrianglePaint/groupDurationTextPaint/groupDurationBgPaint/
    // groupPlayTrianglePath from the media-GROUP state below — same visual,
    // no need to duplicate paints/constants.
    boolean isVideoMedia = false;
    /** Circular video message: square slot, circle-clipped media, no bubble frame. See VideoNote. */
    boolean isVideoNote = false;
    String videoDuration;
    final Paint mediaBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint mediaPlaceholderPaint = new Paint();
    final Paint mediaPillBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint mediaPillTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    // PREMIUM REDESIGN (v32): hairline "glass" borders — one traced around
    // the media rect itself (image/video/placeholder alike, so even a bare
    // placeholder box reads as an intentional card edge instead of a flat
    // grey rect), one traced around the captionless timestamp/tick pill so
    // it holds together as a distinct chip against bright or busy photos.
    final Paint mediaBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint mediaPillBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final RectF mediaRect = new RectF();
    final RectF mediaPillRect = new RectF();

    /**
     * Telegram-style viewer open/close animation ke liye — is bubble ke
     * andar image/video ka on-screen rect (mediaRect ko screen-coordinates
     * mein convert karke), taaki MediaViewerActivity ko wahi exact rect
     * Intent extra ke through diya ja sake (see MediaViewerSourceRect).
     * mediaRect abhi empty/unset hai (bind hone se pehle ya text-only
     * message) to null return karta hai.
     */
    /** The bubble's decoded media bitmap for the viewer's pre-first-frame shutter (null while only the tiny placeholder is bound). */
    public android.graphics.Bitmap getMediaBitmapForViewer() {
        return (mediaBitmap != null && !mediaBitmapIsPlaceholder) ? mediaBitmap : null;
    }

    /** True width/height of the bound photo (0 = unknown). The bubble itself only shows a centre-crop of it. */
    public float getMediaAspectRatio() { return mediaAspectRatio; }

    public android.graphics.Rect getMediaRectOnScreen() {
        if (mediaRect.isEmpty() || mediaRect.width() <= 0f || mediaRect.height() <= 0f) return null;
        int[] loc = new int[2];
        getLocationOnScreen(loc);
        return new android.graphics.Rect(
                loc[0] + Math.round(mediaRect.left),
                loc[1] + Math.round(mediaRect.top),
                loc[0] + Math.round(mediaRect.right),
                loc[1] + Math.round(mediaRect.bottom));
    }
    final android.graphics.Matrix mediaShaderMatrix = new android.graphics.Matrix();
    // Real image width/height ratio (width / height) of the currently bound
    // media bitmap, used to size mediaRect like WhatsApp/Telegram instead of
    // a fixed 180dp square. 0f means "unknown yet" (bindMedia() always
    // resets this — a recycled view must never carry over the previous
    // message's ratio) — onMeasure()/layout fall back to the legacy square
    // (MEDIA_SIZE_DP) until setMediaBitmap() supplies the first decoded
    // Bitmap for this bind and computes the real ratio from it.
    float mediaAspectRatio = 0f;
    // Reused scratch output for computeMediaSize() — {width, height} in
    // px — avoids allocating a new int[2] on every onMeasure()/layout pass.
    private final int[] mediaSizeOut = new int[2];
    // Process-wide cache of already-decoded images' aspect ratios, keyed by
    // the same URL/File-path string the adapter uses to load the media.
    // Without this, every RecyclerView rebind (fast scrolling constantly
    // recycles+rebinds views) would reset mediaAspectRatio to 0f/"unknown"
    // in bindMedia(), size the bubble as the square placeholder for one
    // frame, then relayout to the real size the moment Glide's (memory-
    // cache-hit, effectively instant) callback fires — two layout passes
    // per bind, which is what caused the scroll jank/"blinking" and the
    // pop on send/receive after the aspect-ratio bubble-sizing change.
    // Caching the ratio lets bindMedia() restore it immediately for any
    // image already seen once, so the common rebind case needs zero extra
    // layout passes; only a message's very first-ever appearance still
    // pays the one-time square→real transition.
    private static final android.util.LruCache<String, Float> MEDIA_ASPECT_CACHE =
            new android.util.LruCache<>(heapScaledEntries(1000, 4000));
    /**
     * Lets the adapter's Glide callback record a decoded image/video-thumb's
     * aspect ratio into MEDIA_ASPECT_CACHE even when the ViewHolder that
     * started the load has since been recycled/rebound to a different
     * message (canvasBindToken mismatch) — call this UNCONDITIONALLY from
     * onResourceReady, before the token check that guards setMediaBitmap().
     *
     * Without this, a decode that finishes after its view was recycled
     * (common during fast scrolling, since Glide's CustomTarget isn't tied
     * to a View and keeps running after rebind) was being silently
     * discarded — including the cache write — because the old code only
     * cached the ratio inside setMediaBitmap(), which itself only runs
     * when the token still matches. The next time that same image scrolled
     * back into view, its ratio was "unknown" all over again, so the
     * square placeholder flashed before correcting itself — every single
     * time, not just on first-ever view. Decoupling the cache write from
     * the token check means any successful decode — regardless of which
     * view happens to still want it — permanently records the ratio, so a
     * later bind of the same URL/key sizes correctly on its very first
     * layout pass.
     */
    public static void cacheAspectRatio(@Nullable String key, float ratio) {
        if (key != null && ratio > 0f) {
            MEDIA_ASPECT_CACHE.put(key, ratio);
        }
    }

    /**
     * Applies an aspect ratio learned BEFORE the full bitmap is ready —
     * e.g. from a cheap header-only (inJustDecodeBounds) dimension read
     * that finishes well ahead of the full thumbnail decode (see
     * MessagePagingAdapter#resolveAspectRatioEarly()). If this bind is
     * still showing the unknown/0f placeholder AND aspectKey still
     * matches what's currently bound here (guards against a rebind that
     * happened while the read was in flight — same recycled-holder
     * concern setMediaBitmap() already handles via canvasBindToken on the
     * caller's side), relayouts the bubble to its correct proportions
     * right away without touching mediaBitmap — the placeholder box
     * itself just resizes. By the time the real bitmap arrives via
     * setMediaBitmap(), mediaAspectRatio is already non-zero, so that
     * call's own relayout check is skipped — net effect is ONE relayout
     * that happens as soon as the header read finishes instead of
     * waiting for the full decode, rather than a relayout on each.
     */
    public void applyKnownAspectRatioEarly(@Nullable String aspectKey, float ratio) {
        if (ratio <= 0f || aspectKey == null || !aspectKey.equals(mediaAspectKey)) return;
        if (mediaAspectRatio > 0f) return; // already known by some other path — nothing to do
        mediaAspectRatio = ratio;
        MEDIA_ASPECT_CACHE.put(aspectKey, ratio);
        requestLayoutIfSizeChanged();
        invalidate();
    }
    // Cache key for the media currently bound to this view (mediaUrl for
    // images, video-thumbnail URL for videos) — set by bindMedia()/
    // bindVideo(), read by setMediaBitmap() to know where to store the
    // ratio once decoded. Null when unknown (caller passed no key) —
    // setMediaBitmap() simply skips the cache write in that case.
    private String mediaAspectKey;
    // Reused by drawCornerExpiryPill() below — avoids a `new RectF()` on
    // every draw() for cards (contact/location) that show the floating
    // expiry badge instead of a regular footer.
    final RectF cornerExpiryPillRect = new RectF();

    // ── Audio (voice message) bubble state — entirely separate mode from
    // isMedia/isMediaGroup/isReelShare (see AUDIO_* constants doc above). ──
    boolean isAudio = false;
    // v1251 MUSIC bubble: a picked audio FILE (song) is drawn WhatsApp-style (headphone tile + play + thin seekbar +
    // file name) instead of the voice-note look (waveform). Same "audio" message type / same playback engine; only the
    // draw + geometry differ. No waveform is generated or baked for these (audioLevels stays empty).
    // v1260 COMPACT: row 52->44dp, play 34->30dp, own footer line removed (time/tick now share the title line at the
    // right end), v-pad 8->6dp. Bubble height ~84dp -> ~56dp. Width 244->256dp so the title keeps room next to the time.
    static final float AUDIO_MUSIC_CONTENT_WIDTH_DP = 256f;
    static final float AUDIO_MUSIC_ROW_HEIGHT_DP    = 44f;
    static final float AUDIO_MUSIC_PLAY_SIZE_DP     = 30f;
    static final float AUDIO_MUSIC_SEEK_HIT_DP      = 26f;
    static final float AUDIO_MUSIC_VPAD_DP          = 6f;
    static final int   AUDIO_MUSIC_TILE_COLOR       = 0xFFE9692C;
    private static final float[] NO_LEVELS = new float[0];
    boolean audioMusic = false;
    @Nullable String audioTitle;                       // file name shown under the seekbar
    String audioDurText = "";                          // total duration "m:ss" shown in the tile while idle
    String audioTitleDraw = "";                        // ellipsized title, rebuilt only when width/title change (layout time)
    String audioTitleDrawNarrow = "";                  // v1260: same, but leaves room for the speed pill / size / % slot (playing or download pending)
    float audioLineBaseY = 0f;                         // v1262 PERF: text baseline of the title (song) / bottom (voice) line, computed once per layout - no FontMetrics per draw
    private float audioTitleMeasured = -1f;            // v1262 PERF: untruncated title width, measured once per (title) - drives the ellipsize shortcuts
    float audioFooterBaseY = Float.NaN;                // v1260: baseline of the time/tick footer = the title line (music bubbles only)
    private String audioTitleSrc; private int audioTitleW = -1; private int audioTitleWNarrow = -1;
    final RectF audioTileRect = new RectF();
    private TextPaint audioTitlePaintInst;
    /** Shared by layout (ellipsize) and AudioRenderer (draw) so both measure with the exact same paint. */
    TextPaint audioTitlePaint() {
        if (audioTitlePaintInst == null) {
            audioTitlePaintInst = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            audioTitlePaintInst.setTextSize(12.5f * density);
        }
        return audioTitlePaintInst;
    }
    float[] audioLevels = new float[0];
    // Raw seed string bindAudio() was called with — kept alongside
    // audioLevels purely so AudioRenderer can build the shared waveform-
    // mask cache key (seed+width+height) described at
    // sAudioWaveformMaskCache below without threading a new parameter
    // through draw(). Never "" vs null ambiguity: normalized to "" here.
    String audioSeed = "";
    float audioProgress = 0f;   // 0..1 played fraction, drives waveform fill + seek
    boolean audioPlaying = false;
    String audioSpeedLabel = "1\u00D7";               // v1238: speed pill text (pill only drawn while playing)
    final RectF audioSpeedRect = new RectF();         // pill bounds (right column, just above the time/tick footer)
    final RectF audioSpeedHitRect = new RectF();
    boolean audioLoop = false;                         // v1349: song loop on (icon drawn only while playing)
    final RectF audioLoopRect = new RectF();          // v1349: loop icon, left of the speed pill (song row only)
    final RectF audioLoopHitRect = new RectF();      // forgiving tap target around the pill
    /** v1518: loop button is drawn and tappable only while playing, paused part-way, or with loop already on. */
    boolean loopVisible() { return audioPlaying || audioProgress > 0f || audioLoop; }
    boolean audioLoopPressed = false;                  // v1503: finger is down on the loop button (pressed disc)
    private boolean audioLoopTouch = false;            // v1503: the current gesture STARTED inside audioLoopHitRect
    String audioElapsedText = ""; // "m:ss" while playing; empty when idle (mirrors legacy tv_audio_dur, which never shows a total duration upfront)
    final Paint audioBtnBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint audioBtnIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint audioWaveformIdlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint audioWaveformPlayedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint audioDurPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    // v1246: received voice note not on the device yet -> download glyph instead of ▶ (+ short size label in the
    // elapsed-time slot while idle). Set by the adapter right after bindAudio(); never touched while playing.
    boolean audioNeedsDownload;
    @Nullable String audioSizeLabel;
    final RectF audioBtnRect = new RectF();      // v1267: now the PLAY/PAUSE glyph slot (hit + dirty area)

    /** v1349: play/pause tap target grown to >= 48dp (Material min) without changing the drawn layout. Music: never steals the seekbar. */
    private boolean audioBtnHit(float x, float y) {
        final float min = 48f * density;
        final float ix = Math.max(0f, (min - audioBtnRect.width()) / 2f), iy = Math.max(0f, (min - audioBtnRect.height()) / 2f);
        float r = audioBtnRect.right + ix;
        if (audioMusic && !audioWaveformRect.isEmpty()) r = Math.min(r, Math.max(audioBtnRect.right, audioWaveformRect.left));
        return x >= audioBtnRect.left - ix && x < r && y >= audioBtnRect.top - iy && y < audioBtnRect.bottom + iy;
    }
    final RectF audioMicRect = new RectF();      // v1267: static mic disc (never in the live row)
    final RectF audioWaveformRect = new RectF();
    final android.graphics.Path audioPlayTrianglePath = new android.graphics.Path();
    // Reused int Rects for invalidateMediaDownloadRegion()/
    // invalidateFileDownloadRegion()/invalidateGroupCellRegion() below —
    // same pattern as audioDirtyRect/expiryDirtyRect (one reused Rect per
    // call site so no per-tick allocation), now that onDraw's skipFullCache
    // bypasses the outer full-bubble cache for the whole download instead
    // of only its indeterminate opening (see PERF #5 comment in onDraw).
    private final Rect mediaDownloadDirtyRect = new Rect();
    private final Rect fileDownloadDirtyRect = new Rect();
    private final Rect groupCellDirtyRect = new Rect();
    // Reused int Rect for invalidateAudioRow()/invalidateExpiryRegion() below
    // — dirty-region invalidate() needs an android.graphics.Rect (int), not
    // the RectF (float) types the rest of this view uses, and a fresh one
    // per tick would be its own per-frame allocation.
    private final Rect audioDirtyRect = new Rect();
    private final Rect expiryDirtyRect = new Rect();
    // Reused int Rect for invalidateReactionsRegion() below — same
    // no-per-tick-allocation pattern as audioDirtyRect/expiryDirtyRect.
    private final Rect reactionsDirtyRect = new Rect();
    // Reused int Rect for invalidatePollRegion() below — same pattern.
    private final Rect pollDirtyRect = new Rect();
    // Reused int Rect for invalidateBigReactionBadgeRegion() below.
    private final Rect bigReactionDirtyRect = new Rect();

    // ── Single-media manual download gate state — see setMediaDownloadGate(). ──
    boolean mediaGated = false;
    boolean mediaDownloading = false;
    int mediaDownloadProgress = -1; // -1 = indeterminate, 0-100 = live percent
    /** Idle gate pill shows a retry (circular arrow) icon instead of the download arrow — failed upload/download. */
    boolean mediaGateRetry = false;
    /** Queued upload while offline: clock icon + label; tap cancels (see setMediaWaitingForNetwork). */
    boolean mediaGateWaiting = false;
    /** True only for gates over SENT media (upload) — download gates share the same drawing code. */
    boolean mediaIsUpload = false;
    int mediaUploadStage = 0;                 // MediaUploadProgressTracker.STAGE_*
    @NonNull String mediaUploadSizeText = ""; // "5.4 MB / 12 MB" or ""
    /** Eased percentage actually drawn (the ring glides to the real value instead of jumping). */
    float mediaDisplayProgress = -1f;
    private android.animation.ValueAnimator mediaProgressAnimator;
    private String mediaGateA11y;
    private int mediaGateA11yBucket = -1;
    /** While uploading, the ring shows an X and a tap on the pill cancels the upload. */
    boolean mediaUploadCancelable = false;
    String mediaDownloadLabel = "";
    final Paint mediaGateScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint mediaGatePillBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint mediaGatePillTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final Paint mediaGatePillIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final RectF mediaGatePillRect = new RectF();

    // ── Live presence — "someone's viewing this message" dot + "listening/
    // watching" badge. Mirrors view_seen_dot/tv_listening_badge in
    // item_message_sent/received.xml — this is a FEATURE-PARITY add, not a
    // perf fix: canvas bubbles previously just silently dropped these two
    // live indicators since bindPresenceOnly() only ever wired the legacy
    // View fields (h.viewSeenDot/h.tvListeningBadge), which don't exist on
    // a canvas-rendered holder. Position mirrors the XML exactly: dot sits
    // on the bubble's own-side top corner (start for received, end for
    // sent), badge on the opposite top corner. ──
    boolean isBeingViewed = false;
    boolean isBeingPlayed = false;
    String playingBadgeText = "";
    private Paint viewingDotFillPaint;
    private Paint viewingDotStrokePaint;
    private Paint playingBadgeBgPaint;
    private TextPaint playingBadgeTextPaint;
    private Paint.FontMetrics playingBadgeFmScratch;
    private final RectF playingBadgeRect = new RectF();
    private final Rect presenceDirtyRect = new Rect();

    private void ensurePresencePaints() {
        if (viewingDotFillPaint != null) return;
        viewingDotFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        viewingDotFillPaint.setColor(0xFF22C55E); // matches dot_watching_msg.xml
        viewingDotStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        viewingDotStrokePaint.setColor(0xFFFFFFFF);
        viewingDotStrokePaint.setStyle(Paint.Style.STROKE);
        viewingDotStrokePaint.setStrokeWidth(1.5f * density);
        playingBadgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        playingBadgeBgPaint.setColor(0xFF8B5CF6); // matches bg_listening_badge.xml
        playingBadgeTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        playingBadgeTextPaint.setColor(0xFFFFFFFF);
        playingBadgeTextPaint.setFakeBoldText(true);
        playingBadgeTextPaint.setTextSize(spToPx(10f));
        playingBadgeFmScratch = new Paint.FontMetrics();
    }

    /** Show/hide the "someone's viewing this exact message" dot. Mirrors
     *  bindPresenceOnly()'s h.viewSeenDot visibility toggle for the legacy
     *  path — this is the canvas-bubble equivalent, called every time a
     *  viewing-presence broadcast comes in for this message. */
    public void setViewingDot(boolean viewing) {
        if (this.isBeingViewed == viewing) return;
        this.isBeingViewed = viewing;
        if (viewing) ensurePresencePaints();
        invalidatePresenceRegion();
    }

    /** Show/hide the "listening…"/"watching…" live-playback badge. Mirrors
     *  bindPresenceOnly()'s h.tvListeningBadge text+visibility for the
     *  legacy path. Pass playing=false to hide regardless of label. */
    public void setPlayingBadge(boolean playing, @Nullable String label) {
        String text = playing && label != null ? label : "";
        if (this.isBeingPlayed == playing && this.playingBadgeText.equals(text)) return;
        this.isBeingPlayed = playing;
        this.playingBadgeText = text;
        if (playing) ensurePresencePaints();
        invalidatePresenceRegion();
    }

    /** Dirty-region invalidate covering both the viewing-dot corner and the
     *  playing-badge corner (same pattern as invalidateReactionsRegion()/
     *  invalidatePollRegion() above). Neither indicator affects bubble
     *  size, so this never needs requestLayoutIfSizeChanged() — just redraw
     *  the two small top corners instead of the whole bubble. Presence
     *  broadcasts can arrive rapidly (typing/viewing pings), so this is a
     *  real hot path once wired up, same league as the audio-tick fix. */
    private void invalidatePresenceRegion() {
        if (bubbleRect.isEmpty()) {
            invalidateOverlay();
            return;
        }
        float dotR = 4.5f * density + 2f * density; // 9dp dot + stroke/AA slop
        float overlap = 3f * density;
        float dotCx = sent ? bubbleRect.right + overlap : bubbleRect.left - overlap;
        float dotTop = bubbleRect.top - overlap - dotR;
        float dotBottom = bubbleRect.top - overlap + dotR;
        float badgeMaxW = 140f * density; // generous fixed upper bound — text-dependent width
        float badgeTop = bubbleRect.top;
        float badgeBottom = bubbleRect.top + 4f * density + spToPx(10f) + 4f * density + 4f * density;
        float badgeLeft = sent ? bubbleRect.left : bubbleRect.right - badgeMaxW;
        float badgeRight = sent ? bubbleRect.left + badgeMaxW : bubbleRect.right;
        float left = Math.min(dotCx - dotR, badgeLeft);
        float right = Math.max(dotCx + dotR, badgeRight);
        float top = Math.min(dotTop, badgeTop);
        float bottom = Math.max(dotBottom, badgeBottom);
        presenceDirtyRect.set((int) left, (int) top, (int) right, (int) bottom);
        invalidate(presenceDirtyRect);
    }

    private void drawViewingDot(Canvas canvas) {
        float r = 4.5f * density; // 9dp diameter, matches dot_watching_msg.xml
        float overlap = 3f * density; // matches the -3dp corner overlap in XML
        float cx = sent ? bubbleRect.right + overlap - r : bubbleRect.left - overlap + r;
        float cy = bubbleRect.top - overlap + r;
        canvas.drawCircle(cx, cy, r, viewingDotFillPaint);
        canvas.drawCircle(cx, cy, r - viewingDotStrokePaint.getStrokeWidth() / 2f, viewingDotStrokePaint);
    }

    private void drawPlayingBadge(Canvas canvas) {
        if (playingBadgeText.isEmpty()) return;
        playingBadgeTextPaint.getFontMetrics(playingBadgeFmScratch);
        Paint.FontMetrics fm = playingBadgeFmScratch;
        float padH = 8f * density, padTop = 2f * density, padBottom = 2f * density;
        float textW = playingBadgeWidthCache.get(playingBadgeTextPaint, playingBadgeText);
        float textH = fm.descent - fm.ascent;
        float badgeW = textW + padH * 2;
        float badgeH = textH + padTop + padBottom;
        float marginTop = 4f * density;
        float marginSide = 6f * density;
        float top = bubbleRect.top + marginTop;
        float left = sent ? bubbleRect.left + marginSide : bubbleRect.right - marginSide - badgeW;
        playingBadgeRect.set(left, top, left + badgeW, top + badgeH);
        float corner = 10f * density;
        canvas.drawRoundRect(playingBadgeRect, corner, corner, playingBadgeBgPaint);
        float baseline = top + padTop - fm.ascent;
        canvas.drawText(playingBadgeText, left + padH, baseline, playingBadgeTextPaint);
    }

    // ── Reaction badge state — independent of text/media/group mode; any
    // of the three can have reactions overlaid. ──
    boolean hasReactions = false;
    String reactionsText = "";
    final TextPaint reactionsTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final RectF reactionsRect = new RectF();
    // PERF ADV: cached FontMetrics — getFontMetrics() allocates a new object
    // every call.  Since reactionsTextPaint's size/style never changes after
    // init, we compute once and reuse.  Nulled out only on text-size change.
    private android.graphics.Paint.FontMetrics reactionsTextFM = null;

    // ── Pinned label state ────────────────────────────────────────────
    boolean isPinned = false;
    final TextPaint pinnedLabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    int pinnedLabelHeight = 0;
    float pinnedLabelWidth = 0;

    // ── Group-chat sender-name state — mirrors tv_sender_name in
    // item_message_received.xml. Only meaningful for received messages. ──
    boolean hasGroupSender = false;
    String groupSenderName = "";
    // Feature: per-member name color — the uid the current groupSenderName
    // was derived from, so groupSenderPaint's color can be picked from
    // GROUP_SENDER_NAME_PALETTE deterministically per sender (see
    // groupSenderColorForUid()/setGroupSender(name, uid)). Null keeps the
    // old single brand_primary color (broadcast label, legacy callers).
    @Nullable String groupSenderUid = null;
    final TextPaint groupSenderPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    int groupSenderTextHeight = 0;
    float groupSenderWidth = 0;
    // Name-row geometry cache (x / ellipsized text / baseline). Name only — no role badge is drawn
    // (removed v1338/v1339).
    private float groupSenderNameCenterY = 0f;
    private float groupSenderNameCenterOffset = 0f;
    private boolean groupBadgeGeomValid = false;
    // v1131: what is actually drawn in the name slot — the full name, or its width-capped "Nam…" form (long
    // names are width-capped). Resolved in layoutGroupName() from the process-wide ellipsize cache.
    private String groupNameShown = "";
    private float groupNameShownW = 0f;
    // v1130: name recorded once into their own small RenderNode; every overlay redraw (footer tick,
    // seen-by, reactions, highlight...) replays it instead of re-shaping the name glyphs each time.
    // Re-recorded only when the label / colour or the row's geometry actually changed.
    // Small fixed palette of visually-distinguishable colors used for
    // per-member group-sender names (WhatsApp-style) — same uid always
    // maps to the same palette entry for the life of the process (see
    // groupSenderColorForUid()).
    private static final int[] GROUP_SENDER_NAME_PALETTE = {
            0xFFE17076, // red
            0xFF7BC862, // green
            0xFF459EDB, // blue
            0xFFF2994A, // orange
            0xFFA695E7, // purple
            0xFF2CA5A0, // teal
            0xFFEE7AAE, // pink
            0xFF9AA33C, // olive
            0xFF5C9BD5, // steel blue
            0xFFD2725A, // terracotta
            0xFF7E8CE0, // indigo
            0xFFC97BC9, // orchid
    };

    /**
     * Deterministic per-sender name color: same uid always yields the same
     * palette entry, both within a session and across app restarts (uses
     * String.hashCode(), which is content-based and stable — NOT
     * Object.hashCode()/identity). null/empty uid falls back to index 0
     * so callers that haven't migrated (e.g. the 1:1-broadcast label,
     * which has no real "member") still get a sane, stable color.
     */
    public static int groupSenderColorForUid(@Nullable String uid) {
        if (uid == null || uid.isEmpty()) return GROUP_SENDER_NAME_PALETTE[0];
        int idx = (uid.hashCode() & 0x7FFFFFFF) % GROUP_SENDER_NAME_PALETTE.length;
        return GROUP_SENDER_NAME_PALETTE[idx];
    }

    // ── Group-chat sender-AVATAR state (WhatsApp-style, 20dp, bottom-
    // aligned to the bubble's start edge) — was previously unmodeled (see
    // iv_sender_avatar being dead markup in the legacy layout); now bound
    // by MessagePagingAdapter via setGroupSenderAvatarBitmap(), sourced
    // from the group's already-loaded member list (no extra network/DB
    // call — see ChatAvatarBinder.bindBitmap() call site). Reserves its
    // column width (shifts bubbleLeft/maxTextWidth) whenever
    // hasGroupSenderAvatar is set — i.e. for every received group bubble,
    // INDEPENDENT of whether the sender-name row is shown (the name only
    // shows on the first bubble of a same-sender run, the avatar only on
    // the last; the column stays reserved on all of them so a run stays
    // left-aligned). ──
    Bitmap groupSenderAvatarBitmap = null;
    boolean hasGroupSenderAvatar = false;
    // WhatsApp-style run gating: in a run of consecutive messages from the
    // same sender ALL bubbles keep the reserved avatar column (so they stay
    // left-aligned together — hasGroupSenderAvatar, layout-affecting), but
    // only the LAST bubble of the run actually draws the circle. This flag
    // is draw-only (no re-measure when it flips). Default true so any
    // caller that never sets it keeps the old always-draw behaviour.
    boolean groupSenderAvatarShown = true;
    // Tap (full-screen viewer) / long-press (@mention) only make sense for a received GROUP
    // avatar; the sent-side and 1:1 avatars are display-only. Draw/touch-only (no re-measure).
    boolean groupSenderAvatarTappable = false;
    final Paint groupSenderAvatarPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    // PERF: the "no photo yet" placeholder used to be a Paint-drawn oval
    // (drawOval + AA paint every draw() for as long as the avatar was
    // unresolved). Now a pre-rendered flat-gray circle Bitmap, built once
    // per size and shared process-wide (see getGroupAvatarPlaceholderBitmap()
    // / GROUP_AVATAR_PLACEHOLDER_BITMAP_CACHE) — draw() is a plain
    // drawBitmap(). This field just memoizes the shared instance so the
    // per-frame path is a field read, not a synchronized cache lookup.
    private Bitmap groupSenderAvatarPlaceholderBmp;
    private float groupSenderAvatarPlaceholderDensity = -1f;   // v1329: density the cached placeholder was built for
    final RectF groupSenderAvatarRect = new RectF();

    // ── "Seen by" strip state (see SEEN_BY_* constants). hasSeenBy is the
    // only layout-affecting bit; everything else is draw-only and lives in
    // the dynamic overlay layer (never baked into the cached bubble
    // RenderNode/Picture), so a late avatar bitmap is just an invalidate. ──
    // Reactor avatars appended after the reaction badge's emoji text, and the
    // poll-voters strip in the poll card's "N votes" footer row. Assigned in
    // the constructor (need density).
    private MiniAvatarStrip reactionAvatars;
    private MiniAvatarStrip pollVoterAvatars;
    // v859: own snapshot of the last bound poll counts/myVote. The adapter hands in per-holder scratch
    // buffers that it mutates in place, and bindPoll() keeps those references in pollCounts/pollMyVote,
    // so the same-state guard must compare against private copies, never against the live arrays.
    private int[]     pollSigCounts;
    private boolean[] pollSigMyVote;
    private boolean   pollSigValid;
    /** Where PollRenderer last drew the voters strip (hit-test target; empty = none). */
    final RectF pollVotersRect = new RectF();
    boolean hasSeenBy = false;
    /** Identity of what the strip currently shows (reader uids + photo
     *  hashes, built by the adapter). Lets the adapter skip re-requesting
     *  bitmaps when a rebind carries the same readers, and lets a late
     *  async bitmap for a stale reader set be dropped. */
    /** v1122: the strip's state + draw live in MiniAvatarStrip (shared static paints, lazy Bitmap[]) — the
     *  per-view Paint/TextPaint/FontMetrics/RectF/Bitmap[] copies are gone. Assigned in the constructor. */
    private MiniAvatarStrip seenByAvatars;
    /** v1122: late async avatar arrivals (cold cache) coalesce into ONE dirty-rect redraw per frame. */
    private boolean seenByInvalidatePending;
    private Runnable seenByInvalidateRunnable; // lazy: only views that ever see an async arrival
    /** v1123: the whole strip recorded once into a tiny RenderNode (API 29+) and replayed with ONE op whenever this
     *  view's overlay redraws for another reason (footer tick, voice progress, upload state...). Lazy: only created
     *  after the strip was drawn twice unchanged; re-recorded only when its state / rect changes. */
    private android.graphics.RenderNode seenByNode;
    private RectF seenByNodeRect;           // rect the node was recorded for
    private boolean seenByNodeValid;
    private int seenByDrawsSinceChange;
    final RectF seenByRect = new RectF();
    private final android.graphics.Rect seenByDirtyRect = new android.graphics.Rect();

    // ── Forwarded-label state — stacks below the pinned-label/group-sender
    // row above the bubble (own row, own baseline; see onMeasure). ──
    boolean hasForwarded = false;
    String forwardedText = "";
    final TextPaint forwardedPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    int forwardedTextHeight = 0;
    float forwardedTextWidth = 0;
    // Baselines for all three "above the bubble" rows — computed once per
    // onMeasure() pass, consumed by the matching drawXxx() in onDraw() so
    // the draw path never has to re-derive vertical position from scratch.
    float pinnedBaselineY = 0;
    float groupSenderBaselineY = 0;
    float forwardedBaselineY = 0;

    // ── Quick-forward icon button — mirrors legacy btn_quick_forward
    // (item_message_sent/received.xml): a small circular tap target that
    // sits just OUTSIDE the bubble — to the LEFT of a sent bubble, to the
    // RIGHT of a received one — vertically centered against it. Adapter
    // decides visibility (media/link messages only, same rule as the
    // legacy btnQuickForward.setVisibility() check) via
    // setQuickForwardVisible(); position is recomputed every onMeasure()
    // pass from bubbleRect/bubbleLeft, same as every other overlay here. ──
    boolean showForwardBtn = false;
    final RectF forwardBtnRect = new RectF();
    static final float FORWARD_BTN_SIZE_DP   = 46f;
    static final float FORWARD_BTN_MARGIN_DP = 0f;
    // Neon tap animation (ForwardNeonButton): tap -> 1.6s animation, the real
    // forward action fires at ForwardNeonButton.ACTION_AT_MS. fwdAnimStart<0 = idle.
    private long fwdAnimStart = -1L;
    // Pressed feedback (scale-down while the finger is on the button) and a
    // larger touch target than the 38dp drawn button (outer side + top/bottom).
    private boolean fwdPressed = false;
    // Cached theme flag for the forward button (refreshed on attach / config change).
    private boolean fwdDarkCached = true;
    private android.graphics.Bitmap fwdIdleBmp;
    private float fwdIdleSize = -1f;
    private boolean fwdIdleDark;
    private final RectF forwardHitRect = new RectF();
    // v1375: key of the last forwardBtnRect/forwardHitRect computation (see drawForwardButton)
    private float fwdGeoL = Float.NaN, fwdGeoT, fwdGeoR, fwdGeoB, fwdGeoDensity;
    private boolean fwdGeoSent;
    private static final float FORWARD_BTN_HIT_SLOP_DP = 5f;
    private boolean fwdFirePending;
    private final Runnable fwdFireRunnable = new Runnable() {
        @Override public void run() {
            // v1450: fires at the END of the animation, when draw() has already reset fwdAnimStart, so cancellation is
            // tracked by its own flag (cancelForwardAnim clears it on recycle / detach).
            if (!fwdFirePending) return;
            fwdFirePending = false;
            if (clickListener != null) clickListener.onForwardClick();
        }
    };

    private void startForwardAnim() {
        if (fwdAnimStart >= 0 || fwdFirePending) return;   // already running - ignore extra taps
        if (channelStyle) {   // v1470: plain pill -> haptic + immediate action
            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            if (clickListener != null) clickListener.onForwardClick();
            return;
        }
        if (ForwardNeonButton.motionReduced(getContext())) {
            // System animations are off: skip the animation, act right away.
            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            if (clickListener != null) clickListener.onForwardClick();
            return;
        }
        fwdAnimStart = android.os.SystemClock.uptimeMillis();
        fwdFirePending = true;
        removeCallbacks(fwdFireRunnable);
        postDelayed(fwdFireRunnable, ForwardNeonButton.ACTION_AT_MS);
        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
        if (clickListener != null) clickListener.onForwardTapStart();   // v1451: warm the forward screen during the animation
        overlayDirty = true;
        super.postInvalidateOnAnimation(); // v885: forward button is overlay-only, keep cached node valid
    }

    private void cancelForwardAnim() {
        removeCallbacks(fwdFireRunnable);
        fwdFirePending = false;
        fwdPressed = false;
        if (fwdAnimStart >= 0) { fwdAnimStart = -1L; invalidateOverlay(); }
    }

    // forwardBtnBgPaint/forwardBtnIconPaint retired — the circle+chevron
    // glyph they drew is now pre-rendered once per size into
    // FORWARD_BTN_BITMAP_CACHE (see getForwardButtonBitmap()) and blitted,
    // so no per-instance Paint is needed for it any more.


    // ── Deleted-message placeholder style — only affects the plain-text
    // path (bind()); caller substitutes the placeholder string itself. ──
    boolean isDeletedStyle = false;

    // ── Disappearing-message countdown state — an extra segment in the
    // footer row, drawn just before the timestamp/tick. ──
    boolean hasExpiry = false;
    String expiryText = "";
    final TextPaint expiryPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    // ── Media GROUP (multi-image/video grid) state — entirely separate
    // from the single-image `isMedia` state above. ──
    boolean isMediaGroup = false;
    java.util.List<GridItem> groupItems = java.util.Collections.emptyList();
    Bitmap[] groupBitmaps = new Bitmap[0];
    final RectF[] groupRects = new RectF[GROUP_MAX_VISIBLE];
    int groupVisibleCount = 0;
    // PERF: grid size was once computed in onMeasure and again
    // in onLayout for the exact same groupVisibleCount — same result,
    // wasted work, plus a `new int[2]` allocation each time. onMeasure now
    // stores its result here so onLayout just reads it back.
    int cachedGroupGridW, cachedGroupGridH;
    // Hybrid album layout (see MediaGroupLayout). v1580: the default-width and caption-widened grids are
    // cached separately, so a long-caption album no longer recomputes both on every measure.
    // [0]=W,[1]=H, then l,t,r,b per cell relative to the grid origin.
    private final float[] groupBaseBuf = new float[MediaGroupLayout.outLength()];
    private final float[] groupWideBuf = new float[MediaGroupLayout.outLength()];
    private float[] groupLayoutBuf = groupBaseBuf;   // whichever grid is in use now
    private final float[] groupAspects = new float[MediaGroupLayout.MAX_VISIBLE];
    private float groupBaseDensity = -1f, groupWideDensity = -1f;   // -1 = stale
    private int groupWideWidthPx;
    int groupRemaining = 0; // >0 only on the last visible cell when total > GROUP_MAX_VISIBLE
    boolean groupHasCaption = false;
    StaticLayout groupCaptionLayout;
    final RectF groupContentRect = new RectF(); // grid-only area (no reply, no caption row — caption is a separate row below this rect)
    final Paint groupCellBgPaint = new Paint();
    // v39: hairline border for each grid cell — mirrors mediaBorderPaint's
    // v35 fix (single image/video bubble), color resolved per-bind in
    // bindMediaGroup() via MEDIA_BORDER_COLOR_LIGHT/DARK, not here.
    final Paint groupCellBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint groupScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupMoreOverlayPaint = new Paint();
    final TextPaint groupMoreTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupPlayCirclePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupPlayRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG); // hairline ring traced around the frosted play disc
    final Paint groupPlayTrianglePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint groupDurationTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupDurationBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupDurationBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final android.graphics.Matrix groupShaderMatrix = new android.graphics.Matrix();
    final android.graphics.Path groupPlayTrianglePath = new android.graphics.Path();
    final TextPaint groupCaptionTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint groupItemCaptionPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupItemCaptionScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // ── Mixed-group audio/file cell paints — no thumbnail for these cells,
    // just a dark placeholder + glyph + filename/duration label, mirroring
    // MediaGroupLayoutHelper.buildCell()'s isAudio||isFile branch. ──
    final Paint groupFileCellBgPaint = new Paint();
    final Paint groupFileGlyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint groupFileLabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    // ── Received-group manual download-gate state — only ever set for
    // RECEIVED groups (see setGroupDownloadGate()); stays all-false/inert
    // for SENT groups and for received groups with nothing left to
    // download. Recomputed fresh on every bindMediaGroup() so a recycled
    // view never carries a stale gate from the previous message. ──
    boolean groupGateActive = false;
    int groupGatePendingCount = 0;
    /** Total size of the pending cells ("4.2 MB") for the master pill; null when any size is unknown. */
    @Nullable String groupGatePendingSizeText = null;
    boolean[] groupCellPending = new boolean[0];
    boolean[] groupCellDownloading = new boolean[0];
    int[] groupCellProgress = new int[0]; // parallel to groupCellDownloading; -1 = indeterminate
    // v603: SENT-group upload failed per cell (draws the retry arrow instead of the download arrow).
    // An uploading cell reuses groupCellPending+groupCellDownloading+groupCellProgress (same dim+ring).
    boolean[] groupCellFailed = new boolean[0];
    final Paint groupGateScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupGatePillBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint groupGatePillTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupGatePillIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupCellGateDimPaint = new Paint();
    final Paint groupCellGateBadgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint groupCellGateIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final RectF groupGatePillRect = new RectF();
    final android.graphics.Path groupGateIconPath = new android.graphics.Path();

    // ── Reel-share card state — entirely separate mode from isMedia/
    // isMediaGroup (see REEL_* constants doc above). ──
    boolean isReelShare = false;
    String reelUsername = REEL_DEFAULT_USERNAME;
    Bitmap reelThumbBitmap;
    Bitmap reelAvatarBitmap;
    boolean reelHasCaption = false;
    String reelCaptionText = "";
    StaticLayout reelCaptionLayout;
    final RectF reelCardRect = new RectF();
    final RectF reelAvatarRect = new RectF();
    final Paint reelCardBgPaint = new Paint();
    final Paint reelThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint reelAvatarPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint reelAvatarPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint reelUsernamePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint reelPlayIconPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint reelCaptionPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint reelLabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    GradientDrawable reelTopGradient;
    GradientDrawable reelBottomGradient;
    final android.graphics.Matrix reelShaderMatrix = new android.graphics.Matrix();
    final android.graphics.Matrix reelAvatarShaderMatrix = new android.graphics.Matrix();

    // ── Contact-share card state — entirely separate mode from isMedia/
    // isMediaGroup/isReelShare/isAudio (see CONTACT_* constants doc above). ──
    boolean isContact = false;
    /** Only meaningful while isContact: the card is a group/channel invite. */
    boolean isInviteCard = false;
    String invitePlaceholderGlyph = "";
    /** Time colour on the invite card (resolved with the other invite colours, never in draw). */
    int inviteFooterColor;
    final Paint inviteStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint inviteGlyphPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    String contactName = "";
    /** Card action label; "View Contact" or an invite card's constant label. */
    String contactButtonText = CONTACT_BUTTON_TEXT;
    String contactPhone = "";
    Bitmap contactAvatarBitmap;
    final RectF contactCardRect = new RectF();
    final RectF contactAvatarRect = new RectF();
    final RectF contactButtonRect = new RectF(); // "View Contact" row — the only tappable sub-region
    final Paint contactCardBgPaint = new Paint();
    final Paint contactDividerPaint = new Paint();
    final Paint contactAvatarPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint contactAvatarPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint contactNamePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint contactPhonePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint contactButtonTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final android.graphics.Matrix contactAvatarShaderMatrix = new android.graphics.Matrix();

    boolean isLocation = false;
    String locationAddress = "";
    Bitmap locationMapBitmap;
    StaticLayout locationAddressLayout;
    final RectF locationCardRect = new RectF();
    final RectF locationMapRect = new RectF();
    final RectF locationButtonRect = new RectF(); // "Open in Maps" row — the only tappable sub-region
    final Paint locationMapBgPaint = new Paint();
    final Paint locationMapBitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint locationPinPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint locationDividerPaint = new Paint();
    final Paint locationAddressBgPaint = new Paint();
    final Paint locationButtonBgPaint = new Paint();
    final TextPaint locationAddressTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint locationButtonTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final android.graphics.Path locationPinPath = new android.graphics.Path();
    final android.graphics.Matrix locationMapShaderMatrix = new android.graphics.Matrix();

    // ── Poll card state ─────────────────────────────────────────────────────
    boolean isPoll        = false;
    String   pollQuestion  = "";
    boolean  pollClosed    = false;
    boolean  pollMultiChoice = false;
    String[] pollOptions   = new String[0];
    int[]    pollCounts    = new int[0];
    boolean[] pollMyVote   = new boolean[0];
    boolean[] pollIsLeader = new boolean[0];
    int      pollTotal     = 0;
    // Localized strings resolved once per bind (not per draw frame).
    String   pollLabelText = "";
    String   pollChipText  = "";
    String   pollSubtitleText = "";
    String   pollFooterText = "";
    /** 1:1 non-anonymous poll with votes: the footer text opens the who-voted list. */
    boolean  pollFooterTappable = false;
    StaticLayout   pollQuestionLayout;
    StaticLayout[] pollOptionLayouts = new StaticLayout[0];
    float[]        pollFillWidths    = new float[0];
    // v989: per-message layout/geometry holder (replaces the v987 per-instance string keys + static-LRU lookups on
    // the measure path) and the precomputed row geometry PollRenderer reads instead of re-deriving it per record.
    PollLayoutSet  pollLayoutSet;
    int            pollEnvKey;                 // density + scaledDensity fingerprint (0 = not yet computed)
    float[]        pollRowH = new float[0];    // per-option row height (px)
    float          pollRowsTopRel = 0f;        // first row top, relative to the card content top
    // v989: poll card = TWO child RenderNodes (see PollRenderer). Dirty flags say what must be re-recorded.
    private android.graphics.RenderNode pollStaticNode, pollVoteNode;
    private boolean pollStaticDirty = true, pollDynDirty = true;
    private boolean pollNodesInOuter;
    private int   pollSnapW = -1, pollSnapH = -1;
    private float pollSnapLeft, pollSnapTop, pollSnapBW, pollSnapCardH;
    // v987: "100%" width, chip text width cache (chip text is only "LIVE"/"CLOSED")
    float          pollPctMaxTextW = 0f;
    final java.util.ArrayList<RectF> pollOptionRects = new java.util.ArrayList<>();
    float pollHeaderRowH  = 0f;
    float pollSubtitleH   = 0f;
    float pollTotalCardH  = 0f;
    // PERF: scratch objects reused every PollRenderer.draw() call instead of
    // `new RectF()`/`new Path()` per option per frame — draw() runs on every
    // onDraw(), so these used to allocate on every scroll frame a poll
    // bubble was visible for. See PollRenderer.draw()'s option-row loop.
    final RectF pollFillRectScratch = new RectF();
    final android.graphics.Path pollFillClipPath = new android.graphics.Path();
    // Paints (initialised in constructor)
    final Paint     pollOptionBgPaint    = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint     pollFillPaint        = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint     pollStrokePaint      = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint pollHeaderLabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint pollChipPaint        = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint pollQuestionPaint    = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint pollSubtitlePaint    = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint pollOptionTextPaint  = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint pollOptionPctPaint   = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint pollFooterPaint      = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    // ── GIF bubble state — reuses the isMedia/mediaRect/mediaBitmap
    // infrastructure entirely (same 180dp square, same download-gate overlay,
    // same timestamp pill) with just a "GIF" badge pill drawn in the top-start
    // corner of the thumbnail to signal the content is animated. ──
    boolean isGifBubble = false;
    // Sticker bubble — reuses the exact same single-image slot/download-gate
    // as bindMedia()/bindGif(), just with no "GIF" badge pill (MediaRenderer
    // only draws that badge when isGifBubble is true). See bindSticker().
    boolean isStickerBubble = false;

    // ── File bubble state — card-style bubble (240dp wide): left icon circle,
    // centre name+size row, right download/open action button, footer below. ──
    boolean isFileBubble        = false;
    private static float sFileCardH, sFileCardKeyD, sFileCardKeySp;   // v1284: main thread (onMeasure) only
    String  fileNameText        = "";
    String  fileSizeMimeText    = "";
    int     fileIconColor       = 0xFF607D8B;
    int     fileKind            = FileTypeIcons.K_OTHER;   // v1283: resolved once in bindFile()
    int     fileTextEpoch       = -1;                      // v1294: BubbleColorStore.sEpoch the text colour was resolved at
    int     fileTextColor       = 0xFF1A1A1A;              // v1283: bubble text colour, kept current by bindFile()/refreshThemeColors()
    boolean fileIsCached        = false;
    boolean fileIsDownloading   = false;
    int     fileDownloadPercent = 0;
    float   fileCardHeight      = 0f;
    final RectF fileActionRect  = new RectF(); // tap target for ⬇/⬗ button
    static final float FILE_CARD_W_DP     = 240f;
    static final float FILE_LIFT_DP = 3f;   // v1310: name/size + action sit this much higher; time/tick use the bottom padding
    static final float FILE_ICON_COL_DP   = 38f;   // v1291: rounded tile; its height = song tile (44dp)
    static final float FILE_ACTION_COL_DP = 44f;
    static final float FILE_ROW_PAD_DP    = 8f;


    // ── Link-preview card state — only meaningful alongside the
    // plain-text bind() mode (see LINK_PREVIEW_* constants doc above).
    // hasThumb is set upfront in setLinkPreview() (from whether
    // LinkPreviewFetcher.Result.imageUrl was non-empty) so the card's
    // reserved height is correct even before the Bitmap itself arrives
    // via setLinkPreviewThumbBitmap(). ──
    // ── View-once bubble state (Feature 13's 3 special layouts) ──
    boolean isViewOnce = false;
    int viewOnceVariant = VIEW_ONCE_RECEIVED;
    String viewOnceSublabel = "";
    String viewOnceExpiredLabel = "Opened";
    String viewOnceOpenedAtText = "";
    boolean viewOnceShowOpenedAt = false;
    final RectF viewOnceCardRect = new RectF();
    final Paint viewOnceBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint viewOnceIconPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint viewOnceLabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint viewOnceSublabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint viewOnceTimePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    // ── Reel-seen / Status-seen "watched/seen" system bubbles ──
    boolean isSeenBubble = false;
    boolean isCallEntry = false;
    String callEntryIcon = "";
    String callEntryLabel = "";
    int callEntryLabelColor = 0xFFFFFFFF;
    String callEntryTime = "";
    final RectF callEntryPillRect = new RectF();
    final Paint callEntryBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint callEntryIconPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint callEntryLabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint callEntryDotPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint callEntryTimePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    boolean seenIsReel = false; // true = reel_seen (🎬), false = status_seen (👁)
    /** Overrides the static "Watched your reel" label — used for batched
     *  reel-seen bubbles ("Watched 5 of your reels"). Null = use default. */
    @Nullable String seenLabelOverride;
    Bitmap seenAvatarBitmap;
    Bitmap seenThumbBitmap;
    boolean seenHasThumb = false;
    String seenName = "";
    boolean seenHasName = false;
    final RectF seenAvatarRect = new RectF();
    final RectF seenCardRect = new RectF();
    final RectF seenThumbRect = new RectF();
    final Paint seenCardBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // Folded-corner (dog-ear) flap + its crease line — see SeenBubbleRenderer.draw()
    final Paint seenCardFoldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint seenCardCreasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint seenAvatarPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint seenAvatarPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint seenThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint seenThumbBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint seenOverlayIconPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint seenIconPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint seenLabelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint seenNamePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint seenTimePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final android.graphics.Matrix seenAvatarShaderMatrix = new android.graphics.Matrix();
    final android.graphics.Matrix seenThumbShaderMatrix = new android.graphics.Matrix();

    boolean hasLinkPreview = false;
    String linkPreviewUrl = "";
    // Link-preview v34: skeleton, description line, video play button, press state, theme colours.
    boolean linkLoading, linkIsVideo, linkPressed;
    String linkDescription = "";
    String linkDescLine = "";
    final TextPaint linkDescPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linkPressedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean linkColorsReady;
    private int linkColorsBg, linkColorsText;
    int linkTitleColor = 0xFFFFFFFF;
    // v37 compact card (chat bubbles; channel posts keep the old card).
    static final float LINK_CARD_BUBBLE_DP = 260f;
    static final float LINK_CARD_INSET_DP  = 3f;
    private int linkCardMeasuredW;
    boolean linkTextHidden;                       // message is only the URL -> the card replaces the text
    String linkDomainLine = "";
    final Path linkCardPath = new Path();
    final float[] linkRadii = new float[8];
    private float linkPathL = Float.NaN, linkPathT, linkPathR, linkPathB;
    private boolean linkPathTail;
    final Paint linkBadgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint linkBadgeTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final Paint linkPlayFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint linkPlayRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    boolean linkModern() { return hasLinkPreview && !channelStyle; }

    /** Thumbnail width of the compact card in px: the exact decode target. */
    public static int linkThumbWidthPx(Context ctx) {
        final float d = ctx.getResources().getDisplayMetrics().density;
        final int maxBubble = Math.round(ctx.getResources().getDisplayMetrics().widthPixels * MAX_BUBBLE_WIDTH_FRACTION);
        return Math.min(Math.round(LINK_CARD_BUBBLE_DP * d), maxBubble) - 2 * Math.round(LINK_CARD_INSET_DP * d);
    }

    /** Card outline: concentric with the 8dp bubble; the tail-side top corner stays sharp like the bubble's. */
    void ensureLinkCardPath() {
        final boolean sharp = bubbleTailShown
                && linkCardRect.top - bubbleRect.top <= LINK_CARD_INSET_DP * density + 1f;
        if (linkCardRect.left == linkPathL && linkCardRect.top == linkPathT && linkCardRect.right == linkPathR
                && linkCardRect.bottom == linkPathB && sharp == linkPathTail) return;
        linkPathL = linkCardRect.left; linkPathT = linkCardRect.top;
        linkPathR = linkCardRect.right; linkPathB = linkCardRect.bottom; linkPathTail = sharp;
        java.util.Arrays.fill(linkRadii, (CORNER_RADIUS_DP - LINK_CARD_INSET_DP) * density);
        if (sharp) {
            final int i = sent ? 2 : 0;   // radii order: TL, TR, BR, BL (x,y pairs)
            linkRadii[i] = linkRadii[i + 1] = density;
        }
        linkCardPath.rewind();
        linkCardPath.addRoundRect(linkCardRect, linkRadii, Path.Direction.CW);
    }
    String linkTitle = "";
    String linkDomain = "";
    boolean linkHasThumb = false;
    Bitmap linkThumbBitmap;
    StaticLayout linkTitleLayout;
    int linkCardHeight = 0;
    final RectF linkCardRect = new RectF();
    final RectF linkThumbRect = new RectF();
    final Paint linkCardBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint linkThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint linkThumbPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint linkDomainPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint linkTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    final android.graphics.Matrix linkThumbShaderMatrix = new android.graphics.Matrix();

    OnBubbleClickListener clickListener;
    private PollAccessibilityHelper pollA11y;
    final GestureDetector gestureDetector;

    // Set true the instant onLongPress() fires the reel peek preview for
    // the CURRENT touch sequence, cleared again on the next ACTION_DOWN.
    // Needed because the reel-card ACTION_UP branch below used to always
    // call onImageClick() (full-screen open) no matter what — so a long
    // press opened the mini-player peek at ~500ms as intended, but then
    // the same gesture's finger-lift (ACTION_UP) ALSO fired the full-
    // screen open on top of it. The full-screen Activity covered the
    // peek popup immediately, so it only became visible again once the
    // user pressed back — the "long-press opens full screen, then back
    // reveals the mini player" bug. Skipping onImageClick() here when
    // this flag is set makes a long-press open only the mini player.
    private boolean reelPeekConsumedThisTouch = false;

    // ── Feature: group sender-avatar tap / long-press state ────────────────
    // groupSenderAvatarRect (declared with the avatar's other draw state
    // above) is hit-tested manually here rather than through gestureDetector,
    // since it needs its own tap-vs-long-press distinction independent of
    // the whole-bubble click/long-click gestureDetector already owns (a
    // long-press starting on the avatar should mention that sender, NOT
    // also open the multi-select action sheet the bubble's own long-press
    // triggers). Mirrors the DOWN/MOVE/UP tracking a plain GestureDetector
    // does internally, just scoped to this one sub-rect.
    private boolean avatarTouchActive = false;
    private boolean avatarLongPressFired = false;
    private float avatarTouchDownX, avatarTouchDownY;
    private final Runnable avatarLongPressRunnable = () -> {
        avatarLongPressFired = true;
        avatarTouchActive = false;
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        if (clickListener != null) clickListener.onGroupSenderAvatarLongClick();
    };

    // ── Per-feature draw() renderers (feature-based file split) — bind/
    // measure/touch logic stays on this host view; each renderer only
    // owns the drawXxx(Canvas) body that used to live here directly. ──
    private final ReelShareRenderer reelShareRenderer = new ReelShareRenderer(this);
    private final ContactRenderer contactRenderer = new ContactRenderer(this);
    private final LocationRenderer locationRenderer = new LocationRenderer(this);
    private final ViewOnceRenderer viewOnceRenderer = new ViewOnceRenderer(this);
    private final SeenBubbleRenderer seenBubbleRenderer = new SeenBubbleRenderer(this);
    private final PollRenderer pollRenderer = new PollRenderer(this);
    private final MediaGroupRenderer mediaGroupRenderer = new MediaGroupRenderer(this);
    private final MediaRenderer mediaRenderer = new MediaRenderer(this);
    private final AudioRenderer audioRenderer = new AudioRenderer(this);
    private FileBubbleRenderer fileBubbleRenderer;   // v1286: created on this view's first bindFile(), not for every bubble
    private final LinkPreviewRenderer linkPreviewRenderer = new LinkPreviewRenderer(this);

    // ── PERF: Picture-based static-content cache — scoped narrowly to the
    // one confirmed repeated-full-redraw case: a single-image/video
    // bubble's indeterminate download/upload spinner (mediaGated &&
    // mediaDownloading && mediaDownloadProgress < 0), which calls
    // postInvalidateOnAnimation() every frame via drawProgressRing(). See
    // v108/v109's upgrade notes for the investigation that led here —
    // MediaGroupRenderer's per-cell shaders were already cached, and the
    // remaining full-bubble redraw during that spinner loop is the actual
    // cost left to cut.
    //
    // Deliberately NOT applied outside that state: RecyclerView doesn't
    // call onDraw() repeatedly for a bubble with no pending animation on
    // its own, so there's nothing to gain — or risk — from caching there.
    // Determinate progress (a real 0-100% value) is excluded from the
    // cache entirely and always draws directly, since it only changes on
    // genuine progress events rather than every frame.
    //
    // staticPictureDirty defaults true (correct-content-not-yet-cached) and
    // is explicitly set at every bind*()/setter call site that can change
    // what this cache would capture (bindMedia, setMediaBitmap,
    // setMediaDownloadGate, setMediaDownloadProgress,
    // clearMediaDownloadGate) — cheap enough to over-call everywhere in
    // doubt. It's also reset to true every time drawMediaWithOptionalCache()
    // runs in the *non*-cached branch, so the very next indeterminate-spinner
    // episode always starts from a fresh capture rather than a Picture left
    // over from whatever the view last showed before recycling.
    private android.graphics.Picture cachedMediaPicture;
    private boolean staticPictureDirty = true;
    private int cachedMediaPictureWidth = -1, cachedMediaPictureHeight = -1;
    // v37 PERF: RenderNode upgrade for this same inner cache — mirrors
    // PERF #5b below exactly, but matters more here: this is the ONE
    // cache in the whole file that's actively replayed every single frame
    // (the outer fullBubblePicture/fullBubbleRenderNode cache is bypassed
    // for the entire duration of the indeterminate spinner — see
    // onDraw's skipFullCache). A Picture replay walks its whole recorded
    // op-list on the CPU every frame for as long as the spinner runs;
    // RenderNode replays a GPU-side display list instead, so this is the
    // highest-value place in the file to make that swap. Falls back to
    // cachedMediaPicture on API 23-28 or a software canvas, same as the
    // outer cache does.
    private android.graphics.RenderNode cachedMediaRenderNode;

    // ── PERF #5/#3: Static-bubble Picture cache ───────────────────────────
    // Covers the stable bubble draw (background drawable, group sender, reply
    // preview, text, media, footer). The small live overlays — reactions and
    // viewing/listening presence — are drawn as a second layer after this
    // cache. That keeps a reaction/presence update from re-recording the
    // entire bubble.
    //
    // Design:
    //   • fullBubbleDirty starts true and is reset to true by the overridden
    //     invalidate() / postInvalidateOnAnimation() below, so any content
    //     change from ANY static-content setter or bind*() automatically
    //     invalidates the cache without per-method dirty flags. Dynamic
    //     overlay setters use dirty-region invalidation instead.
    //   • The cache is BYPASSED (draw directly) for two animation cases:
    //       – indeterminate download/upload spinner (already handled by the
    //         narrower cachedMediaPicture inside drawMediaWithOptionalCache)
    //       – audio playback (waveform progress animates ~60fps)
    //     For every other bubble state the cache hit path is a single
    //     canvas.drawPicture() call — essentially free.
    //   • Size-change detection: if the view is relaid out while the same
    //     message is bound, the recorded Picture is at the old size and must
    //     be discarded (same guard as cachedMediaPicture).
    private android.graphics.Picture fullBubblePicture;
    private boolean                   fullBubbleDirty    = true;
    private int                       fullBubblePictureW = -1;
    private int                       fullBubblePictureH = -1;

    // ── PERF #5b: RenderNode upgrade (API 29+) ───────────────────────────────
    // RenderNode is the hardware-accelerated successor to Picture: the
    // recorded display list lives on the GPU side and canvas.drawRenderNode()
    // replays it without the CPU re-walking the draw-op list the way
    // canvas.drawPicture() does. On far off-screen bubbles that come back
    // into view after a long fling (e.g. jumping to the top of a big group
    // chat and flinging back down), this avoids re-rasterizing text/paths
    // that haven't changed at all — same content, same size, just re-shown.
    // Picture stays as the fallback for API 23-28 and for the rare
    // software-canvas case (e.g. a bitmap snapshot draw path).
    // v826: cheap main-thread-only counters + systrace sections to verify cache hit rate.
    public static int sRenderCacheHits, sRenderCacheMisses;
    public static String renderCacheStats() {
        int t = sRenderCacheHits + sRenderCacheMisses;
        return "bubble cache pre " + sRenderCachePreRecorded + " hit " + sRenderCacheHits + "/" + t
                + (t > 0 ? " (" + (100 * sRenderCacheHits / t) + "%)" : "");
    }
    private static final boolean SUPPORTS_RENDER_NODE =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q;
    private android.graphics.RenderNode fullBubbleRenderNode;

    // ── v885: process-wide, content-keyed RenderNode cache for plain-text bubbles ──
    // A plain-text bubble's display list depends only on (text, geometry, colours, tail, drawable).
    // Footer/ticks/reactions/seen-by/highlight are all live overlay. So the node can be shared by
    // any view that resolves to the same key: chat re-open, recycle->rebind and scroll-back become
    // lookups instead of re-records. Nodes are IMMUTABLE once put (never re-recorded, never
    // discardDisplayList()'d: a view's display list may still reference an evicted node, the native
    // RenderNode is ref-counted). Main thread only.
    private static final boolean SHARED_TEXT_NODE_ENABLED = true;
    // v1453: 192 -> 256 (scroll-back through a long chat stays lookups, not re-records); a node is a small GPU display
    // list. Low-RAM factor lowered 0.5 -> 0.375 so those devices keep the old 96 / 144 budget.
    private static final int SHARED_NODE_MAX = 256;      // default; scaled per device by initSharedBudget()
    private static int sSharedNodeMax = SHARED_NODE_MAX;
    private static int sSharedNodeMaxWeight = 384;
    private static boolean sSharedBudgetInit;
    /** v895: scale the shared-node budgets by device memory class (low-RAM: unchanged vs v895, big devices: up to 2x). */
    private static void initSharedBudget(android.content.Context c) {
        if (sSharedBudgetInit) return;
        sSharedBudgetInit = true;
        try {
            final android.app.ActivityManager am =
                    (android.app.ActivityManager) c.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            if (am == null) return;
            final int mc = am.getMemoryClass();
            final float f = am.isLowRamDevice() ? 0.375f : mc >= 384 ? 2f : mc >= 256 ? 1.5f : mc >= 192 ? 1f : 0.75f;
            sSharedNodeMax = Math.max(64, (int) (SHARED_NODE_MAX * f));
            sSharedNodeMaxWeight = Math.max(96, (int) (384 * f));
        } catch (RuntimeException ignored) { }
    }
    // v892: eviction is by WEIGHT (1 + lineCount/16), not just count: a 100-line expanded node costs ~7 short ones.
    private static final int SHARED_NODE_MAX_WEIGHT = 384;
    private static int sSharedWeight;
    private static final java.util.LinkedHashMap<SharedKey, android.graphics.RenderNode> SHARED_NODES =
            new java.util.LinkedHashMap<SharedKey, android.graphics.RenderNode>(256, 0.75f, true);
    /** Call from Application.onTrimMemory(>= TRIM_MEMORY_BACKGROUND) / theme change. */
    public static void clearSharedBubbleNodes() { SHARED_NODES.clear(); AUDIO_NODES.clear(); CONTACT_NODES.evictAll();
        MEDIA_NODES.clear(); sSharedWeight = 0; MediaRenderer.clearShaderCache(); }

    /** Main thread only: publish a node, then evict LRU entries until under both budgets. */
    private static void putSharedNode(SharedKey key, android.graphics.RenderNode n) {
        if (SHARED_NODES.put(key, n) == null) sSharedWeight += key.weight;
        trimSharedNodes(sSharedNodeMax, sSharedNodeMaxWeight, key);
    }

    private static void trimSharedNodes(int maxCount, int maxWeight, SharedKey keep) {
        java.util.Iterator<java.util.Map.Entry<SharedKey, android.graphics.RenderNode>> it =
                SHARED_NODES.entrySet().iterator();
        while ((SHARED_NODES.size() > maxCount || sSharedWeight > maxWeight) && it.hasNext()) {
            java.util.Map.Entry<SharedKey, android.graphics.RenderNode> e = it.next();
            if (e.getKey() == keep) continue;
            sSharedWeight -= e.getKey().weight;
            it.remove();
        }
        if (sSharedWeight < 0) sSharedWeight = 0;
    }

    /** v892: onTrimMemory hook (CallxApp already calls MessageBubbleCanvasView.trimMemory). Hops to main if needed. */
    private static void trimSharedNodesOnMain(final boolean all) {
        Runnable r = () -> {
            if (all) clearSharedBubbleNodes();
            else { trimSharedNodes(sSharedNodeMax / 4, sSharedNodeMaxWeight / 4, null); if (AUDIO_NODES.size() > 16) AUDIO_NODES.clear(); MEDIA_NODES.clear(); CONTACT_NODES.evictAll(); MediaRenderer.clearShaderCache(); }
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) r.run();
        else new android.os.Handler(android.os.Looper.getMainLooper()).post(r);
    }

    private static final class SharedKey {
        final CharSequence text;   // identity: the exact (cached) spanned text the layout was built from
        final int w, h, bl, bt, br, bb, textColor, textSizeBits, skewBits, alpha, lineCount, layoutW;
        final boolean sent, tail, deleted, inlineFooter, expanded;
        final Object typeface, drawable;
        final int hash;
        final int weight;
        // v893: everything else baked into the node by pinned/group-sender/forwarded/reply/link-preview rows
        final long decor;
        final Object r1, r2, r3, r4, r5;
        SharedKey(CharSequence text, int w, int h, android.graphics.RectF r, int textColor, float textSize,
                  float skew, int alpha, int lineCount, int layoutW, boolean sent, boolean tail,
                  boolean deleted, boolean inlineFooter, boolean expanded, Object typeface, Object drawable,
                  long decor, Object r1, Object r2, Object r3, Object r4, Object r5, int extraWeight) {
            this.text = text; this.w = w; this.h = h;
            this.bl = Float.floatToIntBits(r.left); this.bt = Float.floatToIntBits(r.top);
            this.br = Float.floatToIntBits(r.right); this.bb = Float.floatToIntBits(r.bottom);
            this.textColor = textColor; this.textSizeBits = Float.floatToIntBits(textSize);
            this.skewBits = Float.floatToIntBits(skew); this.alpha = alpha;
            this.lineCount = lineCount; this.layoutW = layoutW;
            this.weight = 1 + lineCount / 16 + extraWeight;
            this.decor = decor; this.r1 = r1; this.r2 = r2; this.r3 = r3; this.r4 = r4; this.r5 = r5;
            this.sent = sent; this.tail = tail; this.deleted = deleted; this.inlineFooter = inlineFooter;
            this.expanded = expanded;
            this.typeface = typeface; this.drawable = drawable;
            int hh = System.identityHashCode(text);
            hh = 31 * hh + w; hh = 31 * hh + h; hh = 31 * hh + bl; hh = 31 * hh + bt; hh = 31 * hh + br; hh = 31 * hh + bb;
            hh = 31 * hh + textColor; hh = 31 * hh + textSizeBits; hh = 31 * hh + skewBits; hh = 31 * hh + alpha;
            hh = 31 * hh + lineCount; hh = 31 * hh + layoutW;
            hh = 31 * hh + (sent ? 1 : 0) + (tail ? 2 : 0) + (deleted ? 4 : 0) + (inlineFooter ? 8 : 0) + (expanded ? 16 : 0);
            hh = 31 * hh + System.identityHashCode(drawable);
            hh = 31 * hh + (int) (decor ^ (decor >>> 32));
            hh = 31 * hh + System.identityHashCode(r1); hh = 31 * hh + System.identityHashCode(r2);
            hh = 31 * hh + System.identityHashCode(r3); hh = 31 * hh + System.identityHashCode(r4);
            hh = 31 * hh + System.identityHashCode(r5);
            this.hash = hh;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SharedKey)) return false;
            SharedKey k = (SharedKey) o;
            return hash == k.hash && w == k.w && h == k.h && bl == k.bl && bt == k.bt && br == k.br && bb == k.bb
                    && textColor == k.textColor && textSizeBits == k.textSizeBits && skewBits == k.skewBits
                    && alpha == k.alpha && lineCount == k.lineCount && layoutW == k.layoutW
                    && sent == k.sent && tail == k.tail && deleted == k.deleted && inlineFooter == k.inlineFooter
                    && expanded == k.expanded && decor == k.decor
                    && r1 == k.r1 && r2 == k.r2 && r3 == k.r3 && r4 == k.r4 && r5 == k.r5
                    && typeface == k.typeface && drawable == k.drawable && text == k.text;
        }
    }

    /** Node currently attached to this view (from SHARED_NODES). Never recorded into by the view. */
    private android.graphics.RenderNode sharedNode;
    private int sharedNodeW = -1, sharedNodeH = -1;
    // v891: identity-stable source text for the shared key (see onMeasure plain-text branch)
    private StaticLayout sharedKeySrcLayout;
    private CharSequence sharedKeySrc;

    /** Only the simplest text bubbles: nothing baked into the node besides bubble bg + glyphs. */
    private boolean isSharedNodeEligible() {
        // v982: idle voice notes share nodes too (see AUDIO_NODES) — reopen / recycle / scroll-back = lookup, not record.
        if (isAudio) {
            return SHARED_TEXT_NODE_ENABLED && SUPPORTS_RENDER_NODE && !audioPlaying && audioProgress == 0f
                    && audioElapsedText.isEmpty() && bubbleDrawable != null && sharedDecorStable();
        }
        if (isMedia) return mediaShareable();   // v983/v984: GIF / sticker / photo
        return SHARED_TEXT_NODE_ENABLED && isPlainTextBubble() && textLayout != null && bubbleDrawable != null
                && sharedDecorStable();   // v891 long bubbles; v893 pinned/group-sender/forwarded/reply/link-preview included
    }

    /** v893: decor rows may share nodes only while nothing in them is mid-animation or backed by a recycled bitmap. */
    private boolean sharedDecorStable() {
        if (hasReply) {
            if (replySenderLayout == null || replyTextLayout == null) return false;
            if (replyThumbAlpha < 1f || bigReactionLive) return false;
            if (replyThumb != null && replyThumb.isRecycled()) return false;
        }
        if (hasLinkPreview) {
            if (linkTitleLayout == null) return false;
            if (linkThumbBitmap != null && linkThumbBitmap.isRecycled()) return false;
        }
        return true;
    }

    /** v893: same geometry bookkeeping drawReplyPreview() does, for a node HIT (draw is skipped on a hit). */
    private void ensureReplyThumbGeometry() {
        final int thumbSize = Math.round(REPLY_THUMB_SIZE_DP * density);
        final int thumbMargin = Math.round(REPLY_THUMB_MARGIN_DP * density);
        final float thumbLeft = replyBoxRect.right - thumbMargin - thumbSize;
        final float thumbTop = replyBoxRect.top + (replyBoxRect.height() - thumbSize) / 2f;
        final float tr = replyCornerPx(density);
        if (thumbLeft != geomL || thumbTop != geomT || thumbSize != geomS || tr != geomR) {
            geomL = thumbLeft; geomT = thumbTop; geomS = thumbSize; geomR = tr;
            replyThumbDstRect.set(thumbLeft, thumbTop, thumbLeft + thumbSize, thumbTop + thumbSize);
            replyShaderMatrixValid = false;   // v1410: dst rect moved -> shader matrix must be rebuilt
            replyPlayPathValid = false;
        }
    }

    private static long dMix(long h, long v) { h = (h ^ v) * 0x100000001b3L; return h ^ (h >>> 29); }
    private static long dF(long h, float f) { return dMix(h, Float.floatToIntBits(f)); }
    private static long dS(long h, String t) { return dMix(h, t == null ? -7 : ((long) t.hashCode() << 8) ^ t.length()); }
    private static long dR(long h, android.graphics.RectF r) {
        return dF(dF(dF(dF(h, r.left), r.top), r.right), r.bottom);
    }
    // v893: decor inputs of the current bind (filled by computeSharedDecor(), read by buildSharedKey())
    private long dHash;
    private Object dR1, dR2, dR3, dR4, dR5;
    private int dWeight;

    /**
     * v893: hash/identity of every value that pinned / group-sender / forwarded / reply / link-preview rows bake into the
     * node, so those bubbles can share nodes too. Anything drawn into the node must be represented here.
     */
    private void computeSharedDecor() {
        long h = 0xcbf29ce484222325L;
        dR1 = dR2 = dR3 = dR4 = dR5 = null;
        int extra = 0;
        // v895: pinned label is overlay now -> not part of the node, so pinned/unpinned share nodes.
        // v1129: group sender name is overlay now (drawDynamicOverlayLayer) -> not part of the node.
        // Their row height is still in the node's geometry via h / bubbleRect in the SharedKey.
        if (hasForwarded) {
            h = dMix(h, 17);
            h = dS(h, forwardedText); h = dF(h, forwardedBaselineY);
            h = dMix(h, forwardedPaint.getColor());
        }
        if (hasReply) {
            h = dMix(h, 19);
            h = dR(h, replyBoxRect);
            h = dMix(h, replyBgPaint.getColor()); h = dMix(h, replyBarPaint.getColor());
            h = dMix(h, replySenderPaint.getColor()); h = dMix(h, replyTextPaint.getColor());
            h = dMix(h, hasThumbSlot() ? 1 : 0); h = dMix(h, replyVideo ? 1 : 0);
            h = dS(h, replyExpiredLabel);
            h = dMix(h, bigReactionBadge ? 1 : 0); h = dS(h, bigReactionEmoji); h = dF(h, bigReactionScale);
            h = dF(h, replyThumbAlpha);
            dR1 = replySenderLayout; dR2 = replyTextLayout; dR3 = replyThumb;
            if (replyThumb != null) extra += replyThumb.getByteCount() >> 16;
        }
        if (hasLinkPreview) {
            applyLinkColors();
            h = dMix(h, 23);
            h = dMix(h, linkLoading ? 1 : 0); h = dMix(h, linkIsVideo ? 1 : 0); h = dS(h, linkDescLine);
            h = dMix(h, linkTitleColor); h = dMix(h, linkDescPaint.getColor());
            h = dMix(h, linkThumbPlaceholderPaint.getColor());
            h = dR(dR(h, linkCardRect), linkThumbRect);
            h = dMix(h, linkHasThumb ? 1 : 0); h = dS(h, linkDomain);
            h = dMix(h, linkCardBgPaint.getColor()); h = dMix(h, linkDomainPaint.getColor());
            h = dMix(h, linkTextHidden ? 1 : 0); h = dS(h, linkDomainLine);
            dR4 = linkTitleLayout; dR5 = linkThumbBitmap;
            if (linkThumbBitmap != null) extra += linkThumbBitmap.getByteCount() >> 16;
        }
        dHash = h; dWeight = extra;
    }

    private SharedKey buildSharedKey(int w, int h) {
        computeSharedDecor();
        // Read colour/size/etc. from the LAYOUT's own paint: cached layouts own a dedicated TextPaint
        // (see onMeasure), and Layout.draw() uses that one, not this view's textPaint.
        final android.text.TextPaint lp = textLayout.getPaint();
        final CharSequence keyText = (sharedKeySrcLayout == textLayout && sharedKeySrc != null)
                ? sharedKeySrc : textLayout.getText();
        return new SharedKey(keyText, w, h, bubbleRect, lp.getColor(), lp.getTextSize(),
                lp.getTextSkewX(), lp.getAlpha(), textLayout.getLineCount(), textLayout.getWidth(),
                sent, bubbleTailShown, isDeletedStyle, footerInlineWithText,
                hasLongText && isTextExpanded, lp.getTypeface(), bubbleDrawable,
                dHash, dR1, dR2, dR3, dR4, dR5, dWeight);
    }

    /** Re-arms the per-view state drawBubbleContent() would have produced (footer anchor + tap rect). */
    private void restoreTextBubbleLiveState() {
        footerLiveValid = false;
        readMoreRect.setEmpty();
        final int hPad = Math.round(H_PADDING_DP * density);
        final int vPad = Math.round(V_PADDING_DP * density);
        final float textBlockTop = bubbleTop + headH + textReplyGapPx() + textTopPadPx();   // v1322
        if (hasReply && hasThumbSlot()) ensureReplyThumbGeometry();   // v893
        // v891: the node holds the "Read more" glyphs, but the tap rect is per-view live state -> set it without drawing.
        if (hasLongText) layoutReadMoreRect(bubbleLeft + hPad, textBlockTop + textLayout.getHeight());
        drawFooter(null, footerBaseline(), footerRight(hPad));
    }

    // ── v982: process-wide RenderNode cache for IDLE voice-note bubbles ──────────────────────────────────
    // Baked content = bubble bg + (optional) decor rows + play button + waveform mask draws; footer text/ticks, pin,
    // reactions etc. are live overlay. Recorded with sharedRecording=true so the card body goes INLINE (no per-view
    // cardNode child that trySwapCardFast() could later mutate under other views). Nodes are immutable once put.
    // Playing / seeking bubbles are not eligible (isSharedNodeEligible) and use the per-view path as before.
    private static boolean sharedRecording;
    private static final class AudioKey {
        // v1268 PERF: fields are no longer final so ONE static probe key can be refilled for every lookup (bind/draw = main thread
        // only, same thread that owns AUDIO_NODES). Before: `new AudioKey(...)` (21 fields) on EVERY acquireAudioSharedNode, i.e. every
        // voice-bubble bind/recycle during chat open and scroll. A key that is STORED in the map is always an immutable copy().
        String seed;
        int w, h, bl, bt, br, bb, idle, played, btnBg, btnIcon, hash;
        boolean sent, tail;
        Object drawable, r1, r2, r3, r4, r5;
        long decor;
        boolean music, needsDl;                       // v1263: baked into the idle node (glyph + label)
        String durText, sizeLabel;                    // v1263: duration / size label is baked into the idle node
        AudioKey() { }
        AudioKey(AudioKey o) {                        // immutable snapshot for map storage
            seed = o.seed; w = o.w; h = o.h; bl = o.bl; bt = o.bt; br = o.br; bb = o.bb;
            idle = o.idle; played = o.played; btnBg = o.btnBg; btnIcon = o.btnIcon; hash = o.hash;
            sent = o.sent; tail = o.tail; drawable = o.drawable;
            r1 = o.r1; r2 = o.r2; r3 = o.r3; r4 = o.r4; r5 = o.r5;
            decor = o.decor; music = o.music; needsDl = o.needsDl; durText = o.durText; sizeLabel = o.sizeLabel;
        }
        AudioKey set(String seed, int w, int h, android.graphics.RectF r, boolean sent, boolean tail, Object drawable,
                 int idle, int played, int btnBg, int btnIcon, long decor,
                 Object r1, Object r2, Object r3, Object r4, Object r5,
                 boolean music, boolean needsDl, String durText, String sizeLabel) {
            this.music = music; this.needsDl = needsDl;
            this.durText = durText != null ? durText : ""; this.sizeLabel = sizeLabel != null ? sizeLabel : "";
            this.seed = seed; this.w = w; this.h = h;
            this.bl = Float.floatToIntBits(r.left); this.bt = Float.floatToIntBits(r.top);
            this.br = Float.floatToIntBits(r.right); this.bb = Float.floatToIntBits(r.bottom);
            this.sent = sent; this.tail = tail; this.drawable = drawable;
            this.idle = idle; this.played = played; this.btnBg = btnBg; this.btnIcon = btnIcon;
            this.decor = decor; this.r1 = r1; this.r2 = r2; this.r3 = r3; this.r4 = r4; this.r5 = r5;
            int hh = seed.hashCode();
            hh = 31 * hh + w; hh = 31 * hh + h; hh = 31 * hh + bl; hh = 31 * hh + bt; hh = 31 * hh + br; hh = 31 * hh + bb;
            hh = 31 * hh + idle; hh = 31 * hh + played; hh = 31 * hh + btnBg; hh = 31 * hh + btnIcon;
            hh = 31 * hh + (sent ? 1 : 0) + (tail ? 2 : 0);
            hh = 31 * hh + System.identityHashCode(drawable);
            hh = 31 * hh + (int) (decor ^ (decor >>> 32));
            hh = 31 * hh + System.identityHashCode(r1); hh = 31 * hh + System.identityHashCode(r2);
            hh = 31 * hh + System.identityHashCode(r3); hh = 31 * hh + System.identityHashCode(r4);
            hh = 31 * hh + System.identityHashCode(r5);
            hh = 31 * hh + (music ? 1 : 0) + (needsDl ? 2 : 0);
            hh = 31 * hh + this.durText.hashCode(); hh = 31 * hh + this.sizeLabel.hashCode();
            this.hash = hh;
            return this;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof AudioKey)) return false;
            AudioKey k = (AudioKey) o;
            return hash == k.hash && w == k.w && h == k.h && bl == k.bl && bt == k.bt && br == k.br && bb == k.bb
                    && idle == k.idle && played == k.played && btnBg == k.btnBg && btnIcon == k.btnIcon
                    && sent == k.sent && tail == k.tail && drawable == k.drawable && decor == k.decor
                    && r1 == k.r1 && r2 == k.r2 && r3 == k.r3 && r4 == k.r4 && r5 == k.r5
                    && music == k.music && needsDl == k.needsDl
                    && durText.equals(k.durText) && sizeLabel.equals(k.sizeLabel)
                    && seed.equals(k.seed);
        }
    }
    /** v1268: reusable lookup probe (main thread only - same as AUDIO_NODES). Never stored in the map; put() gets a copy. */
    private static final AudioKey sAudioProbe = new AudioKey();
    private static final java.util.LinkedHashMap<AudioKey, android.graphics.RenderNode> AUDIO_NODES =
            new java.util.LinkedHashMap<AudioKey, android.graphics.RenderNode>(128, 0.75f, true);

    private static void putAudioNode(AudioKey key, android.graphics.RenderNode n) {
        AUDIO_NODES.put(key, n);
        final int max = Math.max(128, sSharedNodeMax);   // v1264 (#5): was max(48, sSharedNodeMax/2) -> evicted in chats > ~96 voice notes
        if (AUDIO_NODES.size() > max) {
            java.util.Iterator<java.util.Map.Entry<AudioKey, android.graphics.RenderNode>> it =
                    AUDIO_NODES.entrySet().iterator();
            while (AUDIO_NODES.size() > max && it.hasNext()) {
                if (it.next().getKey() == key) continue;
                it.remove();
            }
        }
    }

    // ── v983/v984: process-wide RenderNode cache for captionless, ungated GIF / sticker / photo bubbles ───────────────
    // Baked = bubble bg + decor + rounded bitmap (shader) + hairline border + "GIF" badge. Footer strip, download
    // gate, pin, reactions... are live overlay. Recorded INLINE (sharedRecording) — no per-view media child node.
    private boolean mediaShareable() {
        return SHARED_TEXT_NODE_ENABLED && SUPPORTS_RENDER_NODE && isMedia && !isMediaGroup && !isVideoMedia
                && !mediaGated && !mediaHasCaption && !hasVoiceStrip()
                && voiceStripRect.isEmpty() && mediaBitmap != null && !mediaBitmapIsPlaceholder
                && !mediaBitmap.isRecycled() && bubbleDrawable != null && sharedDecorStable();
    }
    private static final class MediaKey {
        final Object bmp, drawable, r1, r2, r3, r4, r5;
        final int w, h, bl, bt, br, bb, ml, mt, mr, mb, border, hash;
        final boolean sent, tail, gif;
        final long decor;
        MediaKey(Object bmp, int w, int h, android.graphics.RectF b, android.graphics.RectF m, int border,
                 boolean sent, boolean tail, boolean gif, Object drawable, long decor,
                 Object r1, Object r2, Object r3, Object r4, Object r5) {
            this.bmp = bmp; this.w = w; this.h = h;
            this.bl = Float.floatToIntBits(b.left); this.bt = Float.floatToIntBits(b.top);
            this.br = Float.floatToIntBits(b.right); this.bb = Float.floatToIntBits(b.bottom);
            this.ml = Float.floatToIntBits(m.left); this.mt = Float.floatToIntBits(m.top);
            this.mr = Float.floatToIntBits(m.right); this.mb = Float.floatToIntBits(m.bottom);
            this.border = border; this.sent = sent; this.tail = tail; this.gif = gif; this.drawable = drawable;
            this.decor = decor; this.r1 = r1; this.r2 = r2; this.r3 = r3; this.r4 = r4; this.r5 = r5;
            int hh = System.identityHashCode(bmp);
            hh = 31 * hh + w; hh = 31 * hh + h;
            hh = 31 * hh + bl; hh = 31 * hh + bt; hh = 31 * hh + br; hh = 31 * hh + bb;
            hh = 31 * hh + ml; hh = 31 * hh + mt; hh = 31 * hh + mr; hh = 31 * hh + mb;
            hh = 31 * hh + border;
            hh = 31 * hh + (sent ? 1 : 0) + (tail ? 2 : 0) + (gif ? 4 : 0);
            hh = 31 * hh + System.identityHashCode(drawable);
            hh = 31 * hh + (int) (decor ^ (decor >>> 32));
            hh = 31 * hh + System.identityHashCode(r1); hh = 31 * hh + System.identityHashCode(r2);
            hh = 31 * hh + System.identityHashCode(r3); hh = 31 * hh + System.identityHashCode(r4);
            hh = 31 * hh + System.identityHashCode(r5);
            this.hash = hh;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MediaKey)) return false;
            MediaKey k = (MediaKey) o;
            return hash == k.hash && bmp == k.bmp && w == k.w && h == k.h && bl == k.bl && bt == k.bt
                    && br == k.br && bb == k.bb && ml == k.ml && mt == k.mt && mr == k.mr && mb == k.mb
                    && border == k.border && sent == k.sent && tail == k.tail && gif == k.gif
                    && drawable == k.drawable && decor == k.decor
                    && r1 == k.r1 && r2 == k.r2 && r3 == k.r3 && r4 == k.r4 && r5 == k.r5;
        }
    }
    private static final java.util.LinkedHashMap<MediaKey, android.graphics.RenderNode> MEDIA_NODES =
            new java.util.LinkedHashMap<MediaKey, android.graphics.RenderNode>(48, 0.75f, true);

    private static void putMediaNode(MediaKey key, android.graphics.RenderNode n) {
        MEDIA_NODES.put(key, n);
        // nodes pin their bitmap -> keep the cap small (bounded decoded-bitmap memory)
        final int max = Math.max(16, Math.min(32, sSharedNodeMax / 8));
        if (MEDIA_NODES.size() > max) {
            java.util.Iterator<java.util.Map.Entry<MediaKey, android.graphics.RenderNode>> it =
                    MEDIA_NODES.entrySet().iterator();
            while (MEDIA_NODES.size() > max && it.hasNext()) {
                if (it.next().getKey() == key) continue;
                it.remove();
            }
        }
    }

    /** Drop shared media nodes whose bitmap was recycled (they would replay a blank/stale picture). Main thread. */
    private static void purgeRecycledMediaNodes() {
        java.util.Iterator<java.util.Map.Entry<MediaKey, android.graphics.RenderNode>> it =
                MEDIA_NODES.entrySet().iterator();
        while (it.hasNext()) {
            final Object b = it.next().getKey().bmp;
            if (b instanceof Bitmap && ((Bitmap) b).isRecycled()) it.remove();
        }
    }

    private boolean acquireMediaSharedNode(int w, int h) {
        computeSharedDecor();
        final MediaKey key = new MediaKey(mediaBitmap, w, h, bubbleRect, mediaRect, mediaBorderPaint.getColor(),
                sent, bubbleTailShown, isGifBubble, bubbleDrawable, dHash, dR1, dR2, dR3, dR4, dR5);
        android.graphics.RenderNode n = MEDIA_NODES.get(key);
        if (n != null && n.hasDisplayList()) {
            // hit: re-arm the per-view state MediaRenderer.draw()/drawMediaWithOptionalCache() would have produced
            footerLiveValid = false;
            mediaInnerInOuter = false;
            staticPictureDirty = false;
            readMoreRect.setEmpty();
            voiceBadgeRect.setEmpty(); voiceSpeedRect.setEmpty(); voiceDownloadRect.setEmpty();
            if (hasReply && hasThumbSlot()) ensureReplyThumbGeometry();
            sRenderCacheHits++;
            if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.hit();
        } else {
            final long _pt = com.callx.app.debug.BubblePerfStats.on ? System.nanoTime() : 0L;
            android.os.Trace.beginSection("Bubble.record");
            if (n == null) n = new android.graphics.RenderNode("mb");
            n.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = n.beginRecording();
            sharedRecording = true;
            try {
                drawBubbleContent(rc);
            } finally {
                sharedRecording = false;
                n.endRecording();
                android.os.Trace.endSection();
            }
            if (!n.hasDisplayList()) return false;
            putMediaNode(key, n);
            sRenderCacheMisses++;
            if (_pt != 0L) com.callx.app.debug.BubblePerfStats.rec(System.nanoTime() - _pt);
            if (isAudio) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_REC_AUDIO, System.nanoTime() - _pt);   // v1278
        }
        sharedNode = n;
        sharedNodeW = w; sharedNodeH = h;
        fullBubbleDirty = false;
        fullBubblePictureW = w; fullBubblePictureH = h;
        return true;
    }

    private boolean acquireAudioSharedNode(int w, int h) {
        computeSharedDecor();
        final AudioKey key = sAudioProbe.set(audioSeed, w, h, bubbleRect, sent, bubbleTailShown, bubbleDrawable,
                audioWaveformIdlePaint.getColor(), audioWaveformPlayedPaint.getColor(),
                audioBtnBgPaint.getColor(), audioBtnIconPaint.getColor(),
                dHash, dR1, dR2, dR3, dR4, dR5,
                audioMusic, audioNeedsDownload, audioDurText, audioSizeLabel);
        android.graphics.RenderNode n = AUDIO_NODES.get(key);
        if (n != null && n.hasDisplayList()) {
            // hit: re-arm the per-view live state drawBubbleContent() would have produced
            footerLiveValid = false;
            cardInnerInOuter = false;
            final int hPad = Math.round(H_PADDING_DP * density);
            final int vPad = Math.round(V_PADDING_DP * density);
            if (hasReply && hasThumbSlot()) ensureReplyThumbGeometry();
            drawFooter(null, footerBaseline(), footerRight(hPad));
            sRenderCacheHits++;
            if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.hit();
        } else {
            final long _pt = com.callx.app.debug.BubblePerfStats.on ? System.nanoTime() : 0L;
            android.os.Trace.beginSection("Bubble.record");
            if (n == null) n = new android.graphics.RenderNode("ab");
            n.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = n.beginRecording();
            sharedRecording = true;
            try {
                drawBubbleContent(rc);
            } finally {
                sharedRecording = false;
                n.endRecording();
                android.os.Trace.endSection();
            }
            if (!n.hasDisplayList()) return false;
            putAudioNode(new AudioKey(key), n);   // v1268: stored key = immutable copy; the probe is reused
            sRenderCacheMisses++;
            if (_pt != 0L) com.callx.app.debug.BubblePerfStats.rec(System.nanoTime() - _pt);
            if (isAudio) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_REC_AUDIO, System.nanoTime() - _pt);   // v1278
        }
        sharedNode = n;
        sharedNodeW = w; sharedNodeH = h;
        fullBubbleDirty = false;
        fullBubblePictureW = w; fullBubblePictureH = h;
        return true;
    }

    /**
     * Attach a shared node for the current content (lookup, else record once and publish).
     * @return false -> caller falls back to the per-view path.
     */
    private boolean acquireSharedNode(int w, int h) {
        // v886: HWUI discards display lists of every node reachable from a window's tree on
        // trim / window destroy (activity stop, chat close). A shared node can therefore be alive in
        // SHARED_NODES with an EMPTY display list -> draws nothing (bubble bg + text vanish on reopen).
        // Always verify hasDisplayList(); if lost, re-record the same node in place (same key => same content).
        if (sharedNode != null && !fullBubbleDirty && w == sharedNodeW && h == sharedNodeH
                && sharedNode.hasDisplayList()) return true;
        if (isAudio) return acquireAudioSharedNode(w, h);   // v982
        if (isMedia) return acquireMediaSharedNode(w, h);   // v983
        final SharedKey key = buildSharedKey(w, h);
        android.graphics.RenderNode n = SHARED_NODES.get(key);
        if (n != null && n.hasDisplayList()) {
            restoreTextBubbleLiveState();
            sRenderCacheHits++;
            if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.hit();
        } else {
            final long _pt = com.callx.app.debug.BubblePerfStats.on ? System.nanoTime() : 0L;
            android.os.Trace.beginSection("Bubble.record");
            if (n == null) n = new android.graphics.RenderNode("tb");   // else: reuse node whose DL was discarded
            n.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = n.beginRecording();
            try {
                drawBubbleContent(rc);
            } finally {
                n.endRecording();
                android.os.Trace.endSection();
            }
            if (!n.hasDisplayList()) return false;
            putSharedNode(key, n);
            sRenderCacheMisses++;
            if (_pt != 0L) com.callx.app.debug.BubblePerfStats.rec(System.nanoTime() - _pt);
            if (isAudio) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_REC_AUDIO, System.nanoTime() - _pt);   // v1278
        }
        sharedNode = n;
        sharedNodeW = w; sharedNodeH = h;
        fullBubbleDirty = false;
        fullBubblePictureW = w; fullBubblePictureH = h;
        return true;
    }
    // v867: the last recording produced NO display list (nothing drawn into the cached layer, e.g. overlay-only
    // rows). hasDisplayList() is then false forever, which made every draw look like a cache miss and re-record.
    private boolean fullBubbleEmptyRecord;

    /**
     * Draws a single-image/video bubble, using a cached Picture for
     * everything except the live spinner ring while (and only while) the
     * indeterminate download/upload spinner is actively animating. See the
     * field javadoc above for the full invalidation contract.
     */
    /** v883: true when the last outer record put the media into its own child node (see above). */
    private boolean mediaInnerInOuter;
    /** v1455: true only while recording the media-only child node. */
    boolean captionOutsideMediaNode;
    /** v893: true when the last outer record put the album grid into its own child node. */
    private boolean groupInnerInOuter;

    /** v893: cell-bitmap-only change on an album whose outer node is still valid: re-record just the grid node. */
    private boolean trySwapGroupBitmapFast() {
        if (!SUPPORTS_RENDER_NODE || !groupInnerInOuter || !isMediaGroup) return false;
        if (fullBubbleDirty || isLayoutRequested()) return false;
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || w != fullBubblePictureW || h != fullBubblePictureH) return false;
        if (w != cachedMediaPictureWidth || h != cachedMediaPictureHeight) return false;
        if (fullBubbleRenderNode == null || fullBubbleEmptyRecord || !fullBubbleRenderNode.hasDisplayList()) return false;
        if (cachedMediaRenderNode == null || !cachedMediaRenderNode.hasDisplayList()) return false;
        try {
            final int vPad = Math.round(V_PADDING_DP * density);
            cachedMediaRenderNode.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = cachedMediaRenderNode.beginRecording();
            try {
                mediaGroupRenderer.draw(rc, vPad, false);
            } finally {
                cachedMediaRenderNode.endRecording();
            }
            saveInnerFooterAnchor();
        } catch (RuntimeException e) {
            return false;
        }
        staticPictureDirty = false;
        super.invalidate();   // bypass the override: outer node stays valid
        return true;
    }

    // ── v894: generic "card" child RenderNode ──────────────────────────────────────────────────────────
    // Reel-share / contact / location / seen / poll / file / audio cards used to be recorded straight into the outer
    // bubble node, so every late avatar/thumb/map bitmap, poll vote, file state flip or play/pause flip re-recorded the
    // whole bubble. Now the card body gets its OWN child node (same idea as v883 media / v893 album grid): the outer
    // node just references it, and these events re-record the child alone via trySwapCardFast().
    private static final int CARD_NONE = 0, CARD_REEL = 1, CARD_CONTACT = 2, CARD_LOCATION = 3,
            CARD_SEEN = 4, CARD_POLL = 5, CARD_FILE = 6, CARD_AUDIO = 7;
    private android.graphics.RenderNode cardNode;
    private int cardNodeW = -1, cardNodeH = -1, cardInnerKind = CARD_NONE;
    private boolean cardInnerInOuter;

    /** Same precedence as the renderer dispatch in drawBubbleContent(). */
    private int currentCardKind() {
        if (isReelShare) return CARD_REEL;
        if (isContact) return CARD_CONTACT;
        if (isLocation) return CARD_LOCATION;
        if (isViewOnce) return CARD_NONE;
        if (isSeenBubble) return CARD_SEEN;
        if (isCallEntry) return CARD_NONE;
        if (isPoll) return CARD_POLL;
        if (isMediaGroup || isMedia) return CARD_NONE;
        if (isAudio) return CARD_AUDIO;
        if (isFileBubble) return CARD_FILE;
        return CARD_NONE;
    }

    private void recordCard(Canvas c, int kind) {
        switch (kind) {
            case CARD_REEL:     reelShareRenderer.draw(c); break;
            case CARD_CONTACT:  contactRenderer.draw(c); break;
            case CARD_LOCATION: locationRenderer.draw(c); break;
            case CARD_SEEN:     seenBubbleRenderer.draw(c); break;
            case CARD_POLL:     pollRenderer.draw(c); break;
            case CARD_FILE:     fileBubbleRenderer.draw(c); break;
            case CARD_AUDIO: {
                final int hPad = Math.round(H_PADDING_DP * density);
                final int vPad = Math.round(V_PADDING_DP * density);
                if (audioPlaying) {
                    // live row lives in drawDynamicOverlayLayer(); only the footer anchor is recorded here
                    // v1267: voice-note mic disc stays in the cached node -> no per-tick draw.
                    // v1488 FIX: SONG bubbles have no mic disc (their orange headphone tile is drawn live) - drawing it here
                    // left a gold mic circle behind the tile whenever the card node was re-recorded while a song played.
                    if (!audioMusic) audioRenderer.drawMicStatic(c);
                    drawFooter(c, footerBaseline(), footerRight(hPad));
                } else {
                    audioRenderer.draw(c, hPad, vPad);
                }
                break;
            }
            default: break;
        }
    }

    /** Contact / invite cards: recorded once per content, reused across chat reopen and recycled rows. */
    private static final android.util.LruCache<String, android.graphics.RenderNode> CONTACT_NODES =
            new android.util.LruCache<>(24);

    private String nodeKey, keyName, keyPhone, keyButton, keyGlyph;
    private int keyW, keyH, keyGen, keyBg, keyText;
    private float keyLeft, keyTop, keyDensity, keyNameSize, keyPhoneSize;
    private boolean keyInvite, keyExpiry;
    private Bitmap keyAvatar;

    /** Every input ContactRenderer bakes into the node. The other card colours derive from bg + text colour. */
    private String contactNodeKey(int w, int h) {
        final Bitmap a = contactAvatarBitmap;
        final int gen = a == null ? 0 : a.getGenerationId();
        // v1675: same inputs as the last record -> same String (no allocation, hashCode already cached).
        if (nodeKey != null && w == keyW && h == keyH && a == keyAvatar && gen == keyGen
                && contactCardRect.left == keyLeft && contactCardRect.top == keyTop && density == keyDensity
                && contactNamePaint.getTextSize() == keyNameSize && contactPhonePaint.getTextSize() == keyPhoneSize
                && contactCardBgPaint.getColor() == keyBg && contactNamePaint.getColor() == keyText
                && isInviteCard == keyInvite && hasExpiry == keyExpiry
                && contactName.equals(keyName) && contactPhone.equals(keyPhone)
                && contactButtonText.equals(keyButton) && invitePlaceholderGlyph.equals(keyGlyph)) {
            return nodeKey;
        }
        keyW = w; keyH = h; keyAvatar = a; keyGen = gen;
        keyLeft = contactCardRect.left; keyTop = contactCardRect.top; keyDensity = density;
        keyNameSize = contactNamePaint.getTextSize(); keyPhoneSize = contactPhonePaint.getTextSize();
        keyBg = contactCardBgPaint.getColor(); keyText = contactNamePaint.getColor();
        keyInvite = isInviteCard; keyExpiry = hasExpiry;
        keyName = contactName; keyPhone = contactPhone;
        keyButton = contactButtonText; keyGlyph = invitePlaceholderGlyph;
        return nodeKey = new StringBuilder(128)
                .append(w).append(',').append(h).append(',')
                .append(contactCardRect.left).append(',').append(contactCardRect.top).append(',')
                .append(density).append(',').append(contactNamePaint.getTextSize()).append(',')
                .append(contactPhonePaint.getTextSize()).append(',')
                .append(contactCardBgPaint.getColor()).append(',').append(contactNamePaint.getColor()).append(',')
                .append(isInviteCard ? 'I' : 'C').append(hasExpiry ? 'E' : '_')
                .append(a == null ? 0 : System.identityHashCode(a)).append(',')
                .append(gen)
                .append('\u0001').append(contactName)
                .append('\u0001').append(contactPhone)
                .append('\u0001').append(contactButtonText)
                .append('\u0001').append(invitePlaceholderGlyph)
                .toString();
    }

    private void drawSharedContactCard(Canvas canvas, int w, int h) {
        final String key = contactNodeKey(w, h);
        android.graphics.RenderNode n = CONTACT_NODES.get(key);
        if (n == null || !n.hasDisplayList()) {   // HWUI can discard display lists on trim
            if (n == null) n = new android.graphics.RenderNode("contact");
            n.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = n.beginRecording();
            try {
                contactRenderer.draw(rc);
            } finally {
                n.endRecording();
            }
            CONTACT_NODES.put(key, n);
        }
        canvas.drawRenderNode(n);
    }

    /** Records the card body into its own child node and replays it into {@code canvas}. */
    private void drawCardInChild(Canvas canvas, int kind) {
        final int w = getWidth(), h = getHeight();
        if (!sharedRecording && SUPPORTS_RENDER_NODE && canvas.isHardwareAccelerated() && w > 0 && h > 0) {
            if (kind == CARD_CONTACT) {
                // Shared node is never re-recorded by a view, so bitmap swaps go through a normal invalidate().
                cardInnerInOuter = false;
                drawSharedContactCard(canvas, w, h);
                return;
            }
            if (cardNode == null) cardNode = new android.graphics.RenderNode("card");
            cardNode.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = cardNode.beginRecording();
            try {
                recordCard(rc, kind);
            } finally {
                cardNode.endRecording();
            }
            cardInnerKind = kind; cardNodeW = w; cardNodeH = h;
            cardInnerInOuter = true;
            canvas.drawRenderNode(cardNode);
            return;
        }
        cardInnerInOuter = false;
        recordCard(canvas, kind);
    }


    // ── v989: poll card as TWO child nodes (static text / dynamic vote layer) ───────────────────────────
    // Before (v894): ONE card node -> a single vote re-recorded header + question + subtitle + every option's
    // StaticLayout text + rows + footer. Now a vote re-records only pollVoteNode (rects/circles/short strings);
    // pollStaticNode (all the glyph-run work) is replayed untouched. Even an unrelated outer re-record
    // (reaction added, reply press, ...) re-uses both nodes as long as the geometry snapshot still matches.
    private boolean pollGeomMatches(int w, int h) {
        return w == pollSnapW && h == pollSnapH
                && bubbleLeft == pollSnapLeft && bubbleTop == pollSnapTop
                && bubbleRect.width() == pollSnapBW && pollTotalCardH == pollSnapCardH;
    }

    private void pollSnapGeom(int w, int h) {
        pollSnapW = w; pollSnapH = h;
        pollSnapLeft = bubbleLeft; pollSnapTop = bubbleTop;
        pollSnapBW = bubbleRect.width(); pollSnapCardH = pollTotalCardH;
    }

    private void recordPollStatic(int w, int h) {
        pollStaticNode.setPosition(0, 0, w, h);
        android.graphics.RecordingCanvas rc = pollStaticNode.beginRecording();
        try {
            pollRenderer.drawStatic(rc);
        } finally {
            pollStaticNode.endRecording();
        }
        pollStaticDirty = false;
    }

    private void recordPollDyn(int w, int h) {
        pollVoteNode.setPosition(0, 0, w, h);
        android.graphics.RecordingCanvas rc = pollVoteNode.beginRecording();
        try {
            pollRenderer.drawDynamic(rc);
        } finally {
            pollVoteNode.endRecording();
        }
        pollDynDirty = false;
    }

    /** Outer-pass poll draw: re-record only what is dirty / geometry-stale, then replay vote layer UNDER text. */
    private void drawPollCard(Canvas canvas) {
        pollRenderer.armFooter();   // footerLiveValid is reset every outer pass; the nodes below may be reused
        final int w = getWidth(), h = getHeight();
        if (!sharedRecording && SUPPORTS_RENDER_NODE && canvas.isHardwareAccelerated() && w > 0 && h > 0) {
            if (pollStaticNode == null) pollStaticNode = new android.graphics.RenderNode("pollS");
            if (pollVoteNode == null) pollVoteNode = new android.graphics.RenderNode("pollV");
            final boolean geomStale = !pollGeomMatches(w, h);
            if (geomStale || pollStaticDirty || !pollStaticNode.hasDisplayList()) recordPollStatic(w, h);
            if (geomStale || pollDynDirty || !pollVoteNode.hasDisplayList()) recordPollDyn(w, h);
            pollSnapGeom(w, h);
            pollNodesInOuter = true;
            cardInnerInOuter = false;
            canvas.drawRenderNode(pollVoteNode);     // bg / fill / stroke / icon / pct / footer text
            canvas.drawRenderNode(pollStaticNode);   // header / question / subtitle / option text (on top of fill)
            return;
        }
        // Inline fallback (software canvas, shared recording, no RenderNode): nodes (if any) are now stale.
        pollNodesInOuter = false;
        cardInnerInOuter = false;
        pollStaticDirty = true; pollDynDirty = true;
        pollRenderer.drawDynamic(canvas);
        pollRenderer.drawStatic(canvas);
    }

    /** Vote / voter-strip / footer change on a poll whose outer node is still valid: re-record the small node only. */
    private boolean trySwapPollFast() {
        if (!SUPPORTS_RENDER_NODE || !pollNodesInOuter || !isPoll) return false;
        if (fullBubbleDirty || isLayoutRequested()) return false;
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || w != fullBubblePictureW || h != fullBubblePictureH) return false;
        if (!pollGeomMatches(w, h)) return false;
        if (fullBubbleRenderNode == null || fullBubbleEmptyRecord || !fullBubbleRenderNode.hasDisplayList()) return false;
        if (pollStaticNode == null || pollVoteNode == null
                || !pollStaticNode.hasDisplayList() || !pollVoteNode.hasDisplayList()) return false;
        try {
            if (pollStaticDirty) recordPollStatic(w, h);   // e.g. closed flipped without a size change
            if (pollDynDirty) recordPollDyn(w, h);
            pollRenderer.armFooter();                      // keeps the "edited" tap rect in sync, as v894 did
        } catch (RuntimeException e) {
            pollStaticDirty = true; pollDynDirty = true;
            return false;
        }
        staticPictureDirty = false;
        super.invalidate();   // bypass the override: outer node stays valid
        return true;
    }

    /**
     * v894: card-only change (bitmap arrival, vote, file/play state) on a bubble whose outer node is still valid:
     * re-record just the card child node and redraw, WITHOUT dirtying the whole bubble.
     * @return true if handled (caller must not invalidate()).
     */
    private boolean trySwapCardFast() {
        if (isPoll && currentCardKind() == CARD_POLL) return trySwapPollFast();   // v989: poll has its own 2-node path
        if (!SUPPORTS_RENDER_NODE || !cardInnerInOuter) return false;
        final int kind = currentCardKind();
        if (kind == CARD_NONE || kind != cardInnerKind) return false;
        if (fullBubbleDirty || isLayoutRequested()) return false;
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || w != fullBubblePictureW || h != fullBubblePictureH) return false;
        if (w != cardNodeW || h != cardNodeH) return false;
        if (fullBubbleRenderNode == null || fullBubbleEmptyRecord || !fullBubbleRenderNode.hasDisplayList()) return false;
        if (cardNode == null || !cardNode.hasDisplayList()) return false;
        try {
            cardNode.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = cardNode.beginRecording();
            try {
                recordCard(rc, kind);
            } finally {
                cardNode.endRecording();
            }
        } catch (RuntimeException e) {
            return false;
        }
        staticPictureDirty = false;
        super.invalidate();   // bypass the override: outer node stays valid
        return true;
    }

    /**
     * v883: bitmap-only change on a bubble whose outer node is still valid: re-record just the media
     * child node and redraw, WITHOUT dirtying the whole bubble. Any other pending change has already
     * set fullBubbleDirty (invalidate() override) or requested layout, which disables this path.
     * @return true if handled (caller must not invalidate()).
     */
    private boolean trySwapMediaBitmapFast() {
        if (!SUPPORTS_RENDER_NODE || !mediaInnerInOuter || !isMedia || isMediaGroup || mediaGated) return false;
        if (fullBubbleDirty || isLayoutRequested()) return false;
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || w != fullBubblePictureW || h != fullBubblePictureH) return false;
        if (w != cachedMediaPictureWidth || h != cachedMediaPictureHeight) return false;
        if (fullBubbleRenderNode == null || fullBubbleEmptyRecord || !fullBubbleRenderNode.hasDisplayList()) return false;
        if (cachedMediaRenderNode == null || !cachedMediaRenderNode.hasDisplayList()) return false;
        try {
            final int hPad = Math.round(H_PADDING_DP * density);
            final int vPad = Math.round(V_PADDING_DP * density);
            cachedMediaRenderNode.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = cachedMediaRenderNode.beginRecording();
            captionOutsideMediaNode = true;
            try {
                mediaRenderer.draw(rc, hPad, vPad);
            } finally {
                captionOutsideMediaNode = false;
                cachedMediaRenderNode.endRecording();
            }
        } catch (RuntimeException e) {
            return false; // fall back to the normal full invalidate
        }
        staticPictureDirty = false;
        if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.mediaFastSwap();
        super.invalidate(); // bypass the override: outer node stays valid
        return true;
    }

    private void drawMediaWithOptionalCache(Canvas canvas, int hPad, int vPad) {
        if (sharedRecording) {   // v983: shared GIF/sticker node -> inline, no per-view child node
            mediaInnerInOuter = false;
            mediaRenderer.draw(canvas, hPad, vPad);
            staticPictureDirty = false;
            return;
        }
        // v853: gate pill (bg + ring + %) is live in the overlay layer, so the outer cache stays valid
        // for the whole download and no inner cache is needed.
        boolean indeterminateSpinnerActive = false;
        // v883: media gets its OWN child RenderNode inside the bubble's node (no download gate -> no spinner).
        // Re-recorded every time the outer node is re-recorded (so correctness never depends on
        // staticPictureDirty), and re-recorded ALONE by trySwapMediaBitmapFast() when only the bitmap changed.
        if (SUPPORTS_RENDER_NODE && !mediaGated && canvas.isHardwareAccelerated()
                && getWidth() > 0 && getHeight() > 0) {
            final int mw = getWidth(), mh = getHeight();
            if (cachedMediaRenderNode == null) {
                cachedMediaRenderNode = new android.graphics.RenderNode("media");
            }
            cachedMediaRenderNode.setPosition(0, 0, mw, mh);
            android.graphics.RecordingCanvas mrc = cachedMediaRenderNode.beginRecording();
            captionOutsideMediaNode = true;
            try {
                mediaRenderer.draw(mrc, hPad, vPad);
            } finally {
                captionOutsideMediaNode = false;
                cachedMediaRenderNode.endRecording();
            }
            cachedMediaPictureWidth = mw;
            cachedMediaPictureHeight = mh;
            mediaInnerInOuter = true;
            staticPictureDirty = false;
            canvas.drawRenderNode(cachedMediaRenderNode);
            mediaRenderer.drawCaption(canvas, hPad, vPad);
            saveInnerFooterAnchor();
            return;
        }
        mediaInnerInOuter = false;
        if (!indeterminateSpinnerActive) {
            mediaRenderer.draw(canvas, hPad, vPad);
            // Next indeterminate-spinner episode (this bind or a future
            // one, same or different message after recycling) must always
            // start from a fresh capture, never reuse whatever was cached
            // before this non-cached draw happened.
            staticPictureDirty = true;
            return;
        }
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) {
            // Not laid out yet — fall back to a direct draw rather than
            // recording a zero-size Picture.
            mediaRenderer.draw(canvas, hPad, vPad, true);
            mediaRenderer.drawIndeterminateSpinnerOnly(canvas);
            return;
        }
        // Extra safety net beyond the explicit dirty-flag call sites: if
        // this view's own size changed since the Picture was recorded
        // (e.g. an unrelated relayout mid-download), that's also grounds
        // to rebuild — a Picture recorded at the old size would either
        // clip or leave a stale border at the new size.
        boolean sizeChanged = w != cachedMediaPictureWidth || h != cachedMediaPictureHeight;

        if (SUPPORTS_RENDER_NODE && canvas.isHardwareAccelerated()) {
            if (cachedMediaRenderNode == null) {
                cachedMediaRenderNode = new android.graphics.RenderNode("media");
            }
            boolean hit = !staticPictureDirty && !sizeChanged && cachedMediaRenderNode.hasDisplayList();
            if (!hit) {
                cachedMediaRenderNode.setPosition(0, 0, w, h);
                android.graphics.RecordingCanvas rc = cachedMediaRenderNode.beginRecording();
                mediaRenderer.draw(rc, hPad, vPad, true /* spinnerHandledSeparately */);
                cachedMediaRenderNode.endRecording();
                saveInnerFooterAnchor();
                staticPictureDirty = false;
                cachedMediaPictureWidth = w;
                cachedMediaPictureHeight = h;
            }
            restoreInnerFooterAnchor();
            canvas.drawRenderNode(cachedMediaRenderNode);
            mediaRenderer.drawIndeterminateSpinnerOnly(canvas);
            return;
        }

        if (staticPictureDirty || cachedMediaPicture == null || sizeChanged) {
            if (cachedMediaPicture == null) cachedMediaPicture = new android.graphics.Picture();
            Canvas pictureCanvas = cachedMediaPicture.beginRecording(w, h);
            mediaRenderer.draw(pictureCanvas, hPad, vPad, true /* spinnerHandledSeparately */);
            cachedMediaPicture.endRecording();
            saveInnerFooterAnchor();
            staticPictureDirty = false;
            cachedMediaPictureWidth = w;
            cachedMediaPictureHeight = h;
        }
        restoreInnerFooterAnchor();
        canvas.drawPicture(cachedMediaPicture);
        mediaRenderer.drawIndeterminateSpinnerOnly(canvas);
    }

    /**
     * Media-group (album grid) counterpart to drawMediaWithOptionalCache():
     * while at least one cell is in the live indeterminate-spinner state
     * (mediaGroupRenderer.hasActiveIndeterminateSpinner()), the static grid
     * content (thumbnails, borders, captions, dim overlays, badge circles —
     * everything except the moving arcs) is recorded once into the same
     * cachedMediaPicture/cachedMediaRenderNode used by the single-media
     * case, and only the live arcs are redrawn every frame on top via
     * mediaGroupRenderer.drawIndeterminateSpinnersOnly(). Reuses those
     * fields rather than adding parallel ones because exactly one of
     * isMedia/isMediaGroup/isFileBubble is ever true for a given bound
     * view, so there's no risk of the two caches colliding.
     */
    private void drawMediaGroupWithOptionalCache(Canvas canvas, float vPad) {
        boolean indeterminateActive = false; // v854: cell badges/rings are live in the overlay layer
        if (!indeterminateActive) {
            // v893: the album grid gets its OWN child RenderNode (same idea as v883 for single media), so one cell's
            // bitmap arriving re-records only the grid, not the whole bubble (bg, caption text, reply, ...).
            if (SUPPORTS_RENDER_NODE && canvas.isHardwareAccelerated() && getWidth() > 0 && getHeight() > 0) {
                final int gw = getWidth(), gh = getHeight();
                if (cachedMediaRenderNode == null) {
                    cachedMediaRenderNode = new android.graphics.RenderNode("media");
                }
                cachedMediaRenderNode.setPosition(0, 0, gw, gh);
                android.graphics.RecordingCanvas grc = cachedMediaRenderNode.beginRecording();
                try {
                    mediaGroupRenderer.draw(grc, vPad, false);
                } finally {
                    cachedMediaRenderNode.endRecording();
                }
                saveInnerFooterAnchor();
                cachedMediaPictureWidth = gw;
                cachedMediaPictureHeight = gh;
                groupInnerInOuter = true;
                staticPictureDirty = false;
                canvas.drawRenderNode(cachedMediaRenderNode);
                return;
            }
            groupInnerInOuter = false;
            mediaGroupRenderer.draw(canvas, vPad, false);
            staticPictureDirty = true;
            return;
        }
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) {
            mediaGroupRenderer.draw(canvas, vPad, true);
            mediaGroupRenderer.drawIndeterminateSpinnersOnly(canvas);
            return;
        }
        boolean sizeChanged = w != cachedMediaPictureWidth || h != cachedMediaPictureHeight;

        if (SUPPORTS_RENDER_NODE && canvas.isHardwareAccelerated()) {
            if (cachedMediaRenderNode == null) {
                cachedMediaRenderNode = new android.graphics.RenderNode("media");
            }
            boolean hit = !staticPictureDirty && !sizeChanged && cachedMediaRenderNode.hasDisplayList();
            if (!hit) {
                cachedMediaRenderNode.setPosition(0, 0, w, h);
                android.graphics.RecordingCanvas rc = cachedMediaRenderNode.beginRecording();
                mediaGroupRenderer.draw(rc, vPad, true /* spinnerHandledSeparately */);
                cachedMediaRenderNode.endRecording();
                saveInnerFooterAnchor();
                staticPictureDirty = false;
                cachedMediaPictureWidth = w;
                cachedMediaPictureHeight = h;
            }
            restoreInnerFooterAnchor();
            canvas.drawRenderNode(cachedMediaRenderNode);
            mediaGroupRenderer.drawIndeterminateSpinnersOnly(canvas);
            return;
        }

        if (staticPictureDirty || cachedMediaPicture == null || sizeChanged) {
            if (cachedMediaPicture == null) cachedMediaPicture = new android.graphics.Picture();
            Canvas pictureCanvas = cachedMediaPicture.beginRecording(w, h);
            mediaGroupRenderer.draw(pictureCanvas, vPad, true /* spinnerHandledSeparately */);
            cachedMediaPicture.endRecording();
            saveInnerFooterAnchor();
            staticPictureDirty = false;
            cachedMediaPictureWidth = w;
            cachedMediaPictureHeight = h;
        }
        restoreInnerFooterAnchor();
        canvas.drawPicture(cachedMediaPicture);
        mediaGroupRenderer.drawIndeterminateSpinnersOnly(canvas);
    }

    /** File card is one child node; the progress ring is live in the overlay layer (drawRingLive). */
    private void drawFileBubbleWithOptionalCache(Canvas canvas) {
        drawCardInChild(canvas, CARD_FILE);   // v894
        staticPictureDirty = true;
    }

    // v38 PERF: RenderNode display lists live on the GPU side, not the
    // Java heap — the JVM heap dump/GC never sees or reclaims that
    // memory. A view sitting unused in RecyclerView's RecycledViewPool
    // (or simply scrolled far off-screen for a while) still holds its
    // recorded display list until it's rebound, which is fine while
    // scrolling but wasteful GPU memory to hold onto indefinitely for
    // every pooled holder at once (this pool can be pre-warmed dozens of
    // instances deep — see MessagePagingAdapter#warmUpRecycledViewPool).
    // discardDisplayList() frees that GPU-side memory immediately while
    // keeping the lightweight RenderNode object itself, so the very next
    // bind just re-records into it — no extra allocation, just a fresh
    // recording. staticPictureDirty/fullBubbleDirty are also forced true
    // so a stale cache is never replayed if the view somehow draws again
    // before its next real bind.
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        fwdDarkCached = ChatThemeManager.isDarkMode(getContext());
    }

    @Override
    protected void onDetachedFromWindow() {
        setPressed(false);
        cancelForwardAnim();
        cancelReplyThumbFade();
        if (bigReactionPopAnim != null && bigReactionPopAnim.isRunning()) bigReactionPopAnim.cancel();
        replyPressed = false;
        linkPressed = false;
        super.onDetachedFromWindow();
        SpinnerClock.unregister(this);
        indeterminateDrawnSinceTick = false;
        // v826: do NOT discard the display lists / mark dirty here any more.
        // Views parked in RecyclerView's item-view cache are detached but keep
        // their binding; on scroll-back they re-attach without a rebind, so the
        // recorded RenderNode is still valid and is replayed as-is. GPU memory
        // is released in releaseRenderCaches(), called from onViewRecycled().
    }

    /** v826: free GPU-side display lists. Call when the holder is recycled to the pool. */
    public void releaseRenderCaches() {
        if (cachedMediaRenderNode != null) cachedMediaRenderNode.discardDisplayList();
        if (cardNode != null) cardNode.discardDisplayList();   // v894
        if (pollStaticNode != null) pollStaticNode.discardDisplayList();   // v989
        if (pollVoteNode != null) pollVoteNode.discardDisplayList();
        pollStaticDirty = true; pollDynDirty = true; pollNodesInOuter = false;
        if (fullBubbleRenderNode != null) fullBubbleRenderNode.discardDisplayList();
        sharedNode = null; // v885: shared nodes live in SHARED_NODES, never discarded here
        if (stNode[0] != null) stNode[0].discardDisplayList();
        if (stNode[1] != null) stNode[1].discardDisplayList();
        otherPreDone = false;
        fullBubbleEmptyRecord = false;
        staticPictureDirty = true;
        markBubbleDirty();
    }

    public MessageBubbleCanvasView(Context ctx) {
        this(ctx, null);
    }

    public MessageBubbleCanvasView(Context ctx, @Nullable android.util.AttributeSet attrs) {
        super(ctx, attrs);
        density = ctx.getResources().getDisplayMetrics().density;
        // v930: views are pooled, so this read is once per view — keeps the epoch right for any host Activity.
        com.callx.app.utils.BubbleColorStore.syncUiMode(ctx.getResources().getConfiguration().uiMode);
        initSharedBudget(ctx);   // v895
        // v827: per-bubble framework work that a canvas-drawn view never needs.
        setSaveEnabled(false);                       // no state save/restore dispatch per bubble
        if (android.os.Build.VERSION.SDK_INT >= 29) setForceDarkAllowed(false); // app themes itself
        if (android.os.Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false);
        // PERF ADV: set once here instead of every drawTick() call — see
        // the tickPaint field comment above.
        tickPaint.setStyle(Paint.Style.STROKE);
        tickPaint.setStrokeWidth(density * 1.2f);
        tickPaint.setStrokeCap(Paint.Cap.ROUND);
        textPaint.setTextSize(spToPx(TEXT_SIZE_SP));
        textPaint.setTypeface(BODY_FACE);
        footerPaint.setTextSize(spToPx(FOOTER_TEXT_SP));
        footerPaint.getFontMetrics(footerFmScratch);   // PERF: size is fixed -> metrics computed once, not per draw/anchor
        footerBottomGapPx = FOOTER_BOTTOM_GAP_DP * density;
        // v1410: reply paint text sizes are set in ensureReplyPaints() (lazy).
        mediaPillBgPaint.setColor(MEDIA_PILL_BG);
        mediaPillTextPaint.setColor(MEDIA_PILL_TEXT);
        mediaPillTextPaint.setTextSize(spToPx(FOOTER_TEXT_SP));
        mediaPillTextPaint.setFakeBoldText(true);
        // PREMIUM REDESIGN (v32): hairline glass borders, see field javadocs above.
        // v35: colors themselves are no longer set here — the constructor
        // only runs once per view's lifetime, but a recycled view can
        // live across a light/dark theme switch, so mediaPlaceholderPaint/
        // mediaBorderPaint's actual color is now resolved fresh in
        // bindMedia() (cheap: one isDarkMode() check per bind, same cost
        // already paid for textPaint's color there).
        mediaBorderPaint.setStyle(Paint.Style.STROKE);
        mediaBorderPaint.setStrokeWidth(MEDIA_BORDER_WIDTH_DP * density);
        mediaPillBorderPaint.setStyle(Paint.Style.STROKE);
        mediaPillBorderPaint.setStrokeWidth(MEDIA_PILL_BORDER_DP * density);
        mediaPillBorderPaint.setColor(MEDIA_PILL_BORDER_COLOR);

        // Quick-forward icon button — faint circular tap-target background
        // (mirrors selectableItemBackgroundBorderless's ripple footprint,
        // just statically drawn since Canvas has no ripple drawable) +
        // stroked double-chevron glyph, same visual family as the legacy
        // ic_forward_msg drawable.
        // COLOR: emerald accent (secondary brand color) — kept distinct from
        // the gold signature (ticks/waveform/poll-leader) so gold reads as
        // one deliberate premium "tell" rather than every accent in the app.
        // (Colors/stroke now only live in getForwardButtonBitmap()'s local
        // Paints — see FORWARD_BTN_BITMAP_CACHE doc below.)


        reactionsTextPaint.setTextSize(spToPx(REACTIONS_TEXT_SP));
        reactionsTextFM = null; // PERF ADV: invalidate cached FM after size change

        pinnedLabelPaint.setTextSize(spToPx(PINNED_LABEL_TEXT_SP));
        pinnedLabelPaint.setColor(PINNED_LABEL_COLOR);

        groupSenderPaint.setTextSize(spToPx(GROUP_SENDER_TEXT_SP));
        // v1130: real bold face (glyphs come straight from the cache) instead of setFakeBoldText's
        // stroke-and-fill pass on every glyph. GroupSenderTextMetrics' warm paint mirrors this.
        groupSenderPaint.setTypeface(Typeface.DEFAULT_BOLD);

        reactionAvatars  = new MiniAvatarStrip(density);
        pollVoterAvatars = new MiniAvatarStrip(density);

        seenByAvatars = new MiniAvatarStrip(density, spToPx(SEEN_BY_CHIP_TEXT_SP), GROUP_AVATAR_PLACEHOLDER_COLOR);

        // COLOR: forwarded label gets a soft brand-teal tint instead of
        // plain grey, so "↪ Forwarded from X" reads as a distinct, on-brand
        // signal rather than blending into disabled/muted-looking grey text.
        forwardedPaint.setTextSize(spToPx(FORWARDED_LABEL_TEXT_SP));
        forwardedPaint.setColor(FORWARDED_LABEL_COLOR);
        forwardedPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.ITALIC));

        expiryPaint.setTextSize(spToPx(EXPIRY_TEXT_SP));
        expiryPaint.setColor(EXPIRY_COLOR);

        groupCellBgPaint.setColor(Color.DKGRAY); // overwritten per-bind in bindMediaGroup() — see v39 note there
        groupCellBorderPaint.setStyle(Paint.Style.STROKE);
        groupCellBorderPaint.setStrokeWidth(MEDIA_BORDER_WIDTH_DP * density);
        groupMoreOverlayPaint.setColor(0xBB000000);
        groupMoreTextPaint.setColor(Color.WHITE);
        groupMoreTextPaint.setFakeBoldText(true);
        groupMoreTextPaint.setTextSize(22f * density);
        groupMoreTextPaint.setTextAlign(Paint.Align.CENTER);
        // PREMIUM REDESIGN (v32): frosted-glass play disc — translucent
        // white fill + hairline ring — instead of the old flat 60%-black
        // circle. (No shadowLayer here: Canvas only reliably renders
        // shadowLayer for drawText on a hardware-accelerated View, not for
        // drawCircle/drawPath, so a fill+ring combo is used instead of a
        // shadow that would silently no-op on most devices.)
        groupPlayCirclePaint.setColor(GROUP_PLAY_FILL_COLOR);
        groupPlayRingPaint.setStyle(Paint.Style.STROKE);
        groupPlayRingPaint.setStrokeWidth(GROUP_PLAY_RING_WIDTH_DP * density);
        groupPlayRingPaint.setColor(GROUP_PLAY_RING_COLOR);
        groupPlayTrianglePaint.setColor(Color.WHITE);
        groupDurationTextPaint.setColor(Color.WHITE);
        groupDurationTextPaint.setFakeBoldText(true);
        groupDurationTextPaint.setTextSize(GROUP_DURATION_TEXT_SP * density);
        groupDurationBgPaint.setColor(GROUP_DURATION_BG);
        groupDurationBorderPaint.setStyle(Paint.Style.STROKE);
        groupDurationBorderPaint.setStrokeWidth(GROUP_DURATION_BORDER_DP * density);
        groupDurationBorderPaint.setColor(GROUP_DURATION_BORDER);
        groupCaptionTextPaint.setColor(Color.WHITE);
        groupCaptionTextPaint.setTextSize(GROUP_CAPTION_TEXT_SP * density);
        groupItemCaptionPaint.setColor(Color.WHITE);
        groupItemCaptionPaint.setTextSize(GROUP_ITEM_CAPTION_TEXT_SP * density);
        groupFileCellBgPaint.setColor(0xFF2C2C2C); // matches MediaGroupLayoutHelper's isAudio||isFile cell background
        groupFileGlyphPaint.setColor(Color.WHITE);
        groupFileGlyphPaint.setStyle(Paint.Style.FILL);
        groupFileLabelPaint.setColor(Color.WHITE);
        groupFileLabelPaint.setTextSize(9f * density); // sp≈dp here, matches legacy tvLabel.setTextSize(9f)
        groupFileLabelPaint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < groupRects.length; i++) groupRects[i] = new RectF();

        groupGateScrimPaint.setColor(GROUP_GATE_SCRIM_COLOR);
        groupGatePillBgPaint.setColor(GROUP_GATE_PILL_BG);
        groupGatePillTextPaint.setColor(Color.WHITE);
        groupGatePillTextPaint.setFakeBoldText(true);
        groupGatePillTextPaint.setTextSize(GROUP_GATE_PILL_TEXT_SP * density);
        groupGatePillIconPaint.setColor(Color.WHITE);
        groupGatePillIconPaint.setStyle(Paint.Style.STROKE);
        groupGatePillIconPaint.setStrokeWidth(1.6f * density);
        groupGatePillIconPaint.setStrokeCap(Paint.Cap.ROUND);
        groupGatePillIconPaint.setStrokeJoin(Paint.Join.ROUND);
        groupCellGateDimPaint.setColor(GROUP_CELL_GATE_DIM_COLOR);
        groupCellGateBadgeBgPaint.setColor(GROUP_CELL_GATE_BADGE_BG);
        groupCellGateIconPaint.setColor(Color.WHITE);
        groupCellGateIconPaint.setStyle(Paint.Style.STROKE);
        groupCellGateIconPaint.setStrokeWidth(1.4f * density);
        groupCellGateIconPaint.setStrokeCap(Paint.Cap.ROUND);
        groupCellGateIconPaint.setStrokeJoin(Paint.Join.ROUND);

        mediaGateScrimPaint.setColor(MEDIA_GATE_SCRIM_COLOR);
        mediaGatePillBgPaint.setColor(GROUP_GATE_PILL_BG);
        mediaGatePillTextPaint.setColor(Color.WHITE);
        mediaGatePillTextPaint.setFakeBoldText(true);
        mediaGatePillTextPaint.setTextSize(GROUP_GATE_PILL_TEXT_SP * density);
        mediaGatePillIconPaint.setColor(Color.WHITE);
        mediaGatePillIconPaint.setStyle(Paint.Style.STROKE);
        mediaGatePillIconPaint.setStrokeWidth(1.8f * density);
        mediaGatePillIconPaint.setStrokeCap(Paint.Cap.ROUND);
        mediaGatePillIconPaint.setStrokeJoin(Paint.Join.ROUND);

        reelCardBgPaint.setColor(REEL_CARD_BG_COLOR);
        reelAvatarPlaceholderPaint.setColor(REEL_AVATAR_PLACEHOLDER_COLOR);
        reelUsernamePaint.setColor(Color.WHITE);
        reelUsernamePaint.setFakeBoldText(true);
        reelUsernamePaint.setTextSize(REEL_USERNAME_TEXT_SP * density);
        reelPlayIconPaint.setColor(REEL_PLAY_ICON_COLOR);
        reelPlayIconPaint.setTextSize(REEL_PLAY_ICON_SP * density);
        reelPlayIconPaint.setTextAlign(Paint.Align.CENTER);
        reelCaptionPaint.setColor(REEL_CAPTION_COLOR);
        reelCaptionPaint.setTextSize(REEL_CAPTION_TEXT_SP * density);
        reelLabelPaint.setColor(REEL_LABEL_COLOR);
        reelLabelPaint.setFakeBoldText(true);
        reelLabelPaint.setTextSize(REEL_LABEL_TEXT_SP * density);
        // Gradients mirror gradient_reel_top/gradient_reel_bottom exactly
        // (dark → transparent at top, transparent → dark at bottom) so the
        // header/caption overlays stay readable over any thumbnail.
        reelTopGradient = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x99000000, 0x00000000});
        reelBottomGradient = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0x99000000});
        // v985: gradients carry the card's corner radii themselves so the renderer
        // needs no canvas.clipPath() (per-frame GPU stencil cost) to stay rounded.
        {
            final float reelCr = REEL_CORNER_RADIUS_DP * density;
            reelTopGradient.setCornerRadii(new float[]{reelCr, reelCr, reelCr, reelCr, 0f, 0f, 0f, 0f});
            reelBottomGradient.setCornerRadii(new float[]{0f, 0f, 0f, 0f, reelCr, reelCr, reelCr, reelCr});
        }

        contactCardBgPaint.setAntiAlias(true);
        contactCardBgPaint.setColor(CONTACT_BG_COLOR);
        contactDividerPaint.setColor(CONTACT_DIVIDER_COLOR);
        contactAvatarPlaceholderPaint.setColor(CONTACT_AVATAR_PLACEHOLDER_COLOR);
        inviteStrokePaint.setStyle(Paint.Style.STROKE);
        inviteStrokePaint.setStrokeWidth(density);
        inviteGlyphPaint.setTextAlign(Paint.Align.CENTER);
        inviteGlyphPaint.setTextSize(18f * density);
        contactNamePaint.setColor(CONTACT_NAME_COLOR);
        contactNamePaint.setFakeBoldText(true);
        contactNamePaint.setTextSize(CONTACT_NAME_TEXT_SP * density);
        contactPhonePaint.setColor(CONTACT_PHONE_COLOR);
        contactPhonePaint.setTextSize(CONTACT_PHONE_TEXT_SP * density);
        contactButtonTextPaint.setColor(CONTACT_BUTTON_TEXT_COLOR);
        contactButtonTextPaint.setFakeBoldText(true);
        contactButtonTextPaint.setTextSize(CONTACT_BUTTON_TEXT_SP * density);
        contactButtonTextPaint.setTextAlign(Paint.Align.LEFT);

        locationMapBgPaint.setAntiAlias(true);
        locationMapBgPaint.setColor(LOCATION_MAP_BG_COLOR);
        locationPinPaint.setColor(LOCATION_PIN_COLOR);
        locationDividerPaint.setColor(LOCATION_DIVIDER_COLOR);
        locationAddressBgPaint.setColor(LOCATION_ADDRESS_BG_COLOR);
        locationButtonBgPaint.setAntiAlias(true);
        locationButtonBgPaint.setColor(LOCATION_ADDRESS_BG_COLOR); // same #6A1B9A bg as the address strip, matches the legacy layout
        locationAddressTextPaint.setColor(LOCATION_ADDRESS_TEXT_COLOR);
        locationAddressTextPaint.setTextSize(LOCATION_ADDRESS_TEXT_SP * density);
        locationButtonTextPaint.setColor(LOCATION_BUTTON_TEXT_COLOR);
        locationButtonTextPaint.setFakeBoldText(true);
        locationButtonTextPaint.setTextSize(LOCATION_BUTTON_TEXT_SP * density);
        locationButtonTextPaint.setTextAlign(Paint.Align.CENTER);

        linkThumbPlaceholderPaint.setColor(LINK_PREVIEW_THUMB_PLACEHOLDER_COLOR);
        linkDomainPaint.setColor(LINK_PREVIEW_DOMAIN_COLOR);
        linkDomainPaint.setTextSize(LINK_PREVIEW_DOMAIN_SP * density);
        linkDescPaint.setTextSize(LINK_PREVIEW_DESC_SP * density);
        linkBadgeTextPaint.setTextSize(9f * density);
        linkBadgeTextPaint.setFakeBoldText(true);
        linkBadgeTextPaint.setTextAlign(Paint.Align.CENTER);
        linkPlayFillPaint.setColor(0x82000000);
        linkPlayRingPaint.setStyle(Paint.Style.STROKE);
        linkPlayRingPaint.setStrokeWidth(density);
        linkPlayRingPaint.setColor(0x64FFFFFF);
        linkTitlePaint.setColor(LINK_PREVIEW_TITLE_COLOR);
        linkTitlePaint.setTextSize(LINK_PREVIEW_TITLE_SP * density);
        linkTitlePaint.setFakeBoldText(true);

        audioBtnBgPaint.setColor(AUDIO_BTN_BG_COLOR);
        audioBtnIconPaint.setColor(AUDIO_BTN_ICON_COLOR);
        audioBtnIconPaint.setStyle(Paint.Style.FILL);
        audioDurPaint.setTextSize(AUDIO_DUR_TEXT_SP * density);
        audioDurPaint.setTextAlign(Paint.Align.RIGHT);

        // ── Poll card paints ──
        pollOptionBgPaint.setStyle(Paint.Style.FILL);
        pollFillPaint.setStyle(Paint.Style.FILL);
        pollStrokePaint.setStyle(Paint.Style.STROKE);
        pollStrokePaint.setStrokeWidth(POLL_STROKE_WIDTH_DP * density);
        pollHeaderLabelPaint.setColor(POLL_HEADER_ICON_COLOR);
        pollHeaderLabelPaint.setTextSize(POLL_HEADER_TEXT_SP * density);
        pollChipPaint.setColor(POLL_CHIP_TEXT_COLOR);
        pollChipPaint.setTextSize(POLL_CHIP_TEXT_SP * density);
        pollChipPaint.setFakeBoldText(true);
        pollQuestionPaint.setColor(POLL_QUESTION_COLOR);
        pollQuestionPaint.setTextSize(spToPx(POLL_QUESTION_TEXT_SP));
        pollQuestionPaint.setFakeBoldText(true);
        pollSubtitlePaint.setColor(POLL_SUBTITLE_COLOR);
        pollSubtitlePaint.setTextSize(POLL_SUBTITLE_TEXT_SP * density);
        pollOptionTextPaint.setColor(POLL_OPTION_TEXT_COLOR);
        pollOptionTextPaint.setTextSize(spToPx(POLL_OPTION_TEXT_SP));
        pollOptionPctPaint.setColor(POLL_OPTION_PCT_COLOR);
        pollOptionPctPaint.setTextSize(POLL_OPTION_PCT_SP * density);
        pollOptionPctPaint.setFakeBoldText(true);
        pollFooterPaint.setColor(POLL_FOOTER_TEXT_COLOR);
        pollFooterPaint.setTextSize(POLL_FOOTER_TEXT_SP * density);
        // v987: poll paints are fixed after this point, so their FontMetrics + the "100%" width are
        // resolved ONCE here (were 5 getFontMetrics JNI calls per record + measureText per measure).
        pollHeaderLabelPaint.getFontMetrics(pollHeaderFmScratch);
        pollChipPaint.getFontMetrics(pollChipFmScratch);
        pollSubtitlePaint.getFontMetrics(pollSubtitleFmScratch);
        pollOptionPctPaint.getFontMetrics(pollOptionPctFmScratch);
        pollFooterPaint.getFontMetrics(pollFooterFmScratch);
        pollPctMaxTextW = pollOptionPctPaint.measureText("100%");

        // ── View-once bubble paints ──
        viewOnceIconPaint.setTextSize(VO_ICON_TEXT_SP * density);
        viewOnceLabelPaint.setColor(VO_LABEL_COLOR);
        viewOnceLabelPaint.setFakeBoldText(true);
        viewOnceLabelPaint.setTextSize(VO_LABEL_TEXT_SP * density);
        viewOnceSublabelPaint.setColor(VO_SUBLABEL_COLOR);
        viewOnceSublabelPaint.setTextSize(VO_SUBLABEL_TEXT_SP * density);
        viewOnceTimePaint.setColor(VO_TIME_COLOR);
        viewOnceTimePaint.setTextSize(VO_TIME_SP * density);
        viewOnceTimePaint.setTextAlign(Paint.Align.RIGHT);

        // ── Reel-seen / Status-seen paints ──
        seenAvatarPlaceholderPaint.setColor(SEEN_AVATAR_PLACEHOLDER_COLOR);
        seenThumbBgPaint.setColor(SEEN_THUMB_BG_COLOR);
        seenOverlayIconPaint.setColor(SEEN_OVERLAY_ICON_COLOR);
        seenOverlayIconPaint.setTextSize(SEEN_OVERLAY_ICON_SP * density);
        seenOverlayIconPaint.setTextAlign(Paint.Align.CENTER);
        seenIconPaint.setTextSize(SEEN_ICON_TEXT_SP * density);
        seenLabelPaint.setColor(SEEN_LABEL_COLOR);
        seenLabelPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.ITALIC));
        seenLabelPaint.setTextSize(SEEN_LABEL_TEXT_SP * density);
        seenNamePaint.setColor(SEEN_NAME_COLOR);
        seenNamePaint.setFakeBoldText(true);
        seenNamePaint.setTextSize(SEEN_NAME_TEXT_SP * density);
        seenTimePaint.setColor(SEEN_TIME_COLOR);
        seenTimePaint.setTextSize(SEEN_TIME_TEXT_SP * density);
        seenCardCreasePaint.setStyle(Paint.Style.STROKE);
        seenCardCreasePaint.setStrokeWidth(1f * density);
        seenCardCreasePaint.setColor(0x33000000);

        // ── Call-entry pill paints ──
        callEntryBgPaint.setColor(SEEN_STATUS_BG_COLOR);
        callEntryIconPaint.setTextSize(CALL_ENTRY_ICON_SP * density);
        callEntryLabelPaint.setTextSize(CALL_ENTRY_LABEL_SP * density);
        callEntryDotPaint.setColor(CALL_ENTRY_TIME_COLOR);
        callEntryDotPaint.setTextSize(CALL_ENTRY_DOT_SP * density);
        callEntryTimePaint.setColor(CALL_ENTRY_TIME_COLOR);
        callEntryTimePaint.setTextSize(CALL_ENTRY_TIME_SP * density);

        setWillNotDraw(false);

        gestureDetector = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            // CRITICAL: must return true here. SimpleOnGestureListener's
            // default onDown() returns false, which means this view's
            // onTouchEvent(ACTION_DOWN) returns false (view isn't clickable
            // either), so Android never treats this view as the target for
            // the rest of that touch gesture — the follow-up ACTION_MOVE /
            // ACTION_UP / ACTION_CANCEL never reach onTouchEvent here.
            // GestureDetector still schedules its internal long-press
            // timer on ACTION_DOWN regardless, but since it never gets the
            // MOVE/UP/CANCEL needed to cancel that timer, onLongPress()
            // fires ~500ms after ANY touch — including the start of a
            // scroll — which is exactly the "touch/scroll selects the
            // message" bug. Returning true here makes this view the real
            // touch target so a real scroll (parent intercept -> CANCEL)
            // or a quick tap (UP) properly cancels the pending long press.
            @Override public boolean onDown(MotionEvent e) {
                // v1362: finger landed on a reel card -> warm the reel record now (tap opens the mini player)
                if (isReelShare && clickListener != null && reelCardRect.contains(e.getX(), e.getY())) {
                    clickListener.onReelPeekPrefetch(false);
                }
                return true;
            }
            @Override public void onShowPress(MotionEvent e) {   // ~100ms held (not a scroll): also warm the first bytes
                if (isReelShare && clickListener != null && reelCardRect.contains(e.getX(), e.getY())) {
                    clickListener.onReelPeekPrefetch(true);
                }
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (clickListener != null) clickListener.onBubbleClick();
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                // v1362: long-press on a reel card is the normal message action again (the mini player now opens on
                // TAP). The finger-lift that ends this long press must not also count as a tap -> swallow that UP.
                if (isReelShare) reelPeekConsumedThisTouch = true;
                if (clickListener != null) clickListener.onBubbleLongClick();
            }
        });
        // Belt-and-suspenders: mark the view as (long-)clickable so its
        // default onTouchEvent/accessibility behavior lines up with the
        // fact that it now genuinely handles click + long-click gestures.
        setClickable(true);
        setLongClickable(true);
    }

    public void setOnBubbleClickListener(OnBubbleClickListener l) {
        this.clickListener = l;
    }

    public OnBubbleClickListener getOnBubbleClickListener() {
        return this.clickListener;
    }

    /** Marks whether the currently-bound message is edited — caller's
     *  footerTimeText should already contain the "  ✏️ edited" suffix;
     *  this just tells onTouchEvent whether the footer's hit-rect
     *  (computed in drawFooter()) should respond to taps. */
    // Exact suffix bindCanvasMessage()/bindMessage() bake into timeText for
    // an edited message (kept identical so a toggle here round-trips
    // cleanly with what a full bind would have produced). Single source
    // of truth for setEdited()'s in-place toggle below.
    private static final String EDITED_SUFFIX = "  \u270F\uFE0F edited";

    public void setEdited(boolean edited) {
        // BUGFIX: the PAYLOAD_EDITED-only fast path (bindEditedOnly() in
        // the adapter) calls this alone, with no following bind*() call —
        // this used to only flip isEdited (for the footer's tap target,
        // see class doc below) and never touch the actual "✏️ edited" text
        // or repaint, so an edit made after the initial bind silently
        // never showed until the next full rebind. A normal full
        // bindCanvasMessage() also calls this (right before its real
        // bind*() call, purely to prime the tap-target flag) — the suffix
        // toggle below is harmless there since footerTimeText gets fully
        // overwritten by that following bind*() call regardless.
        if (this.isEdited == edited) return; // no-op — nothing actually changed
        boolean hasSuffix = this.footerTimeText.endsWith(EDITED_SUFFIX);
        if (edited && !hasSuffix) {
            this.footerTimeText = this.footerTimeText + EDITED_SUFFIX;
        } else if (!edited && hasSuffix) {
            this.footerTimeText = this.footerTimeText.substring(
                    0, this.footerTimeText.length() - EDITED_SUFFIX.length());
        }
        this.isEdited = edited;
        // Footer text width is part of the size signature (see
        // computeSizeSignature()'s footerReserve), so this correctly
        // triggers a relayout only when the suffix genuinely changes the
        // reserved width — same rare/correctness-over-microopt treatment
        // as setPinned() above (an edit toggle is a one-off event, not a
        // live tick, so a dirty-rect shortcut isn't worth the complexity).
        // v894: footer text is drawn live (overlay); only a real size change needs a node re-record.
        if (requestLayoutIfSizeChanged()) {
            invalidate();
        } else {
            if (footerLiveValid) drawFooter(null, footerLiveBaseY, footerLiveRightX); // refresh the "edited" tap rect
            invalidateOverlay();
        }
    }

    /**
     * Cheap draw-only status update — call when only a message's
     * delivery/read status changed (no text/type/timestamp change). Skips a
     * full re-bind: just updates the tick color + local read/delivered
     * flags and repaints the footer band, same "cheap path" precedent as
     * setAudioPlaying()/setExpiryText() elsewhere in this class. The tick
     * icon occupies a fixed reserved width regardless of read/delivered
     * (see footerReserveWidth's unconditional TICK_SIZE_DP add for any
     * sent bubble), so this never needs a relayout — draw-only, same as
     * the audio waveform's progress updates.
     *
     * FIX: this is the actual cause of ticks not updating — the adapter's
     * PAYLOAD_STATUS fast path only ever touched the legacy tv_status
     * TextView, which canvas-eligible bubbles (the common case — plain
     * text, images, etc.) don't have, so a sent→delivered→read transition
     * silently never reached this view at all. The adapter now calls this
     * method directly on that same fast path.
     */
    public void setDeliveryStatus(boolean isRead, boolean isDelivered) {
        if (this.read == isRead && this.delivered == isDelivered) return; // no-op
        this.read = isRead;
        this.delivered = isDelivered;
        tickPaint.setColor(ChatThemeManager.getTickColor(isRead));
        // v871: view-once / seen / call-entry cards never draw a tick (footer is baked into the cached
        // node, not live) -> a status flip must not force a full re-record.
        if (isViewOnce || isSeenBubble || isCallEntry) return;
        invalidateExpiryRegion(false); // v853: live footer -> only the footer rect, cached node untouched
    }

    /**
     * v853: padded bounds of this bubble's footer when ALL of its footer pieces are drawn in the live
     * overlay layer (voice strip, captionless media strip, album/reel pill, anchor footer). Returns false
     * when anything is still baked into the cached node -> caller falls back to a full re-record.
     */
    private boolean computeLiveFooterRect(RectF r) {
        final float d = density;
        boolean any = false;
        r.setEmpty();
        boolean needAnchor = true;
        if (isMedia) {
            if (hasVoiceStrip()) {
                if (voiceStripRect.isEmpty()) return false;
                r.set(voiceStripRect.left, voiceStripRect.top - 2f * d, voiceStripRect.right, voiceStripRect.bottom + 2f * d);
                any = true;
                needAnchor = mediaHasCaption;
            } else if (hasFooterStrip()) {
                if (mediaFooterRect.isEmpty()) return false;
                r.set(mediaFooterRect.left - 16f * d, mediaFooterRect.top - 4f * d,
                        mediaFooterRect.right + 16f * d, mediaFooterRect.bottom + 4f * d);
                return true;
            }
        } else if (isMediaGroup && !groupHasCaption) {
            if (mediaFooterRect.isEmpty()) return false;
            r.set(mediaFooterRect.left - 16f * d, mediaFooterRect.top - 4f * d,
                    mediaFooterRect.right + 16f * d, mediaFooterRect.bottom + 4f * d);
            return true;
        } else if (isReelShare) {
            if (mediaPillRect.isEmpty()) return false;
            r.set(mediaPillRect.left - 4f * d, mediaPillRect.top - 4f * d, mediaPillRect.right + 4f * d, mediaPillRect.bottom + 4f * d);
            return true;
        } else if (isContact || isLocation) {
            // v858: floating corner expiry pill is drawn in the overlay layer; its rect is the
            // top-end corner of the card (generous width: the label can shrink between ticks).
            final RectF a = isContact ? contactCardRect : locationMapRect;
            if (a.isEmpty()) return false;
            r.set(Math.max(a.left, a.right - 168f * d), a.top, a.right, a.top + 48f * d);
            return true;
        }
        if (needAnchor) {
            if (!footerLiveValid) return false;
            final float tick = TICK_SIZE_DP * d;
            float right = footerLiveRightX + 4f * d;
            float left = footerLiveRightX - footerTimeTextWidth() - (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * d : 0f)
                    - expiryReserveWidth() - 64f * d; // slack: an expiry label that just shrank / vanished
            left = Math.max(left, Math.min(0f, bubbleRect.left));
            float top = Math.min(footerLiveBaseY + footerFmScratch.ascent, footerLiveBaseY - 0.9f * tick) - 4f * d;
            float bottom = Math.max(footerLiveBaseY + footerFmScratch.descent, footerLiveBaseY + 0.34f * tick) + 4f * d;
            if (any) {
                r.left = Math.min(r.left, left); r.top = Math.min(r.top, top);
                r.right = Math.max(r.right, right); r.bottom = Math.max(r.bottom, bottom);
            } else {
                r.set(left, top, right, bottom);
            }
        }
        return true;
    }

    /**
     * Bind this view to a message. Call from the adapter's onBindViewHolder
     * in place of the old setText()/Glide/etc. calls for the plain-text case.
     */
    // v829: which bind*() last configured this view. KIND_TEXT is set only at the end of bind(); every
    // other bind*() clears it, so an identical plain-text rebind can be recognised safely.
    private boolean lastBindWasPlainText = false;
    /** v834: night-mode bits this view's paints/bubble were last resolved for. A holder that missed a
     *  PAYLOAD_THEME (outside the notified range / item-view-cache) must NOT take the identical-rebind
     *  early return, or it would keep the previous theme's bubble fill even when the text color matches. */
    // v930: boundUiNight/currentUiNight() (a getConfiguration() read per bind) replaced by boundEpoch vs
    // BubbleColorStore.sEpoch — one static int compare; stamped in sharedBubbleDrawable().

    public void bind(String text, String timeText, boolean isSent, boolean isRead, boolean isDelivered) {
        isFileBubble = false;   // v1284
        // v829: identical rebind (tick/payload refresh, scroll back) on an already-recorded bubble:
        // don't reset flags, re-format, or invalidate() (which discards the cached RenderNode).
        if (lastBindWasPlainText && !fullBubbleDirty && !staticPictureDirty
                && sent == isSent
                && boundEpoch == (isSent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv) && read == isRead && delivered == isDelivered
                && (text != null ? text : "").equals(messageText)
                && (timeText != null ? timeText : "").equals(footerTimeText)
                && (isDeletedStyle
                    ? ((textPaint.getColor() ^ themeTextColor(getContext(), isSent)) & 0x00FFFFFF) == 0
                    : textPaint.getColor() == themeTextColor(getContext(), isSent))) {
            if (requestLayoutIfSizeChanged()) {
                textLayout = null;
                invalidate();
            }
            return;
        }
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.mediaBitmap = null;
        this.mediaBitmapIsPlaceholder = false;
        this.messageText = text != null ? text : "";
        this.messageTextSpanned = formatBody(this.messageText);
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent = isSent;
        this.read = isRead;
        this.delivered = isDelivered;

        Context ctx = getContext();
        textPaint.setColor(themeTextColor(ctx, sent));
        fileTextColor = textPaint.getColor();   // v1283
        applyFooterColor();
        tickPaint.setColor(ChatThemeManager.getTickColor(read));
        if (isDeletedStyle) textPaint.setAlpha(DELETED_TEXT_ALPHA);   // v971: setColor() above reset it to opaque

        // Bubble drawable — shared process-wide instance, see
        // sharedBubbleDrawable() (only 4 combos exist app-wide).
        bubbleDrawable = sharedBubbleDrawable(ctx, sent, false, density);
        resolveReplyColors(ctx);

        // Only drop the cached StaticLayout when a relayout is actually
        // about to run — it's onMeasure() that rebuilds it, so nulling it
        // unconditionally while requestLayoutIfSizeChanged() skips the
        // relayout would leave onDraw() drawing a stale null and the
        // bubble would render blank until something else forces a layout.
        if (requestLayoutIfSizeChanged()) {
            textLayout = null;
        }
        lastBindWasPlainText = true;
        invalidate();
    }

    /**
     * Bind this view to a single-image media message (matches iv_image in
     * item_message_sent/received.xml — fixed 180dp square, centerCrop,
     * 12dp rounded corners). Pass bitmap=null if the image hasn't finished
     * decoding yet; a placeholder box is drawn instead and setMediaBitmap()
     * can swap in the real bitmap later without a full rebind.
     *
     * @param caption  optional caption text below the image; null/empty for
     *                 a captionless image (timestamp/tick then overlay the
     *                 image itself as a translucent pill, WhatsApp-style)
     * @param aspectKey stable identifier for this image (the same URL/File
     *                  path the caller loads via Glide) used to look up a
     *                  previously-decoded aspect ratio in MEDIA_ASPECT_CACHE
     *                  so a rebind of an already-seen image (e.g. scrolling
     *                  back over it) sizes correctly on the very first
     *                  layout pass instead of flashing the square
     *                  placeholder first — pass null if no stable key is
     *                  available (falls back to the old placeholder→real
     *                  transition for this bind).
     * @param knownAspectRatio width/height of the media as known from the
     *                  Message's own mediaWidth/mediaHeight metadata
     *                  (captured once at send time — see
     *                  ChatMediaController), or 0f if unknown. This is the
     *                  highest-priority source: unlike a Bitmap or the
     *                  MEDIA_ASPECT_CACHE (both only known AFTER Glide
     *                  decodes something), it's available synchronously for
     *                  every message that carries it — including images
     *                  seen for the very first time during normal
     *                  scroll-down — so the bubble is sized correctly on
     *                  its first-ever layout pass with zero placeholder
     *                  flash. Messages sent before this metadata existed
     *                  pass 0f here and fall back to the bitmap/cache path.
     */
    public void bindMedia(@Nullable Bitmap bitmap, @Nullable String caption, String timeText,
                           boolean isSent, boolean isRead, boolean isDelivered,
                           @Nullable String aspectKey, float knownAspectRatio) {
        isFileBubble = false;   // v1284
        lastBindWasPlainText = false;
        this.isMedia = true;
        this.isVideoNote = bindingVideoNote;   // true only inside bindVideoNote(); every other media bind clears it
        this.isStickerBubble = bindingSticker; // true only inside bindSticker(); photo/video/gif binds clear it
        // PERF: a recycled view must never replay a Picture cached for
        // whatever message it showed before this bind — see the field
        // javadoc near cachedMediaPicture.
        this.staticPictureDirty = true;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.videoDuration = null;
        // A recycled holder must never carry a stale voice-caption badge
        // from whatever message it drew before this bind — the caller
        // re-arms it with setVoiceCaption() right after this call if the
        // new image actually has an attached voice note.
        this.prevVoiceUrl = this.voiceUrl;           // v425: see prevVoiceUrl doc
        this.prevVoiceDuration = this.voiceDuration;
        this.prevVoiceStripRect.set(this.voiceStripRect); // v851: restored on same-clip re-arm (no relayout)
        this.voiceUrl = null;
        this.voiceDuration = null;
        this.isVoicePlaying = false;
        this.voiceElapsedText = null;
        this.voiceProgress = 0f;
        this.voiceStripRect.setEmpty();
        this.voiceBadgeRect.setEmpty();
        this.voiceSpeedLabel = "1×";
        this.voiceSpeedRect.setEmpty();
        this.voiceDownloadRect.setEmpty();
        this.voiceDownloading = false;
        this.mediaBitmap = bitmap;
        this.mediaBitmapIsPlaceholder = false; // caller always passes null/a real bitmap here, never the placeholder
        this.mediaAspectKey = aspectKey;
        // A recycled view must never keep the previous message's aspect
        // ratio — reset every bind, then immediately try to restore it
        // from three sources, in priority order: (1) a Bitmap already
        // available at bind time, (2) the process-wide MEDIA_ASPECT_CACHE
        // if this exact image was decoded before (the common case while
        // scrolling — RecyclerView constantly recycles/rebinds views for
        // images Glide already has in memory cache, and without this the
        // bubble would flash the square placeholder on every single
        // rebind), or (3) 0f/"unknown" if this is truly the first time
        // this image is being shown, in which case setMediaBitmap() will
        // still do the one-time placeholder→real relayout once decoded.
        Float cachedRatio = aspectKey != null ? MEDIA_ASPECT_CACHE.get(aspectKey) : null;
        if (knownAspectRatio > 0f) {
            // Highest priority: dimensions carried on the Message itself
            // (see javadoc above) — known before any decode happens, so
            // this is correct on the very first measure/layout pass.
            this.mediaAspectRatio = knownAspectRatio;
            if (aspectKey != null) {
                MEDIA_ASPECT_CACHE.put(aspectKey, knownAspectRatio);
            }
        } else if (bitmap != null && bitmap.getHeight() > 0) {
            this.mediaAspectRatio = (float) bitmap.getWidth() / bitmap.getHeight();
        } else if (cachedRatio != null) {
            this.mediaAspectRatio = cachedRatio;
        } else {
            this.mediaAspectRatio = 0f;
        }
        this.hasLinkPreview = false; // link-preview card is text-mode-only; a stale flag from a recycled view must not leak in here
        // Cleared fresh on every bind — a recycled holder must not carry a
        // stale gate from whatever RECEIVED image the view last showed;
        // the caller re-arms it with setMediaDownloadGate() right after this
        // call if the new message actually needs a manual download.
        this.mediaGated = false;
        this.mediaDownloading = false;
        this.mediaDownloadProgress = -1;
        this.mediaGateRetry = false;
        this.mediaGateWaiting = false;
        resetUploadGateExtras();
        this.mediaUploadCancelable = false;
        this.messageText = caption != null ? caption : "";
        this.messageTextSpanned = formatBody(this.messageText);
        this.mediaHasCaption = !this.messageText.isEmpty();
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent = isSent;
        this.read = isRead;
        this.delivered = isDelivered;

        Context ctx = getContext();
        textPaint.setColor(themeTextColor(ctx, sent));
        applyFooterColor();
        tickPaint.setColor(ChatThemeManager.getTickColor(read));
        // v35: dark/light-aware placeholder + hairline border — see
        // MEDIA_PLACEHOLDER_COLOR_LIGHT/DARK and MEDIA_BORDER_COLOR_LIGHT/
        // DARK's docs. One cheap isDarkMode() check per bind, no per-frame
        // cost — same pattern as the text/tick colors just above.
        boolean darkMode = ChatThemeManager.isDarkMode(ctx);
        mediaPlaceholderPaint.setColor(darkMode ? MEDIA_PLACEHOLDER_COLOR_DARK : MEDIA_PLACEHOLDER_COLOR_LIGHT);
        mediaBorderPaint.setColor(darkMode ? MEDIA_BORDER_COLOR_DARK : MEDIA_BORDER_COLOR_LIGHT);

        // v33: bit 2 marks "media tail radius" so a recycled holder that
        // last drew a plain-text bubble (same sent/hasReply, bit 2 = 0)
        // doesn't wrongly reuse that bubbleDrawable's normal TAIL_RADIUS_DP
        // corner here — the two modes now have different corner geometry.
        // Sharper MEDIA_TAIL_RADIUS_DP corner for single image/video
        // bubbles — see that constant's doc. Shared process-wide instance,
        // see sharedBubbleDrawable().
        bubbleDrawable = sharedBubbleDrawable(ctx, sent, true, density);
        // v39 PERF: resolveReplyColors() was running unconditionally on
        // every single bindMedia() call — including the common case of a
        // plain image/video with no reply preview at all, where none of
        // those colors are ever drawn. For a RECEIVED bubble specifically
        // it also does two ContextCompat.getColor() resource resolutions
        // (brand_primary, bubble_received_text) — real resolver work,
        // not just a field write. Only worth paying when hasReply is
        // actually true.
        if (hasReply) {
            resolveReplyColors(ctx);
        }

        if (requestLayoutIfSizeChanged()) {
            textLayout = null; // recomputed in onMeasure (only used if mediaHasCaption)
        }
        invalidate();
    }

    /**
     * Feature: Voice Caption on Photo (Canvas). Attaches (or clears) the
     * play/pause + duration play-badge overlaid on an image bubble's
     * bottom-start corner — call right after bindMedia() for a message
     * that also carries a short attached voice note (m.voiceUrl), or with
     * a null/empty url to clear a recycled holder whose previous bind had
     * one but this one doesn't. Doesn't affect bubble size (the badge
     * floats over the existing mediaRect — no relayout needed), so this
     * only invalidates, it never requests a layout pass.
     *
     * @param voiceUrl        the attached voice note's playable URL/path,
     *                        or null/empty if this image has none.
     * @param durationText    pre-formatted "m:ss" duration label (the
     *                        caller formats it, same as the legacy
     *                        bindVoiceOnImage() did for tvVoiceDurationOnImage).
     */
    public void setVoiceCaption(@Nullable String voiceUrl, @Nullable String durationText) {
        boolean has = voiceUrl != null && !voiceUrl.isEmpty();
        // PERF ULTRA: skip the whole-bubble invalidate() when this bind
        // carries the exact same voice-caption state as the last one —
        // e.g. a payload-only rebind (tick/read-receipt update on the SAME
        // message) that never touches the voice caption at all, or a fast
        // scroll-past that rebinds the same recycled holder to a message it
        // already showed. Was invalidating unconditionally on every bind
        // regardless of whether anything about the caption actually changed.
        if (has) {
            if (voiceUrl.equals(this.voiceUrl) && java.util.Objects.equals(durationText, this.voiceDuration)) {
                return;
            }
            // v425 PERF: bindMedia() (which always runs right before this)
            // just nulled this.voiceUrl, so the check above never matched
            // and every single bind paid an extra invalidate(). Compare with
            // what bindMedia() parked instead: if it is the same clip, just
            // re-arm url/duration — bindMedia() already dirtied the view, so
            // no second invalidate() is needed.
            if (this.voiceUrl == null && voiceUrl.equals(prevVoiceUrl)
                    && java.util.Objects.equals(durationText, prevVoiceDuration)) {
                this.voiceUrl = voiceUrl;
                this.voiceDuration = durationText;
                prevVoiceUrl = null;
                prevVoiceDuration = null;
                // v849/v851: bindMedia() emptied voiceStripRect; the size signature has no voice
                // part, so it may skip its relayout (same photo size) and the strip would stay
                // empty. Restore the parked rect instead of forcing a whole measure pass.
                // If the signature DID change, bindMedia already requested a layout which
                // simply overwrites this rect.
                voiceStripRect.set(prevVoiceStripRect);
                if (voiceStripRect.isEmpty()) requestLayout(); // nothing to restore -> measure
                return;
            }
        } else if (this.voiceUrl == null) {
            prevVoiceUrl = null;
            prevVoiceDuration = null;
            return; // already cleared — nothing to do
        }
        prevVoiceUrl = null;
        prevVoiceDuration = null;
        final boolean hadVoice = this.voiceUrl != null;
        this.voiceUrl = has ? voiceUrl : null;
        this.voiceDuration = has ? durationText : null;
        if (hadVoice != has) requestLayout(); // v845: strip adds/removes bubble height
        if (!has) {
            this.voiceProgress = 0f;
            this.isVoicePlaying = false;
            this.voiceElapsedText = null;
            this.voiceBadgeRect.setEmpty();
            this.voiceSpeedLabel = "1×";
            this.voiceSpeedRect.setEmpty();
            this.voiceDownloadRect.setEmpty();
            this.voiceDownloading = false;
        }
        invalidate();
    }

    /** v845: playback position for the voice-on-photo waveform. Draw-only; called by the
     *  adapter's 250ms ticker ONLY while the clip plays, so nothing animates when idle. */
    public void setVoiceProgress(float fraction) {
        float c = Math.max(0f, Math.min(1f, fraction));
        if (c == voiceProgress) return;
        voiceProgress = c;
        if (!hasVoiceStrip()) return;
        invalidateVoiceTick();
    }

    /** v846: per-tick redraw — strip rect only, cache stays valid while the strip is live. */
    private void invalidateVoiceTick() {
        if (voiceStripLive()) {
            invalidate((int) voiceStripRect.left, (int) voiceStripRect.top,
                    (int) Math.ceil(voiceStripRect.right), (int) Math.ceil(voiceStripRect.bottom));
        } else {
            invalidateVoiceBadgeRegion();
        }
    }

    /** Playback-speed chip on the voice caption badge — mirrors the
     *  standalone audio bubble's btnAudioSpeed text (see
     *  MessagePagingAdapter's speed-cycle click handler). Only invalidates
     *  the badge region, same as setAudioPlaying(). */
    public void setVoiceSpeedLabel(String label) {
        if (label.equals(this.voiceSpeedLabel)) return;
        this.voiceSpeedLabel = label;
        invalidateVoiceBadgeRegion();
    }

    /** Toggles the badge's "fetching the clip" state — set true right when
     *  a tap kicks off MediaCache.get()/MediaStreamCache.preloadPartial()
     *  for this clip, and false once actual playback starts (or the fetch
     *  fails). See MediaRenderer#drawVoiceBadge. */
    public void setVoiceDownloading(boolean downloading) {
        if (this.voiceDownloading == downloading) return;
        this.voiceDownloading = downloading;
        invalidateVoiceBadgeRegion();
    }

    /**
     * Swap in a decoded Bitmap once an async (Glide) load finishes. Unlike
     * the old fixed-square slot, the bubble's size now depends on the
     * image's real aspect ratio, so this recomputes mediaAspectRatio from
     * the bitmap and — if that's the first time this bind learns the real
     * ratio (it was still the 0f/"unknown" placeholder) — requests a
     * relayout so the bubble grows/shrinks from the square placeholder to
     * its correct WhatsApp-style width/height. A null bitmap (load
     * cleared/cancelled) intentionally leaves mediaAspectRatio alone so a
     * recycled cell doesn't snap back to the square placeholder while a
     * new load for the same rebind is still in flight.
     */
    // v856: progressive download frames (early Range preview + 20/45/70% partials) each cost a full
    // bubble re-record. When a real bitmap is already on screen, drop partials arriving < 140ms after
    // the previous one; the final bitmap (setMediaBitmap from onReady) is never throttled.
    private long lastPartialBitmapUptimeMs;
    public void setMediaBitmapPartial(@Nullable Bitmap partial) {
        final long now = android.os.SystemClock.uptimeMillis();
        if (this.mediaBitmap != null && !this.mediaBitmapIsPlaceholder
                && now - lastPartialBitmapUptimeMs < 140L) {
            return;
        }
        lastPartialBitmapUptimeMs = now;
        setMediaBitmap(partial);
    }

    public void setMediaBitmap(@Nullable Bitmap bitmap) {
        setMediaBitmap(bitmap, false);
    }

    /**
     * Same as {@link #setMediaBitmap(Bitmap)}, but lets the caller mark the
     * bitmap as a low-res (32x32 ThumbHash-decoded) placeholder rather than
     * a real decoded photo/video-frame. MediaRenderer reads this flag to
     * decide whether to run its adaptive extra-blur pass before upscaling
     * into mediaRect — a real bitmap must never be blurred here, so every
     * other call site (real Glide/pool-cache decodes) should keep using the
     * single-arg overload, which always passes false.
     */
    public void setMediaBitmap(@Nullable Bitmap bitmap, boolean isLowResPlaceholder) {
        // v856: identical bitmap instance (same placeholder flag) = identical pixels (MediaRenderer's
        // shader cache already relies on that identity) -> nothing to re-record. Glide/pool paths often
        // deliver the same instance twice (sync L2 hit, then the async callback). Only skip when the
        // aspect ratio is already known, so the first real bitmap still primes mediaAspectRatio.
        final boolean nextPlaceholder = bitmap != null && isLowResPlaceholder;
        if (this.mediaBitmap == bitmap && this.mediaBitmapIsPlaceholder == nextPlaceholder
                && (bitmap == null || nextPlaceholder || mediaAspectRatio > 0f)) {
            return;
        }
        if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.bitmap(bitmap, nextPlaceholder);
        this.mediaBitmap = bitmap;
        this.mediaBitmapIsPlaceholder = nextPlaceholder;
        this.staticPictureDirty = true;
        if (bitmap != null && !nextPlaceholder && !bitmap.isRecycled()) {
            try { bitmap.prepareToDraw(); } catch (Throwable ignored) { } // pre-upload texture: no first-draw hitch
        }
        // BUG FIX: a ThumbHash placeholder is ALWAYS decoded at a fixed
        // square size (ThumbHashPlaceholder.get(hash, 32, 32)), no matter
        // what the real photo/video's actual aspect ratio is — it's a 32x32
        // square bitmap even for a tall portrait or wide landscape source.
        // The block below used to run for every non-null bitmap, placeholder
        // included, so a placeholder's fake 1:1 shape would get treated as
        // the message's real aspect ratio: the bubble would relayout to a
        // square, then — because mediaAspectRatio was now ">0f" (hadKnownRatio
        // already true) — the REAL decode arriving right after would skip its
        // own relayout and just get center-cropped into that already-square
        // bubble. Only a rebind on a fresh screen open (which restores the
        // correct ratio from MEDIA_ASPECT_CACHE/knownAspectRatio before any
        // placeholder can stomp on it) showed the right shape. Fix: a
        // placeholder must never influence mediaAspectRatio, the aspect
        // cache, or trigger a relayout — only a real bitmap does.
        if (!isLowResPlaceholder && bitmap != null && bitmap.getHeight() > 0) {
            boolean hadKnownRatio = mediaAspectRatio > 0f;
            mediaAspectRatio = (float) bitmap.getWidth() / bitmap.getHeight();
            // Remember it for next time (scroll-back, or another cell that
            // happens to share this exact URL) so future bindMedia()/
            // bindVideo() calls can restore it synchronously and skip the
            // square-placeholder flash entirely — see MEDIA_ASPECT_CACHE doc.
            if (!isStickerBubble) { // sticker slot is a fixed square: no aspect cache write, no relayout
                if (mediaAspectKey != null) {
                    MEDIA_ASPECT_CACHE.put(mediaAspectKey, mediaAspectRatio);
                }
                if (!hadKnownRatio) {
                    requestLayoutIfSizeChanged();
                }
            }
        }
        if (trySwapMediaBitmapFast()) return; // v883: re-record only the media child node
        invalidate();
    }

    /**
     * Bind this view to a single "video" message — reuses the exact same
     * 180dp-square slot as bindMedia() (mediaRect/mediaBitmap/footer pill),
     * just with the play-glyph + duration-badge overlay drawn on top
     * (drawMedia()). Captions now work here too — MediaRenderer's caption
     * block (mediaHasCaption/textLayout) was always generic and never
     * actually gated on isVideoMedia; this method was simply hardcoding
     * null instead of threading the caption through to bindMedia().
     * Pass thumb=null if not yet decoded; setMediaBitmap() swaps it in
     * later exactly as it does for bindMedia(). Video never shows the
     * manual download gate — same "streams directly" precedent as video
     * cells inside a media group (see setMediaDownloadGate() doc).
     */
    /**
     * Binds a circular video note: square slot, media clipped to a circle, no bubble frame.
     * The flag is set before bindMedia() builds the size signature, so rebinding the same note
     * (recycle / status tick) never triggers an extra relayout.
     */
    private boolean bindingVideoNote = false;
    private boolean bindingSticker = false;
    private final RectF stickerFooterRect = new RectF();
    /** Sticker / big-emoji slot: bubbleless, fixed square (WhatsApp/Telegram style). */
    public static final float STICKER_SLOT_DP = 150f;

    public void bindVideoNote(@Nullable Bitmap thumb, @Nullable String caption, @Nullable String duration,
                              String timeText, boolean isSent, boolean isRead, boolean isDelivered,
                              @Nullable String aspectKey) {
        bindingVideoNote = true;   // bindMedia() reads this BEFORE it computes the size signature -> no extra relayout
        try {
            bindVideo(thumb, caption, duration, timeText, isSent, isRead, isDelivered, aspectKey, 1f);
        } finally {
            bindingVideoNote = false;
        }
    }

    /** Decoded thumbnail of this bubble (reused as the first frame of the in-place player). */
    @Nullable
    public Bitmap getMediaBitmapForOverlay() {
        Bitmap b = mediaBitmap;
        return (b != null && !b.isRecycled() && !mediaBitmapIsPlaceholder) ? b : null;
    }

    public void bindVideo(@Nullable Bitmap thumb, @Nullable String caption, @Nullable String duration,
                          String timeText, boolean isSent, boolean isRead, boolean isDelivered,
                          @Nullable String aspectKey, float knownAspectRatio) {
        lastBindWasPlainText = false;
        bindMedia(thumb, caption, timeText, isSent, isRead, isDelivered, aspectKey, knownAspectRatio);
        this.isVideoMedia = true;
        this.videoDuration = duration;
        if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.videoBind(); // v878
        // v880: no second invalidate() — bindMedia() above already ended with one (same bind pass,
        // nothing drawn in between), so this only re-marked the same dirty flags.
    }

    /**
     * Bind this view to an "audio" (voice message) message — mirrors
     * layout_msg_audio.xml: a play/pause circle button, a waveform track,
     * and an elapsed-time label, all inside the normal chat-bubble shape
     * (unlike the image/reel/group modes, an audio bubble is never
     * captioned so it just falls back to the same footer row a plain-text
     * bubble uses). `seed` should be something stable per message (the
     * audio URL works well) so the waveform's bar heights stay identical
     * across rebinds/recycling — mirrors AudioWaveformView.setSeed().
     * Always starts idle (not playing, 0 progress, no elapsed label);
     * the caller drives setAudioPlaying()/setAudioProgress()/
     * setAudioElapsedText() as MediaPlayer reports state, exactly as it
     * used to push into btnPlayPause/seekAudio/tvAudioDur.
     */
    /** v1264: true when the last bindAudio() hit the shortcut while the bubble was playing (live UI state was kept as-is). */
    private boolean audioBindKeptLive;
    public boolean audioBindKeptLiveState() { return audioBindKeptLive; }
    /** v1264: width in px of the waveform / seekbar track (0 until laid out) - the playback tick uses it to skip no-op ticks. */
    public float getAudioProgressWidthPx() { return audioWaveformRect.width(); }

    public void bindAudio(@Nullable String seed, String timeText,
                           boolean isSent, boolean isRead, boolean isDelivered) {
        isFileBubble = false;   // v1284
        bindAudio(seed, timeText, isSent, isRead, isDelivered, null, null);
    }

    /**
     * v1251: {@code musicTitle != null} -> MUSIC style (picked audio file): headphone tile + play + seekbar + file name.
     * {@code musicTitle == null} -> classic voice-note waveform. {@code durText} is the total "m:ss" (may be empty).
     * The seed MUST already be unique per (title,duration) for music (the adapter builds it) - it keys the shared
     * RenderNode cache and the identical-rebind fast path below.
     */
    public void bindAudio(@Nullable String seed, String timeText,
                           boolean isSent, boolean isRead, boolean isDelivered,
                           @Nullable String musicTitle, @Nullable String durText) {
        isFileBubble = false;   // v1284
        // v979: identical-rebind fast path (the plain-text bubble has had one since v829; audio always re-ran this
        // whole method and ended with an unconditional invalidate() that discards the RenderNode -> full re-record
        // on every status/payload/scroll-back rebind). Every bind*() resets isAudio, so isAudio==true here means the
        // previous bind on this view WAS this audio bubble. Idle only: a playing/seeking bubble takes the full path.
        final boolean wantMusic = musicTitle != null;
        com.callx.app.debug.BubblePerfStats.ac(wantMusic ? com.callx.app.debug.BubblePerfStats.A_BIND_MUSIC : com.callx.app.debug.BubblePerfStats.A_BIND_VOICE);   // v1278 report
        // v1264 (#4): a PLAYING bubble takes the same shortcut (reaction / tick / payload rebind): play icon, progress, elapsed
        // label and the baked node stay exactly as they are -> no re-measure, no re-record. audioBindKeptLive tells the adapter.
        audioBindKeptLive = false;
        if (isAudio && audioMusic == wantMusic
                && ((!audioPlaying && audioProgress == 0f && audioElapsedText.isEmpty()) || audioPlaying)
                && this.sent == isSent && this.read == isRead && this.delivered == isDelivered
                && (seed != null ? seed : "").equals(this.audioSeed)
                && (timeText != null ? timeText : "").equals(this.footerTimeText)
                && audioColorEpoch == (isSent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv)
                && audioColorSent == isSent) {   // v1278 PERF (#4): ONE int compare replaces getTextColor() + goldAccent() on every rebind
            audioBindKeptLive = audioPlaying;
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_VIEW_FAST);
            return;
        }
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_VIEW_FULL);
        final boolean audioWasBound = isAudio;   // v1278 (#4)
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = true;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.videoDuration = null;
        this.mediaBitmap = null;
        this.mediaBitmapIsPlaceholder = false;
        this.hasLinkPreview = false; // link-preview card is text-mode-only; a stale flag from a recycled view must not leak in here
        this.messageText = "";
        this.messageTextSpanned = "";
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent = isSent;
        this.read = isRead;
        this.delivered = isDelivered;
        this.audioMusic = wantMusic;
        this.audioDlPct = -1;
        this.audioBuffering = false;   // v1257
        this.audioLoop = false;        // v1349: recycled bubble never shows the previous message's loop state
        this.musicScrubbing = false;
        this.audioTitle = musicTitle;
        this.audioTitleMeasured = -1f;   // v1262: new title -> re-measure on next layout
        this.audioDurText = durText != null ? durText : "";
        // music: no waveform at all -> skip level generation (and the mask build/cache entry that would follow)
        // v1266 (#7): recycled holder re-binding the SAME voice note keeps its levels array (no synchronized cache lookup);
        // a different seed goes through the shared per-seed cache so every holder of one note shares ONE array.
        final String newSeed = seed != null ? seed : "";
        if (wantMusic) this.audioLevels = NO_LEVELS;
        else if (!(audioLevels.length == AUDIO_BAR_COUNT && newSeed.equals(this.audioSeed))) {
            final long _lt = com.callx.app.debug.BubblePerfStats.t();
            this.audioLevels = generateAudioLevels(seed, AUDIO_BAR_COUNT);
            com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_LEVELS_GEN, _lt);
        } else com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_LEVELS_REUSE);
        this.audioSeed = newSeed;
        if (wantMusic) AudioRenderer.prewarmMusicTileAsync(density);   // v1278 (#5): baked off-main (was main-thread prewarmMusicTile)
        this.audioProgress = 0f;
        this.audioPlaying = false;
        this.audioElapsedText = "";
        this.audioPlayedPx = -1;
        this.audioScrubUntilMs = 0L;

        Context ctx = getContext();
        // v1278 PERF (#4): same view, same side, same theme epoch -> every colour below is already applied (they are pure
        // functions of side + epoch). Only the tick colour depends on 'read', so it stays outside the skip.
        final int colorEpoch = sent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv;
        final boolean colorsCurrent = audioWasBound && audioColorEpoch == colorEpoch && audioColorSent == sent;
        tickPaint.setColor(ChatThemeManager.getTickColor(read));
        com.callx.app.debug.BubblePerfStats.ac(colorsCurrent ? com.callx.app.debug.BubblePerfStats.A_COLOR_SKIP : com.callx.app.debug.BubblePerfStats.A_COLOR_APPLY);
        if (!colorsCurrent) {
        textPaint.setColor(themeTextColor(ctx, sent));
        applyFooterColor();
        // Waveform idle bars derive from the bubble's own text color so they
        // stay readable on both a colored sent bubble and a light received
        // one (the legacy AudioWaveformView hardcoded white-based colors,
        // which only worked on the sent/dark side — this fixes that).
        audioWaveformIdlePaint.setColor(textPaint.getColor());
        audioWaveformIdlePaint.setAlpha(90);
        // COLOR: played portion now uses the same brand teal as the
        // play/pause button (AUDIO_BTN_BG_COLOR) instead of a plain opaque
        // version of the idle color — matches WhatsApp's own played-progress
        // treatment and reads clearly against both the light-green/white and
        // dark-teal/charcoal bubble backgrounds.
        applyAudioAccent();
        audioDurPaint.setColor(textPaint.getColor());
        audioDurPaint.setAlpha(180);
        }   // end !colorsCurrent

        bubbleDrawable = sharedBubbleDrawable(ctx, sent, false, density);
        resolveReplyColors(ctx);
        audioColorEpoch = colorEpoch; audioColorSent = sent;   // v1278 (#4)

        textLayout = null;
        requestLayoutIfSizeChanged();
        invalidate();
    }

    /**
     * Toggles the play/pause glyph drawn inside the circle button — call
     * whenever MediaPlayer actually starts/pauses/stops for this bubble.
     *
     * Feature: Voice Caption on Photo (Canvas) — reused as-is for an image
     * bubble that carries an attached voice note (setVoiceCaption): when
     * this bind isn't a standalone audio bubble but does have a
     * voiceUrl, this drives isVoicePlaying/the play-badge glyph instead of
     * the full audio row, via the same single public entry point the
     * caller's existing MediaPlayer wiring already calls (see
     * MessagePagingAdapter#setPlayPauseIcon, which just calls
     * canvasView.setAudioPlaying(playing) unconditionally whenever a
     * canvas view is bound — no new call site needed there).
     */
    public void setAudioPlaying(boolean playing) {
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PLAYSTATE);
        if (!isAudio && isMedia && voiceUrl != null && !voiceUrl.isEmpty()) {
            if (this.isVoicePlaying == playing) return;
            this.isVoicePlaying = playing;
            invalidateVoiceBadgeRegion();
            return;
        }
        if (!playing) this.audioBuffering = false;   // v1257
        if (this.audioPlaying == playing) return;
        this.audioPlaying = playing;
        overlayDirty = true;
        if (trySwapCardFast()) return;   // v894: flip re-records only the audio card child node
        markBubbleDirty();   // v828: play-state flip changes what the cached node contains
        invalidateAudioRow();
    }

    /**
     * Dirty-region invalidate for the voice-caption-on-photo play-badge —
     * mirrors invalidateAudioRow()'s reasoning but for the much smaller
     * badge pill instead of the full audio row. staticPictureDirty is
     * also set: unlike the always-cached full audio row, drawMediaWithOptionalCache()
     * only bypasses ITS OWN inner Picture/RenderNode cache while a manual
     * download is actively in progress (mediaGated && mediaDownloading) —
     * a play/pause tap on an already-downloaded image is outside that
     * window, so without this the badge's stale icon could replay from a
     * cached recording instead of picking up the new isVoicePlaying state.
     */
    private void invalidateVoiceBadgeRegion() {
        if (!voiceStripRect.isEmpty()) { // v845/v853: strip is always live — redraw just the strip, cache stays valid
            invalidate((int) voiceStripRect.left, (int) voiceStripRect.top,
                    (int) Math.ceil(voiceStripRect.right), (int) Math.ceil(voiceStripRect.bottom));
            return;
        }
        if (trySwapMediaBitmapFast()) return;   // v894: badge lives in the media child node -> re-record only that
        markBubbleDirty();
        staticPictureDirty = true;
        // Union of both hit-rects — the pill background/glyph/speed chip
        // are all drawn together as one visual unit, so any of the three
        // setters above needs the WHOLE pill (not just its own half)
        // redrawn, not just the segment that changed.
        if (voiceBadgeRect.isEmpty() && voiceSpeedRect.isEmpty()) {
            invalidate();
            return;
        }
        float pad = 4f * density;
        float left = voiceBadgeRect.isEmpty() ? voiceSpeedRect.left : voiceBadgeRect.left;
        float top = voiceBadgeRect.isEmpty() ? voiceSpeedRect.top
                : (voiceSpeedRect.isEmpty() ? voiceBadgeRect.top : Math.min(voiceBadgeRect.top, voiceSpeedRect.top));
        float right = voiceSpeedRect.isEmpty() ? voiceBadgeRect.right : voiceSpeedRect.right;
        float bottom = voiceBadgeRect.isEmpty() ? voiceSpeedRect.bottom
                : (voiceSpeedRect.isEmpty() ? voiceBadgeRect.bottom : Math.max(voiceBadgeRect.bottom, voiceSpeedRect.bottom));
        invalidate((int) (left - pad), (int) (top - pad),
                (int) Math.ceil(right + pad), (int) Math.ceil(bottom + pad));
    }

    /** Cheap path — called every playback tick (e.g. every 250ms). No layout/measure work, draw-only, same precedent as AudioWaveformView.setProgress(). */
    public void setAudioProgress(float fraction) {
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PROGRESS);
        // v981: while the finger is scrubbing the waveform it OWNS the progress - the 250 ms playback tick used to
        // overwrite it with the player's (not yet seeked) position -> the played fill jittered back and forth.
        if (audioScrubUntilMs != 0L) {
            if (android.os.SystemClock.uptimeMillis() < audioScrubUntilMs) return;
            audioScrubUntilMs = 0L;
        }
        applyAudioProgress(fraction);
    }

    private boolean musicScrubbing = false;
    // v1277: pending prepare-on-touch bookkeeping (see onTouchEvent audio block)
    private boolean audioDownPending;
    private float audioDownX, audioDownY, audioTouchSlopPx;

    /** v1252: live download % while a tapped song is being fetched (-1 = none). Drawn in the title row's right slot. */
    int audioDlPct = -1;
    /** v1257: song tapped, MediaPlayer not prepared yet -> spinner ring around the glyph (cleared on prepare / stop / rebind). */
    boolean audioBuffering = false;

    public void setAudioBuffering(boolean buffering) {
        if (!isAudio || !audioMusic || audioBuffering == buffering) return;
        audioBuffering = buffering;
        final float pad = 4f * density;
        audioDirtyRect.set((int) (audioBtnRect.left - pad), (int) (audioBtnRect.top - pad),
                (int) Math.ceil(audioBtnRect.right + pad), (int) Math.ceil(audioBtnRect.bottom + pad));
        invalidate(audioDirtyRect);
    }

    /** Live download percent for a tapped (not yet local) song; -1 clears. Only the live row repaints (v1264: at most once per 5 %). */
    public void setAudioDownloadProgress(int pct) {
        if (!isAudio || !audioMusic) return;
        final int p = pct < 0 ? -1 : Math.min(100, pct);
        if (p == audioDlPct || (p >= 0 && audioDlPct >= 0 && Math.abs(p - audioDlPct) < 5 && p < 100)) return;
        audioDlPct = p;
        invalidateAudioRow();
    }

    /** Total duration for a song whose message carried none; learned from the player at prepare time. */
    public void setAudioDurationText(@Nullable String text) {
        if (!isAudio || !audioMusic) return;
        final String t = text != null ? text : "";
        if (t.equals(audioDurText)) return;
        audioDurText = t;
        // keep the shared idle-node key in step with what the tile now shows (same format the adapter builds)
        audioSeed = "\u0002M|" + (audioTitle != null ? audioTitle : "") + "|" + t;
        invalidateAudioRow();   // the static node is re-recorded when playback stops (resetAudioPlayback marks it dirty)
    }

    /** v1252: maps finger x onto the music seekbar track, shows it, and lets the finger own progress for {@code holdMs}. */
    private float musicScrubTo(float x, long holdMs) {
        final float d = density;
        final float l = audioWaveformRect.left + 5f * d, r = audioWaveformRect.right - 5f * d;
        final float f = r > l ? Math.max(0f, Math.min(1f, (x - l) / (r - l))) : 0f;
        audioScrubUntilMs = android.os.SystemClock.uptimeMillis() + holdMs;
        applyAudioProgress(f);
        return f;
    }

    /** v981: end of the window (uptimeMillis) in which the finger owns audioProgress; 0 = not scrubbing. */
    private long audioScrubUntilMs = 0L;

    private void applyAudioProgress(float fraction) {
        float clamped = Math.max(0f, Math.min(1f, fraction));
        if (clamped == audioProgress) return;
        audioProgress = clamped;
        // v980: while playing, a long voice note advances well under 1px per 250ms tick - skip the row redraw
        // unless the played width in WHOLE pixels actually changed (pixel-identical result, ~4 fewer draws/s).
        if (isAudio && audioPlaying && !audioWaveformRect.isEmpty()) {
            final int px = (int) (audioWaveformRect.width() * clamped);
            if (px == audioPlayedPx) return;
            final int oldPx = audioPlayedPx;
            audioPlayedPx = px;
            if (!audioMusic) { invalidateVoiceProgressStrip(oldPx, px); return; }   // v1262 PERF: only the newly played slice repaints
        } else {
            audioPlayedPx = -1;
        }
        // v1256 PERF: a playing SONG's progress tick only moves the thin seekbar (the m:ss label has its own invalidate
        // in setAudioElapsedText) - repaint just that strip instead of the whole tile + title + pill row.
        if (isAudio && audioMusic && audioPlaying && !audioWaveformRect.isEmpty()) {
            invalidateMusicSeekStrip();
            return;
        }
        invalidateAudioRow();
    }

    /** v1262 PERF: a playing voice note's tick only changes the played slice [oldPx, px] of the waveform (the played mask is
     *  clipped to exactly that width) -> dirty just that strip (+AA pad) instead of button + waveform + label + pill. */
    private void invalidateVoiceProgressStrip(int oldPx, int px) {
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_INV_VSTRIP);
        final float pad = 2f * density;
        final float lo, hi;
        if (oldPx < 0) { lo = 0f; hi = audioWaveformRect.width(); }   // unknown previous state (first tick / after a seek) -> whole waveform
        else { lo = Math.min(oldPx, px); hi = Math.max(oldPx, px); }
        audioDirtyRect.set((int) (audioWaveformRect.left + lo - pad), (int) (audioWaveformRect.top - pad),
                (int) Math.ceil(audioWaveformRect.left + hi + pad), (int) Math.ceil(audioWaveformRect.bottom + pad));
        tickInvalidate(audioDirtyRect);
    }

    /** v1262 PERF: the m:ss label changes 1x/s while playing -> repaint only its slot (voice: bottom-line left part; song: the
     *  tile, where the elapsed time is drawn) instead of the whole row. Only valid while the live overlay draws the row. */
    private void invalidateAudioLabel() {
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_INV_LABEL);
        final float pad = 3f * density;
        if (audioMusic) {
            audioDirtyRect.set((int) (audioTileRect.left - pad), (int) (audioTileRect.top - pad),
                    (int) Math.ceil(audioTileRect.right + pad), (int) Math.ceil(audioTileRect.bottom + pad));
        } else {
            audioDirtyRect.set((int) (audioWaveformRect.left - pad), (int) (audioWaveformRect.bottom - pad),
                    (int) Math.ceil(audioSpeedRect.left + pad), (int) Math.ceil(audioSpeedRect.bottom + pad));
        }
        tickInvalidate(audioDirtyRect);
    }

    /** v1256: dirty rect = the music seekbar track + thumb (thumb radius 5.5dp, so 9dp each side covers AA bleed). */
    private void invalidateMusicSeekStrip() {
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_INV_MSEEK);
        final float padX = 9f * density, padY = 9f * density;
        final float cy = audioWaveformRect.centerY();
        audioDirtyRect.set((int) (audioWaveformRect.left - padX), (int) (cy - padY),
                (int) Math.ceil(audioWaveformRect.right + padX), (int) Math.ceil(cy + padY));
        tickInvalidate(audioDirtyRect);
    }

    /** v980: last whole-pixel played width drawn while playing (-1 = unknown) - see setAudioProgress(). */
    private int audioPlayedPx = -1;

    /** v1238: speed pill text ("1×", "1.5×", "2×", "0.5×"). Cheap no-op when unchanged; only the audio row is redrawn. */
    public void setAudioSpeedLabel(@Nullable String label) {
        final String next = label != null ? label : "1\u00D7";
        if (next.equals(this.audioSpeedLabel)) return;
        this.audioSpeedLabel = next;
        if (isAudio && audioPlaying) invalidateAudioRow();
    }

    /** v1349: song loop flag. No-op when unchanged; only the live audio row is redrawn (and only while playing). */
    public void setAudioLoop(boolean on) {
        if (on == audioLoop) return;
        audioLoop = on;
        invalidateLoopArea();
    }

    /** v1503: pressed disc on the loop button while the finger is down. */
    private void setLoopPressed(boolean p) {
        if (audioLoopPressed == p) return;
        audioLoopPressed = p;
        invalidateLoopArea();
    }

    /** v1503: the loop icon now exists in idle / paused rows too (they live in the cached node -> normal row invalidate);
     *  while playing only the icon + its disc is repainted (live overlay row). */
    private void invalidateLoopArea() {
        if (!isAudio || audioLoopRect.isEmpty()) return;
        if (audioPlaying) {
            final float pad = 8f * density;   // disc is larger than the glyph
            audioDirtyRect.set((int) (audioLoopRect.left - pad), (int) (audioLoopRect.top - pad),
                    (int) Math.ceil(audioLoopRect.right + pad), (int) Math.ceil(audioLoopRect.bottom + pad));
            tickInvalidate(audioDirtyRect);
        } else {
            invalidateAudioRow();
        }
    }

    /** Elapsed "m:ss" label shown next to the waveform while playing; pass "" to clear it back to idle (mirrors legacy tv_audio_dur, which never shows a total duration upfront — only the live elapsed time once playback starts). */
    public void setAudioElapsedText(@Nullable String text) {
        final String next = text != null ? text : "";
        if (next.equals(this.audioElapsedText)) return;   // v980: the tick fires 4x/s but the m:ss label changes 1x/s
        this.audioElapsedText = next;
        if (isAudio && audioPlaying && !audioWaveformRect.isEmpty()) invalidateAudioLabel(); else invalidateAudioRow();   // v1262 PERF
    }

    /** Voice-caption-on-photo counterpart of setAudioElapsedText() — live
     *  "m:ss" elapsed position, ticked every ~250ms while the attached
     *  clip plays. The badge shows "elapsed / total" while isVoicePlaying,
     *  falling back to just the total the moment this is cleared (see
     *  MediaRenderer#drawVoiceBadge). */
    public void setVoiceElapsedText(@Nullable String text) {
        if (!isMedia || voiceUrl == null || voiceUrl.isEmpty()) return;
        String next = (text != null && !text.isEmpty()) ? text : null;
        if (java.util.Objects.equals(next, voiceElapsedText)) return;
        this.voiceElapsedText = next;
        if (hasVoiceStrip()) invalidateVoiceTick(); else invalidateVoiceBadgeRegion();
    }

    /** v1246: shows the download glyph (+ optional size label) on a voice-note bubble whose file is not local yet. */
    public void setAudioDownloadState(boolean needsDownload, @Nullable String sizeLabel) {
        if (!isAudio) return;
        if (needsDownload == audioNeedsDownload && java.util.Objects.equals(sizeLabel, audioSizeLabel)) return;
        audioNeedsDownload = needsDownload;
        audioSizeLabel = sizeLabel;
        markBubbleDirty();
        invalidateAudioRow();
    }

    /** Resets the bubble to its idle state (button back to ▶, progress to 0, elapsed label cleared) — call when playback stops/completes/errors, or right before rebinding a recycled holder to a different message. */
    public void resetAudioPlayback() {
        final boolean audioStateWasSet = audioPlaying || audioProgress != 0f || !audioElapsedText.isEmpty() || audioDlPct >= 0;
        this.audioDlPct = -1;
        this.audioBuffering = false;   // v1257
        this.audioPlaying = false;
        this.audioProgress = 0f;
        this.audioElapsedText = "";
        this.audioPlayedPx = -1;
        this.audioScrubUntilMs = 0L;
        if (isAudio || audioStateWasSet) { // v853: a photo/text bubble has no audio row — nothing to redraw
            markBubbleDirty();   // v828
            invalidateAudioRow();
        }
        // BUG FIX: a voice-caption-on-photo bubble (isMedia + voiceUrl,
        // not isAudio) never reached any reset here before — the two
        // fields above are the standalone audio row's, and this method
        // is what onCompletionListener/onErrorListener call, NOT
        // setAudioPlaying(false). Without this, the badge stayed stuck
        // showing the pause glyph + frozen elapsed time forever after a
        // voice caption finished playing on its own (no bug when the
        // USER taps pause — that goes through setAudioPlaying(false)
        // instead, which is the "still mid-track" case this leaves
        // alone by design — see voiceElapsedText's own javadoc).
        if (isMedia && voiceUrl != null && !voiceUrl.isEmpty()
                && (isVoicePlaying || voiceElapsedText != null)) {
            this.isVoicePlaying = false;
            this.voiceElapsedText = null;
            this.voiceProgress = 0f;
            invalidateVoiceBadgeRegion();
        }
    }

    /**
     * Dirty-region invalidate for audio playback ticks (progress/elapsed
     * text/play-pause icon) — these fire every ~250ms while a voice message
     * plays, but only the button+waveform+elapsed-label row actually
     * changes; the reply preview, footer/tick row, and any other bubbles in
     * the RecyclerView don't. A plain invalidate() re-draws the whole view
     * every tick; invalidate(Rect) lets the framework skip everything
     * outside that band. audioBtnRect/audioWaveformRect are only valid once
     * a layout pass has run (set in onMeasure), so this falls back to a
     * full invalidate() the first time (e.g. right after bindAudio(), before
     * that first layout has happened).
     */
    private void invalidateAudioRow() {
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_INV_ROW);
        // PERF ADV: the outer full-bubble cache is now only bypassed while
        // audioPlaying is true (see onDraw's audioTicking). That means once
        // playback stops, caching resumes on the very next draw — so the
        // cache must be marked dirty here, or that resumed cache could
        // replay a stale Picture/RenderNode recorded before this row's last
        // change (wrong play/pause icon, stale progress, stale elapsed
        // label) instead of picking up the final state.
        // v828: while playing, progress/elapsed ticks only touch the overlay row, so the
        // cached node stays valid (play-state flips set fullBubbleDirty explicitly).
        final boolean liveRowOnly = isAudio && audioPlaying;
        if (!liveRowOnly && trySwapCardFast()) return;   // v894: static row/footer live in the card child node
        if (!liveRowOnly) markBubbleDirty();
        if (audioBtnRect.isEmpty() && audioWaveformRect.isEmpty()) {
            if (liveRowOnly) super.invalidate(); else invalidate();
            return;
        }
        float pad = 4f * density; // covers button/waveform stroke + AA bleed at the rect edges
        float left = Math.min(audioBtnRect.left, audioWaveformRect.left) - pad;
        float top = Math.min(audioBtnRect.top, audioWaveformRect.top) - pad;
        if (audioMusic) { left = Math.min(left, audioTileRect.left - pad); top = Math.min(top, audioTileRect.top - pad); }
        // Right edge extends to the bubble's own right padding, not just
        // audioWaveformRect.right, since the elapsed-time label draws past
        // it, right up against the bubble's right inset.
        float right = bubbleRect.right + pad;
        float bottom = Math.max(audioBtnRect.bottom, audioWaveformRect.bottom) + pad;
        if (audioMusic) bottom = Math.max(bottom, audioTileRect.bottom + pad);   // title line + pill sit below the seekbar
        else bottom = Math.max(bottom, audioSpeedRect.bottom + pad);             // v1261: elapsed label + pill live on the bottom line
        audioDirtyRect.set((int) left, (int) top, (int) Math.ceil(right), (int) Math.ceil(bottom));
        if (liveRowOnly) tickInvalidate(audioDirtyRect); else invalidate(audioDirtyRect);
    }

    /**
     * Dirty-region invalidate for a single-image/video download tick
     * (progress %, spinner). Pairs with onDraw's mediaDownloadActive bypass
     * of the outer full-bubble cache: since that bypass means
     * drawMediaWithOptionalCache() draws fresh every call regardless of
     * this Rect (it never depended on the full-bubble cache to begin
     * with), this Rect only limits what the window/RecyclerView actually
     * repaints on screen, not what gets computed — same trade as
     * invalidateAudioRow(). Falls back to a full invalidate() before the
     * first layout pass has run.
     */
    private void invalidateMediaDownloadRegion() {
        if (mediaRect.isEmpty()) {
            invalidate();
            return;
        }
        // v853: only the pill row, across the media width (the pill can grow/shrink with its label).
        float pad = 6f * density; // ring stroke + AA bleed
        float top = mediaRect.top, bottom = mediaRect.bottom;
        if (!mediaGatePillRect.isEmpty()) {
            top = Math.max(mediaRect.top, mediaGatePillRect.top - pad);
            bottom = Math.min(mediaRect.bottom, mediaGatePillRect.bottom + pad);
        }
        mediaDownloadDirtyRect.set((int) mediaRect.left, (int) top, (int) Math.ceil(mediaRect.right), (int) Math.ceil(bottom));
        invalidate(mediaDownloadDirtyRect);
    }

    /**
     * Dirty-region invalidate for a file-bubble download tick (action-icon
     * swap, progress ring, percentage). Same pairing with onDraw's
     * fileDownloadActive bypass as invalidateMediaDownloadRegion() above.
     * Extends to the bubble's right inset (not just fileActionRect) since
     * the size/mime meta-text redraws alongside the action button.
     */
    private void invalidateFileDownloadRegion() {
        if (fileActionRect.isEmpty()) {
            invalidate();
            return;
        }
        float pad = 6f * density;
        float left = fileActionRect.left - pad;
        float top = fileActionRect.top - pad;
        float right = bubbleRect.right + pad;
        float bottom = fileActionRect.bottom + pad;
        fileDownloadDirtyRect.set((int) left, (int) top, (int) Math.ceil(right), (int) Math.ceil(bottom));
        invalidate(fileDownloadDirtyRect);
    }

    /**
     * Dirty-region invalidate for one media-group cell's download tick.
     * Same pairing with onDraw's groupDownloadActive bypass as the two
     * helpers above, just scoped to a single cell's groupRects[index]
     * instead of the whole media area, since sibling cells in the same
     * grid aren't affected by this cell's progress changing.
     */
    private void invalidateGroupCellRegion(int index) {
        if (index < 0 || index >= groupRects.length || groupRects[index] == null || groupRects[index].isEmpty()) {
            invalidate();
            return;
        }
        RectF cell = groupRects[index];
        float pad = 6f * density;
        groupCellDirtyRect.set(
                (int) (cell.left - pad), (int) (cell.top - pad),
                (int) Math.ceil(cell.right + pad), (int) Math.ceil(cell.bottom + pad));
        invalidate(groupCellDirtyRect);
    }

    // ── PERF: audio-waveform bar-height cache ───────────────────────────
    // generateAudioLevels() is deterministic (same seed → same bars), so a
    // voice-message bubble scrolled off-screen and back used to redo the
    // exact same Random-loop every single bindAudio() for no reason. Same
    // pattern as sTextLayoutCache/sPollOptionLayoutCache above: a capped
    // LinkedHashMap keyed on (seed, count) so a different bar-count request
    // can never collide with a cached array built for another count.
    private static final int AUDIO_LEVELS_CACHE_CAPACITY = 512;   // v1266 (#7): 28 floats/entry (~130 B) -> 512 chats-worth costs ~70 KB; 120 evicted in long chats
    private static final Object sAudioLevelsCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, float[]> sAudioLevelsCache =
            new java.util.LinkedHashMap<String, float[]>(48, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, float[]> eldest) {
                    return size() > AUDIO_LEVELS_CACHE_CAPACITY;
                }
            };

    /** Same bar-height generation AudioWaveformView.generateLevels() uses — a stable seed always produces the same "waveform" shape. Cached by (seed, count) so scroll-back reuses the array instead of regenerating it. */
    private static float[] generateAudioLevels(@Nullable String seed, int count) {
        // v979: no String concat on the hot path - AUDIO_BAR_COUNT is the only count ever requested, so the seed
        // itself is the key (a URL-length concat per bind was pure garbage).
        final String s0 = seed == null ? "" : seed;
        final String key = count == AUDIO_BAR_COUNT ? s0 : s0 + "_" + count;
        synchronized (sAudioLevelsCacheLock) {
            float[] hit = sAudioLevelsCache.get(key);
            if (hit != null) return hit;
        }
        float[] out = null;
        // v1247: seed "w|<28 chars>" = the sender's REAL recorded waveform (Message#wave), not a URL.
        if (seed != null && seed.startsWith(com.callx.app.utils.VoiceWave.SEED_PREFIX)) {
            float[] real = com.callx.app.utils.VoiceWave.decode(
                    seed.substring(com.callx.app.utils.VoiceWave.SEED_PREFIX.length()), count);
            if (real != null) {
                out = new float[count];
                for (int i = 0; i < count; i++) out[i] = 0.14f + real[i] * 0.81f;   // quiet bars stay visible, loud = 0.95 like before
            }
        }
        if (out == null) {
            long s = (seed == null || seed.isEmpty()) ? 0L : seed.hashCode();
            java.util.Random r = new java.util.Random(s);
            out = new float[count];
            for (int i = 0; i < count; i++) {
                out[i] = 0.25f + r.nextFloat() * 0.7f;
            }
        }
        synchronized (sAudioLevelsCacheLock) {
            sAudioLevelsCache.put(key, out);
        }
        return out;
    }

    // ── PERF: shared audio-waveform MASK cache ──────────────────────────
    // AudioRenderer used to keep its idle/played waveform bitmaps as
    // per-instance fields — one AudioRenderer per MessageBubbleCanvasView,
    // one MessageBubbleCanvasView per RecyclerView holder. That meant every
    // recycled row rebuilt its own bitmaps from scratch even when another
    // currently-recycled holder (or the SAME voice note scrolled back into
    // view under a different holder) had already baked the identical shape
    // moments earlier — same waste class sTextLayoutCache/sAudioLevelsCache
    // above already fixed for text and bar-height generation, just one
    // layer further down the pipeline (the actual pixels). A later pass
    // then made this a SHARED static cache instead of per-instance — this
    // is that cache's second revision.
    //
    // PERF (grayscale-mask revision): the bar *shape* is identical for the
    // idle and played bitmaps — only the tint color differs. The previous
    // revision still baked that shape twice, into two full ARGB_8888
    // bitmaps (4 bytes/pixel each = 8 bytes/pixel total per cache entry).
    // Bar color also isn't actually needed at bake time at all: Android
    // can tint a colorless coverage mask at DRAW time via a
    // PorterDuffColorFilter(color, SRC_IN), the same technique used
    // everywhere icons get recolored. So this cache now stores ONE
    // ALPHA_8 bitmap per entry — 1 byte/pixel, no RGB channels at all,
    // just per-pixel coverage (full alpha inside a bar, partial at its
    // antialiased edge, zero outside) — an 8x memory drop per entry versus
    // the two-ARGB_8888 revision, and the SAME mask now serves both the
    // idle-color and played-color draw calls (see AudioRenderer.draw()),
    // just tinted differently each time via colorFilter. The color no
    // longer needs to be part of the cache key at all — a mask built for
    // one bubble is equally valid for any color, sent or received, light
    // or dark theme — which also means precomputeAudioWaveformBitmapsIfPossible()
    // below no longer needs to know a message's sent/received side either.
    //
    // Same LinkedHashMap-LRU pattern as sTextLayoutCache/sAudioLevelsCache.
    // Key is exactly (seed, bar count, waveform width/height in px) — i.e.
    // every input the bar shape actually depends on now that color is
    // applied at draw time. Capacity is bumped up from the two-bitmap
    // revision since each entry is ~8x cheaper in memory, so this cache
    // can now afford to hold far more distinct shapes for the same
    // footprint. Evicted entries are simply dropped (no explicit
    // Bitmap.recycle()): a mask that's still on-screen under another
    // holder must stay valid, and letting the GC reclaim it once nothing
    // references it anymore is the same safe default used everywhere else
    // non-hardware bitmaps are cached in this app.
    private static final int AUDIO_WAVEFORM_MASK_CACHE_CAPACITY = 256;   // v1266 (#6): ALPHA_8 ~35 KB/entry; trimMemory still cuts it
    private static final Object sAudioWaveformMaskCacheLock = new Object();
    // v982: value-key object instead of a seed+"_"+n+"_"+w+"_"+h String concat (a URL-length garbage String per lookup).
    private static final class MaskKey {
        final String seed; final int n, w, h, hash;
        MaskKey(String seed, int n, int w, int h) {
            this.seed = seed; this.n = n; this.w = w; this.h = h;
            this.hash = ((seed.hashCode() * 31 + n) * 31 + w) * 31 + h;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MaskKey)) return false;
            MaskKey k = (MaskKey) o;
            return hash == k.hash && n == k.n && w == k.w && h == k.h && seed.equals(k.seed);
        }
    }
    private static final java.util.LinkedHashMap<MaskKey, android.graphics.Bitmap> sAudioWaveformMaskCache =
            new java.util.LinkedHashMap<MaskKey, android.graphics.Bitmap>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<MaskKey, android.graphics.Bitmap> eldest) {
                    return size() > AUDIO_WAVEFORM_MASK_CACHE_CAPACITY;
                }
            };

    /**
     * Returns the cached coverage-mask bitmap for this exact (seed,
     * levels.length, w, h) combination, building and caching it on a
     * miss. Called from AudioRenderer.draw() for BOTH the idle and played
     * draw passes — same mask, different colorFilter tint at the call
     * site. Cheap on a hit (one synchronized map lookup), same cost as
     * before on a miss, just one Bitmap.createBitmap + one drawBars pass
     * instead of two. Returns null only on OutOfMemoryError — callers
     * fall back to direct drawRoundRect() for that one frame.
     */
    static android.graphics.Bitmap getOrBuildAudioWaveformMask(
            String seed, float[] levels, int w, int h) {
        final MaskKey key = new MaskKey(seed == null ? "" : seed, levels.length, w, h);
        synchronized (sAudioWaveformMaskCacheLock) {
            android.graphics.Bitmap hit = sAudioWaveformMaskCache.get(key);
            if (hit != null) return hit;
        }
        android.graphics.Bitmap mask;
        try {
            mask = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ALPHA_8);
            drawAudioWaveformMaskBars(new android.graphics.Canvas(mask), levels, w, h);
        } catch (OutOfMemoryError oom) {
            return null;
        }
        synchronized (sAudioWaveformMaskCacheLock) {
            sAudioWaveformMaskCache.put(key, mask);
        }
        return mask;
    }

    /**
     * The only place waveform bar geometry is actually computed — once
     * per cache miss, baked into the given ALPHA_8 bitmap canvas at
     * (0,0). Same bar math AudioRenderer/AudioWaveformView have always
     * used; paint color is irrelevant on an ALPHA_8 target (only the
     * alpha channel is ever recorded), so a plain opaque paint is used
     * purely so antialiased bar edges bake in as partial coverage.
     */
    private static void drawAudioWaveformMaskBars(android.graphics.Canvas canvas, float[] levels, int w, int h) {
        int n = levels.length;
        if (n == 0) return;
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFFFFFFFF); // RGB ignored on ALPHA_8 — only alpha (255 here, less at AA edges) is recorded
        float slot = (float) w / n;
        float barWidth = slot * (1f - AUDIO_BAR_GAP_RATIO);
        float radius = barWidth / 2f;
        float centerY = h / 2f;
        float x = 0;
        for (float lvl : levels) {
            float barHeight = Math.max(barWidth, lvl * h);
            canvas.drawRoundRect(x, centerY - barHeight / 2f, x + barWidth, centerY + barHeight / 2f,
                    radius, radius, paint);
            x += slot;
        }
    }

    /**
     * Off-thread precompute for a voice-message bubble's waveform mask —
     * same idea and the same safety contract as
     * precomputeTextLayoutIfPossible() above, just one layer further down
     * the pipeline (actual pixels, not a StaticLayout). Call from
     * entityToModel() (already running on ioExecutor — see that method's
     * own javadoc) for every audio message, off the UI thread, before the
     * message ever reaches the adapter/paging list.
     *
     * No-ops until at least one real audio bubble has been measured this
     * process — same -1 "not seeded yet" convention sLastKnownMaxTextWidth
     * uses for text. Unlike the earlier two-bitmap revision, this no
     * longer needs a sent/received side at all: the mask carries no
     * color, so one precompute per (seed, width, height) covers every
     * bubble that could ever need it, on either side, in either theme.
     *
     * Builds straight into the SAME shared sAudioWaveformMaskCache that
     * getOrBuildAudioWaveformMask() reads from at bind/draw time — a hit
     * there is a single synchronized map lookup, so a message precomputed
     * here costs the UI thread nothing at all when it actually binds.
     *
     * SAFETY: the cache key includes the exact width/height, so a
     * mismatch (window resized/rotated between precompute and bind) is
     * simply a cache miss — draw() falls back to building fresh via
     * getOrBuildAudioWaveformMask() exactly as it always could. Worst
     * case is "no speedup for that one bubble," never wrong pixels —
     * identical guarantee to the text-layout cache.
     */
    /**
     * v1266 (#6/#7): THE waveform seed for a voice note. Adapter bind and off-thread precompute MUST use the same string,
     * otherwise the precomputed mask is keyed on a different seed and never hit (that was the case for every note that carries
     * a real recorded waveform: bind used "w|<wave>", precompute used the URL -> first draw built the mask on the main thread).
     */
    public static String voiceSeedFor(@Nullable String wave, @Nullable String url, @Nullable String messageId, @Nullable String id) {
        if (com.callx.app.utils.VoiceWave.isValid(wave)) return com.callx.app.utils.VoiceWave.SEED_PREFIX + wave;
        if (url != null && !url.isEmpty()) return url;
        return messageId != null ? messageId : id;
    }

    public static void precomputeAudioWaveformBitmapsIfPossible(@Nullable String seed) {
        int w = sLastKnownAudioWaveformWidthPx;
        int h = sLastKnownAudioWaveformHeightPx;
        if (w <= 0 || h <= 0) return; // no real audio bubble measured yet this session
        float[] levels = generateAudioLevels(seed, AUDIO_BAR_COUNT);
        getOrBuildAudioWaveformMask(seed != null ? seed : "", levels, w, h);
    }

    /**
     * Arms (or updates) the manual download gate over a single-image bubble —
     * mirrors the legacy fl_download_overlay/pb_download_spinner treatment
     * for a RECEIVED "image" not yet cached locally. Call once right after
     * bindMedia() for a message that still needs downloading; skip entirely
     * (or call clearMediaDownloadGate()) for sent/already-cached images.
     *
     * @param downloading true once the download is actually in flight (shows
     *                     the spinner/percentage ring); false for the idle
     *                     "tap to download" pill state.
     * @param progressPercent 0-100 for a live percentage, or -1 for an
     *                        indeterminate spinner (e.g. before the first
     *                        progress callback, or while only fetching size).
     * @param idleLabel text shown next to the idle icon (e.g. a file-size
     *                  string or "Photo"/"Tap to retry"); ignored while downloading.
     */
    public void setMediaDownloadGate(boolean downloading, int progressPercent, @Nullable String idleLabel) {
        // v857: the adapter's auto/tap download paths call this on EVERY onProgress tick. When the gate is
        // already an in-flight plain download (not upload / retry / waiting / idle label), a tick is only a
        // percentage change -> route to the live-pill path (rect redraw) instead of a full re-record.
        // Transitions (idle->downloading, indeterminate, upload, retry) still take the full path below.
        if (downloading && progressPercent >= 0 && idleLabel == null
                && mediaGated && mediaDownloading
                && !mediaGateRetry && !mediaGateWaiting && !mediaIsUpload
                && mediaDownloadLabel.isEmpty()) {
            setMediaDownloadProgress(progressPercent);
            return;
        }
        final boolean wasGatedBefore = mediaGated;
        this.mediaGated = true;
        this.mediaDownloading = downloading;
        this.mediaDownloadProgress = progressPercent;
        this.mediaDownloadLabel = idleLabel != null ? idleLabel : "";
        this.mediaGateRetry = false;
        this.mediaGateWaiting = false;
        resetUploadGateExtras();
        this.mediaDisplayProgress = progressPercent;
        this.mediaUploadCancelable = false; // re-armed by setMediaUploadCancelable() right after, for uploads only
        invalidateGateTransition(wasGatedBefore);
    }

    /**
     * v877: a gate state change (idle pill / spinner / retry / clear) only touches LIVE content on a
     * captionless, voice-less single media bubble — the scrim, pill, play glyph and the footer strip's
     * pending-clock tick are all drawn from the overlay layer. So: dirty-rect only, NO re-record of the
     * cached node. A captioned / voice-strip bubble still has static content that depends on the gate
     * (caption row hidden while gated), so it keeps the full re-record. Before first layout: full.
     */
    private void invalidateGateTransition(boolean wasGated) {
        // v878: a CAPTIONED bubble's static content depends on the gate only through the boolean
        // mediaGated (caption row + footer are skipped while gated). When that boolean is unchanged
        // (idle <-> downloading <-> retry <-> waiting, label change) nothing static differs: the scrim,
        // pill and play glyph are all live, so a media-rect redraw is enough — no re-record.
        // Gated <-> clear still changes the static caption row, so that stays a full re-record.
        final boolean captionedGateStable = mediaHasCaption && !hasVoiceStrip() && textLayout != null
                && wasGated == mediaGated && !mediaRect.isEmpty();
        if (!captionedGateStable && (mediaRect.isEmpty() || mediaHasCaption || hasVoiceStrip())) {
            this.staticPictureDirty = true;
            invalidate();
            return;
        }
        float bottom = mediaRect.bottom;
        mediaDownloadDirtyRect.set((int) mediaRect.left, (int) mediaRect.top,
                (int) Math.ceil(mediaRect.right), (int) Math.ceil(bottom));
        invalidate(mediaDownloadDirtyRect);
    }

    /**
     * v877: the plain idle pill's label changed (remote file size resolved after bind). The label is
     * drawn live, so this is a rect redraw — never a re-record. Returns false when the gate is not
     * the plain idle pill (caller falls back to {@link #setMediaDownloadGate}).
     */
    public boolean setMediaDownloadIdleLabel(@Nullable String label) {
        if (!mediaGated || mediaDownloading || mediaGateRetry || mediaGateWaiting || mediaIsUpload) return false;
        final String l = label != null ? label : "";
        if (l.equals(mediaDownloadLabel)) return true;
        this.mediaDownloadLabel = l;
        invalidateMediaDownloadRegion();
        return true;
    }

    /** Idle gate showing a retry icon + label (failed upload / failed download); tap fires onMediaDownloadClick(). */
    public void setMediaDownloadGateRetry(@Nullable String label) {
        setMediaDownloadGate(false, Integer.MIN_VALUE, label);
        this.mediaGateRetry = true;
    }

    /**
     * Upload is queued but the device is offline: static clock pill (no spinner, so no endless animation
     * while offline). Arm {@link #setMediaUploadCancelable} right after so a tap cancels the queued upload.
     */
    public void setMediaWaitingForNetwork(@Nullable String label) {
        setMediaDownloadGate(false, -1, label);
        this.mediaGateWaiting = true;
        this.mediaIsUpload = true;
        refreshGateA11y();
    }

    /** Failed upload (SENT media): retry pill; unlike a failed download it is announced as an upload failure. */
    public void setMediaUploadFailedGate(@Nullable String label) {
        setMediaDownloadGateRetry(label);
        this.mediaIsUpload = true;
        refreshGateA11y();
    }

    /** Stage ("Compressing…") and size text for the live upload pill; call after each gate/progress update. */
    public void setMediaUploadDetail(int stage, @Nullable String sizeText) {
        String st = sizeText != null ? sizeText : "";
        if (mediaIsUpload && mediaUploadStage == stage && mediaUploadSizeText.equals(st)) return;
        this.mediaIsUpload = true;
        this.mediaUploadStage = stage;
        this.mediaUploadSizeText = st;
        invalidateMediaDownloadRegion(); // v853: label is in the live pill
        refreshGateA11y();
    }

    private void resetUploadGateExtras() {
        if (mediaProgressAnimator != null) { mediaProgressAnimator.cancel(); mediaProgressAnimator = null; }
        mediaIsUpload = false;
        mediaUploadStage = 0;
        mediaUploadSizeText = "";
        mediaDisplayProgress = -1f;
        mediaGateA11yBucket = -1;
        if (mediaGateA11y != null) { mediaGateA11y = null; setContentDescription(null); }
    }

    /** Glide the drawn percentage to the new value (small steps / first value are applied directly). */
    private void animateMediaProgressTo(int target) {
        if (mediaProgressAnimator != null) { mediaProgressAnimator.cancel(); mediaProgressAnimator = null; }
        if (target < 0 || mediaDisplayProgress < 0f || target - mediaDisplayProgress < 2f || !isAttachedToWindow()) {
            mediaDisplayProgress = target;
            return;
        }
        final android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(mediaDisplayProgress, target);
        va.setDuration(160L);
        va.setInterpolator(new android.view.animation.LinearInterpolator());
        va.addUpdateListener(a -> {
            if (!mediaDownloading || !isAttachedToWindow()) { a.cancel(); return; }
            mediaDisplayProgress = (float) a.getAnimatedValue();
            invalidateMediaDownloadRegion(); // v853: pill is live — rect only
        });
        mediaProgressAnimator = va;
        va.start();
    }

    /** Pill text for an upload: "Compressing 34%" / "45% · 5.4 MB / 12 MB"; falls back to the plain "NN%" when it won't fit. */
    String uploadProgressLabel(String baseLabel, float fixedW) {
        if (!mediaIsUpload || !mediaDownloading) return baseLabel;
        int p = mediaDownloadProgress >= 0 ? Math.max(0, Math.min(100, Math.round(mediaDisplayProgress))) : -1;
        android.content.Context c = getContext();
        String full;
        if (mediaUploadStage == com.callx.app.conversation.MediaUploadProgressTracker.STAGE_COMPRESS) {
            full = p >= 0 ? c.getString(com.callx.app.chat.R.string.media_gate_compressing, p)
                          : c.getString(com.callx.app.chat.R.string.media_gate_compressing_indeterminate);
        } else if (p >= 0 && !mediaUploadSizeText.isEmpty()) {
            full = p + "% · " + mediaUploadSizeText;
        } else {
            return baseLabel;
        }
        float maxW = mediaRect.width() * 0.9f - fixedW;
        return mediaGatePillTextPaint.measureText(full) <= maxW ? full : baseLabel;
    }

    /** Screen-reader text for the upload gate (the canvas is otherwise opaque to TalkBack). Milestones are announced. */
    private void refreshGateA11y() {
        if (isPoll || !mediaIsUpload || !mediaGated) return;
        android.content.Context c = getContext();
        String d;
        int bucket;
        if (mediaDownloading) {
            int p = mediaDownloadProgress >= 0 ? Math.max(0, Math.min(100, mediaDownloadProgress)) : -1;
            if (p < 0) d = c.getString(com.callx.app.chat.R.string.a11y_upload_preparing);
            else if (mediaUploadStage == com.callx.app.conversation.MediaUploadProgressTracker.STAGE_COMPRESS)
                d = c.getString(com.callx.app.chat.R.string.a11y_upload_compressing, p);
            else d = c.getString(com.callx.app.chat.R.string.a11y_upload_progress, p);
            bucket = p < 0 ? -1 : p / 25;   // announce at 0/25/50/75/100
        } else if (mediaGateWaiting) {
            d = c.getString(com.callx.app.chat.R.string.a11y_upload_waiting);
            bucket = 100;
        } else if (mediaGateRetry) {
            d = c.getString(com.callx.app.chat.R.string.a11y_upload_failed);
            bucket = 101;
        } else {
            return;
        }
        if (!d.equals(mediaGateA11y)) {
            mediaGateA11y = d;
            setContentDescription(d);
        }
        if (bucket != mediaGateA11yBucket) {
            mediaGateA11yBucket = bucket;
            if (bucket >= 0) announceForAccessibility(d);
        }
    }

    /** Hit area of the gate pill, grown to at least 48dp so the cancel X is comfortable to tap. */
    private boolean hitsGatePill(float x, float y) {
        float slop = 8f * density, minHalf = 24f * density;
        float cx = mediaGatePillRect.centerX(), cy = mediaGatePillRect.centerY();
        float l = Math.min(mediaGatePillRect.left - slop, cx - minHalf);
        float r = Math.max(mediaGatePillRect.right + slop, cx + minHalf);
        float t = Math.min(mediaGatePillRect.top - slop, cy - minHalf);
        float b = Math.max(mediaGatePillRect.bottom + slop, cy + minHalf);
        return l <= x && x <= r && t <= y && y <= b;
    }

    /** Uploading gate only: draws an X in the progress ring; tapping the pill fires onMediaCancelClick(). */
    public void setMediaUploadCancelable(boolean cancelable) {
        if (this.mediaUploadCancelable == cancelable) return;
        this.mediaUploadCancelable = cancelable;
        invalidateMediaDownloadRegion(); // v853: cancel X is in the live pill
    }

    /** Updates just the live percentage while a download is already in flight (call on every onProgress tick). */
    public void setMediaDownloadProgress(int progressPercent) {
        final boolean wasGated = mediaGated;
        this.mediaGated = true;
        this.mediaDownloading = true;
        this.mediaGateWaiting = false;
        this.mediaDownloadProgress = progressPercent;
        animateMediaProgressTo(progressPercent);
        if (!wasGated) { invalidateGateTransition(false); return; } // v877: scrim is live -> rect only (captionless)
        // onDraw's mediaDownloadActive bypass keeps the outer full-bubble
        // cache out of the picture for the whole download, so a dirty-rect
        // invalidate here is safe: no stale-cache replay risk, just a
        // smaller window repaint per tick instead of the whole bubble.
        invalidateMediaDownloadRegion();
    }

    /** Dismisses the gate entirely — call once the real bitmap has been supplied via setMediaBitmap(). */
    public void clearMediaDownloadGate() {
        // v861: already fully clear (no gate, no upload extras, no animator, no a11y delegate) -> nothing to
        // reset and nothing to re-record. Any leftover state falls through to the full path below.
        if (!mediaGated && !mediaDownloading && !mediaGateRetry && !mediaGateWaiting && !mediaIsUpload
                && mediaUploadStage == 0 && mediaUploadSizeText.isEmpty() && mediaProgressAnimator == null
                && mediaDownloadProgress == -1 && mediaDisplayProgress < 0f && !mediaUploadCancelable
                && mediaGateA11y == null) {
            return;
        }
        final boolean wasGatedBeforeClear = mediaGated;
        this.mediaGated = false;
        this.mediaDownloading = false;
        this.mediaDownloadProgress = -1;
        this.mediaGateRetry = false;
        this.mediaGateWaiting = false;
        resetUploadGateExtras();
        this.mediaUploadCancelable = false;
        invalidateGateTransition(wasGatedBeforeClear);
        refreshGateA11y();
    }

    /**
     * Bind this view to a SENT multi-image/video group (matches ll_media_group
     * + MediaGroupLayoutHelper's 1/2/3/4/5-9/10+ grid rules). Pass bitmap=null
     * per-cell placeholders first (thumbnails still loading); call
     * setMediaGroupBitmap(index, bitmap) as each Glide load finishes.
     *
     * Deliberately conservative like bindMedia(): only image/video cells, no
     * per-item captions, no manual-download gate — see isCanvasEligible() in
     * MessagePagingAdapter for exactly what qualifies.
     */
    public void bindMediaGroup(java.util.List<GridItem> items, int totalCount, @Nullable String caption, String timeText,
                                boolean isSent, boolean isRead, boolean isDelivered) {
        isFileBubble = false;   // v1284
        // v1056: identical rebind (scroll back / tick payload refresh / same row re-bound) on an already-recorded
        // album: nothing visible changed, so keep the decoded cell bitmaps + gate state, don't reset flags and
        // don't invalidate() (which would discard the cached RenderNode and re-record every cell).
        // Signature: cell content, caption, time, sent/read/delivered, theme epoch, text colour (+ not dirty).
        {
            final java.util.List<GridItem> newItems = items != null ? items : java.util.Collections.<GridItem>emptyList();
            final int newTotal = Math.max(totalCount, newItems.size()); // v1513: items holds only the visible cells
            final int newVisible = Math.min(newTotal, GROUP_MAX_VISIBLE);
            if (isMediaGroup && !fullBubbleDirty && !staticPictureDirty
                    && groupVisibleCount == newVisible && groupBitmaps.length == newVisible
                    && groupRemaining == newTotal - GROUP_MAX_VISIBLE
                    && sent == isSent
                    && boundEpoch == (isSent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv)
                    && (caption != null ? caption : "").equals(messageText)
                    && (timeText != null ? timeText : "").equals(footerTimeText)
                    && textPaint.getColor() == themeTextColor(getContext(), isSent)
                    && sameGroupItems(newItems, newVisible)) {
                this.groupItems = newItems; // equal content -> adopt the caller's list so the next compare is an identity hit
                groupLastBindIdentical = true;
                // v1059: a read/delivered flip on an otherwise identical album is a live-strip dirty-rect redraw only
                // (same as single media's setDeliveryStatus path) — never a re-record of the grid.
                if (read != isRead || delivered != isDelivered) setDeliveryStatus(isRead, isDelivered);
                if (requestLayoutIfSizeChanged()) {
                    groupCaptionLayout = null; // recomputed in onMeasure
                    invalidate();
                }
                return;
            }
        }
        groupLastBindIdentical = false;
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = true;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.videoDuration = null;
        this.hasLinkPreview = false; // link-preview card is text-mode-only; a stale flag from a recycled view must not leak in here
        this.groupItems = items != null ? items : java.util.Collections.emptyList();
        final int total = Math.max(totalCount, this.groupItems.size()); // v1513: real album size drives "+N"
        this.groupVisibleCount = Math.min(total, GROUP_MAX_VISIBLE);
        this.groupRemaining = total - GROUP_MAX_VISIBLE; // used only if > 0
        // v1056: reuse the bitmap array when the cell count matches (nulled in place) instead of a fresh allocation.
        if (this.groupBitmaps.length == groupVisibleCount) java.util.Arrays.fill(this.groupBitmaps, null);
        else this.groupBitmaps = new Bitmap[groupVisibleCount];
        for (int gi = 0; gi < groupVisibleCount; gi++) {
            groupAspects[gi] = MediaGroupLayout.normalize(this.groupItems.get(gi).aspect);
        }
        groupBaseDensity = groupWideDensity = -1f;   // new cells -> both cached grids are stale
        // Gate state is cleared here and only re-armed by an explicit
        // setGroupDownloadGate() call right after bind — for SENT groups
        // (or a RECEIVED group with nothing left to fetch) that call is
        // simply never made / made with an all-false array, so the gate
        // stays inert instead of showing a stale pill from a recycled view.
        this.groupGateActive = false;
        this.groupGatePendingCount = 0;
        this.groupGatePendingSizeText = null;
        // v1056: the view owns these arrays (setters replace them with their own fresh ones, never share the
        // caller's), so a same-size bind clears them in place instead of allocating four new arrays.
        if (this.groupCellPending.length == groupVisibleCount && this.groupCellDownloading.length == groupVisibleCount
                && this.groupCellProgress.length == groupVisibleCount && this.groupCellFailed.length == groupVisibleCount) {
            java.util.Arrays.fill(this.groupCellPending, false);
            java.util.Arrays.fill(this.groupCellDownloading, false);
            java.util.Arrays.fill(this.groupCellFailed, false);
        } else {
            this.groupCellPending = new boolean[groupVisibleCount];
            this.groupCellDownloading = new boolean[groupVisibleCount];
            this.groupCellProgress = new int[groupVisibleCount];
            this.groupCellFailed = new boolean[groupVisibleCount];
        }
        java.util.Arrays.fill(this.groupCellProgress, -1);
        this.groupHasCaption = caption != null && !caption.isEmpty();
        this.messageText = groupHasCaption ? caption : "";
        this.messageTextSpanned = formatBody(this.messageText);
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent = isSent;
        this.read = isRead;
        this.delivered = isDelivered;

        Context ctx = getContext();
        textPaint.setColor(themeTextColor(ctx, sent));
        applyFooterColor();
        tickPaint.setColor(ChatThemeManager.getTickColor(read));

        // v39: same fix as bindMedia() — group-grid cells used to get a
        // hardcoded Color.DKGRAY placeholder set once in the constructor
        // (never theme-aware) and had NO border paint at all, so the grid
        // never picked up the v35 light/dark hairline+placeholder fix.
        // Resolved fresh per bind (one isDarkMode() check), no per-frame cost.
        boolean darkMode = ChatThemeManager.isDarkMode(ctx);
        groupCellBgPaint.setColor(darkMode ? MEDIA_PLACEHOLDER_COLOR_DARK : MEDIA_PLACEHOLDER_COLOR_LIGHT);
        groupCellBorderPaint.setColor(darkMode ? MEDIA_BORDER_COLOR_DARK : MEDIA_BORDER_COLOR_LIGHT);

        bubbleDrawable = sharedBubbleDrawable(ctx, sent, false, density);
        resolveReplyColors(ctx);

        textLayout = null; // not read in media-group mode, safe to clear unconditionally
        if (requestLayoutIfSizeChanged()) {
            groupCaptionLayout = null; // recomputed in onMeasure
        }
        staticPictureDirty = true;
        invalidate();
    }

    /** Swap in a decoded per-cell thumbnail once its Glide load finishes — no re-measure needed. */
    // v1358: "@name" strings are shared (a chat has a handful of reel owners) - no per-bind concat.
    private static final android.util.LruCache<String, String> AT_USERNAME_CACHE = new android.util.LruCache<>(256);
    private static String atUsername(String username) {
        String v = AT_USERNAME_CACHE.get(username);
        if (v == null) { v = "@" + username; AT_USERNAME_CACHE.put(username, v); }
        return v;
    }

    /**
     * Bind this view to a "reel_share"/"reel_link" message — mirrors
     * layout_msg_reel_share.xml exactly: a bubbleless 165×293dp (9:16) card (no
     * chat-bubble background at all, unlike every other mode this view
     * supports), with a header (avatar+username) over a top gradient, a
     * centered play glyph, and a caption + "⬡ Reels" label over a bottom
     * gradient. Pass bitmaps=null if not yet decoded — setReelShareThumbBitmap/
     * setReelShareAvatarBitmap swap them in later (Glide callbacks) without a
     * full rebind, same precedent as setMediaBitmap(). username is the raw
     * handle without "@" (this method adds it); pass null/empty to fall back
     * to REEL_DEFAULT_USERNAME, same as the legacy ViewHolder path.
     */
    public void bindReelShare(@Nullable Bitmap thumb, @Nullable Bitmap avatar,
                               @Nullable String username, @Nullable String caption,
                               String timeText, boolean isSent, boolean isRead, boolean isDelivered) {
        isFileBubble = false;   // v1284
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = true;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.videoDuration = null;
        this.hasLinkPreview = false; // link-preview card is text-mode-only; a stale flag from a recycled view must not leak in here
        this.reelThumbBitmap = thumb;
        this.reelAvatarBitmap = avatar;
        this.reelUsername = (username != null && !username.isEmpty()) ? atUsername(username) : REEL_DEFAULT_USERNAME;
        this.reelCaptionText = caption != null ? caption : "";
        this.reelHasCaption = !this.reelCaptionText.isEmpty();
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent = isSent;
        this.read = isRead;
        this.delivered = isDelivered;
        // Reel cards never show the manual single-media download gate —
        // full-res video streams directly once tapped, same precedent as
        // video cells inside a media group never gating.
        this.mediaGated = false;
        this.mediaDownloading = false;

        Context ctx = getContext();
        tickPaint.setColor(ChatThemeManager.getTickColor(read));

        // Reel-share now sits inside a normal chat bubble (same cache
        // scheme as the text/media bind methods) instead of floating
        // bubbleless. Uses the same sharper MEDIA_TAIL_RADIUS_DP corner as
        // bindMedia() (bit 2 in the cache key, same as there) so the thin
        // frame reads identically to an image/video bubble.
        bubbleDrawable = sharedBubbleDrawable(ctx, sent, true, density);

        if (requestLayoutIfSizeChanged()) {
            reelCaptionLayout = null; // recomputed in onMeasure
        }
        invalidate();
    }

    /** Swap in a decoded reel-thumbnail Bitmap once Glide finishes — no re-measure needed, same fixed card size. */
    public void setReelShareThumbBitmap(@Nullable Bitmap bitmap) {
        if (this.reelThumbBitmap == bitmap) return; // v856: same instance -> no re-record
        this.reelThumbBitmap = bitmap;
        if (trySwapCardFast()) return;   // v894: re-record only the card child node
        invalidate();
    }

    /** Swap in a decoded reel-owner avatar Bitmap once Glide (or the Firebase fallback) resolves it. */
    public void setReelShareAvatarBitmap(@Nullable Bitmap bitmap) {
        if (this.reelAvatarBitmap == bitmap) return; // v856: same instance -> no re-record
        this.reelAvatarBitmap = bitmap;
        if (trySwapCardFast()) return;   // v894: re-record only the card child node
        invalidate();
    }

    /**
     * Updates the username shown in the header — mirrors the legacy path's
     * async Firebase "reels/{id}" fallback resolving a username after the
     * initial bind. No-op for null/empty (keeps whatever's already shown).
     */
    public void setReelShareUsername(@Nullable String username) {
        if (username != null && !username.isEmpty()) {
            final String next = atUsername(username);
            if (next.equals(this.reelUsername)) return; // v856
            this.reelUsername = next;
            if (trySwapCardFast()) return;   // v894
            invalidate();
        }
    }

    /**
     * Updates the caption shown in the bottom overlay — mirrors the legacy
     * path's async Firebase fallback resolving a caption after the initial
     * bind. Only applies if this bind didn't already have one (matches the
     * legacy tv_reelShareCaption's "only fill in if still empty" guard).
     */
    public void setReelShareCaption(@Nullable String caption) {
        if (caption != null && !caption.isEmpty() && !reelHasCaption) {
            this.reelCaptionText = caption;
            this.reelHasCaption = true;
            if (requestLayoutIfSizeChanged()) {
                reelCaptionLayout = null; // recomputed in onMeasure
            }
            invalidate();
        }
    }

    /**
     * Binds a contact-share card — mirrors item_msg_contact.xml exactly:
     * a bubbleless 165dp-wide card, avatar + name/phone on a dark top
     * section, and a "View Contact" action row below. No timestamp/tick
     * footer (the legacy layout has none for this type), no caption, no
     * reply-preview interplay beyond the usual reply strip above it.
     *
     * @param avatar  decoded contact photo (contactPhotoUrl), or null for
     *                the placeholder ic_person glyph — pass a fresh
     *                Bitmap via setContactAvatarBitmap() once Glide
     *                resolves it, same async pattern as bindMedia().
     */
    public void bindContact(@Nullable Bitmap avatar, @Nullable String name, @Nullable String phone,
                             boolean isSent, String timeText, boolean isRead, boolean isDelivered) {
        bindContactCard(avatar, name, phone, isSent, false, CONTACT_BUTTON_TEXT, "",
                timeText, isRead, isDelivered);
    }

    /** Group/channel invite card. */
    public void bindInvite(@Nullable Bitmap avatar, @Nullable String name, @Nullable String subtitle,
                           boolean isSent, @NonNull String buttonLabel, boolean isChannel,
                           String timeText, boolean isRead, boolean isDelivered) {
        bindContactCard(avatar, name, subtitle, isSent, true, buttonLabel,
                isChannel ? "\uD83D\uDCE2" : "\uD83D\uDC65", timeText, isRead, isDelivered);
    }

    private void bindContactCard(@Nullable Bitmap avatar, @Nullable String name, @Nullable String phone,
                                 boolean isSent, boolean invite, @NonNull String buttonLabel,
                                 @NonNull String glyph, String timeText, boolean isRead,
                                 boolean isDelivered) {
        final String newName = (name != null && !name.isEmpty()) ? name : CONTACT_DEFAULT_NAME;
        final String newPhone = phone != null ? phone : "";
        final String newTime = timeText != null ? timeText : "";
        // v1672: identical rebind of the same card -> no invalidate(). Compared before the fields are overwritten.
        final boolean sameData = isContact && isInviteCard == invite && sent == isSent
                && contactAvatarBitmap == avatar && read == isRead && delivered == isDelivered
                && newName.equals(contactName) && newPhone.equals(contactPhone)
                && buttonLabel.equals(contactButtonText) && glyph.equals(invitePlaceholderGlyph)
                && newTime.equals(footerTimeText);
        final int oldBg = contactCardBgPaint.getColor();
        final int oldText = contactNamePaint.getColor();
        isFileBubble = false;   // v1284
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = true;
        // Set before requestLayoutIfSizeChanged(): the two variants differ in size.
        this.isInviteCard = invite;
        this.invitePlaceholderGlyph = glyph;
        contactNamePaint.setTextSize((invite ? INVITE_NAME_TEXT_SP : CONTACT_NAME_TEXT_SP) * density);
        contactPhonePaint.setTextSize((invite ? INVITE_SUB_TEXT_SP : CONTACT_PHONE_TEXT_SP) * density);
        contactButtonTextPaint.setTextSize((invite ? INVITE_BUTTON_TEXT_SP : CONTACT_BUTTON_TEXT_SP) * density);
        contactButtonTextPaint.setTextAlign(Paint.Align.LEFT); // v1671: time + tick share this row
        this.isLocation = false;
        this.isPoll = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.hasLinkPreview = false; // stale flag from a recycled view must not leak in here
        this.mediaGated = false;
        this.mediaDownloading = false;
        this.contactAvatarBitmap = avatar;
        this.contactName = newName;
        this.contactPhone = newPhone;
        this.contactButtonText = buttonLabel;
        this.sent = isSent;
        // v1672: time + tick were never bound here, so a recycled view kept the previous row's values.
        this.footerTimeText = newTime;
        this.read = isRead;
        this.delivered = isDelivered;
        tickPaint.setColor(ChatThemeManager.getTickColor(isRead));
        applyContactCardColors();

        final boolean relayout = requestLayoutIfSizeChanged();
        // Theme change -> colours differ -> repaint.
        if (!sameData || relayout || oldBg != contactCardBgPaint.getColor()
                || oldText != contactNamePaint.getColor()) {
            invalidate();
        }
    }

    /** Swap in a decoded contact-photo Bitmap once Glide finishes — no re-measure needed, same fixed card size. */
    public void setContactAvatarBitmap(@Nullable Bitmap bitmap) {
        if (this.contactAvatarBitmap == bitmap) return; // v856: same instance -> no re-record
        this.contactAvatarBitmap = bitmap;
        if (trySwapCardFast()) return;   // v894: re-record only the card child node
        invalidate();
    }

    /**
     * Binds a location-share card — mirrors item_msg_location.xml exactly:
     * a bubbleless 165dp-wide card (same shape family as bindContact()),
     * a purple map-thumbnail header, a translucent purple address strip
     * (up to 2 lines), and an "Open in Maps" action row. No timestamp/
     * tick footer (the legacy layout has none for this type), no caption,
     * no reply-preview interplay beyond the usual reply strip above it.
     *
     * @param mapThumb decoded Google Static Maps bitmap, or null to draw
     *                 the placeholder pin on the plain purple header —
     *                 pass a fresh Bitmap via setLocationMapBitmap() once
     *                 Glide resolves it (only when a Maps API key is
     *                 configured, same as ChatLocationShareController.
     *                 bindBubble's ivMap.setImageResource() fallback),
     *                 same async pattern as bindContact()/bindMedia().
     * @param address  formatted address string, or a "lat, lng" fallback —
     *                 caller does the same formatting
     *                 ChatLocationShareController.bindBubble() does.
     */
    /**
     * Binds one of the 3 "View Once" (Feature 13) bubble variants — mirrors
     * item_view_once_bubble.xml (VIEW_ONCE_RECEIVED), item_view_once_sent_waiting.xml
     * (VIEW_ONCE_WAITING), and item_view_once_expired.xml (VIEW_ONCE_EXPIRED). Reuses
     * the standard chat-bubble background shape (rounded rect) but with its own
     * per-variant solid colour instead of the sent/received theme colour, so it does
     * NOT go through sharedBubbleDrawable()/bubbleDrawable at all — drawViewOnce()
     * paints its own background directly, same precedent as the contact/location cards.
     *
     * @param variant       one of VIEW_ONCE_RECEIVED / VIEW_ONCE_WAITING / VIEW_ONCE_EXPIRED
     * @param sublabel      only used for VIEW_ONCE_RECEIVED — the media-type hint under "View Once"
     * @param expiredLabel  only used for VIEW_ONCE_EXPIRED — "Opened" / "Expired" / "Removed"
     * @param openedAtText  only used for VIEW_ONCE_EXPIRED — e.g. "Opened · 3:45 PM"; pass null/empty when not shown
     * @param showOpenedAt  only used for VIEW_ONCE_EXPIRED — whether the openedAtText line is visible (sender + normal "Opened" state only)
     * @param isSent        VIEW_ONCE_WAITING is always sent-side (right-aligned, 200dp); RECEIVED/EXPIRED are always received-side (left-aligned)
     */
    public void bindViewOnce(int variant, @Nullable String sublabel, @Nullable String expiredLabel,
                              @Nullable String openedAtText, boolean showOpenedAt,
                              String timeText, boolean isSent) {
        // v871: identical rebind (chat open / scroll back / tick payload refresh) on an already-recorded
        // view-once card: nothing visible changed, so don't reset flags or invalidate() (which marks the
        // cached node dirty and forces a re-record). Colours are fixed per variant -> no theme check needed.
        {
            final String sub = sublabel != null ? sublabel : "";
            final String exp = (expiredLabel != null && !expiredLabel.isEmpty()) ? expiredLabel : "Opened";
            final String opened = openedAtText != null ? openedAtText : "";
            final String time = timeText != null ? timeText : "";
            if (isViewOnce && !fullBubbleDirty && !staticPictureDirty
                    && viewOnceVariant == variant
                    && viewOnceShowOpenedAt == showOpenedAt
                    && sent == isSent
                    && viewOnceSublabel.equals(sub)
                    && viewOnceExpiredLabel.equals(exp)
                    && viewOnceOpenedAtText.equals(opened)
                    && footerTimeText.equals(time)) {
                if (requestLayoutIfSizeChanged()) invalidate();
                return;
            }
        }
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isGifBubble = false;
        this.isStickerBubble = false;
        this.isFileBubble = false;
        this.hasLinkPreview = false;
        this.mediaGated = false;
        this.mediaDownloading = false;
        this.isViewOnce = true;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.viewOnceVariant = variant;
        this.viewOnceSublabel = sublabel != null ? sublabel : "";
        this.viewOnceExpiredLabel = (expiredLabel != null && !expiredLabel.isEmpty()) ? expiredLabel : "Opened";
        this.viewOnceOpenedAtText = openedAtText != null ? openedAtText : "";
        this.viewOnceShowOpenedAt = showOpenedAt;
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent = isSent;

        requestLayoutIfSizeChanged();
        invalidate();
    }

    /**
     * Binds a "watched your reel" (isReel=true) or "seen your status" (isReel=false)
     * system bubble — mirrors item_reel_seen_bubble.xml / item_status_seen_bubble.xml.
     * These always render on the "received" (left) side, never sent. Pass avatar/thumb
     * as null if not yet decoded — setSeenAvatarBitmap()/setSeenThumbBitmap() swap them
     * in later (Glide callbacks) without a full rebind, same precedent as bindReelShare.
     *
     * @param isReel      true = reel_seen bubble (🎬 clapperboard + play overlay), false = status_seen (👁 eye overlay)
     * @param hasThumb    whether a thumbnail URL exists at all — sizes the reserved thumb area upfront
     *                    (matches fl_reel_seen_thumb/fl_status_seen_thumb's GONE-until-loaded visibility)
     * @param senderName  optional sender name shown in groups; null/empty to hide (tv_..._name GONE)
     */
    public void bindSeenBubble(boolean isReel, @Nullable Bitmap avatar, @Nullable Bitmap thumb,
                                boolean hasThumb, @Nullable String senderName, String timeText,
                                @Nullable String labelOverride) {
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isGifBubble = false;
        this.isStickerBubble = false;
        this.isFileBubble = false;
        this.hasLinkPreview = false;
        this.mediaGated = false;
        this.mediaDownloading = false;
        this.isViewOnce = false;
        this.isSeenBubble = true;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.seenIsReel = isReel;
        this.seenAvatarBitmap = avatar;
        this.seenThumbBitmap = thumb;
        this.seenHasThumb = hasThumb;
        this.seenName = senderName != null ? senderName : "";
        this.seenHasName = !this.seenName.isEmpty();
        // Batched "Watched N of your reels" text (see ReelSeenTracker) — null
        // for status_seen and legacy/unbatched single-reel bubbles, which
        // keep the static SEEN_REEL_LABEL_TEXT/SEEN_STATUS_LABEL_TEXT drawn
        // by SeenBubbleRenderer.
        this.seenLabelOverride = (labelOverride != null && !labelOverride.isEmpty()) ? labelOverride : null;
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent = false;

        requestLayoutIfSizeChanged();
        invalidate();
    }

    /** Swap in a decoded avatar Bitmap once Glide finishes — no re-measure needed (bindSeenBubble only). */
    public void setSeenAvatarBitmap(@Nullable Bitmap bitmap) {
        if (this.seenAvatarBitmap == bitmap) return; // v856: same instance -> no re-record
        this.seenAvatarBitmap = bitmap;
        if (trySwapCardFast()) return;   // v894: re-record only the card child node
        invalidate();
    }

    /** Swap in a decoded reel/status thumbnail Bitmap once Glide finishes (bindSeenBubble only). */
    public void setSeenThumbBitmap(@Nullable Bitmap bitmap) {
        if (this.seenThumbBitmap == bitmap) return; // v856: same instance -> no re-record
        this.seenThumbBitmap = bitmap;
        if (trySwapCardFast()) return;   // v894: re-record only the card child node
        invalidate();
    }

    /**
     * Binds the "call log" system row — mirrors item_call_entry_bubble.xml:
     * a small rounded pill (icon + label + " • " dot + time, single row,
     * no reply/reactions/pinned/tick-footer) aligned to the caller's side.
     * Caller (adapter) computes the emoji/label text/color exactly as the
     * legacy bindCallEntryBubble() did — this method just measures/draws
     * whatever strings it's given.
     *
     * @param icon        "📞" or "📹"
     * @param label       e.g. "Audio call • 2:30" / "Missed video call"
     * @param labelColor  0xFFFFFFFF normally, red for missed/no-answer
     * @param timeText    formatted "h:mm a" timestamp
     * @param iAmCaller   true = pill aligns to the right (I placed the call)
     */
    public void bindCallEntry(@Nullable String icon, @Nullable String label,
                               int labelColor, @Nullable String timeText, boolean iAmCaller) {
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = false;
        this.isPoll = false;
        this.isGifBubble = false;
        this.isStickerBubble = false;
        this.isFileBubble = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.hasLinkPreview = false;
        this.mediaGated = false;
        this.mediaDownloading = false;
        this.isCallEntry = true;
        this.callEntryIcon = icon != null ? icon : "";
        this.callEntryLabel = label != null ? label : "";
        this.callEntryLabelColor = labelColor;
        this.callEntryTime = timeText != null ? timeText : "";
        this.sent = iAmCaller;

        requestLayoutIfSizeChanged();
        invalidate();
    }

    public void bindLocation(@Nullable Bitmap mapThumb, @Nullable String address, boolean isSent,
                             String timeText, boolean isRead, boolean isDelivered) {
        isFileBubble = false;   // v1284
        lastBindWasPlainText = false;
        this.isMedia = false;
        this.isMediaGroup = false;
        this.isReelShare = false;
        this.isVideoMedia = false;
        this.isAudio = false;
        this.isContact = false;
        this.isLocation = true;
        this.isPoll = false;
        this.isViewOnce = false;
        this.isSeenBubble = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.hasLinkPreview = false; // stale flag from a recycled view must not leak in here
        this.mediaGated = false;
        this.mediaDownloading = false;
        this.locationMapBitmap = mapThumb;
        this.locationAddress = (address != null && !address.isEmpty()) ? address : LOCATION_DEFAULT_ADDRESS;
        this.sent = isSent;
        // v1673: time + tick were never bound here, so a recycled view kept the previous row's values.
        this.footerTimeText = timeText != null ? timeText : "";
        this.read = isRead;
        this.delivered = isDelivered;
        tickPaint.setColor(ChatThemeManager.getTickColor(isRead));

        if (requestLayoutIfSizeChanged()) {
            locationAddressLayout = null; // recomputed in onMeasure
        }
        invalidate();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // GIF BUBBLE — bindGif / setGifBitmap / resetGif
    // Reuses the single-image layout path entirely (same 180dp slot, same
    // download-gate overlay) and adds a "GIF" badge pill in the top-start
    // corner of the thumbnail, matching WhatsApp/Telegram's GIF treatment.
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Binds a GIF message bubble. Delegates to bindMedia() for layout/draw;
     * sets isGifBubble so drawMedia() adds the "GIF" badge.
     */
    public void bindGif(@Nullable String gifUrl, String timeText, boolean isSent, boolean isRead, boolean isDelivered) {
        bindGif(gifUrl, timeText, isSent, isRead, isDelivered, 0f);
    }

    /** v983: known width/height ratio (Message.mediaWidth/Height) -> correct first measure, no placeholder relayout. */
    public void bindGif(@Nullable String gifUrl, String timeText, boolean isSent, boolean isRead, boolean isDelivered,
                        float knownAspectRatio) {
        lastBindWasPlainText = false;
        isGifBubble = true;
        isFileBubble = false;
        bindMedia(null, null, timeText != null ? timeText : "", isSent, isRead, isDelivered, gifUrl, knownAspectRatio);
    }

    /** Swaps in the decoded GIF first-frame bitmap. Same pattern as setMediaBitmap(). */
    public void setGifBitmap(@Nullable Bitmap bmp) {
        isGifBubble = true;
        setMediaBitmap(bmp);
    }

    /** Resets GIF state. Call from onViewRecycled(). */
    public void resetGif() {
        isGifBubble = false;
        clearMediaDownloadGate();
        setMediaBitmap(null);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // STICKER BUBBLE — bindSticker / setStickerBitmap / resetSticker
    // Reuses the exact same single-image layout path as bindGif() (same
    // 180dp slot, same download-gate overlay), minus the "GIF" badge pill —
    // MediaRenderer only draws that badge when isGifBubble is true, so a
    // sticker just falls through to a plain borderless-looking media tap
    // (onImageClick opens the full-size viewer, same as a photo).
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Binds a sticker message bubble. Delegates to bindMedia() for
     * layout/draw — no caption, no GIF badge.
     */
    public void bindSticker(@Nullable String stickerUrl, String timeText, boolean isSent, boolean isRead, boolean isDelivered) {
        lastBindWasPlainText = false;
        isStickerBubble = true;
        isGifBubble = false;
        isFileBubble = false;
        bindingSticker = true;   // bindMedia() reads this before sizing -> no extra relayout
        try {
            bindMedia(null, null, timeText != null ? timeText : "", isSent, isRead, isDelivered, stickerUrl, 0f);
        } finally {
            bindingSticker = false;
        }
    }

    /** Swaps in the decoded sticker bitmap. Same pattern as setGifBitmap(). */
    public void setStickerBitmap(@Nullable Bitmap bmp) {
        isStickerBubble = true;
        setMediaBitmap(bmp);
    }

    /** Resets sticker state. Call from onViewRecycled(). */
    public void resetSticker() {
        isStickerBubble = false;
        clearMediaDownloadGate();
        setMediaBitmap(null);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // FILE BUBBLE — bindFile / setFileDownloadState / setFileCached / clearFileBubble
    // Card-style bubble: left file-type icon circle, centre name+size row,
    // right download/open action button, standard footer below.
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Binds a file message bubble.
     *
     * @param fileName      Display file name, e.g. "report.pdf".
     * @param mimeType      MIME type string — drives icon color and label.
     * @param formattedSize Human-readable size, e.g. "12.4 MB". Pass "" if unknown.
     * @param isCached      True if the file is already on disk (shows Open icon ⬗).
     * @param isSent        True for outgoing bubbles.
     * @param isRead        True if read (double-blue tick).
     * @param isDelivered   True if delivered but unread (double-grey tick).
     */
    public void bindFile(@Nullable String fileName, @Nullable String mimeType,
                         @Nullable String formattedSize, boolean isCached, @Nullable String timeText,
                         boolean isSent, boolean isRead, boolean isDelivered) {
        lastBindWasPlainText = false;
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_BIND);
        final String newName = (fileName != null && !fileName.isEmpty()) ? fileName : "File";
        final String newTime = timeText != null ? timeText : "";
        final boolean hasSize = formattedSize != null && !formattedSize.isEmpty();
        // v1284: identical in-place rebind of an already-recorded card -> keep the RenderNode.
        // Never while downloading: the bind token changed, so the old progress callback no longer reaches us.
        if (isFileBubble && !fileIsDownloading && !fullBubbleDirty
                && sent == isSent && read == isRead && delivered == isDelivered && fileIsCached == isCached
                && boundEpoch == (isSent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv)
                && newName.equals(fileNameText) && newTime.equals(footerTimeText)
                && fileSizeMimeText.equals(hasSize ? formattedSize : FileTypeIcons.label(fileKind))
                && fileTextEpoch == (isSent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv)) {   // v1346: per-side epoch (same one as boundEpoch)
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_BIND_SKIP);
            if (requestLayoutIfSizeChanged()) invalidate();
            return;
        }
        this.isMedia        = false;
        this.isMediaGroup   = false;
        this.isReelShare    = false;
        this.isVideoMedia   = false;
        this.isAudio        = false;
        this.isContact      = false;
        this.isLocation     = false;
        this.isPoll         = false;
        this.isViewOnce     = false;
        this.isSeenBubble   = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.isGifBubble    = false;
        this.isStickerBubble    = false;
        if (fileBubbleRenderer == null) fileBubbleRenderer = new FileBubbleRenderer(this);
        this.isFileBubble   = true;
        this.hasLinkPreview = false;
        this.mediaGated     = false;
        this.mediaDownloading = false;

        this.fileIsCached        = isCached;
        this.fileIsDownloading   = false;
        this.fileDownloadPercent = 0;
        this.fileNameText        = newName;
        this.fileKind            = FileTypeIcons.kindOf(this.fileNameText, mimeType);
        this.fileIconColor       = FileTypeIcons.color(fileKind);
        // v1283: size only (the badge already says the type); no size -> the kind label
        this.fileSizeMimeText    = hasSize ? formattedSize : FileTypeIcons.label(fileKind);
        FileTypeIcons.prewarmAsync(density, Math.round(FILE_ACTION_COL_DP * 0.76f * density));
        FileTypeIcons.ensureKindAsync(fileKind, density);   // v1294: lazy per-kind bake (no-op once baked)

        this.sent        = isSent;
        this.read        = isRead;
        this.delivered   = isDelivered;
        this.footerTimeText = newTime;   // v1284: was "" -> file bubbles showed no time

        Context ctx = getContext();
        this.fileTextEpoch = isSent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv;   // v1346
        this.fileTextColor = themeTextColor(ctx, sent);
        // v1292: the footer paint was never coloured for file rows (default black / left over from the recycled bind).
        textPaint.setColor(fileTextColor);
        applyFooterColor();
        tickPaint.setColor(ChatThemeManager.getTickColor(read));
        bubbleDrawable = sharedBubbleDrawable(ctx, sent, false, density);

        staticPictureDirty = true;
        requestLayoutIfSizeChanged();
        invalidate();
    }

    /** Updates the download-progress state on a file bubble. Call from adapter's download callback. */
    public void setFileDownloadState(boolean downloading, int percent) {
        // v860: identical state (e.g. repeated idle (false,0) or a repeated percent) -> nothing to redraw.
        if (downloading == this.fileIsDownloading && percent == this.fileDownloadPercent) return;
        final boolean wasDownloading = this.fileIsDownloading;
        this.fileIsDownloading   = downloading;
        this.fileDownloadPercent = percent;
        staticPictureDirty = true;
        if (downloading && wasDownloading) { // v853: ring is live; only the transition re-records
            // onDraw's fileDownloadActive bypass keeps the outer full-bubble
            // cache out of the picture for as long as fileIsDownloading is
            // true, so a dirty-rect invalidate is safe here — same reasoning
            // as setMediaDownloadProgress() above.
            invalidateFileDownloadRegion();
        } else {
            // Download just ended (or was cancelled): the next onDraw drops
            // back into the outer full-bubble cache path, so force a fresh
            // recording rather than risking a stale cache-hit replay.
            if (!trySwapCardFast()) invalidate();   // v894: card child node only
        }
    }

    /** Marks the file as cached (download complete). Redraws action button as ⬗. */
    public void setFileCached(boolean cached) {
        if (this.fileIsCached == cached && !this.fileIsDownloading) return; // v860: no state change
        this.fileIsCached      = cached;
        this.fileIsDownloading = false;
        staticPictureDirty = true;
        if (trySwapCardFast()) return;   // v894
        invalidate();
    }

    /** Resets all file-bubble state. Call from onViewRecycled(). */
    public void clearFileBubble() {
        isFileBubble        = false;
        fileNameText        = "";
        fileSizeMimeText    = "";
        fileIconColor       = 0xFF607D8B;
        fileKind            = FileTypeIcons.K_OTHER;
        fileIsCached        = false;
        fileIsDownloading   = false;
        fileDownloadPercent = 0;
    }

    // ── BUGFIX: clear remaining Bitmap references on recycle ──────────────
    // resetGif()/resetSticker() already null out mediaBitmap (covers image/
    // video/gif/sticker bubbles) via setMediaBitmap(null), but the other
    // bubble types' decoded Bitmap fields were never cleared when a holder
    // went back into the RecycledViewPool — they just sat there holding a
    // reference until the next bind() overwrote the field. The Bitmap
    // itself isn't leaked (it is still owned by one of the purpose-
    // partitioned bitmap pools for reuse), but a recycled-and-idle view has no
    // business holding extra references to large bitmaps it's no longer
    // showing — this drops them immediately instead of waiting for the
    // next bind. Call from onViewRecycled(), alongside resetGif()/
    // resetSticker()/clearFileBubble().
    public void clearRecycledBitmaps() {
        cancelForwardAnim();
        replyThumb        = null;
        groupBitmaps      = new Bitmap[0];
        reelThumbBitmap   = null;
        reelAvatarBitmap  = null;
        contactAvatarBitmap = null;
        locationMapBitmap = null;
        seenAvatarBitmap  = null;
        seenThumbBitmap   = null;
        seenLabelOverride = null;
        linkThumbBitmap   = null;
        groupSenderAvatarBitmap = null;
        // Seen-by bitmaps go too; key reset so the next bind (even with the
        // same reader set) re-requests them instead of trusting empty slots.
        seenByAvatars.clearBitmaps(); // also resets the key so the next bind re-requests
        seenByStateChanged();
        reactionAvatars.clearBitmaps();
        pollVoterAvatars.clearBitmaps();
    }

    private static int resolveFileIconColor(@Nullable String mime) {
        if (mime == null) return 0xFF607D8B;
        if (mime.equals("application/pdf"))                            return 0xFFE53935;
        if (mime.startsWith("audio/"))                                 return 0xFFFB8C00;
        if (mime.startsWith("video/"))                                 return 0xFF8E24AA;
        if (mime.startsWith("image/"))                                 return 0xFF039BE5;
        if (mime.contains("zip") || mime.contains("rar")
                || mime.contains("7z") || mime.contains("tar"))        return 0xFF546E7A;
        if (mime.contains("wordprocessing") || mime.contains("msword")) return 0xFF1E88E5;
        if (mime.contains("spreadsheet") || mime.contains("excel"))    return 0xFF43A047;
        if (mime.contains("presentation") || mime.contains("powerpoint")) return 0xFFFB8C00;
        return 0xFF607D8B;
    }

    private static String resolveFileMimeLabel(@Nullable String mime) {
        if (mime == null) return "File";
        if (mime.equals("application/pdf"))                            return "PDF";
        if (mime.startsWith("audio/"))                                 return "Audio";
        if (mime.startsWith("video/"))                                 return "Video";
        if (mime.startsWith("image/"))                                 return "Image";
        if (mime.contains("zip") || mime.contains("rar")
                || mime.contains("7z") || mime.contains("tar"))        return "Archive";
        if (mime.contains("wordprocessing") || mime.contains("msword")) return "Word";
        if (mime.contains("spreadsheet") || mime.contains("excel"))    return "Excel";
        if (mime.contains("presentation") || mime.contains("powerpoint")) return "PPT";
        return "File";
    }


    /**
     * Bind this view to a poll message. Call from bindCanvasMessage() in the
     * adapter in place of the old ensurePollInflated / bindPoll(VH, ...) path.
     *
     * @param question    poll question text
     * @param options     ordered list of option strings
     * @param counts      per-option vote count (same length as options)
     * @param myVote      per-option whether the current user voted for it
     * @param total       total number of distinct voters
     * @param closed      true = poll is closed, show "Closed" chip
     * @param multiChoice true = multi-select poll
     * @param isSent      true = sent bubble, false = received
     * @param timeText    formatted timestamp + tick string for the footer
     * @param isRead      read-tick colour
     * @param isDelivered delivered-tick colour
     */
    // ── v988: poll string cache (static, per locale) ────────────────────────
    private static java.util.Locale sPollStrLocale;
    private static String[] sPollFixedStr = new String[6];
    private static String[][] sPollFooterStr = new String[2][100];

    private static void pollStrCheckLocale(android.content.res.Resources res) {
        final java.util.Locale l = res.getConfiguration().getLocales().get(0);
        if (!l.equals(sPollStrLocale)) {
            sPollFixedStr = new String[6];
            sPollFooterStr = new String[2][100];
            sPollStrLocale = l;
        }
    }

    private static String pollStr(android.content.res.Resources res, int idx, int resId) {
        String v = sPollFixedStr[idx];
        if (v == null) { v = res.getString(resId); sPollFixedStr[idx] = v; }
        return v;
    }

    private static String pollFooterStr(android.content.res.Resources res, boolean multi, int total) {
        if (total == 1) {
            final int mi1 = multi ? 1 : 0;
            String v1 = sPollFooterStr[mi1][1];
            if (v1 == null) {
                v1 = res.getString(multi ? com.callx.app.chat.R.string.poll_footer_voter_one
                                         : com.callx.app.chat.R.string.poll_footer_vote_one);
                sPollFooterStr[mi1][1] = v1;
            }
            return v1;
        }
        final int mi = multi ? 1 : 0;
        if (total >= 0 && total < 100) {
            String v = sPollFooterStr[mi][total];
            if (v == null) {
                v = res.getString(multi ? com.callx.app.chat.R.string.poll_footer_voters_n
                                        : com.callx.app.chat.R.string.poll_footer_votes_n, total);
                sPollFooterStr[mi][total] = v;
            }
            return v;
        }
        return res.getString(multi ? com.callx.app.chat.R.string.poll_footer_voters_n
                                   : com.callx.app.chat.R.string.poll_footer_votes_n, total);
    }

    public void bindPoll(
            @Nullable String question,
            @Nullable java.util.List<String> options,
            int[] counts,
            boolean[] myVote,
            int total,
            boolean closed,
            boolean multiChoice,
            boolean isSent,
            String timeText,
            boolean isRead,
            boolean isDelivered) {
        isFileBubble = false;   // v1284
        bindPoll(question, options, counts, myVote, total, closed, multiChoice, isSent, timeText, isRead,
                isDelivered, null);
    }

    /**
     * v989: same as above plus the per-message {@link PollLayoutSet} (from {@code PollLayoutSet.of(message)}).
     * With it, measure reads the question/option StaticLayouts and the card geometry straight off the message.
     */
    public void bindPoll(
            @Nullable String question,
            @Nullable java.util.List<String> options,
            int[] counts,
            boolean[] myVote,
            int total,
            boolean closed,
            boolean multiChoice,
            boolean isSent,
            String timeText,
            boolean isRead,
            boolean isDelivered,
            @Nullable PollLayoutSet layouts) {
        isFileBubble = false;   // v1284
        // v989: attach the holder BEFORE the same-state guard. sync() drops cached layouts if the text differs, so
        // a holder can never serve layouts for other text. null => legacy static-cache path (never a stale holder).
        pollLayoutSet = layouts;
        if (layouts != null) layouts.sync(question, options);
        final boolean wasPoll = isPoll && pollSigValid;
        final boolean prevClosed = pollClosed, prevMulti = pollMultiChoice;
        final String prevQuestion = pollQuestion;
        final String prevLabel = pollLabelText, prevChip = pollChipText, prevSub = pollSubtitleText;
        // v859: same-state guard. A poll row is re-bound with identical content when e.g. a voter's avatar
        // changes (FLAG_POLL payload) or a vote lands for someone else with no visible effect. Without this
        // every such rebind re-recorded the whole poll card. Only taken when this view is ALREADY showing a
        // poll (isPoll is reset by every other bind type, so recycle poll->text->poll never hits it) and
        // every drawn input, incl. theme colours + bubble drawable, matches.
        if (isPoll && pollSigValid && pollOptions != null) {
            final int n0 = options != null ? options.size() : 0;
            final Context c0 = getContext();
            if (pollOptions.length == n0
                    && pollSigCounts != null && pollSigCounts.length == n0
                    && pollSigMyVote != null && pollSigMyVote.length == n0
                    && pollClosed == closed && pollMultiChoice == multiChoice && pollTotal == total
                    && sent == isSent && read == isRead && delivered == isDelivered
                    && pollQuestion.equals(question != null ? question : "")
                    && footerTimeText.equals(timeText != null ? timeText : "")
                    && textPaint.getColor() == themeTextColor(c0, isSent)
                    && tickPaint.getColor() == ChatThemeManager.getTickColor(isRead)
                    && bubbleDrawable == sharedBubbleDrawable(c0, isSent, false, density)) {
                final boolean haveC = counts != null && counts.length >= n0;
                final boolean haveV = myVote != null && myVote.length >= n0;
                boolean same = true;
                for (int i = 0; i < n0 && same; i++) {
                    String o = options.get(i) != null ? options.get(i) : "";
                    if (!o.equals(pollOptions[i])) same = false;
                    else if ((haveC ? counts[i] : 0) != pollSigCounts[i]) same = false;
                    else if ((haveV && myVote[i]) != pollSigMyVote[i]) same = false;
                }
                if (same) return;
            }
        }
        lastBindWasPlainText = false;
        this.isMedia       = false;
        this.isMediaGroup  = false;
        this.isReelShare   = false;
        this.isVideoMedia  = false;
        this.isAudio       = false;
        this.isContact     = false;
        this.isLocation    = false;
        this.isPoll        = true;
        this.isViewOnce    = false;
        this.isSeenBubble  = false;
        this.isCallEntry = false;   // v939: was never reset -> recycled call-entry flag leaked into text/media binds
        this.hasLinkPreview = false;
        this.mediaBitmap   = null;
        this.mediaBitmapIsPlaceholder = false;
        this.messageText   = "";
        this.messageTextSpanned = "";
        this.footerTimeText = timeText != null ? timeText : "";
        this.sent          = isSent;
        this.read          = isRead;
        this.delivered     = isDelivered;

        this.pollQuestion   = question != null ? question : "";
        this.pollClosed     = closed;
        this.pollMultiChoice = multiChoice;
        this.pollTotal      = total;
        {
            // v988: poll strings come from a static per-locale cache (was 3-4 res.getString + a Formatter
            // alloc for the footer on EVERY bind/recycle). Footer cached per (multi, total<100).
            final android.content.res.Resources res = getContext().getResources();
            pollStrCheckLocale(res);
            this.pollLabelText = pollStr(res, 0, com.callx.app.chat.R.string.poll_label);
            this.pollChipText  = closed ? pollStr(res, 2, com.callx.app.chat.R.string.poll_chip_closed)
                                        : pollStr(res, 1, com.callx.app.chat.R.string.poll_chip_live);
            this.pollSubtitleText = closed ? pollStr(res, 3, com.callx.app.chat.R.string.poll_subtitle_closed)
                    : (multiChoice ? pollStr(res, 4, com.callx.app.chat.R.string.poll_subtitle_multi)
                                   : pollStr(res, 5, com.callx.app.chat.R.string.poll_subtitle_single));
            // N is the number of people who voted. For multi-choice polls say "voters" (a person can
            // tick several options, so percentages are shares of voters and can add up to > 100%).
            this.pollFooterText = pollFooterStr(res, multiChoice, total);
        }
        // v989: what the STATIC node draws (header chip/label, question, subtitle, option text) changed?
        // Option text is checked in the copy loop below. Vote layer is always re-recorded past the guard.
        if (!wasPoll || prevClosed != closed || prevMulti != multiChoice || !pollQuestion.equals(prevQuestion)
                || prevLabel != pollLabelText || prevChip != pollChipText || prevSub != pollSubtitleText) {
            pollStaticDirty = true;
        }
        pollDynDirty = true;
        if (pollA11y == null) {
            pollA11y = new PollAccessibilityHelper(this);
            androidx.core.view.ViewCompat.setAccessibilityDelegate(this, pollA11y);
        }
        if (isAttachedToWindow()) pollA11y.invalidateRoot(); // votes/selection changed → re-announce nodes

        int n = options != null ? options.size() : 0;
        // PERF: WhatsApp-level zero-alloc — these 3 arrays used to be
        // unconditionally `new`'d on every bindPoll() call, including the
        // live vote-count fast path (bindPollOnly()) that fires once per
        // incoming vote on an active poll. Option count almost never
        // changes between those calls, so reuse the existing array when the
        // size already matches and only allocate on an actual size change
        // (option added/removed, or first bind).
        if (this.pollOptions == null || this.pollOptions.length != n) { this.pollOptions = new String[n]; pollStaticDirty = true; }
        this.pollCounts   = counts  != null && counts.length  >= n ? counts  : new int[n];
        this.pollMyVote   = myVote  != null && myVote.length  >= n ? myVote  : new boolean[n];
        if (pollSigCounts == null || pollSigCounts.length != n) pollSigCounts = new int[n];
        if (pollSigMyVote == null || pollSigMyVote.length != n) pollSigMyVote = new boolean[n];
        System.arraycopy(this.pollCounts, 0, pollSigCounts, 0, n);
        System.arraycopy(this.pollMyVote, 0, pollSigMyVote, 0, n);
        pollSigValid = true;
        if (this.pollIsLeader == null || this.pollIsLeader.length != n) this.pollIsLeader = new boolean[n];
        if (this.pollFillWidths == null || this.pollFillWidths.length != n) this.pollFillWidths = new float[n];
        for (int i = 0; i < n; i++) {
            final String nv = options.get(i) != null ? options.get(i) : "";
            if (!nv.equals(this.pollOptions[i])) pollStaticDirty = true;   // v989: option text changed
            this.pollOptions[i] = nv;
        }

        // Leader detection (same logic as bindPoll(VH) in adapter)
        int maxCount = 0;
        for (int c : this.pollCounts) if (c > maxCount) maxCount = c;
        if (maxCount > 0) {
            int countAtMax = 0;
            for (int c : this.pollCounts) if (c == maxCount) countAtMax++;
            boolean clearLeader = countAtMax < n;
            for (int i = 0; i < n; i++) {
                this.pollIsLeader[i] = clearLeader && this.pollCounts[i] == maxCount;
            }
        } else {
            // No votes yet — with pollIsLeader now a reused (not freshly
            // `new`'d) array, a stale `true` from a previous vote state
            // must be explicitly cleared here or it would linger.
            java.util.Arrays.fill(this.pollIsLeader, false);
        }

        Context ctx = getContext();
        textPaint.setColor(themeTextColor(ctx, sent));
        applyFooterColor();
        tickPaint.setColor(ChatThemeManager.getTickColor(read));

        // Bubble drawable — shared process-wide instance (poll uses normal bubble bg)
        bubbleDrawable = sharedBubbleDrawable(ctx, sent, false, density);
        resolveReplyColors(ctx);

        boolean sizeChanged = requestLayoutIfSizeChanged();
        if (sizeChanged) {
            // Question/options text (or something else size-relevant)
            // changed — onMeasure() is about to rebuild both from scratch.
            pollQuestionLayout = null;
            this.pollOptionLayouts = new StaticLayout[n];
        } else if (pollOptionLayouts == null || pollOptionLayouts.length != n) {
            // Shouldn't happen (options count is part of the size
            // signature), but guard against a stale/mismatched array
            // rather than risk an ArrayIndexOutOfBounds in onDraw.
            pollOptionLayouts = new StaticLayout[n];
            requestLayout();
        }
        // ULTRA PERF: a live vote tick (bindPollOnly() — fires once per
        // incoming vote on an open poll) never changes the size signature:
        // question/option text is untouched, only counts/myVote/leader
        // flags move. Row geometry (each option's top/height) depends only
        // on question/subtitle/text heights, which onMeasure() already
        // fixed the last time layout actually ran, so a vote never needs a
        // relayout OR a full-bubble redraw — just the option rows + the
        // "N votes" footer band right below them. Poll cards can be tall
        // (header/question/subtitle sit above the rows), so skipping their
        // repaint on every single incoming vote is a real win on an active
        // poll. Falls back to a full invalidate() below when the size did
        // change, or when invalidatePollRegion() finds no valid prior
        // geometry to reuse (first bind).
        if (!sizeChanged) {
            invalidatePollRegion();
        } else {
            invalidate();
        }
    }

    /** v989: question layout from the per-message holder, else static LRU (key + lock), else build. Stores to both. */
    private StaticLayout resolvePollQuestionLayout(@Nullable PollLayoutSet ls, int innerW) {
        if (ls != null && ls.qLayout != null && ls.qW == innerW && ls.envKey == pollEnvKey) return ls.qLayout;
        String pollQKey = pollQuestion.length() + "_" + pollQuestion.hashCode() + "_" + innerW;
        StaticLayout lay;
        synchronized (sPollQuestionLayoutCacheLock) {
            lay = sPollQuestionLayoutCache.get(pollQKey);
        }
        if (lay == null) {
            // Shared builder (own paint) because the result goes into the STATIC cache.
            lay = buildPollQuestionLayout(pollQuestion, innerW);
            if (lay == null) {
                // Never let a build failure affect anything - same uncached fallback as before.
                pollQuestionPaint.setTextSize(spToPx(POLL_QUESTION_TEXT_SP));
                lay = StaticLayout.Builder
                        .obtain(pollQuestion, 0, pollQuestion.length(), pollQuestionPaint, innerW)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setMaxLines(3)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .setIncludePad(false)
                        .build();
            } else {
                synchronized (sPollQuestionLayoutCacheLock) {
                    sPollQuestionLayoutCache.put(pollQKey, lay);
                }
            }
        }
        if (ls != null) ls.putQuestion(innerW, lay);
        return lay;
    }

    /** v989: option layout from the per-message holder, else static LRU, else build (miss is remembered). */
    private StaticLayout resolvePollOptionLayout(@Nullable PollLayoutSet ls, int i, int n, String text, int optTextW) {
        if (ls != null && ls.oW == optTextW && ls.envKey == pollEnvKey
                && ls.oLayouts != null && ls.oLayouts.length == n && ls.oLayouts[i] != null) {
            return ls.oLayouts[i];
        }
        final String optKey = pollOptionKey(text, optTextW);
        StaticLayout lay;
        synchronized (sPollOptionLayoutCacheLock) {
            lay = sPollOptionLayoutCache.get(optKey);
        }
        if (lay == null) {
            lay = buildPollOptionLayout(text, optTextW);
            if (lay != null) {
                synchronized (sPollOptionLayoutCacheLock) {
                    sPollOptionLayoutCache.put(optKey, lay);
                }
            } else {
                lay = StaticLayout.Builder
                        .obtain(text, 0, text.length(), pollOptionTextPaint, optTextW)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setMaxLines(2)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .setIncludePad(false)
                        .build();
            }
        }
        if (ls != null) ls.putOption(i, n, optTextW, lay);
        return lay;
    }

    /**
     * Dirty-region invalidate for a poll vote-only update (same pattern as
     * invalidateAudioRow()/invalidateExpiryRegion()/invalidateReactionsRegion()
     * above). Unions the current option-row rects (valid from the last real
     * draw — vote counts don't move row geometry, see bindPoll()'s caller
     * comment) and extends downward to cover the "N votes" footer text
     * drawn just below the last row, then marks the outer full-bubble
     * RenderNode/Picture cache dirty so it re-records on the next draw.
     */
    private void invalidatePollRegion() {
        if (trySwapCardFast()) return;   // v894: a vote re-records only the poll card child node
        markBubbleDirty();
        int n = pollOptionRects.size();
        if (n == 0 || bubbleRect.isEmpty()) {
            invalidate(); // no prior geometry yet — fall back to a full pass
            return;
        }
        float left = Float.MAX_VALUE, top = Float.MAX_VALUE;
        float right = -Float.MAX_VALUE, bottom = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            RectF r = pollOptionRects.get(i);
            if (r.isEmpty()) {
                invalidate(); // stale/uninitialized row rect — play it safe
                return;
            }
            left = Math.min(left, r.left);
            top = Math.min(top, r.top);
            right = Math.max(right, r.right);
            bottom = Math.max(bottom, r.bottom);
        }
        float pad = 4f * density;
        // Extend the bottom edge to cover the votes-count footer text
        // (drawn just below the last option row — see PollRenderer's
        // votes-footer block) whose digit(s) also change on every vote.
        float footerBand = (pollFooterFmScratch.descent - pollFooterFmScratch.ascent)
                + POLL_FOOTER_GAP_DP * density;
        pollDirtyRect.set((int) (left - pad), (int) (top - pad),
                (int) (right + pad), (int) (bottom + footerBand + pad));
        invalidate(pollDirtyRect);
    }

    /** Swap in a decoded Google Static Maps Bitmap once Glide finishes — no re-measure needed, same fixed card size. */
    public void setLocationMapBitmap(@Nullable Bitmap bitmap) {
        if (this.locationMapBitmap == bitmap) return; // v856: same instance -> no re-record
        this.locationMapBitmap = bitmap;
        if (trySwapCardFast()) return;   // v894: re-record only the card child node
        invalidate();
    }

    // v1056: set by bindMediaGroup(): true when the last call took the identical-rebind early return.
    private boolean groupLastBindIdentical = false;

    private boolean sameGroupItems(java.util.List<GridItem> next, int visible) {
        if (next == groupItems) return true;
        for (int i = 0; i < visible; i++) {
            if (!groupItems.get(i).sameContent(next.get(i))) return false;
        }
        return true;
    }

    /** v1056: true when the last bindMediaGroup() was an identical rebind (bitmaps / gate state were kept). */
    public boolean wasLastGroupBindIdentical() { return groupLastBindIdentical; }

    /** v1056: every visible cell that carries a thumbnail (image/video) already holds a decoded bitmap. */
    public boolean areGroupBitmapsReady() {
        final int n = groupVisibleCount;
        if (n <= 0 || groupBitmaps.length != n || groupItems.size() < n) return false;
        for (int i = 0; i < n; i++) {
            final GridItem it = groupItems.get(i);
            if (it.isAudio || it.isFile) continue;
            if (groupBitmaps[i] == null) return false;
        }
        return true;
    }

    /** v1056: the master "Download N photos" pill is currently armed. */
    public boolean isGroupGateActive() { return groupGateActive; }

    public void setMediaGroupBitmap(int index, @Nullable Bitmap bitmap) {
        if (index < 0 || index >= groupBitmaps.length) return;
        if (groupBitmaps[index] == bitmap) return; // v856: same instance -> no re-record
        if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.bitmap(bitmap, false);
        groupBitmaps[index] = bitmap;
        // v1059: several cells of one album usually land within the same frame (decode threads / Glide callbacks
        // post back-to-back). Re-recording the grid node once per cell = up to 6 records; queue ONE for this frame.
        if (groupSwapQueued) return;
        if (groupFastSwapEligible()) {
            groupSwapQueued = true;
            postOnAnimation(groupSwapRunnable);   // runs before this frame's traversal -> no added latency
            return;
        }
        invalidate();
    }

    private boolean groupSwapQueued;
    private final Runnable groupSwapRunnable = new Runnable() {
        @Override public void run() {
            groupSwapQueued = false;
            if (!isMediaGroup) return;
            if (!trySwapGroupBitmapFast()) invalidate();   // same fallback as before for any state change in between
        }
    };

    /** Cheap pre-check mirroring the head of trySwapGroupBitmapFast() (no recording here). */
    private boolean groupFastSwapEligible() {
        return SUPPORTS_RENDER_NODE && groupInnerInOuter && isMediaGroup && !fullBubbleDirty && !isLayoutRequested();
    }

    /**
     * Arms (or clears) the RECEIVED-group manual download-gate. Call once,
     * right after bindMediaGroup(), with one boolean per visible cell:
     * true = that cell is an un-cached image still needing a manual
     * download, false = already local (or a video/audio/file cell, which
     * never gates). Pass an all-false array (or simply never call this)
     * for SENT groups — the gate only ever applies to received media.
     *
     * While any entry is true, the whole grid shows a single dimmed
     * overlay with a centered "Download N photos" pill (mirrors
     * MediaGroupLayoutHelper's addMasterDownloadOverlay) that swallows
     * every tap in the grid until the person taps it — same as the old
     * View-based master overlay blocking the per-cell overlays beneath it.
     */
    public void setGroupDownloadGate(@Nullable boolean[] cellNeedsDownload) {
        setGroupDownloadGate(cellNeedsDownload, null);
    }

    /** @param totalSizeText combined size of the pending cells (e.g. "4.2 MB") appended to the pill, or null to omit. */
    public void setGroupDownloadGate(@Nullable boolean[] cellNeedsDownload, @Nullable String totalSizeText) {
        int n = groupVisibleCount;
        // v861: gate inactive before AND after (no cell needs a download), same size text, same cell count and
        // no cell mid-download/failed -> the call would rebuild identical arrays; skip the re-record.
        if (!groupGateActive && groupGatePendingCount == 0 && groupCellPending.length == n
                && groupCellDownloading.length == n && groupCellFailed.length == n
                && java.util.Objects.equals(totalSizeText, groupGatePendingSizeText)) {
            boolean anyNew = false, anyLive = false;
            if (cellNeedsDownload != null) {
                for (int i = 0; i < n && i < cellNeedsDownload.length; i++) if (cellNeedsDownload[i]) { anyNew = true; break; }
            }
            for (int i = 0; i < n; i++) {
                if (groupCellPending[i] || groupCellDownloading[i] || groupCellFailed[i]) { anyLive = true; break; }
            }
            if (!anyNew && !anyLive) return;
        } else if (groupGateActive && groupCellPending.length == n && groupCellDownloading.length == n
                && groupCellFailed.length == n && cellNeedsDownload != null
                && java.util.Objects.equals(totalSizeText, groupGatePendingSizeText)) {
            // v1056: gate already armed with exactly these pending cells, nothing mid-download/failed -> identical re-arm, skip.
            boolean same = true;
            for (int i = 0; i < n; i++) {
                final boolean want = i < cellNeedsDownload.length && cellNeedsDownload[i];
                if (groupCellPending[i] != want || groupCellDownloading[i] || groupCellFailed[i]) { same = false; break; }
            }
            if (same) return;
        }
        this.groupGatePendingSizeText = totalSizeText;
        this.groupCellPending = new boolean[n];
        this.groupCellDownloading = new boolean[n];
        this.groupCellProgress = new int[n];
        java.util.Arrays.fill(this.groupCellProgress, -1);
        this.groupCellFailed = new boolean[n];
        int pending = 0;
        if (cellNeedsDownload != null) {
            for (int i = 0; i < n && i < cellNeedsDownload.length; i++) {
                groupCellPending[i] = cellNeedsDownload[i];
                if (cellNeedsDownload[i]) pending++;
            }
        }
        this.groupGatePendingCount = pending;
        this.groupGateActive = pending > 0;
        staticPictureDirty = true;
        invalidate();
    }

    /** Marks one cell as actively downloading (or not) — draws a small dim+icon
     *  badge on just that cell once the master gate has been dismissed. Resets
     *  its progress to indeterminate; call setGroupCellProgress() as real
     *  percentages start arriving. */
    public void setGroupCellDownloading(int index, boolean downloading) {
        if (index < 0 || index >= groupCellDownloading.length) return;
        groupCellDownloading[index] = downloading;
        if (downloading && index < groupCellProgress.length) groupCellProgress[index] = -1;
        invalidateGroupCellRegion(index); // v854: badge is live — cell rect only
    }

    /** Updates the live download percentage for one in-flight group cell (call on every onProgress
     *  tick); pass -1 for an indeterminate spinner. Implies the cell is downloading. */
    public void setGroupCellProgress(int index, int percent) {
        if (index < 0 || index >= groupCellDownloading.length) return;
        // v1515: same percent on an already-downloading cell -> nothing to repaint.
        if (groupCellDownloading[index] && index < groupCellProgress.length && groupCellProgress[index] == percent) return;
        groupCellDownloading[index] = true;
        if (index < groupCellProgress.length) groupCellProgress[index] = percent;
        // v1514: the badge/ring is drawn by drawCellBadgesLive() in the overlay, so the cached grid
        // node stays valid — only this cell's rect needs repainting.
        invalidateGroupCellRegion(index);
    }

    /** Call once a cell's manual download finishes and its full-res bitmap has
     *  been supplied via setMediaGroupBitmap() — clears its pending/downloading
     *  badge so the cell renders as a plain image again. */
    public void markGroupCellDownloaded(int index) {
        if (index < 0 || index >= groupCellPending.length) return;
        groupCellPending[index] = false;
        if (index < groupCellDownloading.length) groupCellDownloading[index] = false;
        if (index < groupCellProgress.length) groupCellProgress[index] = -1;
        if (index < groupCellFailed.length) groupCellFailed[index] = false;
        invalidateGroupCellRegion(index); // v854: badge is live — cell rect only
    }

    /**
     * v603: arms (or clears) the per-cell UPLOAD state of a SENT group. Call after
     * bindMediaGroup()/setGroupDownloadGate() for a sent group that is still uploading or has failed items.
     *
     * @param cellStates one entry per visible cell: 0 = nothing (uploaded / not an upload cell),
     *                   1 = uploading (dim + progress ring, tap ignored), 2 = failed (dim + retry arrow,
     *                   tap fires onGroupCellRetryClick). Pass null to clear every upload overlay.
     * @param progress   optional per-cell 0-100 (or -1 = indeterminate) parallel to cellStates; only read for state 1.
     */
    public void setGroupUploadState(@Nullable int[] cellStates, @Nullable int[] progress) {
        final int n = groupVisibleCount;
        // v1514: compare and write in place — no per-tick arrays. cellStates/progress are read, never kept.
        boolean same = true;
        if (groupCellPending.length != n || groupCellDownloading.length != n
                || groupCellFailed.length != n || groupCellProgress.length != n) {
            groupCellPending = new boolean[n];
            groupCellDownloading = new boolean[n];
            groupCellFailed = new boolean[n];
            groupCellProgress = new int[n];
            java.util.Arrays.fill(groupCellProgress, -1);
            same = false;
        }
        for (int i = 0; same && i < n; i++) {
            final int s = cellStates != null && i < cellStates.length ? cellStates[i] : 0;
            same = groupCellPending[i] == (s == 1 || s == 2)
                    && groupCellDownloading[i] == (s == 1)
                    && groupCellFailed[i] == (s == 2);
        }
        if (same) {
            // Same cells in the same states — only percentages can differ. Repaint just the cells whose
            // ring changed (setGroupCellProgress invalidates that one cell's rect, not the whole bubble).
            for (int i = 0; i < n; i++) {
                if (!groupCellDownloading[i]) continue;
                final int p = progress != null && i < progress.length ? progress[i] : -1;
                if (p != groupCellProgress[i]) setGroupCellProgress(i, p);
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            final int s = cellStates != null && i < cellStates.length ? cellStates[i] : 0;
            groupCellPending[i] = s == 1 || s == 2;
            groupCellDownloading[i] = s == 1;
            groupCellFailed[i] = s == 2;
            groupCellProgress[i] = s == 1 && progress != null && i < progress.length ? progress[i] : -1;
        }
        // Upload overlays are per-cell only — the master "Download N photos" pill is a RECEIVED-side thing.
        final boolean gateWas = this.groupGateActive;
        this.groupGateActive = false;
        this.groupGatePendingCount = 0;
        if (gateWas) { staticPictureDirty = true; invalidate(); } // master pill leaves the cached node
        else invalidateGroupGrid();                                  // v854: badges + pill clock are live
    }

    /** v854: redraw only the album grid rect (cell badges / pill live in the overlay). */
    private void invalidateGroupGrid() {
        if (groupContentRect.isEmpty()) { invalidate(); return; }
        // v1059: the footer strip (pending-upload clock tick) sits right below the grid -> include it.
        final float bottom = mediaFooterRect.isEmpty() ? groupContentRect.bottom : mediaFooterRect.bottom;
        invalidate((int) groupContentRect.left - 2, (int) groupContentRect.top - 2,
                (int) Math.ceil(groupContentRect.right) + 2, (int) Math.ceil(bottom) + 2);
    }

    /** Circular retry arrow for failed upload cells (shared with the single-media failed gate). */
    void drawRetryIcon(Canvas canvas, float cx, float cy, float size, Paint paint) {
        mediaRenderer.drawRetryIcon(canvas, cx, cy, size, paint);
    }

    /**
     * Attach a reply-preview strip (quoted sender + quoted text + optional
     * thumbnail) to this bubble. Call AFTER bind() (bind() must have already
     * set `sent`, since reply-strip colors differ for sent vs received —
     * matching bg_reply_preview_sent/received.xml + the tv_reply_sender/
     * tv_reply_text color attrs in the two item_message_*.xml layouts).
     *
     * @param senderName quoted message's sender display name (1 line, ellipsized)
     * @param text       quoted message's text/caption (up to 2 lines, ellipsized)
     * @param thumb      optional small bitmap (e.g. Glide .asBitmap() result already
     *                   decoded by the caller) shown at 44dp on the right, same as
     *                   iv_reply_thumb. Pass null for text-only replies.
     */
    public void setReply(String senderName, String text, @Nullable Bitmap thumb) {
        String sn = senderName != null ? senderName : "";
        String tx = text != null ? text : "";
        // PERF: setReply() is called on EVERY rebind of a reply/status-
        // reaction row — not just scroll recycling, but (per the adapter's
        // own comment at the call site) every rebind of an ON-SCREEN row
        // triggered by an unrelated new message being inserted elsewhere in
        // the paging list. invalidate() is overridden to unconditionally
        // mark the full-bubble RenderNode/Picture cache dirty (see PERF #5
        // above onDraw()), so without this early-return, a status-reply
        // bubble carrying the big reaction emoji re-records its ENTIRE
        // cached bubble (background, text, emoji badge, footer — all of
        // it) on every single send/receive, even when this exact reply
        // content hasn't changed at all. Skip everything — including the
        // invalidate() that would mark the cache stale — when it hasn't.
        if (this.hasReply && this.replySenderName.equals(sn)
                && this.replyText.equals(tx) && this.replyThumb == thumb) {
            return;
        }
        final boolean fadeIn = this.hasReply && this.replyThumb == null && thumb != null
                && this.replyReserveSlot && isAttachedToWindow();
        ensureReplyPaints();   // v1410: lazy paints, must exist before hasReply flips
        this.hasReply = true;
        this.replySenderName = sn;
        this.replyText = tx;
        this.replyThumb = thumb;
        if (fadeIn) startReplyThumbFade(); else cancelReplyThumbFade();
        resolveReplyColors(getContext());
        // Bubble corner treatment doesn't actually depend on hasReply in this
        // view (unlike the legacy bg_reply_preview backgrounds, the outer
        // bubble shape is unaffected). Every bind*() already resolved the shared drawable, so
        // only look it up again if it is missing or was resolved for a different tail state.
        if (bubbleDrawable == null || bubbleDrawableTail != bubbleTailShown) {
            bubbleDrawable = sharedBubbleDrawable(getContext(), sent, false, density);
        }
        if (requestLayoutIfSizeChanged()) {
            replySenderLayout = null; // recomputed in onMeasure
            replyTextLayout = null;
        }
        invalidate();
    }

    /**
     * Status-reply polish: call BEFORE setReply() on every bind.
     * @param reserveSlot keep the thumbnail slot reserved while the bitmap decodes
     * @param video       draw a ▶ chip over the thumbnail
     * @param expiredLabel non-null → dim the thumbnail and print this label on it
     */
    public void setReplyDecor(boolean reserveSlot, boolean video, @Nullable String expiredLabel) {
        boolean slotChanged = this.replyReserveSlot != reserveSlot;
        boolean visualChanged = this.replyVideo != video
                || !java.util.Objects.equals(this.replyExpiredLabel, expiredLabel);
        if (!slotChanged && !visualChanged) return;
        this.replyReserveSlot = reserveSlot;
        this.replyVideo = video;
        this.replyExpiredLabel = expiredLabel;
        if (slotChanged && hasReply) {
            if (requestLayoutIfSizeChanged()) {
                replySenderLayout = null;
                replyTextLayout = null;
            }
        }
        if (hasReply) invalidate();
    }

    // Animators are created lazily ONCE per view and reused (no per-bind allocation).
    private static final android.view.animation.Interpolator POP_INTERPOLATOR =
            new android.view.animation.OvershootInterpolator(2.2f);

    private void startReplyThumbFade() {
        // v856: the 160ms fade called invalidate() every frame (~10 full-bubble re-records per reply
        // thumb, because the thumb lives in the cached node). The thumb now just appears; the single
        // invalidate at the end of setReply() records it once.
        if (replyFadeAnim != null && replyFadeAnim.isRunning()) replyFadeAnim.cancel();
        replyThumbAlpha = 1f;
    }

    private void cancelReplyThumbFade() {
        if (replyFadeAnim != null && replyFadeAnim.isRunning()) replyFadeAnim.cancel();
        replyThumbAlpha = 1f;
    }

    /** One-shot pop (scale-in with overshoot) of the big story-reaction emoji — call for fresh messages only. */
    public void playBigReactionPop() {
        if (!bigReactionBadge || !isAttachedToWindow()) return;
        if (bigReactionPopAnim == null) {
            android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(0f, 1f);
            a.setDuration(420);
            a.setInterpolator(POP_INTERPOLATOR);
            a.addUpdateListener(an -> {
                bigReactionScale = (float) an.getAnimatedValue();
                invalidateForPop();
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator an) { endReactionPop(); }
                @Override public void onAnimationCancel(android.animation.Animator an) { endReactionPop(); }
            });
            bigReactionPopAnim = a;
        } else if (bigReactionPopAnim.isRunning()) {
            bigReactionPopAnim.cancel();
        }
        bigReactionScale = 0f;
        bigReactionLive = true;
        invalidate();   // one recording without the emoji
        bigReactionPopAnim.start();
    }

    /** Redraw only: replays the cached bubble and draws the emoji on top (bypasses the dirtying invalidate()). */
    private void invalidateForPop() {
        super.invalidate();
    }

    private void endReactionPop() {
        bigReactionScale = 1f;
        if (!bigReactionLive) return;
        bigReactionLive = false;
        invalidate();   // record once with the emoji back inside the cached bubble
    }

    /** Call when a message has no reply — clears any previous reply-strip state so a recycled view doesn't show stale data. */
    public void clearReply() {
        // PERF: same no-op guard as setReply() above — the vast majority of
        // rebinds are for plain messages with no reply at all, so without
        // this, EVERY non-reply bubble on screen would also re-record its
        // full cached Picture/RenderNode on every unrelated new message
        // send/receive (clearReply() is called unconditionally on every
        // rebind of a no-reply row — see the adapter's else-branch).
        if (!this.hasReply && !this.bigReactionBadge) return;
        cancelReplyThumbFade();
        if (bigReactionPopAnim != null && bigReactionPopAnim.isRunning()) bigReactionPopAnim.cancel();
        bigReactionScale = 1f;
        replyReserveSlot = false;
        replyVideo = false;
        replyExpiredLabel = null;
        replyPressed = false;
        linkPressed = false;
        this.hasReply = false;
        this.replySenderName = "";
        this.replyText = "";
        this.replyThumb = null;
        this.replySenderLayout = null;
        this.replyTextLayout = null;
        this.replyBoxHeight = 0;
        this.bigReactionBadge = false;
        this.bigReactionEmoji = null;
        requestLayoutIfSizeChanged();
        invalidate();
    }

    /**
     * Re-resolves the small set of theme-dependent drawing primitives for an
     * already-bound holder. ChatActivity keeps the RecyclerView alive across a
     * day/night switch, so re-running bindMedia()/bindText() here would repeat
     * Glide/linkification/measurement work for content that did not change.
     *
     * Geometry is deliberately untouched: a theme switch changes colors, not
     * the message's measured size. The cached Canvas recording is marked dirty
     * so the next draw uses the new paints.
     */
    /** v928/v929: gold play button + waveform played part, contrast-safe on a custom bubble colour. */
    // v1269 PERF: accent only depends on (side, BubbleColorStore epoch) -> a rebind at the same colour skips goldAccent/readableOn,
    // 4 paint writes and the mic-cache lookup. Epoch is per side and bumped on uiMode / colour change, so theme switches still re-run it.
    private int accentEpoch = -1;
    private int audioColorEpoch = -1;       // v1278 (#4): theme epoch the audio paints were last applied at
    private boolean audioColorSent;
    private boolean accentSent;
    private void applyAudioAccent() {
        final int ep = sent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv;
        if (accentEpoch == ep && accentSent == sent) return;
        accentEpoch = ep; accentSent = sent;
        final int audioGold = com.callx.app.utils.BubbleColorStore.goldAccent(sent, AUDIO_BTN_BG_COLOR);
        audioWaveformPlayedPaint.setColor(audioGold);
        audioWaveformPlayedPaint.setAlpha(255);
        audioBtnBgPaint.setColor(audioGold);
        audioBtnIconPaint.setColor(audioGold == AUDIO_BTN_BG_COLOR
                ? AUDIO_BTN_ICON_COLOR : com.callx.app.utils.BubbleColorStore.readableOn(audioGold));
        AudioRenderer.prewarmVoiceMic(density, audioBtnBgPaint.getColor(), audioBtnIconPaint.getColor());   // v1267
    }

    /**
     * v929: bubble-colour-only refresh. A row already bound/refreshed at the current colour version
     * returns immediately (no paint writes, no invalidate); everything else takes the normal theme refresh.
     */
    /** v1429: true for photo/video/album rows — the only rows whose height depends on the media gap. */
    public boolean usesMediaGap() { return isMedia || isMediaGroup; }

    public void refreshBubbleColors() {
        com.callx.app.debug.BubblePerfStats.colorCall();
        // v1427: media gap changed -> only photo/video/album rows re-measure (1 int compare; signature carries the gap). No repaint.
        if (boundInsetEpoch != com.callx.app.utils.BubbleColorStore.sInsetEpoch) {
            boundInsetEpoch = com.callx.app.utils.BubbleColorStore.sInsetEpoch;
            if (isMedia || isMediaGroup) requestLayoutIfSizeChanged();
        }
        if (boundEpoch == (sent ? com.callx.app.utils.BubbleColorStore.sEpochSent
                : com.callx.app.utils.BubbleColorStore.sEpochRecv)) return;   // v931: per-side
        final long _cp = com.callx.app.debug.BubblePerfStats.t();
        android.os.Trace.beginSection("BubbleColor#refresh");
        try {
            refreshThemeColors();
        } finally {
            android.os.Trace.endSection();
            if (_cp != 0L) com.callx.app.debug.BubblePerfStats.colorRefresh(System.nanoTime() - _cp);
        }
    }

    public void refreshThemeColors() {
        Context ctx = getContext();
        if (isContact) applyContactCardColors();
        textPaint.setColor(themeTextColor(ctx, sent));
        if (isFileBubble) {   // v1346: file card draws with fileTextColor (name/meta/action/ring) - was left on the old theme after a refresh
            fileTextColor = textPaint.getColor();
            fileTextEpoch = sent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv;
        }
        applyFooterColor();
        tickPaint.setColor(ChatThemeManager.getTickColor(read));

        boolean darkMode = ChatThemeManager.isDarkMode(ctx);
        mediaPlaceholderPaint.setColor(
                darkMode ? MEDIA_PLACEHOLDER_COLOR_DARK : MEDIA_PLACEHOLDER_COLOR_LIGHT);
        mediaBorderPaint.setColor(
                darkMode ? MEDIA_BORDER_COLOR_DARK : MEDIA_BORDER_COLOR_LIGHT);

        if (isMediaGroup) {
            groupCellBgPaint.setColor(
                    darkMode ? MEDIA_PLACEHOLDER_COLOR_DARK : MEDIA_PLACEHOLDER_COLOR_LIGHT);
            groupCellBorderPaint.setColor(
                    darkMode ? MEDIA_BORDER_COLOR_DARK : MEDIA_BORDER_COLOR_LIGHT);
        }
        if (isAudio) {
            audioWaveformIdlePaint.setColor(textPaint.getColor());
            audioWaveformIdlePaint.setAlpha(90);   // v1348: bindAudio() uses 90 / 180 - setColor() above reset them to opaque, so a refreshed row looked brighter than a rebound one
            audioDurPaint.setColor(textPaint.getColor());
            audioDurPaint.setAlpha(180);
            applyAudioAccent();   // v929: was missing here -> voice rows kept the old gold after Apply
            audioColorEpoch = sent ? com.callx.app.utils.BubbleColorStore.sEpochSent : com.callx.app.utils.BubbleColorStore.sEpochRecv;   // v1348: colours are current now
            audioColorSent = sent;
        }
        // v929: the cached StaticLayouts carry their own paint whose colour is only written at measure time;
        // refresh doesn't re-measure, so push the new text colour into them (Layout.draw reads it live).
        if (textLayout != null) textLayout.getPaint().setColor(textPaint.getColor());
        if (groupCaptionLayout != null) groupCaptionLayout.getPaint().setColor(textPaint.getColor());
        if (hasReply) resolveReplyColors(ctx);

        // Keep the same tail geometry as the original bind path. Creating the
        // cached drawable is cheap and avoids carrying the previous theme's
        // fill color into the next frame.
        bubbleDrawable = sharedBubbleDrawable(ctx, sent,
                isMedia || isReelShare, density);
        staticPictureDirty = true;
        invalidate();
    }

    /**
     * Marks (or clears, passing null) this bubble as a story/reel-reaction
     * message so drawReplyPreview() paints `emoji` large, overlapping the
     * bottom-left corner of the quoted thumbnail (Instagram DM "reacted to
     * their story" look) instead of relying solely on the small plain-text
     * emoji under the quote box. Purely additive to the existing reply-
     * preview draw — no measure/layout change, since it's drawn within the
     * already-computed replyThumbDstRect. Safe to call before or after
     * setReply(); only invalidate()s.
     */
    public void setBigReactionEmoji(@Nullable String emoji) {
        boolean want = emoji != null && !emoji.isEmpty();
        if (this.bigReactionBadge == want && java.util.Objects.equals(this.bigReactionEmoji, emoji)) return;
        this.bigReactionBadge = want;
        this.bigReactionEmoji = emoji;
        if (want && bigReactionEmojiPaint == null) {
            bigReactionBadgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bigReactionBadgeBgPaint.setColor(0xFF1A1A1A);
            bigReactionEmojiPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            bigReactionEmojiPaint.setTextAlign(Paint.Align.CENTER);
        }
        invalidateBigReactionBadgeRegion();
    }

    /**
     * Dirty-region invalidate for the big story-reaction emoji badge (same
     * pattern as invalidateReactionsRegion()/invalidatePollRegion() above).
     * This never changes bubble size (drawn inside the already-computed
     * replyThumbDstRect — see drawBigReactionBadge()), so it never needed
     * requestLayoutIfSizeChanged() to begin with; the only thing worth
     * trimming is the redraw area itself. replyThumbDstRect is only valid
     * once a draw pass has actually positioned the reply thumbnail, so this
     * falls back to a full invalidate() before that's happened.
     */
    private void invalidateBigReactionBadgeRegion() {
        markBubbleDirty();
        if (replyThumbDstRect.isEmpty()) {
            invalidate();
            return;
        }
        float badgeR = replyThumbDstRect.width() * 0.68f;
        float cx = replyThumbDstRect.left;
        float cy = replyThumbDstRect.bottom;
        float pad = 4f * density;
        bigReactionDirtyRect.set(
                (int) (cx - badgeR - pad), (int) (cy - badgeR - pad),
                (int) (cx + badgeR + pad), (int) (cy + badgeR + pad));
        invalidate(bigReactionDirtyRect);
    }

    /**
     * Attach a reaction badge to this bubble — mirrors ll_reactions/
     * tv_reactions in item_message_sent/received.xml: plain emoji text
     * (e.g. "😂2 👍"), no background box, floating over the bubble's
     * bottom-end corner. Works the same regardless of bind()/bindMedia()/
     * bindMediaGroup() mode. Call setReactions(text) when the message has
     * reactions, clearReactions() otherwise — always call one of the two,
     * every bind, since a recycled view holds whatever the previous
     * message left in it.
     *
     * @param text already-formatted reaction summary (caller does the
     *             emoji-counting/truncation, same as bindReactionsOnly()
     *             does for the legacy tv_reactions TextView); null/empty
     *             is treated the same as clearReactions().
     */
    public void setReactions(@Nullable String text) {
        boolean newHas = text != null && !text.isEmpty();
        String newText = text != null ? text : "";
        // ULTRA PERF: badge visibility unchanged (still showing, just the
        // count/emoji content changed — e.g. someone else reacted while
        // this bubble was already showing a reaction). computeSizeSignature()
        // only keys on hasReactions now (see its own comment) since the
        // badge's right/bottom edges are pinned to the bubble corner and
        // never move — only its left edge shifts with text width, which
        // doesn't affect measured width (fixed to parentWidth) or height
        // (fixed by the overlap constant). So a content-only change never
        // needs requestLayout() or a full-bubble redraw; just remeasure the
        // small badge rect and dirty-invalidate that region. This is the hot
        // path in any active group chat where reactions land constantly.
        if (this.hasReactions && newHas && this.reactionsText.equals(newText) == false) {
            this.reactionsText = newText;
            invalidateReactionsRegion();
            return;
        }
        if (this.hasReactions == newHas && this.reactionsText.equals(newText)) {
            return; // no-op rebind with identical reactions — skip entirely
        }
        this.hasReactions = newHas;
        this.reactionsText = newText;
        if (requestLayoutIfSizeChanged()) {
            // The badge contributes to measured height; the cached node is re-recorded
            // by the w/h guard in onDraw, the badge itself is overlay-only (v885).
            invalidateOverlay();
        } else {
            invalidateReactionsRegion();
        }
    }

    /**
     * Dirty-region invalidate for a reactions-badge content-only update
     * (same pattern as invalidateAudioRow()/invalidateExpiryRegion() above).
     * Recomputes just the badge's rect (right/bottom edges pinned to the
     * bubble corner; only the left edge moves with text width). Reactions are
     * intentionally outside the static RenderNode/Picture, so this does not
     * force the whole bubble to be re-recorded.
     */
    private void invalidateReactionsRegion() {
        if (reactionsRect.isEmpty() || bubbleRect.isEmpty()) {
            invalidateOverlay(); // v885: badge is overlay-only; size changes are caught by the w/h guard
            return;
        }
        float pad = 8f * density; // covers text AA bleed + old-vs-new edge shift
        // Union with the OLD rect too, so the previous (now-stale) badge
        // is fully erased even when the new text is shorter.
        final float oL = reactionsRect.left, oT = reactionsRect.top, oR = reactionsRect.right, oB = reactionsRect.bottom;
        placeReactionsRect();   // v1466
        reactionsDirtyRect.set((int) (Math.min(oL, reactionsRect.left) - pad), (int) (Math.min(oT, reactionsRect.top) - pad),
                (int) (Math.max(oR, reactionsRect.right) + pad), (int) (Math.max(oB, reactionsRect.bottom) + pad));
        invalidate(reactionsDirtyRect);
    }

    /** Call when a message has no reactions — clears any previous badge state so a recycled view doesn't show a stale reaction. */
    public void clearReactions() {
        reactionAvatars.clear(); // avatars belong to the badge — a recycled view must not keep the old reactors
        if (!this.hasReactions && this.reactionsText.isEmpty()) return;
        this.hasReactions = false;
        this.reactionsText = "";
        if (requestLayoutIfSizeChanged()) {
            invalidateOverlay(); // v885
        } else {
            invalidateReactionsRegion();
        }
    }

    /**
     * Show/hide the "📌 Pinned" label above the bubble's top-end corner.
     * Works alongside any bind mode (text/media/group) and with or without
     * a reply/reactions. Always call this every bind — true or false —
     * since a recycled view holds whatever the previous message left in it.
     */
    public void setPinned(boolean pinned) {
        // PERF: this is called on EVERY full bind for EVERY message
        // (comment above says so explicitly) — but 📌-pin state changes
        // extremely rarely, so the overwhelming majority of those calls
        // are a same-state no-op. Skipping requestLayoutIfSizeChanged()'s
        // signature recompute + invalidate() here (bind()/bindMedia()/etc.
        // still invalidate() once at the end of the real bind regardless)
        // avoids a redundant second invalidate()/dirty-flag flip on every
        // single scroll rebind of every canvas bubble, pinned or not.
        // Genuine pin/unpin toggles are rare and correctly still fall
        // through to the full relayout path below, since pinning DOES
        // change bubble height (see onMeasure's row1Height calc) — unlike
        // the other setters above, there's no safe dirty-rect shortcut
        // here, the size really does change.
        if (this.isPinned == pinned) return;
        this.isPinned = pinned;
        // v895: label is overlay-only; the node needs re-recording only if the pin strip changed the height.
        if (requestLayoutIfSizeChanged()) invalidate();
        else invalidateOverlay();
    }

    /**
     * Show the sender-name row above the bubble's top-start corner, for a
     * received message in a group chat — mirrors tv_sender_name (11sp,
     * bold, brand_primary). Caller (MessagePagingAdapter) only calls this
     * for `!sent && isGroup` messages, same gate the legacy path uses;
     * this view itself doesn't re-check sent/group, it just draws
     * whatever name it's given.
     *
     * @param name display name; null/empty is treated as clearGroupSender().
     */
    public void setGroupSender(@Nullable String name) {
        setGroupSender(name, null);
    }

    /**
     * @param name      display name; null/empty is treated as clearGroupSender().
     * @param senderUid Feature: per-member name color — sender's uid, used to
     *                  derive a stable color from GROUP_SENDER_NAME_PALETTE
     *                  (see groupSenderColorForUid()). Pass null to keep the
     *                  old single brand_primary color (e.g. the 1:1-broadcast
     *                  pseudo-label, which has no real member behind it).
     */
    public void setGroupSender(@Nullable String name, @Nullable String senderUid) {
        setGroupSenderInternal(name, senderUid);
    }

    /** Width the name row wants (name + gap + pill + side pads), 0 when there is no name. Pure arithmetic. */
    private int nameNeedW() {
        if (!hasGroupSender) return 0;
        float rowW = groupSenderWidth;
        return (int) Math.ceil(rowW) + Math.round(H_PADDING_DP * density) * 2;
    }

    /**
     * v1335: a name change only needs a relayout when the row appeared/vanished (height) or when it can
     * change the bubble width — i.e. the name row is wider than the content width before or after. Anything else
     * (the common case: the name fits inside the bubble) is an overlay redraw and skips the full size signature.
     */
    private boolean nameRowNeedsLayout(boolean hadSender) {
        final int need = nameNeedW();
        final int last = nameLastNeedW;
        nameLastNeedW = need;
        if (hadSender != hasGroupSender || !hasGroupSender) return requestLayoutIfSizeChanged();
        final int base = nameBaseBubbleW;
        if (base > 0 && need <= base && last <= base) return false;
        return requestLayoutIfSizeChanged();
    }

    private void setGroupSenderInternal(@Nullable String name, @Nullable String senderUid) {
        final boolean nextHasSender = name != null && !name.isEmpty();
        final String nextName = name != null ? name : "";
        final boolean uidChanged = !java.util.Objects.equals(this.groupSenderUid, senderUid);
        final boolean nameChanged = this.hasGroupSender != nextHasSender || !this.groupSenderName.equals(nextName);
        if (!nameChanged && !uidChanged) return;
        final boolean hadSender = this.hasGroupSender;
        this.hasGroupSender = nextHasSender;
        this.groupSenderName = nextName;
        this.groupSenderUid = senderUid;
        if (nameChanged) {
            // v1129: width from the process-wide name cache (warmed off-thread on group open) — no measureText
            // in onMeasure any more; the name row's width never affects the measured size.
            this.groupSenderWidth = nextHasSender
                    ? GroupSenderTextMetrics.nameWidth(groupSenderPaint, nextName) : 0f;
        }
        if (nextHasSender && (uidChanged || !hadSender)) {
            groupSenderBaseColor = senderUid != null && !senderUid.isEmpty()
                    ? groupSenderColorForUid(senderUid)
                    : androidx.core.content.ContextCompat.getColor(
                            getContext(), com.callx.app.core.R.color.brand_primary);
        }
        groupBadgeGeomValid = false;
        // v1129: name row is overlay-only; re-record the node only when the row appeared/disappeared
        // (height change) or its width can change the bubble. A different name / colour on the same row = overlay redraw.
        if (nameRowNeedsLayout(hadSender)) invalidate();
        else invalidateOverlay();
    }

    /** Call for sent messages, or received messages outside a group chat — clears any stale sender-name state on a recycled view. */
    public void clearGroupSender() {
        if (!this.hasGroupSender && this.groupSenderName.isEmpty()) return;
        this.hasGroupSender = false;
        this.groupSenderName = "";
        this.groupSenderUid = null;
        this.groupSenderWidth = 0f;
        groupBadgeGeomValid = false;
        if (requestLayoutIfSizeChanged()) invalidate();   // v1129: row gone = height change -> re-record
        else invalidateOverlay();
    }

    /**
     * Reserves/releases the WhatsApp-style avatar column beside a received
     * group bubble (20dp circle, bottom-aligned to the bubble's start edge —
     * see field doc above). Call this synchronously at bind time — true for
     * every real group message (`!sent && isGroup`), independent of whether
     * the photo bitmap itself has resolved yet, so the bubble's width/layout
     * is correct on the very first frame instead of jumping once the async
     * avatar load (setGroupSenderAvatarBitmap()) completes. A recycled view
     * that no longer shows a group avatar (1:1 chat, sent message, or the
     * 1:1-broadcast pseudo-label) must pass false here.
     */
    public void setGroupSenderAvatarVisible(boolean visible) {
        if (this.hasGroupSenderAvatar == visible) return;
        this.hasGroupSenderAvatar = visible;
        if (!visible) {
            this.groupSenderAvatarBitmap = null;
            // A view about to be recycled/rebound to a different message
            // must not fire a stale tap/long-press for the OLD sender once
            // it lands on a new row — cancel any pending timer and drop the
            // in-progress touch (see avatarLongPressRunnable doc).
            removeCallbacks(avatarLongPressRunnable);
            avatarTouchActive = false;
            avatarLongPressFired = false;
        }
        requestLayoutIfSizeChanged();
        invalidate();
    }

    /**
     * Swaps in a decoded sender-photo Bitmap once ChatAvatarBinder.bindBitmap()
     * resolves it (L2-memory hit: same frame; cache miss: async Glide
     * callback) — no re-measure needed, the avatar column's size was already
     * reserved by setGroupSenderAvatarVisible(true). Passing null (no photo
     * URL for this sender) just leaves the placeholder circle drawn.
     */
    public void setGroupSenderAvatarBitmap(@Nullable Bitmap bitmap) {
        // A late async load can land after the row stopped being the run
        // tail (setGroupSenderAvatarShown(false)) — don't pin it then.
        if (!groupSenderAvatarShown) { this.groupSenderAvatarBitmap = null; return; } // hidden: nothing to redraw
        if (this.groupSenderAvatarBitmap == bitmap) return;                            // same bitmap: no redraw
        this.groupSenderAvatarBitmap = bitmap;
        invalidateGroupAvatar();
    }

    /**
     * Draw-only gate for the avatar circle (see groupSenderAvatarShown doc).
     * false = column stays reserved but nothing is drawn, and any held
     * bitmap is dropped so a skipped row pins no memory. Flipping this is
     * just an invalidate — never a re-measure — so the adapter can move the
     * avatar from the previous tail bubble to a new one cheaply.
     */
    /** v854: avatar is drawn in the overlay layer — redraw just its rect, cached bubble stays valid. */
    private void invalidateGroupAvatar() {
        if (groupSenderAvatarRect.isEmpty()) { super.invalidate(); return; }
        invalidate((int) groupSenderAvatarRect.left - 2, (int) groupSenderAvatarRect.top - 2,
                (int) Math.ceil(groupSenderAvatarRect.right) + 2, (int) Math.ceil(groupSenderAvatarRect.bottom) + 2);
    }

    public void setGroupSenderAvatarShown(boolean shown) {
        if (this.groupSenderAvatarShown == shown) return;
        this.groupSenderAvatarShown = shown;
        if (!shown) this.groupSenderAvatarBitmap = null;
        invalidateGroupAvatar();
    }

    /** True when this row currently draws its avatar circle (run tail). */
    public boolean isGroupSenderAvatarShown() { return groupSenderAvatarShown; }

    /** Draw/touch-only: enables avatar tap + long-press (received group rows only). */
    public void setGroupSenderAvatarTappable(boolean tappable) {
        if (this.groupSenderAvatarTappable == tappable) return;
        this.groupSenderAvatarTappable = tappable;
        if (!tappable) {
            removeCallbacks(avatarLongPressRunnable);
            avatarTouchActive = false;
            avatarLongPressFired = false;
        }
    }

    /** True when the avatar column is reserved (any canvas bubble that shows a chat avatar). Used by
     *  the adapter's PAYLOAD_MEMBER_AVATAR fast path to skip rows that have no
     *  avatar to swap (sent / 1:1 / broadcast pseudo-label). */
    public boolean isGroupSenderAvatarVisible() {
        return hasGroupSenderAvatar;
    }

    /** Convenience: clears both the avatar-column reservation and any bitmap — equivalent to setGroupSenderAvatarVisible(false). */
    public void clearGroupSenderAvatar() {
        setGroupSenderAvatarVisible(false);
    }

    // ── Poll voters strip (group, non-anonymous polls) ──────────────────────
    /**
     * Voter avatars in the poll card's "N votes" footer row (right-aligned;
     * PollRenderer draws it). Layout-neutral — the footer row already exists —
     * so this only redraws. Returns true when the set changed (caller then
     * requests bitmaps via setPollVoterBitmap()).
     */
    public boolean setPollVoters(@NonNull String key, int count, int overflow) {
        boolean changed = pollVoterAvatars.set(key, count, overflow);
        if (changed) pollDynDirty = true;   // v989: voters rect lives in the vote node
        if (changed && !trySwapCardFast()) invalidate(); // v894: poll card child node only
        return changed;
    }

    public void setPollVoterBitmap(@NonNull String key, int slot, @Nullable Bitmap bitmap) {
        // v987: avatars are drawn LIVE in drawDynamicOverlayLayer(), so a late bitmap never re-records the
        // card node (was one card re-record per voter slot). Redraw only; the node/display list stays valid.
        if (pollVoterAvatars.setBitmap(key, slot, bitmap)) invalidateOverlay();
    }

    /** 1:1 polls: makes the "N votes" footer tappable (shows a "›" cue) → onPollVotersClick(). */
    public void setPollFooterTappable(boolean tappable) {
        // v859: called on every poll bind; no-op when state + footer cue already match (bindPoll() resets the
        // footer text, so a missing/extra cue still falls through to the full path).
        if (tappable == pollFooterTappable
                && tappable == pollFooterText.endsWith(" \u203A")) {
            if (!tappable && pollVoterAvatars.isEmpty()) pollVotersRect.setEmpty();
            return;
        }
        pollFooterTappable = tappable;
        if (tappable && !pollFooterText.endsWith(" \u203A")) pollFooterText = pollFooterText + " \u203A";
        if (!tappable && pollVoterAvatars.isEmpty()) pollVotersRect.setEmpty();
        pollDynDirty = true;             // v989: footer text / cue is in the vote node
        if (trySwapCardFast()) return;   // v894
        invalidate();
    }

    public void clearPollVoters() {
        if (pollVoterAvatars.isEmpty() && pollVotersRect.isEmpty()) return;
        pollVoterAvatars.clear();
        pollVotersRect.setEmpty();
        pollDynDirty = true;             // v989
        if (trySwapCardFast()) return;   // v894
        invalidate();
    }

    /**
     * Called by PollRenderer while recording the card: geometry only (sets pollVotersRect for hit-testing and
     * for the live overlay). v987: the avatars themselves are NOT recorded into the card node any more.
     * {@code right} = strip's right edge, {@code cy} = footer text's vertical centre.
     */
    void layoutPollVoters(float right, float cy) {
        if (pollVoterAvatars.isEmpty()) { pollVotersRect.setEmpty(); return; }
        float size = POLL_VOTER_AVATAR_SIZE_DP * density;
        float overlap = POLL_VOTER_AVATAR_OVERLAP_DP * density;
        float w = pollVoterAvatars.width(size, overlap);
        float left = right - w;
        float top = cy - size / 2f;
        pollVotersRect.set(left, top, right, top + size);
    }

    /** v987: live avatar strip, drawn from the overlay layer at the rect the last card record laid out. */
    private void drawPollVotersLive(Canvas canvas) {
        if (pollVoterAvatars.isEmpty() || pollVotersRect.isEmpty()) return;
        float size = POLL_VOTER_AVATAR_SIZE_DP * density;
        float overlap = POLL_VOTER_AVATAR_OVERLAP_DP * density;
        pollVoterAvatars.draw(canvas, pollVotersRect.left, pollVotersRect.top, size, overlap);
    }

    /**
     * Shows/updates the "Seen by" avatar strip under this (sent, group)
     * bubble. {@code key} identifies the reader set being shown (see
     * seenByKey); {@code avatarCount} circles are drawn (clamped to
     * SEEN_BY_MAX_AVATARS) plus a "+overflow" chip when {@code overflow > 0}.
     *
     * Returns true when the shown set changed — the caller then (re)requests
     * one bitmap per slot via setSeenByAvatarBitmap(); false means the strip
     * already shows exactly this set (and holds its bitmaps), so a rebind
     * can skip the loads. Only the strip's presence re-measures the bubble.
     */
    public boolean setSeenBy(@NonNull String key, int avatarCount, int overflow) {
        return setSeenBy(key, avatarCount, overflow, null);
    }

    /** True when {@link #setSeenBy} with these arguments would be a no-op (same readers, bitmaps held). */
    public boolean seenByMatches(@NonNull String key, int avatarCount, int overflow) {
        return hasSeenBy && seenByAvatars.matches(key, avatarCount, overflow);
    }

    /**
     * v1122: same as {@link #setSeenBy(String, int, int)} but takes the already-resolved (L2 / hot-cache hit)
     * bitmaps for slots [0, avatarCount) in the SAME call — nulls = not cached yet. One state change, one
     * invalidate, instead of setSeenBy + one invalidate per slot on every bind. The array is only read.
     */
    public boolean setSeenBy(@NonNull String key, int avatarCount, int overflow, @Nullable Bitmap[] warm) {
        if (!seenByAvatars.set(key, avatarCount, overflow)) {
            if (seenByAvatars.isEmpty()) clearSeenBy();
            return false;
        }
        seenByAvatars.setBitmaps(warm);
        seenByStateChanged();
        boolean wasShowing = hasSeenBy;
        hasSeenBy = true;
        if (!wasShowing) {
            // v894: the strip is drawn in the overlay layer, so the node only needs re-recording when the size moved
            if (requestLayoutIfSizeChanged()) invalidate(); // strip appeared → row height grows (onMeasure lays the rect out)
            else invalidateOverlay();
        } else {
            // Same height, but the circle COUNT may have changed → the strip
            // is right-anchored, so its left edge moves. onMeasure won't rerun
            // (size signature unchanged), so re-derive the rect here.
            invalidateSeenByRegion(true);
        }
        return true;
    }

    /**
     * Swaps in a reader's decoded avatar (draw-only, no re-measure).
     * {@code key} must be the one passed to setSeenBy() — a late async load
     * for a reader set this view no longer shows (recycled / rebound /
     * a new reader read since) is dropped here instead of pinning a wrong face.
     * v1122: arrivals coalesce — a burst of slots (or the same photo fanning out to many rows)
     * costs ONE dirty-rect redraw per view per frame.
     */
    public void setSeenByAvatarBitmap(@NonNull String key, int slot, @Nullable Bitmap bitmap) {
        if (!hasSeenBy) return;
        if (!seenByAvatars.setBitmap(key, slot, bitmap)) return;
        seenByStateChanged();
        if (seenByInvalidatePending) return;
        seenByInvalidatePending = true;
        if (seenByInvalidateRunnable == null) {
            seenByInvalidateRunnable = () -> {
                seenByInvalidatePending = false;
                if (hasSeenBy) invalidateSeenByRegion(false);
            };
        }
        postOnAnimation(seenByInvalidateRunnable);
    }

    /** Strip width for the current circle count (avatars + optional "+N" chip). */
    private float seenByStripWidth() {
        return seenByAvatars.width(SEEN_BY_AVATAR_SIZE_DP * density, SEEN_BY_AVATAR_OVERLAP_DP * density);
    }

    /**
     * Dirty-region invalidate for the strip — it lives in the dynamic overlay
     * layer, and a plain invalidate() here would ALSO mark the whole cached
     * bubble stale (see the invalidate() override) and re-record it for
     * nothing. Same approach as invalidateReactionsRegion().
     *
     * @param relayoutHorizontal true when the circle count changed: re-derive
     *        the (right-anchored) rect's left edge first and dirty old ∪ new.
     */
    private void invalidateSeenByRegion(boolean relayoutHorizontal) {
        if (seenByRect.isEmpty() || bubbleRect.isEmpty()) {
            invalidateOverlay(); // v885: strip is overlay-only; onMeasure lays the rect out
            return;
        }
        float oldLeft = seenByRect.left;
        if (relayoutHorizontal) {
            seenByRect.left = seenByRect.right - seenByStripWidth();
        }
        int pad = Math.round(2f * density);
        seenByDirtyRect.set(
                (int) Math.floor(Math.min(oldLeft, seenByRect.left)) - pad,
                (int) Math.floor(seenByRect.top) - pad,
                (int) Math.ceil(seenByRect.right) + pad,
                (int) Math.ceil(seenByRect.bottom) + pad);
        invalidate(seenByDirtyRect);
    }

    /** No readers to show (or not a sent group bubble) — drops the strip and its reserved height. */
    public void clearSeenBy() {
        if (!hasSeenBy && seenByAvatars.isEmpty()) return;
        seenByAvatars.clear();
        seenByStateChanged();
        seenByRect.setEmpty();
        boolean wasShowing = hasSeenBy;
        hasSeenBy = false;
        // v894: strip is overlay-only; full re-record only if the row height actually changed
        if (wasShowing && requestLayoutIfSizeChanged()) invalidate();
        else invalidateOverlay();
    }


    /**
     * Show the italic "↪ Forwarded from X" label, stacked directly below
     * the pinned-label/group-sender row (mirrors tv_forwarded's
     * constraintTop_toBottomOf tv_sender_name in item_message_received.xml —
     * same top-start corner, works for sent and received alike since this
     * view anchors it to the bubble's own left edge rather than a shared
     * avatar column). Always call this every bind (or clearForwarded()) —
     * a recycled view otherwise keeps the previous message's label.
     *
     * @param originalSenderName original sender's display name; null/empty
     *                           is treated as clearForwarded().
     */
    public void setForwardedFrom(@Nullable String originalSenderName) {
        boolean fwd = originalSenderName != null && !originalSenderName.isEmpty();
        String nextText = fwd ? "\u21AA Forwarded" : "";   // v1535: label only, no name
        if (this.hasForwarded == fwd && this.forwardedText.equals(nextText)) return;
        this.hasForwarded = fwd;
        this.forwardedText = nextText;
        requestLayoutIfSizeChanged();
        invalidate();
    }

    /** Call when a message wasn't forwarded — clears any stale label state on a recycled view. */
    public void clearForwarded() {
        setForwardedFrom(null);
    }

    /**
     * Shows/hides the quick-forward icon button that sits just outside the
     * bubble (see forwardBtnRect's field doc). Adapter should pass the same
     * "media/link message" condition the legacy btnQuickForward.setVisibility()
     * check used — this method only toggles/repositions, it doesn't decide
     * eligibility itself. Position is recomputed from bubbleRect on the
     * very next onMeasure() pass, same as every other overlay in this view.
     * Always call this every bind (true or false) — a recycled view
     * otherwise keeps the previous message's button state.
     */
    public void setQuickForwardVisible(boolean visible) {
        // A full bind already invalidates/re-records the static bubble. When
        // recycled holders are rebound to the same eligibility state, avoid
        // another dirty flag flip and invalidate traversal. drawForwardButton
        // recomputes its position from bubbleRect whenever it is actually
        // drawn, so a same-state call cannot leave a stale location behind.
        if (this.showForwardBtn == visible) return;
        this.showForwardBtn = visible;
        if (channelStyle) { requestLayoutIfSizeChanged(); return; }   // v1470: the pill row adds height (signature key |CF)
        // v1375: a view that is not attached yet (pool/new holder being bound) gets its first draw on attach anyway.
        if (!isAttachedToWindow()) return;
        super.invalidate(); // v853: button lives in the overlay layer — keep the cached node valid
    }

    /**
     * v971: single-pass bind for a deleted-message placeholder. Sets the italic/dim style BEFORE bind() so the
     * bubble is measured, recorded and drawn exactly once (the old bind()-then-setDeletedStyle(true) order
     * measured it as normal text first and again after the restyle), and an identical rebind (tick/payload
     * refresh, scroll back, chat reopen) hits bind()'s no-op fast path.
     */
    public void bindDeleted(String text, String timeText, boolean isSent, boolean isRead, boolean isDelivered) {
        isFileBubble = false;   // v1284
        if (!isDeletedStyle) {
            isDeletedStyle = true;
            textPaint.setTypeface(DELETED_TYPEFACE);
            textPaint.setAlpha(DELETED_TEXT_ALPHA);
            lastBindWasPlainText = false;   // same text, new style: force bind()'s full path once
        }
        bind(text, timeText, isSent, isRead, isDelivered);
    }

    /**
     * Switch the plain-text bubble into the deleted-message placeholder
     * look — italic + 60% alpha, matching bindMessage()'s
     * tvMessage.setAlpha(0.6f) treatment for "This message was deleted" /
     * "You deleted this message". Call bind() with the already-substituted
     * placeholder text FIRST, then this every time (true or false) — a
     * recycled view otherwise keeps the previous message's italic/alpha
     * state. Only meaningful for the plain-text bind() path: a deleted
     * message never reaches bindMedia()/bindMediaGroup() (see
     * isCanvasEligible() in MessagePagingAdapter).
     */
    public void setDeletedStyle(boolean deleted) {
        if (this.isDeletedStyle == deleted) return;
        this.isDeletedStyle = deleted;
        textPaint.setTypeface(deleted ? DELETED_TYPEFACE : BODY_FACE);
        textPaint.setAlpha(deleted ? DELETED_TEXT_ALPHA : 255);
        if (requestLayoutIfSizeChanged()) {
            textLayout = null; // rebuild with the new typeface/alpha before the next draw
        }
        invalidate();
    }

    /**
     * Show/update the "⏳ mm:ss" disappearing-message countdown in the
     * footer row, just before the timestamp — mirrors tv_expiry in
     * item_message_sent/received.xml's ll_msg_footer. Caller
     * (MessagePagingAdapter) re-calls this once a second via the shared
     * ExpiryTickManager while the message has an active expiresAt, and
     * clearExpiry() once it fires (or immediately, for a message that
     * never had one). Already-formatted text (caller does the mm:ss
     * formatting, same as formatRemaining() does for the legacy TextView).
     */
    public void setExpiryText(@Nullable String text) {
        boolean nextHasExpiry = text != null && !text.isEmpty();
        String nextText = text != null ? text : "";
        if (this.hasExpiry == nextHasExpiry && this.expiryText.equals(nextText)) return;
        this.hasExpiry = nextHasExpiry;
        this.expiryText = nextText;
        invalidateExpiryRegion(requestLayoutIfSizeChanged());
    }

    /**
     * Dirty-region invalidate for the once-a-second expiry countdown tick.
     * The "⏳ mm:ss" pill lands in one of three spots depending on bubble
     * type — the regular footer row (text/audio/file/poll/etc.), the
     * captionless media/media-group/reel corner pill (mediaPillRect), or
     * the floating corner badge on contact/location cards
     * (drawCornerExpiryPill's anchor) — so rather than branch on every
     * bubble-type flag here, this unions all three candidate bands. Only
     * one is ever actually populated/relevant for the current bind; the
     * others are empty/stale rects left over from a different bind and cost
     * nothing to include. The result is still far smaller than the full
     * view (which may also contain a large media bitmap, an album grid, or
     * a multi-line caption that isn't changing on this tick).
     *
     * Note: setExpiryText() also calls requestLayout() right before this,
     * because the countdown text's width feeds into the footer's reserved
     * width — the rects read below are last frame's (pre-layout) positions,
     * so the padding here is intentionally generous to absorb the few
     * pixels a digit-count change (e.g. "1:00" → "0:59") can shift things by.
     */
    private void invalidateExpiryRegion() { invalidateExpiryRegion(true); }

    /**
     * @param layoutChanged true when the footer's reserved width changed (requestLayout was issued) ->
     *        always re-record. v853: otherwise, if the footer is drawn live, invalidate only its rect and
     *        leave the cached node (text / photo / grid) valid.
     */
    private void invalidateExpiryRegion(boolean layoutChanged) {
        if (!layoutChanged && !fullBubbleDirty && computeLiveFooterRect(liveFooterRectF)) {
            expiryDirtyRect.set((int) liveFooterRectF.left, (int) liveFooterRectF.top,
                    (int) Math.ceil(liveFooterRectF.right), (int) Math.ceil(liveFooterRectF.bottom));
            invalidate(expiryDirtyRect);
            return;
        }
        markBubbleDirty();
        float pad = 16f * density;
        float footerBandH = footerTextPx() + FOOTER_GAP_DP * density;
        float left = bubbleRect.left;
        float top = bubbleRect.bottom - footerBandH - pad;
        float right = bubbleRect.right + pad;
        float bottom = bubbleRect.bottom + pad;
        if (!mediaPillRect.isEmpty()) {
            left = Math.min(left, mediaPillRect.left - pad);
            top = Math.min(top, mediaPillRect.top - pad);
            right = Math.max(right, mediaPillRect.right + pad);
            bottom = Math.max(bottom, mediaPillRect.bottom + pad);
        }
        if (!mediaFooterRect.isEmpty()) { // v850: time/tick strip under the photo
            top = Math.min(top, mediaFooterRect.top - pad);
            bottom = Math.max(bottom, mediaFooterRect.bottom + pad);
        }
        if (isContact) {
            top = Math.min(top, contactCardRect.top - pad);
        }
        if (isLocation) {
            top = Math.min(top, locationMapRect.top - pad);
        }
        expiryDirtyRect.set((int) left, (int) top, (int) Math.ceil(right), (int) Math.ceil(bottom));
        invalidate(expiryDirtyRect);
    }

    /** Call once the countdown finishes, or for a message with no expiry at all. */
    public void clearExpiry() {
        setExpiryText(null);
    }

    /**
     * Show a link-preview card below the message text — mirrors
     * layout_msg_link_preview.xml (stub_link_preview): domain label,
     * bold title (max 2 lines), and an optional OG-image thumbnail on
     * top. Only meaningful alongside the plain-text bind() mode (mirrors
     * LinkPreviewFetcher only ever being invoked for text messages in
     * the legacy adapter). Caller detects the URL via
     * LinkPreviewFetcher.extractFirstUrl(text), fetches async via
     * LinkPreviewFetcher.fetch() exactly as before, and pushes the
     * result through this setter instead of the ll_link_preview View
     * group. Known simplification vs. the legacy path: the card only
     * appears once the fetch resolves (no reserved "loading" space) —
     * call clearLinkPreview() up front and this only from onResult().
     *
     * @param url      the resolved preview URL (LinkPreviewFetcher.Result.url);
     *                 also used as the click-target and as this view's own
     *                 staleness-guard tag by the caller.
     * @param title    OG title; required in practice (LinkPreviewFetcher never
     *                 returns a Result with an empty title) but null-safe here.
     * @param domain   bare hostname (e.g. "youtube.com"); null/empty just
     *                 skips that row.
     * @param hasThumb whether Result.imageUrl was non-empty — reserves the
     *                 120dp thumbnail band up front so the card doesn't
     *                 resize again once setLinkPreviewThumbBitmap() lands.
     */
    /** Without a description line (channel posts). */
    public void setLinkPreview(String url, @Nullable String title, @Nullable String domain, boolean hasThumb) {
        applyLinkPreview(url, title, domain, "", hasThumb, false);
    }

    public void setLinkPreview(String url, @Nullable String title, @Nullable String domain,
                               @Nullable String description, boolean hasThumb) {
        applyLinkPreview(url, title, domain, description, hasThumb, false);
    }

    /** Skeleton card while metadata is being fetched. YouTube reserves the full card (thumb + lines). */
    public void setLinkPreviewLoading(String url) {
        String host = android.net.Uri.parse(url).getHost();
        if (host == null) host = "";
        if (host.startsWith("www.")) host = host.substring(4);
        applyLinkPreview(url, "", host, "",
                com.callx.app.utils.LinkPreviewFetcher.isYouTube(url), true);
    }

    private void applyLinkPreview(String url, @Nullable String title, @Nullable String domain,
                                  @Nullable String description, boolean hasThumb, boolean loading) {
        final String desc = description != null ? description.replace('\n', ' ').trim() : "";
        // v860: same card already showing -> keep it (and its decoded thumb); no null-thumb + re-record cycle.
        if (this.hasLinkPreview && url != null && !url.isEmpty()
                && url.equals(this.linkPreviewUrl)
                && (title != null ? title : "").equals(this.linkTitle)
                && (domain != null ? domain : "").equals(this.linkDomain)
                && hasThumb == this.linkHasThumb
                && loading == this.linkLoading
                && desc.equals(this.linkDescription)) {
            return;
        }
        this.hasLinkPreview = url != null && !url.isEmpty();
        this.linkPreviewUrl = url != null ? url : "";
        this.linkTitle = title != null ? title : "";
        this.linkDomain = domain != null ? domain : "";
        this.linkHasThumb = hasThumb;
        this.linkDescription = desc;
        this.linkLoading = loading;
        this.linkIsVideo = com.callx.app.utils.LinkPreviewFetcher.isYouTube(url);
        this.linkThumbBitmap = null; // any bitmap from a previously-bound URL no longer applies
        if (requestLayoutIfSizeChanged()) {
            this.linkTitleLayout = null; // recomputed in onMeasure
        }
        invalidate();
    }

    /** Swap in the OG-image thumbnail once Glide decodes it — no full rebind needed. Pass null while still loading / on load failure (placeholder box stays up). */
    public void setLinkPreviewThumbBitmap(@Nullable Bitmap bitmap) {
        // The thumbnail occupies a reserved, fixed-height band decided by
        // setLinkPreview(). Never call requestLayout() here: an async bitmap
        // completion must be a draw-only update, otherwise fast scrolling can
        // re-measure the whole message list once the image arrives.
        if (this.linkThumbBitmap == bitmap) return;
        this.linkThumbBitmap = bitmap;
        invalidate();
    }

    /** Call when the message has no link, the URL has no OG data, or the fetch failed — clears any stale card state on a recycled view. */
    public void clearLinkPreview() {
        // v860: already fully clear -> nothing to reset, nothing to re-record.
        if (!this.hasLinkPreview && this.linkPreviewUrl.isEmpty() && this.linkThumbBitmap == null
                && this.linkTitleLayout == null && this.linkCardHeight == 0) return;
        this.hasLinkPreview = false;
        this.linkPreviewUrl = "";
        this.linkTitle = "";
        this.linkDomain = "";
        this.linkHasThumb = false;
        this.linkLoading = false;
        this.linkIsVideo = false;
        this.linkPressed = false;
        this.linkDescription = "";
        this.linkDescLine = "";
        this.linkThumbBitmap = null;
        this.linkTitleLayout = null;
        this.linkCardHeight = 0;
        requestLayoutIfSizeChanged();
        invalidate();
    }

    // v829: received-side colors resolved once per night-mode state (was 2 ContextCompat.getColor per bind).
    private static int sRcvBrand, sRcvText, sRcvNightKey = -1;
    /** v1410: allocates + configures the reply paints once, on the first reply bound to this view. */
    /** Builds the compact card's cached title/desc/domain lines and returns its height. */
    private int measureCompactLinkCard(int cardW, float footerReserve) {
        linkCardMeasuredW = cardW;
        final int padH = Math.round(9f * density);
        final int textW = Math.max(1, cardW - padH * 2);
        final String titleSrc = linkLoading ? " \n " : !linkTitle.isEmpty() ? linkTitle : linkPreviewUrl;
        sLastKnownLinkTitleWidth = textW;
        final String key = titleSrc.length() + "_" + titleSrc.hashCode() + "_" + textW;
        synchronized (sLinkTitleLayoutCacheLock) { linkTitleLayout = sLinkTitleLayoutCache.get(key); }
        if (linkTitleLayout == null) {
            linkTitleLayout = buildLinkTitleLayout(titleSrc, textW);
            if (linkTitleLayout != null) {
                synchronized (sLinkTitleLayoutCacheLock) { sLinkTitleLayoutCache.put(key, linkTitleLayout); }
            } else {
                linkTitleLayout = StaticLayout.Builder
                        .obtain(titleSrc, 0, titleSrc.length(), linkTitlePaint, textW)
                        .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build();
            }
        }
        int h = (linkHasThumb ? cardW / 2 : 0) + Math.round(8f * density) + linkTitleLayout.getHeight();
        linkDescLine = "";
        if (!linkDescription.isEmpty() || (linkLoading && linkIsVideo)) {
            final String desc = linkIsVideo && linkDescription.startsWith("by ")
                    ? linkDescription.substring(3) : linkDescription;
            linkDescLine = TextUtils.ellipsize(desc, linkDescPaint, textW, TextUtils.TruncateAt.END).toString();
            linkDescPaint.getFontMetrics(linkDomainFmScratch);
            h += Math.round(linkDomainFmScratch.descent - linkDomainFmScratch.ascent) + Math.round(3f * density);
        }
        linkDomainLine = TextUtils.ellipsize(linkDomain, linkDomainPaint,
                Math.max(1f, textW - 19f * density - footerReserve), TextUtils.TruncateAt.END).toString();
        return h + Math.round((5f + 16f + 6f) * density);
    }

    /** Link-card colours follow bubble fill + message text colour (light, dark, custom). Cheap when unchanged. */
    void applyLinkColors() {
        final int bg = bubbleFillColor();
        final int text = textPaint.getColor() | 0xFF000000;
        if (linkColorsReady && bg == linkColorsBg && text == linkColorsText) return;
        linkColorsReady = true;
        linkColorsBg = bg;
        linkColorsText = text;
        final int rgb = text & 0x00FFFFFF;
        linkTitleColor = text;
        linkCardBgPaint.setColor(rgb | 0x14000000);
        linkThumbPlaceholderPaint.setColor(rgb | 0x1F000000);
        linkDescPaint.setColor(rgb | 0x99000000);
        linkPressedPaint.setColor(rgb | 0x1A000000);
        linkDomainPaint.setColor(cardAccent(sent, bg, text));
        if (!channelStyle) {
            final boolean darkBubble = com.callx.app.utils.BubbleColorStore.readableOn(bg) == 0xFFFFFFFF;
            linkCardBgPaint.setColor(darkBubble ? 0x46000000 : rgb | 0x0F000000);
            linkDomainPaint.setColor(rgb | 0xC8000000);
            linkDescPaint.setColor(rgb | 0xA5000000);
            linkBadgePaint.setColor(text);
            linkBadgeTextPaint.setColor(bg | 0xFF000000);
        }
    }

    private void invalidateLinkCard() {
        if (linkCardRect.isEmpty()) { invalidateOverlay(); return; }
        invalidate((int) linkCardRect.left - 2, (int) linkCardRect.top - 2,
                (int) Math.ceil(linkCardRect.right) + 2, (int) Math.ceil(linkCardRect.bottom) + 2);
    }

    private void ensureReplyPaints() {
        if (replyBgPaint != null) return;
        replyBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        replyBarPaint = new Paint();
        replySenderPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        replyTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        replySenderPaint.setTextSize(spToPx(REPLY_SENDER_SIZE_SP));
        replySenderPaint.setFakeBoldText(true);
        replyTextPaint.setTextSize(spToPx(REPLY_TEXT_SIZE_SP));
        replyColorsKey = Integer.MIN_VALUE;   // force the colour pass: the paints are brand new
    }

    private int replyColorsKey = -1; // 0/1 sent, | night<<1 ; skips the 5 setColor calls on same-state rebinds

    private void resolveReplyColors(Context ctx) {
        com.callx.app.utils.BubbleColorStore.ensureLoaded(ctx);
        // v930: epoch (uiMode + colour version) instead of a per-call getConfiguration() read.
        final int epoch = sent ? com.callx.app.utils.BubbleColorStore.sEpochSent
                : com.callx.app.utils.BubbleColorStore.sEpochRecv;   // v931: per-side
        if (!sent && sRcvNightKey != epoch) {
            sRcvBrand = androidx.core.content.ContextCompat.getColor(ctx, com.callx.app.core.R.color.brand_primary);
            sRcvText = androidx.core.content.ContextCompat.getColor(ctx, com.callx.app.core.R.color.bubble_received_text);
            sRcvNightKey = epoch;
        }
        // v928: key also carries the bubble-colour version so a colour change re-resolves these paints.
        final int key = (sent ? 1 : 0) | (epoch << 1);
        if (key == replyColorsKey) return;
        replyColorsKey = key;
        // v928: when the user picked a custom bubble colour every overlay colour is derived from it
        // (contrast-safe); with the default theme these all return the original constants unchanged.
        final boolean replyPaints = replyBgPaint != null;   // v1410: false until the first reply is bound
        if (sent) {
            if (replyPaints) {
                replyBgPaint.setColor(com.callx.app.utils.BubbleColorStore.replyBg(true, SENT_REPLY_BG));
                replyBarPaint.setColor(com.callx.app.utils.BubbleColorStore.accent(true, readableAccent(SENT_REPLY_BAR)));
                replySenderPaint.setColor(com.callx.app.utils.BubbleColorStore.accent(true, readableAccent(SENT_REPLY_SENDER)));
                replyTextPaint.setColor(com.callx.app.utils.BubbleColorStore.replyText(true,
                        com.callx.app.utils.BubbleColorStore.readableOn(bubbleFillColor()) == 0xFFFFFFFF
                                ? SENT_REPLY_TEXT : 0xDD111B21));
            }
        } else {
            if (replyPaints) {
                replyBgPaint.setColor(com.callx.app.utils.BubbleColorStore.replyBg(false, RECEIVED_REPLY_BG));
                replyBarPaint.setColor(com.callx.app.utils.BubbleColorStore.accent(false, sRcvBrand));
                replySenderPaint.setColor(com.callx.app.utils.BubbleColorStore.accent(false, sRcvBrand));
                replyTextPaint.setColor(com.callx.app.utils.BubbleColorStore.replyText(false, sRcvText));
            }
        }
    }

    /**
     * Returns the shared, process-wide bubble background for
     * (sent, isMediaTail) — built once per process and reused by every
     * message row across every chat screen, instead of being rebuilt
     * per-bind/per-instance. Only 4 combinations exist in the whole app
     * (sent × normal-or-media tail radius), so this is a plain 4-slot
     * pool keyed by index, not a general LRU-style cache.
     *
     * v33 note preserved: the media-tail variant exists because single
     * image/video bubbles want a sharper, more visible corner poking out
     * from behind the media rect (MEDIA_TAIL_RADIUS_DP vs TAIL_RADIUS_DP).
     */
    private static void ensureBubblePool(Context ctx, float density) {
        final int epoch = com.callx.app.utils.BubbleColorStore.sEpoch;
        if (epoch == sBubblePoolEpoch && density == sBubblePoolDensity) return;
        com.callx.app.utils.BubbleColorStore.ensureLoaded(ctx);
        sBubblePoolEpoch = epoch;
        final int sentColor = com.callx.app.utils.BubbleColorStore.bubbleColor(true,
                androidx.core.content.ContextCompat.getColor(ctx, com.callx.app.core.R.color.bubble_sent));
        final int receivedColor = com.callx.app.utils.BubbleColorStore.bubbleColor(false,
                androidx.core.content.ContextCompat.getColor(ctx, com.callx.app.core.R.color.bubble_received));
        if (density != sBubblePoolDensity
                || sentColor != sBubblePoolSentColor
                || receivedColor != sBubblePoolReceivedColor) {
            // Density changed or the bubble colours changed (day/night / Apply) — invalidate the whole pool.
            java.util.Arrays.fill(BUBBLE_DRAWABLE_POOL, null);
            com.callx.app.debug.BubblePerfStats.colorPool();
            sBubblePoolDensity = density;
            sBubblePoolSentColor = sentColor;
            sBubblePoolReceivedColor = receivedColor;
            // v933: shared RenderNodes are keyed by drawable identity — the old ones can never match again,
            // so drop them now instead of letting them squat in the LRU (main thread only, like all SHARED_NODES use).
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) clearSharedBubbleNodes();
        }
    }

    /**
     * v931: MAIN THREAD, call right after BubbleColorStore.apply() (pass an Activity context so day/night
     * resolves correctly). Rebuilds the 4 shared bubble drawables now instead of during the first bind.
     */
    public static void prewarmBubblePool(@NonNull Context ctx) {
        final float d = ctx.getResources().getDisplayMetrics().density;
        ensureBubblePool(ctx, d);
        android.os.Trace.beginSection("BubbleColor#prewarmPool");
        try {
            for (int idx = 0; idx < 4; idx++) {
                if (BUBBLE_DRAWABLE_POOL[idx] != null) continue;
                final boolean snt = (idx & 2) != 0;
                final BubbleTailDrawable gd = new BubbleTailDrawable(snt, (idx & 1) != 0);
                gd.configure(snt ? sBubblePoolSentColor : sBubblePoolReceivedColor, CORNER_RADIUS_DP * d,
                        TAIL_W_DP * d, TAIL_H_DP * d, d);
                BUBBLE_DRAWABLE_POOL[idx] = gd;
            }
        } finally { android.os.Trace.endSection(); }
    }

    private BubbleTailDrawable sharedBubbleDrawable(Context ctx, boolean sent, boolean isMediaTail, float density) {
        // v929: every bind path calls this AFTER setting its text/accent paints, so this stamp means
        // "this view's colours are current for that bubble-colour version" (see refreshBubbleColors()).
        boundEpoch = sent ? com.callx.app.utils.BubbleColorStore.sEpochSent
                : com.callx.app.utils.BubbleColorStore.sEpochRecv;   // v931: per-side stamp
        boundInsetEpoch = com.callx.app.utils.BubbleColorStore.sInsetEpoch;   // v1427: bind measures with the current gap
        // v930/v931: ONE epoch compare (uiMode + colour version) + density; rebuild logic lives in ensureBubblePool().
        ensureBubblePool(ctx, density);
        final int sentColor = sBubblePoolSentColor;
        final int receivedColor = sBubblePoolReceivedColor;
        // 4 shared instances: (sent x tail). isMediaTail no longer changes the shape —
        // the old "sharper media corner" is now the real tail on the run's first bubble.
        final boolean tail = bubbleTailShown;
        bubbleDrawableTail = tail;
        if (channelStyle) return channelBubbleDrawable(ctx, tail, density);   // v1469: neutral channel bubble, never the user's chat colour
        int idx = (sent ? 2 : 0) | (tail ? 1 : 0);
        BubbleTailDrawable gd = BUBBLE_DRAWABLE_POOL[idx];
        if (gd == null) {
            gd = new BubbleTailDrawable(sent, tail);
            gd.configure(sent ? sentColor : receivedColor, CORNER_RADIUS_DP * density,
                    TAIL_W_DP * density, TAIL_H_DP * density, density);
            BUBBLE_DRAWABLE_POOL[idx] = gd;
        }
        return gd;
    }

    /**
     * Computes the image-media slot's width/height in px, WhatsApp/
     * Telegram-style: derived from the real image's aspect ratio
     * (mediaAspectRatio) instead of a fixed square, then clamped to
     * MEDIA_MIN_WIDTH_DP..min(MEDIA_MAX_WIDTH_DP, maxWidthPx) and
     * MEDIA_MIN_HEIGHT_DP..MEDIA_MAX_HEIGHT_DP. While the ratio is still
     * unknown (mediaAspectRatio <= 0f — bitmap not decoded yet for this
     * bind), falls back to the legacy MEDIA_SIZE_DP square so the
     * placeholder box looks exactly like it always did.
     *
     * @param maxWidthPx the bubble's own available content width (same cap
     *                   text/caption content already respects) — a very
     *                   wide landscape photo must not force the bubble
     *                   wider than the chat column allows.
     * @param outWH      {width, height} written in px.
     */
    // Fallback aspect for the rare case where mediaAspectRatio is truly
    // unknown (a message sent before mediaWidth/mediaHeight metadata
    // existed, AND this exact URL has never been decoded before in this
    // process — so MEDIA_ASPECT_CACHE has nothing either). 4:3 is a much
    // closer average-photo guess than a hard 1:1 square, so even this
    // last-resort placeholder doesn't look like a generic box. Once the
    // real bitmap decodes, setMediaBitmap() relayouts to the true ratio
    // exactly as before — this only changes what the one-time fallback
    // looks like, not the underlying flow.
    private static final float FALLBACK_ASPECT_RATIO = 4f / 3f;

    private void computeMediaSize(int maxWidthPx, int[] outWH) {
        if (isVideoNote) {   // circular video message: fixed square slot (the circle's bounding box)
            int s = Math.max(1, Math.min(Math.round(com.callx.app.utils.VideoNote.BUBBLE_DP * density), maxWidthPx));
            outWH[0] = s;
            outWH[1] = s;
            return;
        }
        if (isStickerBubble) {   // sticker / big emoji: small fixed square, never the photo-sized 4:3 slot
            int s = Math.max(1, Math.min(Math.round(STICKER_SLOT_DP * density), maxWidthPx));
            outWH[0] = s;
            outWH[1] = s;
            return;
        }
        if (wideMedia) {   // v1465: channel posts — photo/video fills the (wide) bubble
            computeMediaSizeWide(mediaAspectRatio, density, maxWidthPx, outWH);
            return;
        }
        computeMediaSizeStatic(mediaAspectRatio, density, maxWidthPx, outWH);
    }

    /** v1465: channel-only. Largest box of the real aspect ratio that fits maxWidthPx x WIDE_MEDIA_MAX_HEIGHT_DP. */
    static void computeMediaSizeWide(float mediaAspectRatio, float density, int maxWidthPx, int[] outWH) {
        float ratio = mediaAspectRatio > 0f ? mediaAspectRatio : FALLBACK_ASPECT_RATIO;
        int maxW = Math.max(1, maxWidthPx);
        int maxH = Math.round(WIDE_MEDIA_MAX_HEIGHT_DP * density);
        int minH = Math.round(MEDIA_MIN_HEIGHT_DP * density);
        int w = maxW;
        int h = Math.round(w / ratio);
        if (h > maxH) { h = maxH; w = Math.round(h * ratio); }
        if (h < minH) h = minH;
        outWH[0] = Math.max(1, Math.min(maxW, w));
        outWH[1] = h;
    }

    /** v878: same slot maths as {@link #computeMediaSize}, usable off-view (blur pre-warm, any thread). */
    static void computeMediaSizeStatic(float mediaAspectRatio, float density, int maxWidthPx, int[] outWH) {
        float ratio = mediaAspectRatio > 0f ? mediaAspectRatio : FALLBACK_ASPECT_RATIO;
        int maxW = Math.min(Math.round(MEDIA_MAX_WIDTH_DP * density), Math.max(1, maxWidthPx));
        int minW = Math.min(Math.round(MEDIA_MIN_WIDTH_DP * density), maxW);
        int minH = Math.round(MEDIA_MIN_HEIGHT_DP * density);
        int maxH = Math.round(MEDIA_MAX_HEIGHT_DP * density);

        int w, h;
        if (ratio >= 1f) {
            // Landscape or square — lead with width, capped at maxW.
            w = maxW;
            h = Math.round(w / ratio);
            if (h < minH) {
                h = minH;
                w = Math.round(h * ratio);
            }
        } else {
            // Portrait — lead with height, capped at maxH.
            h = maxH;
            w = Math.round(h * ratio);
            if (w < minW) {
                w = minW;
                h = Math.round(w / ratio);
            }
        }
        outWH[0] = Math.max(minW, Math.min(maxW, w));
        outWH[1] = Math.max(minH, Math.min(maxH, h));
    }

    /**
     * v878: pre-compute the adaptive blur of a ThumbHash placeholder for the slot this message will get
     * (ratio 0 = unknown -> 4:3 fallback, same as the view). Any thread; best-effort.
     */
    public static void prewarmPlaceholderBlur(@Nullable Bitmap placeholder, float aspectRatio,
                                              int maxWidthPx, float density) {
        if (placeholder == null || density <= 0f) return;
        final int[] wh = new int[2];
        computeMediaSizeStatic(aspectRatio, density, maxWidthPx, wh);
        MediaRenderer.prewarmPlaceholderBlur(placeholder, wh[0], wh[1], density);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        lastWSpec = widthMeasureSpec; lastHSpec = heightMeasureSpec; hasLastSpec = true;   // v891
        if (!com.callx.app.debug.OpenPerfLog.collecting && !com.callx.app.debug.BubblePerfStats.on) {
            // Release fast path: no nanoTime / Trace / lock per measure.
            onMeasureInner(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        final long _t = System.nanoTime();
        android.os.Trace.beginSection("Bubble#measure"); // v862: visible in Perfetto / TraceSectionMetric
        try {
            onMeasureInner(widthMeasureSpec, heightMeasureSpec);
        } finally {
            android.os.Trace.endSection();
        }
        final long _dt = System.nanoTime() - _t;
        com.callx.app.debug.OpenPerfLog.acc("bubble.onMeasure", _dt);
        if (com.callx.app.debug.BubblePerfStats.on) { com.callx.app.debug.BubblePerfStats.measure(_dt); if (isAudio) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_MEAS_AUDIO, _dt); }
    }

    private void onMeasureInner(int widthMeasureSpec, int heightMeasureSpec) {
        final int insetPx = Math.round(com.callx.app.utils.BubbleColorStore.sMediaInsetDp * density);   // v1427: read once per measure
        int parentWidth = MeasureSpec.getSize(widthMeasureSpec);
        // WhatsApp-style group-avatar column — reserved only for received
        // group messages (hasGroupSenderAvatar, set by
        // setGroupSenderAvatarVisible()). Subtracted from maxBubbleWidth
        // (not just applied as a bubbleLeft offset) so bubbleWidth/
        // maxTextWidth below are sized to actually fit inside
        // parentWidth - avatarColW instead of overflowing off the row's
        // end once bubbleLeft is shifted right by this same amount.
        int avatarColW = hasGroupSenderAvatar
                ? Math.round((GROUP_AVATAR_SIZE_DP + GROUP_AVATAR_GAP_DP) * density) : 0;
        int maxBubbleWidth = Math.round(parentWidth * maxBubbleWidthFraction) - avatarColW;   // channel: 0.97 (forward pill sits BELOW the bubble now)
        int hPad = Math.round(H_PADDING_DP * density);
        int vPad = Math.round(V_PADDING_DP * density);
        int footerHeight = Math.round(footerTextPx() + (FOOTER_GAP_DP + 4f) * density); // +4dp: room for own-row time at FOOTER_BOTTOM_GAP_DP
        footerInlineWithText = false; // only the plain-text branch below may flip this on
        captionFooterInline = false;  // only the media / album caption branches may flip this on
        // hasLongText/readMoreRect drive the "Read more/Read less" strip for
        // plain-text bubbles AND media/media-group captions (all three reuse
        // these same fields — see each branch below). Reset here so a
        // recycled view that last drew, say, a contact card or a short
        // captionless image never carries a stale true/rect into this bind;
        // only the branches that actually have collapsible text turn it
        // back on.
        hasLongText = false;
        int maxTextWidth = Math.max(1, maxBubbleWidth - hPad * 2);
        // PERF: keep the background-precompute cache's target width in sync
        // with what real bubbles are actually being measured at — see the
        // cache javadoc near the textPaint fields above.
        sLastKnownMaxTextWidth = maxTextWidth;
        sBaseTextWidth = Math.max(1, maxTextWidth + avatarColW);   // v1442: gutter-free column, never flaps

        // ── Pinned label / group sender-name (+ broadcast badge, which
        // reuses the same row via setGroupSender) / forwarded label — all
        // sit above the bubble entirely, so they shift bubbleTop down
        // rather than participating in bubbleHeight. Row 1 (pinned at
        // top-end, sender-name at top-start) shares one reserved band
        // sized to whichever of the two is taller; forwarded stacks in
        // its own row directly below row 1 — mirrors tv_forwarded's
        // constraintTop_toBottomOf tv_sender_name in the legacy layout. ──
        int labelGap = Math.round(PINNED_LABEL_GAP_DP * density);
        int row1Height = 0;
        if (isPinned) {
            ensurePinnedMetrics();
            pinnedLabelHeight = Math.round(pinnedLabelFmScratch.descent - pinnedLabelFmScratch.ascent);
            pinnedLabelWidth = pinnedWidthCache;
            row1Height = Math.max(row1Height, pinnedLabelHeight);
        } else {
            pinnedLabelHeight = 0;
            pinnedLabelWidth = 0;
        }
        // v1335: Telegram-style — on bubbles that draw a body, the name row lives INSIDE the bubble's top band.
        // Bubbleless cards (contact/location/reel/view-once/seen/call/sticker/video-note) keep the old strip above.
        nameInside = hasGroupSender && !isContact && !isLocation && !isReelShare && !isViewOnce
                && !isSeenBubble && !isCallEntry && !isPoll && !(isMedia && (isVideoNote || isStickerBubble));
        if (hasGroupSender) {
            // v1129: static per-text-size metrics (no JNI getFontMetrics, no measureText per measure);
            // groupSenderWidth is maintained by setGroupSender() from the name-width cache.
            GroupSenderTextMetrics.ensureName(groupSenderPaint, groupSenderFmScratch);
            groupSenderTextHeight = GroupSenderTextMetrics.sNameTextH;
            if (!nameInside) row1Height = Math.max(row1Height, groupSenderTextHeight);
            groupSenderNameCenterOffset = GroupSenderTextMetrics.sNameCenterOff; // baseline-relative; badge pill centres on it
        } else {
            groupSenderTextHeight = 0;
        }
        nameInH = nameInside
                ? Math.round(NAME_IN_TOP_PAD_DP * density) + groupSenderTextHeight + Math.round(NAME_IN_GAP_DP * density)
                : 0;
        groupBadgeGeomValid = false;

        int aboveExtra = 0;
        if (row1Height > 0) {
            ensurePinnedMetrics();
            GroupSenderTextMetrics.ensureName(groupSenderPaint, groupSenderFmScratch);
            pinnedBaselineY = row1Height - pinnedLabelFmScratch.descent;
            groupSenderBaselineY = row1Height - GroupSenderTextMetrics.sNameDescent;
            groupSenderNameCenterY = groupSenderBaselineY + groupSenderNameCenterOffset;
            aboveExtra = row1Height + labelGap;
        }

        if (hasForwarded) {
            final float fwSize = forwardedPaint.getTextSize();
            if (fwSize != fwSizeCache || !forwardedText.equals(fwTextCache)) {   // v1318: JNI only when text/size changes
                forwardedPaint.getFontMetrics(forwardedFmScratch);
                fwWidthCache = forwardedPaint.measureText(forwardedText);
                fwSizeCache = fwSize; fwTextCache = forwardedText;
            }
            Paint.FontMetrics ffm = forwardedFmScratch;
            forwardedTextHeight = Math.round(ffm.descent - ffm.ascent);
            forwardedTextWidth = fwWidthCache;
            forwardedBaselineY = aboveExtra + forwardedTextHeight - ffm.descent;
            aboveExtra += forwardedTextHeight + labelGap;
        } else {
            forwardedTextHeight = 0;
            forwardedTextWidth = 0;
        }
        int pinnedTopExtra = aboveExtra;

        // ── Reply-preview box — measured the same way regardless of
        // isMedia; a reply strip can sit above either a text or an image
        // bubble. ──
        int replyBoxContentWidth = 0;
        if (hasReply) {
            int replyMargin = replyMarginPx();
            int replyBar = Math.round(REPLY_BAR_WIDTH_DP * density);
            int replyPadH = Math.round(REPLY_PADDING_H_DP * density);
            int replyPadV = Math.round(REPLY_PADDING_V_DP * density);
            int replyThumbSize = hasThumbSlot() ? Math.round(REPLY_THUMB_SIZE_DP * density) : 0;
            int replyThumbMargin = hasThumbSlot() ? Math.round(REPLY_THUMB_MARGIN_DP * density) : 0;

            int replyTextColMaxWidth = Math.max(1, maxTextWidth - replyBar - replyPadH * 2
                    - replyThumbSize - replyThumbMargin * 2);

            // Self-calibrate for background precompute — see
            // precomputeReplyLayoutIfPossible() javadoc.
            if (replyThumb != null) {
                sLastKnownReplyWidthWithThumb = replyTextColMaxWidth;
            } else {
                sLastKnownReplyWidthNoThumb = replyTextColMaxWidth;
            }

            // PERF ADV: try the background-precomputed cache first. Color is
            // NOT applied here — see the cache javadoc; it's applied fresh
            // right before every draw() call instead, so a shared cached
            // layout can never show a stale/wrong direction's color.
            CachedReplyLayout cachedReply;
            String replyKey = replyCacheKey(replySenderName != null ? replySenderName : "",
                    replyText != null ? replyText : "", replyTextColMaxWidth);
            synchronized (sReplyLayoutCacheLock) {
                cachedReply = sReplyLayoutCache.get(replyKey);
            }
            if (cachedReply != null) {
                replySenderLayout = cachedReply.senderLayout;
                replyTextLayout = cachedReply.textLayout;
            } else {
                replySenderLayout = StaticLayout.Builder
                        .obtain(replySenderName, 0, replySenderName.length(), replySenderPaint, replyTextColMaxWidth)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setMaxLines(1)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .setIncludePad(false)
                        .build();
                replyTextLayout = StaticLayout.Builder
                        .obtain(replyText, 0, replyText.length(), replyTextPaint, replyTextColMaxWidth)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setMaxLines(2)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .setIncludePad(false)
                        .build();
            }

            int replyTextColWidth = Math.max(maxLineWidth(replySenderLayout), maxLineWidth(replyTextLayout));
            int replyTextColHeight = replySenderLayout.getHeight() + replyTextLayout.getHeight();

            int replyInnerHeight = Math.max(replyTextColHeight + replyPadV * 2, replyThumbSize);
            replyBoxHeight = Math.max(Math.round(REPLY_MIN_HEIGHT_DP * density), replyInnerHeight) + replyMargin * 2;
            replyBoxContentWidth = replyBar + replyTextColWidth + replyPadH * 2
                    + (hasThumbSlot() ? replyThumbSize + replyThumbMargin * 2 : 0);
        } else {
            replyBoxHeight = 0;
        }
        int replyGap = replyGapPx();
        headH = nameInH + replyBoxHeight;   // v1335

        int bubbleContentWidth;
        int bubbleHeight;
        // Set (>=0) only inside the isMedia branch below — overrides the
        // hPad used in the shared "bubbleWidth = bubbleContentWidth +
        // pad*2" line further down, and is reused again at the mediaRect
        // layout step near the bottom of this method. See
        // MEDIA_TIGHT_INSET_DP's doc.
        int mediaWidthPad = -1;

        if (isMedia) {
            // ── Image bubble — WhatsApp/Telegram-style dynamic size: the
            // slot's width/height come from the real image's aspect ratio
            // (clamped between MEDIA_MIN_*_DP/MEDIA_MAX_*_DP) instead of a
            // fixed 180dp square, so a portrait photo gets a tall bubble, a
            // landscape photo gets a wide one, and neither is centerCrop'd
            // away — see computeMediaSize(). ──
            computeMediaSize(maxTextWidth, mediaSizeOut);
            int mediaW = mediaSizeOut[0];
            int mediaH = mediaSizeOut[1];
            measuredMediaH = mediaH;   // v1465: wide (channel) slots depend on the width input, so layout reuses this
            int captionWidth = 0;
            int captionBlockHeight = 0;

            if (mediaHasCaption) {
                float captionFooterReserve = footerTimeTextWidth()
                        + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                        + FOOTER_GAP_DP * density
                        + expiryReserveWidth();
                // PERF: media captions are plain runs of text measured at the
                // exact same maxTextWidth a text bubble uses, so they can
                // share the SAME background-precomputed cache (see the
                // plain-text branch below + entityToModel()'s precompute
                // call) instead of needing a dedicated cache — a caption
                // that was precomputed off the UI thread skips the
                // StaticLayout.Builder...build() line-breaking cost here
                // entirely.
                CachedTextLayout cachedCaption = null;
                if (!messageText.isEmpty()) {
                    long capCacheKey = textLayoutKey(messageText, maxTextWidth, sent);
                    cachedCaption = getCachedText(capCacheKey, messageText);
                    if (cachedCaption == null) {
                        // v1454: a miss is baked INTO the cache (own paint), so the next measure is a hit.
                        if (emojiCompatReady() || !hasNonAscii(messageText)) bakeTextLayout(messageText, messageTextSpanned, maxTextWidth, sent);
                        cachedCaption = getCachedText(capCacheKey, messageText);
                    }
                }
                if (cachedCaption != null) {
                    textLayout = cachedCaption.layout;
                    textLayout.getPaint().setColor(textPaint.getColor());
                } else {
                    textLayout = StaticLayout.Builder
                            .obtain(messageTextSpanned, 0, messageTextSpanned.length(), textPaint, maxTextWidth)
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                            .setLineSpacing(0f, 1f)
                            .setIncludePad(false)
                            // v1442 PERF: identical to the precompute build (greedy, no hyphenation) -> faster miss,
                            // and a hit/miss can never break lines differently.
                            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                            .build();
                }

                // ── Read-more / Read-less collapse (media caption) ────────
                // Same MAX_COLLAPSED_LINES truncation as the plain-text
                // bubble path — a long caption gets ellipsized with a
                // tappable "Read more ▼" strip; isTextExpanded (keyed off
                // the message id by the adapter) drives which layout wins.
                hasLongText = (cachedCaption != null ? cachedCaption.lineCount : textLayout.getLineCount()) > MAX_COLLAPSED_LINES;
                int capW = -1, capLastW = 0;   // v891: O(1) measure for cached caption layouts
                if (cachedCaption != null) {
                    if (hasLongText && !isTextExpanded) {
                        StaticLayout col = cachedCaption.collapsedUsed();
                        if (col != null) {
                            textLayout = col;
                            capW = cachedCaption.collapsedMaxLineW();
                            capLastW = cachedCaption.collapsedLastLineW();
                        }
                    } else {
                        capW = cachedCaption.maxLineW;
                        capLastW = cachedCaption.lastLineW;
                    }
                }
                if (hasLongText && !isTextExpanded && capW < 0) {
                    StaticLayout col = buildCollapsedLayout(messageTextSpanned, textPaint, maxTextWidth, textLayout);
                    if (col != null) textLayout = col;
                }
                if (capW < 0) {
                    capW = maxLineWidth(textLayout);
                    capLastW = (int) Math.ceil(textLayout.getLineWidth(textLayout.getLineCount() - 1));
                }

                textLayout = limitExpanded(textLayout);
                captionWidth = capW;
                int lastLineW = capLastW;
                captionWidth = Math.max(captionWidth, (int) (lastLineW + captionFooterReserve));
                if (hasLongText) captionWidth = maxTextWidth;   // v1581: same width collapsed and expanded
                int captionReadMoreRowH = hasLongText ? Math.round(READ_MORE_ROW_HEIGHT_DP * density) : 0;
                captionFooterInline = canInlineCaptionFooter(textLayout, lastLineW, captionFooterReserve, maxTextWidth);
                captionBlockHeight = Math.round(MEDIA_CAPTION_GAP_DP * density)
                        + textLayout.getHeight() + captionReadMoreRowH + vPad
                        + (captionFooterInline ? 0 : footerHeight);
                footerReserveWidth = captionFooterReserve;
            } else {
                textLayout = null;
                hasLongText = false;
            }

            // WhatsApp-level approach: when the media itself is the widest
            // piece of content (the normal case — captions/replies rarely
            // exceed MEDIA_MAX_WIDTH_DP), the bubble hugs the image/video
            // almost edge-to-edge via MEDIA_TIGHT_INSET_DP instead of the
            // usual hPad text padding. If a caption or reply preview is
            // actually wider than the media, the bubble falls back to the
            // normal hPad-padded width for that content (the media rect
            // then simply stretches to match at the layout step below).
            int textDrivenContentWidth = Math.max(replyBoxContentWidth, captionWidth);
            // v1454: caption sits at hPad, so it must fit inside the media frame minus that padding.
            boolean mediaDrivesWidth = mediaHasCaption
                    ? mediaW + insetPx * 2 >= textDrivenContentWidth + hPad * 2
                    : mediaW >= textDrivenContentWidth;
            bubbleContentWidth = Math.min(mediaDrivesWidth ? mediaW : textDrivenContentWidth, maxTextWidth);
            mediaWidthPad = mediaDrivesWidth
                    ? insetPx
                    : hPad;
            if (mediaHasCaption && !mediaDrivesWidth) {
                // Long caption drives the width: keep the bubble as wide, stretch the media so side gap = top gap.
                bubbleContentWidth += (hPad - insetPx) * 2;
                mediaWidthPad = insetPx;
            }

            // Captionless images get a tight WhatsApp-style margin around
            // the image; captioned images get the same tight top/bottom
            // media margin plus the caption+footer block below (footer
            // overlay is skipped when there's a caption — see onDraw —
            // matching the text-bubble footer placement).
            int mediaTightVPad = insetPx;
            final int voiceStripH = hasVoiceStrip() ? Math.round(VOICE_STRIP_HEIGHT_DP * density)
                    : 0; // time/tick overlay the photo
            bubbleHeight = headH + replyGap + mediaTightVPad + mediaH + voiceStripH + mediaTightVPad + captionBlockHeight;

        } else if (isReelShare) {
            // ── Reel-share card — bubbleless (matches legacy
            // layout_msg_reel_share.xml: "No bubble background — ll_bubble
            // bg is set to null at runtime for reel_share type") and the
            // same precedent as the contact/location cards below. No tight-
            // inset frame here: an earlier pass wrapped this in the normal
            // chat bubbleDrawable with a thin MEDIA_TIGHT_INSET_DP margin,
            // but that background's own corner/tail shape doesn't match the
            // card's REEL_CORNER_RADIUS_DP rounding, so it peeked out from
            // behind the card's rounded corners. Card sits flush against
            // bubbleLeft/bubbleTop with no background drawn beneath it.
            int cardW = Math.round(REEL_CARD_WIDTH_DP * density);
            int cardH = Math.round(REEL_CARD_HEIGHT_DP * density);

            if (reelHasCaption) {
                int captionMaxW = Math.max(1, cardW
                        - Math.round((REEL_BOTTOM_PAD_H_DP + REEL_BOTTOM_PAD_END_DP) * density));
                // PERF: calibrate precomputeReelCaptionLayoutIfPossible()'s
                // target width — see that cache's javadoc above.
                sLastKnownReelCaptionWidth = captionMaxW;
                String reelCapKey = reelCaptionText.length() + "_" + reelCaptionText.hashCode()
                        + "_" + captionMaxW;
                StaticLayout cachedReelCaption;
                synchronized (sReelCaptionLayoutCacheLock) {
                    cachedReelCaption = sReelCaptionLayoutCache.get(reelCapKey);
                }
                if (cachedReelCaption != null) {
                    reelCaptionLayout = cachedReelCaption;
                } else {
                    // PERF: shared builder (see javadoc above) — not the
                    // instance's own reelCaptionPaint field, since this
                    // result gets stored in the static cache.
                    reelCaptionLayout = buildReelCaptionLayout(reelCaptionText, captionMaxW);
                    if (reelCaptionLayout != null) {
                        synchronized (sReelCaptionLayoutCacheLock) {
                            sReelCaptionLayoutCache.put(reelCapKey, reelCaptionLayout);
                        }
                    }
                }
            } else {
                reelCaptionLayout = null;
            }

            bubbleContentWidth = Math.max(cardW - hPad * 2, replyBoxContentWidth);
            bubbleHeight = headH + replyGap + cardH;
            // mediaWidthPad left at its default (-1 → falls back to hPad in
            // the shared "bubbleWidth = bubbleContentWidth + pad*2" formula
            // below), same as the contact/location cards, so bubbleWidth
            // resolves to exactly cardW with no extra frame.

        } else if (isContact) {
            // ── Contact-share card (fixed 165dp wide, wrap_content height) ──
            // Height = top section + divider + button row, exactly like
            // item_msg_contact.xml's stacked LinearLayout — no vPad, no
            // footer row (no timestamp/tick at all for this type).
            int cardW = Math.round(contactCardWidthDp() * density);
            int cardH = Math.round((contactTopHeightDp() + CONTACT_DIVIDER_HEIGHT_DP
                    + contactButtonHeightDp()) * density);

            bubbleContentWidth = Math.max(cardW - hPad * 2, replyBoxContentWidth);
            bubbleHeight = headH + replyGap + cardH;

        } else if (isLocation) {
            // ── Location-share card (fixed 165dp wide, wrap_content height) ──
            // Height = map header + divider + address strip (up to 2
            // lines) + divider + button row, exactly like
            // item_msg_location.xml's stacked LinearLayout — no vPad, no
            // footer row (no timestamp/tick at all for this type, same
            // as the contact card).
            int cardW = Math.round(LOCATION_CARD_WIDTH_DP * density);
            float mapH = LOCATION_MAP_HEIGHT_DP * density;
            float dividerH = LOCATION_DIVIDER_HEIGHT_DP * density;
            float btnH = LOCATION_BUTTON_HEIGHT_DP * density;
            float addrPadH = LOCATION_ADDRESS_PAD_H_DP * density;
            int addrMaxW = Math.max(1, cardW - Math.round(addrPadH * 2));
            // PERF: calibrate precomputeLocationAddressLayoutIfPossible()'s
            // target width — see that cache's javadoc above.
            sLastKnownLocationAddressWidth = addrMaxW;
            String addrCacheKey = locationAddress.length() + "_" + locationAddress.hashCode()
                    + "_" + addrMaxW;
            StaticLayout cachedAddr;
            synchronized (sLocationAddressLayoutCacheLock) {
                cachedAddr = sLocationAddressLayoutCache.get(addrCacheKey);
            }
            if (cachedAddr != null) {
                locationAddressLayout = cachedAddr;
            } else {
                // PERF: shared builder (see javadoc above) — not the
                // instance's own locationAddressTextPaint field, since this
                // result gets stored in the static cache.
                locationAddressLayout = buildLocationAddressLayout(locationAddress, addrMaxW);
                if (locationAddressLayout == null) {
                    // Never let a build failure affect anything — fall back
                    // to a synchronous build exactly as before this cache.
                    locationAddressLayout = StaticLayout.Builder
                            .obtain(locationAddress, 0, locationAddress.length(), locationAddressTextPaint, addrMaxW)
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                            .setMaxLines(2)
                            .setEllipsize(TextUtils.TruncateAt.END)
                            .setIncludePad(false)
                            .build();
                } else {
                    synchronized (sLocationAddressLayoutCacheLock) {
                        sLocationAddressLayoutCache.put(addrCacheKey, locationAddressLayout);
                    }
                }
            }
            float addrBlockH = LOCATION_ADDRESS_PAD_TOP_DP * density + locationAddressLayout.getHeight()
                    + LOCATION_ADDRESS_PAD_BOTTOM_DP * density;
            int cardH = Math.round(mapH + dividerH + addrBlockH + dividerH + btnH);

            bubbleContentWidth = Math.max(cardW - hPad * 2, replyBoxContentWidth);
            bubbleHeight = headH + replyGap + cardH;

        } else if (isViewOnce) {
            // ── View-once card — bubbleless, own solid colour, sized per
            // variant to roughly match the legacy fixed-width layouts. ──
            float cardW;
            float pad;
            switch (viewOnceVariant) {
                case VIEW_ONCE_WAITING:
                    cardW = VO_WIDTH_WAITING_DP * density;
                    pad = VO_PAD_WAITING_DP * density;
                    viewOnceIconPaint.setTextSize(VO_ICON_WAITING_SP * density);
                    viewOnceLabelPaint.setTextSize(VO_WAITING_LABEL_SP * density);
                    viewOnceLabelPaint.setColor(VO_WAITING_LABEL_COLOR);
                    viewOnceTimePaint.setColor(VO_TIME_WAITING_COLOR);
                    break;
                case VIEW_ONCE_EXPIRED:
                    cardW = VO_WIDTH_EXPIRED_DP * density;
                    pad = VO_PAD_EXPIRED_DP * density;
                    viewOnceIconPaint.setTextSize(VO_ICON_EXPIRED_SP * density);
                    viewOnceLabelPaint.setTextSize(VO_EXPIRED_LABEL_SP * density);
                    viewOnceLabelPaint.setColor(VO_EXPIRED_LABEL_COLOR);
                    viewOnceTimePaint.setColor(VO_TIME_COLOR);
                    break;
                default:
                    cardW = VO_WIDTH_RECEIVED_DP * density;
                    pad = VO_PAD_RECEIVED_DP * density;
                    viewOnceIconPaint.setTextSize(VO_ICON_TEXT_SP * density);
                    viewOnceLabelPaint.setTextSize(VO_LABEL_TEXT_SP * density);
                    viewOnceLabelPaint.setColor(VO_LABEL_COLOR);
                    viewOnceTimePaint.setColor(VO_TIME_COLOR);
                    break;
            }

            viewOnceIconPaint.getFontMetrics(viewOnceIconFmScratch);
            Paint.FontMetrics iconFm = viewOnceIconFmScratch;
            float iconH = iconFm.descent - iconFm.ascent;
            viewOnceLabelPaint.getFontMetrics(viewOnceLabelFmScratch);
            Paint.FontMetrics lfm = viewOnceLabelFmScratch;
            float labelH = lfm.descent - lfm.ascent;
            float rowH;
            if (viewOnceVariant == VIEW_ONCE_RECEIVED) {
                viewOnceSublabelPaint.getFontMetrics(viewOnceSublabelFmScratch);
                Paint.FontMetrics sfm = viewOnceSublabelFmScratch;
                float textColH = labelH + VO_LABEL_SUBLABEL_GAP_DP * density + (sfm.descent - sfm.ascent);
                rowH = Math.max(iconH, textColH);
            } else {
                rowH = Math.max(iconH, labelH);
            }

            float openedAtH = 0f;
            if (viewOnceVariant == VIEW_ONCE_EXPIRED && viewOnceShowOpenedAt && !viewOnceOpenedAtText.isEmpty()) {
                openedAtH = VO_OPENED_AT_GAP_DP * density + VO_OPENED_AT_SP * density * 1.3f;
            }

            viewOnceTimePaint.getFontMetrics(viewOnceTimeFmScratch);
            Paint.FontMetrics tfm = viewOnceTimeFmScratch;
            float timeH = tfm.descent - tfm.ascent;
            float cardH = pad * 2 + rowH + openedAtH + VO_ROW_GAP_TOP_DP * density + timeH;

            bubbleContentWidth = Math.max(Math.round(cardW) - hPad * 2, replyBoxContentWidth);
            bubbleHeight = headH + replyGap + Math.round(cardH);

        } else if (isSeenBubble) {
            // ── Reel-seen / status-seen card — a 36dp circular avatar sits
            // OUTSIDE the card, to its left; the card itself is a small
            // bubbleless rounded rect (own solid colour) with an optional
            // thumbnail, an icon+italic-label row, an optional sender
            // name, and a small time line. Always received-side. ──
            float avatarSize = SEEN_AVATAR_SIZE_DP * density;
            float avatarGap = SEEN_AVATAR_GAP_DP * density;
            float padH = SEEN_CARD_PAD_H_DP * density;
            float padEnd = SEEN_CARD_PAD_END_DP * density;
            float padTop = SEEN_CARD_PAD_TOP_DP * density;
            float padBottom = SEEN_CARD_PAD_BOTTOM_DP * density;
            float thumbW = SEEN_THUMB_W_DP * density;
            float thumbH = SEEN_THUMB_H_DP * density;
            float minCardW = SEEN_CARD_MIN_WIDTH_DP * density;

            float cardW = seenHasThumb ? Math.max(minCardW, thumbW + padH + padEnd) : minCardW;

            seenIconPaint.getFontMetrics(seenIconFmScratch);
            seenLabelPaint.getFontMetrics(seenLabelFmScratch);
            Paint.FontMetrics ifm = seenIconFmScratch;
            Paint.FontMetrics slfm = seenLabelFmScratch;
            float iconLabelRowH = Math.max(ifm.descent - ifm.ascent, slfm.descent - slfm.ascent);

            float nameH = 0f;
            if (seenHasName) {
                seenNamePaint.getFontMetrics(seenNameFmScratch);
                Paint.FontMetrics nfm2 = seenNameFmScratch;
                nameH = SEEN_NAME_GAP_TOP_DP * density + (nfm2.descent - nfm2.ascent);
            }
            seenTimePaint.getFontMetrics(seenTimeFmScratch);
            Paint.FontMetrics stfm = seenTimeFmScratch;
            float timeRowH = SEEN_TIME_GAP_TOP_DP * density + (stfm.descent - stfm.ascent);

            float thumbBlockH = seenHasThumb ? thumbH + SEEN_THUMB_MARGIN_BOTTOM_DP * density : 0f;
            float cardH = padTop + thumbBlockH + iconLabelRowH + nameH + timeRowH + padBottom;

            bubbleContentWidth = Math.max(Math.round(avatarSize + avatarGap + cardW) - hPad * 2, replyBoxContentWidth);
            bubbleHeight = headH + replyGap + Math.round(Math.max(avatarSize, cardH));

        } else if (isCallEntry) {
            // ── Call-entry pill — single row (icon + label + dot + time),
            // no reply box, no vPad (the RecyclerView item margin already
            // supplies the 4dp gap item_call_entry_bubble.xml's own
            // paddingTop/Bottom gave it). Width = padH*2 + row content,
            // floored at CALL_ENTRY_MIN_WIDTH_DP same as the legacy pill's
            // android:minWidth="180dp". ──
            callEntryLabelPaint.setColor(callEntryLabelColor);
            float padH = CALL_ENTRY_PAD_H_DP * density;
            float padV = CALL_ENTRY_PAD_V_DP * density;
            float gap  = CALL_ENTRY_ICON_LABEL_GAP_DP * density;
            // v940: same width caches drawCallEntry() uses -> a measure + draw of an unchanged row costs 0 measureText calls
            // (was 4 per measure, and the draw path re-measured icon/label/dot again on its first frame).
            float iconW  = callIconWidthCache.get(callEntryIconPaint, callEntryIcon);
            float labelW = callLabelWidthCache.get(callEntryLabelPaint, callEntryLabel);
            float dotW   = callDotWidthCache.get(callEntryDotPaint, CALL_ENTRY_DOT_TEXT);
            float timeW  = callTimeWidthCache.get(callEntryTimePaint, callEntryTime);
            float rowContentW = iconW + gap + labelW + dotW + timeW;

            // Reuses the same scratch instances drawCallEntry() fills at
            // draw time — onMeasure/onDraw never run concurrently on this
            // view, so sharing them here costs nothing and avoids adding
            // yet another set of fields for the identical paints.
            callEntryIconPaint.getFontMetrics(callEntryIconFmScratch);
            callEntryLabelPaint.getFontMetrics(callEntryLabelFmScratch);
            callEntryDotPaint.getFontMetrics(callEntryDotFmScratch);
            callEntryTimePaint.getFontMetrics(callEntryTimeFmScratch);
            Paint.FontMetrics cifm = callEntryIconFmScratch;
            Paint.FontMetrics clfm = callEntryLabelFmScratch;
            Paint.FontMetrics cdfm = callEntryDotFmScratch;
            Paint.FontMetrics ctfm = callEntryTimeFmScratch;
            float rowH = Math.max(Math.max(cifm.descent - cifm.ascent, clfm.descent - clfm.ascent),
                    Math.max(cdfm.descent - cdfm.ascent, ctfm.descent - ctfm.ascent));

            int pillWidth = Math.round(Math.max(CALL_ENTRY_MIN_WIDTH_DP * density, rowContentW + padH * 2));
            int pillHeight = Math.round(rowH + padV * 2);

            bubbleContentWidth = pillWidth - hPad * 2;
            bubbleHeight = pillHeight;

        } else if (isPoll) {
            // ── Poll card — uses normal bubble bg (unlike contact/location).
            // Width = POLL_CARD_WIDTH_DP; height = padding + header row +
            // question + subtitle + options + footer + padding + timestamp row.
            //
            // v989 (#1 + #2): layouts AND derived geometry come from the per-message PollLayoutSet. A measure for
            // an unchanged (width, text, density/fontScale) is a few field copies: no String key, no synchronized
            // access-order LinkedHashMap.get(), no FontMetrics math, no row-height loop. The static LRUs remain
            // the second level (the off-thread precompute fills them) and the only path when no holder is bound.
            float padH   = POLL_PADDING_H_DP * density;
            float padTop = POLL_PADDING_TOP_DP * density;
            float padBot = POLL_PADDING_BOTTOM_DP * density;
            int cardW    = Math.round(POLL_CARD_WIDTH_DP * density);
            int innerW   = Math.max(1, cardW - Math.round(padH * 2));
            float iconSz   = POLL_OPTION_ICON_SIZE_DP * density;
            float iconMar  = POLL_OPTION_ICON_MARGIN_DP * density;
            // v987: "100%" width is constant for this view's paint -> computed once in init, not per measure.
            float pctW     = pollPctMaxTextW + iconMar;
            int optTextW   = Math.max(1, innerW - Math.round(POLL_OPTION_PAD_H_DP * density * 2 + iconSz + iconMar + pctW));
            // Keep the off-thread precompute caches' target widths in sync with what is really measured.
            sLastKnownPollQuestionWidth = innerW;
            sLastKnownPollOptionWidth = optTextW;
            if (pollEnvKey == 0) {
                pollEnvKey = (Float.floatToIntBits(density) * 31
                        + Float.floatToIntBits(getContext().getResources().getConfiguration().fontScale)) | 1;
            }

            final int n = pollOptions.length;
            if (pollOptionLayouts == null || pollOptionLayouts.length != n) pollOptionLayouts = new StaticLayout[n];
            if (pollRowH == null || pollRowH.length != n) pollRowH = new float[n];
            final PollLayoutSet ls = pollLayoutSet;
            final StaticLayout prevQ = pollQuestionLayout;

            if (ls != null && ls.geomValid && ls.gInnerW == innerW && ls.gOptW == optTextW
                    && ls.envKey == pollEnvKey && ls.qLayout != null
                    && ls.rowH.length == n && ls.oLayouts != null && ls.oLayouts.length == n) {
                // ── FAST: restore everything from the holder ──
                pollHeaderRowH = ls.headerRowH;
                pollSubtitleH = ls.subtitleH;
                pollRowsTopRel = ls.rowsTopRel;
                pollTotalCardH = ls.totalCardH;
                pollQuestionLayout = ls.qLayout;
                final StaticLayout[] hl = ls.oLayouts;
                for (int i = 0; i < n; i++) {
                    if (pollOptionLayouts[i] != hl[i]) { pollOptionLayouts[i] = hl[i]; pollStaticDirty = true; }
                }
                System.arraycopy(ls.rowH, 0, pollRowH, 0, n);
            } else {
                // ── SLOW: compute once, remember on the holder ──
                if (ls != null && ls.envKey != pollEnvKey) ls.clearLayouts(pollEnvKey);
                Paint.FontMetrics hfm = pollHeaderFmScratch;
                float headerTxtH = hfm.descent - hfm.ascent;
                pollHeaderRowH = Math.max(POLL_HEADER_ICON_SIZE_DP * density, headerTxtH);

                pollQuestionLayout = resolvePollQuestionLayout(ls, innerW);

                Paint.FontMetrics sfm = pollSubtitleFmScratch;
                pollSubtitleH = sfm.descent - sfm.ascent;

                float optPadV = POLL_OPTION_PAD_V_DP * density;
                float optGap  = POLL_OPTION_GAP_DP * density;
                float optionsH = 0f;
                for (int i = 0; i < n; i++) {
                    StaticLayout ol = resolvePollOptionLayout(ls, i, n, pollOptions[i], optTextW);
                    pollOptionLayouts[i] = ol;
                    float rowH = Math.max(ol.getHeight(), iconSz) + optPadV * 2;
                    pollRowH[i] = rowH;
                    optionsH += rowH;
                    if (i < n - 1) optionsH += optGap;
                }
                Paint.FontMetrics ffm = pollFooterFmScratch;
                float footerTxtH = ffm.descent - ffm.ascent;

                pollRowsTopRel = pollHeaderRowH
                        + POLL_QUESTION_GAP_DP * density
                        + pollQuestionLayout.getHeight()
                        + POLL_SUBTITLE_GAP_DP * density
                        + pollSubtitleH
                        + POLL_OPTIONS_GAP_DP * density;
                pollTotalCardH = padTop
                        + pollRowsTopRel
                        + optionsH
                        + POLL_FOOTER_GAP_DP * density
                        + footerTxtH
                        + padBot;
                pollStaticDirty = true;   // layouts/geometry were (re)built
                if (ls != null) {
                    ls.storeGeom(innerW, optTextW, pollHeaderRowH, pollSubtitleH, pollRowsTopRel,
                            pollTotalCardH, pollRowH);
                }
            }
            if (prevQ != pollQuestionLayout) pollStaticDirty = true;

            // Footer (timestamp) reserved width/height — depends on time/expiry text, never cached on the holder.
            footerReserveWidth = footerTimeTextWidth()
                    + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                    + FOOTER_GAP_DP * density
                    + expiryReserveWidth();
            int footerRowH = Math.round(footerTextPx() + FOOTER_GAP_DP * density);

            bubbleContentWidth = Math.min(Math.max(cardW - Math.round(padH * 2), replyBoxContentWidth), maxTextWidth);
            bubbleHeight = headH + replyGap + vPad
                    + Math.round(pollTotalCardH)
                    + vPad + footerRowH;


        } else if (isMediaGroup) {
            // ── Media-group grid (multi-image/video) ──
            // Telegram-style caption: a real row BELOW the grid (never an
            // overlay/scrim on top of the images), with the same textPaint
            // + normal text-bubble footer (timestamp+tick) treatment as the
            // single-image caption path below (isMedia) — see MediaGroupRenderer.draw().
            useGroupLayout(0);   // default width first; widened below for a long caption
            int gridW = Math.round(groupLayoutBuf[0]);
            int gridH = Math.round(groupLayoutBuf[1]);
            cachedGroupGridW = gridW;
            cachedGroupGridH = gridH;
            int groupCaptionWidth = 0;
            int groupCaptionBlockHeight = 0;

            if (groupHasCaption) {
                float captionFooterReserve = footerTimeTextWidth()
                        + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                        + FOOTER_GAP_DP * density
                        + expiryReserveWidth();
                // PERF: same shared background-precomputed cache the plain-
                // text bubble and single-image caption use — see that
                // branch's comment. A group caption that arrived here via
                // entityToModel()'s off-UI-thread precompute call skips the
                // StaticLayout.Builder...build() cost entirely on scroll.
                CachedTextLayout cachedGroupCaption = null;
                if (!messageText.isEmpty()) {
                    long capCacheKey = textLayoutKey(messageText, maxTextWidth, sent);
                    cachedGroupCaption = getCachedText(capCacheKey, messageText);
                    if (cachedGroupCaption == null) {
                        // v1454: a miss is baked INTO the cache (own paint), so the next measure is a hit.
                        if (emojiCompatReady() || !hasNonAscii(messageText)) bakeTextLayout(messageText, messageTextSpanned, maxTextWidth, sent);
                        cachedGroupCaption = getCachedText(capCacheKey, messageText);
                    }
                }
                if (cachedGroupCaption != null) {
                    groupCaptionLayout = cachedGroupCaption.layout;
                    groupCaptionLayout.getPaint().setColor(textPaint.getColor());
                } else {
                    groupCaptionLayout = StaticLayout.Builder
                            .obtain(messageTextSpanned, 0, messageTextSpanned.length(), textPaint, maxTextWidth)
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                            .setLineSpacing(0f, 1f)
                            .setIncludePad(false)
                            // v1442 PERF: identical to the precompute build (greedy, no hyphenation) -> faster miss,
                            // and a hit/miss can never break lines differently.
                            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                            .build();
                }

                // ── Read-more / Read-less collapse (group caption) ────────
                // Mirrors the single-image caption + plain-text bubble
                // treatment — shared hasLongText/isTextExpanded fields.
                hasLongText = (cachedGroupCaption != null ? cachedGroupCaption.lineCount : groupCaptionLayout.getLineCount()) > MAX_COLLAPSED_LINES;
                int gcW = -1, gcLastW = 0;   // v891: O(1) measure for cached caption layouts
                if (cachedGroupCaption != null) {
                    if (hasLongText && !isTextExpanded) {
                        StaticLayout col = cachedGroupCaption.collapsedUsed();
                        if (col != null) {
                            groupCaptionLayout = col;
                            gcW = cachedGroupCaption.collapsedMaxLineW();
                            gcLastW = cachedGroupCaption.collapsedLastLineW();
                        }
                    } else {
                        gcW = cachedGroupCaption.maxLineW;
                        gcLastW = cachedGroupCaption.lastLineW;
                    }
                }
                if (hasLongText && !isTextExpanded && gcW < 0) {
                    StaticLayout col = buildCollapsedLayout(messageTextSpanned, textPaint, maxTextWidth, groupCaptionLayout);
                    if (col != null) groupCaptionLayout = col;
                }
                if (gcW < 0) {
                    gcW = maxLineWidth(groupCaptionLayout);
                    gcLastW = (int) Math.ceil(groupCaptionLayout.getLineWidth(groupCaptionLayout.getLineCount() - 1));
                }

                groupCaptionLayout = limitExpanded(groupCaptionLayout);
                groupCaptionWidth = gcW;
                int lastLineW = gcLastW;
                groupCaptionWidth = Math.max(groupCaptionWidth, (int) (lastLineW + captionFooterReserve));
                if (hasLongText) groupCaptionWidth = maxTextWidth;   // v1581: same width collapsed and expanded
                int groupReadMoreRowH = hasLongText ? Math.round(READ_MORE_ROW_HEIGHT_DP * density) : 0;
                captionFooterInline = canInlineCaptionFooter(groupCaptionLayout, lastLineW, captionFooterReserve, maxTextWidth);
                groupCaptionBlockHeight = Math.round(MEDIA_CAPTION_GAP_DP * density)
                        + groupCaptionLayout.getHeight() + groupReadMoreRowH + vPad
                        + (captionFooterInline ? 0 : footerHeight);
                footerReserveWidth = captionFooterReserve;
            } else {
                groupCaptionLayout = null;
                hasLongText = false;
            }

            // v1059: album bubble now uses the same tight 2dp frame as single
            // media (MEDIA_TIGHT_INSET_DP) on left/right/top (+bottom when
            // captionless) instead of the 12dp/8dp text-style padding. Caption
            // + footer keep the normal hPad (see MediaGroupRenderer).
            final int groupTight = insetPx;
            final int groupTextW = Math.max(replyBoxContentWidth, groupCaptionWidth);
            final boolean groupDrivesWidth = groupTextW <= 0
                    || gridW + groupTight * 2 >= groupTextW + hPad * 2;
            if (groupDrivesWidth) {
                mediaWidthPad = groupTight;
                bubbleContentWidth = gridW;
            } else {
                mediaWidthPad = hPad;
                bubbleContentWidth = Math.min(groupTextW, maxTextWidth);
                if (groupHasCaption) {
                    // Same rule as single media: side gap = top gap, grid stretches.
                    bubbleContentWidth += (hPad - groupTight) * 2;
                    mediaWidthPad = groupTight;
                    // Re-layout the grid at the real width (not stretched): gaps stay equal, height grows too.
                    useGroupLayout(bubbleContentWidth);
                    gridH = Math.round(groupLayoutBuf[1]);
                    cachedGroupGridW = Math.round(groupLayoutBuf[0]);
                    cachedGroupGridH = gridH;
                }
            }
            // Captionless: 2dp top, footer strip + 2dp bottom.
            // Captioned: 2dp top, then caption+footer block below (keeps the
            // old bottom spacing so caption/footer never collide).
            // Captionless: 2dp + grid + live time/tick strip (22dp, same as single media) + 2dp.
            bubbleHeight = headH + replyGap + groupTight + gridH
                    + (groupHasCaption ? vPad
                            : groupTight)
                    + groupCaptionBlockHeight;

        } else if (isFileBubble) {
            // ── File card (fixed 240dp wide) ─────────────────────────────────
            int cardW = Math.round(FILE_CARD_W_DP * density);
            final float spKey = spToPx(14f);   // v1294: same size + face as FileBubbleRenderer (was 13sp bold / 10sp -> text clipped at big font scales)
            if (sFileCardH <= 0f || sFileCardKeyD != density || sFileCardKeySp != spKey) {
                textPaint.setTextSize(spKey);
                textPaint.setTypeface(FileBubbleRenderer.NAME_FACE);
                float nameLineH = textPaint.getFontSpacing();
                textPaint.setTextSize(spToPx(11.5f));
                textPaint.setTypeface(Typeface.DEFAULT);
                float metaLineH = textPaint.getFontSpacing();
                textPaint.setTextSize(spToPx(TEXT_SIZE_SP));
                textPaint.setTypeface(isDeletedStyle ? DELETED_TYPEFACE : BODY_FACE);
                sFileCardH    = Math.max(AUDIO_MUSIC_ROW_HEIGHT_DP * density, nameLineH + 2f * density + metaLineH);
                sFileCardKeyD = density; sFileCardKeySp = spKey;
            }
            final float contentH = sFileCardH;
            fileCardHeight  = contentH;
            footerReserveWidth = footerTimeTextWidth()
                    + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                    + FOOTER_GAP_DP * density
                    + expiryReserveWidth();
            bubbleContentWidth = Math.min(Math.max(cardW, replyBoxContentWidth), maxTextWidth);
            // v1310: no footer row - time/tick are drawn in the bottom padding, under the action button
            final int vPadF = Math.round(AUDIO_MUSIC_VPAD_DP * density);
            bubbleHeight = headH + replyGap + vPadF + Math.round(contentH) + fileFooterExtraPx() + vPadF + Math.round(3f * density);

        } else if (isAudio) {
            // ── Audio row (fixed-width, like the legacy ll_audio row) —
            // no caption, so bubbleHeight is just the row itself plus the
            // normal text-bubble footer below it. ──
            footerReserveWidth = footerTimeTextWidth()
                    + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                    + FOOTER_GAP_DP * density
                    + expiryReserveWidth();
            int audioRowWidth = Math.round((audioMusic ? AUDIO_MUSIC_CONTENT_WIDTH_DP : AUDIO_CONTENT_WIDTH_DP) * density);
            int audioRowHeight = Math.round((audioMusic ? AUDIO_MUSIC_ROW_HEIGHT_DP
                    : AUDIO_WAVEFORM_HEIGHT_DP + AUDIO_VOICE_LINE_GAP_DP + AUDIO_VOICE_LINE_H_DP) * density);
            bubbleContentWidth = Math.min(
                    Math.max(audioRowWidth, Math.max(replyBoxContentWidth, (int) footerReserveWidth)),
                    maxTextWidth);
            if (audioMusic) {
                // v1260: no separate footer line (time/tick live on the title line) + tighter v-pad
                final int vPadM = Math.round(AUDIO_MUSIC_VPAD_DP * density);
                bubbleHeight = headH + replyGap + vPadM + audioRowHeight + vPadM - Math.round(2f * density);
            } else {
                // v1261: voice note too - time/tick ride the bottom line, so no separate footer + tighter v-pad
                final int vPadV = Math.round(AUDIO_VOICE_VPAD_DP * density);
                bubbleHeight = headH + replyGap + vPadV + audioRowHeight + vPadV - Math.round(2f * density);
            }

        } else {
            // ── Plain text bubble ──
            final boolean modern = linkModern();
            if (modern) {   // compact card: fixed bubble width, text wraps inside it
                maxTextWidth = Math.max(1, Math.min(maxTextWidth,
                        Math.round(LINK_CARD_BUBBLE_DP * density) - hPad * 2));
            }
            linkTextHidden = modern && messageText.trim().equals(linkPreviewUrl);
            footerReserveWidth = footerTimeTextWidth()
                    + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                    + FOOTER_GAP_DP * density
                    + expiryReserveWidth();

            // PERF: try the background-precomputed cache first (see its
            // javadoc near the textPaint fields) — skips the
            // StaticLayout.Builder...build() line-breaking cost entirely
            // on a hit. Never used for the deleted-message italic style;
            // that path always builds fresh, exactly as before.
            CachedTextLayout cachedLayout = null;
            if (isDeletedStyle) {
                // v971: deleted placeholder -> dedicated tiny cache (prewarmed; built once on a miss).
                if (!messageText.isEmpty()) {
                    final long dKey = textLayoutKey(messageText, maxTextWidth, sent);
                    synchronized (sDeletedLayoutLock) { cachedLayout = sDeletedLayoutCache.get(dKey); }
                    if (cachedLayout == null) {
                        TextPaint dp = new TextPaint(textPaint);
                        dp.setTypeface(DELETED_TYPEFACE);
                        cachedLayout = buildDeletedEntry(messageText, maxTextWidth, dp);
                        if (cachedLayout != null) {
                            final CachedTextLayout put = cachedLayout;
                            synchronized (sDeletedLayoutLock) { sDeletedLayoutCache.put(dKey, put); }
                        }
                    }
                }
            } else if (!messageText.isEmpty()) {
                long cacheKey = textLayoutKey(messageText, maxTextWidth, sent);
                cachedLayout = getCachedText(cacheKey, messageText);
                if (cachedLayout == null && (emojiCompatReady() || !hasNonAscii(messageText))) {
                    // v1456: a miss is baked INTO the cache, so later measures are hits.
                    bakeTextLayout(messageText, messageTextSpanned, maxTextWidth, sent);
                    cachedLayout = getCachedText(cacheKey, messageText);
                }
            }
            if (cachedLayout != null) {
                textLayout = cachedLayout.layout;
                // The cached layout owns its own dedicated TextPaint (never
                // the shared per-instance `textPaint` field), so it can't
                // have picked up this message's actual color yet — apply it
                // once here, before the very first draw. Layout.draw() reads
                // color live from this same paint reference every frame, so
                // this one assignment is all that's needed for the lifetime
                // of this bind.
                textLayout.getPaint().setColor(textPaint.getColor());
                if (isDeletedStyle) textLayout.getPaint().setAlpha(DELETED_TEXT_ALPHA);   // v971
            } else {
                textLayout = StaticLayout.Builder
                        .obtain(messageTextSpanned, 0, messageTextSpanned.length(), textPaint, maxTextWidth)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(0f, 1f)
                        .setIncludePad(false)
                        // PERF: match precomputeTextLayoutIfPossible()'s build
                        // params exactly (see its javadoc) — greedy break,
                        // no hyphenation.
                        .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                        .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                        .build();
            }

            // ── Read-more / Read-less collapse ────────────────────────────
            // After obtaining the full layout (from cache or fresh build),
            // check whether it exceeds MAX_COLLAPSED_LINES.  If yes and the
            // bubble is NOT in expanded state, swap in a truncated layout so
            // only the first MAX_COLLAPSED_LINES lines are drawn.  The full
            // layout stays in the cache unchanged.
            hasLongText = !isDeletedStyle && !linkTextHidden
                    && (cachedLayout != null ? cachedLayout.lineCount : textLayout.getLineCount()) > MAX_COLLAPSED_LINES;
            // v891: O(1) measure for cached layouts (line stats precomputed), lazy collapsed layout.
            int textWidth = -1;
            int lastLineWidth = 0;
            if (cachedLayout != null) {
                if (hasLongText && !isTextExpanded) {
                    StaticLayout col = cachedLayout.collapsedUsed();
                    if (col != null) {
                        textLayout = col;
                        textWidth = cachedLayout.collapsedMaxLineW();
                        lastLineWidth = cachedLayout.collapsedLastLineW();
                    }
                } else {
                    textWidth = cachedLayout.maxLineW;
                    lastLineWidth = cachedLayout.lastLineW;
                }
            }
            if (hasLongText && !isTextExpanded && textWidth < 0) {
                StaticLayout col = buildCollapsedLayout(messageTextSpanned, textPaint, maxTextWidth, textLayout);
                if (col != null) textLayout = col;
            }
            if (textWidth < 0) {
                textWidth = maxLineWidth(textLayout);
                lastLineWidth = (int) Math.ceil(textLayout.getLineWidth(textLayout.getLineCount() - 1));
            }
            if (hasLongText) textWidth = maxTextWidth;   // v1581: same width collapsed and expanded
            textLayout = limitExpanded(textLayout);
            // v891: stable identity for the shared-node key (collapsed layouts wrap text in a fresh Ellipsizer).
            sharedKeySrcLayout = textLayout;
            sharedKeySrc = cachedLayout != null ? cachedLayout.layout.getText() : messageTextSpanned;

            // WhatsApp-level trailing footer: only steal a below-text row
            // for the footer when the last line + footer genuinely doesn't
            // fit in the available width, or when a link preview card is
            // going to sit between text and footer anyway. Otherwise the
            // time/tick ride on the same row as the last line, just like
            // WhatsApp's single-line bubbles.
            // ALSO force the footer onto its own row when hasLongText, because
            // the "Read more / Read less" strip sits between the text and the
            // footer, so there's no room for an inline footer there.
            footerInlineWithText = !hasLinkPreview && !hasLongText
                    && (lastLineWidth + footerReserveWidth) <= maxTextWidth; // WhatsApp-level: single 4dp gap (already inside footerReserveWidth)

            int neededWidth = footerInlineWithText
                    ? Math.max(textWidth, (int) Math.ceil(lastLineWidth + footerReserveWidth))
                    : textWidth;

            // ── Link-preview card — stacks below the text, above the
            // footer. Sized to the full maxTextWidth column (like the
            // legacy stub's fixed 280dp width), so a bubble with a link
            // preview always grows to that width regardless of how short
            // the message text itself is. ──
            int linkGapTop = 0;
            linkCardHeight = 0;
            if (modern) {
                linkGapTop = Math.round(LINK_PREVIEW_GAP_TOP_DP * density);
                linkCardHeight = measureCompactLinkCard(
                        maxTextWidth + hPad * 2 - 2 * Math.round(LINK_CARD_INSET_DP * density),
                        footerReserveWidth);
            } else if (hasLinkPreview) {
                linkGapTop = Math.round(LINK_PREVIEW_GAP_TOP_DP * density);
                int cardPadH = Math.round(LINK_PREVIEW_PAD_H_DP * density);
                int cardPadTop = Math.round(LINK_PREVIEW_PAD_TOP_DP * density);
                int cardPadBottom = Math.round(LINK_PREVIEW_PAD_BOTTOM_DP * density);
                int titleMaxWidth = Math.max(1, maxTextWidth - cardPadH * 2);
                // Skeleton reserves two title lines.
                String titleSrc = linkLoading ? " \n " : !linkTitle.isEmpty() ? linkTitle : linkPreviewUrl;
                // PERF: calibrate precomputeLinkTitleLayoutIfPossible()'s
                // target width — see that cache's javadoc above.
                sLastKnownLinkTitleWidth = titleMaxWidth;
                String linkTitleKey = titleSrc.length() + "_" + titleSrc.hashCode()
                        + "_" + titleMaxWidth;
                StaticLayout cachedLinkTitle;
                synchronized (sLinkTitleLayoutCacheLock) {
                    cachedLinkTitle = sLinkTitleLayoutCache.get(linkTitleKey);
                }
                if (cachedLinkTitle != null) {
                    linkTitleLayout = cachedLinkTitle;
                } else {
                    // PERF: shared builder (see javadoc above) — not the
                    // instance's own linkTitlePaint field, since this
                    // result gets stored in the static cache.
                    linkTitleLayout = buildLinkTitleLayout(titleSrc, titleMaxWidth);
                    if (linkTitleLayout == null) {
                        // Never let a build failure affect anything — fall
                        // back to a synchronous build exactly as before
                        // this cache.
                        linkTitleLayout = StaticLayout.Builder
                                .obtain(titleSrc, 0, titleSrc.length(), linkTitlePaint, titleMaxWidth)
                                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                                .setMaxLines(2)
                                .setEllipsize(TextUtils.TruncateAt.END)
                                .setIncludePad(false)
                                .build();
                    } else {
                        synchronized (sLinkTitleLayoutCacheLock) {
                            sLinkTitleLayoutCache.put(linkTitleKey, linkTitleLayout);
                        }
                    }
                }
                int domainHeight = 0;
                int domainGap = 0;
                if (!linkDomain.isEmpty()) {
                    linkDomainPaint.getFontMetrics(linkDomainFmScratch);
                    Paint.FontMetrics dfm = linkDomainFmScratch;
                    domainHeight = Math.round(dfm.descent - dfm.ascent);
                    domainGap = Math.round(LINK_PREVIEW_TITLE_GAP_DP * density);
                }
                int thumbHeight = linkHasThumb ? Math.round(LINK_PREVIEW_THUMB_HEIGHT_DP * density) : 0;
                linkCardHeight = thumbHeight + cardPadTop + domainHeight + domainGap
                        + linkTitleLayout.getHeight() + cardPadBottom;
                linkDescLine = "";
                if (!linkDescription.isEmpty() || (linkLoading && linkIsVideo)) {
                    linkDescLine = TextUtils.ellipsize(linkDescription, linkDescPaint,
                            titleMaxWidth, TextUtils.TruncateAt.END).toString();
                    linkDescPaint.getFontMetrics(linkDomainFmScratch);
                    linkCardHeight += Math.round(linkDomainFmScratch.descent - linkDomainFmScratch.ascent)
                            + Math.round(LINK_PREVIEW_TITLE_GAP_DP * density);
                }
            } else {
                linkTitleLayout = null;
            }
            int linkCardContentWidth = hasLinkPreview ? maxTextWidth : 0;

            bubbleContentWidth = Math.min(
                    Math.max(Math.max(neededWidth, replyBoxContentWidth), linkCardContentWidth), maxTextWidth);
            // When hasLongText add an extra strip for the "Read more ▼" /
            // "Read less ▲" link — placed between the text block and the footer.
            int readMoreRowH = hasLongText ? Math.round(READ_MORE_ROW_HEIGHT_DP * density) : 0;
            bubbleHeight = headH + textReplyGapPx() + textTopPadPx() + textLayout.getHeight()
                    + linkGapTop + linkCardHeight + vPad   // v1322: top pad is 4dp under a reply box
                    + (footerInlineWithText ? 0 : footerHeight)
                    + readMoreRowH;
            if (modern) {   // footer sits inside the card; card hugs the bubble edges
                final int inset = Math.round(LINK_CARD_INSET_DP * density);
                final int above = linkTextHidden
                        ? headH + inset
                        : headH + textTopPadPx() + textLayout.getHeight() + readMoreRowH + linkGapTop;
                bubbleHeight = above + linkCardHeight + inset;
                bubbleContentWidth = maxTextWidth;
            }
        }

        int bubbleWidth = bubbleContentWidth + (mediaWidthPad >= 0 ? mediaWidthPad : hPad) * 2;
        nameBaseBubbleW = bubbleWidth;
        if (nameInside && !isMedia && !isMediaGroup) {
            // v1335: bubble grows to fit [name][gap][pill] (Telegram) — capped at max width, the rest ellipsizes.
            final int need = nameNeedW();
            if (need > bubbleWidth) bubbleWidth = Math.min(need, maxBubbleWidth);
        }

        // v33: single image/video bubbles get a small gap off the screen
        // wall (MEDIA_ROW_EDGE_MARGIN_DP) instead of sitting flush against
        // it — every other bubble type (text, reel, contact, etc.) keeps
        // the original flush-to-edge behaviour, so this only applies when
        // isMedia is true.
        int edgeMargin = isMedia ? Math.round(MEDIA_ROW_EDGE_MARGIN_DP * density) : 0;
        // Room for the bubble tail on the sender's side. Reserved for EVERY bubble that
        // draws a background (tail or not), so all bodies in a chat line up; media rows
        // already have an 8dp gap, so they need no extra inset.
        final boolean drawsBubbleBg = !isContact && !isLocation && !isReelShare
                && !isViewOnce && !isSeenBubble && !isCallEntry;
        // v1328: bubbles without a background (contact/location/reel/call...) get the avatar gap as plain inset.
        final int tailInset = drawsBubbleBg
                ? Math.max(0, Math.round(TAIL_W_DP * density) - edgeMargin)
                : (hasGroupSenderAvatar ? Math.round(AVATAR_BUBBLE_GAP_DP * density) : 0);
        bubbleLeft = sent ? (parentWidth - bubbleWidth - edgeMargin - avatarColW - tailInset)
                          : (edgeMargin + avatarColW + tailInset);
        bubbleTop = pinnedTopExtra;
        bubbleRect.set(bubbleLeft, bubbleTop, bubbleLeft + bubbleWidth, bubbleTop + bubbleHeight);
        groupBadgeGeomValid = false; // name slot depends on bubbleRect/width (re-resolved lazily on next draw)
        if (nameInside) { // v1335: baseline inside the bubble's top band
            groupSenderBaselineY = bubbleTop + Math.round(NAME_IN_TOP_PAD_DP * density)
                    + groupSenderTextHeight - GroupSenderTextMetrics.sNameDescent;
            groupSenderNameCenterY = groupSenderBaselineY + groupSenderNameCenterOffset;
        }

        // ── Group-avatar rect — bottom-aligned to the bubble's start edge,
        // sitting in the avatarColW gutter just reserved above (mirrors
        // iv_sender_avatar's layout_constraintBottom_toBottomOf=ll_bubble in
        // the legacy XML, and seenAvatarRect's same "outside/left of the
        // card" placement in SeenBubbleRenderer). Only meaningful when
        // hasGroupSenderAvatar — left unset (stale) otherwise, same as
        // every other conditional rect in this method. ──
        if (hasGroupSenderAvatar) {
            float avatarSize = GROUP_AVATAR_SIZE_DP * density;
            // Received: left gutter. Sent: mirrored into the right gutter.
            float avLeft = sent ? (parentWidth - edgeMargin - avatarSize) : edgeMargin;
            // v1327/v1328: every bubble that draws a background keeps the SAME avatar->bubble gap (8dp),
            // measured from the bubble body. bubbleLeft/bubbleWidth are untouched, only the avatar moves.
            if (drawsBubbleBg) {
                final float avGap = AVATAR_BUBBLE_GAP_DP * density;   // v1328: 8dp (was 1dp)
                avLeft = sent ? bubbleRect.right + avGap : bubbleRect.left - avGap - avatarSize;
            }
            // v809: TOP-aligned to the bubble body, level with the tail tip (tail sits on the
            // body's top corner) — stays next to the tail for tall bubbles too.
            groupSenderAvatarRect.set(avLeft, bubbleRect.top,
                    avLeft + avatarSize, bubbleRect.top + avatarSize);
        }

        if (isCallEntry) {
            callEntryPillRect.set(bubbleRect);
        }

        if (hasReply) {
            int replyMargin = replyMarginPx();
            replyBoxRect.set(
                    bubbleLeft + replyMargin,
                    bubbleTop + nameInH + replyMargin,
                    bubbleLeft + bubbleWidth - replyMargin,
                    bubbleTop + nameInH + replyBoxHeight - replyMargin);
        }

        if (isAudio && audioMusic) {
            // v1260 compact music row:   [tile 44dp][play 30dp][seekbar ........]
            //                                        [title ........ pill/size  time tick]
            final float vPadM = Math.round(AUDIO_MUSIC_VPAD_DP * density);
            final float rowTop = bubbleTop + headH + replyGap + vPadM;
            final float rowH = Math.round(AUDIO_MUSIC_ROW_HEIGHT_DP * density);
            final float left = bubbleLeft + hPad;
            final float right = bubbleLeft + bubbleWidth - hPad;
            audioTileRect.set(left, rowTop, left + rowH, rowTop + rowH);
            final float playSz = AUDIO_MUSIC_PLAY_SIZE_DP * density;
            final float line1Cy = rowTop + 0.34f * rowH;                 // play + seekbar share this centre line
            audioBtnRect.set(audioTileRect.right + 4f * density, line1Cy - playSz / 2f,
                    audioTileRect.right + 4f * density + playSz, line1Cy + playSz / 2f);
            final float seekHit = AUDIO_MUSIC_SEEK_HIT_DP * density;
            audioWaveformRect.set(audioBtnRect.right + 4f * density, line1Cy - seekHit / 2f, right, line1Cy + seekHit / 2f);
            final float pillW = 34f * density, pillH = 16f * density;
            final float titleCy = rowTop + 0.83f * rowH;                 // title + time/tick share this centre line
            // right end of the title line = time + tick (+ expiry); pill / size / % sit just left of it
            final float footerBlockW = footerTimeTextWidth()
                    + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                    + expiryReserveWidth();
            final float slotRight = right - footerBlockW - 6f * density;
            audioSpeedRect.set(slotRight - pillW, titleCy - pillH / 2f, slotRight, titleCy + pillH / 2f);
            audioSpeedHitRect.set(audioSpeedRect.left - 2f * density, audioSpeedRect.top - 4f * density,
                    audioSpeedRect.right + 4f * density, audioSpeedRect.bottom + 6f * density);   // v1503: left margin 6 -> 2dp (the loop button owns that strip)
            // v1503: loop glyph 18dp (was 16dp box = ~11dp visible: the artwork fills 16 of 24 units - the draw now scales by the artwork).
            // Row / bubble height unchanged.
            final float loopW = 18f * density, loopH = loopW * 17f / 16f;
            final float loopR = audioSpeedRect.left - 3f * density;
            audioLoopRect.set(loopR - loopW, titleCy - loopH / 2f, loopR, titleCy + loopH / 2f);
            // v1503: tap target 44dp wide, ends exactly where the speed pill's hit rect begins (no overlap). Top reaches 6dp into the
            // seekbar hit (the loop wins that strip on DOWN, see onTouchEvent), bottom stops at the bubble edge -> ~28dp tall.
            final float loopHitR = audioSpeedRect.left - 2f * density;
            audioLoopHitRect.set(Math.max(loopHitR - 44f * density, audioWaveformRect.left),
                    Math.max(titleCy - 20f * density, audioWaveformRect.bottom - 6f * density),
                    loopHitR, Math.min(titleCy + 20f * density, bubbleRect.bottom));
            audioFooterBaseY = titleCy - (footerPaint.ascent() + footerPaint.descent()) / 2f;
            final TextPaint tpL = audioTitlePaint();
            audioLineBaseY = audioSpeedRect.centerY() - (tpL.ascent() + tpL.descent()) / 2f;   // v1262 PERF: was per draw
            // title starts under the play button's left edge; ellipsized ONCE per (title,width) here - never inside draw
            final float titleLeft = audioBtnRect.left;
            final int titleW = Math.max(0, Math.round(slotRight + 2f * density - titleLeft));
            final int titleWN = Math.max(0, Math.round(audioLoopRect.left - 6f * density - titleLeft));
            final String src = audioTitle != null ? audioTitle : "";
            sLastKnownTitleW = titleW; sLastKnownTitleWN = titleWN;   // v1266 (#8): feeds precomputeMusicTitleIfPossible
            if (titleW != audioTitleW || titleWN != audioTitleWNarrow || !src.equals(audioTitleSrc)) {
                if (!src.equals(audioTitleSrc) || audioTitleMeasured < 0f) audioTitleMeasured = measureTitleCached(src, tpL);   // once per title (process-wide)
                audioTitleW = titleW; audioTitleWNarrow = titleWN; audioTitleSrc = src;
                // v1262 PERF: TextUtils.ellipsize re-measures the whole string each call; a title that already fits needs none,
                // and wide+narrow share one result whenever the same cut applies to both.
                final float tm = audioTitleMeasured;
                if (tm <= titleWN) {
                    audioTitleDraw = audioTitleDrawNarrow = src;                       // fits even next to the pill
                } else if (tm <= titleW) {
                    audioTitleDraw = src;                                              // fits only without the pill slot
                    audioTitleDrawNarrow = titleWN <= 0 ? "" : ellipsizeTitleCached(src, tpL, titleWN);
                } else {
                    audioTitleDraw = titleW <= 0 ? "" : ellipsizeTitleCached(src, tpL, titleW);
                    audioTitleDrawNarrow = titleWN == titleW ? audioTitleDraw : titleWN <= 0 ? "" :
                            ellipsizeTitleCached(src, tpL, titleWN);
                }
            }
        } else if (isAudio) {
            // v1261 compact voice note:  [play 34][waveform ............]
            //                                      [m:ss ......... pill  time tick]
            final float vPadV = Math.round(AUDIO_VOICE_VPAD_DP * density);
            final float rowTop = bubbleTop + headH + replyGap + vPadV;
            final float btnSize = AUDIO_BTN_SIZE_DP * density;
            final float rowGap = AUDIO_ROW_GAP_DP * density;
            final float wfH = AUDIO_WAVEFORM_HEIGHT_DP * density;
            final float lineGap = AUDIO_VOICE_LINE_GAP_DP * density;
            final float lineH = AUDIO_VOICE_LINE_H_DP * density;
            final float left = bubbleLeft + hPad;
            final float right = bubbleLeft + bubbleWidth - hPad;
            final float blockH = wfH + lineGap + lineH;
            final float btnTop = rowTop + (blockH - btnSize) / 2f;     // play button centred on waveform + line
            audioMicRect.set(left, btnTop, left + btnSize, btnTop + btnSize);
            final float glyphL = audioMicRect.right + AUDIO_VOICE_GLYPH_GAP_DP * density;
            audioBtnRect.set(glyphL, btnTop, glyphL + AUDIO_VOICE_GLYPH_SLOT_DP * density, btnTop + btnSize);
            audioWaveformRect.set(audioBtnRect.right + rowGap, rowTop, right, rowTop + wfH);
            // PERF: seed precomputeAudioWaveformBitmapsIfPossible()'s
            // self-calibrated size, same convention as
            // sLastKnownMaxTextWidth for text (see its javadoc above).
            sLastKnownAudioWaveformWidthPx = Math.round(audioWaveformRect.width());
            sLastKnownAudioWaveformHeightPx = Math.round(audioWaveformRect.height());
            // bottom line: elapsed/duration label starts at the waveform's left edge, time/tick (host footer) at the right
            // end, speed pill just left of them.
            final float lineCy = rowTop + wfH + lineGap + lineH / 2f;
            final float pillW = 34f * density, pillH = 15f * density;
            final float footerBlockW = footerTimeTextWidth()
                    + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                    + expiryReserveWidth();
            final float slotRight = right - footerBlockW - 6f * density;
            audioSpeedRect.set(slotRight - pillW, lineCy - pillH / 2f, slotRight, lineCy + pillH / 2f);
            audioSpeedHitRect.set(audioSpeedRect.left - 2f * density, audioSpeedRect.top - 4f * density,
                    audioSpeedRect.right + 4f * density, audioSpeedRect.bottom + 6f * density);   // v1503: left margin 6 -> 2dp
            // v1354/v1503: voice notes get the SAME loop icon (16dp glyph, was 14dp box), bottom line just left of the speed pill
            final float loopW = 16f * density, loopH = loopW * 17f / 16f;
            final float loopR = audioSpeedRect.left - 3f * density;
            audioLoopRect.set(loopR - loopW, lineCy - loopH / 2f, loopR, lineCy + loopH / 2f);
            // v1503: 44dp wide; the line is only 14dp tall, so the target also reaches 6dp up into the waveform's bottom edge
            // (the loop wins that strip on DOWN) and down to the bubble edge -> ~27dp tall.
            final float loopHitR = audioSpeedRect.left - 2f * density;
            audioLoopHitRect.set(Math.max(loopHitR - 44f * density, audioWaveformRect.left),
                    audioWaveformRect.bottom - 6f * density,
                    loopHitR, Math.min(lineCy + 20f * density, bubbleRect.bottom));
            // v1355/v1503: hide only when even the elapsed label ("m:ss") has no room left (was: 36dp reserve -> vanished in many bubbles)
            if (audioLoopRect.left < audioWaveformRect.left + 28f * density) { audioLoopRect.setEmpty(); audioLoopHitRect.setEmpty(); }
            audioFooterBaseY = lineCy - (footerPaint.ascent() + footerPaint.descent()) / 2f;
            audioLineBaseY = lineCy - (audioDurPaint.ascent() + audioDurPaint.descent()) / 2f;   // v1262 PERF: was per draw
        }

        if (isMedia) {
            // Must mirror onMeasure()'s computeMediaSize() call exactly
            // (same maxWidthPx input) so mediaRect's size here matches the
            // width/height the bubble was actually measured for above.
            computeMediaSize(bubbleContentWidth, mediaSizeOut);
            int mediaW = mediaSizeOut[0];
            int mediaH = wideMedia && measuredMediaH > 0 ? measuredMediaH : mediaSizeOut[1];
            // Same pad the width/height calc above used — mediaWidthPad
            // when media drove the bubble's width (the WhatsApp-tight
            // case), or the normal hPad when a wider caption/reply forced
            // the bubble wider than the media (media then stretches to
            // fill that extra width so it doesn't look randomly narrow
            // inside its own bubble).
            int mediaPadH = mediaWidthPad >= 0 ? mediaWidthPad : hPad;
            int mediaPadV = insetPx;
            int mediaLeft = bubbleLeft + mediaPadH;
            int mediaWidthAvailable = bubbleWidth - mediaPadH * 2;
            int mediaWActual = Math.max(mediaW, mediaWidthAvailable);
            float mediaTop = bubbleTop + headH + replyGap + mediaPadV;
            mediaRect.set(mediaLeft, mediaTop, mediaLeft + mediaWActual, mediaTop + mediaH);
            if (hasVoiceStrip()) {
                voiceStripRect.set(mediaRect.left, mediaRect.bottom, mediaRect.right,
                        mediaRect.bottom + Math.round(VOICE_STRIP_HEIGHT_DP * density));
                mediaPillRect.setEmpty(); // time + ticks live inside the strip, not on the photo
            } else {
                voiceStripRect.setEmpty();
            }

            // v850: no overlay pill on the photo any more — time/ticks are drawn in the strip below
            // (see hasFooterStrip()/MediaRenderer). mediaPillRect stays empty for single media.
            mediaPillRect.setEmpty();
            if (hasFooterStrip()) {
                mediaFooterRect.set(mediaRect.left, mediaRect.bottom - Math.round(MEDIA_FOOTER_STRIP_DP * density),
                        mediaRect.right, mediaRect.bottom);
            } else {
                mediaFooterRect.setEmpty();
            }
        }

        if (isReelShare) {
            int cardW = Math.round(REEL_CARD_WIDTH_DP * density);
            int cardH = Math.round(REEL_CARD_HEIGHT_DP * density);
            float cardTop = bubbleTop + headH + replyGap;
            // Bubbleless — card sits flush at the bubble's own left edge,
            // same precedent as the contact-card rect below. No inset pad:
            // there's no bubbleDrawable frame behind it to inset from.
            reelCardRect.set(bubbleLeft, cardTop, bubbleLeft + cardW, cardTop + cardH);

            float avatarSize = REEL_AVATAR_SIZE_DP * density;
            float headerPadH = REEL_HEADER_PAD_H_DP * density;
            float headerPadTop = REEL_HEADER_PAD_TOP_DP * density;
            reelAvatarRect.set(
                    reelCardRect.left + headerPadH, reelCardRect.top + headerPadTop,
                    reelCardRect.left + headerPadH + avatarSize, reelCardRect.top + headerPadTop + avatarSize);

            // Timestamp/tick pill — always shown (unlike the image path's
            // "!mediaHasCaption" gate), since the caption here is a
            // separate bottom-gradient overlay, not a below-the-card block.
            float pillPadH = MEDIA_PILL_PADDING_H_DP * density;
            float pillPadV = MEDIA_PILL_PADDING_V_DP * density;
            float pillMargin = MEDIA_PILL_MARGIN_DP * density;
            float pillTextW = pillTimeWidth()
                    + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                    + expiryReserveWidth();
            float pillH = spToPx(FOOTER_TEXT_SP) + pillPadV * 2;
            mediaPillRect.set(
                    reelCardRect.right - pillMargin - pillTextW - pillPadH * 2,
                    reelCardRect.bottom - footerBottomGapPx - pillH,
                    reelCardRect.right - pillMargin,
                    reelCardRect.bottom - footerBottomGapPx);
        }

        if (isContact) {
            int cardW = Math.round(contactCardWidthDp() * density);
            float topH = contactTopHeightDp() * density;
            float dividerH = CONTACT_DIVIDER_HEIGHT_DP * density;
            float btnH = contactButtonHeightDp() * density;
            float cardTop = bubbleTop + headH + replyGap;
            // Left-aligned to the bubble's own left edge, same precedent
            // as the reel-share card (regardless of a reply box widening
            // bubbleWidth beyond cardW).
            contactCardRect.set(bubbleLeft, cardTop, bubbleLeft + cardW, cardTop + topH + dividerH + btnH);

            float avatarSize = contactAvatarSizeDp() * density;
            float padH = contactPadHDp() * density;
            float avatarTop = contactCardRect.top + (topH - avatarSize) / 2f;
            contactAvatarRect.set(
                    contactCardRect.left + padH, avatarTop,
                    contactCardRect.left + padH + avatarSize, avatarTop + avatarSize);

            // "View Contact" row sits directly below the divider, full
            // card width — the only tappable sub-region (see onTouchEvent).
            float btnTop = contactCardRect.top + topH + dividerH;
            contactButtonRect.set(contactCardRect.left, btnTop, contactCardRect.right, btnTop + btnH);
        }

        if (isLocation) {
            int cardW = Math.round(LOCATION_CARD_WIDTH_DP * density);
            float mapH = LOCATION_MAP_HEIGHT_DP * density;
            float dividerH = LOCATION_DIVIDER_HEIGHT_DP * density;
            float btnH = LOCATION_BUTTON_HEIGHT_DP * density;
            float addrBlockH = locationAddressLayout != null
                    ? LOCATION_ADDRESS_PAD_TOP_DP * density + locationAddressLayout.getHeight()
                            + LOCATION_ADDRESS_PAD_BOTTOM_DP * density
                    : 0f;
            float cardTop = bubbleTop + headH + replyGap;
            // Left-aligned to the bubble's own left edge, same precedent
            // as the contact/reel-share cards.
            locationCardRect.set(bubbleLeft, cardTop, bubbleLeft + cardW,
                    cardTop + mapH + dividerH + addrBlockH + dividerH + btnH);

            locationMapRect.set(locationCardRect.left, locationCardRect.top,
                    locationCardRect.right, locationCardRect.top + mapH);

            // "Open in Maps" row sits at the very bottom of the card, full
            // card width — the only tappable sub-region (see
            // onTouchEvent), mirrors btnOpenMaps in item_msg_location.xml.
            float locBtnTop = locationCardRect.bottom - btnH;
            locationButtonRect.set(locationCardRect.left, locBtnTop, locationCardRect.right, locationCardRect.bottom);
        }

        if (isViewOnce) {
            float cardTop = bubbleTop + headH + replyGap;
            viewOnceCardRect.set(bubbleLeft, cardTop, bubbleLeft + bubbleWidth, bubbleTop + bubbleHeight);
        }

        if (isSeenBubble) {
            float avatarSize = SEEN_AVATAR_SIZE_DP * density;
            float avatarGap = SEEN_AVATAR_GAP_DP * density;
            float rowTop = bubbleTop + headH + replyGap;
            float rowH = bubbleHeight - headH - replyGap;

            seenAvatarRect.set(bubbleLeft, rowTop, bubbleLeft + avatarSize, rowTop + avatarSize);
            seenCardRect.set(bubbleLeft + avatarSize + avatarGap, rowTop,
                    bubbleLeft + bubbleWidth, rowTop + rowH);

            if (seenHasThumb) {
                float padH = SEEN_CARD_PAD_H_DP * density;
                float padTop = SEEN_CARD_PAD_TOP_DP * density;
                float thumbW = SEEN_THUMB_W_DP * density;
                float thumbH = SEEN_THUMB_H_DP * density;
                seenThumbRect.set(seenCardRect.left + padH, seenCardRect.top + padTop,
                        seenCardRect.left + padH + thumbW, seenCardRect.top + padTop + thumbH);
            } else {
                seenThumbRect.setEmpty();
            }
        }

        if (isMediaGroup) {
            final int groupTightL = insetPx;
            float gridTop = bubbleTop + headH + replyGap + groupTightL;
            useGroupLayout(groupHasCaption ? bubbleWidth - groupTightL * 2 : 0);
            layoutGroupCells(bubbleLeft + groupTightL, gridTop);
            cachedGroupGridW = Math.round(groupLayoutBuf[0]);
            cachedGroupGridH = Math.round(groupLayoutBuf[1]);
            // groupContentRect is just the grid's own bounds — the caption
            // (when present) is a separate row below it, not part of this
            // rect, so it never overlaps the images. gridH comes from
            // onMeasure's cachedGroupGridH — same groupVisibleCount always
            // gives the same result, so no need to recompute + reallocate here.
            int groupGridH = cachedGroupGridH;
            groupContentRect.set(bubbleLeft + groupTightL, gridTop,
                    bubbleLeft + groupTightL + cachedGroupGridW, gridTop + groupGridH);

            // v1059: no overlay pill on the album any more — time/ticks live in a slim strip BELOW the grid
            // (drawn live via MediaRenderer.drawFooterStrip(), exactly like single media).
            mediaPillRect.setEmpty();
            if (!groupHasCaption) {
                mediaFooterRect.set(groupContentRect.left, groupContentRect.bottom - Math.round(MEDIA_FOOTER_STRIP_DP * density),
                        groupContentRect.right, groupContentRect.bottom);
            } else {
                mediaFooterRect.setEmpty();
            }
        }

        if (hasLinkPreview && !isMedia && !isMediaGroup && !isReelShare && !isContact && !isLocation && textLayout != null) {
            int linkGapTop = Math.round(LINK_PREVIEW_GAP_TOP_DP * density);
            float cardTop = bubbleTop + headH + replyGap + textLayout.getHeight() + linkGapTop;
            float side = hPad;
            if (linkModern()) {
                side = Math.round(LINK_CARD_INSET_DP * density);
                cardTop = linkTextHidden
                        ? bubbleTop + headH + side
                        : bubbleTop + headH + textTopPadPx() + textLayout.getHeight() + linkGapTop
                                + (hasLongText ? Math.round(READ_MORE_ROW_HEIGHT_DP * density) : 0);
            }
            linkCardRect.set(bubbleLeft + side, cardTop,
                    bubbleLeft + bubbleWidth - side, cardTop + linkCardHeight);
            if (linkHasThumb) {
                // same value the measure pass reserved, even if a name row widens the bubble
                float thumbH = linkModern() ? linkCardMeasuredW / 2 : LINK_PREVIEW_THUMB_HEIGHT_DP * density;
                linkThumbRect.set(linkCardRect.left, linkCardRect.top,
                        linkCardRect.right, linkCardRect.top + thumbH);
            } else {
                linkThumbRect.setEmpty();
            }
        } else {
            linkCardRect.setEmpty();
            linkThumbRect.setEmpty();
        }

        // ── Reaction badge — floats past the bubble's bottom edge, so the
        // view's total height must grow to fit it or it'd be clipped by
        // this View's own canvas bounds (unlike the old ConstraintLayout,
        // which just grew wrap_content to fit an overlapping sibling). ──
        int totalHeight = bubbleTop + bubbleHeight;
        if (hasReactions) {
            placeReactionsRect();   // v1466: shared with invalidateReactionsRegion(); handles the channel chip row
            totalHeight = Math.max(totalHeight, Math.round(reactionsRect.bottom
                    + (reactionsBelow ? REACTION_CHIP_BOTTOM_DP * density : 0f)));
        } else {
            reactionsRect.setEmpty();
        }

        if (channelStyle && showForwardBtn) {   // v1470: forward-pill row under the bubble (shares the row with reactions)
            placeChannelPill();
            totalHeight = Math.max(totalHeight, Math.round(channelPillRect.bottom + REACTION_CHIP_BOTTOM_DP * density));
        }

        // ── "Seen by" strip — own row BELOW everything above (bubble and the
        // reactions badge hanging off its corner), right-aligned to the
        // bubble's end edge. Reserves its height only while it exists. ──
        if (hasSeenBy) {
            float size = SEEN_BY_AVATAR_SIZE_DP * density;
            float stripW = seenByStripWidth();
            float top = totalHeight + SEEN_BY_TOP_GAP_DP * density;
            float right = bubbleRect.right - SEEN_BY_END_MARGIN_DP * density;
            seenByRect.set(right - stripW, top, right, top + size);
            totalHeight = Math.round(seenByRect.bottom + SEEN_BY_BOTTOM_GAP_DP * density);
        } else {
            seenByRect.setEmpty();
        }

        // v809: a bubble shorter than the avatar must not clip it (avatar hangs from the top now).
        if (hasGroupSenderAvatar) totalHeight = Math.max(totalHeight, (int) Math.ceil(groupSenderAvatarRect.bottom));

        setMeasuredDimension(parentWidth, totalHeight);
    }

    int dp(int v) {
        return Math.round(v * density);
    }

    /** Points groupLayoutBuf at the grid for this width (default 240dp if not wider), computing only if stale. */
    private void useGroupLayout(int widthPx) {
        if (widthPx <= Math.round(MediaGroupLayout.WIDTH_DP * density)) {
            if (groupBaseDensity != density) {
                MediaGroupLayout.compute(groupAspects, groupVisibleCount, density, groupBaseBuf);
                groupBaseDensity = density;
            }
            groupLayoutBuf = groupBaseBuf;
        } else {
            if (groupWideDensity != density || groupWideWidthPx != widthPx) {
                MediaGroupLayout.compute(groupAspects, groupVisibleCount, density, widthPx, groupWideBuf);
                groupWideDensity = density;
                groupWideWidthPx = widthPx;
            }
            groupLayoutBuf = groupWideBuf;
        }
    }

    /** Fills groupRects[0..groupVisibleCount) with absolute on-screen cell
     *  positions, anchored at (originX, originY) = top-left of the grid area. */
    private void layoutGroupCells(float originX, float originY) {
        final int n = groupVisibleCount;
        if (n <= 0) return;
        final float[] b = groupLayoutBuf;   // selected by useGroupLayout() just before
        for (int i = 0; i < n; i++) {
            final int o = 2 + 4 * i;
            groupRects[i].set(originX + b[o], originY + b[o + 1], originX + b[o + 2], originY + b[o + 3]);
        }
    }

    private static int maxLineWidth(StaticLayout layout) {
        int w = 0;
        for (int i = 0; i < layout.getLineCount(); i++) {
            w = Math.max(w, (int) Math.ceil(layout.getLineWidth(i)));
        }
        return w;
    }

    // ── PERF #5: Intercept broad invalidation paths so the static-bubble
    // cache is marked stale automatically by content-changing setters/binds.
    // Reaction and presence setters deliberately use invalidate(Rect)
    // directly because those visuals live in the dynamic overlay layer.

    // ── v827 helpers ─────────────────────────────────────────────────────
    /** Flip to false to restore the Picture cache on API 23-28 for plain-text bubbles. */
    private static final boolean LEGACY_DIRECT_DRAW_PLAIN_TEXT = true;
    /** Flip to false to disable idle-time record-ahead (v827). */
    private static final boolean PRERECORD_ENABLED = true;

    /** Plain text bubble = none of the special card/media/audio/file/poll layouts. */
    private boolean isPlainTextBubble() {
        return !(isReelShare || isContact || isLocation || isViewOnce || isSeenBubble
                || isCallEntry || isPoll || isMediaGroup || isMedia || isAudio || isFileBubble);
    }

    /** True while an animation/progress tick redraws the bubble every frame (cache bypassed). */
    private boolean shouldSkipFullCache() {
        boolean mediaDownloadActive = isMedia && mediaGated && mediaDownloading;
        boolean fileDownloadActive  = isFileBubble && fileIsDownloading;
        boolean groupDownloadActive = isMediaGroup
                && (mediaGroupRenderer.hasActiveIndeterminateSpinner() || hasActiveGroupCellDownload());
        // v828: playing audio no longer bypasses the cache — its live row is drawn in the overlay.
        return false; // v854: single media, file AND album progress are live-overlay now
    }

    // ── v827: idle-time record-ahead ─────────────────────────────────────
    // Adapter calls schedulePreRecord() for binds that happen OUTSIDE a layout/scroll
    // pass (RecyclerView GapWorker prefetch). In the next main-looper idle gap
    // (between frames) we measure+layout the still-detached view at the RV's item
    // width and record its RenderNode, so when it scrolls in the first draw is a
    // cache hit instead of a record inside the scroll frame. Budgeted per idle
    // callback; any mismatch just means the normal onDraw path records as before.
    private static final java.util.ArrayDeque<PreRecordJob> sPreQ = new java.util.ArrayDeque<>();
    private static boolean sPreIdleHooked;
    private static final int PRE_Q_MAX = 32;
    private static final long PRE_BUDGET_MS = 3;
    private static final long PRE_BUDGET_OPEN_MS = 6;       // chat-open window: bigger slices, tighter backstop
    private static final long PRE_OPEN_WINDOW_MS = 700;
    private static long sPreOpenUntil;
    /** Call when a chat screen opens (adapter attach): drains the record-ahead queue faster for ~700ms. */
    public static void armChatOpenPreRecord() {
        sPreOpenUntil = android.os.SystemClock.uptimeMillis() + PRE_OPEN_WINDOW_MS;
    }
    private static long preBudgetMs() {
        return android.os.SystemClock.uptimeMillis() < sPreOpenUntil ? PRE_BUDGET_OPEN_MS : PRE_BUDGET_MS;
    }
    private static long preBackstopMs() {
        return android.os.SystemClock.uptimeMillis() < sPreOpenUntil ? 8 : 24;
    }
    private boolean preRecordQueued;

    private static final class PreRecordJob {
        final java.lang.ref.WeakReference<MessageBubbleCanvasView> v;
        final int wSpec;
        PreRecordJob(MessageBubbleCanvasView v, int wSpec) {
            this.v = new java.lang.ref.WeakReference<>(v);
            this.wSpec = wSpec;
        }
    }

    private static final android.os.MessageQueue.IdleHandler PRE_IDLE = () -> {
        final long t0 = android.os.SystemClock.uptimeMillis();
        final long budget = preBudgetMs();
        while (!sPreQ.isEmpty() && android.os.SystemClock.uptimeMillis() - t0 < budget) {
            PreRecordJob j = sPreQ.pollFirst();
            MessageBubbleCanvasView v = j.v.get();
            if (v != null) v.runPreRecord(j.wSpec);
        }
        if (sPreQ.isEmpty()) { sPreIdleHooked = false; return false; }
        return true;
    };

    /** Main thread only. {@code wSpec} must be the EXACTLY width spec RecyclerView will use. */
    public void schedulePreRecord(int wSpec) {
        if (!PRERECORD_ENABLED || !SUPPORTS_RENDER_NODE || preRecordQueued) return;
        if (sPreQ.size() >= PRE_Q_MAX) {                   // bounded (v885: 12 -> 32)
            if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.preFullQ();
            return;
        }
        preRecordQueued = true;
        sPreQ.addLast(new PreRecordJob(this, wSpec));
        if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.preSched();
        if (!sPreIdleHooked) {
            sPreIdleHooked = true;
            android.os.Looper.myQueue().addIdleHandler(PRE_IDLE);
        }
        // v865: during fling the main looper is rarely truly idle, so the idle handler may never fire.
        // Backstop: one short drain ~1.5 frames later (budgeted 2 ms/run, runs BETWEEN frames, not in onDraw).
        if (!sPreDrainPosted) {
            sPreDrainPosted = true;
            sPreHandler.postDelayed(PRE_DRAIN, preBackstopMs());
        }
    }

    private static boolean sPreDrainPosted;
    private static final android.os.Handler sPreHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable PRE_DRAIN = MessageBubbleCanvasView::drainPreQueue;

    private static void drainPreQueue() {
        sPreDrainPosted = false;
        if (sPreQ.isEmpty()) return;
        if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.preFallback();
        final long t0 = android.os.SystemClock.uptimeMillis();
        final long budget = preBudgetMs();
        while (!sPreQ.isEmpty() && android.os.SystemClock.uptimeMillis() - t0 < budget) {
            PreRecordJob j = sPreQ.pollFirst();
            MessageBubbleCanvasView v = j.v.get();
            if (v != null) v.runPreRecord(j.wSpec);
        }
        if (!sPreQ.isEmpty()) { sPreDrainPosted = true; sPreHandler.postDelayed(PRE_DRAIN, preBackstopMs()); }
    }

    private void runPreRecord(int wSpec) {
        preRecordQueued = false;
        final boolean _st = com.callx.app.debug.BubblePerfStats.on;
        if (_st) com.callx.app.debug.BubblePerfStats.preRun();
        if (!SUPPORTS_RENDER_NODE || getVisibility() == GONE) { if (_st) com.callx.app.debug.BubblePerfStats.preEarly(); return; }
        if (shouldSkipFullCache()) { if (_st) com.callx.app.debug.BubblePerfStats.preEarly(); return; }
        try {
            // v865: attached to RV but a layout is still pending (bound mid-scroll-fill): the geometry
            // (bubbleRect/textLayout) is stale -> recording now would cache the wrong picture. RV's own
            // measure + first draw handles it.
            if (getParent() != null && isLayoutRequested()) {
                if (_st) com.callx.app.debug.BubblePerfStats.preStale();
                return;
            }
            if (getParent() == null) {
                // Detached prefetched view: lay it out ourselves (RV will re-use the
                // cached measure when its specs match, else it re-measures as usual).
                if (isLayoutRequested() || getWidth() <= 0 || getMeasuredWidth() <= 0) {
                    measure(wSpec, android.view.View.MeasureSpec.makeMeasureSpec(0,
                            android.view.View.MeasureSpec.UNSPECIFIED));
                    layout(0, 0, getMeasuredWidth(), getMeasuredHeight());
                }
            }
            final int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) { if (_st) com.callx.app.debug.BubblePerfStats.preEarly(); return; }
            if (!isReelShare && !isContact && !isLocation && !isFileBubble && !isViewOnce
                    && !isSeenBubble && !isCallEntry) {
                if (bubbleDrawable == null) { if (_st) com.callx.app.debug.BubblePerfStats.preEarly(); return; }
                if (!isMedia && !isMediaGroup && !isAudio && !isPoll && textLayout == null) {
                    if (_st) com.callx.app.debug.BubblePerfStats.preEarly();
                    return;
                }
            }
            if (isSharedNodeEligible()) {            // v885: lookup-or-record into the process-wide cache
                if (acquireSharedNode(w, h)) { sRenderCachePreRecorded++; return; }
            }
            if (fullBubbleRenderNode == null) fullBubbleRenderNode = new android.graphics.RenderNode("bubble");
            if (!fullBubbleDirty && w == fullBubblePictureW && h == fullBubblePictureH
                    && (fullBubbleEmptyRecord || fullBubbleRenderNode.hasDisplayList())) {            // already cached
                if (_st) com.callx.app.debug.BubblePerfStats.preCached();
                return;
            }
            final long _pre = com.callx.app.debug.BubblePerfStats.on ? System.nanoTime() : 0L;
            android.os.Trace.beginSection("Bubble.preRecord");
            fullBubbleRenderNode.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = fullBubbleRenderNode.beginRecording();
            try {
                drawBubbleContent(rc);
            } finally {
                fullBubbleRenderNode.endRecording();
                android.os.Trace.endSection();
            }
            fullBubbleEmptyRecord = !fullBubbleRenderNode.hasDisplayList();
            fullBubbleDirty = false;
            fullBubblePictureW = w;
            fullBubblePictureH = h;
            sRenderCachePreRecorded++;
            if (_pre != 0L) com.callx.app.debug.BubblePerfStats.pre(System.nanoTime() - _pre);
            if (isVideoMedia && com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.videoPre(); // v878
        } catch (RuntimeException e) {
            if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.preErr();
            markBubbleDirty();                         // fall back to normal onDraw record
        }
    }

    public static int sRenderCachePreRecorded;

    // ── v892: Read more/less node stash for media + album captions (not shared-node eligible) ──
    // On toggle the still-valid node of the state we are leaving is parked in slot[state]; toggling back swaps it in
    // instead of re-recording. ANY content dirtying (markBubbleDirty) invalidates both slots, so it can't go stale.
    private final android.graphics.RenderNode[] stNode = new android.graphics.RenderNode[2];
    private final int[] stW = new int[2], stH = new int[2];
    private final boolean[] stValid = new boolean[2];

    private void markBubbleDirty() {
        fullBubbleDirty = true;
        stValid[0] = false; stValid[1] = false;
    }

    /** Before flipping isTextExpanded. @return slot index that was stashed, or -1. */
    private int stashForToggle() {
        if (!SUPPORTS_RENDER_NODE || !(isMedia || isMediaGroup) || !hasLongText || fullBubbleDirty
                || fullBubbleRenderNode == null || !fullBubbleRenderNode.hasDisplayList()
                || fullBubblePictureW <= 0 || fullBubblePictureH <= 0) return -1;
        final int cur = isTextExpanded ? 1 : 0;
        final android.graphics.RenderNode spare = stNode[cur];
        stNode[cur] = fullBubbleRenderNode;
        fullBubbleRenderNode = spare;                 // may be null -> onDraw allocates
        stW[cur] = fullBubblePictureW; stH[cur] = fullBubblePictureH;
        return cur;
    }

    // ── v891 #2: idle pre-record of the OTHER Read more/less state ───────────
    private int lastWSpec, lastHSpec;
    private boolean hasLastSpec;
    private boolean otherPreQueued, otherPreDone;
    private CharSequence otherPreFor;
    private static final java.util.ArrayDeque<java.lang.ref.WeakReference<MessageBubbleCanvasView>> sOtherQ =
            new java.util.ArrayDeque<>();
    private static boolean sOtherHooked;
    private static final android.os.MessageQueue.IdleHandler OTHER_IDLE = () -> {
        java.lang.ref.WeakReference<MessageBubbleCanvasView> r = sOtherQ.pollFirst();   // one job per idle gap
        MessageBubbleCanvasView v = r != null ? r.get() : null;
        if (v != null) v.runOtherStatePreRecord();
        if (sOtherQ.isEmpty()) { sOtherHooked = false; return false; }
        return true;
    };

    private void scheduleOtherStatePreRecord() {
        if (!PRERECORD_ENABLED || !SUPPORTS_RENDER_NODE || otherPreQueued || sOtherQ.size() >= 6) return;
        otherPreQueued = true;
        sOtherQ.addLast(new java.lang.ref.WeakReference<>(this));
        if (!sOtherHooked) { sOtherHooked = true; android.os.Looper.myQueue().addIdleHandler(OTHER_IDLE); }
    }

    private void runOtherStatePreRecord() {
        otherPreQueued = false;
        if (!isAttachedToWindow() || !hasLastSpec || !hasLongText || isLayoutRequested() || fullBubbleDirty
                || getWidth() <= 0 || isAudio || isMedia || !isSharedNodeEligible()) return;
        final boolean was = isTextExpanded;
        final CharSequence src = sharedKeySrc;
        try {
            isTextExpanded = !was;
            onMeasure(lastWSpec, lastHSpec);           // layouts are cached -> cheap; fills bubbleRect/textLayout for the other state
            final int w = getMeasuredWidth(), h = getMeasuredHeight();
            if (w > 0 && h > 0 && hasLongText && isSharedNodeEligible()) {
                final SharedKey key = buildSharedKey(w, h);
                android.graphics.RenderNode n = SHARED_NODES.get(key);
                if (n == null || !n.hasDisplayList()) {
                    if (n == null) n = new android.graphics.RenderNode("tb");
                    n.setPosition(0, 0, w, h);
                    android.graphics.RecordingCanvas rc = n.beginRecording();
                    try { drawBubbleContent(rc); } finally { n.endRecording(); }
                    if (n.hasDisplayList()) putSharedNode(key, n);
                }
            }
        } catch (RuntimeException ignored) {
        } finally {
            isTextExpanded = was;
            onMeasure(lastWSpec, lastHSpec);           // restore every measured field + dims
            if (isSharedNodeEligible()) restoreTextBubbleLiveState();   // footer anchor + readMoreRect of the real state
            otherPreDone = true;
            otherPreFor = src;
        }
    }

    /** v826: single custom-drawn view; avoids an offscreen saveLayer when alpha < 1. */
    @Override
    public boolean hasOverlappingRendering() {
        return false;
    }

    /** v885: redraw only (display list + sharedNode stay valid). Use for overlay-only state
     *  (search highlight, forward btn, presence, reactions, seen-by, reply press). */
    private void invalidateOverlay() {
        overlayDirty = true;
        super.invalidate();
    }

    @Override
    public void invalidate() {
        overlayDirty = true;
        if (!fullBubbleDirty && com.callx.app.debug.BubblePerfStats.on) {
            com.callx.app.debug.BubblePerfStats.dirtiedWhileClean(isVideoMedia);   // v865: who re-dirties a clean cached bubble
        }
        markBubbleDirty();
        super.invalidate();
    }
    @Override
    public void postInvalidateOnAnimation() {
        overlayDirty = true;
        markBubbleDirty();
        super.postInvalidateOnAnimation();
    }

    /**
     * True while at least one visible group-cell is actively downloading,
     * indeterminate OR determinate. Counterpart to
     * MediaGroupRenderer#hasActiveIndeterminateSpinner() (which only fires
     * for prog &lt; 0) — this one also covers a real 0-100% value ticking,
     * so onDraw() can bypass the outer full-bubble cache for the whole
     * lifetime of a cell's download, not just its indeterminate opening.
     */
    /** Sent group with at least one cell still uploading/queued or failed (drives the pill's pending clock). */
    boolean hasPendingGroupUpload() {
        if (!sent) return false;
        for (boolean b : groupCellPending) if (b) return true;
        for (boolean b : groupCellFailed) if (b) return true;
        return false;
    }

    private boolean hasActiveGroupCellDownload() {
        if (groupGateActive) return false;
        int last = groupVisibleCount - 1;
        boolean lastIsOverlay = groupRemaining > 0;
        for (int i = 0; i < groupVisibleCount; i++) {
            if (lastIsOverlay && i == last) continue;
            if (i >= groupCellPending.length || !groupCellPending[i]) continue;
            if (i >= groupCellDownloading.length || !groupCellDownloading[i]) continue;
            return true;
        }
        return false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!com.callx.app.debug.OpenPerfLog.collecting) { onDrawInner(canvas); return; }
        final long _t = System.nanoTime();
        onDrawInner(canvas);
        com.callx.app.debug.OpenPerfLog.acc("bubble.onDraw", System.nanoTime() - _t);
    }

    private void onDrawInner(Canvas canvas) {
        super.onDraw(canvas);
        // FIX: a recycled bitmap (Glide pool reclaim / cache trim) must never be replayed from a cached
        // RenderNode/shader. Cached nodes bypass MediaRenderer's own isRecycled() check, so the bubble
        // drew blank with only the live footer on top. Drop every cache that could still point at it.
        if (mediaBitmap != null && mediaBitmap.isRecycled()) {
            mediaBitmap = null;
            mediaBitmapIsPlaceholder = false;
            sharedNode = null;
            staticPictureDirty = true;
            markBubbleDirty();
            purgeRecycledMediaNodes();
            MediaRenderer.clearShaderCache();
        }
        // Guard: content we need to draw must exist
        if (!isReelShare && !isContact && !isLocation && !isFileBubble && !isViewOnce && !isSeenBubble && !isCallEntry) {
            if (bubbleDrawable == null) return;
            if (!isMedia && !isMediaGroup && !isAudio && !isPoll && textLayout == null) return;
        }

        // PERF #5/#3: Static-bubble Picture cache plus a dynamic overlay
        // layer for reaction and presence indicators.
        // Bypass for animation/ticking cases that redraw on every progress
        // event, not just every frame:
        //   • ANY active download/upload — single media, media group, or
        //     file bubble — whether the spinner is indeterminate (unknown
        //     %, arc redrawn every frame) or determinate (a real 0-100%
        //     value ticking a handful of times a second). Each is handled
        //     inside its own drawXWithOptionalCache() via the nested
        //     cachedMediaPicture/cachedMediaRenderNode (see those methods'
        //     javadocs) — that inner cache/direct-draw already redraws only
        //     the small media/file/cell region, not the whole bubble.
        //     Previously only the indeterminate case bypassed the OUTER
        //     full-bubble cache; a determinate tick (e.g. setGroupCellProgress()
        //     firing every onProgress callback) still fell through to a full
        //     Picture/RenderNode re-recording of the ENTIRE bubble — background,
        //     text, footer, reactions, everything — on every single percentage
        //     change. Folding determinate progress into this bypass means a
        //     download tick now only ever re-draws its own small region.
        //   • audio waveform progress bar (~60fps redraws during playback)
        // v827: legacy (API < 29) Picture replay on a HW canvas is op-by-op, so
        // for plain-text bubbles record+replay costs more than drawing directly.
        boolean skipFullCache = shouldSkipFullCache()
                || (LEGACY_DIRECT_DRAW_PLAIN_TEXT && !SUPPORTS_RENDER_NODE && isPlainTextBubble());

        int w = getWidth(), h = getHeight();
        if (!skipFullCache && w > 0 && h > 0) {
            // RenderNode path (API 29+, hardware-accelerated canvas only).
            // Falls through to the Picture path below for older API levels
            // or the rare software-canvas draw (e.g. a bitmap snapshot).
            if (SUPPORTS_RENDER_NODE && canvas.isHardwareAccelerated()) {
                if (isSharedNodeEligible()) {
                    if (acquireSharedNode(w, h)) {
                        if (hasLongText && (!otherPreDone || otherPreFor != sharedKeySrc)) scheduleOtherStatePreRecord();
                        canvas.drawRenderNode(sharedNode);
                        drawDynamicOverlayLayer(canvas);
                        return;
                    }
                }
                sharedNode = null;
                if (fullBubbleRenderNode == null) {
                    fullBubbleRenderNode = new android.graphics.RenderNode("bubble");
                }
                boolean hit = !fullBubbleDirty
                        && w == fullBubblePictureW && h == fullBubblePictureH
                        && (fullBubbleEmptyRecord || fullBubbleRenderNode.hasDisplayList());
                if (!hit && hasLongText) {                  // v892: other Read more/less state parked at toggle time?
                    final int want = isTextExpanded ? 1 : 0;
                    final android.graphics.RenderNode sn = stNode[want];
                    if (stValid[want] && sn != null && sn.hasDisplayList() && stW[want] == w && stH[want] == h) {
                        stNode[want] = fullBubbleRenderNode;   // junk/stale node becomes the spare
                        fullBubbleRenderNode = sn;
                        stValid[want] = false;
                        fullBubbleDirty = false; fullBubbleEmptyRecord = false;
                        fullBubblePictureW = w; fullBubblePictureH = h;
                        hit = true;
                    }
                }
                if (hit) {
                    // Cache hit: replay the GPU-side display list — no CPU
                    // draw-op walk at all, cheaper than canvas.drawPicture().
                    sRenderCacheHits++;
                    if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.hit();
                    canvas.drawRenderNode(fullBubbleRenderNode);
                    drawDynamicOverlayLayer(canvas);
                    return;
                }
                sRenderCacheMisses++;
                if (com.callx.app.debug.BubblePerfStats.on) {
                    com.callx.app.debug.BubblePerfStats.missWhy(fullBubbleDirty,
                            w != fullBubblePictureW || h != fullBubblePictureH, !fullBubbleRenderNode.hasDisplayList());
                    if (!fullBubbleDirty && w == fullBubblePictureW && h == fullBubblePictureH) {
                        com.callx.app.debug.BubblePerfStats.noDlInfo(isAttachedToWindow(), fullBubbleEmptyRecord); // v880
                    }
                }
                final long _pt = com.callx.app.debug.BubblePerfStats.on ? System.nanoTime() : 0L;
                android.os.Trace.beginSection("Bubble.record");
                fullBubbleRenderNode.setPosition(0, 0, w, h);
                android.graphics.RecordingCanvas rc = fullBubbleRenderNode.beginRecording();
                drawBubbleContent(rc);
                fullBubbleRenderNode.endRecording();
                fullBubbleEmptyRecord = !fullBubbleRenderNode.hasDisplayList();
                android.os.Trace.endSection();
                if (_pt != 0L) com.callx.app.debug.BubblePerfStats.rec(System.nanoTime() - _pt);
                if (isAudio) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_REC_AUDIO, System.nanoTime() - _pt);   // v1278
                if (isVideoMedia && com.callx.app.debug.BubblePerfStats.on) {
                    com.callx.app.debug.BubblePerfStats.videoRec(); // v878
                    com.callx.app.debug.BubblePerfStats.videoRecWhy(fullBubbleDirty); // v880
                }
                fullBubbleDirty    = false;
                fullBubblePictureW = w;
                fullBubblePictureH = h;
                canvas.drawRenderNode(fullBubbleRenderNode);
                drawDynamicOverlayLayer(canvas);
                return;
            }
            if (!fullBubbleDirty && fullBubblePicture != null
                    && w == fullBubblePictureW && h == fullBubblePictureH) {
                // Cache hit: replay the recorded Picture — ~0 CPU cost
                if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.hit();
                canvas.drawPicture(fullBubblePicture);
                drawDynamicOverlayLayer(canvas);
                return;
            }
            // Cache miss or stale: record fresh
            if (fullBubblePicture == null) fullBubblePicture = new android.graphics.Picture();
            final long _pt2 = com.callx.app.debug.BubblePerfStats.on ? System.nanoTime() : 0L;
            Canvas pc = fullBubblePicture.beginRecording(w, h);
            drawBubbleContent(pc);
            fullBubblePicture.endRecording();
            if (_pt2 != 0L) com.callx.app.debug.BubblePerfStats.rec(System.nanoTime() - _pt2);
            if (isAudio) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_REC_AUDIO, System.nanoTime() - _pt2);   // v1278
            if (isVideoMedia && com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.videoRec(); // v878
            fullBubbleDirty    = false;
            fullBubblePictureW = w;
            fullBubblePictureH = h;
            canvas.drawPicture(fullBubblePicture);
            drawDynamicOverlayLayer(canvas);
            return;
        }
        // Animated path — draw directly, no caching
        drawBubbleContent(canvas);
        drawDynamicOverlayLayer(canvas);
    }

    /** All bubble drawing logic, called from onDraw. Extracted so we can draw
     *  into either a Picture-recording canvas or the real canvas. */
    private void drawBubbleContent(Canvas canvas) {
        bigReactionSlot = false;
        footerLiveValid = false; // v853: re-armed by drawFooter() only if this bind really has a footer row
        footerExpiryBaseY = Float.NaN; // v1303: re-armed by FileBubbleRenderer only
        fileExpLiveStr = null;         // v1304: re-measure after a re-record (font scale / size change)
        if (!isContact && !isLocation && !isReelShare && !isViewOnce && !isSeenBubble && !isCallEntry
                && !(isMedia && (isVideoNote || isStickerBubble))
                && !isBubblelessMedia()) {
            // Contact, location, and reel-share cards are bubbleless
            // (matches WhatsApp/Instagram — the card itself is the full
            // visual, an extra bubble frame just adds wasted padding, and
            // for reel-share the bubbleDrawable's own corner/tail shape
            // doesn't match the card's rounding, so it peeked out from
            // behind the card's rounded corners — see the reel-share
            // measure/position blocks above). View-once (own per-variant
            // solid colour, self-painted), seen-notification, and
            // call-entry stay bubbleless too — system-style pills/cards,
            // not regular message content.
            // File still draws the normal bubble behind it (that was a
            // genuine missing-background bug fix, unrelated to this one).
            bubbleDrawable.setBounds(
                    (int) bubbleRect.left, (int) bubbleRect.top,
                    (int) bubbleRect.right, (int) bubbleRect.bottom);
            bubbleDrawable.draw(canvas);
        }

        // v895: "Pinned" label is drawn in the overlay layer (drawDynamicOverlayLayer), not baked into the node.

        // v1129: group sender name moved to drawDynamicOverlayLayer (live, never baked into the node).


        if (hasForwarded) {
            drawForwardedLabel(canvas);
        }

        int hPad = Math.round(H_PADDING_DP * density);
        int vPad = Math.round(V_PADDING_DP * density);

        if (hasReply) {
            drawReplyPreview(canvas);
        }

        if (isReelShare) {
            drawCardInChild(canvas, CARD_REEL);          // v894
        } else if (isContact) {
            drawCardInChild(canvas, CARD_CONTACT);       // v894
        } else if (isLocation) {
            drawCardInChild(canvas, CARD_LOCATION);      // v894
        } else if (isViewOnce) {
            viewOnceRenderer.draw(canvas);
        } else if (isSeenBubble) {
            drawCardInChild(canvas, CARD_SEEN);          // v894
        } else if (isCallEntry) {
            drawCallEntry(canvas);
        } else if (isPoll) {
            drawPollCard(canvas);                        // v989: static + vote child nodes
        } else if (isMediaGroup) {
            drawMediaGroupWithOptionalCache(canvas, vPad);
        } else if (isMedia) {
            drawMediaWithOptionalCache(canvas, hPad, vPad);
        } else if (isAudio) {
            // v828: live row lives in drawDynamicOverlayLayer(); cache only the static part.
            // v894: static part (or just the footer anchor while playing) is its own child node.
            drawCardInChild(canvas, CARD_AUDIO);
        } else if (isFileBubble) {
            drawFileBubbleWithOptionalCache(canvas);
        } else {
            float textBlockTop = bubbleTop + headH + textReplyGapPx() + textTopPadPx();   // v1322
            canvas.save();
            canvas.translate(bubbleLeft + hPad, textBlockTop);
            if (!(linkTextHidden && linkModern())) textLayout.draw(canvas);
            canvas.restore();

            // ── Read-more / Read-less strip ──────────────────────────────
            // Draw the tappable link and record its hit rect.  The strip
            // lives in the readMoreRowH gap we added to bubbleHeight in
            // onMeasure(), between the text block and the footer.
            if (hasLongText) {
                drawReadMoreStrip(canvas, bubbleLeft + hPad, textBlockTop + textLayout.getHeight());
            } else {
                readMoreRect.setEmpty();
            }

            if (hasLinkPreview) {
                linkPreviewRenderer.draw(canvas);
            }

            drawFooter(canvas, footerBaseline(), footerRight(hPad));
        }

    }

    /**
     * Draws the small stateful overlay layer on top of the cached static
     * bubble. These indicators can change independently of message geometry
     * while the row remains bound, so they must not be baked into the static
     * Picture/RenderNode.
     */
    /** v826: plain-text bubbles only — same translate as the text block in drawBubbleContent(). */
    private void drawSearchHighlightOverlay(Canvas canvas) {
        if (textLayout == null || !isPlainTextBubble() || (linkTextHidden && linkModern())) return;
        int hPad = Math.round(H_PADDING_DP * density);
        int vPad = Math.round(V_PADDING_DP * density);
        canvas.save();
        canvas.translate(bubbleLeft + hPad, bubbleTop + headH + textReplyGapPx() + textTopPadPx());   // v1322
        drawSearchHighlight(canvas);
        canvas.restore();
    }

    // ── v1263 PERF: while an audio bubble PLAYS, every tick re-ran the whole overlay (footer, pin label, group name, avatar,
    // reactions...) although only the live row changed. The overlay is now two child nodes (before / after the row) that
    // are replayed untouched on tick-only draws; the row itself is drawn direct (it changes every tick anyway).
    // Any non-tick invalidate (invalidate()/invalidateOverlay()/postInvalidateOnAnimation()/drawable/geometry change)
    // marks the nodes dirty -> re-recorded on the next draw. (v1264: the old 8-reuse safety cap is gone - nodes are replayed until dirtied.)
    private static final boolean LIVE_OVERLAY_SPLIT = true;
    private android.graphics.RenderNode overlayPreNode, overlayPostNode;
    private boolean overlayDirty = true, overlayPreEmpty, overlayPostEmpty;
    private int overlayW = -1, overlayH = -1, overlayBL, overlayBT, overlayBR, overlayBB;

    /** Tick-only invalidate (live audio row): redraws without dirtying the cached overlay nodes. */
    private void tickInvalidate(android.graphics.Rect r) {
        super.invalidate(r);
    }

    @SuppressWarnings("deprecation")
    @Override public void invalidate(android.graphics.Rect dirty) { overlayDirty = true; super.invalidate(dirty); }
    @SuppressWarnings("deprecation")
    @Override public void invalidate(int l, int t, int r, int b) { overlayDirty = true; super.invalidate(l, t, r, b); }
    @Override public void invalidateDrawable(@NonNull android.graphics.drawable.Drawable who) {
        overlayDirty = true; super.invalidateDrawable(who);
    }

    private void drawDynamicOverlayLayer(Canvas canvas) {
        if (bigReactionLive && bigReactionSlot && bigReactionEmoji != null && bigReactionScale > 0.01f) {
            final int save = canvas.save();
            canvas.scale(bigReactionScale, bigReactionScale, replyThumbDstRect.left, replyThumbDstRect.bottom);
            drawBigReactionBadge(canvas);
            canvas.restoreToCount(save);
        }
        if (LIVE_OVERLAY_SPLIT && isAudio && audioPlaying && SUPPORTS_RENDER_NODE && !sharedRecording
                && canvas.isHardwareAccelerated() && getWidth() > 0 && getHeight() > 0) {
            drawAudioLiveSplit(canvas);
            return;
        }
        drawOverlayPre(canvas);
        if (isAudio && audioPlaying) {
            audioRenderer.drawRow(canvas, Math.round(H_PADDING_DP * density), Math.round(V_PADDING_DP * density));
        }
        drawOverlayPost(canvas);
    }

    private void drawAudioLiveSplit(Canvas canvas) {
        final int w = getWidth(), h = getHeight();
        final int bl = Float.floatToIntBits(bubbleRect.left), bt = Float.floatToIntBits(bubbleRect.top);
        final int br = Float.floatToIntBits(bubbleRect.right), bb = Float.floatToIntBits(bubbleRect.bottom);
        if (overlayPreNode == null) {
            overlayPreNode = new android.graphics.RenderNode("ovPre");
            overlayPostNode = new android.graphics.RenderNode("ovPost");
            overlayPreNode.setClipToBounds(false);
            overlayPostNode.setClipToBounds(false);
        }
        final boolean valid = !overlayDirty && w == overlayW && h == overlayH
                && bl == overlayBL && bt == overlayBT && br == overlayBR && bb == overlayBB
                && (overlayPreEmpty || overlayPreNode.hasDisplayList())
                && (overlayPostEmpty || overlayPostNode.hasDisplayList());
        if (!valid) {
            overlayPreNode.setPosition(0, 0, w, h);
            android.graphics.RecordingCanvas rc = overlayPreNode.beginRecording();
            try { drawOverlayPre(rc); } finally { overlayPreNode.endRecording(); }
            overlayPreEmpty = !overlayPreNode.hasDisplayList();
            overlayPostNode.setPosition(0, 0, w, h);
            rc = overlayPostNode.beginRecording();
            try { drawOverlayPost(rc); } finally { overlayPostNode.endRecording(); }
            overlayPostEmpty = !overlayPostNode.hasDisplayList();
            overlayW = w; overlayH = h; overlayBL = bl; overlayBT = bt; overlayBR = br; overlayBB = bb;
            overlayDirty = false;
        }
        canvas.drawRenderNode(overlayPreNode);
        audioRenderer.drawRow(canvas, Math.round(H_PADDING_DP * density), Math.round(V_PADDING_DP * density));
        canvas.drawRenderNode(overlayPostNode);
    }

    // v1263 PERF: song-title measure + END-ellipsize results are process-wide (a recycled / scrolled-back / re-bound song bubble
    // with the same title+width costs two map lookups instead of a glyph-run measure on the main thread at layout time).
    private static final android.util.LruCache<String, Float> TITLE_MEASURE_CACHE = new android.util.LruCache<>(128);
    private static final android.util.LruCache<String, String> TITLE_ELLIPSIS_CACHE = new android.util.LruCache<>(256);

    private static float measureTitleCached(String src, TextPaint p) {
        final String k = p.getTextSize() + "|" + src;
        final Float c = TITLE_MEASURE_CACHE.get(k);
        if (c != null) return c;
        final float m = p.measureText(src);
        TITLE_MEASURE_CACHE.put(k, m);
        return m;
    }

    private static String ellipsizeTitleCached(String src, TextPaint p, int widthPx) {
        final String k = widthPx + "|" + p.getTextSize() + "|" + src;
        final String c = TITLE_ELLIPSIS_CACHE.get(k);
        if (c != null) return c;
        final String r = ellipsizeEnd(src, p, widthPx);
        TITLE_ELLIPSIS_CACHE.put(k, r);
        return r;
    }

    /** v1266 (#8): single native breakText pass instead of TextUtils.ellipsize's per-char MeasuredParagraph walk. Same END cut + "…". */
    static String ellipsizeEnd(String src, TextPaint p, int widthPx) {
        if (widthPx <= 0) return "";
        final float ell = p.measureText("\u2026");
        if (ell > widthPx) return "";
        final int n = p.breakText(src, true, widthPx - ell, null);
        if (n >= src.length()) return src;
        return src.substring(0, n) + "\u2026";
    }

    // v1266 (#8): last real title-slot widths seen at layout (volatile, like sLastKnownAudioWaveformWidthPx) + a private paint
    // identical to audioTitlePaint() (same size, default typeface) so the off-thread warm-up fills the SAME cache keys.
    private static volatile int sLastKnownTitleW = -1, sLastKnownTitleWN = -1;
    private static TextPaint sTitleWarmPaint;
    private static float sTitleWarmDensity = -1f;

    /** v1288: IO-thread warm of a document name's ellipsize result. */
    public static void precomputeFileName(@Nullable String fileName, @NonNull Context ctx) {
        final String name = (fileName != null && !fileName.isEmpty()) ? fileName : "File";   // same as bindFile()
        FileBubbleRenderer.prewarmName(name, ctx.getResources().getDisplayMetrics());
    }

    /**
     * Off-thread (call from entityToModel): measure + ellipsize a song title for the last known slot widths, so the first
     * layout of that bubble on the main thread is two LruCache lookups. Never throws; no-ops until one song bubble was laid out.
     */
    public static void precomputeMusicTitleIfPossible(@Nullable String title) {
        final int w = sLastKnownTitleW, wn = sLastKnownTitleWN;
        if (title == null || title.isEmpty() || w <= 0) return;
        try {
            synchronized (TITLE_MEASURE_CACHE) {
                final float d = android.content.res.Resources.getSystem().getDisplayMetrics().density;
                if (sTitleWarmPaint == null || sTitleWarmDensity != d) {
                    sTitleWarmPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                    sTitleWarmPaint.setTextSize(12.5f * d);
                    sTitleWarmDensity = d;
                }
                final float m = measureTitleCached(title, sTitleWarmPaint);
                if (m > wn && wn > 0) ellipsizeTitleCached(title, sTitleWarmPaint, wn);
                if (m > w) ellipsizeTitleCached(title, sTitleWarmPaint, w);
            }
        } catch (Throwable ignored) { }
    }

    private void drawOverlayPre(Canvas canvas) {
        // v853: footer pieces first (z-order = where they used to sit inside the cached node).
        if (isMedia) {
            if (voiceStripLive()) mediaRenderer.drawVoiceStrip(canvas);
            if (!mediaFooterRect.isEmpty() && hasFooterStrip()) {
                mediaRenderer.drawFooterStrip(canvas); // v852: live — never baked into the cached node
            }
        } else if (isMediaGroup) {
            mediaGroupRenderer.drawCellBadgesLive(canvas); // v854
            if (!mediaFooterRect.isEmpty() && hasFooterStrip()) {
                mediaRenderer.drawFooterStrip(canvas); // v1059: live strip under the grid — never baked into the node
            }
        } else if (isReelShare) {
            if (!mediaPillRect.isEmpty()) reelShareRenderer.drawPill(canvas);
        }
        if (isMedia && mediaGated) {
            mediaRenderer.drawMediaGateScrimLive(canvas);  // v877: scrim is live (not baked in the node)
            mediaRenderer.drawMediaGatePillLive(canvas);   // v853
        } else if (isMedia && isVideoMedia) {
            mediaRenderer.drawVideoPlayGlyphLive(canvas);  // v877: play glyph is live (hidden while gated)
        } else if (isFileBubble && fileIsDownloading) {
            fileBubbleRenderer.drawRingLive(canvas);       // v853
        }
        if (isPinned) drawPinnedLabel(canvas);   // v895: live, so pin toggles / theme never re-record the node
        if (hasGroupSender) drawGroupSenderName(canvas); // v1129: live too -> name/colour changes never re-record
        if (hasReply && replyPressed) drawReplyPressedOverlay(canvas);
        if (hasLinkPreview && linkPressed) {
            if (linkModern()) {
                ensureLinkCardPath();
                canvas.drawPath(linkCardPath, linkPressedPaint);
            } else {
                final float lr = LINK_PREVIEW_CORNER_DP * density;
                canvas.drawRoundRect(linkCardRect, lr, lr, linkPressedPaint);
            }
        }
        if (hasGroupSenderAvatar && groupSenderAvatarShown) drawGroupSenderAvatar(canvas); // v854: live
        if (footerLiveValid) drawFooterLive(canvas);
        if (isContact) { // v1301: time + tick, bottom-right of the card's top section (dark card -> white text, no pill)
            drawCardFooterLive(canvas, contactCardRect.right - 8f * density,
                    isInviteCard ? contactButtonRect.bottom - 9.5f * density
                            : contactButtonRect.bottom - 5.5f * density, false); // v1671: in the button row
        } else if (isLocation) { // v1301: time + tick, glass pill at the map header's bottom-right
            drawCardFooterLive(canvas, locationMapRect.right - 6f * density,
                    locationMapRect.bottom - 6f * density, true);
        }
        if (hasExpiry) { // v858: contact/location corner countdown pill is live (was baked into the cached node)
            if (isContact) drawCornerExpiryPill(canvas, contactCardRect);
            else if (isLocation) drawCornerExpiryPill(canvas, locationMapRect);
        }
        if (isPoll) drawPollVotersLive(canvas);   // v987: voter avatars are live, never baked into the card node
    }

    private void drawOverlayPost(Canvas canvas) {
        if (searchHighlightQuery != null) {
            drawSearchHighlightOverlay(canvas);
        }
        if (showForwardBtn) {
            drawForwardButton(canvas);   // outside static cache so tap animation can run
        }
        if (hasReactions) {
            drawReactionsBadge(canvas);
        }
        if (hasSeenBy) {
            drawSeenByStrip(canvas);
        }
        if (isBeingViewed) {
            drawViewingDot(canvas);
        }
        if (isBeingPlayed) {
            drawPlayingBadge(canvas);
        }
    }

    /**
     * Draws the "Seen by" strip: overlapping reader circles left→right
     * (earliest reader first, later ones on top) plus an optional grey
     * "+N" chip. Bitmap circles reuse one cached BitmapShader per slot
     * (rebuilt only when that slot's bitmap changes) and just re-aim its
     * local matrix — nothing is allocated per frame. A slot whose photo
     * hasn't resolved (or that has none) draws a flat placeholder circle.
     */
    private void seenByStateChanged() {
        seenByNodeValid = false;
        seenByDrawsSinceChange = 0;
    }

    private void drawSeenByStrip(Canvas canvas) {
        if (seenByRect.isEmpty()) return;
        final float size = SEEN_BY_AVATAR_SIZE_DP * density;
        final float overlap = SEEN_BY_AVATAR_OVERLAP_DP * density;
        // v1123: first draw after any change goes straight to the canvas (a one-shot draw must not pay for recording a
        // node); from the second unchanged draw on, the strip is one drawRenderNode instead of up to 11 draw ops.
        if (SUPPORTS_RENDER_NODE && canvas.isHardwareAccelerated()
                && (seenByNodeValid || ++seenByDrawsSinceChange > 1)) {
            if (seenByNode == null) {
                seenByNode = new android.graphics.RenderNode("seenBy");
                seenByNodeRect = new RectF();
            }
            if (!seenByNodeValid || !seenByNodeRect.equals(seenByRect)) {
                final int l = (int) Math.floor(seenByRect.left);
                final int t = (int) Math.floor(seenByRect.top);
                final float fx = seenByRect.left - l;   // keep the exact sub-pixel placement of the direct draw
                final float fy = seenByRect.top - t;
                final int w = (int) Math.ceil(fx + seenByRect.width()) + 1;
                final int h = (int) Math.ceil(fy + size) + 1;
                seenByNode.setPosition(l, t, l + w, t + h);
                final android.graphics.RecordingCanvas rc = seenByNode.beginRecording();
                try {
                    seenByAvatars.draw(rc, fx, fy, size, overlap);
                } finally {
                    seenByNode.endRecording();
                }
                seenByNodeRect.set(seenByRect);
                seenByNodeValid = true;
            }
            canvas.drawRenderNode(seenByNode);
            return;
        }
        // v1122: shared MiniAvatarStrip (one plain blit per slot, shared static paints) — no per-view copy.
        seenByAvatars.draw(canvas, seenByRect.left, seenByRect.top, size, overlap);
    }

    private void drawReactionsBadge(Canvas canvas) {
        // PERF ADV: reuse cached FontMetrics — getFontMetrics() allocates a new
        // object on every call, adding GC pressure at 60fps during scroll.
        if (reactionsTextFM == null) reactionsTextFM = reactionsTextPaint.getFontMetrics();
        if (reactionsBelow) {   // v1466: translucent chip + text, fully below the bubble
            sReactionChipPaint.setColor((footerPaint.getColor() & 0x00FFFFFF) | 0x26000000);
            final float r = reactionsRect.height() / 2f;
            canvas.drawRoundRect(reactionsRect, r, r, sReactionChipPaint);
            canvas.drawText(reactionsText, reactionsRect.left + REACTION_CHIP_PAD_H_DP * density,
                    reactionsRect.bottom - REACTION_CHIP_PAD_V_DP * density - reactionsTextFM.descent, reactionsTextPaint);
            return;
        }
        float baselineY = reactionsRect.bottom - reactionsTextFM.descent;
        canvas.drawText(reactionsText, reactionsRect.left, baselineY, reactionsTextPaint);
        if (!reactionAvatars.isEmpty()) {
            float size = REACTION_AVATAR_SIZE_DP * density;
            float overlap = REACTION_AVATAR_OVERLAP_DP * density;
            float left = reactionsRect.right - reactionAvatars.width(size, overlap);
            float top = reactionsRect.centerY() - size / 2f;
            reactionAvatars.draw(canvas, left, top, size, overlap);
        }
    }

    /** Extra badge width taken by the reactor avatars (0 when none). Right-anchored, so it only moves the badge's LEFT edge. */
    private float reactionAvatarsExtraWidth() {
        if (reactionAvatars == null || reactionAvatars.isEmpty()) return 0f;
        return REACTION_AVATAR_GAP_DP * density + reactionAvatars.width(
                REACTION_AVATAR_SIZE_DP * density, REACTION_AVATAR_OVERLAP_DP * density);
    }

    /**
     * Reactor avatars after the emoji(s) on the reaction badge (group chats).
     * Call right after setReactions(). Returns true when the set changed — the
     * caller then (re)requests one bitmap per slot via setReactionAvatarBitmap().
     * Width-only effect on the badge (right-anchored → left edge moves), so it
     * goes through the same dirty-region path as a reaction text change, never a re-measure.
     */
    public boolean setReactionAvatars(@NonNull String key, int count) {
        boolean changed = reactionAvatars.set(key, count, 0);
        if (changed && hasReactions) invalidateReactionsRegion();
        return changed;
    }

    /** Key-guarded (see MiniAvatarStrip): a late load for a stale reactor set is dropped. */
    public void setReactionAvatarBitmap(@NonNull String key, int slot, @Nullable Bitmap bitmap) {
        if (reactionAvatars.setBitmap(key, slot, bitmap) && hasReactions) invalidateReactionsRegion();
    }

    /** No reactor avatars (no reactions, or not a group chat). */
    public void clearReactionAvatars() {
        if (reactionAvatars.isEmpty()) return;
        reactionAvatars.clear();
        if (hasReactions) invalidateReactionsRegion();
    }

    private void drawPinnedLabel(Canvas canvas) {
        // Sits in the [0, bubbleTop) strip reserved above the bubble in
        // onMeasure, right-aligned to the bubble's own right edge (works
        // for sent AND received, since each bubble's own right edge is
        // used rather than the parent row's right edge).
        canvas.drawText(PINNED_LABEL_TEXT, bubbleRect.right - pinnedLabelWidth, pinnedBaselineY, pinnedLabelPaint);
    }

    /** v1335: drawn inline — two ops (one drawText + one drawBitmap) cost less than a per-view RenderNode
     *  (allocation + re-record on every recycle), and a plain draw is replayed from the view's own display list. */
    private void drawGroupSenderName(Canvas canvas) {
        drawGroupSenderNameInline(canvas);
    }

    private void drawGroupSenderNameInline(Canvas canvas) {
        // Same reserved row as the pinned label, but left-aligned to the
        // bubble's own left edge (opposite corner) — bubbleRect.left already
        // accounts for the avatar-column shift onMeasure applies when
        // hasGroupSenderAvatar is set, so this naturally starts right after
        // the avatar, matching tv_sender_name's constraintStart_toEndOf
        // iv_sender_avatar in the legacy layout.
        // Also used for the 📢 broadcast badge — the caller composes
        // whichever string applies (see setGroupSender()'s doc).
        if (!groupBadgeGeomValid) layoutGroupName();
        // v29: inside the bubble, shade the member colour until it is readable on the actual fill.
        // Resolved at draw time so a theme / bubble colour change is picked up too.
        groupSenderPaint.setColor(nameInside ? readableNameColor(groupSenderBaseColor) : groupSenderBaseColor);
        canvas.drawText(groupNameShown, groupNameX, groupSenderBaselineY, groupSenderPaint);
    }

    /** Name slot geometry — once per name / layout change (never per draw): resolves the shown (possibly ellipsized) text. */
    private void layoutGroupName() {
        final int viewW = getWidth();
        groupBadgeGeomValid = viewW > 0; // not laid out yet -> retry on the next draw
        groupNameShown = groupSenderName;
        groupNameShownW = groupSenderWidth;
        final float inPad = nameInside ? H_PADDING_DP * density : 0f;
        final float nameLeft = bubbleRect.left + inPad;
        final float right = nameInside ? bubbleRect.right - inPad : viewW - 4f * density;
        groupNameX = nameLeft;
        if (viewW <= 0) return;
        final float avail = right - nameLeft;
        if (hasGroupSender && groupSenderWidth > avail) {
            final GroupSenderTextMetrics.Ellipsized e =
                    GroupSenderTextMetrics.ellipsize(groupSenderPaint, groupSenderName, (int) Math.max(0f, avail));
            groupNameShown = e.text;
            groupNameShownW = e.width;
        }
    }

    /**
     * Draws the WhatsApp-style 20dp circular group-sender avatar, outside/
     * left of the bubble in the avatarColW gutter onMeasure reserved (same
     * "avatar outside the card" technique SeenBubbleRenderer uses for the
     * reel/status-seen avatar, just against groupSenderAvatarRect instead of
     * seenAvatarRect). A resolved (already circle-cropped) bitmap is blitted
     * with one drawBitmap (v821); before it resolves (or if this sender has no photo url)
     * a flat-gray placeholder circle draws instead — never leaves an empty
     * gap where WhatsApp would already show something. The placeholder is
     * a cached pre-rendered Bitmap blit (no per-frame drawOval/AA paint).
     */
    private void drawGroupSenderAvatar(Canvas canvas) {
        Bitmap bmp = groupSenderAvatarBitmap;
        if (bmp == null || bmp.isRecycled()) {
            // v1329: steady state = one null/recycled/density compare (no per-frame size math).
            Bitmap ph = groupSenderAvatarPlaceholderBmp;
            if (ph == null || ph.isRecycled() || groupSenderAvatarPlaceholderDensity != density) {
                ph = getGroupAvatarPlaceholderBitmap(groupAvatarPlaceholderPx(density));
                groupSenderAvatarPlaceholderBmp = ph;
                groupSenderAvatarPlaceholderDensity = density;
            }
            // Rounded origin keeps the pre-rendered AA edge pixel-crisp
            // (a fractional drawBitmap() offset would resample/blur it).
            canvas.drawBitmap(ph, Math.round(groupSenderAvatarRect.left),
                    Math.round(groupSenderAvatarRect.top), null);
            return;
        }
        // v821: the bitmap is ALREADY circle-cropped (ChatAvatarBinder.bitmapRequest().circleCrop(),
        // square 1:1), so a plain drawBitmap into the rect is exact. The old path wrapped it in a
        // BitmapShader (+ matrix + rebuild bookkeeping) and then clipped the circle a SECOND time
        // with drawOval — extra work per frame and a slightly eroded anti-aliased edge.
        if (bmp.getWidth() == Math.round(groupSenderAvatarRect.width())
                && bmp.getHeight() == Math.round(groupSenderAvatarRect.height())) {
            // same size as the rect: 1:1 blit at a whole-pixel origin (no scale, no filter)
            canvas.drawBitmap(bmp, Math.round(groupSenderAvatarRect.left), Math.round(groupSenderAvatarRect.top), null);
        } else {
            canvas.drawBitmap(bmp, null, groupSenderAvatarRect, groupSenderAvatarPaint);
        }
    }

    private void drawForwardedLabel(Canvas canvas) {
        // Own row directly below row 1 (pinned/group-sender), left-aligned
        // to the bubble's own left edge — mirrors tv_forwarded's
        // constraintTop_toBottomOf tv_sender_name + constraintStart_toEndOf
        // the (unused) avatar in item_message_received.xml.
        canvas.drawText(forwardedText, bubbleRect.left, forwardedBaselineY, forwardedPaint);
    }

    /**
     * Draws the quick-forward icon button in the gutter just outside the
     * bubble — LEFT of a sent bubble, RIGHT of a received one, vertically
     * centered against bubbleRect — mirroring legacy btn_quick_forward's
     * layout_constraintEnd_toStartOf/layout_constraintStart_toEndOf
     * @id/ll_bubble + top/bottom-constrained-to-ll_bubble centering.
     * Recomputed from the current bubbleRect on every draw (rather than
     * only in onMeasure) so it always tracks the latest completed layout
     * pass regardless of whether THIS particular bind triggered a fresh
     * relayout (see requestLayoutIfSizeChanged()'s doc — a same-size
     * rebind skips onMeasure entirely, and this button's visibility can
     * change independently of bubble size).
     */
    private void drawForwardButton(Canvas canvas) {
        if (channelStyle) { drawChannelPill(canvas); return; }   // v1470
        final float btnSize = FORWARD_BTN_SIZE_DP * density;
        // v1375: rects only depend on bubbleRect / side / density -> recompute only when one of them changed
        // (was: 2 RectF.set + float math on EVERY overlay draw, i.e. every scroll frame the bubble was drawn).
        if (fwdGeoL != bubbleRect.left || fwdGeoT != bubbleRect.top || fwdGeoR != bubbleRect.right
                || fwdGeoB != bubbleRect.bottom || fwdGeoSent != sent || fwdGeoDensity != density) {
            fwdGeoL = bubbleRect.left; fwdGeoT = bubbleRect.top; fwdGeoR = bubbleRect.right;
            fwdGeoB = bubbleRect.bottom; fwdGeoSent = sent; fwdGeoDensity = density;
            final float btnMargin = FORWARD_BTN_MARGIN_DP * density;
            final float cy = bubbleRect.top + bubbleRect.height() / 2f;
            if (sent) {
                float right = bubbleRect.left - btnMargin;
                forwardBtnRect.set(right - btnSize, cy - btnSize / 2f, right, cy + btnSize / 2f);
            } else {
                float left = bubbleRect.right + btnMargin;
                forwardBtnRect.set(left, cy - btnSize / 2f, left + btnSize, cy + btnSize / 2f);
            }
            // Touch target: +slop on top/bottom and on the outer side only
            // (never toward the bubble, so bubble taps are not stolen).
            final float slop = FORWARD_BTN_HIT_SLOP_DP * density;
            forwardHitRect.set(forwardBtnRect.left - (sent ? slop : 0f),
                    forwardBtnRect.top - slop,
                    forwardBtnRect.right + (sent ? 0f : slop),
                    forwardBtnRect.bottom + slop);
        }

        // PERF: circle bg + double-chevron glyph are a fixed shape/color
        // (forwardBtnBgPaint/forwardBtnIconPaint never change) — only
        // forwardBtnRect's POSITION varies per bind (sent vs received
        // side). Blit the pre-rendered bitmap instead of re-issuing
        // drawCircle()+drawPath() every frame — see FORWARD_BTN_BITMAP_CACHE.
        final boolean fwdDark = fwdDarkCached;
        if (fwdAnimStart >= 0) {
            long el = android.os.SystemClock.uptimeMillis() - fwdAnimStart;
            if (el >= ForwardNeonButton.DURATION_MS) {
                fwdAnimStart = -1L;
            } else {
                ForwardNeonButton.shared().draw(canvas, forwardBtnRect.left, forwardBtnRect.top, btnSize, el, fwdDark);
                // Only the button (+ glow/sparkle/trail overflow) needs redrawing,
                // not the whole media bubble.
                final float m = btnSize * 0.4f;
                overlayDirty = true;
        postInvalidateOnAnimation((int) (forwardBtnRect.left - m), (int) (forwardBtnRect.top - m),
                        (int) Math.ceil(forwardBtnRect.right + m), (int) Math.ceil(forwardBtnRect.bottom + m));
                return;
            }
        }
        // v1196: idle bitmap cached per bubble (no synchronized static lookup per draw)
        if (fwdIdleBmp == null || fwdIdleSize != btnSize || fwdIdleDark != fwdDark) {
            fwdIdleBmp = ForwardNeonButton.staticBitmap(btnSize, fwdDark);
            fwdIdleSize = btnSize; fwdIdleDark = fwdDark;
        }
        if (fwdPressed) {
            canvas.save();
            canvas.scale(0.88f, 0.88f, forwardBtnRect.centerX(), forwardBtnRect.centerY());
            canvas.drawBitmap(fwdIdleBmp, forwardBtnRect.left, forwardBtnRect.top, null);
            canvas.restore();
        } else {
            canvas.drawBitmap(fwdIdleBmp, forwardBtnRect.left, forwardBtnRect.top, null);
        }
    }

    // ── PERF: pre-rendered group-avatar placeholder (same pattern as
    // FORWARD_BTN_BITMAP_CACHE below / TICK_BITMAP_CACHE) — a flat-gray
    // circle (GROUP_AVATAR_PLACEHOLDER_COLOR) that never changes shape or
    // color, only where it's blitted. Keyed by pixel size (one entry in
    // practice; a 2nd only if display density changes mid-process, e.g.
    // multi-display/font-scale). ~14KB at xxhdpi, built once, never
    // recycled and never cleared by clearRecycledBitmaps(). ────────────
    private static final android.util.SparseArray<Bitmap> GROUP_AVATAR_PLACEHOLDER_BITMAP_CACHE =
            new android.util.SparseArray<>(2);

    /** Pixel size of the avatar circle — the ONE formula draw-time, the
     *  per-view preset and the static pre-warm all share, so their cache
     *  keys always match (deriving it from the float rect width at draw time
     *  could round differently from GROUP_AVATAR_SIZE_DP * density at .5px). */
    private static int groupAvatarPlaceholderPx(float density) {
        return Math.max(1, Math.round(GROUP_AVATAR_SIZE_DP * density));
    }

    /**
     * Warm-up hook (see MessagePagingAdapter#warmUpRecycledViewPool): builds
     * the shared placeholder bitmap NOW, on the pre-warm frame, so the first
     * unresolved-avatar draw() of the first scroll doesn't pay the
     * createBitmap + drawCircle. Cheap and idempotent (cache hit after the
     * first call in the process).
     */
    public static void prewarmGroupAvatarPlaceholder(Context ctx) {
        getGroupAvatarPlaceholderBitmap(
                groupAvatarPlaceholderPx(ctx.getResources().getDisplayMetrics().density));
    }

    /**
     * Pre-sets this view's memoized placeholder reference (see
     * groupSenderAvatarPlaceholderBmp) so a view coming straight out of the
     * RecycledViewPool draws its first placeholder with zero lookup work —
     * no synchronized cache access, no build. Only worth calling on views
     * that will be bound as received GROUP bubbles.
     */
    public void presetGroupSenderAvatarPlaceholder() {
        groupSenderAvatarPlaceholderBmp =
                getGroupAvatarPlaceholderBitmap(groupAvatarPlaceholderPx(density));
    }

    private static synchronized Bitmap getGroupAvatarPlaceholderBitmap(int px) {
        Bitmap cached = GROUP_AVATAR_PLACEHOLDER_BITMAP_CACHE.get(px);
        if (cached != null && !cached.isRecycled()) return cached;

        Bitmap bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        bmp.setDensity(Bitmap.DENSITY_NONE); // blit 1:1, no canvas-density scaling
        // Local Paint (not an instance field) so this builder stays
        // static/thread-safe like getForwardButtonBitmap()/getTickBitmap().
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(GROUP_AVATAR_PLACEHOLDER_COLOR);
        float r = px / 2f;
        new Canvas(bmp).drawCircle(r, r, r, p);

        GROUP_AVATAR_PLACEHOLDER_BITMAP_CACHE.put(px, bmp);
        return bmp;
    }

    // v1375: the old FORWARD_BTN_BITMAP_CACHE / getForwardButtonBitmap() were dead code (the idle look comes from
    // ForwardNeonButton.staticBitmap) and were removed.

    private static final java.util.concurrent.atomic.AtomicBoolean FWD_PREWARMED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * v1375: builds the idle forward-button bitmaps (dark + light) on a background thread, once per process, so the
     * first forwardable bubble's draw is a cache hit instead of rendering the neon disc/glow on the main thread.
     * Same size formula as drawForwardButton(); staticBitmap() is synchronized, so a racing draw just waits/hits.
     */
    public static void prewarmForwardButton(Context ctx) {
        if (!FWD_PREWARMED.compareAndSet(false, true)) return;
        final float size = FORWARD_BTN_SIZE_DP * ctx.getResources().getDisplayMetrics().density;
        final Thread t = new Thread(() -> {
            try {
                ForwardNeonButton.shared();   // v1376: animation painter built off-main too
                ForwardNeonButton.staticBitmap(size, true);
                ForwardNeonButton.staticBitmap(size, false);
            } catch (Throwable ignored) { }
        }, "fwd-btn-prewarm");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    // Width to reserve in the footer row for the "⏳ mm:ss" expiry countdown
    // text (measured + a small gap), drawn just to the left of the
    // timestamp. Returns 0 when there's no expiry to show so callers can
    // add it unconditionally without an extra hasExpiry check.
    // v1304: stable expiry reserve for the file name line - every digit measured as '8', so the ticking countdown never
    // changes the cached node's name-ellipsis width. v1305: the cache check compares in place -> no allocation on a hit.
    private String stableExpMasked; private float stableExpSize = -1f, stableExpW;
    float expiryStableReserveWidth() {
        if (!hasExpiry || expiryText == null || expiryText.isEmpty()) return 0f;
        final String t = expiryText;
        final float sz = expiryPaint.getTextSize();
        if (sz != stableExpSize || !matchesExpiryMask(t, stableExpMasked)) {
            final char[] c = t.toCharArray();
            for (int i = 0; i < c.length; i++) if (c[i] >= '0' && c[i] <= '9') c[i] = '8';
            stableExpMasked = new String(c); stableExpSize = sz;
            stableExpW = expiryPaint.measureText(stableExpMasked);
        }
        return stableExpW + EXPIRY_GAP_DP * density;
    }

    /** True if text, with every digit read as '8', equals masked. */
    private static boolean matchesExpiryMask(String text, @Nullable String masked) {
        if (masked == null || masked.length() != text.length()) return false;
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') c = '8';
            if (c != masked.charAt(i)) return false;
        }
        return true;
    }

    /** v1310: 0 at normal font size; only large font scales need extra room for the time/tick. */
    int fileFooterExtraPx() {
        return Math.max(0, Math.round(spToPx(12f) - 12f * density));
    }

    float expiryReserveWidth() {
        if (!hasExpiry || expiryText == null || expiryText.isEmpty()) return 0f;
        return expiryWidthCache.get(expiryPaint, expiryText) + EXPIRY_GAP_DP * density;   // PERF: measured once per countdown string, not per call/frame
    }

    /**
     * Builds a compact key from exactly the inputs onMeasure() reads to
     * size the bubble (bubbleContentWidth/bubbleHeight) plus the couple of
     * measure-time position rects (mediaPillRect for a captionless
     * media/media-group/reel corner pill) that don't get a chance to
     * recompute unless onMeasure() actually runs. Two binds/updates that
     * produce the same key are guaranteed to lay out identically, so
     * requestLayoutIfSizeChanged() can safely skip requestLayout() between
     * them.
     *
     * Deliberately mirrors the isMedia/isReelShare/.../else if-chain in
     * onMeasure() — each branch includes only the fields that branch
     * actually reads. Per-tick/per-vote fields that never affect layout
     * (audioProgress, pollCounts/pollMyVote/pollIsLeader, mediaDownload*,
     * etc.) are intentionally left out so e.g. a poll vote or an audio
     * playback tick doesn't churn this key.
     *
     * The footer/expiry reserve is folded in as a *rounded pixel width*
     * rather than the raw text — "0:59" -> "0:58" re-measures to the same
     * width almost always (tabular digits), so this stays stable tick to
     * tick and only actually changes (forcing a relayout) on the rarer
     * digit-count flip, e.g. "9:59" -> "10:00".
     */
    /** v829: text part of the size signature as length+hash (String.hashCode is cached per instance),
     *  so the signature no longer copies the whole message body on every bind. */
    private static void appendTextKey(SigHash sb, String t) {
        if (t == null) { sb.append('-'); return; }
        sb.append(t.length()).append(':').append(t.hashCode());
    }

    /** v892: FNV-1a style 64-bit accumulator with StringBuilder-compatible append() overloads (zero allocation). */
    private static final class SigHash {
        long h = 0xcbf29ce484222325L;
        private void mix(long v) { h = (h ^ v) * 0x100000001b3L; h ^= (h >>> 29); }
        SigHash append(char c) { mix(c); return this; }
        SigHash append(int v) { mix(v); mix(0x9E37L); return this; }
        SigHash append(boolean b) { mix(b ? 1 : 2); return this; }
        SigHash append(String t) {
            if (t == null) { mix(-7); return this; }
            mix(t.hashCode()); mix(t.length()); return this;
        }
        SigHash append(Object o) { mix(o == null ? -7 : o.hashCode()); return this; }
    }

    private long computeSizeSignature() {
        float footerReserve = footerTimeTextWidth()
                + (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0)
                + FOOTER_GAP_DP * density
                + expiryReserveWidth();

        SigHash sb = new SigHash();
        sb.append(sent ? '1' : '0').append(isPinned ? 'P' : '_');
        if (hasGroupSender) { // v1335: name row only matters to size when it is wider than the content (then its width is the size)
            sb.append('G');
            if (!isMedia && !isMediaGroup) { final int need = nameNeedW(); if (need > nameBaseBubbleW) sb.append(need); }
        }
        if (hasGroupSenderAvatar) sb.append("|GA"); // avatar-column width affects bubbleLeft/maxTextWidth — see onMeasure
        if (hasForwarded) sb.append("|F").append(forwardedText);
        if (hasReply) {
            sb.append("|R").append(replySenderName).append('\u0001').append(replyText)
                    .append('\u0001').append(hasThumbSlot() ? '1' : '0');
        }
        sb.append("|fr").append(Math.round(footerReserve));
        // Reaction badge floats past the bubble's bottom edge and grows
        // the view's total measured height to fit it (see the
        // "totalHeight"/setMeasuredDimension tail of onMeasure()) — but
        // only whether a badge exists affects that height; its right/bottom
        // edges are pinned to the bubble corner and never move, so the
        // badge's *text* changing (count/emoji ticking up or down) never
        // changes measured width (fixed to parentWidth) or height. Key on
        // presence only — ULTRA PERF: see setReactions()'s content-only
        // fast path, which relies on this NOT re-triggering a relayout.
        sb.append(hasReactions ? "|X1" : "|X0");
        // Seen-by strip: presence only (adds a fixed-height row under the
        // bubble). Its circle count/photos never change the measured size.
        sb.append(hasSeenBy ? "|SB1" : "|SB0");
        if (channelStyle) sb.append(showForwardBtn ? "|CF1" : "|CF0");   // v1470: channel forward-pill row under the bubble

        if (isMedia) {
            // mediaAspectRatio must be part of the key: it starts at 0f
            // (unknown, square placeholder) and setMediaBitmap() updates it
            // in place once the real Bitmap decodes, without any other
            // field in this signature changing — omitting it here would
            // make requestLayoutIfSizeChanged() wrongly think nothing
            // changed and skip the relayout that grows/shrinks the bubble
            // from the placeholder square to its real WhatsApp-style size.
            sb.append("|M").append(com.callx.app.utils.BubbleColorStore.sMediaInsetDp); appendTextKey(sb, mediaHasCaption ? messageText : "");
            sb
                    .append('\u0001').append(Math.round(mediaAspectRatio * 1000))
                    .append(isVideoNote ? "|VN1" : "|VN0")
                    .append(isStickerBubble ? "|ST1" : "|ST0");
            // BUG FIX: same "Read more" expand-state omission the plain-text
            // branch already guards against below — without this, tapping
            // Read more on a long image/video caption flips isTextExpanded
            // but the signature string doesn't change (caption text itself
            // didn't change), so requestLayoutIfSizeChanged() thinks nothing
            // happened and skips requestLayout() entirely. onMeasure() never
            // reruns, so the bubble never grows and textLayout never gets
            // rebuilt past the truncated collapsed version — the caption
            // visually stays cut off even though the "Read less ▲" label
            // now shows (that part redraws fine since it just reads the
            // isTextExpanded flag directly at draw time).
            if (mediaHasCaption) sb.append('|').append(isTextExpanded ? 'X' : 'x').append(expandChunks);
        } else if (isReelShare) {
            sb.append("|RE").append(reelHasCaption ? reelCaptionText : "");
        } else if (isContact) {
            sb.append(isInviteCard ? "|CI" : "|C");
        } else if (isLocation) {
            sb.append("|L").append(locationAddress);
        } else if (isViewOnce) {
            sb.append("|V").append(viewOnceVariant).append('\u0001')
                    .append(viewOnceShowOpenedAt ? '1' : '0').append('\u0001').append(viewOnceOpenedAtText);
        } else if (isSeenBubble) {
            sb.append("|S").append(seenHasThumb ? '1' : '0').append(seenHasName ? '1' : '0');
        } else if (isCallEntry) {
            sb.append("|CE").append(callEntryIcon).append('\u0001')
                    .append(callEntryLabel).append('\u0001').append(callEntryTime);
        } else if (isPoll) {
            sb.append("|PL").append(pollQuestion);
            if (pollOptions != null) {
                for (String opt : pollOptions) sb.append('\u0001').append(opt);
            }
        } else if (isMediaGroup) {
            sb.append("|MG").append(com.callx.app.utils.BubbleColorStore.sMediaInsetDp).append('.').append(groupVisibleCount).append('\u0001')
                    .append('\u0001'); appendTextKey(sb, groupHasCaption ? messageText : "");
            // Same fix as the isMedia branch above, for group captions.
            if (groupHasCaption) sb.append('|').append(isTextExpanded ? 'X' : 'x').append(expandChunks);
        } else if (isFileBubble) {
            sb.append("|FB");
        } else if (isAudio) {
            if (audioMusic) sb.append("|AM").append(audioTitle != null ? audioTitle : "");   // title in key: same size, new name must still relayout (ellipsize)
            else sb.append("|A");
        } else {
            // isDeletedStyle switches textPaint to an italic typeface (see
            // setDeletedStyle()), which re-measures the same messageText
            // to a slightly different width, so it has to be part of the
            // key even though the string itself didn't change.
            sb.append("|T").append(isDeletedStyle ? '1' : '0'); appendTextKey(sb, messageText);
            // Include expand state so toggling "Read more" triggers a re-measure.
            sb.append('|').append(isTextExpanded ? 'X' : 'x').append(expandChunks);
            if (hasLinkPreview) {
                sb.append("|LP").append(linkTitle).append('\u0001')
                        .append(linkPreviewUrl).append('\u0001')
                        .append(linkDomain).append('\u0001').append(linkHasThumb ? '1' : '0')
                        .append(linkLoading ? '1' : '0').append(linkDescription);
            }
        }
        return sb.h;
    }

    /**
     * Replaces a bare requestLayout() call in every bind()/set() method:
     * only actually requests a new measure/layout pass when the bubble's
     * size-relevant content has changed since the last one (see
     * computeSizeSignature()). Callers still invalidate() unconditionally
     * right after this so the new content — even content that doesn't
     * change the bubble's size, like a poll vote or a same-width expiry
     * tick — still gets drawn.
     *
     * Returns whether a relayout was actually requested. Callers MUST use
     * this to decide whether it's safe to null out a cached StaticLayout
     * field (textLayout, replySenderLayout, pollQuestionLayout, etc.) —
     * those are only rebuilt inside onMeasure(), so nulling one while this
     * returns false would leave onDraw() dereferencing a stale null on a
     * bubble whose measure pass never comes (this was gap #5's regression:
     * messages intermittently rendering blank on a same-size rebind).
     */
    private boolean cardColorsReady;
    private int cardColorsBg, cardColorsText;

    /** Immutable, so a reader on any thread sees a matching (bg, text, accent) triple. */
    private static final class CardAccent {
        final int bg, text, accent;
        CardAccent(int bg, int text, int accent) { this.bg = bg; this.text = text; this.accent = accent; }
    }
    /** One slot per direction: every new/recycled row reuses the contrast result. */
    private static final CardAccent[] CARD_ACCENTS = new CardAccent[2];

    private static int cardAccent(boolean isSent, int bg, int text) {
        final int slot = isSent ? 1 : 0;
        final CardAccent c = CARD_ACCENTS[slot];
        if (c != null && c.bg == bg && c.text == text) return c.accent;
        // Lazy: the on-light blue is only checked when the on-dark blue fails.
        final int accent = com.callx.app.utils.BubbleColorStore.contrast(INVITE_ACCENT_ON_DARK, bg) >= 4.5f
                ? INVITE_ACCENT_ON_DARK
                : com.callx.app.utils.BubbleColorStore.ensureContrast(bg, INVITE_ACCENT_ON_LIGHT, 4.5f, text);
        CARD_ACCENTS[slot] = new CardAccent(bg, text, accent);
        return accent;
    }

    /** Invite: colours derived from the bubble fill. Contact: the fixed dark set (paints are shared). */
    private void applyContactCardColors() {
        // v1674: contact + invite cards both follow the bubble colour / theme (contact was a fixed dark card).
        final Context ctx = getContext();
        com.callx.app.utils.BubbleColorStore.ensureLoaded(ctx);
        final int bg;
        if (channelStyle) {
            ensureChannelColors(ctx);
            bg = sChannelBubbleColor;
        } else {
            bg = com.callx.app.utils.BubbleColorStore.bubbleColor(sent,
                    androidx.core.content.ContextCompat.getColor(ctx, sent
                            ? com.callx.app.core.R.color.bubble_sent
                            : com.callx.app.core.R.color.bubble_received));
        }
        final int text = themeTextColor(ctx, sent);
        // v1675: all card colours derive from (bg, text). Same pair as last time -> paints already hold them.
        // These paints are only written here (and once at init, before the first call).
        if (cardColorsReady && bg == cardColorsBg && text == cardColorsText) return;
        cardColorsReady = true;
        cardColorsBg = bg;
        cardColorsText = text;
        final int rgb = text & 0x00FFFFFF;
        contactCardBgPaint.setColor(bg);
        contactNamePaint.setColor(text);
        contactPhonePaint.setColor(rgb | 0xBF000000);
        contactButtonTextPaint.setColor(cardAccent(sent, bg, text));
        contactDividerPaint.setColor(rgb | 0x26000000);
        inviteStrokePaint.setColor(rgb | 0x26000000);
        contactAvatarPlaceholderPaint.setColor(rgb | 0x1F000000);
        inviteGlyphPaint.setColor(text);
        inviteFooterColor = rgb | 0x99000000;
    }

    float contactCardWidthDp() {
        if (isInviteCard) return INVITE_CARD_WIDTH_DP;
        // Time text follows the system font scale; widen a little so it never hits "View Contact".
        return CONTACT_CARD_WIDTH_DP + Math.max(0f, spToPx(1f) / density - 1f) * 60f;
    }

    float contactAvatarSizeDp() {
        return isInviteCard ? INVITE_AVATAR_SIZE_DP : CONTACT_AVATAR_SIZE_DP;
    }

    float contactPadHDp() {
        return isInviteCard ? INVITE_PAD_H_DP : CONTACT_PAD_H_DP;
    }

    float contactTextGapDp() {
        return isInviteCard ? INVITE_TEXT_GAP_DP : CONTACT_TEXT_GAP_DP;
    }

    float contactTopHeightDp() {
        return isInviteCard ? INVITE_TOP_HEIGHT_DP : CONTACT_TOP_HEIGHT_DP;
    }

    float contactButtonHeightDp() {
        return isInviteCard ? INVITE_BUTTON_HEIGHT_DP : CONTACT_BUTTON_HEIGHT_DP;
    }

    private boolean requestLayoutIfSizeChanged() {
        long sig = computeSizeSignature();
        boolean changed = !hasLastSig || getMeasuredWidth() == 0 || lastSizeSig != sig;
        if (changed) {
            requestLayout();
        }
        lastSizeSig = sig;
        hasLastSig = true;
        return changed;
    }

    /** WhatsApp-style dull timestamp: message text color at ~60% alpha so the time
     *  stays readable but never competes with the text (works for light, dark and custom themes). */
    private void applyFooterColor() {
        // v1303: file rows sit next to a 70%-alpha size label -> time at the same 70% so it is not the dimmest thing on the line.
        final int c = (textPaint.getColor() & 0x00FFFFFF) | ((channelStyle ? CHANNEL_FOOTER_ALPHA : isFileBubble ? FILE_FOOTER_TIME_ALPHA : FOOTER_TIME_ALPHA) << 24);
        if (footerPaint.getColor() != c) footerPaint.setColor(c);
    }

    /**
     * v853: does NOT paint. Records where the footer row goes (and its tap rect); the actual time /
     * expiry / tick are painted by drawFooterLive() from the overlay layer, so the cached bubble node
     * (text, photo, grid) is never re-recorded for a tick flip or an expiry countdown tick.
     */
    /** v1454: LTR last line with room for time + tick, and no "Read more" strip in between. */
    private boolean canInlineCaptionFooter(Layout l, int lastLineW, float reserve, int maxW) {
        return !hasLongText && lastLineW + reserve <= maxW
                && l.getParagraphDirection(l.getLineCount() - 1) == Layout.DIR_LEFT_TO_RIGHT;
    }

    /** Time/tick baseline: the same gap from the bubble bottom in every bubble. */
    private float footerRight(int hPad) {
        return linkModern() && !linkCardRect.isEmpty()
                ? linkCardRect.right - 8f * density : bubbleRect.right - hPad;
    }

    float footerBaseline() {
        if (linkModern() && !linkCardRect.isEmpty()) return linkCardRect.bottom - 9f * density;
        return bubbleRect.bottom - footerBottomGapPx;
    }

    void drawFooter(Canvas canvas, float footerBaselineY, float footerRightX) {
        if (isAudio && !Float.isNaN(audioFooterBaseY)) footerBaselineY = audioFooterBaseY;   // v1260/v1261: footer rides the title / bottom line (audio bubbles only)
        footerLiveValid = true;
        footerLiveBaseY = footerBaselineY;
        footerLiveRightX = footerRightX;
        // Tap rect of the "edited" tag — same value the old drawFooter() computed.
        float timeX = footerRightX - footerTimeTextWidth()
                - (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0);
        footerTextRect.set(timeX, footerBaselineY + footerFmScratch.ascent,
                timeX + footerTimeTextWidth(), footerBaselineY + footerFmScratch.descent);
    }

    // PERF (v1302): footerPaint ascent/descent cached per text size (sticker pill path, was getFontMetrics per frame).
    private float footerMetricsSize = Float.NaN, footerAscCache, footerDescCache;
    private void footerMetricsEnsure() {
        final float sz = footerPaint.getTextSize();
        if (sz != footerMetricsSize) {
            footerMetricsSize = sz;
            footerPaint.getFontMetrics(cornerExpiryFmScratch);
            footerAscCache = cornerExpiryFmScratch.ascent;
            footerDescCache = cornerExpiryFmScratch.descent;
        }
    }

    /** v853: paints the footer row at the anchor recorded by drawFooter() (overlay layer, never cached). */
    void drawFooterLive(Canvas canvas) {
        final float footerBaselineY = footerLiveBaseY, footerRightX = footerLiveRightX;
        float timeX = footerRightX - footerTimeTextWidth()
                - (sent ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0);
        final boolean bareSticker = isMedia && isStickerBubble;
        if (bareSticker) {
            // no bubble behind a sticker -> translucent glass pill keeps time + ticks readable on any wallpaper
            footerMetricsEnsure();
            final float padH = 6f * density, padV = 2f * density;
            stickerFooterRect.set(timeX - padH, footerBaselineY + footerAscCache - padV,
                    footerRightX + padH, footerBaselineY + footerDescCache + padV);
            final float rr = stickerFooterRect.height() / 2f;
            canvas.drawRoundRect(stickerFooterRect, rr, rr, mediaPillBgPaint);
        }
        canvas.drawText(footerTimeText, timeX, footerBaselineY, bareSticker ? mediaPillTextPaint : footerPaint);
        if (hasExpiry) {
            if (isFileBubble && !Float.isNaN(footerExpiryBaseY)) {   // v1303: name-line expiry (file bubble)
                if (expiryText != fileExpLiveStr) {   // PERF: identity check - measured only when the countdown string changes
                    fileExpLiveStr = expiryText;
                    fileExpLiveW = expiryWidthCache.get(expiryPaint, expiryText);
                }
                canvas.drawText(expiryText, footerExpiryRightX - fileExpLiveW, footerExpiryBaseY, expiryPaint);
            } else {
                canvas.drawText(expiryText, timeX - expiryReserveWidth(), footerBaselineY, expiryPaint);
            }
        }
        if (sent && !isDeletedStyle) {
            // v811: text-aligned — tick centre sits on the time digits' centre (same footer row).
            drawTick(canvas, footerRightX - TICK_SIZE_DP * density, footerBaselineY, false, true);
        }
    }

    /**
     * v1301: time + tick for the bubbleless contact/location cards (they had none). Live overlay, never baked
     * into the cached card node. {@code rightX}/{@code bottomY} = the anchor corner; white text on the card's
     * dark surface, with the same translucent glass pill as the reel/sticker footer when drawn over a map.
     */
    void drawCardFooterLive(Canvas canvas, float rightX, float bottomY, boolean pill) {
        if (footerTimeText == null || footerTimeText.isEmpty()) return;
        final float tickReserve = (sent && !isDeletedStyle) ? (TICK_SLOT_DP + TICK_GAP_DP) * density : 0f;
        final float timeW = pillTimeWidth();
        final float padH = 6f * density, padV = 2f * density;
        pillMetricsEnsure();
        final float desc = pillDescCache, asc = pillAscCache;
        final float baseline = bottomY - (pill ? padV : 0f) - desc;
        final float timeX = rightX - (pill ? padH : 0f) - tickReserve - timeW;
        if (pill) {
            stickerFooterRect.set(timeX - padH, baseline + asc - padV, rightX, baseline + desc + padV);
            final float rr = stickerFooterRect.height() / 2f;
            canvas.drawRoundRect(stickerFooterRect, rr, rr, mediaPillBgPaint);
        }
        // Contact/invite cards sit on the bubble colour: recolour the time and use the on-bubble tick.
        final boolean onInvite = isContact;   // v1674: both card types sit on the bubble colour
        final int pillColor = mediaPillTextPaint.getColor();
        if (onInvite) mediaPillTextPaint.setColor(inviteFooterColor);
        canvas.drawText(footerTimeText, timeX, baseline, mediaPillTextPaint);
        if (onInvite) mediaPillTextPaint.setColor(pillColor);
        if (tickReserve > 0f) {
            drawTick(canvas, rightX - (pill ? padH : 0f) - TICK_SIZE_DP * density, baseline, false, onInvite);   // bitmap blit: no paint colour involved
        }
    }

    // PERF (v1302): ascent/descent of the pill text paint cached per text size (was 2 JNI calls per frame).
    private float pillMetricsSize = Float.NaN, pillAscCache, pillDescCache;
    private void pillMetricsEnsure() {
        final float sz = mediaPillTextPaint.getTextSize();
        if (sz != pillMetricsSize) {
            pillMetricsSize = sz;
            pillAscCache = mediaPillTextPaint.ascent();
            pillDescCache = mediaPillTextPaint.descent();
        }
    }

    /**
     * Small floating "⏳ mm:ss" badge for cards that have no regular
     * timestamp/tick footer row (contact/location) — pinned inside the
     * given rect's top-end corner with a small inset, dark rounded
     * background + expiryPaint text, same countdown string setExpiryText()
     * already feeds every other footer/pill. No-op when there's nothing to
     * show, so callers can call this unconditionally right after
     * canvas.restore() when hasExpiry is true.
     */
    void drawCornerExpiryPill(Canvas canvas, RectF anchorRect) {
        if (!hasExpiry || expiryText == null || expiryText.isEmpty()) return;
        float padH = 6f * density, padV = 3f * density, inset = 6f * density;
        // PERF: was expiryPaint.getFontMetrics() — allocated fresh every
        // draw for every visible expiry-countdown card. Scratch instance
        // below is filled in place instead (zero-alloc).
        expiryPaint.getFontMetrics(cornerExpiryFmScratch);
        Paint.FontMetrics efm = cornerExpiryFmScratch;
        float textW = expiryWidthCache.get(expiryPaint, expiryText);
        float pillH = (efm.descent - efm.ascent) + padV * 2;
        float pillW = textW + padH * 2;
        float right = anchorRect.right - inset;
        float top = anchorRect.top + inset;
        cornerExpiryPillRect.set(right - pillW, top, right, top + pillH);
        canvas.drawRoundRect(cornerExpiryPillRect, pillH / 2f, pillH / 2f, mediaPillBgPaint);
        float baseline = cornerExpiryPillRect.centerY() - (efm.ascent + efm.descent) / 2f;
        canvas.drawText(expiryText, cornerExpiryPillRect.left + padH, baseline, expiryPaint);
    }

    private void drawCallEntry(Canvas canvas) {
        float r = SEEN_CARD_CORNER_DP * density;
        canvas.drawRoundRect(callEntryPillRect, r, r, callEntryBgPaint);

        float padH = CALL_ENTRY_PAD_H_DP * density;
        float gap  = CALL_ENTRY_ICON_LABEL_GAP_DP * density;
        float left = callEntryPillRect.left + padH;

        // PERF: 4x getFontMetrics() with no args here = 4 fresh allocations
        // every single onDraw() for every visible call-entry row (worst of
        // the 3 leftover sites — this one fires per-frame during a fling
        // whenever a call-log bubble is on screen). Scratch instances below
        // are filled in place instead (zero-alloc), same pattern as
        // drawFooter()'s footerFmScratch.
        callEntryIconPaint.getFontMetrics(callEntryIconFmScratch);
        callEntryLabelPaint.getFontMetrics(callEntryLabelFmScratch);
        callEntryDotPaint.getFontMetrics(callEntryDotFmScratch);
        callEntryTimePaint.getFontMetrics(callEntryTimeFmScratch);
        Paint.FontMetrics cifm = callEntryIconFmScratch;
        Paint.FontMetrics clfm = callEntryLabelFmScratch;
        Paint.FontMetrics cdfm = callEntryDotFmScratch;
        Paint.FontMetrics ctfm = callEntryTimeFmScratch;
        float rowCenterY = callEntryPillRect.centerY();

        float x = left;
        canvas.drawText(callEntryIcon, x, rowCenterY - (cifm.ascent + cifm.descent) / 2f, callEntryIconPaint);
        x += callIconWidthCache.get(callEntryIconPaint, callEntryIcon) + gap;
        canvas.drawText(callEntryLabel, x, rowCenterY - (clfm.ascent + clfm.descent) / 2f, callEntryLabelPaint);
        x += callLabelWidthCache.get(callEntryLabelPaint, callEntryLabel);
        canvas.drawText(CALL_ENTRY_DOT_TEXT, x, rowCenterY - (cdfm.ascent + cdfm.descent) / 2f, callEntryDotPaint);
        x += callDotWidthCache.get(callEntryDotPaint, CALL_ENTRY_DOT_TEXT);
        canvas.drawText(callEntryTime, x, rowCenterY - (ctfm.ascent + ctfm.descent) / 2f, callEntryTimePaint);
    }

    /** v853: reply-box press/release redraws only the box rect; cached bubble node stays valid. */
    private void invalidateReplyBox() {
        if (replyBoxRect.isEmpty()) { invalidateOverlay(); return; }
        invalidate((int) replyBoxRect.left - 2, (int) replyBoxRect.top - 2,
                (int) Math.ceil(replyBoxRect.right) + 2, (int) Math.ceil(replyBoxRect.bottom) + 2);
    }

    private void drawReplyPressedOverlay(Canvas canvas) {
        if (replyPressedPaint == null) {
            replyPressedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            replyPressedPaint.setColor(0x24000000);
        }
        float r = replyCornerPx(density) + (REPLY_MARGIN_DP * density - replyMarginPx());   // v1315: concentric with the bubble
        canvas.drawRoundRect(replyBoxRect, r, r, replyPressedPaint);
    }

    private void drawReplyPreview(Canvas canvas) {
        float r = replyCornerPx(density) + (REPLY_MARGIN_DP * density - replyMarginPx());   // v1315: concentric with the bubble
        canvas.drawRoundRect(replyBoxRect, r, r, replyBgPaint);
        // v853: pressed tint is drawn in the overlay layer (drawReplyPressedOverlay)

        int replyBar = Math.round(REPLY_BAR_WIDTH_DP * density);
        // Accent bar follows the rounded corner of the card (clip to the bar strip, draw the card shape).
        canvas.save();
        canvas.clipRect(replyBoxRect.left, replyBoxRect.top,
                replyBoxRect.left + replyBar, replyBoxRect.bottom);
        canvas.drawRoundRect(replyBoxRect, r, r, replyBarPaint);
        canvas.restore();

        int replyPadH = Math.round(REPLY_PADDING_H_DP * density);
        int replyPadV = Math.round(REPLY_PADDING_V_DP * density);
        float textColLeft = replyBoxRect.left + replyBar + replyPadH;
        float textColTop = replyBoxRect.top
                + (replyBoxRect.height() - (replySenderLayout.getHeight() + replyTextLayout.getHeight())) / 2f;

        // PERF ADV: replySenderLayout/replyTextLayout may be a shared,
        // cache-provided StaticLayout (see precomputeReplyLayoutIfPossible),
        // so the direction-correct color is applied to its paint fresh,
        // right here, immediately before drawing -- never at measure/bind
        // time. This is a plain color mutation (no relayout), so it's cheap
        // every frame and safe even when the same cached instance is drawn
        // by other rows with a different color elsewhere in this pass.
        canvas.save();
        canvas.translate(textColLeft, Math.max(textColTop, replyBoxRect.top + replyPadV));
        if (replySenderLayout != null) {
            replySenderLayout.getPaint().setColor(replySenderPaint.getColor());
            replySenderLayout.draw(canvas);
            canvas.translate(0, replySenderLayout.getHeight());
        }
        if (replyTextLayout != null) {
            replyTextLayout.getPaint().setColor(replyTextPaint.getColor());
            replyTextLayout.draw(canvas);
        }
        canvas.restore();

        if (hasThumbSlot()) {
            int thumbSize = Math.round(REPLY_THUMB_SIZE_DP * density);
            int thumbMargin = Math.round(REPLY_THUMB_MARGIN_DP * density);
            float thumbLeft = replyBoxRect.right - thumbMargin - thumbSize;
            float thumbTop = replyBoxRect.top + (replyBoxRect.height() - thumbSize) / 2f;
            float tr = replyCornerPx(density);
            // Geometry-derived objects (dst rect, clip path, play-chip path) are rebuilt ONLY when the
            // slot actually moved/resized — not on every draw pass.
            if (thumbLeft != geomL || thumbTop != geomT || thumbSize != geomS || tr != geomR) {
                geomL = thumbLeft; geomT = thumbTop; geomS = thumbSize; geomR = tr;
                replyThumbDstRect.set(thumbLeft, thumbTop, thumbLeft + thumbSize, thumbTop + thumbSize);
                replyShaderMatrixValid = false;   // v1410: dst rect moved -> shader matrix must be rebuilt
                replyPlayPathValid = false;
            }
            if (replyThumb != null) {
                // PERF: BitmapShader + drawRoundRect instead of clipPath (no clip-stack/stencil work).
                if (replyThumbShaderPaint == null) {   // v1410: lazy, only thumb replies
                    replyThumbShaderPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                    replyThumbShaderMatrix = new android.graphics.Matrix();
                }
                if (replyThumbShader == null || replyThumbShaderBmp != replyThumb) {
                    replyThumbShader = new android.graphics.BitmapShader(replyThumb,
                            android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP);
                    replyThumbShaderBmp = replyThumb;
                    replyThumbShaderPaint.setShader(replyThumbShader);
                    replyShaderMatrixValid = false;
                }
                // v1410 PERF: crop rect + matrix + setLocalMatrix only when the bitmap or the slot changed
                // (was: every record pass). Center-crop to a square so non-square bitmaps are not stretched.
                if (!replyShaderMatrixValid) {
                    int bw = replyThumb.getWidth(), bh = replyThumb.getHeight();
                    int side = Math.min(bw, bh);
                    int sx = (bw - side) / 2, sy = (bh - side) / 2;
                    replyThumbSrcRect.set(sx, sy, sx + side, sy + side);
                    replyThumbSrcRectF.set(replyThumbSrcRect);
                    replyThumbShaderMatrix.setRectToRect(replyThumbSrcRectF, replyThumbDstRect,
                            android.graphics.Matrix.ScaleToFit.FILL);
                    replyThumbShader.setLocalMatrix(replyThumbShaderMatrix);
                    replyShaderMatrixValid = true;
                }
                final boolean fading = replyThumbAlpha < 1f;
                replyThumbShaderPaint.setAlpha(fading ? Math.round(255f * replyThumbAlpha) : 255);
                canvas.drawRoundRect(replyThumbDstRect, tr, tr, replyThumbShaderPaint);
                if (replyExpiredLabel != null) {
                    if (replyScrimPaint == null) {
                        replyScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                        replyScrimPaint.setColor(0x99000000);
                    }
                    canvas.drawRoundRect(replyThumbDstRect, tr, tr, replyScrimPaint);
                }
            } else {
                // Placeholder while the bitmap decodes — keeps the slot (and bubble size) stable.
                if (replyPlaceholderPaint == null) {
                    replyPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    replyPlaceholderPaint.setColor(0x22808080);
                }
                canvas.drawRoundRect(replyThumbDstRect, tr, tr, replyPlaceholderPaint);
            }
            if (replyVideo && replyExpiredLabel == null) drawReplyPlayChip(canvas);
            if (replyExpiredLabel != null && replyThumb != null) drawReplyExpiredLabel(canvas);

            bigReactionSlot = true;
            if (!bigReactionLive && bigReactionBadge && bigReactionEmoji != null && bigReactionEmojiPaint != null) {
                drawBigReactionBadge(canvas);
            }
        }
    }

    private void drawReplyPlayChip(Canvas canvas) {
        if (replyPlayBgPaint == null) {
            replyPlayBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            replyPlayBgPaint.setColor(0x99000000);
            replyPlayFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            replyPlayFgPaint.setColor(0xFFFFFFFF);
        }
        float cx = replyThumbDstRect.centerX(), cy = replyThumbDstRect.centerY();
        float r = 10f * density;
        canvas.drawCircle(cx, cy, r, replyPlayBgPaint);
        PlayGlyph.draw(canvas, cx, cy, r, replyPlayFgPaint);   // v1237: shared rounded play glyph
    }

    private void drawReplyExpiredLabel(Canvas canvas) {
        if (replyExpiredPaint == null) {
            replyExpiredPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            replyExpiredPaint.setColor(0xFFFFFFFF);
            replyExpiredPaint.setTextAlign(Paint.Align.CENTER);
            replyExpiredPaint.setFakeBoldText(true);
            // Text size and baseline offset are constants for this view — computed once, not per draw.
            replyExpiredPaint.setTextSize(spToPx(11f));
            // Widest label ("Expired") must fit the thumb; shrink once (init-time only) if a big font scale overflows it.
            final float maxW = REPLY_THUMB_SIZE_DP * density - 4f * density;
            final float wideW = replyExpiredPaint.measureText("Expired");
            if (wideW > maxW) replyExpiredPaint.setTextSize(replyExpiredPaint.getTextSize() * maxW / wideW);
            replyExpiredPaint.getFontMetrics(bigReactionFmScratch);
            expiredBaselineDy = -(bigReactionFmScratch.ascent + bigReactionFmScratch.descent) / 2f;
        }
        canvas.drawText(replyExpiredLabel, replyThumbDstRect.centerX(),
                replyThumbDstRect.centerY() + expiredBaselineDy, replyExpiredPaint);
    }

    /**
     * Instagram DM "reacted to their story" badge: a dark circular chip,
     * ~136% of the thumbnail's size (doubled per user request), centered on
     * the thumbnail's bottom-left corner with the reaction emoji painted
     * large inside it. See setBigReactionEmoji().
     */
    private void drawBigReactionBadge(Canvas canvas) {
        float badgeR = replyThumbDstRect.width() * 0.68f; // doubled per user request (was 0.34f)
        float cx = replyThumbDstRect.left;
        float cy = replyThumbDstRect.bottom;
        // Circle background removed per user request — only the emoji itself is drawn now.
        bigReactionEmojiPaint.setTextSize(Math.max(1f, badgeR * 1.15f));
        // PERF: was bigReactionEmojiPaint.getFontMetrics() — fresh alloc
        // every draw for every bubble carrying a big reaction badge.
        bigReactionEmojiPaint.getFontMetrics(bigReactionFmScratch);
        Paint.FontMetrics fm = bigReactionFmScratch;
        float baselineY = cy - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(bigReactionEmoji, cx, baselineY, bigReactionEmojiPaint);
    }

    final RectF gateIconArcRect = new RectF();

    /**
     * Draws the IDLE download-gate glyph at (cx, cy) sized to `size`: a
     * simple download arrow (vertical stroke + arrowhead + tray). Used for
     * the "tap to download" state, before anything is in flight. Once a
     * download starts, drawProgressRing() takes over instead (live
     * spinner/percentage) — see setMediaDownloadGate()/setGroupCellProgress().
     */
    void drawGateIcon(Canvas canvas, float cx, float cy, float size, Paint paint) {
        // PERF: same pre-rendered-bitmap pattern as TICK_BITMAP_CACHE /
        // FORWARD_BTN_BITMAP_CACHE above — the shaft+arrowhead+tray glyph
        // is a fixed shape; only its (size, strokeWidth, color) — which
        // differ per caller (mediaGatePillIconPaint / groupGatePillIconPaint
        // / groupCellGateIconPaint) but never change frame-to-frame for a
        // given caller — vary. Redrawing 4 drawLine() calls with fresh
        // stroke geometry every frame is wasted once the download is idle
        // and this glyph just sits there. Built once per (size, stroke,
        // color) combo, then blitted.
        Bitmap bmp = getGateIconBitmap(size, paint);
        float pad = paint.getStrokeWidth(); // must match getGateIconBitmap()'s own pad
        canvas.drawBitmap(bmp, cx - size / 2f - pad, cy - size / 2f - pad, null);
    }

    private static final android.util.LongSparseArray<Bitmap> GATE_ICON_BITMAP_CACHE =
            new android.util.LongSparseArray<>(4);

    private static synchronized Bitmap getGateIconBitmap(float size, Paint paint) {
        float strokeWidth = paint.getStrokeWidth();
        int color = paint.getColor();
        long sizeKey = Math.round(size * 10f);   // 0.1px precision
        long strokeKey = Math.round(strokeWidth * 10f);
        long key = (sizeKey << 40) | (strokeKey << 24) | (color & 0xFFFFFFL);
        Bitmap cached = GATE_ICON_BITMAP_CACHE.get(key);
        if (cached != null && !cached.isRecycled()) return cached;

        float pad = strokeWidth; // headroom for the round stroke caps
        int w = Math.max(1, (int) Math.ceil(size + pad * 2));
        Bitmap bmp = Bitmap.createBitmap(w, w, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(strokeWidth);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(color);

        float bcx = pad + size / 2f, bcy = pad + size / 2f, r = size / 2f;
        float shaftTop = bcy - r;
        float shaftBottom = bcy + r * 0.25f;
        c.drawLine(bcx, shaftTop, bcx, shaftBottom, p);
        c.drawLine(bcx - r * 0.5f, shaftBottom - r * 0.5f, bcx, shaftBottom, p);
        c.drawLine(bcx + r * 0.5f, shaftBottom - r * 0.5f, bcx, shaftBottom, p);
        c.drawLine(bcx - r, bcy + r, bcx + r, bcy + r, p);

        GATE_ICON_BITMAP_CACHE.put(key, bmp);
        return bmp;
    }

    /**
     * Live download-progress ring — replaces the old static partial-arc
     * "spinner" with one driven by real progress. percent >= 0 draws a
     * determinate clockwise arc from 12 o'clock (e.g. 42% ⇒ ~151° swept);
     * percent < 0 (no progress reported yet) draws a short arc that spins
     * continuously based on wall-clock time, requesting the next frame via
     * postInvalidateOnAnimation() — the standard technique for an
     * indeterminate spinner on a custom View without a Handler/ValueAnimator.
     */
    /**
     * PERF: the indeterminate spinner's postInvalidateOnAnimation() used to
     * force a *full* onDraw() re-execution of the whole bubble (grid cells,
     * borders, captions — everything, not just this arc) at up to 60fps for
     * as long as a download/upload's progress was unknown.
     *
     * DONE: MediaRenderer, MediaGroupRenderer, and FileBubbleRenderer are
     * all now split into a "static part" + "spinner part" (spinnerHandled-
     * Separately param on each draw(); each pairs with its own
     * drawIndeterminateSpinner[s]Only()). The static part is recorded once
     * into a Picture/RenderNode (drawMediaWithOptionalCache() /
     * drawMediaGroupWithOptionalCache() / drawFileBubbleWithOptionalCache()
     * on the host) and replayed essentially for free every frame; only the
     * moving arc(s) actually re-issue draw calls while the spinner runs. The
     * BitmapShader/gradient construction each renderer already cached at
     * the renderer level (per those classes' javadocs) is preserved as-is —
     * this sits on top of that, isolating the *drawing*, not just the
     * shader/bitmap prep.
     *
     * What's still true and worth keeping: a spinner doesn't need 60
     * redraws/sec to read as smooth — 30fps is visually indistinguishable
     * for a simple rotating arc. This field throttles the *arc's own*
     * postInvalidateOnAnimation() to ~30fps — now a much cheaper throttle
     * since each frame it triggers only re-runs the isolated spinner draw,
     * not the whole bubble. Per-instance (not static) since each bubble's
     * spinner phase is independent.
     */
    // v612: the per-view invalidate chain (lastIndeterminateInvalidateUptimeMs +
    // postInvalidateOnAnimation/postInvalidateDelayed from inside onDraw) is gone.
    // Every indeterminate ring now registers with the shared SpinnerClock, which
    // posts ONE Choreographer callback for all of them at the same ~30fps / ~15fps
    // cadence (see SpinnerClock). Only the interval constants below are still used.
    /** Set by drawProgressRing(); consumed by SpinnerClock to know the ring is still live. */
    private boolean indeterminateDrawnSinceTick;
    private static final long INDETERMINATE_INVALIDATE_MIN_INTERVAL_MS = 32L; // ~30fps
    // PERF (low-end tier): a RAM-constrained device (see DeviceTier) throttles
    // the indeterminate spinner further, to ~15fps — still reads as a smooth
    // spinning arc, but halves how often this bubble's isolated spinner-draw
    // (and the postInvalidateOnAnimation() that drives it) runs on a device
    // that can least afford the extra CPU/GPU work.
    private static final long INDETERMINATE_INVALIDATE_MIN_INTERVAL_MS_LOW_RAM = 64L; // ~15fps
    private static volatile Boolean sLowRamTierCached = null;

    long indeterminateIntervalMs() {
        Boolean cached = sLowRamTierCached;
        if (cached == null) {
            cached = com.callx.app.utils.DeviceTier.isLowRamDevice(getContext());
            sLowRamTierCached = cached;
        }
        return cached ? INDETERMINATE_INVALIDATE_MIN_INTERVAL_MS_LOW_RAM : INDETERMINATE_INVALIDATE_MIN_INTERVAL_MS;
    }

    void drawProgressRing(Canvas canvas, float cx, float cy, float size, Paint paint, int percent) {
        float r = size / 2f;
        gateIconArcRect.set(cx - r, cy - r, cx + r, cy + r);
        if (percent >= 0) {
            canvas.drawArc(gateIconArcRect, -90, 360f * (Math.min(percent, 100) / 100f), false, paint);
        } else {
            long now = android.os.SystemClock.uptimeMillis();
            float rotation = (now % INDETERMINATE_PERIOD_MS) / (float) INDETERMINATE_PERIOD_MS * 360f;
            canvas.drawArc(gateIconArcRect, rotation - 90, INDETERMINATE_SWEEP_DEG, false, paint);
            // v612: no per-view invalidate chain. Mark the ring live and make sure
            // the shared clock knows about this view (idempotent, O(registered)).
            indeterminateDrawnSinceTick = true;
            SpinnerClock.register(this, indeterminateIntervalMs());
        }
    }

    /**
     * Called by SpinnerClock once per tick. Returns false when no indeterminate
     * ring was drawn since the previous tick (download finished / view rebound),
     * telling the clock to drop this view. Otherwise requests the next draw.
     * The tick runs inside a Choreographer frame callback, i.e. before this
     * frame's traversal, so a plain invalidate() is drawn in the same frame.
     */
    boolean consumeSpinnerTick() {
        if (!indeterminateDrawnSinceTick) return false;
        indeterminateDrawnSinceTick = false;
        if (isMedia && mediaGated) invalidateMediaDownloadRegion();      // v853: ring is live
        else if (isFileBubble && fileIsDownloading) invalidateFileDownloadRegion();
        else if (isMediaGroup && !groupGateActive) invalidateGroupGrid();
        else invalidate();
        return true;
    }

    // ── PERF: pre-rendered tick bitmaps (WhatsApp/Telegram-style) ─────────
    // drawTick()/drawSingleTick() used to redraw the check-mark stroke(s)
    // from scratch every single frame (2 or 4 canvas.drawLine() calls) even
    // though the glyph itself never changes shape — only WHICH of exactly 3
    // fixed variants applies (single-gray / double-gray / double-gold),
    // and that only changes on a real status update (already payload-gated
    // — see MessagePagingAdapter's bit-flag PAYLOAD_* system — not on every
    // frame/scroll). Each variant is now built ONCE into a tiny Bitmap,
    // process-wide, keyed by (variant, size-in-px), and every future draw
    // just blits it via drawBitmap() — a single GPU-friendly bitmap upload
    // instead of stroke geometry + AA rasterization on every draw call.
    private static final android.util.SparseArray<Bitmap> TICK_BITMAP_CACHE =
            new android.util.SparseArray<>(6);

    private static final int TICK_VARIANT_SINGLE      = 0; // sent, not delivered
    private static final int TICK_VARIANT_DOUBLE_GRAY = 1; // delivered, not read
    private static final int TICK_VARIANT_DOUBLE_GOLD = 2; // read
    private static final int TICK_VARIANT_PENDING     = 3; // queued/uploading/failed — clock glyph

    // v928: tick glyph colours follow a custom SENT bubble colour (contrast-safe). The cache is flushed
    // when the bubble colours change; media-overlay pills (onBubble=false) always keep the stock colours.
    private static int sTickCacheVersion = 0;

    // v929: lock-free read path. Immutable snapshot (size, colour version, 16 slots) published through one
    // volatile reference; the synchronized builder below runs only on a miss (<= 8 times per size/version).
    private static final class TickSet {
        final int sizeKey, ver;
        final Bitmap[] bmps;
        TickSet(int sizeKey, int ver, Bitmap[] bmps) { this.sizeKey = sizeKey; this.ver = ver; this.bmps = bmps; }
    }
    private static volatile TickSet sTickSet = new TickSet(-1, -1, new Bitmap[16]);

    /**
     * v930: call right after BubbleColorStore.apply() (and once at cold start when a custom colour is saved).
     * Builds the new-version tick bitmaps (4 variants x on/off bubble) and the sent-side accent memo on a
     * background thread, so the first chat draw after Apply never builds anything (no one-frame hitch).
     * Idempotent / best-effort: a miss just falls back to the normal lazy path.
     */
    public static void prewarmBubbleColors(@NonNull Context ctx) {
        final Context app = ctx.getApplicationContext();
        final Thread t = new Thread(() -> prewarmBubbleColorsNow(app), "bubble-color-prewarm");
        t.setPriority(Thread.MIN_PRIORITY + 1);
        t.start();
    }

    /** Same as {@link #prewarmBubbleColors} but on the CALLING (background) thread. */
    public static void prewarmBubbleColorsNow(@NonNull Context app) {
        try {
            com.callx.app.utils.BubbleColorStore.ensureLoaded(app);
            final float size = TICK_SIZE_DP * app.getResources().getDisplayMetrics().density;
            final boolean custom = com.callx.app.utils.BubbleColorStore.isCustom(true);
            for (int v = TICK_VARIANT_SINGLE; v <= TICK_VARIANT_PENDING; v++) {
                getTickBitmap(size, v, false, false);
                getTickBitmap(size, v, false, true);
                if (custom) getTickBitmap(size, v, true, false);
            }
            // sent-side accent memo (reply bar + sender) — pure functions of the colour, safe off-thread
            com.callx.app.utils.BubbleColorStore.accent(true, SENT_REPLY_BAR);
            com.callx.app.utils.BubbleColorStore.accent(true, SENT_REPLY_SENDER);
        } catch (Throwable ignored) { /* best-effort warm-up */ }
    }

    private static Bitmap getTickBitmap(float size, int variant, boolean onBubble, boolean onLight) {
        final int sizeKey = Math.round(size * 10f);
        final int ver = com.callx.app.utils.BubbleColorStore.sVersionSent;   // v931: ticks follow the SENT side only
        final int slot = variant + (onBubble ? 8 : 0) + (onLight ? 4 : 0);
        final TickSet t = sTickSet;
        if (t.sizeKey == sizeKey && t.ver == ver) {
            final Bitmap b = t.bmps[slot];
            if (b != null && !b.isRecycled()) return b;
        }
        final Bitmap bmp = getTickBitmapSlow(size, variant, onBubble, onLight);
        synchronized (TICK_BITMAP_CACHE) {
            final TickSet cur = sTickSet;
            final Bitmap[] arr = (cur.sizeKey == sizeKey && cur.ver == ver) ? cur.bmps.clone() : new Bitmap[16];
            arr[slot] = bmp;
            sTickSet = new TickSet(sizeKey, ver, arr);   // copy-on-write: readers never see a half-built set
        }
        return bmp;
    }

    private static synchronized Bitmap getTickBitmapSlow(float size, int variant, boolean onBubble, boolean onLight) {
        if (com.callx.app.utils.BubbleColorStore.sVersionSent != sTickCacheVersion) {
            TICK_BITMAP_CACHE.clear();   // not recycled: a frame in flight may still blit an old one
            sTickCacheVersion = com.callx.app.utils.BubbleColorStore.sVersionSent;
        }
        int sizeKey = Math.round(size * 10f); // 0.1px precision — plenty for a 12dp glyph
        int key = (variant + (onBubble ? 8 : 0) + (onLight ? 4 : 0)) * 1_000_000 + sizeKey;
        Bitmap cached = TICK_BITMAP_CACHE.get(key);
        if (cached != null && !cached.isRecycled()) return cached;

        final long _tp = com.callx.app.debug.BubblePerfStats.t();
        boolean isDouble = variant == TICK_VARIANT_DOUBLE_GRAY || variant == TICK_VARIANT_DOUBLE_GOLD;
        final boolean gold = variant == TICK_VARIANT_DOUBLE_GOLD;
        int color = gold ? (onLight ? 0xFF8A6D1F : 0xFFD4AF37)
                         : (onLight ? 0xFF5F7D6E : 0xFF8FAF9F);
        if (onBubble) color = com.callx.app.utils.BubbleColorStore.tickColor(gold, color);
        // Matches tickPaint's own density*1.2f stroke width, expressed
        // relative to `size` (= TICK_SIZE_DP * density) so the cache key
        // only needs one axis (size) instead of tracking density separately.
        Bitmap bmp = renderTickGlyph(size, variant, isDouble, color);

        TICK_BITMAP_CACHE.put(key, bmp);
        if (_tp != 0L) com.callx.app.debug.BubblePerfStats.colorTick(System.nanoTime() - _tp);
        return bmp;
    }

    private static final android.util.LruCache<Long, Bitmap> LIST_TICKS = new android.util.LruCache<>(12);

    /** Chat-screen tick glyph in any colour, for the Chats tab row. Cached: rows share the bitmaps. */
    public static Bitmap listTickGlyph(float size, boolean isDouble, int color) {
        final long key = ((long) color << 32) | ((long) Math.round(size * 10f) << 1) | (isDouble ? 1 : 0);
        Bitmap b = LIST_TICKS.get(key);
        if (b == null) {
            b = renderTickGlyph(size, isDouble ? TICK_VARIANT_DOUBLE_GRAY : TICK_VARIANT_SINGLE, isDouble, color);
            LIST_TICKS.put(key, b);
        }
        return b;
    }

    /** Padding around the glyph inside the bitmap returned above. */
    public static float listTickPad(float size) { return size * TICK_STROKE; }

    private static Bitmap renderTickGlyph(float size, int variant, boolean isDouble, int color) {
        float strokeWidth = size * TICK_STROKE;
        float pad = strokeWidth; // headroom for the round stroke caps
        float glyphWidth = isDouble ? size * (1f + TICK_OVERLAP_STEP) : size;
        int w = Math.max(1, (int) Math.ceil(glyphWidth + pad * 2));
        int h = Math.max(1, (int) Math.ceil(size + pad * 2));

        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(strokeWidth);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(color);

        if (variant == TICK_VARIANT_PENDING) {
            // Clock: ring + minute/hour hands, centered in the same box a single tick uses.
            float ccx = pad + size * 0.5f, ccy = pad + size * 0.5f, cr = size * 0.42f;
            c.drawCircle(ccx, ccy, cr, p);
            c.drawLine(ccx, ccy, ccx, ccy - cr * 0.6f, p);
            c.drawLine(ccx, ccy, ccx + cr * 0.45f, ccy, p);
        } else {
            final android.graphics.Path back = tickPath(pad, pad, size);
            c.drawPath(back, p);
            if (isDouble) {
                final android.graphics.Path front = tickPath(pad + size * TICK_OVERLAP_STEP, pad, size);
                // cut a thin gap out of the back check so the two strokes never merge
                final Paint cut = new Paint(p);
                cut.setStrokeWidth(strokeWidth + size * TICK_SPLIT * 2f);
                cut.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
                c.drawPath(front, cut);
                c.drawPath(front, p);
            }
        }

        return bmp;
    }

    /** One check as a single path (rounded elbow), both legs at 45 degrees. */
    private static android.graphics.Path tickPath(float x, float y, float size) {
        final android.graphics.Path path = new android.graphics.Path();
        path.moveTo(x + size * 0.10f, y + size * 0.52f);
        path.lineTo(x + size * 0.36f, y + size * 0.78f);
        path.lineTo(x + size * 0.96f, y + size * 0.18f);
        return path;
    }

    void setTickOnDarkSurface(boolean dark) { tickOnDarkSurface = dark; }

    void drawTick(Canvas canvas, float x, float baselineY) {
        drawTick(canvas, x, baselineY, false);
    }

    /** @param pending true → clock glyph (media still queued/uploading/failed) instead of the status tick. */
    void drawTick(Canvas canvas, float x, float baselineY, boolean pending) {
        drawTick(canvas, x, baselineY, pending, false);
    }

    /**
     * @param alignToText v811: true → centre the glyph on the footer time text's digit centre
     *        (baselineY - 0.78*size) so time and tick read as ONE row. false keeps the legacy
     *        offset (baselineY - 0.4*size) used by the media / reel-card pills, untouched.
     */
    void drawTick(Canvas canvas, float x, float baselineY, boolean pending, boolean alignToText) {
        // Blit the pre-rendered glyph for the current status instead of
        // redrawing stroke geometry — see TICK_BITMAP_CACHE doc above.
        float size = TICK_SIZE_DP * density;
        float y = baselineY - size * (alignToText ? 0.78f : 0.4f);
        boolean isDouble = delivered || read;
        int variant = pending ? TICK_VARIANT_PENDING
                : !isDouble ? TICK_VARIANT_SINGLE
                : (read ? TICK_VARIANT_DOUBLE_GOLD : TICK_VARIANT_DOUBLE_GRAY);
        // v928: only the footer tick that sits ON the bubble (alignToText) follows the custom colour.
        final boolean onBubble = alignToText && sent && com.callx.app.utils.BubbleColorStore.isCustom(true);
        // Darker ticks only where the tick really sits on a light default sent bubble.
        final int bg = sBubblePoolSentColor;
        final boolean onLight = alignToText && sent && !tickOnDarkSurface
                && !com.callx.app.utils.BubbleColorStore.isCustom(true)
                && (0.299f * ((bg >> 16) & 0xFF) + 0.587f * ((bg >> 8) & 0xFF) + 0.114f * (bg & 0xFF)) > 153f;
        Bitmap bmp = getTickBitmap(size, variant, onBubble, onLight);
        // x is the single-tick position; a double grows to the LEFT so the right edge never overflows.
        if (!pending && isDouble) x -= size * TICK_OVERLAP_STEP;
        float pad = size * TICK_STROKE; // must match getTickBitmap()'s own pad
        canvas.drawBitmap(bmp, x - pad, y - pad, null);
    }

    /**
     * The rect-specific branches below (reply box, link card, reactions,
     * audio buttons, file/gif/media taps, poll options, contact/location
     * buttons, media-group cells) intercept and consume a specific
     * MotionEvent directly, WITHOUT ever feeding it to gestureDetector.
     * The matching ACTION_DOWN for that same tap, though, almost always
     * DID reach gestureDetector first (none of these branches match on
     * DOWN, only UP — the lone exception being the audio-waveform
     * scrub), which means gestureDetector already scheduled its internal
     * long-press timer. If the ACTION_UP that follows is swallowed here
     * instead of reaching gestureDetector, that timer is never cancelled
     * and onLongPress() fires ~500ms later — ON TOP OF the click action
     * we just fired — which is exactly the "select fires along with the
     * click on non-text bubbles" bug. Feeding a synthetic ACTION_CANCEL
     * into gestureDetector resets its internal state and kills that
     * pending timer without triggering any click/tap callback itself.
     */
    private void cancelPendingLongPress(MotionEvent source) {
        MotionEvent cancel = MotionEvent.obtain(source);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        gestureDetector.onTouchEvent(cancel);
        cancel.recycle();
    }

    /** Light tick for media taps (download/retry/cancel gate, open image/video/cell). */
    private void tapHaptic() {
        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
    }

    @Override
    protected void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        com.callx.app.utils.BubbleColorStore.syncUiMode(newConfig.uiMode);   // v930
        fwdDarkCached = ChatThemeManager.isDarkMode(getContext());
        dmCached = null;             // font scale may have changed -> re-fetch metrics
        sAppMetrics = null;
        replyExpiredPaint = null;    // rebuilt lazily at the new font scale
        footerTimeTextWidthCacheRef = null;
        invalidate();
    }

    private void invalidateForwardBtn() {
        final float m = forwardBtnRect.width() * 0.2f;
        invalidate((int) (forwardBtnRect.left - m), (int) (forwardBtnRect.top - m),
                (int) Math.ceil(forwardBtnRect.right + m), (int) Math.ceil(forwardBtnRect.bottom + m));
    }

    /** TalkBack: expose the quick-forward button as a custom "Forward" action. */
    @Override
    public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        if (showForwardBtn) {
            info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                    com.callx.app.chat.R.id.btn_quick_forward, "Forward"));
        }
        if (isAudio && loopVisible() && !audioLoopRect.isEmpty() && audioDlPct < 0) {   // v1352/v1503: TalkBack loop toggle (icon is canvas-drawn, not a View; idle too)
            info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                    A11Y_ACTION_LOOP, audioLoop ? "Loop off" : "Loop on"));
        }
    }

    private static final int A11Y_ACTION_LOOP = 0x7E000A11;

    @Override
    public boolean performAccessibilityAction(int action, android.os.Bundle arguments) {
        if (showForwardBtn && action == com.callx.app.chat.R.id.btn_quick_forward) {
            // Screen-reader users don't need the animation: forward immediately.
            if (clickListener != null) clickListener.onForwardClick();
            return true;
        }
        if (action == A11Y_ACTION_LOOP && isAudio && loopVisible() && !audioLoopRect.isEmpty() && audioDlPct < 0) {
            if (clickListener != null) clickListener.onAudioLoopClick();
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    /** TalkBack explore-by-touch for poll option rows (see PollAccessibilityHelper). */
    @Override
    public boolean dispatchHoverEvent(MotionEvent event) {
        if (isPoll && pollA11y != null && pollA11y.dispatchHoverEvent(event)) return true;
        return super.dispatchHoverEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            // New touch sequence — clear last sequence's long-press flag.
            reelPeekConsumedThisTouch = false;
        }
        if (hasReply) {
            int ra = event.getActionMasked();
            if (ra == MotionEvent.ACTION_DOWN) {
                if (replyBoxRect.contains(event.getX(), event.getY())) { replyPressed = true; invalidateReplyBox(); }
            } else if (replyPressed) {   // only pressed state pays for any further work
                if (ra == MotionEvent.ACTION_UP || ra == MotionEvent.ACTION_CANCEL
                        || (ra == MotionEvent.ACTION_MOVE
                            && !replyBoxRect.contains(event.getX(), event.getY()))) {
                    replyPressed = false;
                    invalidateReplyBox();
                }
            }
        }
        if (hasLinkPreview) {
            int la = event.getActionMasked();
            if (la == MotionEvent.ACTION_DOWN) {
                if (linkCardRect.contains(event.getX(), event.getY())) { linkPressed = true; invalidateLinkCard(); }
            } else if (linkPressed) {
                if (la == MotionEvent.ACTION_UP || la == MotionEvent.ACTION_CANCEL
                        || (la == MotionEvent.ACTION_MOVE
                            && !linkCardRect.contains(event.getX(), event.getY()))) {
                    linkPressed = false;
                    invalidateLinkCard();
                }
            }
        }
        if (showForwardBtn) {
            final int fa = event.getActionMasked();
            // v1375: the hit test is only needed for DOWN / UP / a MOVE while pressed (other MOVEs did nothing before)
            if (fa == MotionEvent.ACTION_DOWN || fa == MotionEvent.ACTION_UP
                    || (fwdPressed && (fa == MotionEvent.ACTION_MOVE || fa == MotionEvent.ACTION_CANCEL))) {
                final boolean inFwd = forwardHitRect.contains(event.getX(), event.getY());
                if (fa == MotionEvent.ACTION_DOWN) {
                    if (inFwd && fwdAnimStart < 0) { fwdPressed = true; invalidateForwardBtn(); }
                } else if (fwdPressed && (fa == MotionEvent.ACTION_CANCEL
                        || (fa == MotionEvent.ACTION_MOVE && !inFwd)
                        || fa == MotionEvent.ACTION_UP)) {
                    fwdPressed = false;
                    invalidateForwardBtn();
                }
                if (fa == MotionEvent.ACTION_UP && inFwd) {
                    cancelPendingLongPress(event);
                    startForwardAnim();
                    return true;
                }
            }
        }
        if (isEdited && event.getActionMasked() == MotionEvent.ACTION_UP
                && footerTextRect.contains(event.getX(), event.getY())) {
            // Tapped the "✏️ edited" tag inside the footer timestamp —
            // mirrors the legacy tv_time click listener that opened the
            // edit-history sheet.
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onEditedTagClick();
            return true;
        }
        if (hasReply && event.getActionMasked() == MotionEvent.ACTION_UP
                && replyBoxRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onReplyPreviewClick();
            return true;
        }
        if (hasLinkPreview && event.getActionMasked() == MotionEvent.ACTION_UP
                && linkCardRect.contains(event.getX(), event.getY())
                // a long-press (select) must not also open the link on release
                && event.getEventTime() - event.getDownTime() < android.view.ViewConfiguration.getLongPressTimeout()) {
            // Whole card opens the link — mirrors the legacy
            // ll_link_preview.setOnClickListener (ACTION_VIEW browser intent).
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onLinkClick(linkPreviewUrl);
            return true;
        }
        if (hasReactions && event.getActionMasked() == MotionEvent.ACTION_UP
                && reactionsRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onReactionsClick();
            return true;
        }
        // "Seen by" strip tap → readers list. The strip is only ~14dp tall,
        // so the hit target is padded; a long-press on it still falls
        // through to the bubble's own gesture (multi-select sheet).
        if (hasSeenBy && event.getActionMasked() == MotionEvent.ACTION_UP && !seenByRect.isEmpty()) {
            float slop = SEEN_BY_TOUCH_SLOP_DP * density;
            float x = event.getX(), y = event.getY();
            if (x >= seenByRect.left - slop && x <= seenByRect.right + slop
                    && y >= seenByRect.top - slop && y <= seenByRect.bottom + slop
                    && event.getEventTime() - event.getDownTime()
                            < android.view.ViewConfiguration.getLongPressTimeout()) {
                cancelPendingLongPress(event);
                if (clickListener != null) clickListener.onSeenByClick();
                return true;
            }
        }
        if (isAudio) {
            int action = event.getActionMasked();
            // v1503: LOOP button. The gesture must START inside the target (a drag that merely ends there no longer toggles it), it is
            // checked before the seekbar / waveform scrub (their hit areas overlap its top strip), shows a pressed disc, and works
            // idle / paused / playing alike.
            if ((loopVisible() || audioLoopTouch) && !audioLoopHitRect.isEmpty() && audioDlPct < 0) {
                final float lx = event.getX(), ly = event.getY();
                if (action == MotionEvent.ACTION_DOWN) {
                    audioLoopTouch = audioLoopHitRect.contains(lx, ly);
                    if (audioLoopTouch) { cancelPendingLongPress(event); setLoopPressed(true); return true; }
                } else if (audioLoopTouch) {
                    final boolean inside = audioLoopHitRect.contains(lx, ly);
                    if (action == MotionEvent.ACTION_MOVE) {
                        if (!inside) { audioLoopTouch = false; setLoopPressed(false); }
                        return true;
                    }
                    audioLoopTouch = false;
                    setLoopPressed(false);
                    if (action == MotionEvent.ACTION_UP && inside) {
                        cancelPendingLongPress(event);
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                        if (clickListener != null) clickListener.onAudioLoopClick();
                    }
                    return true;
                }
            } else if (audioLoopTouch) { audioLoopTouch = false; setLoopPressed(false); }
            // v1271 PERF (#1): prepare the clip the moment the finger lands on the play zone (not consumed) - the player is
            // already prepared by the time ACTION_UP delivers the tap.
            // v1277: the adapter now delays that prepare ~50 ms; a drag past touch slop / CANCEL / UP cancels it, so a
            // finger that starts a scroll on a song bubble never builds a MediaPlayer (and never drops the ready one).
            if (action == MotionEvent.ACTION_DOWN && !audioPlaying && clickListener != null
                    && (audioBtnHit(event.getX(), event.getY())
                        || (audioMusic && audioTileRect.contains(event.getX(), event.getY()))
                        || (!audioMusic && audioMicRect.contains(event.getX(), event.getY())))) {
                audioDownX = event.getX(); audioDownY = event.getY();
                audioDownPending = true;
                clickListener.onAudioPlayDown();
            } else if (audioDownPending) {
                boolean cancel = action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP;
                if (!cancel && action == MotionEvent.ACTION_MOVE) {
                    if (audioTouchSlopPx <= 0f) audioTouchSlopPx = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    final float dx = event.getX() - audioDownX, dy = event.getY() - audioDownY;
                    cancel = dx * dx + dy * dy > audioTouchSlopPx * audioTouchSlopPx;
                }
                if (cancel) {
                    audioDownPending = false;
                    if (clickListener != null) clickListener.onAudioPlayCancel();
                }
            }
            // v1252 music seekbar: the thumb follows the finger (UI only); the real MediaPlayer.seekTo() is sent ONCE on
            // finger-up. A large mp3 seek flushes the decoder - doing it on every MOVE made dragging stutter.
            if (audioMusic) {
                if (action == MotionEvent.ACTION_DOWN) musicScrubbing = false;   // a lost CANCEL must never leave a stale drag
                if (action == MotionEvent.ACTION_DOWN && audioPlaying && audioWaveformRect.contains(event.getX(), event.getY())) {
                    musicScrubbing = true;
                    cancelPendingLongPress(event);
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    musicScrubTo(event.getX(), 60_000L);
                    return true;
                }
                if (!audioPlaying && action == MotionEvent.ACTION_UP && audioWaveformRect.contains(event.getX(), event.getY())) {
                    // idle / paused song: a tap on the seekbar = "start (or seek) from here"; the adapter decides which
                    cancelPendingLongPress(event);
                    final float l = audioWaveformRect.left + 5f * density, r = audioWaveformRect.right - 5f * density;
                    final float f = r > l ? Math.max(0f, Math.min(1f, (event.getX() - l) / (r - l))) : 0f;
                    if (clickListener != null) clickListener.onAudioSeek(f);
                    return true;
                }
                if (musicScrubbing) {
                    if (action == MotionEvent.ACTION_MOVE) { musicScrubTo(event.getX(), 60_000L); return true; }
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        musicScrubbing = false;
                        final float f = musicScrubTo(event.getX(), 450L);
                        if (action == MotionEvent.ACTION_UP && clickListener != null) clickListener.onAudioSeek(f);
                        return true;
                    }
                }
            }
            if (audioPlaying && action == MotionEvent.ACTION_UP && audioSpeedHitRect.contains(event.getX(), event.getY())) {
                cancelPendingLongPress(event);   // v1238: speed pill (checked first: its hit rect overlaps the row's right edge)
                if (clickListener != null) clickListener.onAudioSpeedClick();
                return true;
            }
            if (action == MotionEvent.ACTION_UP && (audioBtnHit(event.getX(), event.getY())
                    || (audioMusic && audioTileRect.contains(event.getX(), event.getY()))
                    || (!audioMusic && audioMicRect.contains(event.getX(), event.getY())))) {   // v1251: tile tap = play too
                cancelPendingLongPress(event);
                if (clickListener != null) clickListener.onAudioPlayPauseClick();
                return true;
            }
            // Scrub the waveform like AudioWaveformView.onTouchEvent — live
            // drag, not just a tap-to-seek, so DOWN and MOVE both count.
            if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) && !audioMusic
                    && audioWaveformRect.contains(event.getX(), event.getY())) {
                cancelPendingLongPress(event);
                float fraction = Math.max(0f, Math.min(1f,
                        (event.getX() - audioWaveformRect.left) / audioWaveformRect.width()));
                audioScrubUntilMs = android.os.SystemClock.uptimeMillis() + 450L;   // v981: finger owns progress
                applyAudioProgress(fraction);
                if (clickListener != null) clickListener.onAudioSeek(fraction);
                return true;
            }
            if (action == MotionEvent.ACTION_UP && audioWaveformRect.contains(event.getX(), event.getY())) {
                cancelPendingLongPress(event);
                return true; // already handled by the DOWN/MOVE branch above
            }
        }
        // ── File bubble action-button tap ────────────────────────────────────
        if (isFileBubble && event.getActionMasked() == MotionEvent.ACTION_UP
                && fileActionRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (clickListener != null) {
                if (fileIsCached) {
                    clickListener.onFileOpenClick();
                } else if (!fileIsDownloading) {
                    clickListener.onFileDownloadClick();
                }
            }
            return true;
        }
        // ── GIF tap — whole image opens the GIF viewer ───────────────────────
        if (isGifBubble && !mediaGated && event.getActionMasked() == MotionEvent.ACTION_UP
                && mediaRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onGifClick();
            return true;
        }
        // ── Voice-caption-on-photo save-audio button tap ────────────────────
        // Checked before the speed chip and play/pause badge below since
        // this is the rightmost (3rd) segment appended to the same pill —
        // same "carve out the more specific sub-region first" ordering
        // those two already use relative to the wider mediaRect tap.
        if (isMedia && voiceUrl != null && !voiceUrl.isEmpty() && !mediaGated && !voiceDownloading
                && event.getActionMasked() == MotionEvent.ACTION_UP
                && voiceDownloadRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onVoiceCaptionDownloadClick();
            return true;
        }
        // ── Voice-caption-on-photo speed-chip tap ───────────────────────────
        // Checked before the play/pause badge below since the speed chip
        // is a separate segment appended to the same pill.
        if (isMedia && voiceUrl != null && !voiceUrl.isEmpty() && !mediaGated && !voiceDownloading
                && event.getActionMasked() == MotionEvent.ACTION_UP
                && voiceSpeedRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onVoiceCaptionSpeedClick();
            return true;
        }
        // ── Voice-caption-on-photo play-badge tap ──────────────────────────
        // Must be checked BEFORE the general mediaRect tap below (which
        // opens the full-screen image viewer) since voiceBadgeRect sits
        // fully inside mediaRect — a tap on the badge would otherwise also
        // satisfy the wider mediaRect check and wrongly open the viewer
        // instead of toggling playback.
        if (isMedia && voiceUrl != null && !voiceUrl.isEmpty() && !mediaGated
                && event.getActionMasked() == MotionEvent.ACTION_UP
                && voiceBadgeRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onVoiceCaptionPlayPauseClick();
            return true;
        }
        if (isMedia && event.getActionMasked() == MotionEvent.ACTION_UP
                && mediaRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            if (mediaGated) {
                // Idle pill → start the download; already-in-flight → swallow
                // the tap (same "ignore while downloading" precedent the
                // group-cell gate uses).
                if (!mediaDownloading) {
                    tapHaptic();
                    if (mediaGateWaiting) {
                        // queued offline upload: the pill itself is the cancel target
                        if (mediaUploadCancelable && clickListener != null
                                && hitsGatePill(event.getX(), event.getY())) clickListener.onMediaCancelClick();
                    } else if (clickListener != null) clickListener.onMediaDownloadClick();
                } else if (mediaUploadCancelable && clickListener != null) {
                    if (hitsGatePill(event.getX(), event.getY())) {
                        tapHaptic();
                        clickListener.onMediaCancelClick();
                    }
                }
            } else if (clickListener != null) {
                tapHaptic();
                clickListener.onImageClick();
            }
            return true;
        }
        if (isReelShare && event.getActionMasked() == MotionEvent.ACTION_UP
                && reelCardRect.contains(event.getX(), event.getY())) {
            // Whole card opens the reel — mirrors the legacy
            // ll_reel_share.setOnClickListener; there's no separate
            // download-gate mode for reel cards, so this always fires...
            // EXCEPT when this ACTION_UP is just the finger lift at the
            // end of a long press that already opened the mini-player
            // peek (see reelPeekConsumedThisTouch above) — in that case
            // swallow the tap so long-press opens ONLY the mini player.
            cancelPendingLongPress(event);
            if (reelPeekConsumedThisTouch) {
                reelPeekConsumedThisTouch = false;
                return true;
            }
            // v1362: tap opens the mini player (peek); its "Watch Reel" button opens the full reel.
            if (clickListener != null) clickListener.onReelPeekPreview(MessageBubbleCanvasView.this);
            return true;
        }
        // Contact / invite cards are compact, so the whole card is the tap target
        // (a long-press release is excluded).
        if (isContact && event.getActionMasked() == MotionEvent.ACTION_UP
                && contactCardRect.contains(event.getX(), event.getY())
                && event.getEventTime() - event.getDownTime()
                        < android.view.ViewConfiguration.getLongPressTimeout()) {
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onContactViewClick();
            return true;
        }
        if (isPoll && event.getActionMasked() == MotionEvent.ACTION_UP) {
            float ex = event.getX(), ey = event.getY();
            // Voters strip (footer row) → who-voted-for-what list. Padded: the strip is ~14dp tall.
            if (!pollVotersRect.isEmpty()) {
                float slop = POLL_VOTER_TOUCH_SLOP_DP * density;
                if (ex >= pollVotersRect.left - slop && ex <= pollVotersRect.right + slop
                        && ey >= pollVotersRect.top - slop && ey <= pollVotersRect.bottom + slop
                        && event.getEventTime() - event.getDownTime()
                                < android.view.ViewConfiguration.getLongPressTimeout()) {
                    cancelPendingLongPress(event);
                    if (clickListener != null) clickListener.onPollVotersClick();
                    return true;
                }
            }
            for (int i = 0; i < pollOptionRects.size(); i++) {
                if (pollOptionRects.get(i).contains(ex, ey)) {
                    cancelPendingLongPress(event);
                    if (clickListener != null) clickListener.onPollOptionClick(i);
                    return true;
                }
            }
        }
        if (isLocation && event.getActionMasked() == MotionEvent.ACTION_UP
                && locationButtonRect.contains(event.getX(), event.getY())) {
            // Only the "Open in Maps" row is clickable — mirrors the
            // legacy btnOpenMaps.setOnClickListener; the rest of the card
            // has no click listener in the legacy path either, just
            // long-press for the action sheet (handled below by
            // gestureDetector, same as every other mode).
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onLocationOpenMapsClick();
            return true;
        }
        if (isViewOnce && event.getActionMasked() == MotionEvent.ACTION_UP
                && viewOnceCardRect.contains(event.getX(), event.getY())) {
            // Whole card is clickable for every variant — mirrors the
            // legacy ll_bubble.setOnClickListener; the caller decides
            // (via onViewOnceClick()) whether tapping WAITING/EXPIRED
            // should actually do anything (legacy left those listeners
            // null / a no-op toast).
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onViewOnceClick();
            return true;
        }
        if (isSeenBubble && event.getActionMasked() == MotionEvent.ACTION_UP
                && (seenCardRect.contains(event.getX(), event.getY())
                    || seenAvatarRect.contains(event.getX(), event.getY()))) {
            // Whole card (and the avatar) open the reel/status viewer —
            // mirrors the legacy ll_bubble / fl_reel_seen_thumb /
            // fl_status_seen_thumb click listeners, which all fire the
            // same action.
            cancelPendingLongPress(event);
            if (clickListener != null) clickListener.onSeenBubbleClick();
            return true;
        }
        if (isMediaGroup && event.getActionMasked() == MotionEvent.ACTION_UP) {
            float x = event.getX(), y = event.getY();
            if (groupGateActive) {
                // Master pill swallows every tap in the grid area, exactly
                // like the old View-based overlay sitting on top of the
                // whole wrapper. Dismiss it locally right away (same
                // synchronous removeView() the old helper did) — the
                // adapter's onGroupDownloadAllClick() then kicks off each
                // pending cell's actual download.
                if (groupContentRect.contains(x, y)) {
                    cancelPendingLongPress(event);
                    groupGateActive = false;
                    invalidate();
                    tapHaptic();
                    if (clickListener != null) clickListener.onGroupDownloadAllClick();
                    return true;
                }
            } else {
                for (int i = 0; i < groupVisibleCount; i++) {
                    if (groupRects[i].contains(x, y)) {
                        cancelPendingLongPress(event);
                        boolean pending = i < groupCellPending.length && groupCellPending[i];
                        boolean downloading = i < groupCellDownloading.length && groupCellDownloading[i];
                        boolean uploadFailed = i < groupCellFailed.length && groupCellFailed[i];
                        if (uploadFailed) {
                            tapHaptic();
                            if (clickListener != null) clickListener.onGroupCellRetryClick(i);
                        } else if (pending && !downloading) {
                            tapHaptic();
                            if (clickListener != null) clickListener.onGroupCellDownloadClick(i);
                        } else if (!pending) {
                            tapHaptic();
                            if (clickListener != null) clickListener.onMediaCellClick(i);
                        }
                        // pending && downloading → ignore tap, matches the
                        // old per-cell overlay disabling clicks in-flight.
                        return true;
                    }
                }
            }
        }
        // ── "Read more / Read less" tap ──────────────────────────────────
        if (hasLongText && !readMoreRect.isEmpty()
                && event.getActionMasked() == MotionEvent.ACTION_UP
                && readMoreRect.contains(event.getX(), event.getY())) {
            cancelPendingLongPress(event);
            final boolean keep0 = stValid[0], keep1 = stValid[1];
            android.os.Trace.beginSection("CallX.readMoreTap");
            final int next = !isTextExpanded ? 1 : (hasMoreChunks ? expandChunks + 1 : 0);
            // v1599: the parked nodes only know "collapsed" and "first chunk".
            final boolean canStash = expandChunks <= 1 && next <= 1;
            final int stashed = canStash ? stashForToggle() : -1;         // v892
            expandChunks = next;
            isTextExpanded = next > 0;
            if (readMoreListener != null) readMoreListener.onReadMoreClick(next);
            // Trigger a re-measure so the bubble resizes for the full/collapsed text.
            if (requestLayoutIfSizeChanged()) textLayout = null;
            markBubbleDirty();
            invalidate();
            // v892: the toggle's own dirtying must not kill the stash it just made (or the other state's slot)
            stValid[0] = canStash && keep0; stValid[1] = canStash && keep1;
            if (stashed >= 0) stValid[stashed] = true;
            android.os.Trace.endSection();
            return true;
        }

        // ── Feature: group sender-avatar tap (full-screen viewer) /
        // long-press (@mention insert) ──────────────────────────────────
        // Handled with our own DOWN/MOVE/UP tracking (not gestureDetector)
        // so this sub-rect's long-press can fire independently of, and
        // instead of, the whole-bubble long-click below it — mirrors the
        // audio-waveform scrub block's early-intercept-on-DOWN pattern.
        if (hasGroupSenderAvatar && groupSenderAvatarShown && groupSenderAvatarTappable
                && !groupSenderAvatarRect.isEmpty()) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN
                    && groupSenderAvatarRect.contains(event.getX(), event.getY())) {
                avatarTouchActive = true;
                avatarLongPressFired = false;
                avatarTouchDownX = event.getX();
                avatarTouchDownY = event.getY();
                // Don't let the whole-bubble gestureDetector also schedule
                // its own long-press timer for this same DOWN — the avatar
                // owns this touch sequence now.
                cancelPendingLongPress(event);
                postDelayed(avatarLongPressRunnable,
                        android.view.ViewConfiguration.getLongPressTimeout());
                return true;
            }
            if (avatarTouchActive) {
                if (action == MotionEvent.ACTION_MOVE) {
                    float slop = touchSlop();
                    if (Math.abs(event.getX() - avatarTouchDownX) > slop
                            || Math.abs(event.getY() - avatarTouchDownY) > slop) {
                        removeCallbacks(avatarLongPressRunnable);
                        avatarTouchActive = false;
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_UP) {
                    removeCallbacks(avatarLongPressRunnable);
                    boolean wasLongPress = avatarLongPressFired;
                    avatarTouchActive = false;
                    avatarLongPressFired = false;
                    if (!wasLongPress && groupSenderAvatarRect.contains(event.getX(), event.getY())) {
                        if (clickListener != null) clickListener.onGroupSenderAvatarClick();
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_CANCEL) {
                    removeCallbacks(avatarLongPressRunnable);
                    avatarTouchActive = false;
                    avatarLongPressFired = false;
                    return true;
                }
            }
        }

        // ── Group sender-NAME tap → same member sheet as the avatar tap ──
        // Touch-only: hit-tests the geometry layout already computed (whole row, v1339) (no extra draw/paint/layout/inflate,
        // no new rect). DOWN is NOT consumed, so scroll / long-press / selection behave exactly as before.
        if (hasGroupSender && groupBadgeGeomValid && groupSenderUid != null && !groupSenderUid.isEmpty()) {
            final int a = event.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                nameTouchActive = isInGroupNameHit(event.getX(), event.getY());
                nameTouchDownX = event.getX();
                nameTouchDownY = event.getY();
            } else if (nameTouchActive) {
                if (a == MotionEvent.ACTION_MOVE) {
                    final float slop = touchSlop();
                    if (Math.abs(event.getX() - nameTouchDownX) > slop
                            || Math.abs(event.getY() - nameTouchDownY) > slop) nameTouchActive = false;
                } else if (a == MotionEvent.ACTION_UP) {
                    nameTouchActive = false;
                    if (event.getEventTime() - event.getDownTime()
                                < android.view.ViewConfiguration.getLongPressTimeout()
                            && isInGroupNameHit(event.getX(), event.getY())
                            && clickListener != null && clickListener.onGroupSenderNameClick()) {
                        // swallow the tap so the bubble's own single-tap never fires
                        final MotionEvent c = MotionEvent.obtain(event);
                        c.setAction(MotionEvent.ACTION_CANCEL);
                        gestureDetector.onTouchEvent(c);
                        c.recycle();
                        return true;
                    }
                } else if (a == MotionEvent.ACTION_CANCEL) {
                    nameTouchActive = false;
                }
            }
        } else {
            nameTouchActive = false;
        }

        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event);
    }

    private float slopCached = -1f;
    private float touchSlop() {
        if (slopCached < 0f) slopCached = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
        return slopCached;
    }

    private boolean nameTouchActive = false;
    private float nameTouchDownX, nameTouchDownY;

    /**
     * v1339: the WHOLE name row is the tap target (not just the name glyphs). Pure compares on fields layout already
     * maintains — no new rect/paint/allocation. Inside-bubble row (Telegram style): full bubble width x the top band
     * (bubbleRect.top .. + nameInH). Pinned row outside the bubble: bubble left edge .. view right x the name line.
     */
    private boolean isInGroupNameHit(float x, float y) {
        if (nameInside) {
            return x >= bubbleRect.left && x <= bubbleRect.right
                    && y >= bubbleRect.top && y <= bubbleRect.top + nameInH;
        }
        final float pad = 6f * density;
        return x >= bubbleRect.left && x <= getWidth()
                && y >= groupSenderBaselineY - groupSenderTextHeight - pad && y <= groupSenderBaselineY + pad;
    }

    // PERF: scaledDensity cached (was a getResources().getDisplayMetrics() lookup on
    // every call, incl. from draw paths). Reset on config change (font scale).
    private android.util.DisplayMetrics dmCached;

    float spToPx(float sp) {
        android.util.DisplayMetrics dm = dmCached;
        if (dm == null) {
            dm = getContext().getResources().getDisplayMetrics();
            dmCached = dm;
            sAppMetrics = dm;
        }
        return android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, sp, dm);
    }

    /**
     * PERF: remembers the last measureText() result for one paint. Re-measures only
     * when the text or the paint's text size changed, so the per-frame draw paths
     * (expiry pill, playing badge, call entry, read-more) no longer measure every frame.
     */
    private static final class TextWidthCache {
        private String text;
        private float size = -1f;
        private float width;

        float get(Paint p, String s) {
            final float sz = p.getTextSize();
            if (sz != size || s == null || !s.equals(text)) {
                width = p.measureText(s);
                text = s;
                size = sz;
            }
            return width;
        }
    }
    private final TextWidthCache expiryWidthCache = new TextWidthCache();
    private final TextWidthCache playingBadgeWidthCache = new TextWidthCache();
    private final TextWidthCache callIconWidthCache = new TextWidthCache();
    private final TextWidthCache callLabelWidthCache = new TextWidthCache();
    private final TextWidthCache callDotWidthCache = new TextWidthCache();
    private final TextWidthCache callTimeWidthCache = new TextWidthCache();   // v940
    private final TextWidthCache readMoreWidthCache = new TextWidthCache();
}
