package com.callx.app.chat.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.callx.app.chat.R;
import com.callx.app.models.Message;
import com.callx.app.utils.MediaCache;
import com.callx.app.utils.ThumbHashPlaceholder;

import java.io.File;

/**
 * v814: shared binder for the reply preview bar (1:1 + group) — WhatsApp-style:
 * sender name, a small type icon + label ("Photo", "Audio (0:07)"), text up to 3 lines,
 * optional thumbnail flush on the right with the close button over it.
 *
 * v816 polish: all labels come from string resources (describe() now takes a Context), every
 * non-text type has an icon, the thumbnail has a placeholder + no cross-fade and is not reloaded
 * when the same url is re-bound (retarget flicker) and is cleared when there is no thumb, the
 * text column only reserves room for the close button when there is no thumbnail, and the
 * accent line + sender name take a per-sender colour.
 *
 * v817 perf (ported from the voice-recording bar work): child views come from the cached
 * references in {@link ReplyBarLayout} (no findViewById per bind), redundant setText /
 * setTextColor calls are skipped (each one triggers a relayout of the capsule), and very long
 * message text is cut before it reaches the TextView — a 4000-char message used to be measured
 * in full just to show 3 lines.
 *
 * v820 (thumbnail decode fix): the reply-bar thumb is now decoded from the BEST AVAILABLE source
 * at the size it is actually drawn, not from message.mediaUrl at a hard-coded 192x192:
 *   1. own local original (sent from this phone)  -> no network, works for pending uploads too
 *   2. MediaCache file (already downloaded, and already DECRYPTED for media-E2E messages)
 *   3. plain remote url (legacy thumbnailUrl preferred over the full-size mediaUrl)
 * and the decode target = the thumb view's real pixel size (64dp * density x bar height).
 * Before: received E2E images/videos had a ciphertext url -> Glide could not decode -> grey box
 * forever; own just-sent media had no url yet -> no thumb; 192px was blurry on xxxhdpi and a
 * 9x over-decode on mdpi.
 */
public final class ReplyPreviewBinder {

    private ReplyPreviewBinder() { }

    /** Sender accent palette (readable on light + dark card). Own messages use the chat theme colour. */
    private static final int[] SENDER_COLORS = {
            0xFF00897B, 0xFF8E24AA, 0xFFEF6C00, 0xFF3949AB,
            0xFFD81B60, 0xFF1E88E5, 0xFF6D4C41, 0xFF00ACC1
    };

    public static final class Preview {
        public String text = "";
        @DrawableRes public int iconRes = 0;
        /** Thumbnail to show on the right (image / video / gallery item); null = none. */
        @Nullable public String thumbUrl;
        /**
         * v820: what Glide should actually decode — a {@link File} (downloaded/decrypted cache or
         * own local original) or a {@link Uri}. null = just load {@link #thumbUrl} as a plain url.
         * When set, {@link #thumbUrl} is a stable identity key for it (path/url), so the
         * "same thumb re-bound -> no reload" check and the has-thumb check keep working.
         */
        @Nullable public Object thumbSource;
        /** v820: plain url tried if {@link #thumbSource} fails (e.g. own local file was deleted). */
        @Nullable public String thumbFallbackUrl;
        /** v820: plaintext ThumbHash shown while decoding (same 32x32 key the bubble already cached). */
        @Nullable public String thumbHash;
        /**
         * v1483: keep the thumb tile in the layout even while there is no decodable url yet (received E2E
         * media decoded later). The card height is fixed anyway, but this also keeps the TEXT width stable
         * so nothing re-wraps when the thumb arrives.
         */
        public boolean reserveThumb;

        /** v1484: describe() results are cached per message; callers mutate their Preview, so hand out copies. */
        @NonNull Preview copy() {
            final Preview c = new Preview();
            c.text = text; c.iconRes = iconRes; c.thumbUrl = thumbUrl; c.thumbSource = thumbSource;
            c.thumbFallbackUrl = thumbFallbackUrl; c.thumbHash = thumbHash; c.reserveThumb = reserveThumb;
            return c;
        }
    }

    // v1484 PERF: describe() used to run 3x per swipe (arm prefetch, release bind, base64 build) - each time a
    // MediaCache file stat/hash + a new Preview. Now ONE resolve per message: tiny cache keyed by message
    // identity + a fingerprint of every field describe() reads (so an upload finishing / a delete invalidates it)
    // + a short TTL (a media download finishing between arm and release must not be hidden for long).
    private static final long DESC_TTL_MS = 4000L;
    private static final int DESC_SLOTS = 4;
    private static final class Cached {
        final java.lang.ref.WeakReference<Message> ref; final int fp; final long at; final Preview p;
        Cached(Message m, int fp, long at, Preview p) { this.ref = new java.lang.ref.WeakReference<>(m); this.fp = fp; this.at = at; this.p = p; }
    }
    private static final Cached[] DESC_CACHE = new Cached[DESC_SLOTS];
    private static int descNext = 0;

    private static int mix(int acc, @Nullable Object o) { return acc * 31 + (o == null ? 0 : o.hashCode()); }

    // v1485: no Objects.hash varargs array per call (describe() is hit on arm / release / base64 build).
    private static int fingerprint(@NonNull Message m) {
        int h = 17;
        h = mix(h, m.type); h = mix(h, m.deleted); h = mix(h, m.text); h = mix(h, m.fileName);
        h = mix(h, m.duration); h = mix(h, m.mediaUrl); h = mix(h, m.thumbnailUrl); h = mix(h, m.imageUrl);
        h = mix(h, m.mediaLocalPath); h = mix(h, m.mediaKeyEnc); h = mix(h, m.blurHash);
        h = mix(h, m.contactName); h = mix(h, m.pollQuestion); h = mix(h, m.wave);
        return h * 31 + (m.mediaItems == null ? -1 : m.mediaItems.size());
    }

    /** Stable colour for a sender (same person -> same colour, every time). */
    public static int colorFor(@Nullable String senderKey) {
        if (senderKey == null || senderKey.isEmpty()) return SENDER_COLORS[0];
        return SENDER_COLORS[(senderKey.hashCode() & 0x7FFFFFFF) % SENDER_COLORS.length];
    }

    /**
     * v819: shared by 1:1 + group. When the reply was triggered from inside the grouped-media
     * gallery on a specific item, quote THAT item (its caption / photo-or-video label + thumb)
     * instead of the generic group label.
     */
    @NonNull
    public static Preview describe(@NonNull Context ctx, @NonNull Message m, int galleryItemIndex) {
        Preview p = describe(ctx, m);
        if (galleryItemIndex < 0 || !"multi_media".equals(m.type)
                || m.mediaItems == null || galleryItemIndex >= m.mediaItems.size()) {
            return p;
        }
        java.util.Map<String, Object> item = m.mediaItems.get(galleryItemIndex);
        if (item == null) return p;
        Object caption = item.get("caption");
        boolean isVideo = "video".equals(item.get("mediaType"));
        boolean hasCap = caption instanceof String && !((String) caption).isEmpty();
        p.text = hasCap ? (String) caption
                : ctx.getString(isVideo ? R.string.chat_reply_video : R.string.chat_reply_photo);
        p.iconRes = isVideo ? R.drawable.ic_video : R.drawable.ic_photo_library;
        // v820: the item has its own plain url — drop the message-level thumb source/placeholder.
        p.thumbSource = null; p.thumbFallbackUrl = null; p.thumbHash = null;
        Object u = item.get("thumbUrl");
        Object u2 = item.get("url");
        Object lp = item.get("localPath");
        p.thumbUrl = (u instanceof String && !((String) u).isEmpty()) ? (String) u
                : (u2 instanceof String && !((String) u2).isEmpty()) ? (String) u2
                : (lp instanceof String && !((String) lp).isEmpty()) ? (String) lp : null;
        p.reserveThumb = p.thumbUrl != null;
        return p;
    }

    /** Text + type icon for a message (no gallery-item handling — see the 3-arg overload). Cached, returns a private copy. */
    @NonNull
    public static Preview describe(@NonNull Context ctx, @NonNull Message m) {
        final int fp = fingerprint(m);
        final long now = android.os.SystemClock.uptimeMillis();
        synchronized (DESC_CACHE) {
            for (Cached c : DESC_CACHE) {
                if (c != null && c.fp == fp && now - c.at < DESC_TTL_MS && c.ref.get() == m) return c.p.copy();
            }
        }
        final Preview fresh = describeUncached(ctx, m);
        synchronized (DESC_CACHE) {
            DESC_CACHE[descNext] = new Cached(m, fp, now, fresh.copy());
            descNext = (descNext + 1) % DESC_SLOTS;
        }
        return fresh;
    }

    @NonNull
    private static Preview describeUncached(@NonNull Context ctx, @NonNull Message m) {
        Preview p = new Preview();
        p.thumbUrl = thumbUrl(m);
        resolveThumb(ctx, m, p);
        p.reserveThumb = !Boolean.TRUE.equals(m.deleted)
                && (p.thumbUrl != null || "image".equals(m.type) || "video".equals(m.type)
                    || "gif".equals(m.type) || "sticker".equals(m.type));
        if (Boolean.TRUE.equals(m.deleted)) { p.text = ctx.getString(R.string.chat_reply_unavailable); return p; }
        String type = m.type == null ? "" : m.type;
        boolean hasText = m.text != null && !m.text.isEmpty();
        switch (type) {
            case "image":
                p.iconRes = R.drawable.ic_photo_library;
                p.text = hasText ? m.text : ctx.getString(R.string.chat_reply_photo); return p;
            case "video":
                p.iconRes = R.drawable.ic_video;
                p.text = hasText ? m.text : ctx.getString(R.string.chat_reply_video) + dur(m.duration); return p;
            case "audio":
                p.iconRes = R.drawable.ic_audio;
                p.text = (com.callx.app.utils.AudioKind.isMusic("audio", m.wave, m.fileName)
                        ? com.callx.app.utils.AudioKind.title(m.fileName)
                        : ctx.getString(R.string.chat_reply_audio)) + dur(m.duration); return p;
            case "gif":
                p.iconRes = R.drawable.ic_gif;
                p.text = ctx.getString(R.string.chat_reply_gif); return p;
            case "file":
                p.iconRes = R.drawable.ic_file;
                p.text = m.fileName != null && !m.fileName.isEmpty()
                        ? m.fileName : ctx.getString(R.string.chat_reply_file); return p;
            case "sticker":
                p.iconRes = R.drawable.ic_sticker;
                p.text = ctx.getString(R.string.chat_reply_sticker); return p;
            case "location":
                p.iconRes = R.drawable.ic_location_pin;
                p.text = ctx.getString(R.string.chat_reply_location); return p;
            case "invite_share":
                p.iconRes = R.drawable.ic_person;
                p.text = com.callx.app.utils.InviteShare.preview(m.text); return p;
            case "contact":
                p.iconRes = R.drawable.ic_person;
                p.text = m.contactName != null && !m.contactName.isEmpty()
                        ? ctx.getString(R.string.chat_reply_contact_named, m.contactName)
                        : ctx.getString(R.string.chat_reply_contact); return p;
            case "poll":
                p.iconRes = R.drawable.ic_poll;
                p.text = m.pollQuestion != null && !m.pollQuestion.isEmpty()
                        ? ctx.getString(R.string.chat_reply_poll_named, m.pollQuestion)
                        : ctx.getString(R.string.chat_reply_poll); return p;
            case "multi_media":
                p.iconRes = R.drawable.ic_photo_library;
                p.text = hasText ? m.text : ctx.getString(R.string.chat_reply_photos); return p;
            default:
                p.text = hasText ? m.text : (type.isEmpty() ? "" : "[" + type + "]");
                return p;
        }
    }

    /** Thumbnail url for image / video messages (null otherwise). */
    @Nullable
    public static String thumbUrl(@NonNull Message m) {
        if ("image".equals(m.type)) return m.mediaUrl;
        if ("video".equals(m.type)) return m.thumbnailUrl;
        // v839: gif / sticker / grouped media (multi_media) had NO thumb at all in the reply bar.
        if ("gif".equals(m.type) || "sticker".equals(m.type)) {
            return notEmpty(m.mediaUrl) ? m.mediaUrl : (notEmpty(m.imageUrl) ? m.imageUrl : null);
        }
        if ("multi_media".equals(m.type)) return firstItemThumb(m);
        return null;
    }

    /** v839: thumb of the first usable item of a multi_media group (works for just-sent local items too). */
    @Nullable
    private static String firstItemThumb(@NonNull Message m) {
        if (m.mediaItems == null) return null;
        for (java.util.Map<String, Object> it : m.mediaItems) {
            if (it == null) continue;
            Object t = it.get("thumbUrl");
            if (t instanceof String && !((String) t).isEmpty()) return (String) t;
            Object u = it.get("url");
            if (u instanceof String && !((String) u).isEmpty()) return (String) u;
            Object lp = it.get("localPath");   // just-sent item, upload not finished yet
            if (lp instanceof String && !((String) lp).isEmpty()) return (String) lp;
        }
        return null;
    }

    /**
     * v820: picks the best decodable source for an image / video message (see class doc).
     * Runs on the main thread at swipe time, so it only does the same single File.exists() stat the
     * bubble's own getCachedFileFast() does — no decrypt, no network, no decode here.
     */
    private static void resolveThumb(@NonNull Context ctx, @NonNull Message m, @NonNull Preview p) {
        // v839: gif / sticker decode exactly like an image (same local-file -> cache -> plain-url order).
        final boolean isImage = "image".equals(m.type) || "gif".equals(m.type) || "sticker".equals(m.type);
        final boolean isVideo = "video".equals(m.type);
        if (!isImage && !isVideo) return;
        if (Boolean.TRUE.equals(m.deleted)) { p.thumbUrl = null; return; }

        final boolean e2e = m.mediaKeyEnc != null && !m.mediaKeyEnc.isEmpty();
        // Plain-text remote url, ONLY when it is really an image the CDN serves in the clear.
        // E2E media (mediaUrl / thumbnailUrl are ciphertext blobs) must never be handed to Glide.
        String plainRemote = null;
        if (!e2e) {
            plainRemote = isVideo ? m.thumbnailUrl
                    : (notEmpty(m.thumbnailUrl) ? m.thumbnailUrl : m.mediaUrl);   // small legacy thumb beats full-size
            if (!notEmpty(plainRemote)) plainRemote = null;
        }
        p.thumbFallbackUrl = plainRemote;
        if (notEmpty(m.blurHash) && !e2e) p.thumbHash = m.blurHash;   // E2E: hash lives inside the encrypted envelope

        // 1) Own local original (sent from this phone, file still there). Video -> Glide pulls a frame.
        if (notEmpty(m.mediaLocalPath)) {
            final String lp = m.mediaLocalPath;
            p.thumbSource = lp.startsWith("/") ? (Object) new File(lp) : Uri.parse(lp);
            p.thumbUrl = lp;
            return;
        }
        // 2) Already-downloaded (and, for E2E, already decrypted) copy in MediaCache.
        String cacheKeyUrl = isVideo ? m.thumbnailUrl : m.mediaUrl;
        File cached = notEmpty(cacheKeyUrl) ? MediaCache.getCached(ctx, cacheKeyUrl) : null;
        if (cached == null && isVideo && notEmpty(m.mediaUrl)) {
            cached = MediaCache.getCached(ctx, m.mediaUrl);   // no poster, but the video itself is local
        }
        if (cached != null) {
            p.thumbSource = cached;
            p.thumbUrl = cached.getAbsolutePath();
            return;
        }
        // 3) Plain remote url (non-E2E).
        if (plainRemote != null) {
            p.thumbSource = null;
            p.thumbUrl = plainRemote;
            return;
        }
        // 4) E2E + not downloaded: no decodable source here. The ThumbHash fallback needs an envelope
        //    decrypt, which must NOT run on the main thread — callers do it async via fillE2eBlurThumb().
        p.thumbSource = null;
        p.thumbUrl = null;
    }

    /** True for a RECEIVED E2E image/video that has no local/cached source yet (needs the blur fallback). */
    public static boolean needsE2eBlurFallback(@NonNull Message m, @NonNull Preview p) {
        if (p.thumbUrl != null && !p.thumbUrl.isEmpty()) return false;
        if (!("image".equals(m.type) || "video".equals(m.type))) return false;
        if (m.mediaKeyEnc == null || m.mediaKeyEnc.isEmpty()) return false;
        final String me = com.google.firebase.auth.FirebaseAuth.getInstance().getUid();
        return me != null && !me.equals(m.senderId);
    }

    /**
     * Blocking (envelope decrypt) — run OFF the main thread, e.g. on E2eeDecryptExecutor. Fills
     * {@code p} with the envelope's ThumbHash bitmap as the thumb source. Returns true if filled.
     */
    public static boolean fillE2eBlurThumb(@NonNull Context ctx, @NonNull Message m, @NonNull Preview p) {
        try {
            if (!needsE2eBlurFallback(m, p)) return false;
            final String msgId = m.messageId != null ? m.messageId : m.id;
            com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env =
                    com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(
                            ctx, m.mediaKeyEnc, m.senderId, msgId);   // per-message cached
            if (env == null || !notEmpty(env.blurHash)) return false;
            Bitmap hb = ThumbHashPlaceholder.get(env.blurHash, 32, 32);
            if (hb == null) return false;
            p.thumbSource = hb;
            p.thumbUrl = "thumbhash:" + env.blurHash;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ── Self-contained thumbnail for the SENT reply (works for E2E media too) ─────────────

    private static final int EMBED_PX = 64;   // WhatsApp-like tiny quote thumb

    /**
     * Builds a tiny base64 JPEG of the quoted image/video so the reply quote in the bubble
     * (sender + receiver) renders without ever touching the (E2E-ciphertext) media url.
     * Blocking decode — call OFF the main thread. Returns null when no local source exists
     * (non-E2E media then keeps working through replyToMediaUrl).
     */
    @Nullable
    public static String buildThumbBase64(@NonNull Context ctx, @NonNull Message m) {
        try {
            if (!"image".equals(m.type) && !"video".equals(m.type)) return null;
            if (Boolean.TRUE.equals(m.deleted)) return null;
            final Preview p = describe(ctx, m);
            if (p.thumbSource == null) fillE2eBlurThumb(ctx, m, p);   // received E2E, not downloaded (we're off-main)
            final Object s = p.thumbSource;
            Bitmap src = null;
            if (s instanceof Bitmap) src = (Bitmap) s;
            else if (s instanceof File) src = decodeSmall(ctx, Uri.fromFile((File) s), "video".equals(m.type));
            else if (s instanceof Uri) src = decodeSmall(ctx, (Uri) s, "video".equals(m.type));
            if (src == null) return null;
            final int side = Math.min(src.getWidth(), src.getHeight());
            // v923: ONE crop+scale pass (was createBitmap + createScaledBitmap = two full copies)
            Bitmap out;
            if (side > EMBED_PX) {
                android.graphics.Matrix mx = new android.graphics.Matrix();
                float sc = EMBED_PX / (float) side;
                mx.setScale(sc, sc);
                out = Bitmap.createBitmap(src, (src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side, mx, true);
            } else {
                out = Bitmap.createBitmap(src, (src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            // v923: lossy WebP ~30% smaller than JPEG at same quality (smaller wire + E2E envelope); every Android decodes it
            out.compress(android.os.Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP, 50, bos);
            return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    @Nullable
    private static Bitmap decodeSmall(@NonNull Context ctx, @NonNull Uri uri, boolean video) {
        if (video) {
            android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
            try {
                r.setDataSource(ctx, uri);
                // v923: API27+ decodes the frame already scaled (no 4K full-frame bitmap just for a 64px thumb)
                Bitmap f = android.os.Build.VERSION.SDK_INT >= 27
                        ? r.getScaledFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, EMBED_PX * 2, EMBED_PX * 2)
                        : r.getFrameAtTime(0);
                if (f != null) return f;
            } catch (Throwable ignored) {
            } finally {
                try { r.release(); } catch (Throwable ignored) { }
            }
        }
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (java.io.InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                android.graphics.BitmapFactory.decodeStream(in, null, o);
            }
            int sample = 1;
            while (o.outWidth / (sample * 2) >= EMBED_PX * 2 && o.outHeight / (sample * 2) >= EMBED_PX * 2) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            try (java.io.InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                return android.graphics.BitmapFactory.decodeStream(in, null, o);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean notEmpty(@Nullable String s) { return s != null && !s.isEmpty(); }

    // v1483: thumb tile is a square of the (fixed) card height -> ReplyBarLayout.heightPx(ctx). The same size is
    // used for prefetch + load, so the arm-time prefetch is always an exact Glide memory-cache hit.

    public static void bind(@NonNull Context ctx, @NonNull View bar, @Nullable String senderName,
                            @NonNull Preview p, @Nullable String thumbUrl) {
        bind(ctx, bar, senderName, p, thumbUrl, 0);
    }

    // PERF: ColorStateList.valueOf allocates on every call; the reply bar only ever needs a handful of colours.
    private static final android.util.SparseArray<ColorStateList> TINT_CACHE = new android.util.SparseArray<>();

    private static ColorStateList tint(int color) {
        synchronized (TINT_CACHE) {
            ColorStateList c = TINT_CACHE.get(color);
            if (c == null) { c = ColorStateList.valueOf(color); TINT_CACHE.put(color, c); }
            return c;
        }
    }

    /**
     * v1484: the ONE place that colours the accent line + sender name (1:1, group, theme controller).
     * The skip-if-unchanged check reads the REAL current colour of the views instead of a private tag, so a
     * colour set by anyone else (theme change, direct setBackgroundColor) can never leave the binder thinking
     * "already that colour" and skipping the re-bind (stale accent after a theme switch).
     */
    public static void setAccent(@Nullable View accent, @Nullable TextView name, int color) {
        if (color == 0) return;
        if (accent != null) {
            final Drawable bg = accent.getBackground();
            if (!(bg instanceof ColorDrawable) || ((ColorDrawable) bg).getColor() != color) {
                accent.setBackgroundColor(color);   // allocates a ColorDrawable only when it really differs
            }
        }
        if (name != null && name.getCurrentTextColor() != color) name.setTextColor(color);
    }

    /** @param accentColor colour for the accent line + sender name; 0 = leave as is. */
    public static void bind(@NonNull Context ctx, @NonNull View bar, @Nullable String senderName,
                            @NonNull Preview p, @Nullable String thumbUrl, int accentColor) {
        final ReplyBarLayout rb = bar instanceof ReplyBarLayout ? (ReplyBarLayout) bar : null;
        TextView name = rb != null ? rb.nameView() : bar.findViewById(R.id.tv_reply_bar_name);
        TextView text = rb != null ? rb.textView() : bar.findViewById(R.id.tv_reply_bar_text);
        ImageView thumb = rb != null ? rb.thumbView() : bar.findViewById(R.id.iv_reply_bar_thumb);
        ImageButton close = rb != null ? rb.closeView() : bar.findViewById(R.id.btn_cancel_reply);
        View accent = rb != null ? rb.accentView() : bar.findViewById(R.id.view_reply_accent);

        if (name != null) setTextIfChanged(name, senderName != null ? senderName : "");
        setAccent(accent, name, accentColor);

        final int secondary = ContextCompat.getColor(ctx, R.color.text_secondary);
        if (text != null) {
            setTextIfChanged(text, clip(p.text));
            // v1483: type icon is the text's start compound drawable (was a separate ImageView + LinearLayout).
            // Typed messages (Photo / Audio 0:07 / file name ...) are one line next to the icon; plain text gets 2.
            if (p.iconRes != 0) {
                final long iconKey = ((long) p.iconRes << 32) | (secondary & 0xFFFFFFFFL);
                if (!Long.valueOf(iconKey).equals(text.getTag(R.id.reply_bar_icon_key))) {
                    final Drawable d = icon(ctx, p.iconRes, secondary);
                    text.setCompoundDrawablesRelative(d, null, null, null);
                    text.setTag(R.id.reply_bar_icon_key, d != null ? iconKey : null);
                }
            } else if (text.getTag(R.id.reply_bar_icon_key) != null) {
                text.setCompoundDrawablesRelative(null, null, null, null);
                text.setTag(R.id.reply_bar_icon_key, null);
            }
            final int lines = p.iconRes != 0 ? 1 : 2;
            if (text.getMaxLines() != lines) text.setMaxLines(lines);
        }

        final boolean hasUrl = thumb != null && thumbUrl != null && !thumbUrl.isEmpty();
        final boolean showThumb = thumb != null && (hasUrl || p.reserveThumb);
        if (thumb != null) {
            if (showThumb) {
                if (thumb.getVisibility() != View.VISIBLE) thumb.setVisibility(View.VISIBLE);
                if (hasUrl) {
                    // Same source re-bound (retarget / re-show) -> keep the decoded image, no flicker.
                    if (!thumbUrl.equals(thumb.getTag(R.id.iv_reply_bar_thumb))) {
                        thumb.setTag(R.id.iv_reply_bar_thumb, thumbUrl);
                        loadThumb(ctx, thumb, p, thumbUrl);
                    }
                } else if (thumb.getTag(R.id.iv_reply_bar_thumb) != null) {
                    // Tile reserved but nothing decodable yet (E2E, not downloaded): grey tile from the layout bg.
                    thumb.setTag(R.id.iv_reply_bar_thumb, null);
                    Glide.with(ctx).clear(thumb);
                    thumb.setImageDrawable(null);
                }
            } else {
                if (thumb.getTag(R.id.iv_reply_bar_thumb) != null || thumb.getVisibility() != View.GONE) {
                    thumb.setTag(R.id.iv_reply_bar_thumb, null);
                    Glide.with(ctx).clear(thumb);   // cancel any in-flight load from the previous reply
                    thumb.setImageDrawable(null);
                    thumb.setVisibility(View.GONE);
                }
            }
        }
        // (text column width / thumb / close-button positions are handled by ReplyBarLayout.onMeasure — no
        //  padding juggling here any more.)

        // Close button: translucent dark disc + white X when it sits over the thumbnail,
        // plain muted X otherwise.
        if (close != null) {
            // PERF: only restyle when the look actually changes (thumb <-> no thumb / colour change).
            final int closeKey = showThumb ? 1 : (secondary == 1 ? 2 : secondary);
            if (!Integer.valueOf(closeKey).equals(close.getTag(R.id.btn_cancel_reply))) {
                if (showThumb) {
                    close.setBackgroundResource(R.drawable.bg_chat_reply_close);
                    ImageViewCompat.setImageTintList(close, tint(0xFFFFFFFF));
                } else {
                    close.setBackground(null);
                    ImageViewCompat.setImageTintList(close, tint(secondary));
                }
                close.setTag(R.id.btn_cancel_reply, closeKey);
            }
        }
    }

    // v1483: tinted 16dp type icons are cached as ConstantStates (key = res + colour) — a retarget to another
    // message of the same type no longer inflates a vector drawable. Main-thread only.
    private static final java.util.HashMap<Long, Drawable.ConstantState> ICON_CACHE = new java.util.HashMap<>();
    private static final int ICON_DP = 16;

    @Nullable
    private static Drawable icon(@NonNull Context ctx, @DrawableRes int res, int color) {
        final long key = ((long) res << 32) | (color & 0xFFFFFFFFL);
        final int px = Math.round(ICON_DP * ctx.getResources().getDisplayMetrics().density);
        Drawable d;
        final Drawable.ConstantState cs = ICON_CACHE.get(key);
        if (cs != null) {
            d = cs.newDrawable(ctx.getResources()).mutate();
        } else {
            d = ContextCompat.getDrawable(ctx, res);
            if (d == null) return null;
            d = d.mutate();
            final Drawable.ConstantState made = d.getConstantState();
            if (made != null) ICON_CACHE.put(key, made);
        }
        d.setTint(color);
        d.setBounds(0, 0, px, px);
        return d;
    }

    /**
     * v820: decode the thumb at the size it is really drawn. Glide's default (no override) would wait
     * for the view's first layout, which never happens while the bar is still GONE during bind() —
     * so the decode would start a frame late, after the bar animation began. Instead the target is
     * computed here: exact width (64dp), and the real height once the view has been laid out, else
     * the 3-line maximum. Glide centerCrop at exactly that aspect -> the ImageView's own centerCrop
     * is a no-op or a <=1.3x scale, never a blurry upscale.
     */
    private static void loadThumb(@NonNull Context ctx, @NonNull ImageView thumb,
                                  @NonNull Preview p, @NonNull String thumbUrl) {
        // v1483: tile is a fixed square (card height) -> exact size known before the first layout; identical to prefetchThumb.
        final int w = ReplyBarLayout.heightPx(ctx);
        final int h = w;

        Drawable ph = null;
        if (p.thumbHash != null) {
            // Same (hash,32,32) key MessagePagingAdapter used for the bubble -> normally an L1 hit.
            Bitmap hb = ThumbHashPlaceholder.get(p.thumbHash, 32, 32);
            if (hb != null) ph = new BitmapDrawable(ctx.getResources(), hb);
        }
        if (ph == null) ph = new ColorDrawable(0x22808080);

        final Object src = (p.thumbSource != null && thumbUrl.equals(p.thumbUrl)) ? p.thumbSource : thumbUrl;
        RequestBuilder<Drawable> rb = Glide.with(ctx).load(src)
                .placeholder(ph).centerCrop().override(w, h).dontAnimate();
        // Local original gone / unreadable -> fall back to the plain remote url (non-E2E only).
        if (src != thumbUrl && p.thumbFallbackUrl != null) {
            rb = rb.error(Glide.with(ctx).load(p.thumbFallbackUrl)
                    .centerCrop().override(w, h).dontAnimate());
        }
        rb.into(thumb);
    }

    /**
     * v905: warm Glide's memory cache for the reply-bar thumb (same size / transform as loadThumb's
     * first load, so the later into() is a cache hit). Called when a swipe ARMS, off the release frame.
     */
    public static void prefetchThumb(@NonNull Context ctx, @Nullable Message m) {
        if (m == null) return;
        final Preview p = describe(ctx, m, -1);
        if (p.thumbUrl == null || p.thumbUrl.isEmpty()) return;
        final int w = ReplyBarLayout.heightPx(ctx);
        final int h = w;
        final Object src = p.thumbSource != null ? p.thumbSource : p.thumbUrl;
        Glide.with(ctx).load(src).centerCrop().override(w, h).dontAnimate().preload(w, h);
    }

    /** Reply preview shows max 3 lines — never hand the TextView more than this. */
    private static final int MAX_PREVIEW_CHARS = 240;

    @NonNull
    private static String clip(@Nullable String t) {
        if (t == null) return "";
        if (t.length() <= MAX_PREVIEW_CHARS) return t;
        return t.substring(0, MAX_PREVIEW_CHARS).trim() + "\u2026";
    }

    /** setText() always requests a layout; skip it when nothing changed (e.g. retarget same text). */
    private static void setTextIfChanged(@NonNull TextView tv, @NonNull CharSequence next) {
        CharSequence cur = tv.getText();
        if (cur != null && cur.length() == next.length() && TextUtils.equals(cur, next)) return;
        tv.setText(next);
    }

    private static String dur(@Nullable Long ms) {
        if (ms == null || ms <= 0) return "";
        long s = Math.max(0, Math.round(ms / 1000.0));
        return String.format(java.util.Locale.US, " (%d:%02d)", s / 60, s % 60);
    }
}
