package com.callx.app.utils;

import android.content.Intent;

import com.callx.app.models.Message;

import org.json.JSONObject;

/**
 * Display meta that must travel with a forwarded media message so the receiving bubble has its final size and
 * placeholder from the FIRST frame (blank bubble + layout jump before v1044: only mediaUrl was forwarded).
 *
 * Plain (non-E2E) fields only. E2E-only data (key envelopes, local paths) is carried separately by ChatActivity
 * and consumed by {@link MediaForwardReEncryptor}.
 */
public final class ForwardMeta {

    private ForwardMeta() {}

    /** Single-message forward: puts the display extras onto the Intent that goes to ContactsActivity. */
    public static void putSingle(Intent i, Message m) {
        if (i == null || m == null) return;
        if (notEmpty(m.blurHash)) i.putExtra("forwardBlurHash", m.blurHash);
        if (m.mediaWidth != null && m.mediaHeight != null && m.mediaWidth > 0 && m.mediaHeight > 0) {
            i.putExtra("forwardMediaWidth", m.mediaWidth.intValue());
            i.putExtra("forwardMediaHeight", m.mediaHeight.intValue());
        }
        if (m.duration != null) i.putExtra("forwardDuration", m.duration.longValue());
        if (m.fileSize != null) i.putExtra("forwardFileSize", m.fileSize.longValue());
        if (notEmpty(m.inlineThumbB64)) i.putExtra("forwardInlineThumbB64", m.inlineThumbB64);
        if (notEmpty(m.thumbnailUrl) && !m.thumbnailUrl.startsWith("file://")) {
            i.putExtra("forwardThumbnailUrl", m.thumbnailUrl);
        }
    }

    /** Multi-select forward: one JSON per message (parallel to forwardTexts); "" when there is nothing extra. */
    public static String itemJson(Message m) {
        if (m == null || !notEmpty(m.mediaUrl)) return "";
        try {
            JSONObject o = new JSONObject();
            if (notEmpty(m.blurHash)) o.put("bh", m.blurHash);
            if (m.mediaWidth != null && m.mediaHeight != null && m.mediaWidth > 0 && m.mediaHeight > 0) {
                o.put("w", m.mediaWidth.intValue());
                o.put("h", m.mediaHeight.intValue());
            }
            if (m.duration != null) o.put("d", m.duration.longValue());
            if (m.fileSize != null) o.put("fs", m.fileSize.longValue());
            if (notEmpty(m.inlineThumbB64)) o.put("it", m.inlineThumbB64);
            if (notEmpty(m.thumbnailUrl) && !m.thumbnailUrl.startsWith("file://")) o.put("tu", m.thumbnailUrl);
            return o.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean isCard(String type) {
        return "contact".equals(type) || InviteShare.TYPE.equals(type);
    }

    /** Multi-select forward of a contact / channel / group card: these have no media URL. */
    public static String cardJson(Message m) {
        try {
            JSONObject o = new JSONObject();
            o.put("cn", m.contactName);
            o.put("cs", m.contactPhone);
            o.put("c2", m.contactPhone2);
            o.put("ci", m.contactPhotoUrl);
            return o.toString();   // null values are simply left out
        } catch (Exception e) {
            return "";
        }
    }

    /** Fills a forwarded card; returns the chat-list preview. */
    public static String applyCard(Message m, String type, String text, String json) {
        m.type = type;
        m.text = text;
        try {
            JSONObject o = new JSONObject(json);
            m.contactName = o.has("cn") ? o.getString("cn") : null;
            m.contactPhone = o.has("cs") ? o.getString("cs") : null;
            m.contactPhone2 = o.has("c2") ? o.getString("c2") : null;
            m.contactPhotoUrl = o.has("ci") ? o.getString("ci") : null;
        } catch (Exception ignored) { }
        return InviteShare.TYPE.equals(type) ? InviteShare.preview(text) : "📇 " + m.contactName;
    }

    /** Receiver (plain chat): applies the single-forward extras to the outgoing message. */
    public static void applyFromIntent(Message m, Intent i) {
        if (m == null || i == null) return;
        apply(m, i.getStringExtra("forwardBlurHash"),
                i.getIntExtra("forwardMediaWidth", 0), i.getIntExtra("forwardMediaHeight", 0),
                i.hasExtra("forwardDuration") ? Long.valueOf(i.getLongExtra("forwardDuration", 0L)) : null,
                i.hasExtra("forwardFileSize") ? Long.valueOf(i.getLongExtra("forwardFileSize", 0L)) : null,
                i.getStringExtra("forwardInlineThumbB64"), i.getStringExtra("forwardThumbnailUrl"));
    }

    /** Receiver (plain chat): applies one multi-select item JSON to the outgoing message. */
    public static void applyFromJson(Message m, String json) {
        if (m == null || json == null || json.isEmpty()) return;
        try {
            JSONObject o = new JSONObject(json);
            apply(m, o.optString("bh", null), o.optInt("w", 0), o.optInt("h", 0),
                    o.has("d") ? Long.valueOf(o.optLong("d")) : null,
                    o.has("fs") ? Long.valueOf(o.optLong("fs")) : null,
                    o.optString("it", null), o.optString("tu", null));
        } catch (Exception ignored) { }
    }

    private static void apply(Message m, String blurHash, int w, int h, Long duration, Long fileSize,
                              String inlineThumbB64, String thumbUrl) {
        if (notEmpty(blurHash)) m.blurHash = blurHash;
        if (w > 0 && h > 0) {
            m.mediaWidth = w;
            m.mediaHeight = h;
            m.mediaAspectRatio = (float) w / (float) h;
        }
        if (duration != null) m.duration = duration;
        if (fileSize != null) m.fileSize = fileSize;
        if (notEmpty(inlineThumbB64)) m.inlineThumbB64 = inlineThumbB64;
        if (notEmpty(thumbUrl)) m.thumbnailUrl = thumbUrl;
    }

    private static boolean notEmpty(String s) { return s != null && !s.isEmpty(); }
}
