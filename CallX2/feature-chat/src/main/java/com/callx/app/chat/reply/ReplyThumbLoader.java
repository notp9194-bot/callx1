package com.callx.app.chat.reply;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.chat.ui.ReplyPreviewBinder;
import com.callx.app.conversation.MessagePagingAdapter;
import com.callx.app.models.Message;
import com.callx.app.utils.AppBgExecutor;

/**
 * v1484 PERF: builds the embeddable base64 quote thumb of the active reply (image / video) LAZILY.
 *
 * Before, every swipe on an image/video queued a decode (+ possible E2E envelope decrypt) immediately,
 * competing with the reply-bar animation and Glide's own thumb decode - even when the user cancelled
 * the reply a second later. Now the build is started {@link #DELAY_MS} after the reply bar showed and
 * is cancelled by retarget / cancel. If the user sends before the timer fired, {@link #get} builds it
 * inline once (tiny 64px decode), so the E2E quote never loses its thumb.
 *
 * 1:1 + group share this class (was copy-pasted volatile fields + executor blocks in both activities).
 */
public final class ReplyThumbLoader {

    private static final long DELAY_MS = 300L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Context appCtx;

    private volatile Message current;      // message the pending / ready thumb belongs to
    private volatile String  thumbB64;
    private volatile String  thumbB64Id;
    private volatile Runnable pending;     // timer not fired yet (main thread writes)

    public ReplyThumbLoader(@NonNull Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    /** (Re)target: drops any previous result / timer, then builds ~300ms later off the main thread. */
    public void schedule(@NonNull final Message m) {
        cancel();
        current = m;
        final String id = idOf(m);
        final Runnable fire = new Runnable() {
            @Override public void run() {
                pending = null;
                AppBgExecutor.execute(() -> {
                    final String b = ReplyPreviewBinder.buildThumbBase64(appCtx, m);
                    if (current == m) { thumbB64Id = id; thumbB64 = b; }
                    MessagePagingAdapter.prewarmReplyThumb(b);   // sent bubble's first bind = sync pool hit
                });
            }
        };
        pending = fire;
        handler.postDelayed(fire, DELAY_MS);
    }

    /** Reply cancelled / sent / not image-video. */
    public void cancel() {
        final Runnable p = pending;
        if (p != null) handler.removeCallbacks(p);
        pending = null;
        current = null;
        thumbB64 = null;
        thumbB64Id = null;
    }

    /** Thumb for {@code replyToId} (null if none / not ready). Call on the main thread (send path). */
    @Nullable
    public String get(@Nullable String replyToId) {
        if (replyToId == null) return null;
        final Message m = current;
        final Runnable p = pending;
        if (p != null && m != null && replyToId.equals(idOf(m))) {
            // Sent before the delayed build ran: do the (tiny) build now instead of dropping the E2E quote thumb.
            handler.removeCallbacks(p);
            pending = null;
            String b = null;
            try { b = ReplyPreviewBinder.buildThumbBase64(appCtx, m); } catch (Throwable ignored) { }
            thumbB64Id = replyToId;
            thumbB64 = b;
            return b;
        }
        final String b = thumbB64;
        return (b != null && replyToId.equals(thumbB64Id)) ? b : null;
    }

    /** Same id order as ReplyDataMapper.resolveId (id, then messageId). */
    @Nullable
    private static String idOf(@NonNull Message m) {
        return (m.id != null && !m.id.isEmpty()) ? m.id : m.messageId;
    }
}
