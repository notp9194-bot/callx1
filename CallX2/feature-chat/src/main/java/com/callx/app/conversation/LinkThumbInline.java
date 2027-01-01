package com.callx.app.conversation;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Base64;
import android.util.LruCache;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.FutureTarget;
import com.callx.app.models.Message;
import com.callx.app.utils.LinkPreviewFetcher;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Sender-side link thumbnail. It travels inside Message#replyToThumbBase64 (unused on non-reply
 * messages), so it gets the same E2E encryption, Room column and decrypt path as the reply thumb.
 * Format: "lt1:<hash of link>:<base64 title>:<base64 description>:<base64 JPEG>". The hash drops a
 * stale preview after the text is edited. The domain is never sent: the receiver reads it from the
 * link itself, so a sender cannot label a link with someone else's domain.
 */
public final class LinkThumbInline {
    public static final String PREFIX = "lt1:";
    private static final int W = 360, H = 180;
    // Firebase rules cap replyToThumbBase64 at 16000 chars and encryption adds about a third,
    // so the plain value must stay well below that or the whole message write is rejected.
    private static final int MAX_CHARS = 9_500; // image only; title + description use < 1000 more
    private static final LruCache<String, String> READY = new LruCache<>(8); // imageUrl -> base64
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private LinkThumbInline() { }

    /** Call while composing, as soon as the preview is known. Never blocks the caller. */
    public static void prepare(Context ctx, String imageUrl) {
        if (imageUrl == null || imageUrl.isEmpty() || READY.get(imageUrl) != null) return;
        final Context app = ctx.getApplicationContext();
        IO.execute(() -> {
            if (READY.get(imageUrl) != null) return;
            FutureTarget<Bitmap> f = Glide.with(app).asBitmap().load(imageUrl)
                    .disallowHardwareConfig().centerCrop().submit(W, H);
            try {
                Bitmap bmp = f.get(8, TimeUnit.SECONDS);
                for (int quality = 65; quality >= 35; quality -= 10) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, quality, out);
                    String b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                    if (b64.length() <= MAX_CHARS) {
                        READY.put(imageUrl, b64);
                        break;
                    }
                }
            } catch (Exception ignored) {
                // no inline thumb: the receiver downloads the image as before
            } finally {
                Glide.with(app).clear(f);
            }
        });
    }

    /** Call on send. Does nothing for replies, or if the thumbnail is not ready yet. */
    public static void attach(Message m) {
        if (m == null || m.text == null || m.replyToThumbBase64 != null) return;
        if (m.replyToId != null && !m.replyToId.isEmpty()) return;
        if (!"text".equals(m.type)) return;
        String url = LinkPreviewFetcher.extractFirstUrl(m.text);
        if (url == null) return;
        LinkPreviewFetcher.Result r = LinkPreviewFetcher.peek(url);
        if (r == null || r.imageUrl == null) return;
        String img = READY.get(r.imageUrl);
        if (img == null || r.title == null || r.title.isEmpty()) return;
        m.replyToThumbBase64 = head(url) + enc(r.title, 120) + ":" + enc(r.description, 80) + ":" + img;
    }

    /** {title, description, base64 JPEG} for this link, or null (old message, still encrypted, edited link). */
    public static String[] parse(Message m, String url) {
        if (m == null || url == null) return null;
        String v = m.replyToThumbBase64;
        if (v == null || (m.replyToId != null && !m.replyToId.isEmpty())) return null;
        String head = head(url);
        if (!v.startsWith(head)) return null;
        String[] p = v.substring(head.length()).split(":", -1);
        if (p.length != 3 || p[2].isEmpty()) return null;
        try {
            return new String[] { dec(p[0]), dec(p[1]), p[2] };
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Domain shown on the card, taken from the link itself. */
    public static String domainOf(String url) {
        String host = android.net.Uri.parse(url).getHost();
        if (host == null) return "";
        host = host.toLowerCase(java.util.Locale.ROOT);
        if (host.startsWith("www.")) host = host.substring(4);
        else if (host.startsWith("m.")) host = host.substring(2);
        return host.equals("youtu.be") ? "youtube.com" : host;
    }

    private static String enc(String s, int max) {
        if (s == null) return "";
        if (s.length() > max) {
            if (Character.isHighSurrogate(s.charAt(max - 1))) max--;
            s = s.substring(0, max);
        }
        return Base64.encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static String dec(String s) {
        return new String(Base64.decode(s, Base64.NO_WRAP), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String head(String url) {
        return PREFIX + Integer.toHexString(url.hashCode()) + ":";
    }
}
