package com.callx.app.conversation;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaPlayer;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.paging.PagingDataAdapter;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.bumptech.glide.Priority;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.resource.bitmap.Downsampler;
import com.bumptech.glide.request.RequestOptions;
import com.callx.app.chat.R;

import com.callx.app.models.Message;
import com.callx.app.audio.GlobalVoicePlaybackManager;
import com.callx.app.utils.FileUtils;
import com.callx.app.utils.MediaCache;
import com.callx.app.utils.MediaAutoDownloadPolicy;
import com.callx.app.utils.MediaSaveHelper;
import com.callx.app.utils.ThumbHashPlaceholder;
import com.callx.app.conversation.controllers.MediaDownloadQueue;

import java.text.SimpleDateFormat;
import java.util.Locale;
import com.callx.app.utils.LinkPreviewFetcher;

/**
 * MessagePagingAdapter — Paging 3 PagingDataAdapter for chat messages.
 *
 * Drop-in replacement for MessageAdapter when loading messages from Room DB
 * via Pager3 + PagingSource. Supports sent/received layout types, text,
 * image, audio, file, and video message rendering identical to MessageAdapter.
 *
 * Usage in ChatActivity:
 *   MessagePagingAdapter pagingAdapter = new MessagePagingAdapter(uid, false);
 *   binding.rvMessages.setAdapter(pagingAdapter);
 *   viewModel.getPagedMessages(chatId).observe(this, pagingAdapter::submitData);
 */
public class MessagePagingAdapter
        extends PagingDataAdapter<Message, MessagePagingAdapter.VH>
        implements com.callx.app.utils.MediaViewerRectProvider.Provider {
    // Reusable CustomTarget slots. A RecyclerView row can be rebound many
    // times during a fling; allocating a new target for every cache miss
    // leaves the old decode/network request alive until Glide finishes it.
    // Slots are owned by the holder, cancelled before re-arming, and cancelled
    // again when the holder enters the recycled pool.
    private static final int TARGET_STATUS_SEEN       = 0;
    private static final int TARGET_REEL_SEEN         = 1;
    private static final int TARGET_CANVAS_PRIMARY    = 2;
    private static final int TARGET_CANVAS_SEEN       = 3;
    private static final int TARGET_REEL_THUMB        = 4;
    private static final int TARGET_REEL_AVATAR       = 5;
    private static final int TARGET_AUTO_IMAGE        = 6;
    private static final int TARGET_REPLY             = 7;
    private static final int TARGET_MEDIA_GRID_BASE   = 8;
    private static final int TARGET_GROUP_DOWNLOAD_BASE = 17;
    private static final int TARGET_SLOT_COUNT        = 26;

    private interface BitmapReadyCallback {
        void onReady(@NonNull Bitmap resource);
    }

    private interface BitmapClearedCallback {
        void onCleared();
    }

    private java.util.function.Consumer<com.callx.app.models.Message> seenByClickListener;
    private java.util.Map<String, String> memberPhotos;

    // ── Read-more / Read-less expanded-state tracker ─────────────────────
    // Keeps expand state here (in the adapter) rather than in the canvas
    // view, so RecyclerView recycling never loses a user's "Read more" tap.
    private final java.util.Set<String> expandedMessageIds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    // ── TELEGRAM-STYLE SCROLL OPTIMIZATION ────────────────────────────────
    // Track RecyclerView scroll state to defer expensive binds during fling.
    // During scroll: skip full text linkification, skip Glide overrides, defer reactions
    // On idle: fully bind everything with polish
    private volatile int recyclerViewScrollState = RecyclerView.SCROLL_STATE_IDLE;
    
    // Set by ChatActivity's OnScrollListener — used here to optimize bind time
    public void setRecyclerViewScrollState(int state) {
        this.recyclerViewScrollState = state;
    }

    // ── TELEGRAM-STYLE "SEND" ANIMATION — single-spring, multi-property ──
    // The bulk-load ItemAnimator in ChatActivity is intentionally instant
    // (0ms) for performance during history/pagination loads — see the
    // WHATSAPP-STYLE FIX comment on rvMessages' ItemAnimator. We don't touch
    // that. Instead, the one bubble WE just sent gets a one-shot physics
    // rise+fade applied directly on bind, driven by the message id that
    // ChatActivity.pushMessage() stashes here right after the id is minted.
    // Single-shot: consumed (nulled) the instant it matches, so scrolling
    // the same holder off/on screen later never re-triggers it, and it
    // never fires for incoming/forwarded/history items.
    //
    // ADVANCED: driven by ONE SpringAnimation over an abstract 0→1 progress
    // value (FloatValueHolder), not one spring per property. Each
    // SpringAnimation is its own Choreographer frame-callback registration,
    // so 4 independent springs (translationY/scaleX/scaleY/alpha) means the
    // animation subsystem does 4x the per-frame bookkeeping for one visual
    // effect. Collapsing to a single physics simulation — with translationY,
    // scale, and alpha all derived from the same progress value inside one
    // update listener — cuts that to 1x while looking identical (alpha is
    // clamped to [0,1] so it doesn't inherit the small bounce-overshoot
    // that gives translationY/scale their "pop"). SpringForce holds no
    // per-animation mutable state (its physics coefficients are a pure
    // function of stiffness/damping/finalPosition), so one config instance
    // is safely reused for every send. androidx.dynamicanimation is already
    // a feature-chat dependency (used by feature-reels too) — no new deps.
    private volatile String pendingSendAnimMessageId;

    private static final androidx.dynamicanimation.animation.SpringForce SEND_ANIM_FORCE =
            new androidx.dynamicanimation.animation.SpringForce(1f)
                    .setStiffness(1200f)
                    .setDampingRatio(androidx.dynamicanimation.animation.SpringForce.DAMPING_RATIO_LOW_BOUNCY);

    /** Called by ChatActivity right after an outgoing message's id is set. */
    public void markMessageForSendAnimation(String messageId) {
        this.pendingSendAnimMessageId = messageId;
    }

    /**
     * Cancels any in-flight send-in spring on this holder and snaps its
     * itemView back to a clean identity transform. MUST be called before
     * reusing a holder for a different message (onViewRecycled) and is also
     * the fast no-op path taken on every ordinary bind so a holder that was
     * mid-bounce can never bleed its transform onto unrelated content.
     */
    private void cancelSendAnim(VH h) {
        if (h.sendSpringProgress != null) {
            h.sendSpringProgress.cancel(); // triggers the end listener synchronously -> restores layer type
            h.sendSpringProgress = null;
        }
    }

    private void resetSendAnimState(VH h) {
        cancelSendAnim(h);
        View v = h.itemView;
        // Cheap float compares — skips the (rare) write + invalidate when
        // already clean, which is the case for ~every bind that isn't the
        // one just-sent bubble.
        if (v.getAlpha()        != 1f) v.setAlpha(1f);
        if (v.getScaleX()       != 1f) v.setScaleX(1f);
        if (v.getScaleY()       != 1f) v.setScaleY(1f);
        if (v.getTranslationY() != 0f) v.setTranslationY(0f);
        if (v.getLayerType()    != View.LAYER_TYPE_NONE) v.setLayerType(View.LAYER_TYPE_NONE, null);
    }

    private void playSendInAnimation(VH h) {
        final View v = h.itemView;
        cancelSendAnim(h);

        // Respect the OS-level "remove animations" accessibility/dev-option
        // setting — DynamicAnimation springs are real-time physics and do
        // NOT auto-respect ValueAnimator's duration-scale the way a normal
        // ObjectAnimator does, so this has to be checked explicitly. Also
        // skip while the list is actively being flung: stacking a physics
        // animation on top of an in-progress fling is pure added GPU work
        // that can only cost frames, never add polish, since the item is
        // about to be scrolled past anyway.
        boolean animsEnabled = android.animation.ValueAnimator.areAnimatorsEnabled();
        if (!animsEnabled || recyclerViewScrollState != RecyclerView.SCROLL_STATE_IDLE) {
            v.setAlpha(1f); v.setScaleX(1f); v.setScaleY(1f); v.setTranslationY(0f);
            return;
        }

        final float density = v.getResources().getDisplayMetrics().density;
        final float riseDistancePx = 40f * density; // rises from ~where the compose bar sits

        // Cache the row as a GPU texture for the transform's lifetime so
        // every physics frame is a cheap composited blit instead of a full
        // re-draw of the canvas-rendered bubble (text layout/paint/shadow).
        // Mirrors the same trick bindCanvasMessage() already uses on
        // canvasView during scroll — released back to LAYER_TYPE_NONE the
        // instant the spring settles so an idle row never keeps a GPU
        // texture pinned in the RecycledViewPool.
        v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        v.setAlpha(0f);
        v.setScaleX(0.9f);
        v.setScaleY(0.9f);
        v.setTranslationY(riseDistancePx);

        androidx.dynamicanimation.animation.FloatValueHolder progress =
                new androidx.dynamicanimation.animation.FloatValueHolder(0f);

        h.sendSpringProgress = new androidx.dynamicanimation.animation.SpringAnimation(progress)
                .setSpring(SEND_ANIM_FORCE)
                .setStartVelocity(3.2f) // "flicked up" momentum from the Send tap (progress-units/sec, not px/sec)
                .addUpdateListener((animation, value, velocity) -> {
                    // value oscillates slightly past 1 near the end (the
                    // LOW_BOUNCY damping ratio) — that overshoot is exactly
                    // what gives translationY/scale their single "pop"
                    // rather than a dead-stop. Alpha is clamped since going
                    // past full/zero opacity would be visually invalid.
                    v.setTranslationY((1f - value) * riseDistancePx);
                    float scale = 0.9f + 0.1f * value;
                    v.setScaleX(scale);
                    v.setScaleY(scale);
                    v.setAlpha(Math.max(0f, Math.min(1f, value)));
                })
                .addEndListener((animation, canceled, value, velocity) -> {
                    if (v.getLayerType() != View.LAYER_TYPE_NONE) {
                        v.setLayerType(View.LAYER_TYPE_NONE, null);
                    }
                });
        h.sendSpringProgress.start();
    }

    /**
     * PERF v890: keeps the toggled bubble visually pinned (WhatsApp-style) in the SAME frame as
     * its re-layout. Captures the item's top now; a one-shot pre-draw listener (runs right after
     * the layout pass that re-measures the bubble, before it is drawn) compensates any shift with
     * a plain scrollBy — no post(), no scrollToPositionWithOffset(), no second layout pass.
     */
    void anchorAfterReadMoreToggle(VH h) {
        final View item = h.itemView;
        if (!(item.getParent() instanceof RecyclerView)) return;
        final RecyclerView rv = (RecyclerView) item.getParent();
        final int savedTop = item.getTop();
        // v892: let the LayoutManager keep the item's top in the SAME layout pass the bubble's requestLayout()
        // already schedules (was: PreDraw -> scrollBy() = a second layout/fill pass after the toggle).
        final int pos = h.getBindingAdapterPosition();
        final RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (pos != RecyclerView.NO_POSITION && lm instanceof androidx.recyclerview.widget.LinearLayoutManager) {
            final androidx.recyclerview.widget.LinearLayoutManager llm =
                    (androidx.recyclerview.widget.LinearLayoutManager) lm;
            if (!llm.getReverseLayout() && llm.getOrientation() == androidx.recyclerview.widget.LinearLayoutManager.VERTICAL) {
                llm.scrollToPositionWithOffset(pos, savedTop - rv.getPaddingTop());
                return;
            }
        }
        final android.view.ViewTreeObserver vto = rv.getViewTreeObserver();
        if (!vto.isAlive()) return;
        vto.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                android.view.ViewTreeObserver o = rv.getViewTreeObserver();
                if (o.isAlive()) o.removeOnPreDrawListener(this);
                if (rv.isComputingLayout() || item.getParent() != rv) return true;
                int delta = item.getTop() - savedTop;
                if (delta != 0) rv.scrollBy(0, delta);
                return true;
            }
        });
        rv.invalidate();
    }

    /**
     * Wires the "Read more / Read less" expand toggle for a bound holder —
     * shared by the plain-text bubble AND the image/video/media-group
     * caption paths, since MessageBubbleCanvasView's canvas rendering
     * reuses the same hasLongText/isTextExpanded machinery for all of
     * them (see MessageBubbleCanvasView.drawReadMoreStrip()). Same
     * scroll-anchor behaviour as the original text-only wiring: the
     * item's on-screen top edge is preserved across the resulting
     * notifyItemChanged() so expanding/collapsing a long caption doesn't
     * jump the list.
     */
    private void wireCaptionReadMore(VH h,
            com.callx.app.conversation.canvas.MessageBubbleCanvasView cv, String msgId) {
        cv.setTextExpanded(expandedMessageIds.contains(msgId));
        // v425 PERF: this used to allocate a brand-new capturing lambda on
        // EVERY image/caption/album bind (every visible row on chat open and
        // on every scroll rebind). The listener is now built ONCE per VH and
        // reads the message id + owning adapter at CLICK time (taps are rare,
        // binds are per-frame) — same pattern as the per-VH voice-badge
        // listener in onCreateViewHolder. It deliberately does not capture
        // `this`: the adapter is read from h.canvasListenerOwner so a pooled
        // holder reused by a different chat's adapter (shared RecycledViewPool)
        // never fires the previous chat's callback.
        h.readMoreMsgId = msgId;
        if (h.readMoreListenerCached == null) {
            h.readMoreListenerCached = nowExpanded -> {
                final MessagePagingAdapter ad = h.canvasListenerOwner;
                if (ad == null) return;
                final String id = h.readMoreMsgId;
                if (nowExpanded) ad.expandedMessageIds.add(id);
                else             ad.expandedMessageIds.remove(id);

                // PERF v890: NO notifyItemChanged() here. The bubble already flipped its own
                // expanded state and requested a re-measure/re-record (same holder, one
                // measure + one record). notifyItemChanged() used to force a full adapter
                // re-bind AND (payload-less) a second ViewHolder + 250ms change cross-fade.
                ad.anchorAfterReadMoreToggle(h);
            };
        }
        cv.setReadMoreListener(h.readMoreListenerCached);
    }


    // CONFIRMED (user asked to verify): PagingDataAdapter(DiffUtil.ItemCallback)
    // below is called with no explicit dispatcher args, which means it uses
    // Paging3's defaults — Dispatchers.Main.immediate for applying the diff
    // to the adapter, and Dispatchers.Default (a background thread pool) for
    // COMPUTING the diff itself. DiffUtil.calculateDiff() never runs on the
    // main thread here; only the final notifyItem*() calls do, which is the
    // correct/required behavior. No change needed.

    /**
     * True for a message rendered as a plain canvas text bubble: type text (or
     * null), not deleted, not view-once. Only these take the FLAG_TEXT
     * fast path; everything else keeps the full rebind on a text change.
     */
    static boolean isPlainTextBody(@NonNull Message m) {
        final String t = m.type != null ? m.type : "text";
        return "text".equals(t)
                && !Boolean.TRUE.equals(m.deleted)
                && !Boolean.TRUE.equals(m.viewOnce);
    }

    // ── DiffUtil — required by PagingDataAdapter ──────────────────
    private static final DiffUtil.ItemCallback<Message> DIFF =
        new DiffUtil.ItemCallback<Message>() {
            @Override
            public boolean areItemsTheSame(@NonNull Message a, @NonNull Message b) {
                return a.messageId != null && a.messageId.equals(b.messageId);
            }

            @Override
            public boolean areContentsTheSame(@NonNull Message a, @NonNull Message b) {
                // PERF: same instance (cached date-separator rows, unchanged mapped models) -> nothing to compare.
                if (a == b) return true;
                // Date separator rows: identity is the day (messageId); only the label can differ.
                if (a.sepDayKey != Long.MIN_VALUE && b.sepDayKey != Long.MIN_VALUE) {
                    return java.util.Objects.equals(a.text, b.text);
                }
                // TELEGRAM+WHATSAPP HYBRID: Only compare CRITICAL fields.
                // Removed: deliveredAt, readAt, pinned, broadcast, forwardedFrom, expiresAt
                // These trigger full reblind but aren't shown during normal scroll.
                // They're caught by getChangePayload() if needed later.
                // Result: 19→6 field comparisons = 3x faster on 1000-message lists
                // v973: a deleted (non view-once) tombstone renders only a fixed placeholder + time, so tick/
                // reaction/poll/thumbnail/status churn on it must never trigger a rebind or re-record.
                if (Boolean.TRUE.equals(a.deleted) && Boolean.TRUE.equals(b.deleted)
                        && !Boolean.TRUE.equals(a.viewOnce) && !Boolean.TRUE.equals(b.viewOnce)) {
                    return a.messageId.equals(b.messageId)
                            && longEquals(a.timestamp, b.timestamp)
                            && boolEquals(a.edited, b.edited);
                }
                boolean same = a.messageId.equals(b.messageId)
                    && safeEquals(a.text, b.text)           // Content changed
                    && safeEquals(a.type, b.type)           // Type changed (e.g. call_entry)
                    && safeEquals(a.status, b.status)       // Read/delivered ticks
                    // v876: a media bubble's preview/size can arrive AFTER the first bind (sender's local
                    // first-frame, late inline poster, late dimensions). Without these, Room updated the row
                    // but DiffUtil said "same" (or status-only partial bind) -> thumbnail only showed after reopen.
                    && safeEquals(a.thumbnailUrl, b.thumbnailUrl)
                    && intEquals(a.mediaWidth, b.mediaWidth)
                    && intEquals(a.mediaHeight, b.mediaHeight)
                    && safeEquals(a.mediaUrl, b.mediaUrl)           // v877: upload finished -> FLAG_MEDIA_READY
                    && longEquals(a.timestamp, b.timestamp)
                    && boolEquals(a.edited, b.edited)
                    && boolEquals(a.deleted, b.deleted)             // view-once/delete tombstone flip
                    && safeEquals(a.viewOnceState, b.viewOnceState) // sent/opened/expired/revoked label
                    && longEquals(a.openedAt, b.openedAt)           // sender's "Opened · time"
                    && reactionsEqual(a.reactions, b.reactions)     // Emoji reactions
                    && pollVotesEqual(a.pollVotes, b.pollVotes)     // Poll updates
                    && safeEquals(asStr(a.pollClosed), asStr(b.pollClosed));
                // DEBUG (temporary): if this is STILL flagging unchanged
                // messages as "different" on a plain send, this log proves
                // it directly — with exactly which field tripped it.
                if (!same) {
                    com.callx.app.debug.DebugLogBuffer.d("ChatPagingDebug", "areContentsTheSame=FALSE id=" + a.messageId
                            + " text=" + safeEquals(a.text, b.text)
                            + " type=" + safeEquals(a.type, b.type)
                            + " status=" + safeEquals(a.status, b.status)
                            + " ts=" + longEquals(a.timestamp, b.timestamp)
                            + " edited=" + boolEquals(a.edited, b.edited)
                            + " reactions=" + reactionsEqual(a.reactions, b.reactions)
                            + " pollVotes=" + pollVotesEqual(a.pollVotes, b.pollVotes)
                            + " pollClosed=" + safeEquals(asStr(a.pollClosed), asStr(b.pollClosed)));
                }
                return same;
            }

            private String asStr(Boolean b) { return b == null ? "null" : b.toString(); }
            private String asStr(Long l) { return l == null ? "null" : l.toString(); }

            // BUG FIX: timestamp/edited are boxed Long/Boolean. Every Paging
            // refresh (triggered by reanchorPagingToBottom() on EVERY send —
            // see ChatActivity#severPagingIfAtBottom) re-queries Room and maps
            // fresh MessageEntity → Message objects for every currently-loaded
            // row, including ones nothing changed for. Those fresh objects get
            // brand-new Long instances for timestamp — epoch-millis values are
            // always outside Java's Long autobox cache (-128..127), so the old
            // `a.timestamp == b.timestamp` reference comparison was FALSE for
            // literally every message, every single refresh, even when the
            // value was numerically identical. That made areContentsTheSame()
            // (and getChangePayload()'s structuralSame check, same bug) report
            // "changed" for every visible row on every send — forcing a full
            // rebind (Glide reload included) of every message, not just the
            // new one. That's the "images above flicker/rebuild after sending"
            // bug. Value-based equals() fixes it for both fields.
            private boolean longEquals(Long x, Long y) {
                if (x == null && y == null) return true;
                if (x == null || y == null) return false;
                return x.longValue() == y.longValue();
            }

            private boolean intEquals(Integer x, Integer y) {
                if (x == null && y == null) return true;
                if (x == null || y == null) return false;
                return x.intValue() == y.intValue();
            }

            private boolean boolEquals(Boolean x, Boolean y) {
                if (x == null && y == null) return true;
                if (x == null || y == null) return false;
                return x.booleanValue() == y.booleanValue();
            }

            private boolean pollVotesEqual(java.util.Map<String, java.util.List<Integer>> x,
                                            java.util.Map<String, java.util.List<Integer>> y) {
                if (x == null && y == null) return true;
                if (x == null || y == null) return false;
                return x.equals(y);
            }

            private boolean safeEquals(String x, String y) {
                if (x == null && y == null) return true;
                if (x == null || y == null) return false;
                return x.equals(y);
            }

            private boolean reactionsEqual(java.util.Map<String, String> x,
                                            java.util.Map<String, String> y) {
                return sameReactionMaps(x, y);   // v1228: null == empty (snapshot rows carry null, Room rows an empty map)
            }

            @Override
            public Object getChangePayload(@NonNull Message a, @NonNull Message b) {
                // Structural fields (type/timestamp/messageId/media) never get
                // a fast path — if any of these differ it's a genuinely
                // different-looking bubble, so fall through to a full rebind.
                // The plain-text body is the one exception: a text-only change
                // on a plain canvas text bubble (an edit, or a decrypt
                // self-heal) gets FLAG_TEXT -> bindTextOnly().
                boolean structuralSame =
                        safeEquals(a.type, b.type) &&
                        // v876: preview/size change => never a status-only fast path (null -> full rebind)
                        safeEquals(a.thumbnailUrl, b.thumbnailUrl) &&
                        intEquals(a.mediaWidth, b.mediaWidth) &&
                        intEquals(a.mediaHeight, b.mediaHeight) &&
                        longEquals(a.timestamp, b.timestamp) &&
                        boolEquals(a.deleted, b.deleted) &&
                        safeEquals(a.viewOnceState, b.viewOnceState) &&
                        longEquals(a.openedAt, b.openedAt);
                if (!structuralSame) return null; // null → full rebind
                final boolean textChanged = !safeEquals(a.text, b.text);
                if (textChanged && !isPlainTextBody(b)) return null; // non-text/deleted/view-once: full rebind

                // PERF: bit-flag combine — check each of the 4 fast-path
                // fields independently instead of mutually-exclusive "only X
                // changed" branches, so e.g. status+reactions changing in
                // the same diff pass still gets ONE combined fast-path
                // payload instead of falling through to a full rebind.
                int flags = 0;
                if (textChanged)                                   flags |= FLAG_TEXT;
                if (!safeEquals(a.status, b.status))               flags |= FLAG_STATUS;
                if (!reactionsEqual(a.reactions, b.reactions))     flags |= FLAG_REACTIONS;
                if (!pollVotesEqual(a.pollVotes, b.pollVotes))     flags |= FLAG_POLL;
                if (!boolEquals(a.edited, b.edited))               flags |= FLAG_EDITED;
                if (!safeEquals(a.mediaUrl, b.mediaUrl))           flags |= FLAG_MEDIA_READY;

                // No recognized fast-path field actually changed (e.g. a
                // field outside the DIFF's areContentsTheSame() 6-field set
                // that we don't have a partial-bind path for) — full rebind.
                if (flags == 0) return null;

                return flags; // single combined payload, autoboxed to Integer
            }
        };

    // ── View types ────────────────────────────────────────────────
    // WhatsApp-style manual image download — URLs currently being fetched
    // via the download pill, so a rebind mid-download (scroll away/back)
    // doesn't kick off a second parallel download for the same message.
    private final java.util.Set<String> downloadingMediaUrls = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private static final int TYPE_SENT        = 1;
    private static final int TYPE_RECEIVED    = 2;
    private static final int TYPE_STATUS_SEEN = 3;
    private static final int TYPE_REEL_SEEN   = 4;
    private static final int TYPE_CALL_ENTRY  = 5;
    /** reel_seen row that belongs to THIS viewer's own "watched X's reel"
     *  event — must render as nothing (0x0), since only the reel OWNER
     *  should ever see the bubble. See getItemViewType() below. */
    private static final int TYPE_HIDDEN         = 6;
    /** Standalone date separator chip — injected by insertSeparators() in ChatActivity.
     *  Stored as a synthetic Message with type="date_separator"; text holds the label. */
    private static final int TYPE_DATE_SEPARATOR   = 7;
    // v1372: TYPE_VIEW_ONCE_* (8/9/10) removed — view-once rows are canvas-rendered (TYPE_CANVAS_*) only.
    /**
     * Phase 1 Canvas rendering (see conversation.canvas.MessageBubbleCanvasView).
     * Used ONLY for messages isCanvasEligible() accepts — plain text (any
     * sent/received), a single sent image, or a sent media group, with or
     * without reactions/pinned-state/group-sender-name, but no
     * forward-label/edited-label/broadcast. Everything else still uses
     * TYPE_SENT/TYPE_RECEIVED + item_message_sent/received.xml as before.
     */
    private static final int TYPE_CANVAS_SENT     = 11;
    private static final int TYPE_CANVAS_RECEIVED = 12;

    static final String PAYLOAD_VIEW_ONCE  = "view_once_state";

    // ── PERF: bit-flag combined payload for status/reactions/poll/edited ──
    // These 4 used to be mutually-exclusive String payloads — getChangePayload()
    // checked "ONLY status changed", "ONLY reactions changed", etc. one at a
    // time, so if e.g. status AND reactions changed in the same diff pass
    // (e.g. a delivered→read tick flip that arrived in the same Firestore
    // snapshot as a new emoji reaction), none of the "only X" checks matched
    // and it silently fell through to `return null` — a full rebind (Glide
    // reload, Linkify, bubble redraw) just to update two small views.
    //
    // Now each of the 4 is a single bit; getChangePayload() ORs together
    // every field that actually changed and returns one Integer. A single
    // onBindViewHolder(payloads) branch below reads the bitmask and runs
    // only the fast-path binds for the bits that are set — still zero full
    // rebinds, even when multiple of these fields change at once.
    //
    // notifyItemChanged(i, PAYLOAD_REACTIONS) call sites (e.g. the reactions-
    // only manual trigger below) keep working unchanged: a lone flag is
    // just a 1-bit mask, handled the same way as a combined one.
    static final int FLAG_STATUS     = 1 << 0;
    static final int FLAG_REACTIONS  = 1 << 1;
    static final int FLAG_POLL       = 1 << 2;
    static final int FLAG_EDITED     = 1 << 3;
    /** v877: a SENT media row got its mediaUrl (upload finished) — clear the upload gate only (live, no rebind). */
    static final int FLAG_MEDIA_READY = 1 << 4;
    /** Plain-text body (and its footer/edited label/link preview) changed — a text-only rebind, no Glide/reply/reaction work. */
    static final int FLAG_TEXT = 1 << 5;

    // Kept as Integer constants (not String) so existing call sites that pass
    // e.g. PAYLOAD_REACTIONS directly to notifyItemChanged(...) still compile
    // and behave identically — just a 1-bit mask instead of a String key.
    static final Integer PAYLOAD_STATUS     = FLAG_STATUS;
    static final Integer PAYLOAD_REACTIONS  = FLAG_REACTIONS;
    static final Integer PAYLOAD_POLL       = FLAG_POLL;
    static final Integer PAYLOAD_EDITED     = FLAG_EDITED;
    static final Integer PAYLOAD_TEXT       = FLAG_TEXT;
    /** Sent message's readBy map changed — update the "Seen by X" strip only. */
    public static final String PAYLOAD_READ_BY = "read_by";
    // PERF: search-query-only change (user typed/cleared a character in
    // the search bar). Old code called notifyDataSetChanged() on every
    // keystroke, which rebinds EVERY visible row from scratch — Glide
    // reload, Linkify, full canvas re-measure, the works — just to redraw
    // a yellow highlight. This payload skips straight to
    // bindSearchHighlightOnly(), which for the common Canvas-rendered case
    // is just cv.setSearchHighlight() + invalidate(), no rebind at all.
    static final String PAYLOAD_SEARCH     = "search";

    // PERF (group sender decoration): the sender NAME (shown on the first
    // bubble of a sender run) and the 20dp AVATAR (shown on the last) are
    // decided by a row's NEIGHBORS and by the live groupMemberPhotos map —
    // neither is part of the Message row itself, so DIFF above can't see
    // them change (a neighbor being inserted/removed leaves the row's own
    // content "the same"). This targeted payload is the equivalent fast
    // path: bindGroupSenderOnly() re-evaluates name + avatar for just that
    // row — no text/media/reply rebind, no Glide reload of the bubble's
    // other content. Fired by onMemberPhotosChanged() (photo arrived /
    // changed) and by the AdapterDataObserver (neighbor inserted/removed).
    static final String PAYLOAD_GROUP_SENDER = "group_sender";
    /** v1130: a member's NAME changed — re-sets only the name row (no avatar / tail / spacing work). */
    static final String PAYLOAD_GROUP_LABEL = "group_label";
    /** Neighbor above changed -> re-evaluate only this row's bubble tail (no re-measure). */
    static final String PAYLOAD_BUBBLE_TAIL = "bubble_tail";

    // PERF: RGB_565 for thumbnail-sized images — half the memory of ARGB_8888.
    // Thumbnails (avatars, video covers, reply previews, status/reel chips) have
    // no alpha channel, so the extra byte per pixel in ARGB_8888 is pure waste.
    // Full-size image loads (720×720) keep ARGB_8888 for quality.
    //
    // PERF (hardware bitmaps, one step past RGB_565 — matches MediaViewer's
    // GalleryPagerAdapter fix): ALLOW_HARDWARE_CONFIG lets Glide hand back a
    // GPU-backed HARDWARE Bitmap (API 26+) for these thumbnails instead of a
    // Java-heap one — during a fast chat scroll this is many small bubble
    // thumbnails binding per second, so skipping the heap allocation +
    // CPU-to-GPU upload per bubble adds up. Safe here: these bubble
    // thumbnails are only ever drawn (ImageView/Canvas draw), never read
    // back pixel-by-pixel, so Glide can use hardware config wherever the
    // device/API supports it and falls back to RGB_565 automatically
    // elsewhere (pre-O, or the rare transformation that needs software
    // pixels).
    private static final RequestOptions THUMB_RGB565 = new RequestOptions()
            .format(DecodeFormat.PREFER_RGB_565)
            .set(Downsampler.ALLOW_HARDWARE_CONFIG, true)
            .diskCacheStrategy(DiskCacheStrategy.ALL);

    // Corner radius for the swipe-reply media thumbnail (iv_reply_thumb).
    // PERF (ultra): rounding is done via ViewOutlineProvider/clipToOutline,
    // set ONCE per pooled ViewHolder in VH's constructor — not a Glide
    // RoundedCorners bitmap transform recomputed on every bind/rebind/scroll.
    // This avoids an extra bitmap allocation + draw per load, and lets the
    // thumbnail share Glide's plain centerCrop() memory/disk cache entry
    // with other centerCrop thumbnails (video/link/reel) instead of a
    // separate transformed-bitmap cache key per corner radius.
    private static final float REPLY_THUMB_CORNER_DP = 8f;
    private static volatile float sReplyThumbCornerPx = -1f;
    private static final ViewOutlineProvider REPLY_THUMB_OUTLINE = new ViewOutlineProvider() {
        @Override
        public void getOutline(View view, android.graphics.Outline outline) {
            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), sReplyThumbCornerPx);
        }
    };

    // ── PERF ADV: Shared avatar bitmap LruCache ───────────────────────────
    // In group chats the same sender photo URL appears for every message from
    // that person.  Without this cache every cell makes a separate Glide
    // decode of the same URL; with it the first decode is stored here and
    // every subsequent cell delivers the result instantly via setX(poolHit)
    // with zero network/disk/decode overhead.
    // Sized to 60 entries — avatar bitmaps are small (96×96 circle-cropped,
    // ~36 KiB each at RGB_565) so all 60 together cost < 2 MB RAM, far less
    // than a single full-resolution media thumbnail.
    // LruCache is internally thread-safe (synchronized get/put).
    private static final android.util.LruCache<String, android.graphics.Bitmap> AVATAR_BITMAP_CACHE =
            new android.util.LruCache<>(60);

    // ── BUGFIX: composite pool key (url@WxH) ──────────────────────────────
    // The general decoded pools used to be keyed by raw URL alone. The SAME
    // remote URL can legitimately be decoded at different target sizes in
    // different bubble types — e.g. a reel's thumbnail URL is loaded at
    // 330×474 for the big reel-share card AND at 240×240 for a "watched
    // your reel" seen-bubble. With a URL-only key, whichever size decoded
    // (and cached) FIRST would silently get served back — wrong aspect
    // ratio / stretched or over-cropped — the next time that same URL hit
    // the pool at the other bubble's size. Local-file-path keys (already
    // unique per decoded file+size in practice, e.g. GIF/sticker/group
    // cells reading MediaCache's on-disk file) are left as-is; this helper
    // is for remote/derived URL keys where the same URL can recur at a
    // different override() size.
    private static String poolKey(String url, int w, int h) {
        return url + "@" + w + "x" + h;
    }

    /** v1321: true for http(s) urls only (the download-only + owned-decode path; content:// / file:// stay on Glide). */
    private static boolean isHttpUrl(@Nullable String u) {
        return u != null && (u.startsWith("https://") || u.startsWith("http://"));
    }

    // ── FIX (decode reel-share thumbnail at its actual render size) ──────
    // Root cause: the reel-share card's thumbnail was decoded at a
    // hardcoded 330x474px regardless of device density — that pair isn't
    // even this card's real 9:16 aspect (165dp x 293dp, see
    // MessageBubbleCanvasView.REEL_CARD_WIDTH_DP/HEIGHT_DP), so on a
    // high-density phone (xxxhdpi, density=4 → card renders at 660x1173px)
    // it under-decoded and looked soft, while on a low-density device it
    // over-decoded and wasted memory/bandwidth for pixels never shown.
    // This computes the card's real density-scaled pixel size once and
    // decodes/caches at exactly that — sharp on every density, never
    // bigger than what's actually drawn.
    // v986: card px is constant per density — computed once, shared read-only (no int[] alloc per bind).
    private static volatile int[] sReelCardPx;
    private static volatile float sReelCardPxDensity = -1f;

    private static int[] reelCardPxForDensity(float density) {
        int[] c = sReelCardPx;
        if (c != null && sReelCardPxDensity == density) return c;
        int w = Math.round(com.callx.app.conversation.canvas.MessageBubbleCanvasView.REEL_CARD_WIDTH_DP * density);
        int h = Math.round(com.callx.app.conversation.canvas.MessageBubbleCanvasView.REEL_CARD_HEIGHT_DP * density);
        int[] n = new int[]{w, h};
        sReelCardPx = n;
        sReelCardPxDensity = density;
        return n;
    }

    private static int[] reelCardPx(android.content.Context ctx) {
        return reelCardPxForDensity(ctx.getResources().getDisplayMetrics().density);
    }

    /** v986: single source of truth for the embedded-b64 reel thumb pool key (bind path + off-main prewarm). */
    private static String reelB64PoolKey(String msgId, String b64, int[] px) {
        if (msgId != null) {   // v1358: memoized - was 3-4 string concats on every bind of every reel card
            final ReelKeyEntry e = REEL_B64_KEY_CACHE.get(msgId);
            if (e != null && e.len == b64.length() && e.w == px[0] && e.h == px[1]) return e.key;
            final String k = poolKey("b64:" + msgId + ':' + b64.length(), px[0], px[1]);
            REEL_B64_KEY_CACHE.put(msgId, new ReelKeyEntry(b64.length(), px[0], px[1], k));
            return k;
        }
        return poolKey("b64:" + String.valueOf(b64.hashCode()) + ':' + b64.length(), px[0], px[1]);
    }

    private static final class ReelKeyEntry {
        final int len, w, h; final String key;
        ReelKeyEntry(int len, int w, int h, String key) { this.len = len; this.w = w; this.h = h; this.key = key; }
    }
    private static final android.util.LruCache<String, ReelKeyEntry> REEL_B64_KEY_CACHE = new android.util.LruCache<>(512);
    private static final android.util.LruCache<String, ReelKeyEntry> REEL_URL_KEY_CACHE = new android.util.LruCache<>(512);

    /** v1358: memoized poolKey(url, w, h) for the reel-card thumbnail (same string as poolKey, no per-bind concat). */
    private static String reelThumbPoolKey(String url, int[] px) {
        final ReelKeyEntry e = REEL_URL_KEY_CACHE.get(url);
        if (e != null && e.w == px[0] && e.h == px[1]) return e.key;
        final String k = poolKey(url, px[0], px[1]);
        REEL_URL_KEY_CACHE.put(url, new ReelKeyEntry(0, px[0], px[1], k));
        return k;
    }

    private static volatile android.content.Context sReelAppCtx;
    private static final java.util.Set<String> REEL_NET_WARMED =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    /**
     * v986: OFF-MAIN prewarm for a reel-share message, called from ChatActivity's model-mapping
     * precompute (already on ioExecutor, before the row ever reaches the adapter). Puts the decoded
     * embedded thumbnail into the media pool under the exact bind key (first bind = sync pool hit,
     * no main-thread decode, no placeholder frame) and warms Glide for the URL thumb + owner avatar.
     */
    public static void prewarmReelShare(@Nullable Message m) {
        if (m == null) return;
        if (!"reel_share".equals(m.type) && !"reel_link".equals(m.type)) return;
        try {
            final String id = m.messageId != null ? m.messageId : m.id;
            final android.content.Context ctx = sReelAppCtx;
            final float density = ctx != null ? ctx.getResources().getDisplayMetrics().density
                    : android.content.res.Resources.getSystem().getDisplayMetrics().density;
            final int[] px = reelCardPxForDensity(density);
            final String b64 = m.reelShareThumbBase64;
            final boolean hasB64 = b64 != null && !b64.isEmpty();
            if (hasB64) {
                final String key = reelB64PoolKey(id, b64, px);
                android.graphics.Bitmap hit = MEDIA_BITMAP_CACHE.get(key);
                if (hit == null || hit.isRecycled()) {
                    android.graphics.Bitmap d = decodeReplyThumbBounded(b64);
                    if (d != null) putBitmapSafely(MEDIA_BITMAP_CACHE, key, d);
                }
            }
            final String thumbUrl = m.reelShareThumb;
            final String photo = m.reelShareOwnerPhoto;
            final boolean needThumb = !hasB64 && thumbUrl != null && !thumbUrl.isEmpty();
            final boolean needAvatar = photo != null && !photo.isEmpty();
            if (ctx != null && id != null && (needThumb || needAvatar)) {
                if (REEL_NET_WARMED.size() > 1024) REEL_NET_WARMED.clear();
                if (REEL_NET_WARMED.add(id)) {
                    BubbleBitmapPipeline.postMain(() -> {
                        try {
                            if (needThumb) {
                                com.bumptech.glide.Glide.with(ctx).asBitmap().load(thumbUrl)
                                        .apply(THUMB_RGB565).override(px[0], px[1]).centerCrop()
                                        .preload(px[0], px[1]);
                            }
                            if (needAvatar) {
                                com.callx.app.cache.ChatAvatarBinder.prefetchBatch(ctx,
                                        java.util.Collections.singletonList(photo));
                            }
                        } catch (Throwable ignored) { /* best effort */ }
                    });
                }
            }
        } catch (Throwable ignored) { /* best effort */ }
    }

    // ── PERF: in-memory "already on disk" File cache ──────────────────────
    // MediaCache.getCached(url) does a real File.exists()+length() disk
    // stat() every time it's called — cheap once, but GIF/sticker/media-
    // group bind fired it unconditionally on EVERY bind (scroll-recycle,
    // and every rebind of a visible row that a new message elsewhere
    // triggers), same "unconditional work on every rebind" pattern as the
    // bitmap-decode flicker bugs above, just costing a syscall instead of
    // a blank frame. Once a URL resolves to a cached File, that answer is
    // permanently true for the life of the process (files are only ever
    // removed by an explicit "clear cache" action elsewhere, same trust
    // same trust assumption the decoded pools make) — so only the
    // positive (hit) result is cached; a not-yet-downloaded URL keeps
    // checking disk each bind exactly as before, which is correct since
    // that state can change at any time from a background download.
    private static final android.util.LruCache<String, java.io.File> CACHED_FILE_CHECK =
            new android.util.LruCache<>(300);

    // v426: MediaCache bumps generation() whenever it deletes cache files
    // (invalidate / clearAll / LRU eviction). Dropping the positive memo then
    // is what makes it safe to use this on every bind, not just GIF/sticker.
    private static volatile int cachedFileGenSeen = -1;

    private static final java.util.concurrent.ExecutorService FILE_CHECK_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "FileCachedCheck");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                t.setDaemon(true);
                return t;
            });

    // v1273 PERF (#4): the audio TAP path gets its own thread. FILE_CHECK_EXEC is a single thread shared by every bind-time
    // disk verify (file / gif / audio) - on chat open a tap used to queue behind all of them.
    private static final java.util.concurrent.ExecutorService AUDIO_TAP_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AudioTapCheck");
                t.setPriority(Thread.NORM_PRIORITY);
                t.setDaemon(true);
                return t;
            });

    // v1274 PERF (#5): MediaPlayer construction + setDataSource for the prepare-ahead slot and the spare player used to run
    // on AppBgExecutor (shared 4-thread pool: folder writes, sends, media warm, decode). On chat open they could queue behind
    // that traffic. Two dedicated threads: one prepare never waits for a spare build (a MediaPlayer ctor is a binder call).
    private static final java.util.concurrent.ExecutorService AUDIO_PREP_EXEC =
            java.util.concurrent.Executors.newFixedThreadPool(2, new java.util.concurrent.ThreadFactory() {
                private final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "AudioPrep-" + n.incrementAndGet());
                    t.setPriority(Thread.NORM_PRIORITY);
                    t.setDaemon(true);
                    return t;
                }
            });

    // v1275 PERF: stop()/release() of the previous clip (binder into mediaserver) used to sit in the shared AppBgExecutor.
    private static final java.util.concurrent.ExecutorService AUDIO_REL_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AudioRelease");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                t.setDaemon(true);
                return t;
            });

    // v1274 PERF (#6): MediaCache.generation() bump (invalidate / clearAll / LRU eviction) makes getCachedFileMemoOnly() return
    // null for EVERY url until something re-verifies it off-thread - so no next-clip candidate and an extra thread hop on tap.
    // We remember the newest 2 received audio urls seen at bind and, on the first stale lookup of a generation, re-verify
    // just those off-thread (dedicated executor) and re-note the candidate. One run per generation.
    private static final class RecentAudio {
        final String url; final long ts; final boolean music;
        RecentAudio(String u, long t, boolean m) { url = u; ts = t; music = m; }
    }
    private static final Object RECENT_AUDIO_LOCK = new Object();
    private static RecentAudio sRecentA, sRecentB;            // sRecentA = newest
    private static volatile Context sMemoCtx;                 // application context, set at bind
    private static volatile int sRewarmGenQueued = -2;

    /** Main thread, O(1): keep the newest two received audio urls (by timestamp). */
    private static void noteRecentAudio(@NonNull Context ctx, @NonNull String url, long ts, boolean music) {
        if (sMemoCtx == null) sMemoCtx = ctx.getApplicationContext();
        synchronized (RECENT_AUDIO_LOCK) {
            if (sRecentA != null && url.equals(sRecentA.url)) return;
            if (sRecentB != null && url.equals(sRecentB.url)) {
                if (sRecentA != null && ts > sRecentA.ts) { final RecentAudio t = sRecentA; sRecentA = sRecentB; sRecentB = t; }
                return;
            }
            if (sRecentA == null || ts >= sRecentA.ts) { sRecentB = sRecentA; sRecentA = new RecentAudio(url, ts, music); }
            else if (sRecentB == null || ts >= sRecentB.ts) sRecentB = new RecentAudio(url, ts, music);
        }
    }

    /** Any thread. First stale-memo hit of a generation -> re-warm the newest 1-2 clips off the main thread. */
    private static void scheduleMemoRewarm(final int gen) {
        if (sRewarmGenQueued == gen) return;
        final Context app = sMemoCtx;
        if (app == null) return;
        final RecentAudio a, b;
        synchronized (RECENT_AUDIO_LOCK) {
            if (sRewarmGenQueued == gen) return;
            sRewarmGenQueued = gen;
            a = sRecentA; b = sRecentB;
        }
        if (a == null) return;
        AUDIO_PREP_EXEC.execute(() -> {
            try {
                final java.io.File fa = getCachedFileFast(app, a.url);          // also resets the stale memo for this generation
                final java.io.File fb = b != null ? getCachedFileFast(app, b.url) : null;
                if (fa != null) markAudioWarm(a.url);
                if (fb != null) markAudioWarm(b.url);
                if (fa == null && fb == null) return;
                MEDIA_KEY_MAIN_HANDLER.post(() -> {
                    final java.lang.ref.WeakReference<MessagePagingAdapter> ref = sActiveAdapter;
                    final MessagePagingAdapter ad = ref != null ? ref.get() : null;
                    if (ad == null) return;
                    if (fb != null) ad.noteNextClipCandidate(b.url, b.ts, b.music);
                    if (fa != null) ad.noteNextClipCandidate(a.url, a.ts, a.music);   // newest last -> wins the slot
                });
            } catch (Throwable ignored) { }
        });
    }

    // ── v1284: file-bubble disk checks. Main thread only, except FILE_MISS.put from the v1288 warm path. ──
    private static final long FILE_MISS_TTL_MS = 10_000L;
    private static final android.util.LruCache<String, Long> FILE_MISS = new android.util.LruCache<>(300);
    private static final java.util.HashMap<String, java.util.ArrayList<VH>> FILE_CHECK_WAITERS =
            new java.util.HashMap<>();
    private static final android.util.LongSparseArray<String> FILE_SIZE_LABELS = new android.util.LongSparseArray<>();
    private static java.util.Locale sFileSizeLocale;

    private static String fileSizeLabel(long bytes) {
        if (bytes <= 0) return "";
        final java.util.Locale loc = java.util.Locale.getDefault();
        if (!loc.equals(sFileSizeLocale)) { FILE_SIZE_LABELS.clear(); sFileSizeLocale = loc; }
        String label = FILE_SIZE_LABELS.get(bytes);
        if (label == null) {
            if (FILE_SIZE_LABELS.size() >= 256) FILE_SIZE_LABELS.clear();
            label = formatFileSize(bytes);
            FILE_SIZE_LABELS.put(bytes, label);
        }
        return label;
    }

    private static void verifyFileCachedAsync(Context ctx, final String url, final VH h, final int token) {
        final Long missAt = FILE_MISS.get(url);
        if (missAt != null && android.os.SystemClock.uptimeMillis() - missAt < FILE_MISS_TTL_MS) {
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_CHECK_SAVED);
            return;
        }
        // v1305: the holder itself waits (no per-bind lambda); url + token reject a holder that was rebound meanwhile.
        h.fileCheckUrl = url; h.fileCheckToken = token;
        java.util.ArrayList<VH> waiters = FILE_CHECK_WAITERS.get(url);
        if (waiters != null) {
            waiters.add(h);
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_CHECK_SAVED);
            return;
        }
        waiters = new java.util.ArrayList<>(2);
        waiters.add(h);
        FILE_CHECK_WAITERS.put(url, waiters);
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_CHECK_POST);
        final Context app = ctx.getApplicationContext();
        FILE_CHECK_EXEC.execute(() -> {
            boolean found = false;
            try {
                found = getCachedFileFast(app, url) != null;
            } finally {
                final boolean hit = found;
                BubbleBitmapPipeline.postMain(() -> {
                    final java.util.ArrayList<VH> list = FILE_CHECK_WAITERS.remove(url);
                    if (hit) {
                        FILE_MISS.remove(url);
                        if (list != null) for (VH w : list) {
                            if (url.equals(w.fileCheckUrl) && w.canvasBindToken == w.fileCheckToken) w.canvasView.setFileCached(true);
                        }
                    } else if (CACHED_FILE_CHECK.get(url) == null) {   // not downloaded while we were checking
                        FILE_MISS.put(url, android.os.SystemClock.uptimeMillis());
                    }
                });
            }
        });
    }

    // v1290: small received documents are fetched ahead of the tap. Follows the image auto-download setting.
    private static final long FILE_AUTODL_MAX_BYTES = 2L * 1024 * 1024;
    // one try per url (main thread). v1294: bounded (oldest dropped past 512) - it used to grow for the whole session.
    private final java.util.Set<String> fileAutoTried = java.util.Collections.newSetFromMap(
            new java.util.LinkedHashMap<String, Boolean>(64, 0.75f, false) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) { return size() > 512; }
            });
    private static long filePolicyAtMs;
    private static boolean filePolicyOk;

    private static boolean fileAutoDownloadAllowed(Context ctx) {
        final long now = android.os.SystemClock.elapsedRealtime();
        if (filePolicyAtMs == 0L || now - filePolicyAtMs > 3000L) {
            filePolicyOk = com.callx.app.utils.MediaAutoDownloadPolicy.shouldAutoDownload(ctx, "file");
            filePolicyAtMs = now;
        }
        return filePolicyOk;
    }

    private void startFileDownload(final VH h, final Message m) {
        final Context ctx = h.itemView.getContext();
        final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
        String type = m.type != null ? m.type : "text";
        boolean isFile = "file".equals(type);
        final int myToken = h.canvasBindToken;
        if (!isFile) return;
        final String fileUrl = m.mediaUrl != null ? m.mediaUrl : "";
        if (fileUrl.isEmpty() || !downloadingMediaUrls.add(fileUrl)) return;
        final FileDownload dl = new FileDownload();
        dl.holder = h;
        fileDownloads.put(fileUrl, dl);
        cv.setFileDownloadState(true, -1);
        com.callx.app.utils.MediaCache.getWithProgress(ctx, fileUrl,
                new com.callx.app.utils.MediaCache.ProgressCallback() {
            @Override public void onProgress(int percent) {
                dl.percent = percent;
                final long now = android.os.SystemClock.uptimeMillis();
                if (percent < 100 && now - dl.lastUiMs < 100L) return;   // ring redraws max 10/s
                dl.lastUiMs = now;
                final com.callx.app.conversation.canvas.MessageBubbleCanvasView v = fileViewFor(dl, fileUrl);
                if (v != null) v.setFileDownloadState(true, percent);
            }
            @Override public void onReady(java.io.File file) {
                downloadingMediaUrls.remove(fileUrl);
                fileDownloads.remove(fileUrl);
                FILE_MISS.remove(fileUrl);
                if (file != null) CACHED_FILE_CHECK.put(fileUrl, file);
                final com.callx.app.conversation.canvas.MessageBubbleCanvasView v = fileViewFor(dl, fileUrl);
                if (v != null) v.setFileCached(true);
            }
            @Override public void onError(String reason) {
                downloadingMediaUrls.remove(fileUrl);
                fileDownloads.remove(fileUrl);
                final com.callx.app.conversation.canvas.MessageBubbleCanvasView v = fileViewFor(dl, fileUrl);
                if (v != null) v.setFileDownloadState(false, 0);
            }
        });
    }

    // v1285: running file downloads (main thread only). The ring follows the URL across rebinds and holders.
    private static final class FileDownload { int percent = -1; long lastUiMs; VH holder; }
    private final java.util.HashMap<String, FileDownload> fileDownloads = new java.util.HashMap<>();

    @Nullable
    private static com.callx.app.conversation.canvas.MessageBubbleCanvasView fileViewFor(FileDownload d, String url) {
        final VH h = d.holder;
        return h != null && h.boundMessage != null && url.equals(h.boundMessage.mediaUrl) ? h.canvasView : null;
    }

    /** v867: main-thread-safe variant — memo only, never touches disk. */
    private static java.io.File getCachedFileMemoOnly(String url) {
        if (url == null || url.isEmpty()) return null;
        final int gen = com.callx.app.utils.MediaCache.generation();
        if (gen != cachedFileGenSeen) { scheduleMemoRewarm(gen); return null; } // stale memo -> re-warm newest clips + verify off-thread
        return CACHED_FILE_CHECK.get(url);
    }

    // v979: voice-note warm-up (disk-stat + E2E key decrypt + partial preload) used to re-run on EVERY bind of a
    // not-yet-downloaded voice note - i.e. for every visible one on every chat open / scroll-back / rebind - incl. a
    // main-thread File stat and a task on the ratchet-serial E2eeDecryptExecutor. It only needs to happen once per
    // URL (per MediaCache generation); tapping play still works through the normal path regardless.
    private static final java.util.Set<String> AUDIO_WARM_DONE =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static volatile int audioWarmGenSeen = -1;

    // v1257 PERF: decrypted E2E song keys, memoised per message id (LRU 64). A tap on an already-warmed song skips the
    // hop through the sender-serial E2eeDecryptExecutor queue (which is what made first-tap latency spiky on chat open).
    private static final android.util.LruCache<String, byte[]> AUDIO_KEY_MEMO = new android.util.LruCache<>(64);
    private static final java.util.Set<String> AUDIO_KEY_WARMING =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    /** IO thread: pre-decrypt the key of a RECEIVED recent song so its first tap starts the stream at once. */
    private static void warmAudioKey(Context ctx, Message m) {
        try {
            if (m.mediaKeyEnc == null || m.senderId == null || !isMusicMsg(m)) return;
            if (m.timestamp == null || System.currentTimeMillis() - m.timestamp > 24L * 3600_000L) return;
            final com.google.firebase.auth.FirebaseUser u = com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser();
            if (u == null || m.senderId.equals(u.getUid())) return;
            final String mid = m.messageId != null ? m.messageId : m.id;
            if (mid == null || AUDIO_KEY_MEMO.get(mid) != null) return;
            if (AUDIO_KEY_WARMING.size() >= 2) return;   // v1271: cap - never flood the sender-serial decrypt queue on chat open
            if (!AUDIO_KEY_WARMING.add(mid)) return;
            final Context app = ctx.getApplicationContext();
            final String keyEnc = m.mediaKeyEnc, sender = m.senderId;
            // v1271: deferred ~1.2 s so live incoming-message decrypts never queue behind song-key warm-ups at chat open.
            MEDIA_KEY_MAIN_HANDLER.postDelayed(() -> {
                try {
                    com.callx.app.utils.E2eeDecryptExecutor.execute(sender, () -> {
                        try {
                            if (AUDIO_KEY_MEMO.get(mid) != null) return;
                            final byte[] k = com.callx.app.utils.MediaE2ECrypto.decryptKeyOnly(app, keyEnc, sender, mid);
                            if (k != null) AUDIO_KEY_MEMO.put(mid, k);
                        } catch (Throwable ignored) { }
                        finally { AUDIO_KEY_WARMING.remove(mid); }
                    });
                } catch (Throwable t) { AUDIO_KEY_WARMING.remove(mid); }
            }, 1200L);
        } catch (Throwable ignored) { }
    }

    /** v1276: own clips never need the download bookkeeping; received ones must still be marked local (also covers cache-generation resets). */
    private static boolean audioWarmDoneOrSent(boolean sent, @Nullable String url) {
        return sent || audioWarmDone(url);
    }

    private static boolean audioWarmDone(@Nullable String url) {
        if (url == null) return false;   // v1257: ConcurrentHashMap rejects null keys (NPE crash on song tap)
        final int gen = com.callx.app.utils.MediaCache.generation();
        if (gen != audioWarmGenSeen) { AUDIO_WARM_DONE.clear(); audioWarmGenSeen = gen; }
        return AUDIO_WARM_DONE.contains(url);
    }

    private static void markAudioWarm(@Nullable String url) {
        if (url == null) return;
        if (AUDIO_WARM_DONE.size() > 600) AUDIO_WARM_DONE.clear();
        AUDIO_WARM_DONE.add(url);
    }

    // v1256 PERF: a received audio/song that is not local yet used to stat the disk on the MAIN thread on EVERY bind
    // (miss was never memoised). Now: memo-only on main + one off-thread verify per URL per 4 s window.
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> AUDIO_DISK_VERIFY_AT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** True when the (rare) off-thread disk verify for this URL should run now. */
    private static boolean audioNeedsDiskVerify(String url) {
        final long now = android.os.SystemClock.elapsedRealtime();
        final Long at = AUDIO_DISK_VERIFY_AT.get(url);
        if (at != null && now - at < 4000L) return false;
        if (AUDIO_DISK_VERIFY_AT.size() > 400) AUDIO_DISK_VERIFY_AT.clear();
        AUDIO_DISK_VERIFY_AT.put(url, now);
        return true;
    }

    /** v1256: AudioKind.isMusic() memoised on the message (reference-identity validated). */
    private static boolean isMusicMsg(@NonNull Message m) {
        if (m.cachedAudioKind != 0 && m.cachedAudioKindFile == m.fileName
                && m.cachedAudioKindWave == m.wave && m.cachedAudioKindType == m.type) {
            return m.cachedAudioKind == 1;
        }
        final boolean music = com.callx.app.utils.AudioKind.isMusic(m.type, m.wave, m.fileName);
        m.cachedAudioKindFile = m.fileName; m.cachedAudioKindWave = m.wave; m.cachedAudioKindType = m.type;
        m.cachedAudioKind = (byte) (music ? 1 : 2);
        return music;
    }

    /** v1256: song title / duration text / shared-node seed built once per message (rebuilt only if fileName or duration changed). */
    private static void ensureMusicBindStrings(@NonNull Message m) {
        final long dur = m.duration != null && m.duration > 0 ? m.duration : 0L;
        if (m.cachedMusicSeed != null && m.cachedMusicFileRef == m.fileName && m.cachedMusicDurKey == dur) return;
        final String title = com.callx.app.utils.AudioKind.title(m.fileName);
        final String durText = dur > 0 ? formatVoiceDuration(dur) : "";
        m.cachedMusicTitle = title;
        m.cachedMusicDurText = durText;
        m.cachedMusicSeed = "\u0002M|" + title + "|" + durText;
        m.cachedMusicFileRef = m.fileName;
        m.cachedMusicDurKey = dur;
    }

    // ── v1246: voice-note bubble auto-download (policy + dwell + queue) ──────────────────────────────
    // AUDIO_WARM_DONE now means "this clip is LOCAL" (set only when found cached or after a successful download),
    // never "a warm-up was attempted" - a failed download is retried on a later bind (with a short backoff).
    private static final long AUDIO_AUTODL_MAX_BYTES = 2L * 1024 * 1024;   // bigger = a picked audio file, tap to fetch
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> AUDIO_AUTODL_FAIL_AT =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile long audioPolicyAtMs;
    private static volatile boolean audioPolicyOk;

    /** Policy answer memoised for 3 s: a bind never pays a ConnectivityManager binder call per row. */
    private static boolean audioAutoDownloadAllowed(Context ctx) {
        final long now = android.os.SystemClock.elapsedRealtime();
        if (now - audioPolicyAtMs > 3000L) {
            audioPolicyOk = com.callx.app.utils.MediaAutoDownloadPolicy.shouldAutoDownload(ctx, "audio");
            audioPolicyAtMs = now;
        }
        return audioPolicyOk;
    }

    // v1252: a picked song is bigger than a voice note. Auto-fetch up to 10 MB, but ONLY on an unmetered (Wi-Fi) network
    // so mobile data is never spent on it; above the cap (or on mobile data) the bubble keeps its tap-to-download glyph.
    private static final long MUSIC_AUTODL_MAX_BYTES = 10L * 1024 * 1024;
    private static volatile long musicNetAtMs;
    private static volatile boolean musicNetUnmetered;

    /** Memoised 3 s like audioAutoDownloadAllowed(): no ConnectivityManager binder call per bind. */
    private static boolean musicUnmetered(Context ctx) {
        final long now = android.os.SystemClock.elapsedRealtime();
        if (now - musicNetAtMs > 3000L) {
            boolean ok = false;
            try {
                final android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
                ok = cm != null && !cm.isActiveNetworkMetered();
            } catch (Throwable ignored) { }
            musicNetUnmetered = ok;
            musicNetAtMs = now;
        }
        return musicNetUnmetered;
    }

    /** "85K" / "1.2M" - short enough for the 36dp label slot of the audio bubble. */
    private static String compactAudioSize(long bytes) {
        if (bytes <= 0) return null;
        if (bytes < 1024 * 1024) return Math.max(1, Math.round(bytes / 1024.0)) + "K";
        return String.format(java.util.Locale.US, "%.1fM", bytes / (1024.0 * 1024.0));
    }

    /**
     * After the row has stayed bound for 400 ms (skips fast flings) put the clip into the shared
     * {@link com.callx.app.conversation.controllers.MediaDownloadQueue} (max 3 at a time, dropped for free by
     * onViewRecycled if it never started). Caller already checked: received, not local, policy allows.
     */
    private void scheduleAudioAutoDownload(@NonNull VH h, @NonNull Message m, @NonNull String aUrl, final int myToken) {
        final Long failedAt = AUDIO_AUTODL_FAIL_AT.get(aUrl);
        if (failedAt != null && android.os.SystemClock.elapsedRealtime() - failedAt < 20_000L) return;
        // v1256 PERF: one reusable Runnable per holder (was: a new lambda + capture set per bind). The params live on the
        // holder; a rebind simply overwrites them and re-posts, recycle removes the pending post.
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_ADL_SCHED);
        h.adlUrl = aUrl;
        h.adlKeyEnc = m.mediaKeyEnc;
        h.adlSender = m.senderId;
        h.adlMsgId = m.messageId != null ? m.messageId : m.id;
        h.adlToken = myToken;
        if (h.audioAutoDlRunnable == null) {
            h.audioAutoDlRunnable = () -> {
                final String url = h.adlUrl;
                if (url == null || h.canvasBindToken != h.adlToken || !h.itemView.isAttachedToWindow()) return;
                if (audioWarmDone(url)) return;
                // v1270: mid-fling -> wait (don't fetch rows that are only passing by)
                final RecyclerView __rv = attachedRecyclerView;
                if (__rv != null && __rv.getScrollState() == RecyclerView.SCROLL_STATE_SETTLING) {
                    com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_ADL_FLING);
                    h.itemView.postDelayed(h.audioAutoDlRunnable, 200);
                    return;
                }
                if (!downloadingMediaUrls.add(url)) return;          // already queued / running for this url
                h.autoDlUrl = url;                                    // onViewRecycled() drops it if it never started
                final Context app = h.itemView.getContext().getApplicationContext();
                final int tok = h.adlToken; final String ke = h.adlKeyEnc, sd = h.adlSender, mi = h.adlMsgId;
                com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_ADL_ENQ);
                // v1270: a bound (= on-screen) voice note goes to the FRONT lane, ahead of image/video/doc downloads
                MediaDownloadQueue.getInstance(app).enqueuePriority(url, null,
                        () -> runAudioAutoDownload(app, h, tok, url, ke, sd, mi));
            };
        }
        h.itemView.removeCallbacks(h.audioAutoDlRunnable);
        h.itemView.postDelayed(h.audioAutoDlRunnable, 150);   // v1270: was 400 ms (fling guard now lives in the runnable)
    }

    /** Runs on the queue thread: starts the (decrypting) download; the queue slot is released in audioAutoDlFinished(). */
    private void runAudioAutoDownload(final Context app, final VH h, final int myToken, final String url,
                                      @Nullable final String keyEnc, final String sender, final String msgId) {
        final com.callx.app.utils.MediaCache.Callback cb = new com.callx.app.utils.MediaCache.Callback() {
            @Override public void onReady(java.io.File file) { audioAutoDlFinished(app, h, myToken, url, true); }
            @Override public void onError(String reason)     { audioAutoDlFinished(app, h, myToken, url, false); }
        };
        try {
            if (keyEnc == null) { com.callx.app.utils.MediaCache.get(app, url, cb); return; }
            com.callx.app.utils.E2eeDecryptExecutor.execute(sender, () -> {
                byte[] key = null;
                try { key = com.callx.app.utils.MediaE2ECrypto.decryptKeyOnly(app, keyEnc, sender, msgId); }
                catch (Throwable ignored) { }
                if (key == null) { audioAutoDlFinished(app, h, myToken, url, false); return; }
                com.callx.app.utils.MediaCache.get(app, url, key, cb);
            });
        } catch (Throwable t) {
            audioAutoDlFinished(app, h, myToken, url, false);
        }
    }

    /**
     * v1247: start downloading a FRESH received voice note as soon as the message is mapped (IO thread), not when its
     * row first scrolls into view - so tap-to-play is instant. Same rules as the bubble path: received only, not local,
     * auto-download policy allows, clip <= 2 MB (or size unknown), shared MediaDownloadQueue (max 3), failure backoff.
     * Only messages from the last 10 minutes qualify, so opening a chat never bulk-downloads old history.
     */
    private static final java.util.Set<String> AUDIO_PREFETCH_INFLIGHT =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private static void prefetchFreshVoiceNote(Context ctx, Message m, final String url) {
        try {
            if (m.timestamp == null || System.currentTimeMillis() - m.timestamp > 10 * 60_000L) return;
            if (m.mediaUrl == null || m.mediaUrl.isEmpty() || Boolean.TRUE.equals(m.deleted)) return;
            final com.google.firebase.auth.FirebaseUser u = com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser();
            if (u == null || m.senderId == null || m.senderId.equals(u.getUid())) return;   // only received
            final boolean music = isMusicMsg(m);
            if (music) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRE_SKIP_SONG); return; }   // v1278 PERF (#2): no song prefetch
            if (m.fileSize != null && m.fileSize > (music ? MUSIC_AUTODL_MAX_BYTES : AUDIO_AUTODL_MAX_BYTES)) return;
            if (!audioAutoDownloadAllowed(ctx)) return;
            if (music && m.fileSize != null && m.fileSize > AUDIO_AUTODL_MAX_BYTES && !musicUnmetered(ctx)) return;
            final Long failedAt = AUDIO_AUTODL_FAIL_AT.get(url);
            if (failedAt != null && android.os.SystemClock.elapsedRealtime() - failedAt < 20_000L) return;
            if (!AUDIO_PREFETCH_INFLIGHT.add(url)) return;   // already queued / running
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRE_ENQ);
            final Context app = ctx.getApplicationContext();
            final String keyEnc = m.mediaKeyEnc, sender = m.senderId;
            final String msgId = m.messageId != null ? m.messageId : m.id;
            final long clipTs = m.timestamp != null ? m.timestamp : System.currentTimeMillis();
            com.callx.app.conversation.controllers.MediaDownloadQueue.getInstance(app).enqueuePriority(url, null, () -> {   // v1270: fresh voice note = front lane
                final com.callx.app.utils.MediaCache.Callback cb = new com.callx.app.utils.MediaCache.Callback() {
                    @Override public void onReady(java.io.File f) {
                        prefetchFinished(app, url, true);
                        final MessagePagingAdapter ad = sActiveAdapter != null ? sActiveAdapter.get() : null;   // v1270
                        if (ad != null) MEDIA_KEY_MAIN_HANDLER.post(() -> ad.noteNextClipCandidate(url, clipTs, music));
                    }
                    @Override public void onError(String r)       { prefetchFinished(app, url, false); }
                };
                try {
                    if (keyEnc == null) { com.callx.app.utils.MediaCache.get(app, url, cb); return; }
                    com.callx.app.utils.E2eeDecryptExecutor.execute(sender, () -> {
                        byte[] key = null;
                        try { key = com.callx.app.utils.MediaE2ECrypto.decryptKeyOnly(app, keyEnc, sender, msgId); }
                        catch (Throwable ignored) { }
                        if (key == null) { prefetchFinished(app, url, false); return; }
                        com.callx.app.utils.MediaCache.get(app, url, key, cb);
                    });
                } catch (Throwable t) { prefetchFinished(app, url, false); }
            });
        } catch (Throwable ignored) { /* best effort: the bubble path still downloads on view / tap */ }
    }

    private static void prefetchFinished(Context app, String url, boolean ok) {
        com.callx.app.conversation.controllers.MediaDownloadQueue.getInstance(app).markComplete(url);
        if (ok) { markAudioWarm(url); AUDIO_AUTODL_FAIL_AT.remove(url); }
        else    { AUDIO_AUTODL_FAIL_AT.put(url, android.os.SystemClock.elapsedRealtime()); }
        MEDIA_KEY_MAIN_HANDLER.post(() -> AUDIO_PREFETCH_INFLIGHT.remove(url));
    }

    private void audioAutoDlFinished(final Context app, final VH h, final int myToken, final String url, final boolean ok) {
        com.callx.app.debug.BubblePerfStats.ac(ok ? com.callx.app.debug.BubblePerfStats.A_ADL_OK : com.callx.app.debug.BubblePerfStats.A_ADL_FAIL);
        MediaDownloadQueue.getInstance(app).markComplete(url);      // exactly once per exit path
        if (ok) { markAudioWarm(url); AUDIO_AUTODL_FAIL_AT.remove(url); }
        else    { AUDIO_AUTODL_FAIL_AT.put(url, android.os.SystemClock.elapsedRealtime()); }
        MEDIA_KEY_MAIN_HANDLER.post(() -> {
            downloadingMediaUrls.remove(url);
            if (ok && h.canvasBindToken == myToken && h.canvasView != null) h.canvasView.setAudioDownloadState(false, null);
            if (ok && h.canvasBindToken == myToken && h.boundMessage != null && h.boundMessage.timestamp != null)
                noteNextClipCandidate(url, h.boundMessage.timestamp, isMusicMsg(h.boundMessage));   // v1270
        });
    }

    // v1059: sent-album cells keep their original local path (item "localPath") -> decode that instead of
    // re-fetching the remote thumb. Only plain file paths / file:// are used (content:// may have lost permission).
    private static final android.util.LruCache<String, java.io.File> LOCAL_ITEM_FILE =
            new android.util.LruCache<>(128);

    @Nullable
    private static java.io.File localItemFile(java.util.Map<String, Object> item) {
        final Object lp = item.get("localPath");
        if (!(lp instanceof String)) return null;
        String path = (String) lp;
        if (path.startsWith("file://")) path = path.substring(7);
        if (path.isEmpty() || path.charAt(0) != '/') return null;
        final java.io.File hit = LOCAL_ITEM_FILE.get(path);
        if (hit != null) {
            if (hit.exists()) return hit;
            LOCAL_ITEM_FILE.remove(path);
            return null;
        }
        final java.io.File f = new java.io.File(path);
        if (f.isFile() && f.length() > 0) { LOCAL_ITEM_FILE.put(path, f); return f; }
        return null;
    }

    // v1321: sent album cell -> its local file. Preferred: the compressed copy seeded into MediaCache under the uploaded
    // url (works after restart, no content:// permission). Fallback: the old file-path localPath. A MediaCache miss is
    // remembered for 10 s so old sent albums do not stat the disk on every bind.
    private static final android.util.LruCache<String, Long> SENT_CELL_MISS = new android.util.LruCache<>(256);

    /** v1321: urls an album auto-download already tried this process (a failed one stays manual: tap the cell). */
    private static final android.util.LruCache<String, Boolean> ALBUM_AUTO_TRIED = new android.util.LruCache<>(512);

    /** v1321: only a message that arrived in the last 10 min is auto-downloaded (same rule as the voice-note prefetch). */
    private static boolean isFreshAlbum(@NonNull Message m) {
        return m.timestamp != null && System.currentTimeMillis() - m.timestamp <= 10L * 60_000L;
    }

    @Nullable
    private static java.io.File sentCellFile(android.content.Context ctx, java.util.Map<String, Object> item,
                                             @Nullable String cellUrl) {
        if (cellUrl != null && !cellUrl.isEmpty()) {
            final Long miss = SENT_CELL_MISS.get(cellUrl);
            final boolean recentMiss = miss != null && android.os.SystemClock.uptimeMillis() - miss < 10_000L
                    && CACHED_FILE_CHECK.get(cellUrl) == null;
            if (!recentMiss) {
                final java.io.File f = getCachedFileFast(ctx, cellUrl);
                if (f != null) { SENT_CELL_MISS.remove(cellUrl); return f; }
                SENT_CELL_MISS.put(cellUrl, android.os.SystemClock.uptimeMillis());
            }
        }
        return localItemFile(item);
    }

    private static java.io.File getCachedFileFast(android.content.Context ctx, String url) {
        if (url == null || url.isEmpty()) return null;
        final int gen = com.callx.app.utils.MediaCache.generation();
        if (gen != cachedFileGenSeen) {
            CACHED_FILE_CHECK.evictAll();
            cachedFileGenSeen = gen;
        }
        java.io.File hit = CACHED_FILE_CHECK.get(url);
        if (hit != null) return hit; // trust — no repeat disk stat
        java.io.File f = com.callx.app.utils.MediaCache.getCached(ctx, url);
        if (f != null) CACHED_FILE_CHECK.put(url, f);
        return f;
    }

    // ── PERF #1: purpose-partitioned decoded-Bitmap pools ─────────────────
    // Independent of Glide's disk cache: these pools keep already-decoded
    // Bitmap objects in RAM so a scroll-back to a message never triggers a
    // re-decode.  The old implementation put every chat bitmap into one
    // maxMemory/8 LRU.  A 3x3 media grid or a GIF could therefore evict
    // reply/status/location thumbnails that are much more likely to be
    // rebound immediately.
    //
    // Every pool is byte-sized (not entry-sized), synchronized by LruCache,
    // and receives a fixed slice of the former general-pool budget.  This
    // keeps the total bounded while preventing unrelated media classes from
    // evicting one another.  The larger media pool intentionally gets the
    // largest slice; tiny UI thumbnails get smaller, protected pools.
    private static android.util.LruCache<String, android.graphics.Bitmap> newBitmapPool(int heapDivisor) {
        int maxMemKiB = (int) (Runtime.getRuntime().maxMemory() / 1024L);
        return new android.util.LruCache<String, android.graphics.Bitmap>(
                Math.max(256, maxMemKiB / heapDivisor)) {
            @Override
            protected int sizeOf(String key, android.graphics.Bitmap value) {
                return value == null ? 0 : Math.max(1, value.getByteCount() / 1024);
            }
        };
    }

    /**
     * BUG FIX — "Cannot create BitmapShader for recycled bitmap" crash in
     * MediaRenderer.draw(). Every *_BITMAP_CACHE.put() call site below used
     * to store the exact Bitmap object Glide's CustomTarget.onResourceReady()
     * hands back. That Bitmap isn't ours to keep: it's checked out from
     * Glide's internal BitmapPool for that one request/target only. The
     * moment the ViewHolder that requested it gets rebound during a fling
     * (a new Glide.load().into(sameTarget) fires constantly while
     * scrolling), Glide is free to reclaim that exact pixel buffer and hand
     * it to a completely unrelated decode on a background thread — while
     * our own long-lived, static *_BITMAP_CACHE still holds a strong
     * reference to the same object and can hand it back as a "pool hit" to
     * some OTHER bubble many frames later, long after the bind that
     * originally decoded it is gone. A poolHit can pass the
     * !bitmap.isRecycled() check at bind time and still get recycled by
     * Glide a few frames later, mid-scroll, before that bubble's next
     * onDraw() — exactly the race in the crash log (MediaRenderer.java:166,
     * building a BitmapShader from a bitmap Glide had already reclaimed).
     * Storing an independent COPY — one Glide has never seen and will never
     * touch — makes every cache entry immune to Glide's own pool lifecycle.
     * The bitmap handed to setMediaBitmap()/cv.set*Bitmap() for the CURRENT
     * bind still uses Glide's original object, which is safe: a view's
     * bitmap reference is always fully replaced on its next bind, so a view
     * never keeps drawing a bitmap after Glide reclaims it — only the
     * static cache could, which is exactly what this fixes.
     */
    private static android.graphics.Bitmap safeCacheCopy(android.graphics.Bitmap src) {
        if (src == null || src.isRecycled()) return null;
        try {
            android.graphics.Bitmap.Config cfg = src.getConfig() != null
                    ? src.getConfig() : android.graphics.Bitmap.Config.ARGB_8888;
            return src.copy(cfg, false);
        } catch (Throwable t) {
            return null; // OOM/unsupported config on this device — just skip caching this one
        }
    }

    /** Copy-then-put wrapper for every media LruCache — see safeCacheCopy() doc above. */
    private static void putBitmapSafely(android.util.LruCache<String, android.graphics.Bitmap> cache,
                                         String key, android.graphics.Bitmap resource) {
        if (key == null || resource == null) return;
        // PERF (v611): a bitmap produced by BubbleBitmapPipeline was created by
        // BitmapFactory, never touched by Glide's BitmapPool, and is never recycled or
        // reused while it can be referenced — so it is cached AS-IS: no main-thread
        // copy, no doubled memory, no recycle race.
        if (BubbleBitmapPipeline.isOwned(resource)) {
            if (!resource.isRecycled()) {
                try { resource.prepareToDraw(); } catch (Throwable ignored) { } // v878: pre-upload to GPU
                cache.put(key, resource);
            }
            return;
        }
        // v829: a HARDWARE bitmap can't be copied cheaply (GPU readback + re-upload on the main thread)
        // and must not be cached as-is (Glide recycles immutable bitmaps on release). Skip the pool
        // entry: the rebind falls through to Glide's own memory cache, which hits synchronously.
        if (android.os.Build.VERSION.SDK_INT >= 26
                && resource.getConfig() == android.graphics.Bitmap.Config.HARDWARE) {
            return;
        }
        // Glide-sourced bitmap (URL thumbs etc.): still has to be copied, but skip the
        // copy when an equivalent entry is already pooled (rebind of a seen row).
        android.graphics.Bitmap existing = cache.get(key);
        if (existing != null && !existing.isRecycled()
                && existing.getWidth() == resource.getWidth()
                && existing.getHeight() == resource.getHeight()) {
            return;
        }
        android.graphics.Bitmap copy = safeCacheCopy(resource);
        if (copy != null) {
            try { copy.prepareToDraw(); } catch (Throwable ignored) { } // v878: pre-upload to GPU
            cache.put(key, copy);
        }
    }

    // Main image/video/reel media surfaces, including local-file and
    // full-media thumbnail decodes.
    private static final android.util.LruCache<String, android.graphics.Bitmap> MEDIA_BITMAP_CACHE =
            newBitmapPool(16);
    // Status-seen and reel-seen thumbnails share a visual slot and workload,
    // but are isolated from large media and grids.
    private static final android.util.LruCache<String, android.graphics.Bitmap> SEEN_THUMB_BITMAP_CACHE =
            newBitmapPool(64);
    // Each grid cell is small, but one bind can request up to nine cells.
    // v1059: was heap/64 (~4MB on a 256MB heap = only 2-3 albums) -> scroll-back re-decoded cells + blank flash.
    private static final android.util.LruCache<String, android.graphics.Bitmap> MEDIA_GRID_BITMAP_CACHE =
            newBitmapPool(20);
    private static final android.util.LruCache<String, android.graphics.Bitmap> GIF_BITMAP_CACHE =
            newBitmapPool(64);
    private static final android.util.LruCache<String, android.graphics.Bitmap> STICKER_BITMAP_CACHE =
            newBitmapPool(128);
    private static final android.util.LruCache<String, android.graphics.Bitmap> LOCATION_BITMAP_CACHE =
            newBitmapPool(128);
    private static final android.util.LruCache<String, android.graphics.Bitmap> REPLY_THUMB_BITMAP_CACHE =
            newBitmapPool(64); // v923: 2x budget — 64px thumbs are ~16KB, keeps long reply-heavy chats hot

    // ── PERF ADV: dedicated link-preview thumbnail pool ────────────────────
    // Link-preview thumbnails used to share the general media pool with every
    // other thumbnail type in this adapter (GIFs, stickers, reel/status-seen
    // thumbs, media-grid cells, reply thumbs...). In a media-heavy chat that
    // shared LRU budget gets churned by bigger/more numerous media bitmaps,
    // evicting the much smaller, much rarer link-preview thumbs and forcing
    // a re-decode flash every time a link-heavy chat is scrolled back into.
    // Small dedicated budget (1/32 heap, vs 1/8 for the general pool) so
    // link previews can't be evicted by unrelated media traffic and can't
    // themselves crowd out the general pool.
    private static final android.util.LruCache<String, android.graphics.Bitmap> LINK_PREVIEW_BITMAP_CACHE;
    static {
        int maxMem = (int) (Runtime.getRuntime().maxMemory() / 1024); // KiB
        LINK_PREVIEW_BITMAP_CACHE = new android.util.LruCache<String, android.graphics.Bitmap>(maxMem / 32) {
            @Override
            protected int sizeOf(String key, android.graphics.Bitmap value) {
                return value.getByteCount() / 1024; // KiB
            }
        };
    }

    // ── WhatsApp-level: off-main-thread decode for embedded base64 thumbnails ──
    // PERF FIX (v_jank1): Base64.decode() + BitmapFactory.decodeByteArray() for
    // the embedded-thumbnail fast path (status-seen, reel-seen, reel-share,
    // reply-thumb bubbles) used to run SYNCHRONOUSLY inside bindCanvasMessage()/
    // onBindViewHolder() on every cache miss — i.e. the first time each such
    // row scrolls on screen, or after a process-cold LruCache eviction. A JPEG
    // decode on the main thread during a fling is exactly the kind of frame
    // it takes to jank a scroll. Decoded-pool hits still resolve
    // synchronously (no thread hop needed for the common repeat-bind case);
    // only a genuine miss goes to this single-thread executor, with the
    // result posted back to the main thread. Callers are responsible for
    // their own staleness check inside the callback (h.canvasBindToken for
    // canvas-bound rows, h.getBindingAdapterPosition()/tag compare for plain
    // ViewHolder rows) before touching a view, same convention already used
    // by every other async bitmap path in this file.
    private static final java.util.concurrent.ExecutorService B64_DECODE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final android.os.Handler B64_DECODE_MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    // ── Lazy video first-frame load ──────────────────────────────────────
    // The ThumbHash placeholder (m.blurHash, ~1ms local decode) shows the
    // instant the bubble binds. The real poster frame (vThumbUrl, a
    // 300-480px extracted video frame — see VideoCompressor.makeThumbnail)
    // used to start fetching in the very same bind pass, right on top of
    // the placeholder. Delaying that fetch by a short beat gives the
    // placeholder a moment to actually be the thing the user sees first
    // during a fast scroll, instead of the network/decrypt fetch firing for
    // every video bubble that merely flies past — same "small thing now,
    // real thing lazily after" shape as the image path's ThumbHash-before-
    // full-image flow. A decoded-pool hit (already-decoded,
    // zero network cost) is intentionally NOT delayed — only the genuine
    // fetch-miss path below is.
    private static final long VIDEO_FRAME_LAZY_DELAY_MS = 220L;
    /** v878: an inline poster is the FINAL in-bubble preview (the full frame is only needed in the viewer/player),
     *  so skip the real-frame fetch + decode + swap (2nd record) when a poster is showing and the ratio is known. */
    private static final boolean VIDEO_SKIP_REAL_FRAME_WHEN_POSTER = true;
    private static final android.os.Handler VIDEO_FRAME_LAZY_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /** v985: embedded reel-card thumbs at/under this many base64 chars (~12KB JPEG) decode inline (<1ms). */
    private static final int REEL_B64_SYNC_DECODE_MAX_CHARS = 16384;
    private static final java.util.concurrent.ExecutorService REEL_PERSIST_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * v985: write the Firebase-resolved reel-share fields (thumb URL / owner photo / username / caption)
     * back to Room (only fills columns that are still empty), so the next chat open resolves
     * everything locally with zero network round-trips.
     */
    private static void persistReelShareResolved(android.content.Context appCtx, String msgId,
                                                 String thumb, String ownerPhoto, String username, String caption) {
        if (appCtx == null || msgId == null || msgId.isEmpty()) return;
        final boolean any = (thumb != null && !thumb.isEmpty()) || (ownerPhoto != null && !ownerPhoto.isEmpty())
                || (username != null && !username.isEmpty()) || (caption != null && !caption.isEmpty());
        if (!any) return;
        REEL_PERSIST_EXECUTOR.execute(() -> {
            try {
                com.callx.app.db.AppDatabase.getInstance(appCtx).messageDao()
                        .updateReelShareResolved(msgId, thumb, ownerPhoto, username, caption);
            } catch (Throwable ignored) { /* best effort */ }
        });
    }

    /** Callback for {@link #decodeB64ThumbAsync}; bitmap is null on decode failure. */
    private interface B64ThumbCallback {
        void onDecoded(android.graphics.Bitmap bitmap);
    }

    /**
     * Cache-hit fast path resolves synchronously (no thread hop). On a miss,
     * decodes off the main thread on a single background executor and posts
     * the result (caching it first) back via the main-thread handler. Never
     * blocks the calling thread.
     */
    private static void decodeB64ThumbAsync(
            String base64,
            String poolKey,
            android.util.LruCache<String, android.graphics.Bitmap> cache,
            B64ThumbCallback cb) {
        android.graphics.Bitmap hit = cache.get(poolKey);
        if (hit != null && !hit.isRecycled()) {
            cb.onDecoded(hit);
            return;
        }
        B64_DECODE_EXECUTOR.execute(() -> {
            android.graphics.Bitmap decoded = null;
            try {
                byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.NO_WRAP);
                // v923: bounded decode (hostile/huge-dimension JPEG can't OOM); no-op for normal thumbs
                android.graphics.BitmapFactory.Options bo = new android.graphics.BitmapFactory.Options();
                bo.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bo);
                int smp = 1;
                while (Math.max(bo.outWidth, bo.outHeight) / smp > 1024) smp *= 2;
                bo.inJustDecodeBounds = false;
                bo.inSampleSize = smp;
                decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bo);
                if (decoded != null) { try { decoded.prepareToDraw(); } catch (Throwable ignored2) { } }
            } catch (Exception ignored) { /* cb receives null below */ }
            final android.graphics.Bitmap result = decoded;
            if (result != null) cache.put(poolKey, result);
            B64_DECODE_MAIN_HANDLER.post(() -> cb.onDecoded(result));
        });
    }

    // ── v923 reply-quote thumbnail fast path ─────────────────────────────
    private static final int REPLY_SYNC_DECODE_MAX_CHARS = 8192; // ~6KB JPEG: <1ms decode, safe on main thread
    private static final int REPLY_THUMB_MAX_SIDE = 256;          // bounds guard vs. hostile "tiny file, huge dims" JPEG
    private static final java.util.HashMap<String, java.util.ArrayList<B64ThumbCallback>> REPLY_INFLIGHT =
            new java.util.HashMap<>(); // main-thread only
    private static final java.util.concurrent.ExecutorService REPLY_DECODE_EXECUTOR =
            java.util.concurrent.Executors.newFixedThreadPool(2);

    /** v1409: source (url or base64) -> pool key, so rebinds don't concat a new String. */
    private static final android.util.LruCache<String, String> REPLY_KEYS = new android.util.LruCache<>(64);

    private static String replyThumbKey(String b64) {
        String key = REPLY_KEYS.get(b64);
        if (key == null) {
            key = poolKey("b64r:" + b64.hashCode() + ':' + b64.length(), 88, 88);
            REPLY_KEYS.put(b64, key);
        }
        return key;
    }

    private static String replyUrlKey(String url) {
        String key = REPLY_KEYS.get(url);
        if (key == null) {
            key = poolKey(url, 88, 88);
            REPLY_KEYS.put(url, key);
        }
        return key;
    }

    /** Bounded decode: never allocates more than REPLY_THUMB_MAX_SIDE^2 px, whatever the JPEG header claims. */
    private static Bitmap decodeReplyThumbBounded(String b64) {
        try {
            byte[] bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / sample > REPLY_THUMB_MAX_SIDE) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (bmp != null) { try { bmp.prepareToDraw(); } catch (Throwable ignored) { } }
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Returns the bitmap synchronously when available (pool hit, or tiny thumb decoded inline).
     * Otherwise returns null and delivers via {@code cb} on the main thread; concurrent requests for the
     * same content share a single decode. Call on the main thread only.
     */
    @Nullable
    private static Bitmap resolveReplyThumb(String b64, B64ThumbCallback cb) {
        final String key = replyThumbKey(b64);
        Bitmap hit = REPLY_THUMB_BITMAP_CACHE.get(key);
        if (hit != null && !hit.isRecycled()) return hit;
        if (b64.length() <= REPLY_SYNC_DECODE_MAX_CHARS) {
            Bitmap bmp = decodeReplyThumbBounded(b64);
            if (bmp != null) REPLY_THUMB_BITMAP_CACHE.put(key, bmp);
            return bmp;
        }
        java.util.ArrayList<B64ThumbCallback> waiters = REPLY_INFLIGHT.get(key);
        if (waiters != null) { waiters.add(cb); return null; }
        waiters = new java.util.ArrayList<>(2);
        waiters.add(cb);
        REPLY_INFLIGHT.put(key, waiters);
        REPLY_DECODE_EXECUTOR.execute(() -> {
            final Bitmap bmp = decodeReplyThumbBounded(b64);
            if (bmp != null) REPLY_THUMB_BITMAP_CACHE.put(key, bmp);
            B64_DECODE_MAIN_HANDLER.post(() -> {
                java.util.ArrayList<B64ThumbCallback> ws = REPLY_INFLIGHT.remove(key);
                if (ws == null) return;
                for (int i = 0; i < ws.size(); i++) ws.get(i).onDecoded(bmp);
            });
        });
        return null;
    }

    /**
     * SENDER prewarm: call off-main right after the quote thumb is built, so the sent bubble's first
     * bind is a sync pool hit (no pop-in). Same content key as the bind path.
     */
    public static void prewarmReplyThumb(@Nullable String b64) {
        if (b64 == null || b64.isEmpty()) return;
        final String key = replyThumbKey(b64);
        Bitmap hit = REPLY_THUMB_BITMAP_CACHE.get(key);
        if (hit != null && !hit.isRecycled()) return;
        Bitmap bmp = decodeReplyThumbBounded(b64);
        if (bmp != null) REPLY_THUMB_BITMAP_CACHE.put(key, bmp);
    }

    /**
     * v877 — SENDER: put the local first frame (file://) into the media pool BEFORE the pending bubble is
     * inserted, so the bubble's very first bind is a sync pool hit (real frame, final bitmap) and the
     * canvas records ONCE (no lazy Glide load -> no second record). Call from a background thread.
     */
    public static void prewarmLocalVideoThumb(@Nullable String fileUri, @Nullable String filePath) {
        if (fileUri == null || filePath == null) return;
        try {
            android.graphics.Bitmap existing = MEDIA_BITMAP_CACHE.get(fileUri);
            if (existing != null && !existing.isRecycled()) return;
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inPreferredConfig = android.graphics.Bitmap.Config.RGB_565;
            android.graphics.Bitmap b = android.graphics.BitmapFactory.decodeFile(filePath, o);
            if (b != null) {
                try { b.prepareToDraw(); } catch (Throwable ignored) { } // v878: GPU upload before first draw
                MEDIA_BITMAP_CACHE.put(fileUri, b);
            }
        } catch (Throwable ignored) { /* best effort: bind falls back to the Glide path */ }
    }

    // ── DASHBOARD WIRING (Settings → Storage & Cache / CacheStatsActivity) ──
    // That screen only reads com.callx.app.cache.CacheManager's MemoryCache/
    // DiskCache — a completely separate tier from the decoded bitmap pools and
    // Glide's own disk cache used everywhere above. Result: real thumbnail
    // traffic (reel-seen/status-seen bubble, image/video bubbles, reel-share
    // avatar+thumb, contact avatar) never showed up there — "0% hits" even
    // after 1000+ messages, because none of it was ever recorded. These two
    // helpers mirror the outcome into CacheManager so the dashboard reflects
    // reality. They do NOT change caching behavior — the local pool / Glide
    // disk cache remain the actual fast path; this is bookkeeping only.
    private static final java.util.concurrent.ExecutorService DASHBOARD_DISK_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.Set<String> DASHBOARD_ENCODE_INFLIGHT =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Call when an existing pool/cache hit is served, so MemoryCache's hit counter is honest. */
    private static void dashboardRecordHit(Context ctx, String key) {
        if (key == null || key.isEmpty()) return;
        com.callx.app.cache.CacheDashboardStats.getInstance(ctx).recordMemoryHit(key);
    }

    /** Call once a bitmap is freshly decoded, so Memory+Disk tiers both pick it up. */
    private static void dashboardRecordDecoded(Context ctx, String key, Bitmap bmp) {
        if (key == null || key.isEmpty() || bmp == null || bmp.isRecycled()) return;
        com.callx.app.cache.CacheManager cm = com.callx.app.cache.CacheManager.getInstance(ctx.getApplicationContext());
        cm.getMemoryCache().put("thumb_" + key, bmp);
        com.callx.app.cache.CacheDashboardStats.getInstance(ctx)
                .recordMemoryEntry(key, bmp.getByteCount());
        if (BubbleBitmapPipeline.isOwned(bmp)) {
            // PERF (v611): app-owned bitmap is never recycled by anyone else, so the
            // disk-exists stat, the JPEG encode (several ms) AND the write can all
            // leave the main thread. A bitmap that is still Glide's has to be
            // encoded inline below (Glide may reclaim it as soon as we return).
            if (!DASHBOARD_ENCODE_INFLIGHT.add(key)) return;
            DASHBOARD_DISK_EXECUTOR.execute(() -> {
                try {
                    if (cm.getDiskCache().exists(key) || bmp.isRecycled()) return;
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out);
                    cm.getDiskCache().save(key, out.toByteArray());
                } catch (Throwable ignored) {
                } finally {
                    DASHBOARD_ENCODE_INFLIGHT.remove(key);
                }
            });
            return;
        }
        if (cm.getDiskCache().exists(key)) return; // already recorded once — don't re-encode every rebind
        // Compress synchronously here (bitmap is guaranteed non-recycled on this
        // callback thread); only the disk WRITE is pushed to a background thread.
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos);
        byte[] bytes = bos.toByteArray();
        DASHBOARD_DISK_EXECUTOR.execute(() -> {
            try { cm.getDiskCache().save(key, bytes); } catch (Exception ignored) {}
        });
    }

    // ── PERF #4: Density-aware thumbnail pixel size ───────────────────────
    // Replaces hard-coded override(480, 480) throughout.  MEDIA_MAX_WIDTH_DP
    // in MessageBubbleCanvasView is 260dp — on an xhdpi device (2×) that is
    // 520px, on xxhdpi (3×) 780px.  480px was UNDER-sampling on every modern
    // mid-range phone, wasting quality without saving much RAM.  We compute
    // the real pixel size once, adding a 10% upscale margin for the JPEG
    // chroma sub-sampling boundary, then cap at 80% of the screen width so
    // we don't load a massive bitmap for a narrow bubble on a tablet.
    // volatile write is safe: worst case two threads compute the same value.
    private static volatile int sThumbPx = 0;
    static int thumbPx(android.content.Context ctx) {
        if (sThumbPx > 0) return sThumbPx;
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        // PERF (low-end tier): a RAM-constrained device (see DeviceTier)
        // decodes+holds the same bubble thumbnails at a smaller target —
        // fewer pixels to decode, less native-heap/GC pressure while
        // scrolling, at a still-perfectly-readable chat-bubble size.
        boolean lowRam = com.callx.app.utils.DeviceTier.isLowRamDevice(ctx);
        float marginMultiplier = lowRam ? 0.75f : 1.10f; // 260dp + margin (or shrink, on low-RAM)
        int floorPx = lowRam ? 240 : 320;
        int computed = (int) Math.min(
                260f * dm.density * marginMultiplier,
                dm.widthPixels * 0.80f);             // cap at 80% screen width
        sThumbPx = Math.max(computed, floorPx);
        return sThumbPx;
    }

    // PERF FIX: GIF/sticker bubbles render into a FIXED 180dp square
    // (MessageBubbleCanvasView.MEDIA_SIZE_DP — see bindGif()/bindSticker(),
    // both explicitly reuse the single-image 180dp slot). The Glide loads
    // below used to hardcode .override(720, 720) regardless of density —
    // on a 1x/1.5x/2x device that's 2-4x more pixels than the 180dp slot
    // will ever display, so every GIF/sticker paid for a needlessly large
    // decode (extra native heap + slower first-frame + more GC pressure
    // while scrolling past several GIF/sticker bubbles in a row).
    // gifStickerPx() targets the real 180dp slot with a 15% headroom
    // margin (covers minor upscale/anti-alias blur on hi-dpi screens)
    // instead of a fixed guess, same density-aware pattern as thumbPx().
    private static volatile int sGifStickerPx = 0;
    static int gifStickerPx(android.content.Context ctx) {
        if (sGifStickerPx > 0) return sGifStickerPx;
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int computed = (int) (180f * dm.density * 1.15f); // 180dp slot + 15% margin
        sGifStickerPx = Math.max(computed, 200);           // sane floor for very low density
        return sGifStickerPx;
    }
    // PERF: sticker slot is a fixed 150dp square (MessageBubbleCanvasView.STICKER_SLOT_DP).
    // Decode exactly that (no 180dp+15% GIF budget): ~30% fewer pixels per sticker.
    private static volatile int sStickerPx = 0;
    static int stickerPx(android.content.Context ctx) {
        int v = sStickerPx;
        if (v > 0) return v;
        float d = ctx.getResources().getDisplayMetrics().density;
        v = Math.max(Math.round(com.callx.app.conversation.canvas.MessageBubbleCanvasView.STICKER_SLOT_DP * d), 128);
        sStickerPx = v;
        return v;
    }

    /**
     * Sticker decode on BubbleBitmapPipeline (app-owned bitmap, ARGB_8888/HARDWARE for PNG/WebP so
     * alpha survives — never RGB_565). Fills STICKER_BITMAP_CACHE; the aspect cache and the
     * dashboard JPEG encode are skipped on purpose (fixed square slot; JPEG would flatten alpha).
     */
    // One decode per sticker file no matter how many binds ask (rebind / fast scroll / same sticker
    // in many rows): later binds just join the waiter list. Decode is never dropped (KB-sized,
    // result lands in the pool), so the map can't leak an entry.
    private static final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.CopyOnWriteArrayList<Object[]>> STICKER_WAITERS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private void loadStickerOwned(final Context ctx, final VH h, final java.io.File file,
                                  final int token, final String poolKey) {
        h.cancelBitmapSlot(glide(ctx), TARGET_CANVAS_PRIMARY);
        final java.util.concurrent.CopyOnWriteArrayList<Object[]> mine =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        mine.add(new Object[]{h, token});
        final java.util.concurrent.CopyOnWriteArrayList<Object[]> existing =
                STICKER_WAITERS.putIfAbsent(poolKey, mine);
        if (existing != null) { existing.add(new Object[]{h, token}); return; }
        final int px = stickerPx(ctx);
        BubbleBitmapPipeline.decodeFile(file, px, px, null, new BubbleBitmapPipeline.Callback() {
            @Override public void onDecoded(@NonNull Bitmap owned) {
                STICKER_WAITERS.remove(poolKey);
                putBitmapSafely(STICKER_BITMAP_CACHE, poolKey, owned);
                for (Object[] w : mine) {
                    final VH wh = (VH) w[0];
                    if (wh.canvasBindToken == (Integer) w[1] && wh.canvasView != null) {
                        wh.canvasView.setStickerBitmap(owned);
                    }
                }
            }
            @Override public void onFailed() { STICKER_WAITERS.remove(poolKey); }
        });
    }

    // PERF: seen-bubble ("watched your reel" / "seen your status" system
    // row) avatar + thumbnail Glide loads used a hardcoded
    // .override(96, 96) / .override(240, 240) regardless of density — same
    // problem gifStickerPx()/thumbPx() above already fixed for other
    // bubbles. The avatar only ever renders at
    // MessageBubbleCanvasView.SEEN_AVATAR_SIZE_DP (36dp) and the thumbnail
    // at SEEN_THUMB_W_DP×SEEN_THUMB_H_DP (120×80dp, non-square) — decoding
    // a fixed 96px/240px square on every density wastes memory+time on
    // hi-dpi screens and under-decodes on low-dpi ones. Compute the real
    // pixel target once (with a small upscale margin) and cache it, same
    // density-aware pattern as thumbPx()/gifStickerPx().
    // NOTE: mirrors MessageBubbleCanvasView.SEEN_AVATAR_SIZE_DP (36f) /
    // SEEN_THUMB_W_DP (120f) / SEEN_THUMB_H_DP (80f) — those are
    // package-private to com.callx.app.conversation.canvas, so the literal
    // dp values are duplicated here rather than widening their visibility
    // just for this. Keep in sync if the seen-bubble layout constants change.
    private static final float SEEN_AVATAR_SIZE_DP_MIRROR = 36f;
    private static final float SEEN_THUMB_W_DP_MIRROR = 120f;
    private static final float SEEN_THUMB_H_DP_MIRROR = 80f;

    /** ChatAvatarBinder.bindBitmap()'s tier for the seen-bubble's ~36dp
     *  avatar -- default TIER_INLINE (24dp) would under-resolve this. */
    private static final com.callx.app.utils.AvatarSizeTier SEEN_AVATAR_TIER =
            com.callx.app.utils.AvatarSizeTier.forViewSizeDp(36);

    private static volatile int sSeenAvatarPx = 0;
    static int seenAvatarPx(android.content.Context ctx) {
        if (sSeenAvatarPx > 0) return sSeenAvatarPx;
        float density = ctx.getResources().getDisplayMetrics().density;
        int computed = (int) (SEEN_AVATAR_SIZE_DP_MIRROR * density * 1.15f); // 36dp slot + 15% margin
        sSeenAvatarPx = Math.max(computed, 48); // sane floor for very low density
        return sSeenAvatarPx;
    }

    private static volatile int sSeenThumbPxW = 0;
    private static volatile int sSeenThumbPxH = 0;
    static int seenThumbPxW(android.content.Context ctx) {
        if (sSeenThumbPxW == 0) seenThumbPx(ctx);
        return sSeenThumbPxW;
    }
    static int seenThumbPxH(android.content.Context ctx) {
        if (sSeenThumbPxH == 0) seenThumbPx(ctx);
        return sSeenThumbPxH;
    }
    // PERF ADV: media-group grid cells (multi_media bubbles) decoded a
    // hardcoded .override(240, 240) for EVERY cell regardless of the actual
    // on-screen slot — same class of bug thumbPx()/gifStickerPx()/
    // seenThumbPx() above already fixed for other bubble types, just not
    // yet applied here. The grid's real per-cell size varies a lot by item
    // count (see MediaGroupLayoutHelper / MessageBubbleCanvasView's GROUP_*
    // dp constants):
    //   - 2 items (pair)      → 118dp square
    //   - 3 items             → top cell 240×140dp, bottom two 116dp square
    //   - 4 items (2×2)       → 118dp square
    //   - 5+ items (3×3 grid) → only 78dp square
    // A flat 240px decode is ~2-3x oversized for the dense 3×3 case (78dp)
    // — wasted native-heap memory and slower decode on every image in
    // every dense grid — while under-sampling the bigger pair/3-item/2×2
    // slots on high-density phones (blurrier than it should be).
    // groupCellPx() computes the real px target per (total, index) — the
    // 3-item layout is the one case where index matters, since its top
    // cell isn't the same size as the two below it.
    // NOTE: mirrors MessageBubbleCanvasView's package-private GROUP_PAIR_CELL /
    // GROUP_THREE_TOP_W / GROUP_THREE_TOP_H / GROUP_THREE_BOT / GROUP_GRID2_CELL /
    // GROUP_GRID3_CELL dp constants — duplicated here (same pattern as the
    // SEEN_*_DP_MIRROR constants above) rather than widening their
    // visibility just for this. Keep in sync if those layout constants change.

    /** Real px size for one media-group grid cell, given the group's total
     *  item count and this cell's index. Same 15% headroom margin as
     *  thumbPx()/gifStickerPx()/seenThumbPx() above, floored so a very
     *  low-density device never decodes below a sane minimum. */
    static int[][] groupCellPxAll(android.content.Context ctx,
                                  java.util.List<java.util.Map<String, Object>> items) {
        final float density = ctx.getResources().getDisplayMetrics().density;
        final int n = Math.min(items != null ? items.size() : 0, com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE);
        final int[][] res = new int[n][];
        if (n == 0) return res;
        final float[] asp = new float[n];
        for (int i = 0; i < n; i++) {
            java.util.Map<String, Object> it = items.get(i);
            Object mt = it != null ? it.get("mediaType") : null;
            asp[i] = ("audio".equals(mt) || "file".equals(mt)) ? 1f : com.callx.app.conversation.canvas.MediaGroupLayout.aspectOf(it);
        }
        final float[] out = new float[com.callx.app.conversation.canvas.MediaGroupLayout.outLength()];
        // SAME function the bubble uses to place the cells -> decode target == drawn cell size.
        com.callx.app.conversation.canvas.MediaGroupLayout.compute(asp, n, density, out);
        for (int i = 0; i < n; i++) {
            final int o = 2 + 4 * i;
            int w = Math.max((int) Math.ceil(out[o + 2] - out[o]), 60);   // v1320: decode = drawn cell, no headroom
            int h = Math.max((int) Math.ceil(out[o + 3] - out[o + 1]), 60);
            res[i] = new int[]{w, h};
        }
        return res;
    }

    /** v1060: CDN thumb long-side bucket for an album cell (decode px incl. 15% headroom -> 240/360/480/720/960). */
    static int albumThumbSide(int[] cellPx, float aspect) {
        // v1321: the cell shows a center-CROP, so the photo must cover BOTH cell axes. c_limit sizes the photo's
        // LONG side: landscape (ar>=1) needs max(cellW, cellH*ar); portrait needs max(cellH, cellW/ar). Sizing by the
        // cell's long side alone left tall screenshots / wide photos short on the cropped axis (stretched, soft).
        // 15% headroom stays on the CDN source only. Unknown aspect (1) = the old square behaviour.
        int need = 240;
        if (cellPx != null) {
            final float ar = aspect > 0f ? aspect : 1f;
            final float cw = cellPx[0], ch = cellPx[1];
            final float longSide = ar >= 1f ? Math.max(cw, ch * ar) : Math.max(ch, cw / ar);
            need = (int) (longSide * 1.15f);
        }
        if (need <= 240) return 240;
        if (need <= 360) return 360;
        if (need <= 480) return 480;
        if (need <= 720) return 720;
        if (need <= 960) return 960;
        return 1280;
    }

    /** v1060: the ONE derived album thumb URL (bind + look-ahead preload must agree, or the preload warms a different variant). */
    static String albumDerivedThumbUrl(String cellUrl, int[] cellPx, float aspect) {
        return com.callx.app.utils.CloudinaryUploader.deriveLimitThumbUrl(cellUrl, albumThumbSide(cellPx, aspect), "webp");
    }

    /** Single-cell variant (tap-to-download path). */
    static int[] groupCellPx(android.content.Context ctx,
                             java.util.List<java.util.Map<String, Object>> items, int index) {
        int[][] all = groupCellPxAll(ctx, items);
        if (index >= 0 && index < all.length) return all[index];
        return new int[]{60, 60};
    }

    /** v1056: shared all-false array for SENT groups' setGroupDownloadGate() (read-only; never written). */
    private static final boolean[] GROUP_ALL_FALSE = new boolean[com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE];

    /** v1056: per-Message memo for an album row: the GridItem list + the per-cell decode px. */
    private static final class GroupBindCache {
        java.util.List<java.util.Map<String, Object>> src;
        int size;
        float density;
        java.util.List<com.callx.app.conversation.canvas.GridItem> grid;
        int[][] px;
        String[] sfx;   // "@WxH" per cell: pool-key suffix built once (was 3 concats per cell per bind)
    }

    /**
     * Returns the memoized {@link GroupBindCache} for {@code m}, rebuilding it only when the media list identity,
     * its size or the display density changed. Same GridItem content + same px as the old per-bind code.
     */
    private static GroupBindCache groupBindCache(android.content.Context ctx, Message m,
                                                 java.util.List<java.util.Map<String, Object>> items) {
        final float density = ctx.getResources().getDisplayMetrics().density;
        final int total = items != null ? items.size() : 0;
        final Object cached = m.cachedGroupBind;
        if (cached instanceof GroupBindCache) {
            final GroupBindCache c = (GroupBindCache) cached;
            if (c.src == items && c.size == total && c.density == density) return c;
        }
        final int visible = Math.min(total, com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE);
        // v1057: a paging reload hands us a fresh Message with a freshly parsed mediaItems list (identity miss above).
        // Look the album up by message id and, if every visible cell still matches by content, adopt that entry
        // (no GridItem / px rebuild).
        final String lruKey = m.messageId != null ? m.messageId : m.id;
        if (lruKey != null && items != null) {
            final GroupBindCache hit = GROUP_BIND_LRU.get(lruKey);
            if (hit != null && hit.size == total && hit.density == density && hit.grid.size() == visible) {
                boolean same = true;
                for (int i = 0; i < visible && same; i++) same = gridCellMatches(hit.grid.get(i), items.get(i));
                if (same) {
                    hit.src = items;
                    m.cachedGroupBind = hit;
                    return hit;
                }
            }
        }
        final java.util.ArrayList<com.callx.app.conversation.canvas.GridItem> grid = new java.util.ArrayList<>(visible);
        for (int i = 0; i < visible; i++) {
            java.util.Map<String, Object> item = items.get(i);
            Object mtObj = item.get("mediaType");
            String mt = mtObj instanceof String ? (String) mtObj : "";
            boolean isVideoCell = "video".equals(mt);
            boolean isAudioCell = "audio".equals(mt);
            boolean isFileCell  = "file".equals(mt);
            Object durObj = item.get("duration");
            String dur = durObj instanceof String ? (String) durObj : null;
            Object capObj = item.get("caption");
            String cap = capObj instanceof String ? (String) capObj : null;
            // Label under the glyph for audio/file cells — audio duration (falls back to "Audio"),
            // or file name (falls back to "File") — mirrors MediaGroupLayoutHelper.buildCell().
            String cellLabel = null;
            if (isAudioCell) {
                cellLabel = (dur == null || dur.isEmpty()) ? "Audio" : dur;
            } else if (isFileCell) {
                Object fnObj = item.get("fileName");
                String fn = fnObj instanceof String ? (String) fnObj : null;
                cellLabel = (fn == null || fn.isEmpty()) ? "File" : fn;
            }
            grid.add(new com.callx.app.conversation.canvas.GridItem(
                    isVideoCell, isAudioCell, isFileCell, dur, cap, cellLabel,
                    (isAudioCell || isFileCell) ? 1f : com.callx.app.conversation.canvas.MediaGroupLayout.aspectOf(item)));
        }
        final GroupBindCache c = new GroupBindCache();
        c.src = items;
        c.size = total;
        c.density = density;
        c.grid = grid;
        c.px = groupCellPxAll(ctx, items);
        c.sfx = new String[c.px.length];
        for (int i = 0; i < c.px.length; i++) c.sfx[i] = "@" + c.px[i][0] + "x" + c.px[i][1];
        m.cachedGroupBind = c;
        if (lruKey != null) GROUP_BIND_LRU.put(lruKey, c);
        return c;
    }

    /** v1057: album memo shared across Message instances of the same id (paging reload). ~48 recent albums. */
    private static final android.util.LruCache<String, GroupBindCache> GROUP_BIND_LRU =
            new android.util.LruCache<>(48);

    /** Same derivation as the GridItem builder in groupBindCache(), compared field by field (no allocation). */
    private static boolean gridCellMatches(com.callx.app.conversation.canvas.GridItem g, java.util.Map<String, Object> item) {
        if (item == null) return false;
        Object mtObj = item.get("mediaType");
        String mt = mtObj instanceof String ? (String) mtObj : "";
        final boolean v = "video".equals(mt), a = "audio".equals(mt), f = "file".equals(mt);
        if (g.isVideo != v || g.isAudio != a || g.isFile != f) return false;
        Object durObj = item.get("duration");
        String dur = durObj instanceof String ? (String) durObj : null;
        Object capObj = item.get("caption");
        String cap = capObj instanceof String ? (String) capObj : null;
        if (!java.util.Objects.equals(g.duration, dur) || !java.util.Objects.equals(g.caption, cap)) return false;
        String label = null;
        if (a) label = (dur == null || dur.isEmpty()) ? "Audio" : dur;
        else if (f) {
            Object fnObj = item.get("fileName");
            String fn = fnObj instanceof String ? (String) fnObj : null;
            label = (fn == null || fn.isEmpty()) ? "File" : fn;
        }
        if (!java.util.Objects.equals(g.label, label)) return false;
        final float asp = (a || f) ? 1f : com.callx.app.conversation.canvas.MediaGroupLayout.aspectOf(item);
        return g.aspect == asp;
    }

    // v1057: album look-ahead. ChatMediaPreloader preloads ONE url per row at 200x200, which never matched an album
    // cell's real (layout-derived) decode size, so albums were not preloaded at all. This warms each RECEIVED,
    // not-yet-local cell with the exact request bind() will issue (same url derivation, THUMB_RGB565, override px).
    private final java.util.HashSet<String> albumPreloaded = new java.util.HashSet<>();

    /** Called by ChatMediaPreloader for every row in its look-ahead window. Cheap no-op for non-albums. */
    public void preloadAlbumAt(@NonNull Context ctx, int position) {
        if (position < 0 || position >= getItemCount()) return;
        final Message m = peek(position);
        if (m == null || !"multi_media".equals(m.type) || m.mediaItems == null || m.mediaItems.isEmpty()) return;
        if (Boolean.TRUE.equals(m.deleted)) return;
        final boolean sentAlbum = currentUid != null && currentUid.equals(m.senderId);
        final String id = m.messageId != null ? m.messageId : m.id;
        if (id != null) {
            if (albumPreloaded.contains(id)) return;
            if (albumPreloaded.size() > 64) albumPreloaded.clear();
            albumPreloaded.add(id);
        }
        final java.util.List<java.util.Map<String, Object>> items = m.mediaItems;
        final GroupBindCache gbc = groupBindCache(ctx, m, items);   // also warms the bind memo
        final int visible = Math.min(items.size(), com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE);
        final com.bumptech.glide.RequestManager gm = glide(ctx);
        for (int i = 0; i < visible && i < gbc.px.length; i++) {
            final java.util.Map<String, Object> item = items.get(i);
            final Object mtObj = item.get("mediaType");
            final String mediaType = mtObj instanceof String ? (String) mtObj : "image";
            if ("audio".equals(mediaType) || "file".equals(mediaType)) continue;
            final Object urlObj = item.get("url"), thumbObj = item.get("thumbUrl");
            final String cellUrl = urlObj instanceof String ? (String) urlObj : "";
            final String cellThumb = thumbObj instanceof String ? (String) thumbObj : "";
            final boolean isImageCell = "image".equals(mediaType);
            // v1059: local cells (received+downloaded, or sent with local original) used to be skipped here, so they
            // were first decoded at bind time. Pre-decode them off-thread straight into MEDIA_GRID_BITMAP_CACHE
            // (same key bind() reads: path + px suffix) -> bind becomes a sync cache hit, no blank flash.
            final java.io.File localFile = !isImageCell ? null
                    : (sentAlbum ? sentCellFile(ctx, item, cellUrl)
                                 : (cellUrl.isEmpty() ? null : getCachedFileFast(ctx, cellUrl)));
            if (localFile != null) {
                final String lkey = localFile.getAbsolutePath() + gbc.sfx[i];
                if (MEDIA_GRID_BITMAP_CACHE.get(lkey) == null) {
                    preDecodeGridCell(lkey, localFile, gbc.px[i][0], gbc.px[i][1]);
                }
                continue;
            }
            if (sentAlbum) continue; // sent without a usable local file: bind() loads the remote thumb itself
            final String loadUrl;
            if (!cellThumb.isEmpty()) loadUrl = cellThumb;
            else if (isImageCell && !cellUrl.isEmpty()) loadUrl = albumDerivedThumbUrl(cellUrl, gbc.px[i], com.callx.app.conversation.canvas.MediaGroupLayout.aspectOf(item));
            else continue; // video without thumb: never pull the raw mp4 for a look-ahead
            final int[] px = gbc.px[i];
            if (MEDIA_GRID_BITMAP_CACHE.get(poolKey(loadUrl, px[0], px[1])) != null) continue;
            if (!isHttpUrl(loadUrl)) continue;
            // v1321: download (disk) then pre-decode with the SAME cover decode + key bind() reads -> bind = sync pool hit.
            final String pkey = poolKey(loadUrl, px[0], px[1]);
            final int pw = px[0], ph = px[1];
            gm.downloadOnly().load(loadUrl).into(new com.bumptech.glide.request.target.CustomTarget<java.io.File>() {
                @Override public void onResourceReady(@NonNull java.io.File f,
                        @Nullable com.bumptech.glide.request.transition.Transition<? super java.io.File> t) {
                    preDecodeGridCell(pkey, f, pw, ph);
                }
                @Override public void onLoadCleared(@Nullable android.graphics.drawable.Drawable p) { }
            });
        }
    }

    private static void seenThumbPx(android.content.Context ctx) {
        float density = ctx.getResources().getDisplayMetrics().density;
        sSeenThumbPxW = Math.max((int) (SEEN_THUMB_W_DP_MIRROR * density * 1.15f), 100);
        sSeenThumbPxH = Math.max((int) (SEEN_THUMB_H_DP_MIRROR * density * 1.15f), 70);
    }

    // ── Payload key for presence-only updates (viewing-dot / reply-glow /
    //    playing-badge) — lets setViewingMessageIds() etc. refresh just
    //    those three views instead of re-running the entire bindMessage()
    //    (Glide reloads, Linkify, GradientDrawable alloc, CountDownTimer
    //    restart...) every time a presence broadcast comes in. See
    //    bindPresenceOnly() and the payload check in onBindViewHolder().
    static final String PAYLOAD_PRESENCE = "presence";
    /** Payload for a live upload-percentage tick — see onMediaUploadProgress(). */
    static final String PAYLOAD_MEDIA_PROGRESS = "media_progress";
    /** v878: a RECEIVED video's file turned out to be on device -> only clear its download gate (no full rebind). */
    static final String PAYLOAD_VIDEO_LOCAL = "video_local";
    /** v603: a cell of a SENT media group changed upload state / percentage — refresh only its overlay. */
    static final String PAYLOAD_GROUP_UPLOAD = "group_upload";
    /**
     * Selection-only repaint. The selection state changes alpha/background on
     * the holder, not message content, so a full bind would unnecessarily
     * reload media, relink text and rebuild canvas state.
     */
    static final String PAYLOAD_SELECTION = "selection";
    /**
     * Theme-only repaint. Canvas holders can refresh their paints in place;
     * legacy holders use the existing full bind as a correctness fallback for
     * their many theme-dependent child views.
     */
    static final String PAYLOAD_THEME = "theme";
    // v929: bubble-colour-only refresh; rows already on the current colour version skip it entirely.
    static final String PAYLOAD_BUBBLE_COLOR = "bubblecolor";
    /** Live upload % per message id, for WhatsApp-style local-first media
     *  bubbles — see ChatMediaController#uploadAndSend()/MediaUploadProgressTracker. */
    private final MediaUploadProgressTracker uploadProgressTracker = new MediaUploadProgressTracker();

    // ── Local-first sent-media availability cache ────────────────────────
    // BUGFIX: LocalMediaAvailability.isAvailable() does a real ContentResolver
    // round-trip (openFileDescriptor) for content:// Uris — calling that
    // SYNCHRONOUSLY on every single onBindViewHolder() for every sent image
    // (including old ones scrolled past during initial chat load) blocked
    // the main thread just often enough to stall the live upload-percentage
    // ticks and the failed/tap-to-retry gate for whichever row happened to
    // be mid-upload at the same time. Now computed once per mediaLocalPath
    // on a background thread and cached; the bind uses the cached verdict
    // (defaulting to "not yet known" → falls back to fullUrl for that one
    // frame) and only refreshes the row once the real answer is in.
    // Bounded because content:// paths can be unique for every attachment
    // opened in a long-lived process. android.util.LruCache synchronizes its
    // get/put operations, so the background availability worker and the main
    // thread can share it without retaining an unbounded path set.
    private static final android.util.LruCache<String, Boolean> LOCAL_AVAIL_CACHE =
            new android.util.LruCache<>(256);
    private static final java.util.concurrent.ExecutorService LOCAL_AVAIL_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    // Avoid queueing the same ContentResolver probe once per recycled bind
    // while the first probe is still in flight.
    private static final java.util.Set<String> LOCAL_AVAIL_IN_FLIGHT =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<>());

    // Telegram-style chat-wide media gallery (see showMediaActionSheet's
    // VIEW case) — builds the swipeable all-media list off the UI thread
    // right as the viewer is about to open. Separate single-thread pool
    // from LOCAL_AVAIL_EXECUTOR above so a slow local-file-availability
    // check never blocks a gallery open (or vice versa).
    private static final java.util.concurrent.ExecutorService GALLERY_BUILD_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * #3 Precompute on chat open (silent warm-up): called by ChatActivity
     * right after chatId is known, so the chat-wide gallery list is
     * already sitting in ChatMediaGalleryBuilder's cache by the time the
     * user actually taps a photo/video — tap-to-open then hits the same
     * peek() fast path openChatMediaViewer() uses, with zero extra
     * latency. Runs on the same single-thread GALLERY_BUILD_EXECUTOR as
     * the real tap path (so a warm-up in flight and a genuine tap never
     * race each other onto two DB reads at once — the tap's own peek()
     * afterwards will simply see the now-populated cache), and skips
     * itself entirely if the chat is already cached and fresh.
     */
    public static void warmUpChatMediaGallery(Context ctx, @Nullable String chatId) {
        if (chatId == null || ctx == null) return;
        com.callx.app.utils.ChatMediaGalleryWarmer.ensure(ctx, chatId); // keeps the cache verified fresh -> zero-hop taps
        // PERF: build one idle ExoPlayer for the pool while the main thread
        // is idle (ExoPlayer must be built on the main looper), so the first
        // video-bubble tap doesn't pay the construction cost.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            final Context appCtx = ctx.getApplicationContext();
            android.os.Looper.myQueue().addIdleHandler(() -> {
                try { com.callx.app.utils.ExoPlayerPool.prewarm(appCtx); } catch (Throwable ignored) {}
                return false;
            });
        }
        GALLERY_BUILD_EXECUTOR.execute(() -> {
            try {
                com.callx.app.db.dao.MessageDao dao =
                        com.callx.app.db.AppDatabase.getInstance(ctx).messageDao();
                com.callx.app.db.ChatMediaFreshness freshness = dao.getChatMediaFreshness(chatId);
                // Already cached & fresh — nothing to warm up.
                if (com.callx.app.utils.ChatMediaGalleryBuilder.peek(chatId, freshness, null, -1) != null) {
                    return;
                }
                java.util.List<com.callx.app.db.ChatMediaRow> rows = dao.getChatMediaRows(chatId);
                com.callx.app.utils.ChatMediaGalleryBuilder.resolve(chatId, rows, freshness, null, -1);
            } catch (Exception ignored) {
                // Silent by design — a failed warm-up just means the next
                // real tap falls back to its own normal cache-miss path.
            }
        });
    }

    /** Tiny local stand-in for java.util.function.Consumer&lt;Intent&gt; (API 24+) — this module's minSdk is 23. */
    private interface MediaViewerExtrasAttacher {
        void accept(android.content.Intent intent);
    }
    private static final android.os.Handler LOCAL_AVAIL_MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * Returns the cached local-availability verdict for this path, kicking
     * off a background check (and caching the result) if it isn't known
     * yet. Never blocks the calling (main) thread.
     */
    private Boolean checkLocalAvailabilityAsync(Context ctx, String mediaLocalPath, String messageId) {
        Boolean cached = LOCAL_AVAIL_CACHE.get(mediaLocalPath);
        if (cached != null) return cached;
        if (!LOCAL_AVAIL_IN_FLIGHT.add(mediaLocalPath)) return null;
        final Context appCtx = ctx.getApplicationContext();
        LOCAL_AVAIL_EXECUTOR.execute(() -> {
            try {
                boolean avail = com.callx.app.utils.LocalMediaAvailability.isAvailable(
                        appCtx, mediaLocalPath);
                LOCAL_AVAIL_CACHE.put(mediaLocalPath, avail);
                if (avail && messageId != null) {
                    // Refresh only the affected row. The id-position index
                    // avoids walking the complete loaded history on every
                    // async local-file result.
                    LOCAL_AVAIL_MAIN_HANDLER.post(() -> {
                        int position = findMessagePositionById(messageId);
                        if (position != RecyclerView.NO_POSITION) {
                            // v878: a received video only needs its gate cleared (poster/ratio are unchanged) ->
                            // payload fast path instead of a full rebind + re-record.
                            final Message pm = peek(position);
                            if (pm != null && "video".equals(pm.type)
                                    && (currentUid == null || !currentUid.equals(pm.senderId))) {
                                notifyItemChanged(position, PAYLOAD_VIDEO_LOCAL);
                            } else {
                                notifyItemChanged(position);
                            }
                        }
                    });
                }
            } finally {
                LOCAL_AVAIL_IN_FLIGHT.remove(mediaLocalPath);
            }
        });
        return null; // not known yet this frame — caller falls back to fullUrl
    }

    // PERF ADV (v375): the three media-key-envelope decrypt call sites below
    // (image auto-download, video-thumb decrypt, audio warm-download) used
    // to call MediaE2ECrypto.decrypt*() SYNCHRONOUSLY inline in
    // bindCanvasMessage() — i.e. on the main thread, inside onBindViewHolder.
    // On a cache miss that's a full Double-Ratchet decrypt; even on a cache
    // HIT it's still a `synchronized(lockFor(partnerUid))` lock acquisition
    // plus an EncryptedSharedPreferences (disk-backed, AES-encrypted) read —
    // real disk I/O, on the main thread, once per visible image/video/audio
    // bubble that hasn't been auto-downloaded yet. Same root cause class as
    // the v150 fix for incoming message text.
    // Routed onto E2eeDecryptExecutor rather than a fresh/shared generic pool
    // deliberately: E2EEncryptionManager#decrypt() for a media-key envelope
    // walks the exact same per-partner ratchet as message-text decrypt (same
    // `decrypt(..., partnerUid, cacheKey)` method, same `lockFor(partnerUid)`
    // lock). Before this fix, message-text decrypts ran on E2eeDecryptExecutor
    // (v150) while these media-key decrypts ran on the main thread — two
    // different threads racing to acquire the same per-partner lock, with no
    // guarantee the ratchet advanced in wire order. Moving media-key decrypt
    // onto the SAME dedicated FIFO bucket for that partner doesn't just get
    // this work off the main thread, it also closes that pre-existing
    // two-thread race.
    // ULTRA-OPT (v2): E2eeDecryptExecutor.execute(Runnable) used to be one
    // single global thread for every partner. All three call sites below
    // pass `senderId` now — the message's sender is always the partner here
    // (each call is guarded by `if (sent ...) return;` above, so this only
    // ever runs for RECEIVED messages) — so each partner's media-key
    // decrypts get their own FIFO bucket instead of queueing behind every
    // other open/background conversation's decrypt work.
    private static final android.os.Handler MEDIA_KEY_MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    private interface FullKeyEnvelopeCallback {
        void onResolved(byte[] key, byte[] digest);
    }

    /** Async counterpart of {@code MediaE2ECrypto.decryptEnvelopeForMessage()}
     *  followed by {@code .fullKey()}/{@code .fullDigest}. `token` must be the
     *  `h.canvasBindToken` snapshot taken at the top of bindCanvasMessage —
     *  the callback is dropped (never touches `h`/`cv`) if the holder was
     *  recycled or rebound to a different message before the decrypt lands. */
    private void resolveFullMediaKeyAsync(Context ctx, Message m, boolean sent, VH h, int token,
            FullKeyEnvelopeCallback cb, @Nullable Runnable onStale) {
        if (sent || m.mediaKeyEnc == null) { cb.onResolved(null, null); return; }
        final String encKey = m.mediaKeyEnc;
        final String senderId = m.senderId;
        final String msgId = m.messageId != null ? m.messageId : m.id;
        com.callx.app.utils.E2eeDecryptExecutor.execute(senderId, () -> {
            com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env =
                    com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(ctx, encKey, senderId, msgId);
            byte[] key = env != null ? env.fullKey() : null;
            byte[] digest = env != null ? env.fullDigest : null;
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (h.canvasBindToken != token) { // recycled/rebound meanwhile
                    // v426 FIX: the caller marked this url as "downloading"
                    // BEFORE this async hop. Dropping the callback silently
                    // left it in downloadingMediaUrls forever, so the next
                    // bind of that message showed a spinner with no download
                    // behind it. Let the caller undo its marker.
                    if (onStale != null) onStale.run();
                    return;
                }
                cb.onResolved(key, digest);
            });
        });
    }

    /** Async counterpart of {@code MediaE2ECrypto.decryptThumbKeyOnly()}. */
    private void resolveThumbMediaKeyAsync(Context ctx, Message m, boolean sent, VH h, int token,
            java.util.function.Consumer<byte[]> cb) {
        if (sent || m.mediaKeyEnc == null) { cb.accept(null); return; }
        final String encKey = m.mediaKeyEnc;
        final String senderId = m.senderId;
        final String msgId = m.messageId != null ? m.messageId : m.id;
        com.callx.app.utils.E2eeDecryptExecutor.execute(senderId, () -> {
            byte[] key = com.callx.app.utils.MediaE2ECrypto.decryptThumbKeyOnly(ctx, encKey, senderId, msgId);
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (h.canvasBindToken != token) return;
                cb.accept(key);
            });
        });
    }

    /** ULTRA-FAST THUMBNAIL FIX (video BlurHash parity): video's BlurHash
     *  string travels inside the same encrypted key envelope as the thumb
     *  key (see ChatMediaController#doStartVideoUploadWork) rather than in
     *  the clear on m.blurHash, exactly like the image path already does.
     *  Reading it therefore needs the same off-main-thread ratchet decrypt
     *  as {@link #resolveThumbMediaKeyAsync} — never decrypt envelopes
     *  synchronously on the main thread (v375 rule, see that method's
     *  javadoc). Plaintext (non-E2E) videos skip this entirely since their
     *  BlurHash is already sitting in m.blurHash in the clear. */
    private void resolveVideoBlurHashAsync(Context ctx, Message m, boolean sent, VH h, int token,
            java.util.function.Consumer<String> cb) {
        if (sent || m.mediaKeyEnc == null) { cb.accept(null); return; }
        final String encKey = m.mediaKeyEnc;
        final String senderId = m.senderId;
        final String msgId = m.messageId != null ? m.messageId : m.id;
        com.callx.app.utils.E2eeDecryptExecutor.execute(senderId, () -> {
            com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env =
                    com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(ctx, encKey, senderId, msgId);
            String hash = env != null ? env.blurHash : null;
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (h.canvasBindToken != token) return;
                cb.accept(hash);
            });
        });
    }

    /** v873: like {@link #resolveVideoBlurHashAsync} but hands back the whole
     *  decrypted envelope (ThumbHash "b" + inline JPEG poster "jt") from ONE
     *  off-main-thread ratchet decrypt. Same stale-bind-token rule. */
    private void resolveVideoEnvelopeAsync(Context ctx, Message m, boolean sent, VH h, int token,
            java.util.function.Consumer<com.callx.app.utils.MediaE2ECrypto.KeyEnvelope> cb) {
        if (sent || m.mediaKeyEnc == null) { cb.accept(null); return; }
        final String encKey = m.mediaKeyEnc;
        final String senderId = m.senderId;
        final String msgId = m.messageId != null ? m.messageId : m.id;
        // v878: envelope already decrypted off-main by warmVideoBind() -> hand it back SYNCHRONOUSLY so the
        // poster is set inside this bind pass (single record) instead of after an async ratchet hop.
        final com.callx.app.utils.MediaE2ECrypto.KeyEnvelope cachedEnv =
                com.callx.app.utils.VideoEnvelopeCache.peek(msgId);
        if (cachedEnv != null) { cb.accept(cachedEnv); return; }
        com.callx.app.utils.E2eeDecryptExecutor.execute(senderId, () -> {
            com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env =
                    com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(ctx, encKey, senderId, msgId);
            com.callx.app.utils.VideoEnvelopeCache.put(msgId, env);
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (h.canvasBindToken != token) return;
                cb.accept(env);
            });
        });
    }

    /** v873: decode the inline Base64 JPEG video poster off the main thread
     *  (pooled by content hash) and show it, unless a sharper real frame
     *  already landed (state[0] == 2). state: 0 none, 1 inline poster, 2 real frame. */
    private void applyVideoInlineJpeg(String b64, VH h, int token,
            com.callx.app.conversation.canvas.MessageBubbleCanvasView cv, int[] state) {
        final String key = "vinl:" + b64.length() + ":" + b64.hashCode();
        // v877: single-record bind — pre-warmed (mapper) or tiny sync decode: the poster is set INSIDE
        // this bind pass, before the first draw, so the bubble records once with its final bitmap.
        android.graphics.Bitmap pre = com.callx.app.utils.VideoPosterPrewarm.peek(b64);
        if (pre == null) pre = MEDIA_BITMAP_CACHE.get(key);
        if (pre == null || pre.isRecycled()) pre = com.callx.app.utils.VideoPosterPrewarm.decodeNowIfSmall(b64);
        if (pre != null && !pre.isRecycled()) {
            if (state[0] < 2) {
                state[0] = 1;
                cv.setMediaBitmap(pre, true);
            }
            return;
        }
        decodeB64ThumbAsync(b64, key, MEDIA_BITMAP_CACHE, bmp -> {
            if (h.canvasBindToken != token || bmp == null || bmp.isRecycled()) return;
            if (state[0] >= 2) return;
            state[0] = 1;
            cv.setMediaBitmap(bmp, true); // smooth the tiny JPEG with the adaptive blur
        });
    }

    /** Async counterpart of {@code MediaE2ECrypto.decryptKeyOnly()}. */
    private void resolveFullMediaKeyOnlyAsync(Context ctx, Message m, boolean sent, VH h, int token,
            java.util.function.Consumer<byte[]> cb) {
        if (sent || m.mediaKeyEnc == null) { cb.accept(null); return; }
        final String encKey = m.mediaKeyEnc;
        final String senderId = m.senderId;
        final String msgId = m.messageId != null ? m.messageId : m.id;
        com.callx.app.utils.E2eeDecryptExecutor.execute(senderId, () -> {
            byte[] key = com.callx.app.utils.MediaE2ECrypto.decryptKeyOnly(ctx, encKey, senderId, msgId);
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (h.canvasBindToken != token) return;
                cb.accept(key);
            });
        });
    }

    // PERF ADV: header-only (no pixel decode) aspect-ratio resolution for
    // images with no known width/height metadata — see the call site in
    // the isImage branch above for the full rationale. Same
    // single-thread-executor + main-Handler + result-cache shape as
    // LOCAL_AVAIL_EXECUTOR just above, kept as its own instance since it's
    // a different, unrelated background task (image header parse vs. a
    // file-existence check).
    private static final java.util.concurrent.ConcurrentHashMap<String, Float> ASPECT_BOUNDS_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ExecutorService ASPECT_BOUNDS_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final android.os.Handler ASPECT_BOUNDS_MAIN_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * Resolves (or reuses a cached) aspect ratio for a locally-available
     * image via a header-only dimension read, then applies it to `cv`
     * early — well before the full Glide thumbnail decode would otherwise
     * report it — so the bubble can relayout to its correct proportions
     * immediately instead of sitting in the square placeholder until the
     * full decode finishes. Never touches the main thread with disk I/O;
     * `h`/`myToken` guard against the holder having been recycled/rebound
     * to a different message while the read was in flight.
     */
    private void resolveAspectRatioEarly(Context ctx, Object loadSrc, String aspectKey,
                                          com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                          VH h, int myToken) {
        if (loadSrc == null || aspectKey == null) return;
        Float cachedBounds = ASPECT_BOUNDS_CACHE.get(aspectKey);
        if (cachedBounds != null) {
            cv.applyKnownAspectRatioEarly(aspectKey, cachedBounds);
            return;
        }
        final Context appCtx = ctx.getApplicationContext();
        ASPECT_BOUNDS_EXECUTOR.execute(() -> {
            int[] wh = decodeBoundsOnly(appCtx, loadSrc);
            if (wh == null || wh[0] <= 0 || wh[1] <= 0) return;
            float ratio = (float) wh[0] / wh[1];
            ASPECT_BOUNDS_CACHE.put(aspectKey, ratio);
            ASPECT_BOUNDS_MAIN_HANDLER.post(() -> {
                if (h.canvasBindToken != myToken) return;
                cv.applyKnownAspectRatioEarly(aspectKey, ratio);
            });
        });
    }

    /** Reads only the image's dimension header (BitmapFactory.Options
     *  .inJustDecodeBounds) — no pixel decode, no bitmap allocation.
     *  Accepts a local File or a local (content://, file://) Uri; returns
     *  null on any failure. Must be called off the main thread. */
    private static int[] decodeBoundsOnly(Context appCtx, Object loadSrc) {
        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try {
            if (loadSrc instanceof java.io.File) {
                android.graphics.BitmapFactory.decodeFile(((java.io.File) loadSrc).getAbsolutePath(), opts);
            } else if (loadSrc instanceof android.net.Uri) {
                try (java.io.InputStream is = appCtx.getContentResolver().openInputStream((android.net.Uri) loadSrc)) {
                    if (is == null) return null;
                    android.graphics.BitmapFactory.decodeStream(is, null, opts);
                }
            } else {
                return null; // remote URL string — not worth a network fetch just for bounds
            }
        } catch (Exception ignored) {
            return null;
        }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
        return new int[]{opts.outWidth, opts.outHeight};
    }

    /**
     * Called by ChatMediaController on every upload progress tick for a
     * local-pending media bubble. Updates the tracker and, if that row is
     * currently bound, refreshes ONLY its spinner ring — no full rebind,
     * same PAYLOAD_PRESENCE-style fast path used elsewhere in this adapter.
     * @param percent 0-100, or -1 for indeterminate.
     */
    public void onMediaUploadProgress(String messageId, int percent) {
        if (messageId == null) return;
        onMediaUploadProgress(messageId, percent, uploadProgressTracker.getStage(messageId),
                uploadProgressTracker.getStagePercent(messageId));
    }

    // Tick coalescing: identical ticks are dropped, and non-urgent ticks are limited to ~10/s per message
    // (with a trailing flush so the last value always lands). Each tick costs a position lookup + rebind.
    private static final long UPLOAD_TICK_MIN_INTERVAL_MS = 100L;
    private final android.os.Handler uploadTickHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.Map<String, Long> lastUploadTickAt = new java.util.HashMap<>();
    private final java.util.Set<String> pendingUploadTickFlush = new java.util.HashSet<>();

    public void onMediaUploadProgress(String messageId, int percent, int stage, int stagePercent) {
        if (messageId == null) return;
        int prevPercent = uploadProgressTracker.getProgress(messageId);
        int prevStage = uploadProgressTracker.getStage(messageId);
        uploadProgressTracker.setProgress(messageId, percent);
        uploadProgressTracker.setDetail(messageId, stage, stagePercent);
        if (percent == prevPercent && stage == prevStage) return;                 // nothing visible changed
        long now = android.os.SystemClock.uptimeMillis();
        Long last = lastUploadTickAt.get(messageId);
        boolean urgent = last == null || percent <= 0 || percent >= 100 || stage != prevStage;
        if (!urgent && now - last < UPLOAD_TICK_MIN_INTERVAL_MS) {
            if (pendingUploadTickFlush.add(messageId)) {
                uploadTickHandler.postDelayed(() -> {
                    pendingUploadTickFlush.remove(messageId);
                    notifyUploadTick(messageId);
                }, UPLOAD_TICK_MIN_INTERVAL_MS);
            }
            return;
        }
        notifyUploadTick(messageId);
    }

    private void notifyUploadTick(String messageId) {
        lastUploadTickAt.put(messageId, android.os.SystemClock.uptimeMillis());
        int position = findMessagePositionById(messageId);
        if (position != RecyclerView.NO_POSITION) {
            notifyItemChanged(position, PAYLOAD_MEDIA_PROGRESS);
        }
    }

    /** Size of what will actually be uploaded (post-compression); enables the "5.4 / 12 MB" label. */
    public void onMediaUploadTotalBytes(String messageId, long bytes) {
        uploadProgressTracker.setTotalBytes(messageId, bytes);
    }

    private boolean isPendingSentUpload(@NonNull Message m) {
        return currentUid != null && currentUid.equals(m.senderId)
                && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                && (m.mediaUrl == null || m.mediaUrl.isEmpty())
                && !"failed".equals(m.status);
    }

    /**
     * Gate for a SENT media bubble that is still uploading: live ring when a percent is known,
     * a static "no network" pill (no endless spinner) while the device is offline and nothing is
     * transferring, otherwise the indeterminate ring. Tap/X cancels in both states.
     */
    private void applyUploadGate(android.content.Context ctx,
                                 com.callx.app.conversation.canvas.MessageBubbleCanvasView cv, String mid) {
        int p = uploadProgressTracker.getProgress(mid);
        if (p < 0 && !isNetworkAvailable(ctx)) {
            cv.setMediaWaitingForNetwork(ctx.getString(R.string.media_gate_waiting));
        } else {
            cv.setMediaDownloadGate(true, p, null);
        }
        if (p >= 0 || isNetworkAvailable(ctx)) {
            cv.setMediaUploadDetail(uploadProgressTracker.getStage(mid), uploadSizeText(ctx, mid));
        }
        cv.setMediaUploadCancelable(actionListener != null && actionListener.canCancelUpload());
    }

    /** "5.4 MB / 12 MB" while uploading (needs the real post-compression size); "" otherwise. */
    private String uploadSizeText(android.content.Context ctx, String mid) {
        if (uploadProgressTracker.getStage(mid) != MediaUploadProgressTracker.STAGE_UPLOAD) return "";
        long total = uploadProgressTracker.getTotalBytes(mid);
        int sp = uploadProgressTracker.getStagePercent(mid);
        if (total <= 0 || sp < 0) return "";
        long sent = total * Math.min(100, sp) / 100L;
        return android.text.format.Formatter.formatShortFileSize(ctx, sent) + " / "
                + android.text.format.Formatter.formatShortFileSize(ctx, total);
    }

    /** Reason-specific retry label for a failed SENT upload. */
    private String failedUploadLabel(android.content.Context ctx, String mid) {
        switch (com.callx.app.sync.MediaFailureReasons.get(mid)) {
            case com.callx.app.sync.MediaFailureReasons.NETWORK:      return ctx.getString(R.string.media_gate_retry_network);
            case com.callx.app.sync.MediaFailureReasons.TOO_LARGE:    return ctx.getString(R.string.media_gate_retry_toolarge);
            case com.callx.app.sync.MediaFailureReasons.FILE_MISSING: return ctx.getString(R.string.media_gate_retry_missing);
            default:                                                  return ctx.getString(R.string.media_gate_retry);
        }
    }

    private static boolean isNetworkAvailable(android.content.Context c) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return true;
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    c.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            android.net.Network n = cm.getActiveNetwork();
            if (n == null) return false;
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;
        }
    }

    /** Network state changed: re-evaluate the gate (waiting pill <-> ring) of the visible uploading bubbles. */
    public void refreshUploadGates() {
        if (attachedRecyclerView == null) return;
        for (int i = 0; i < attachedRecyclerView.getChildCount(); i++) {
            RecyclerView.ViewHolder raw = attachedRecyclerView.getChildViewHolder(attachedRecyclerView.getChildAt(i));
            if (!(raw instanceof VH)) continue;
            int pos = raw.getBindingAdapterPosition();
            if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos, PAYLOAD_MEDIA_PROGRESS);
        }
    }

    /** Call once an upload finishes (success or failure) to stop tracking its progress. */
    public void onMediaUploadFinished(String messageId) {
        uploadProgressTracker.clear(messageId);
        if (messageId != null) { lastUploadTickAt.remove(messageId); pendingUploadTickFlush.remove(messageId); }
    }

    // ── v603: SENT media-group per-cell upload state ──────────────────────
    // Authoritative while the send session is alive (the Room JSON that backs a re-bound Message is
    // written asynchronously and can lag a tick behind); a fresh bind with no entry here (app restarted,
    // row loaded from Room) derives the same states from each item's "uploading"/"failed" flags.
    static final int GROUP_CELL_DONE = 0;
    static final int GROUP_CELL_UPLOADING = 1;
    static final int GROUP_CELL_FAILED = 2;
    private final java.util.Map<String, int[]> groupItemUploadStates =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String groupItemKey(String groupId, int index) {
        return groupId + "_" + index;
    }

    /** A cell of a sent group started (1), finished (0) or failed (2) uploading. Resets that cell's percentage. */
    public void onGroupItemUploadState(String groupId, int index, int total, int state) {
        if (groupId == null || index < 0 || total <= 0 || index >= total) return;
        int[] arr = groupItemUploadStates.get(groupId);
        if (arr == null || arr.length != total) {
            arr = new int[total];
            groupItemUploadStates.put(groupId, arr);
        }
        arr[index] = state;
        uploadProgressTracker.clear(groupItemKey(groupId, index));
        int position = findMessagePositionById(groupId);
        if (position != RecyclerView.NO_POSITION) notifyItemChanged(position, PAYLOAD_GROUP_UPLOAD);
    }

    /** Live 0-100 percentage for one cell of a sent group. */
    public void onGroupItemUploadProgress(String groupId, int index, int percent) {
        if (groupId == null || index < 0) return;
        uploadProgressTracker.setProgress(groupItemKey(groupId, index), percent);
        int position = findMessagePositionById(groupId);
        if (position != RecyclerView.NO_POSITION) notifyItemChanged(position, PAYLOAD_GROUP_UPLOAD);
    }

    /** The whole group was finalized — drop its per-cell state and clear any overlay still showing. */
    public void onGroupUploadFinished(String groupId) {
        if (groupId == null) return;
        int[] arr = groupItemUploadStates.remove(groupId);
        if (arr != null) {
            for (int i = 0; i < arr.length; i++) uploadProgressTracker.clear(groupItemKey(groupId, i));
        }
        int position = findMessagePositionById(groupId);
        if (position != RecyclerView.NO_POSITION) notifyItemChanged(position, PAYLOAD_GROUP_UPLOAD);
    }

    /**
     * Per-visible-cell upload state (0 none / 1 uploading / 2 failed) for a SENT multi_media message, or
     * null when no cell needs an overlay (not mine, already sent, or nothing left to upload).
     */
    @Nullable
    private int[] computeGroupUploadStates(@NonNull Message m, boolean sent, int visible) {
        if (!sent || m.mediaItems == null || visible <= 0) return null;
        final boolean msgFailed = "failed".equals(m.status);
        final boolean msgUploading = "uploading".equals(m.status);
        if (!msgFailed && !msgUploading) return null;
        final String gid = m.messageId != null ? m.messageId : m.id;
        final int[] mem = gid != null ? groupItemUploadStates.get(gid) : null;
        final int[] out = new int[visible];
        boolean any = false;
        for (int i = 0; i < visible && i < m.mediaItems.size(); i++) {
            java.util.Map<String, Object> item = m.mediaItems.get(i);
            Object urlObj = item.get("url");
            if (urlObj instanceof String && !((String) urlObj).isEmpty()) continue; // uploaded
            int s;
            if (mem != null && i < mem.length) {
                s = mem[i];
            } else if (Boolean.TRUE.equals(item.get("failed"))) {
                s = GROUP_CELL_FAILED;
            } else if (Boolean.TRUE.equals(item.get("uploading"))) {
                s = GROUP_CELL_UPLOADING;
            } else {
                s = GROUP_CELL_DONE;
            }
            // Row flipped to failed (e.g. app killed mid-upload): nothing is actually running any more.
            if (s == GROUP_CELL_UPLOADING && msgFailed) s = GROUP_CELL_FAILED;
            out[i] = s;
            if (s != GROUP_CELL_DONE) any = true;
        }
        return any ? out : null;
    }

    /** Pushes the computed upload state (and live percentages) into the group bubble; null state clears it. */
    private void applyGroupUploadState(@NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                       @NonNull Message m, boolean sent, boolean clearWhenNone) {
        final int visible = Math.min(m.mediaItems != null ? m.mediaItems.size() : 0, com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE);
        final int[] states = computeGroupUploadStates(m, sent, visible);
        if (states == null) {
            if (clearWhenNone) cv.setGroupUploadState(null, null);
            return;
        }
        final String gid = m.messageId != null ? m.messageId : m.id;
        final int[] progress = new int[visible];
        for (int i = 0; i < visible; i++) {
            progress[i] = states[i] == GROUP_CELL_UPLOADING
                    ? uploadProgressTracker.getProgress(groupItemKey(gid, i)) : -1;
        }
        cv.setGroupUploadState(states, progress);
    }

    // ── Mention pattern — used for @Name blue highlight rendering ────────────
    private static final java.util.regex.Pattern MENTION_PATTERN =
            java.util.regex.Pattern.compile("@([\\w.]+)");
    private static final int MENTION_COLOR = 0xFF1DA1F2;

    // ── Search query — set by ChatSearchController; null = no active search ──
    private volatile String activeSearchQuery = null;

    /**
     * Set the current search query so that matching text in visible message
     * bubbles is highlighted with a yellow background.
     * Pass null to clear all highlights.
     */
    public void setSearchQuery(String query) {
        String norm = (query != null && !query.isEmpty()) ? query : null;
        if (java.util.Objects.equals(norm, activeSearchQuery)) return; // no-op, nothing to redraw
        activeSearchQuery = norm;
        // PERF: target only currently attached children. A range notification
        // still walks the adapter's entire loaded window and can enqueue work
        // for prefetched holders; search only needs the pixels on screen.
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm == null) return;
        for (int childIndex = 0; childIndex < lm.getChildCount(); childIndex++) {
            View child = lm.getChildAt(childIndex);
            int position = child == null ? RecyclerView.NO_POSITION
                    : rv.getChildAdapterPosition(child);
            if (position != RecyclerView.NO_POSITION && position < getItemCount()) {
                notifyItemChanged(position, PAYLOAD_SEARCH);
            }
        }
    }

    // PERF: Linkify.addLinks() runs several regex passes (URL/phone/email)
    // over the full message text — a real cost on every onBindViewHolder,
    // paid again and again for the very common "scroll away, scroll back"
    // case where the same message gets rebound to a recycled holder
    // repeatedly. Cache the finished CharSequence (SpannableString with
    // link spans, or the plain String when there's no link) keyed by
    // messageId+text-hash, so a repeat bind is a HashMap lookup instead
    // of a fresh regex scan + allocation.
    // PERF FIX: these were per-adapter instance fields — cold (empty) every
    // single time a chat is opened, even though every key here (messageId,
    // or a pure timestamp/day bucket) has nothing chat-specific about it and
    // is already capped with real LRU eviction below. Static/process-wide —
    // same treatment as reelOwnerAvatarCache/reelThumbCache further down —
    // means reopening a chat (or opening a different one) reuses whatever's
    // already warm instead of starting from zero every time.
    // PERF FIX (v_jank2): access is NO LONGER main-thread only — see
    // prewarmLinkifyCache() below, called from ChatActivity's
    // e2eeDecryptExecutor background thread right after decrypt, so the
    // regex work is done and cached before bindMessage() ever needs it.
    // Both writers (background prewarm + main-thread bind fallback) and the
    // main-thread reader go through the same precomputeCacheLock, so this
    // stays correct with two threads touching it instead of one.
    private static final Object precomputeCacheLock = new Object();
    private static final java.util.LinkedHashMap<String, CharSequence> linkifiedTextCache =
            new java.util.LinkedHashMap<String, CharSequence>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, CharSequence> eldest) {
                    return size() > 120;
                }
            };

    /**
     * WhatsApp-level: pre-computes and caches the Linkify pass for a plain
     * text/emoji message OFF the main thread, so that by the time this
     * message scrolls into view, bindMessage()'s cache lookup at the
     * linkifiedTextCache.get(linkCacheKey) call site is a guaranteed hit —
     * no regex scan on the UI thread, ever, for a message that went through
     * this path first.
     * <p>
     * Call this from a background thread (e.g. ChatActivity's
     * e2eeDecryptExecutor, right after decryptIncomingIfNeeded() has put the
     * real plaintext on m.text) for every newly-received/changed message.
     * A no-op for non-text types, spoiler messages (they use a separate
     * reveal-on-tap span, not this cache), and messages already cached —
     * cheap enough to call unconditionally.
     */
    public static void prewarmLinkifyCache(Message m) {
        if (m == null) return;
        String type = m.type != null ? m.type : "text";
        if (!"text".equals(type) && !"emoji".equals(type)) return;
        String txt = m.text != null ? m.text : "";
        if (txt.isEmpty()) return;
        if (com.callx.app.utils.SpoilerTextHelper.hasSpoiler(txt)) return;
        if (Boolean.TRUE.equals(m.edited)) txt += " (edited)";
        String linkCacheKey = (m.messageId != null ? m.messageId : m.id) + "#" + txt.hashCode();
        synchronized (precomputeCacheLock) {
            if (linkifiedTextCache.containsKey(linkCacheKey)) return; // already warm
        }
        boolean mightHaveLink = txt.contains("http://")
                || txt.contains("https://")
                || txt.contains("www.")
                || txt.contains("@")
                || (txt.length() >= 7 && txt.contains("+"));
        CharSequence spanned;
        if (mightHaveLink) {
            android.text.SpannableString linkSpanned = new android.text.SpannableString(txt);
            android.text.util.Linkify.addLinks(linkSpanned,
                android.text.util.Linkify.WEB_URLS |
                android.text.util.Linkify.PHONE_NUMBERS |
                android.text.util.Linkify.EMAIL_ADDRESSES);
            spanned = linkSpanned;
        } else {
            spanned = txt;
        }
        synchronized (precomputeCacheLock) {
            linkifiedTextCache.put(linkCacheKey, spanned);
        }
    }


    // TELEGRAM-STYLE OBJECT CACHE: Lightweight message cache to avoid
    // re-processing during scroll. Keyed by messageId, stores the last-seen
    // Message object. Speeds up repeated binds for off-screen items
    // during rapid scroll-back operations.
    private static final java.util.LinkedHashMap<String, Message> messageObjectCache =
            new java.util.LinkedHashMap<String, Message>(48, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, Message> eldest) {
                    return size() > 128; // Keep last 128 messages in memory
                }
            };

    // BUG FIX (v45-4): PrecomputedTextCompat (sync AND async) removed
    // entirely — it was the root cause of the "cold-open bubble sometimes
    // full, sometimes partial" bug. It worked by setting the plain text
    // first, then silently swapping tv_message's content a second time
    // with a separately-built layout. Any time that second layout
    // resolved a different line count than the first plain setText() did
    // — which could happen whenever the swap ran before the TextView's
    // width was 100% final, not only in the old async-after-400ms branch
    // — the bubble's measured height and its actually-drawn content
    // disagreed, and with stackFromEnd + itemAnimator(null) that
    // disagreement doesn't always trigger a re-anchor, so the bubble can
    // end up only partially inside the viewport ("thoda sa dikhta tha").
    // Now there is exactly ONE setText() call per bind — no swap, so no
    // possible mismatch, ever.
    public volatile boolean asyncTextEnabled = false;

    // WHATSAPP-STYLE FOOTER RESERVE — invisible trailing span appended to
    // every text-bubble's message text so the time+tick footer (drawn as
    // a FrameLayout-overlay sibling, not a real second row) never paints
    // on top of the last line of text.
    //
    // BUG FIXED: nothing reserved real room for the footer — tv_message
    // only had paddingEnd=6dp/paddingBottom=2dp, nowhere near the ~40-50dp
    // the time+tick actually occupy. Long/wrapped messages "looked" fine
    // purely by luck (their last line rarely reaches the right edge), but
    // any SHORT single-line message had the footer sit directly on top of
    // its only line of text.
    //
    // This ReplacementSpan draws nothing — it just tells the line-breaker
    // "reserve this many px of blank space here," exactly like WhatsApp's
    // own trailing-space trick. If the real last line + reserve doesn't
    // fit the bubble's max width, it naturally wraps to its own line,
    // which is also correct (footer then sits under a blank reserve run).
    private static final class FooterReserveSpan extends android.text.style.ReplacementSpan {
        private final int widthPx;
        FooterReserveSpan(int widthPx) { this.widthPx = Math.max(0, widthPx); }
        @Override
        public int getSize(@NonNull android.graphics.Paint paint, CharSequence text, int start, int end,
                            android.graphics.Paint.FontMetricsInt fm) {
            return widthPx;
        }
        @Override
        public void draw(@NonNull android.graphics.Canvas canvas, CharSequence text, int start, int end,
                          float x, int top, int y, int bottom, @NonNull android.graphics.Paint paint) {
            // Intentionally blank — reserves horizontal space only.
        }
    }

    /**
     * Approximates how many px of blank space the ll_msg_footer (time +
     * tick + edited-pencil, sent messages also get the tick glyph) will
     * actually occupy, so we can reserve exactly that much room on the
     * message text's last line.
     *
     * Derived straight from the Message model rather than from the footer
     * views themselves, since the tick/expiry views are bound to their
     * final state AFTER the text bubble is bound in bindMessage() — using
     * their current (possibly stale/leftover-from-recycling) state here
     * would be unreliable.
     */
    private int computeFooterReservePx(VH h, Message m, boolean isSentMsg, String timeStr) {
        float density = h.itemView.getResources().getDisplayMetrics().density;
        float w = 0f;
        if (h.tvTime != null && timeStr != null) {
            w += h.tvTime.getPaint().measureText(timeStr);
        }
        if (isSentMsg) {
            // Widest tick glyph is the double-check — reserve for it
            // regardless of actual current status so re-binds on status
            // change (sent -> delivered -> read) never need a different
            // reserve width.
            w += 16f * density;  // glyph
            w += 2f * density;   // tv_status marginStart
        }
        long expiresAt = m.expiresAt != null ? m.expiresAt : 0L;
        if (expiresAt > 0 && expiresAt - System.currentTimeMillis() > 0) {
            w += 34f * density;  // worst-case countdown text width
            w += 2f * density;
        }
        w += 8f * density; // ll_msg_footer's own marginEnd + a small safety buffer
        return (int) Math.ceil(w);
    }

    /** Wraps {@code base} with an invisible trailing {@link FooterReserveSpan}. */
    private static CharSequence appendFooterReserve(CharSequence base, int reservePx) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(base);
        sb.append(' ');
        int start = sb.length();
        sb.append('\u00A0');
        sb.setSpan(new FooterReserveSpan(reservePx), start, sb.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    // ── Fields ────────────────────────────────────────────────────
    private final String currentUid;
    /** false => Reply/Edit hidden in the long-press menu (admins-only group, non-admin viewer). */
    private boolean replyEnabled = true;
    public void setReplyEnabled(boolean enabled) { this.replyEnabled = enabled; }
    private final boolean isGroup;
    /**
     * uid -> photoUrl for the group's current members — the SAME
     * java.util.Map instance GroupChatActivity's memberPresence/members
     * Firebase listeners already keep up to date (memberPhotos field, fed
     * by setupGroupMembersAndPresence()). Passed once via
     * setGroupMemberPhotos(); since it's the live map being mutated
     * in-place by those listeners (not a fresh map per update), reads here
     * automatically see fresh values without any extra network/DB call or
     * repeated wiring. Empty map for 1:1 chat (isGroup=false) or before
     * the activity wires it up.
     */
    private java.util.Map<String, String> groupMemberPhotos = java.util.Collections.emptyMap();

    /** Wire the group's live uid->photoUrl map (see field doc above) — call
     *  once from GroupChatActivity right after the members/presence
     *  listeners are set up. No-op for 1:1 chat. */
    public void setGroupMemberPhotos(java.util.Map<String, String> photos) {
        this.groupMemberPhotos = photos != null ? photos : java.util.Collections.emptyMap();
        bumpSeenByEpoch();
        bumpPhotosEpoch();
    }

    /**
     * v1129: uid -> current display name — the SAME live map GroupChatActivity's members listener mutates
     * in place (memberNames), wired once like roles/photos. The name row now shows the member's CURRENT name
     * (a rename updates on-screen rows via onMemberLabelsChanged) and falls back to the name stored on the
     * message when the member is unknown / left / still the "Member" placeholder.
     */
    private java.util.Map<String, String> groupMemberNames = java.util.Collections.emptyMap();

    public void setGroupMemberNames(java.util.Map<String, String> names) {
        this.groupMemberNames = names != null ? names : java.util.Collections.emptyMap();
    }

    /** v1129: "📢 " + name, built once per distinct name instead of a concat on every broadcast bind. */
    private final java.util.HashMap<String, String> broadcastLabelCache = new java.util.HashMap<>();

    /** Set by the Activity right after construction (setChatId). Threaded
     *  through to MediaViewerActivity (video) so it can publish playback
     *  presence on chatPlayback/{chatId}/{uid} — audio playback presence
     *  doesn't need this since it goes through ActionListener instead,
     *  but video opens a separate full-screen Activity. */
    private String chatId;
    private final SimpleDateFormat timeFmt =
            new SimpleDateFormat("h:mm a", Locale.getDefault());
    private final SimpleDateFormat dateLabelFmt =
            new SimpleDateFormat("d MMM yyyy", Locale.getDefault());

    // ── PERF: timestamp → formatted string cache (LongSparseArray, 256 cap) ──
    // Messages in the same minute share a key → very high hit rate.
    // reuseDate avoids Date allocation on every format call.
    // PERF: android.util.LongSparseArray instead of LruCache<Long,String> —
    // LruCache's key type is Long, so every get()/put() autoboxes the primitive
    // `key` into a new Long (or hits the [-128,127] cache, which timestamp
    // buckets almost never fall into). LongSparseArray stores primitive longs
    // directly in a backing array, so lookups on a scroll-heavy screen no
    // longer allocate a Long per row. Not truly LRU any more — capped by
    // clearing the whole array once it outgrows the old LruCache capacity,
    // which is fine for a cache (worst case is a few extra recomputes right
    // after the clear, never incorrect data).
    private static final android.util.LongSparseArray<String> timeStringCache =
            new android.util.LongSparseArray<>(256);
    private final java.util.Date reuseDate = new java.util.Date();

    // Bumped by ChatActivity on timezone/time change so the static minute cache + formatter never serve stale text.
    private static int sTimeEpoch = 0;
    private int timeEpochSeen = 0;
    public static void invalidateTimeCache() { com.callx.app.chatlist.ChatListTimeCache.invalidate(); }

    // PERF: "time + edited suffix" cache. Edited rows used to build this string
    // with a fresh concat (StringBuilder + String) on every bind/payload; now it
    // is built once per minute-bucket and reused.
    private static final String EDITED_SUFFIX = "  \u270F\uFE0F edited";
    private static final android.util.LongSparseArray<String> timeEditedCache =
            new android.util.LongSparseArray<>(64);

    private String formatTimeEdited(long ts) {
        return com.callx.app.chatlist.ChatListTimeCache.getFormattedEdited(ts);
    }

    private String formatTime(long ts) {
        return com.callx.app.chatlist.ChatListTimeCache.getFormatted(ts);
    }

    // ── PERF: view-once timestamp cache ("h:mm a" — no leading zero) ─────────
    // bindViewOnceSentWaiting()/bindViewOnceExpired()/openedAt label used to
    // `new SimpleDateFormat("h:mm a", ...).format(new Date(ts))` fresh on every
    // single onBindViewHolder() — a SimpleDateFormat construction (locale/
    // pattern parsing) plus a Date allocation, every rebind. View-once rows
    // are less common than text bubbles but still rebind on every list
    // update (tick changes, payload updates), same as everything else.
    // Separate cache/field from formatTime() above because the pattern is
    // "h:mm a" (no leading zero) here vs "hh:mm a" there — kept distinct so
    // the displayed text is byte-identical to before this change.
    private final SimpleDateFormat viewOnceTimeFmt =
            new SimpleDateFormat("h:mm a", Locale.getDefault());
    // PERF: cached formatter for the "different year" date-label branch —
    // was `new SimpleDateFormat("d MMM yyyy", ...)` built fresh every single
    // bind for any message not from today/yesterday/this-year.
    private final SimpleDateFormat dateLabelOtherYearFmt =
            new SimpleDateFormat("d MMM yyyy", Locale.getDefault());
    private static final android.util.LongSparseArray<String> viewOnceTimeCache =
            new android.util.LongSparseArray<>(64);
    private final java.util.Date reuseDateViewOnce = new java.util.Date();

    private String formatViewOnceTime(long ts) {
        return com.callx.app.chatlist.ChatListTimeCache.getFormatted(ts);
    }

    // ── PERF: date-label cache — "Today"/"Yesterday"/"3 Jan" per day ─────────
    // Keys are midnight-truncated timestamps. Recomputed once per day per key.
    // PERF: LongSparseArray, same autoboxing rationale as timeStringCache.
    // PERF FIX: static — see the shared-cache block up top for why this is
    // safe (formatDateLabel() below never caches the day-relative "Today"/
    // "Yesterday" labels, only absolute date strings which never go stale).
    private static final android.util.LongSparseArray<String> dateLabelCache =
            new android.util.LongSparseArray<>(64);

    // ── PERF: isSameDay result cache — keyed by (ts1/day, ts2/day) ───────────
    // Called on every row to decide whether to show the date separator.
    // PERF: LongSparseArray<Boolean> instead of HashMap<Long,Boolean> — the
    // combined cacheKey is a primitive long, so HashMap.get/put were boxing
    // it on every call (Boolean values are still boxed, but TRUE/FALSE are
    // JVM-cached singletons, so that side was already free). Cache size
    // capped — at most one entry per unique pair in a visible window
    // (~20 rows = ~20 unique pairs at most); cleared wholesale if it ever
    // grows past that in one long-lived adapter instance.
    // PERF FIX: static — pure function of two timestamps, no current-date
    // relativity at all, so sharing across chats/reopens is always correct.
    private static final android.util.LongSparseArray<Boolean> sameDayCache =
            new android.util.LongSparseArray<>(32);

    // ── PERF ULTRA: voice-caption duration text cache (LongSparseArray) ─────
    // Feature: Voice Caption on Photo. Every bind of an image message that
    // carries an attached voice note used to build its "m:ss" label with a
    // fresh String.format(Locale.US, "%d:%02d", ...) call — Formatter
    // construction + locale lookup + String allocation, on every single
    // bind (including recycled-holder rebinds while scrolling past the
    // same message repeatedly). Voice-note duration is fixed once recorded,
    // so the same voiceMs always produces the same label — cache it.
    // LongSparseArray (not LruCache<Long,String>) for the same reason as
    // timeStringCache above: keys are primitive longs, so lookups on a
    // scroll-heavy chat screen no longer box a Long per row.
    private static final android.util.LongSparseArray<String> voiceDurationTextCache =
            new android.util.LongSparseArray<>(128);

    // v425/v426 PERF: message-id -> blurHash carried inside the Media-E2E key
    // envelope. The envelope is immutable per message, but it used to be
    // decrypted + JSON-parsed again on every bind — and on the MAIN thread,
    // which breaks the v375 "never decrypt envelopes on the main thread" rule
    // (and the per-partner FIFO ratchet ordering it protects). Now:
    //   • peekEnvelopeBlurHash()       — LRU hit, zero work, used at bind time
    //   • resolveImageBlurHashAsync()  — miss: decrypt on the partner's
    //                                    E2eeDecryptExecutor bucket, fill the LRU
    // "" in the LRU = envelope had no hash. Failures (env == null: key not
    // ready yet) are deliberately NOT cached.
    private static final android.util.LruCache<String, String> ENVELOPE_BLURHASH_CACHE =
            new android.util.LruCache<>(256);

    /** @return null = not cached yet; "" = cached, no hash; else the hash. */
    @Nullable
    private static String peekEnvelopeBlurHash(@NonNull Message m) {
        final String mid = m.messageId != null ? m.messageId : m.id;
        return mid != null ? ENVELOPE_BLURHASH_CACHE.get(mid) : null;
    }

    private void resolveImageBlurHashAsync(Context ctx, Message m, VH h, int token,
            java.util.function.Consumer<String> cb) {
        final String encKey = m.mediaKeyEnc;
        final String senderId = m.senderId;
        final String msgId = m.messageId != null ? m.messageId : m.id;
        com.callx.app.utils.E2eeDecryptExecutor.execute(senderId, () -> {
            com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env =
                    com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(ctx, encKey, senderId, msgId);
            final String hash = env != null ? env.blurHash : null;
            if (env != null && msgId != null) {
                ENVELOPE_BLURHASH_CACHE.put(msgId, hash != null ? hash : "");
            }
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (h.canvasBindToken != token) return; // recycled/rebound meanwhile
                cb.accept(hash);
            });
        });
    }

    /** v1263 PERF: "m:ss" without Formatter (no regex/format parsing, one StringBuilder). Callers cache per second. */
    private static String mmss(int totalSec) {
        if (totalSec < 0) totalSec = 0;
        final int m = totalSec / 60, sec = totalSec % 60;
        final StringBuilder sb = new StringBuilder(8);
        sb.append(m).append(':');
        if (sec < 10) sb.append('0');
        return sb.append(sec).toString();
    }

    /** m:ss label for any media duration in ms (voice caption + video bubble) — cached per whole second. */
    private static String formatVoiceDuration(long voiceMs) {
        long voiceSecs = voiceMs / 1000;
        String s = voiceDurationTextCache.get(voiceSecs);
        if (s != null) return s;
        s = mmss((int) voiceSecs);
        if (voiceDurationTextCache.size() >= 128) voiceDurationTextCache.clear();
        voiceDurationTextCache.put(voiceSecs, s);
        return s;
    }

    // ── PERF FIX #3: reel-share avatar/thumb in-memory cache ─────────────────
    // Root cause: bindReelShareBubble fired a fresh Firebase "users" query
    // (by username) on EVERY bind where m.reelShareOwnerPhoto was empty —
    // and Room-loaded Message objects don't carry the previous fetch result
    // forward, so scrolling past the same reel-share message (or several
    // messages sharing the same reel owner) re-triggered the network query
    // each time it came back on screen. Static (process-wide) LruCache keyed
    // by username/reelId means the query fires at most once per key for the
    // lifetime of the app process; every other bind is a cache hit with zero
    // network calls. Static (not instance) so the cache survives adapter
    // recreation (e.g. chat re-opened) and is shared across chats.
    private static final android.util.LruCache<String, String> reelOwnerAvatarCache =
            new android.util.LruCache<>(128);
    private static final android.util.LruCache<String, String> reelThumbCache =
            new android.util.LruCache<>(128);
    // In-flight guards: prevent duplicate concurrent Firebase queries for the
    // same key when multiple rows for the same username/reelId bind in the
    // same fling before the first query returns.
    private static final java.util.Set<String> reelAvatarFetchInFlight =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static final java.util.Set<String> reelThumbFetchInFlight =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    // ── PERF: static Typeface — Typeface.create() is measured at ~0.5–2ms ────
    private static final android.graphics.Typeface TF_NORMAL =
            android.graphics.Typeface.create(
                    android.graphics.Typeface.SANS_SERIF,
                    android.graphics.Typeface.NORMAL);

    private ActionListener actionListener;
    // PERF ADV: showActionBottomSheet()/showFullEmojiPicker() used to `new`
    // a fresh ReactionQuickBarCanvasView/ReactionGridCanvasView on EVERY
    // long-press — reallocating each view's Paint/RectF fields for a widget
    // whose visual content is fully re-derived via bind() anyway. Both
    // views are stateless enough to be built once and reused across every
    // open (see reuseInWrapper() below, which detaches from the previous
    // dialog's wrapper before re-adding).
    private com.callx.app.conversation.canvas.ReactionQuickBarCanvasView cachedEmojiBar;
    private com.callx.app.conversation.canvas.ReactionGridCanvasView cachedEmojiGrid;
    private MediaPlayer player;
    private int playingPos = -1;
    // PERF: mirrors player.isPlaying() without the MediaPlayer binder/JNI
    // round-trip. player.isPlaying() used to be called from bindMessage()
    // (fires on every RecyclerView bind, i.e. every scroll frame that
    // recycles a voice bubble into view) AND from the 250ms seek-progress
    // Runnable — both are hot paths where an IPC call into the media
    // server on every tick/bind is pure waste. This flag is set at every
    // point that actually changes play state (start/pause/stop/complete/
    // error) and is what those hot paths read instead.
    private volatile boolean isPlayerPlaying = false;
    // v1269: true once the CURRENT player reached onPrepared (so a paused clip can be resumed with start()).
    private boolean playerPrepared = false;
    // FIX [P3-1]: Track the ViewHolder that is currently playing so we can
    // reset its UI (icon + seekbar) when a different message starts playing.
    private VH playingVH = null;
    // v1347: the clip that is live, by MESSAGE id. Positions shift on every paging insert and holders are recycled, so every
    // "is this bubble the playing one" decision goes through this id (the position / holder are only re-linked at bind).
    private String playingMid;

    private boolean isPlayingHolder(@NonNull VH h) {
        final String pm = playingMid;
        return player != null && pm != null && h.boundMessage != null && pm.equals(midOf(h.boundMessage));
    }

    private static String midOf(@Nullable Message m) {
        if (m == null) return null;
        return m.messageId != null ? m.messageId : m.id;
    }

    /**
     * Mirrors GlobalVoicePlaybackManager's stop back onto this adapter when
     * playback was stopped from OUTSIDE this chat screen (mini player ✕ in
     * MainActivity, or the clip finishing while backgrounded) yet this
     * adapter is somehow still attached — resets the bubble UI without
     * touching the MediaPlayer again (it's already released by the manager).
     */
    private final GlobalVoicePlaybackManager.Listener globalPlaybackListener =
            new GlobalVoicePlaybackManager.Listener() {
        @Override public void onPlaybackStarted(String messageId, String chatId, String partnerUid,
                                                  String displayName, String avatarUrl, boolean outgoing) { }
        @Override public void onPlaybackToggled(String messageId, boolean playing) {
            // v1270: pause/resume that did NOT originate here (audio-focus loss/gain, mini-player button) -> sync flag, glyph, ticks
            if (player == null || playingMid == null || messageId == null || !messageId.equals(playingMid)) return;
            if (isPlayerPlaying == playing) return;
            isPlayerPlaying = playing;
            final VH pv = playingVH;
            if (pv != null) setPlayPauseIcon(pv, playing);   // v1347: the bubble may be off-screen (no holder) - state still follows
            if (pv != null && pv.boundMessage != null) notifyPlaybackChanged(pv.boundMessage, playing);
            if (playing) {
                audioPosEpoch++;
                if (seekUpdater != null) { seekHandler.removeCallbacks(seekUpdater); cancelSeekTick(); seekHandler.post(seekUpdater); }
            } else if (seekUpdater != null) {
                seekHandler.removeCallbacks(seekUpdater); cancelSeekTick();
            }
        }
        @Override public void onPlaybackStopped(String messageId) {
            // v1240: this callback is posted to main, so it can land after a newer clip already started here
            // (e.g. detach -> notifyStopped -> user taps another bubble). Only tear down if the clip that is
            // current NOW is the one that stopped (or nothing is current).
            if (playingMid != null && messageId != null && !playingMid.equals(messageId)) return;
            if (seekUpdater != null) { seekHandler.removeCallbacks(seekUpdater); }
            cancelSeekTick();
            if (playingVH != null) resetAudioUi(playingVH);
            isPlayerPlaying = false;
            player = null;
            playingVH = null;
            playingMid = null;
            playingPos = -1;
        }
    };
    // Feature 4: Voice speed. v1238: sticky across clips (last chosen speed is kept, WhatsApp-style).
    private float currentPlaybackSpeed = 1.0f;
    private String loopMid = null;   // v1349: message id of the song currently set to loop (per clip; null = none)

    private static String speedLabelFor(float s) {
        return (s == 0.5f) ? "0.5\u00D7" : (s == 1.0f) ? "1\u00D7" : (s == 1.5f) ? "1.5\u00D7" : "2\u00D7";
    }

    // Feature 3: Spoiler — per-message map of revealed span-start indices.
    // Keyed by messageId so reveal state persists across recycler reuse.
    // When user taps a spoiler span, its startIndex is added here and the
    // adapter rebinds that position (notifyItemChanged) to re-draw revealed.
    private final java.util.Map<String, java.util.Set<Integer>> revealedSpoilers
            = new java.util.HashMap<>();
    // FIX: SeekBar progress update via Handler — 250ms interval during playback
    private final android.os.Handler seekHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable seekUpdater;
    // v1264 PERF (#2): the playback tick is vsync-aligned (Choreographer) instead of Handler.postDelayed, so the repaint it
    // triggers lands in the SAME frame the tick ran in. cancelSeekTick() must accompany every removeCallbacks(seekUpdater).
    private android.view.Choreographer.FrameCallback seekFrameCb;
    private void scheduleSeekTick(final Runnable r, long delayMs) {
        cancelSeekTick();
        final android.view.Choreographer.FrameCallback cb = new android.view.Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (seekFrameCb == this) seekFrameCb = null;
                r.run();
            }
        };
        seekFrameCb = cb;
        android.view.Choreographer.getInstance().postFrameCallbackDelayed(cb, delayMs);
    }
    private void cancelSeekTick() {
        final android.view.Choreographer.FrameCallback cb = seekFrameCb;
        if (cb != null) { seekFrameCb = null; android.view.Choreographer.getInstance().removeFrameCallback(cb); }
    }
    // v1264 PERF: bumped on every seek / speed change so the playback tick re-reads the real position (binder call) instead of
    // extrapolating from its last anchor.
    private int audioPosEpoch = 0;

    // ── Interface for long-press actions ─────────────────────────
    public interface ActionListener {
        void onReply(Message m);
        void onNavigateToOriginal(String messageId);
        /**
         * BUG FIX: status-reply/reaction quote boxes (replyToId = "status_"+id)
         * need to know WHO SENT this chat message to figure out who actually
         * owns the status — it is NOT always the chat partner. If I sent this
         * message (I replied/reacted to partner's status), partner owns the
         * status. If the PARTNER sent this message (they replied/reacted to
         * MY status), I own the status. The single-arg overload above has no
         * way to tell these apart, so it always assumed "partner owns it" —
         * correct only for the first case, wrong for the second, which made
         * tapping a reply/reaction to your OWN status show "This status is no
         * longer available". Default implementation falls back to the old
         * (partner-always-owns-it) behavior for callers that don't override it.
         */
        default void onNavigateToOriginal(String messageId, String senderId) {
            onNavigateToOriginal(messageId);
        }
        void onDelete(Message m);
        void onReact(Message m, String emoji);
        void onStar(Message m);
        void onCopy(Message m);
        void onForward(Message m);
        /** Called when user taps the ⚠ failed-status icon to retry sending. */
        default void onRetry(Message m) {}
        /** User tapped the X on an uploading media bubble — cancel that upload (bubble flips to the retry gate). */
        default void onCancelUpload(Message m) {}
        /** Whether this screen can cancel uploads (1:1 chat); the X is only drawn when true. */
        default boolean canCancelUpload() { return false; }
        /** Called when user chooses Edit from the action sheet (own messages only). */
        default void onEdit(Message m) {}
        /** Called when user taps the "✏️ edited" tag on a bubble's timestamp
         *  to view every prior version of the message text. */
        default void onShowEditHistory(Message m) {}
        /** Called when user pins or unpins a message from the action sheet. */
        default void onPin(Message m) {}
        /** Called when user taps a poll option to cast/change their vote. */
        default void onPollVote(Message m, int optionIndex) {}
        /** Called when user taps a message's existing reactions row (the small
         *  "❤️2 👍1" chip under a bubble) to see who reacted with what. */
        default void onReactionTap(Message m) {}
        /** Called when poll creator chooses Close/Reopen poll from the action sheet. */
        default void onPollToggleClose(Message m) {}
        /** Called whenever OUR OWN audio/video playback for this message
         *  starts or stops (play, pause, finish, error, or switching to a
         *  different bubble) — lets ChatPlaybackPresenceController publish
         *  a real-time "listening…/watching…" badge to the partner. */
        default void onPlaybackStateChanged(Message m, boolean playing) {}
        /** v1278: fired once, the first time an audio/video bubble binds in this chat (lazy presence listener). */
        default void onMediaBubbleBound() {}
        /** Called when user taps "Info" on a message to see delivery/read receipts. */
        default void onInfo(Message m) {}
        /**
         * Feature 2: Called when the user taps "Save" or "Unsave" in the
         * long-press action sheet. The implementor should toggle the
         * SavedMessageEntity in Room and show a snackbar.
         * @param m        The message to save/unsave.
         * @param save     true = save, false = unsave.
         */
        default void onSaveMessage(Message m, boolean save) {}
        /** Called when user chooses "Translate" from the long-press action sheet
         *  on a text message. Implementor should call the translate API and
         *  show the result (e.g. a small dialog/snackbar with original + translated text). */
        default void onTranslate(Message m) {}
        /** Feature: group sender-avatar tap. Called when the user taps a
         *  received group message's WhatsApp-style sender-avatar circle —
         *  implementor should open the full-screen avatar viewer for
         *  {@code m.senderId} (e.g. via DialogFullscreenHelper.showAvatarZoom()). */
        default void onGroupSenderAvatarClick(Message m) {}
        /** Group sender-name row tap — same member sheet as the avatar tap. */
        default void onGroupSenderNameClick(Message m) {}
        /** Feature: group sender-avatar long-press. Called when the user
         *  long-presses the same avatar circle — implementor should insert
         *  an "@Name " mention for {@code m.senderId}/{@code m.senderName}
         *  into the compose box (e.g. via GroupMentionController.insertMention()). */
        default void onGroupSenderAvatarLongClick(Message m) {}
        /** Feature: poll-voters strip tap (group, non-anonymous polls only). Implementor
         *  should show who voted for which option. */
        default void onPollVotersTap(Message m) {}
    }

    // ── Multi-select interface ────────────────────────────────────
    public interface MultiSelectListener {
        void onSelectionChanged(int count);
    }

    // ── Multi-select state ────────────────────────────────────────
    private boolean multiSelectMode = false;
    private final java.util.Set<String> selectedMessageIds = new java.util.HashSet<>();

    // ── "Currently viewing this message" live dots ──────────────────────
    // Set of messageIds that some OTHER participant currently has scrolled
    // into view, fed by ChatPresenceController / GroupWatchingController
    // listening on chatViewing/{chatOrGroupId}/*. Purely additive — never
    // touches tv_status (delivered/read ticks).
    private java.util.Set<String> currentlyViewedMessageIds = java.util.Collections.emptySet();

    /** Replaces the set of "being viewed right now" message ids and
     *  refreshes only the rows whose dot state actually changed. */
    public void setViewingMessageIds(java.util.Set<String> newIds) {
        if (newIds == null) newIds = java.util.Collections.emptySet();
        java.util.Set<String> old = currentlyViewedMessageIds;
        if (old.equals(newIds)) return;
        java.util.Set<String> changed = new java.util.HashSet<>(old);
        changed.addAll(newIds);
        currentlyViewedMessageIds = newIds;
        notifyVisiblePresenceChanges(changed);
    }

    // ── "Someone is currently composing a reply to this message" glow ──────
    // Sibling set to currentlyViewedMessageIds, but scoped to whatever
    // bubble a participant has open in the reply bar AND is actively typing
    // into right now (not just "scrolled into view"). Fed by
    // ChatPresenceController / GroupChatActivity listening on
    // chatTypingReply/{chatOrGroupId}/{uid} = messageId | null.
    private java.util.Set<String> replyTargetMessageIds = java.util.Collections.emptySet();

    /** Replaces the set of "being replied to right now" message ids and
     *  refreshes only the rows whose highlight state actually changed. */
    public void setReplyTargetMessageIds(java.util.Set<String> newIds) {
        if (newIds == null) newIds = java.util.Collections.emptySet();
        java.util.Set<String> old = replyTargetMessageIds;
        if (old.equals(newIds)) return;
        java.util.Set<String> changed = new java.util.HashSet<>(old);
        changed.addAll(newIds);
        replyTargetMessageIds = newIds;
        notifyVisiblePresenceChanges(changed);
    }

    // ── "Someone is currently playing this voice note / video" badge ───────
    // Sibling of currentlyViewedMessageIds, but for actual audio/video
    // PLAYBACK rather than scroll position. Fed by ChatPlaybackPresenceController
    // listening on chatPlayback/{chatOrGroupId}/{uid} = messageId | null.
    private java.util.Set<String> currentlyPlayingMessageIds = java.util.Collections.emptySet();

    /** Replaces the set of "being played right now" message ids and
     *  refreshes only the rows whose badge state actually changed. */
    public void setPlayingMessageIds(java.util.Set<String> newIds) {
        if (newIds == null) newIds = java.util.Collections.emptySet();
        java.util.Set<String> old = currentlyPlayingMessageIds;
        if (old.equals(newIds)) return;
        java.util.Set<String> changed = new java.util.HashSet<>(old);
        changed.addAll(newIds);
        currentlyPlayingMessageIds = newIds;
        notifyVisiblePresenceChanges(changed);
    }

    /**
     * Refresh only attached rows whose presence state changed.
     * PagingDataAdapter positions can shift as pages load or invalidate, so a
     * permanent id-to-position index would add stale-position risk. The
     * RecyclerView already owns the authoritative attached-holder set; scanning
     * that small window keeps this O(visible children), not O(all messages).
     *
     * Rows outside the attached window read the latest presence sets on their
     * next normal bind, so they do not need an immediate notification.
     */
    private void notifyVisiblePresenceChanges(java.util.Set<String> changedIds) {
        if (changedIds == null || changedIds.isEmpty()) return;
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return;

        for (int childIndex = 0; childIndex < rv.getChildCount(); childIndex++) {
            android.view.View child = rv.getChildAt(childIndex);
            RecyclerView.ViewHolder rawHolder = rv.getChildViewHolder(child);
            if (!(rawHolder instanceof VH)) continue;

            VH holder = (VH) rawHolder;
            Message message = holder.boundMessage;
            if (message == null) continue;
            String id = message.messageId != null ? message.messageId : message.id;
            if (id == null || !changedIds.contains(id)) continue;

            int position = holder.getBindingAdapterPosition();
            if (position != RecyclerView.NO_POSITION) {
                // Payload-only refresh: no Glide reload, Linkify pass, full
                // bubble redraw or countdown restart for a dot/badge change.
                notifyItemChanged(position, PAYLOAD_PRESENCE);
            }
        }
    }

    private MultiSelectListener multiSelectListener;

    public void setMultiSelectListener(MultiSelectListener l) { this.multiSelectListener = l; }
    public ActionListener getActionListener() { return actionListener; }

    /** Called once by the Activity right after construction — threads chatId
     *  through to the video tap-to-view Intent so MediaViewerActivity can
     *  publish playback presence (see class-level field doc above). */
    public void setChatId(String chatId) { this.chatId = chatId; }

    // v1489: group chats never call setChatId() (chatId drives many 1:1-only caches), so the mini-player strip gets the groupId here.
    private String voiceGroupId;
    public void setVoiceGroupId(String groupId) { this.voiceGroupId = groupId; }

    /** The OTHER party's uid in this 1:1 chat — set once by ChatActivity right
     *  after construction. Needed because a voice-note Message's senderId is
     *  the current user's own uid for outgoing clips, so it can't be used to
     *  identify "who to reopen" from GlobalVoicePlaybackManager's mini player. */
    private String partnerUid;
    public void setPartnerUid(String partnerUid) { this.partnerUid = partnerUid; }

    // ── Chat avatars (1:1 + group, BOTH sides) ─────────────────────────────
    // Photo URLs come from data the screen already holds (intent extras / auth
    // profile) — no extra Firebase/Room read per message or per bind. Groups use
    // the live groupMemberPhotos map instead (myPhotoUrl is only its fallback).
    private String myPhotoUrl = "";
    private String partnerPhotoUrl = "";

    /** 1:1 chats: the partner's photo (same URL the toolbar header avatar uses). */
    public void setPartnerPhotoUrl(@Nullable Context ctx, @Nullable String url) {
        final String v = url != null ? url : "";
        if (v.equals(partnerPhotoUrl)) return;
        partnerPhotoUrl = v;
        onChatAvatarUrlChanged(ctx, v);
    }

    /** My own photo (sent-side avatar). Defaults to the auth profile photo at construction. */
    public void setMyPhotoUrl(@Nullable Context ctx, @Nullable String url) {
        // v832: sent-side avatar removed -> remember the value but don't prefetch / notify any row.
        final String v = url != null ? url : "";
        myPhotoUrl = v;
    }

    /** Warm the one URL that changed (same pipeline/tier the bind uses, so the
     *  bind is an L2 hit) and refresh only the visible run-tail avatar rows. */
    private void onChatAvatarUrlChanged(@Nullable Context ctx, @NonNull String url) {
        if (ctx != null && !url.isEmpty() && prefetchedSenderPhotoUrls.add(url)) {
            com.callx.app.cache.ChatAvatarBinder.prefetchBatch(ctx, java.util.Collections.singleton(url));
        }
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return; // not attached yet — first bind reads the fresh value
        int count = getItemCount();
        if (count == 0) return;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (!(lm instanceof androidx.recyclerview.widget.LinearLayoutManager)) return;
        androidx.recyclerview.widget.LinearLayoutManager llm = (androidx.recyclerview.widget.LinearLayoutManager) lm;
        int first = llm.findFirstVisibleItemPosition();
        int last = llm.findLastVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return;
        int start = Math.max(0, first - MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
        int end = Math.min(count - 1, last + MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
        for (int i = start; i <= end; i++) {
            Message m = peek(i);
            if (m == null || m.senderId == null) continue;
            if (currentUid != null && currentUid.equals(m.senderId)) continue; // v832: own rows have no avatar
            if (isGroupAvatarRunTail(i, m)) notifyItemChanged(i, PAYLOAD_GROUP_SENDER);
        }
    }

    /** Photo URL for the avatar beside {@code m}'s bubble (no I/O). Empty = placeholder circle. */
    private String avatarUrlFor(@NonNull Message m, boolean sent) {
        if (isGroup) {
            String u = m.senderId != null ? groupMemberPhotos.get(m.senderId) : null;
            if ((u == null || u.isEmpty()) && sent) u = myPhotoUrl;
            return u;
        }
        return sent ? myPhotoUrl : partnerPhotoUrl;
    }

    /** Which canvas rows carry a chat avatar: every sent/received bubble (1:1 + group); a
     *  received GROUP row only when it has a sender name; broadcasts never. */
    private boolean avatarEligible(@NonNull Message m, boolean sent) {
        if (Boolean.TRUE.equals(m.broadcast)) return false;
        // v832: no avatar on MY OWN (sent) rows -> no reserved avatar column, so own bubbles get the
        // full width, and no avatar load/measure/notify work for them. Received rows unchanged.
        if (sent) return false;
        // v810: "Show avatars" setting off -> no avatar and NO reserved column (full bubble width).
        if (!ChatAvatarPrefs.isShowAvatars()) return false;
        // v807: avatar lives on the SAME bubble as the tail, so only tail-capable bubbles carry
        // one. This also keeps status_seen / reel_seen (own avatar), reel cards, contact,
        // location, call and view-once rows completely untouched.
        if (!drawsTailCapableBubble(m)) return false;
        return sent || !isGroup || (m.senderName != null && !m.senderName.isEmpty());
    }

    /**
     * Finds a Message in the currently loaded paging snapshot by id.
     * Used by ChatActivity/GroupChatActivity to resolve the message that
     * GalleryReplyBridge points at after a swipe-up-to-reply gesture in
     * MediaViewerActivity's grouped-media gallery. Returns null if the
     * message has scrolled out of the loaded window or id is null.
     */
    public Message findMessageById(String id) {
        if (id == null || id.isEmpty()) return null;
        int position = findMessagePositionById(id);
        return position == RecyclerView.NO_POSITION ? null : getItem(position);
    }

    public void enterMultiSelectMode(Message firstMessage) {
        multiSelectMode = true;
        selectedMessageIds.clear();
        String id = firstMessage != null ? firstMessage.messageId : null;
        if (id == null && firstMessage != null) id = firstMessage.id;
        if (id != null) selectedMessageIds.add(id);
        // PERF ADV: was notifyItemRangeChanged(0, getItemCount()) — touches
        // EVERY row in the whole chat just to dim the ones that aren't
        // selected, even though only the on-screen rows are visibly
        // affected. On a chat with thousands of messages that's a huge
        // rebind burst for a single long-press. notifyVisibleRangeChanged()
        // limits this to what's actually on screen (+ a small buffer for
        // prefetched/cached rows just off-screen).
        notifyVisibleRangeChanged(PAYLOAD_SELECTION);
        if (multiSelectListener != null) multiSelectListener.onSelectionChanged(selectedMessageIds.size());
    }

    public void exitMultiSelectMode() {
        multiSelectMode = false;
        selectedMessageIds.clear();
        // PERF ADV: see enterMultiSelectMode() above — same visible-range-only fix.
        notifyVisibleRangeChanged(PAYLOAD_SELECTION);
        if (multiSelectListener != null) multiSelectListener.onSelectionChanged(0);
    }

    /**
     * Notifies only the currently visible rows (plus a small buffer for
     * rows RecyclerView has already prefetched/cached just off-screen), not
     * the entire list — used when toggling multi-select mode, where every
     * row's selection-highlight state needs to be repainted but only the
     * ones actually on screen (or about to be) are visible to the user.
     * Falls back to the old full-range notify if the RecyclerView isn't
     * attached yet or isn't using a LinearLayoutManager (defensive — this
     * chat always uses one in practice).
     */
    private void notifyVisibleRangeChanged(Object payload) {
        notifyVisibleRangeChanged(payload, 8);
    }

    /**
     * v930: {@code bufferRows} = 0 for theme / bubble-colour changes — off-screen cached holders are fixed
     * by {@link #onViewAttachedToWindow} (one int compare) instead of refreshing ~16 rows nobody sees.
     */
    private void notifyVisibleRangeChanged(Object payload, int bufferRows) {
        androidx.recyclerview.widget.RecyclerView.LayoutManager lm =
                attachedRecyclerView != null ? attachedRecyclerView.getLayoutManager() : null;
        if (lm instanceof androidx.recyclerview.widget.LinearLayoutManager) {
            androidx.recyclerview.widget.LinearLayoutManager llm =
                    (androidx.recyclerview.widget.LinearLayoutManager) lm;
            int first = llm.findFirstVisibleItemPosition();
            int last = llm.findLastVisibleItemPosition();
            if (first != androidx.recyclerview.widget.RecyclerView.NO_POSITION
                    && last != androidx.recyclerview.widget.RecyclerView.NO_POSITION) {
                int start = Math.max(0, first - bufferRows);
                int end = Math.min(getItemCount() - 1, last + bufferRows);
                notifyItemRangeChanged(start, end - start + 1, payload);
                return;
            }
        }
        // Defensive fallback — layout not measured yet, or a different
        // LayoutManager type. Correct either way, just not the optimized path.
        notifyItemRangeChanged(0, getItemCount(), payload);
    }

    /**
     * PERF: theme (night-mode) toggle — every bubble's colors need to be
     * re-resolved (they're picked up automatically via
     * ContextCompat.getColor()/theme attrs during a normal bind), but that
     * only has to happen for rows actually on screen. Reuses the same
     * visible-range-only path as multi-select instead of
     * notifyDataSetChanged(), which would force a full-list rebind burst on
     * every theme switch regardless of chat length.
     */
    public void notifyThemeChanged() {
        notifyVisibleRangeChanged(PAYLOAD_THEME, 0);   // v930: cached rows self-heal on attach
    }

    /** v929: user applied new bubble colours — repaint only visible rows that are not yet on this colour version. */
    private int lastInsetEpochSeen = com.callx.app.utils.BubbleColorStore.sInsetEpoch;   // v1428
    private int lastInsetApplyEpochSeen = com.callx.app.utils.BubbleColorStore.sInsetApplyEpoch;   // v1430

    private static void pinAnchorForInsetChange(RecyclerView rv) {
        final RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (!(lm instanceof androidx.recyclerview.widget.LinearLayoutManager)) return;
        final androidx.recyclerview.widget.LinearLayoutManager llm = (androidx.recyclerview.widget.LinearLayoutManager) lm;
        final boolean rev = llm.getReverseLayout();
        final int pos = rev ? llm.findFirstVisibleItemPosition() : llm.findLastVisibleItemPosition();
        if (pos == RecyclerView.NO_POSITION) return;
        final View v = llm.findViewByPosition(pos);
        if (v == null) return;
        final int offset = rev ? (rv.getHeight() - rv.getPaddingBottom() - v.getBottom())   // start edge = bottom when reversed
                               : (v.getTop() - rv.getPaddingTop());
        llm.scrollToPositionWithOffset(pos, offset);
    }

    public void notifyBubbleColorChanged() {
        // v933: no notifyItemRangeChanged (no RecyclerView change dispatch / layout pass): refresh the attached
        // holders directly. Cached off-screen holders self-heal in onViewAttachedToWindow via colorEpoch.
        final RecyclerView rv = attachedRecyclerView;
        if (rv == null) { notifyVisibleRangeChanged(PAYLOAD_BUBBLE_COLOR, 0); return; }
        final int ep = com.callx.app.utils.BubbleColorStore.sEpoch;
        final int iep = com.callx.app.utils.BubbleColorStore.sInsetEpoch;
        // v1428: the media gap changed -> photo rows change height. Pin the bottom-most visible row (chat is stackFromEnd)
        // to its current screen offset BEFORE the relayout, so the conversation doesn't slide under the user's thumb.
        // scrollToPositionWithOffset only records a pending anchor (no extra layout pass); it is consumed by the one
        // layout pass the row relayouts already cause. Once per Apply.
        if (iep != lastInsetEpochSeen) {
            lastInsetEpochSeen = iep;
            // v1430: pin ONLY for a real user Apply (not the cold-start settings load) and only while the list is idle, so the
            // chat-open path keeps its zero-programmatic-scroll rule and a drag/fling is never hijacked.
            final int aep = com.callx.app.utils.BubbleColorStore.sInsetApplyEpoch;
            final boolean userApplied = aep != lastInsetApplyEpochSeen;
            lastInsetApplyEpochSeen = aep;
            // v1429: pin only if a visible row will really change height (no media on screen -> no extra layout pass at all)
            if (userApplied && rv.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
                for (int i = 0, c = rv.getChildCount(); i < c; i++) {
                    final RecyclerView.ViewHolder vh0 = rv.getChildViewHolder(rv.getChildAt(i));
                    if (vh0 instanceof VH && ((VH) vh0).canvasView != null && ((VH) vh0).canvasView.usesMediaGap()) {
                        pinAnchorForInsetChange(rv);
                        break;
                    }
                }
            }
        }
        final long _d0 = com.callx.app.debug.BubblePerfStats.t();
        int _rows = 0;
        final int n = rv.getChildCount();
        for (int i = 0; i < n; i++) {
            final RecyclerView.ViewHolder vh = rv.getChildViewHolder(rv.getChildAt(i));
            if (!(vh instanceof VH)) continue;
            final VH h = (VH) vh;
            if (h.canvasView != null) {
                if (h.colorEpoch == ep && h.insetEpoch == iep) continue;
                h.colorEpoch = ep;
                h.insetEpoch = iep;
                _rows++;
                h.canvasView.refreshBubbleColors();   // per-side int compare; repaints only the changed side; media rows re-layout on a gap change
            } else {
                if (h.colorEpoch == ep) continue;     // v1428: gap-only change -> date/system rows untouched
                h.colorEpoch = ep;
                _rows++;
                final int pos = h.getBindingAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) onBindViewHolder(h, pos);
            }
        }
        if (_d0 != 0L) com.callx.app.debug.BubblePerfStats.colorDirect(_rows, System.nanoTime() - _d0);
    }

    /** Rows kept warm either side of the viewport — matches the largest
     *  itemViewCacheSize() AdaptiveChatScrollPolicy hands out (16), so a
     *  cached-but-offscreen holder can't come back with a stale placeholder. */
    private static final int MEMBER_AVATAR_NOTIFY_BUFFER_ROWS = 16;

    // v1335: senders that are no longer members (left / removed) are not in the member-name warm list, so their
    // first bind would measureText on the main thread. Warm the newest loaded rows' names off-thread, once each.
    private kotlin.jvm.functions.Function0<kotlin.Unit> pagesWarmListener;
    private final java.util.HashSet<String> warmedSenderNames = new java.util.HashSet<>();
    private static final int WARM_SCAN_ROWS = 80;

    private kotlin.Unit warmSenderNamesFromPages() {
        if (!isGroup) return kotlin.Unit.INSTANCE;
        final int count = getItemCount();
        java.util.ArrayList<String> fresh = null;
        for (int i = count - 1, n = 0; i >= 0 && n < WARM_SCAN_ROWS; i--, n++) {
            final Message m = peek(i);
            if (m == null || m.senderName == null || m.senderName.isEmpty()) continue;
            if (warmedSenderNames.contains(m.senderName)) continue;
            if (warmedSenderNames.size() >= 512) warmedSenderNames.clear();
            warmedSenderNames.add(m.senderName);
            if (fresh == null) fresh = new java.util.ArrayList<>(8);
            fresh.add(m.senderName);
        }
        if (fresh != null) com.callx.app.conversation.canvas.MessageBubbleCanvasView.precomputeGroupSenderNames(fresh);
        return kotlin.Unit.INSTANCE;
    }

    /**
     * PERF (group avatar rebind churn): call when one or more members'
     * profile-photo URL actually changed in the live groupMemberPhotos map
     * (first arrival OR a replaced photo — callers must diff before calling,
     * see GroupChatActivity#putMemberPhoto). Previously nothing at all
     * happened here (setMemberPhotos() is a stored-only no-op), so a photo
     * that resolved AFTER a row was bound left that row on the placeholder
     * circle until the user scrolled it out and back in.
     *
     * The old-school fix would be notifyItemChanged(pos) / notifyDataSetChanged()
     * — a full bind: re-measure, Linkify, media/reply/Glide rebinds, all to
     * swap one 20dp bitmap. Instead this scans ONLY the on-screen rows (+
     * MEMBER_AVATAR_NOTIFY_BUFFER_ROWS either side for cached holders) and
     * fires notifyItemChanged(pos, PAYLOAD_GROUP_SENDER) for just the rows
     * whose sender is in {@code changedUids}. onBindViewHolder(payloads)
     * routes that to bindGroupSenderOnly() → setGroupSenderAvatarBitmap()
     * → invalidate() — the bubble is NOT re-measured.
     *
     * Rows outside the scanned window aren't touched: they haven't been
     * bound yet, so their first bind reads the already-updated map.
     * Uses peek() (not getItem()) so this scan never triggers Paging
     * page-load hints. Main thread only (same as every notify*()).
     */
    public void onMemberPhotosChanged(@Nullable java.util.Collection<String> changedUids) {
        if (!isGroup || changedUids == null || changedUids.isEmpty()) return;
        // v1128: was bumpSeenByEpoch() + bumpPhotosEpoch() — ONE member's new photo made EVERY seen-by, reactor and
        // poll-voter memo stale (all re-selected, re-keyed, re-resolved and re-recorded on their next bind/prefetch).
        // Now only the memos that actually contain a changed uid are rebuilt (checked lazily at bind time).
        notePhotosChanged(changedUids);
        // Batch-warm the visible members' avatars (coalesced — a burst of
        // per-member photo arrivals becomes one preload batch).
        prefetchSenderAvatars();
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return; // not attached yet — first bind reads the fresh map
        // v1123: the epoch bumps above stay immediate (a bind in between already reads the fresh map/keys), but the
        // row scan + notifyItemChanged fan-out is coalesced: on open the member photos trickle in one profile read
        // at a time, and every call used to rescan the window and re-notify every visible own/reactor/poll row.
        // Now a burst becomes ONE scan per frame over the union of changed uids.
        pendingPhotoUids.addAll(changedUids);
        if (photoFlushQueued) return;
        photoFlushQueued = true;
        rv.postOnAnimation(memberPhotoFlushRunnable);
    }

    /** v1123: uids whose photo changed since the last flush (main thread only). */
    private final java.util.HashSet<String> pendingPhotoUids = new java.util.HashSet<>();
    private boolean photoFlushQueued;
    private final Runnable memberPhotoFlushRunnable = () -> {
        photoFlushQueued = false;
        flushMemberPhotoChanges();
    };

    private void flushMemberPhotoChanges() {
        final RecyclerView rv = attachedRecyclerView;
        final java.util.Collection<String> changedUids = pendingPhotoUids;
        if (rv != null && !changedUids.isEmpty() && rv.isComputingLayout()) {
            photoFlushQueued = true; // never notify mid-layout: try again next frame, keep the pending set
            rv.postOnAnimation(memberPhotoFlushRunnable);
            return;
        }
        try {
            if (rv == null || changedUids.isEmpty()) return;
        int count = getItemCount();
        if (count == 0) return;

        int start = 0;
        int end = count - 1;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof androidx.recyclerview.widget.LinearLayoutManager) {
            androidx.recyclerview.widget.LinearLayoutManager llm =
                    (androidx.recyclerview.widget.LinearLayoutManager) lm;
            int first = llm.findFirstVisibleItemPosition();
            int last = llm.findLastVisibleItemPosition();
            if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) {
                return; // nothing laid out yet — first bind reads the fresh map
            }
            start = Math.max(0, first - MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
            end = Math.min(count - 1, last + MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
        }
        // else: unexpected LayoutManager — scan the whole (already-loaded) list.

        for (int i = start; i <= end; i++) {
            Message m = peek(i);
            if (m == null || m.senderId == null) continue;
            // Reactor / voter faces on ANY row (mine or not). Integer payloads
            // first — RecyclerView merges payloads in notify order and the
            // combined-flags path only looks at element 0.
            int faceFlags = 0; // ONE combined Integer payload (the flags path only reads element 0)
            if (m.reactions != null && !m.reactions.isEmpty()) {
                for (String cu : changedUids) {
                    if (m.reactions.containsKey(cu)) { faceFlags |= FLAG_REACTIONS; break; }
                }
            }
            if (m.pollVotes != null && !m.pollVotes.isEmpty() && !Boolean.TRUE.equals(m.pollAnonymous)) {
                for (String cu : changedUids) {
                    if (m.pollVotes.containsKey(cu)) { faceFlags |= FLAG_POLL; break; }
                }
            }
            if (faceFlags != 0) notifyItemChanged(i, Integer.valueOf(faceFlags));
            if (currentUid != null && currentUid.equals(m.senderId)) {
                // My own row: its "Seen by" strip shows readers' photos. The
                // strip key embeds each photo, so a plain re-eval swaps just
                // the circles that changed.
                if (m.readBy != null && !m.readBy.isEmpty()) {
                    for (String cu : changedUids) {
                        if (m.readBy.containsKey(cu)) { notifyItemChanged(i, PAYLOAD_READ_BY); break; }
                    }
                }
                // v832: no sent-side avatar anymore -> nothing to refresh on my own row.
                continue;
            }
            // Only run-tail rows draw an avatar — skip the rest (no payload bind).
            if (changedUids.contains(m.senderId) && isGroupAvatarRunTail(i, m)) {
                notifyItemChanged(i, PAYLOAD_GROUP_SENDER);
            }
        }
        } finally {
            changedUids.clear();
        }
    }

    // ── Batch prefetch of group sender avatars ───────────────────────────
    private static final int SENDER_AVATAR_PREFETCH_MAX = 24;       // distinct photos per run
    private static final int SENDER_AVATAR_PREFETCH_TAIL_ROWS = 40; // newest rows scanned when nothing's laid out yet
    private static final long SENDER_AVATAR_PREFETCH_COALESCE_MS = 100L;
    /** Photo URLs already handed to prefetchBatch() this session — keeps
     *  repeated triggers (every photo arrival, first pages update) idempotent. */
    private final java.util.HashSet<String> prefetchedSenderPhotoUrls = new java.util.HashSet<>();
    private boolean senderAvatarPrefetchQueued;
    private final Runnable senderAvatarPrefetchRunnable = () -> {
        senderAvatarPrefetchQueued = false;
        runSenderAvatarPrefetch();
    };

    /**
     * PERF: warm every avatar the group screen is about to need in ONE batch
     * instead of letting each row discover its own on bind. Call when the
     * first pages land and whenever member photos arrive (onMemberPhotosChanged
     * does this itself). Coalesced: any number of calls inside
     * SENDER_AVATAR_PREFETCH_COALESCE_MS produce a single batch, so
     * per-member profile reads trickling in still batch up. Idempotent.
     * No-op for 1:1 chats or before the RecyclerView is attached.
     */
    public void prefetchSenderAvatars() {
        if (!isGroup || senderAvatarPrefetchQueued) return;
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return;
        senderAvatarPrefetchQueued = true;
        rv.postDelayed(senderAvatarPrefetchRunnable, SENDER_AVATAR_PREFETCH_COALESCE_MS);
    }

    private void runSenderAvatarPrefetch() {
        RecyclerView rv = attachedRecyclerView;
        if (rv == null || !isGroup) return;
        int count = getItemCount();
        if (count == 0) return;

        // Which rows count as "visible members": the laid-out viewport (±cache
        // buffer) when there is one; otherwise the newest rows (the list is
        // stackFromEnd, so right after open that's what's about to show).
        int start = Math.max(0, count - SENDER_AVATAR_PREFETCH_TAIL_ROWS);
        int end = count - 1;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof androidx.recyclerview.widget.LinearLayoutManager) {
            androidx.recyclerview.widget.LinearLayoutManager llm =
                    (androidx.recyclerview.widget.LinearLayoutManager) lm;
            int first = llm.findFirstVisibleItemPosition();
            int last = llm.findLastVisibleItemPosition();
            if (first != RecyclerView.NO_POSITION && last != RecyclerView.NO_POSITION) {
                start = Math.max(0, first - MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
                end = Math.min(count - 1, last + MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
            }
        }

        java.util.LinkedHashSet<String> photos = new java.util.LinkedHashSet<>();
        for (int i = end; i >= start && photos.size() < SENDER_AVATAR_PREFETCH_MAX; i--) { // newest first
            Message m = peek(i);
            if (m == null) continue;

            // Feature 8 — join/leave system rows: eventPhoto rides on the
            // message itself (set once at post time), so no groupMemberPhotos
            // lookup is needed — warm it directly at the same TIER_INLINE
            // bindBitmap() reads (see onBindViewHolder's system-row branch).
            if ("system".equals(m.type) && m.eventUid != null && !m.eventUid.isEmpty()) {
                String ep = m.eventPhoto;
                if (ep != null && !ep.isEmpty() && prefetchedSenderPhotoUrls.add(ep)) photos.add(ep);
                continue;
            }

            if (m.senderId == null) continue;

            // Feature 6 — reactor faces (first MINI_STRIP_REACTORS in reaction
            // order, matching bindReactionAvatars()) and non-anonymous poll
            // voter faces (up to SEEN_BY_MAX_CIRCLES, matching bindPollVoters()) —
            // warmed on ANY row (mine or not), same as their bind-time source.
            if (m.reactions != null && !m.reactions.isEmpty()) {
                int shown = 0;
                for (String ruid : m.reactions.keySet()) {
                    if (++shown > MINI_STRIP_REACTORS || photos.size() >= SENDER_AVATAR_PREFETCH_MAX) break;
                    if (ruid == null) continue;
                    String rp = groupMemberPhotos.get(ruid);
                    if (rp != null && !rp.isEmpty() && prefetchedSenderPhotoUrls.add(rp)) photos.add(rp);
                }
            }
            if (m.pollVotes != null && !m.pollVotes.isEmpty() && !Boolean.TRUE.equals(m.pollAnonymous)) {
                int shown = 0;
                for (String vuid : m.pollVotes.keySet()) {
                    if (++shown > SEEN_BY_MAX_CIRCLES || photos.size() >= SENDER_AVATAR_PREFETCH_MAX) break;
                    if (vuid == null) continue;
                    String vp = groupMemberPhotos.get(vuid);
                    if (vp != null && !vp.isEmpty() && prefetchedSenderPhotoUrls.add(vp)) photos.add(vp);
                }
            }

            if (m.senderId.equals(currentUid)) {
                // My own row: warm EXACTLY the faces its "Seen by" strip will draw (v1122: same selection as the
                // bind — earliest readers, moved-down readers excluded, 4 + "+N" chip — via the shared memo, so
                // the later bind also skips its 80-row scan). Was: first 5 of readBy in HashMap order.
                if (canShowSeenBy(m)) {
                    final SeenByBound sb = seenByBoundFor(i, m, rv.getContext());
                    if (sb != null) {
                        for (int k = 0; k < sb.shown && photos.size() < SENDER_AVATAR_PREFETCH_MAX; k++) {
                            final String rp = sb.urls[k];
                            if (rp != null && !rp.isEmpty() && prefetchedSenderPhotoUrls.add(rp)) photos.add(rp);
                        }
                    }
                }
                continue; // v832: no sent-side avatar to warm
            }
            String photo = groupMemberPhotos.get(m.senderId);
            if (photo == null || photo.isEmpty()) continue;
            if (prefetchedSenderPhotoUrls.add(photo)) photos.add(photo);
        }
        if (!photos.isEmpty()) {
            com.callx.app.cache.ChatAvatarBinder.prefetchBatch(rv.getContext(), photos);
        }
    }

    /**
     * Feature 7 — "Messages from <member>" filter: called by
     * {@code GroupChatActivity#openMemberMessageSearch} the instant the
     * filter opens. The filter jumps straight to that member's messages,
     * which are very often scrolled well outside {@link #runSenderAvatarPrefetch}'s
     * normal ± viewport window (that's the whole point of the filter — finding
     * older messages) — so without this, the first jumped-to row would cold-decode
     * its run-tail avatar. One photo, same TIER_INLINE {@code prefetchBatch()}
     * pipeline every other avatar in this adapter already shares — practically
     * always an instant L2 hit anyway, since the same member's avatar was almost
     * certainly already bound somewhere in the currently-loaded window.
     */
    public void prefetchMemberFilterAvatar(String senderUid) {
        RecyclerView rv = attachedRecyclerView;
        if (rv == null || !isGroup || senderUid == null || senderUid.isEmpty()) return;
        String photo = groupMemberPhotos.get(senderUid);
        if (photo == null || photo.isEmpty() || !prefetchedSenderPhotoUrls.add(photo)) return;
        com.callx.app.cache.ChatAvatarBinder.prefetchBatch(rv.getContext(), java.util.Collections.singleton(photo));
    }

    /**
     * v1129: a member's NAME changed (lives in the name row). Same window/payload path as before,
     * plus: O(1) uid lookups (HashSet instead of List.contains per row) and broadcast rows included (their
     * 📢 label carries the live name too).
     */
    public void onMemberLabelsChanged(@Nullable java.util.Collection<String> changedUids) {
        if (!isGroup || changedUids == null || changedUids.isEmpty()) return;
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return; // not attached yet — first bind reads the fresh maps
        int count = getItemCount();
        if (count == 0) return;
        final java.util.Set<String> uids = changedUids instanceof java.util.Set
                ? (java.util.Set<String>) changedUids : new java.util.HashSet<>(changedUids);
        int start = 0;
        int end = count - 1;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof androidx.recyclerview.widget.LinearLayoutManager) {
            androidx.recyclerview.widget.LinearLayoutManager llm =
                    (androidx.recyclerview.widget.LinearLayoutManager) lm;
            int first = llm.findFirstVisibleItemPosition();
            int last = llm.findLastVisibleItemPosition();
            if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return;
            start = Math.max(0, first - MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
            end = Math.min(count - 1, last + MEMBER_AVATAR_NOTIFY_BUFFER_ROWS);
        }
        for (int i = start; i <= end; i++) {
            Message m = peek(i);
            if (m == null || m.senderId == null || !uids.contains(m.senderId)) continue;
            if (Boolean.TRUE.equals(m.broadcast) || isGroupNameRunHead(i, m)) {
                notifyItemChanged(i, PAYLOAD_GROUP_LABEL);   // v1130: label-only path
            }
        }
    }

    /** Single-uid convenience for {@link #onMemberPhotosChanged(java.util.Collection)}. */
    public void onMemberPhotoChanged(@Nullable String uid) {
        if (uid == null) return;
        onMemberPhotosChanged(java.util.Collections.singleton(uid));
    }

    /**
     * PAYLOAD_GROUP_SENDER fast path: re-resolve this row's sender photo
     * from groupMemberPhotos and swap ONLY the 20dp avatar bitmap. Runs the
     * exact same ChatAvatarBinder.bindBitmap() (L2 memory hit = same frame,
     * else async Glide) the full bind uses, so it shares the same cache
     * entries. Deliberately does NOT bump h.canvasBindToken — that would
     * cancel every other in-flight callback for this row (image/reply/
     * reel thumbs); it just snapshots the current token so a recycle/rebind
     * that happens before the async load finishes still drops the result.
     */
    /**
     * v1130: PAYLOAD_GROUP_LABEL — a member was renamed. Only the name row changes:
     * no avatar resolve, no tail re-check, no spacing pass. Same gate as the full bind's name block; a row
     * that isn't a run head (or a broadcast) has no name row, so nothing to do.
     */
    private void bindGroupLabelOnly(@NonNull VH h, int position, @NonNull Message m) {
        final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
        if (cv == null || !isGroup || (currentUid != null && currentUid.equals(m.senderId))) return; // same gate as bindCanvasMessage
        if (m.senderName == null || m.senderName.isEmpty()) return;
        final boolean bc = Boolean.TRUE.equals(m.broadcast);
        if (!bc && !isGroupNameRunHead(position, m)) return;
        cv.setGroupSender(groupSenderLabel(m), m.senderId);
    }

    private void bindGroupSenderOnly(@NonNull VH h, int position, @NonNull Message m) {
        final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
        // Not a canvas row / no avatar column reserved on this row — nothing to swap.
        if (cv == null || !cv.isGroupSenderAvatarVisible()) return;
        final boolean sent = h.getItemViewType() == TYPE_CANVAS_SENT;

        // This payload is also what the observer fires when a neighbor was
        // inserted/removed, so first re-evaluate the parts that depend on
        // neighbors: the NAME (received group rows only — first bubble of the run) and — below —
        // whether this row is still the AVATAR tail. Both setters are no-ops when
        // nothing changed (the photo-changed case), and the name setter
        // re-measures only when the row's size signature actually changes.
        if (isGroup && !sent) {
            if (Boolean.TRUE.equals(m.broadcast) || isGroupNameRunHead(position, m)) {
                cv.setGroupSender(groupSenderLabel(m), m.senderId);
            } else {
                cv.clearGroupSender();
            }
            // Name visibility also drives the tight/full gap above the bubble.
            applyGroupedSpacing(h, position, m);
        }

        final boolean tail = isGroupAvatarRunTail(position, m);
        cv.setGroupSenderAvatarShown(tail);
        if (!tail) { cancelChatAvatarLoad(h); return; } // avatar now belongs to a later bubble — nothing to load
        loadChatAvatar(h, cv, m, sent, h.canvasBindToken);
    }

    /** Resolve + set the avatar bitmap: L2 hit = inline (no lambda/token/callback allocation),
     *  miss = the shared ChatAvatarBinder pipeline (same tier/cache as every other avatar). */
    private void loadChatAvatar(@NonNull VH h,
                                @NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                @NonNull Message m, boolean sent, final int token) {
        final String url = avatarUrlFor(m, sent);
        if (url == null || url.isEmpty()) {
            cancelChatAvatarLoad(h);
            cv.setGroupSenderAvatarBitmap(null); // no photo → placeholder circle
            return;
        }
        final Context c = h.itemView.getContext();
        final android.graphics.Bitmap l2 = com.callx.app.cache.ChatAvatarBinder.peekInline(c, url);
        if (l2 != null) { cancelChatAvatarLoad(h); cv.setGroupSenderAvatarBitmap(l2); return; }
        // v821: keep the handle so a recycle / retarget cancels THIS row's wait (and, if it was the
        // last row wanting this url, the Glide request itself) instead of decoding for nobody.
        cancelChatAvatarLoad(h);
        h.avatarLoad = com.callx.app.cache.ChatAvatarBinder.bindBitmapCancelable(c, url, 0L, resource -> {
            if (h.canvasBindToken != token || !cv.isGroupSenderAvatarShown()) return; // recycled/rebound or no longer the run tail
            cv.setGroupSenderAvatarBitmap(resource);
        });
    }

    /** v821: drop this holder's pending avatar callback (no-op if none / already delivered). */
    private static void cancelChatAvatarLoad(@NonNull VH h) {
        com.callx.app.cache.AvatarBitmapPipeline.Cancelable c = h.avatarLoad;
        if (c != null) { h.avatarLoad = null; c.cancel(); }
    }

    /** Full-bind entry: reserve the avatar column synchronously (correct width on frame 1),
     *  show the circle on the tail bubble (run head) only. */
    private void bindChatAvatar(@NonNull VH h,
                                @NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                int position, @NonNull Message m, boolean sent, int token) {
        if (!avatarEligible(m, sent)) { cancelChatAvatarLoad(h); cv.clearGroupSenderAvatar(); return; }
        cv.setGroupSenderAvatarTappable(!sent && isGroup);
        cv.setGroupSenderAvatarVisible(true);
        final boolean shown = isGroupAvatarRunTail(position, m);
        cv.setGroupSenderAvatarShown(shown);
        if (shown) loadChatAvatar(h, cv, m, sent, token); else cancelChatAvatarLoad(h);
    }

    /** v810: the "Show avatars" setting changed — the avatar column is layout-affecting, so every
     *  bound row needs a FULL rebind (no payload). Rare user action; off-screen rows bind fresh. */
    public void onAvatarSettingChanged() {
        final int n = getItemCount();
        if (n > 0) notifyItemRangeChanged(0, n);
    }

    public boolean isInMultiSelectMode() { return multiSelectMode; }

    /** Number shown in the "N unread messages" divider row (set once after chat open). */
    private int unreadDividerCount = 0;
    private String unreadDividerLabel;
    /** True once a divider row was bound at least once: before that, a count change needs no notify
     *  (the first bind formats the right label anyway). */
    private boolean unreadDividerBound = false;

    /** Updates the divider count and rebinds the divider row if it is on screen / in the list. */
    public void setUnreadDividerCount(int n, int dividerPos) {
        if (n == unreadDividerCount) return;
        unreadDividerCount = n;
        unreadDividerLabel = null; // re-format lazily on next bind
        // Payload -> no change-animation crossfade on the divider row. Never-bound row: nothing to refresh.
        if (unreadDividerBound && dividerPos >= 0 && dividerPos < getItemCount()) {
            notifyItemChanged(dividerPos, Boolean.TRUE);
        }
    }

    /** Sets the count BEFORE the divider row is first bound (warm seed) — no notify, no relabel flash. */
    public void presetUnreadDividerCount(int n) {
        if (n == unreadDividerCount) return;
        unreadDividerCount = n;
        unreadDividerLabel = null;
    }

    public java.util.List<Message> getSelectedMessages() {
        java.util.List<Message> result = new java.util.ArrayList<>();
        for (int i = 0; i < getItemCount(); i++) {
            Message m = getItem(i);
            if (m == null) continue;
            // BUG FIX: synthetic rows (date_separator etc.) live in the same
            // position-indexed list as real messages but were never meant to
            // be selectable — they carry no senderId/timestamp/status, so if
            // one ever slips into selectedMessageIds (e.g. a stale id from a
            // list reshuffle right after a fast send), the caller (Message
            // Info) ends up rendering a near-blank Message as if it were a
            // real received message ("Sent" fallback, no Seen/Delivered
            // rows) instead of the outgoing message the user actually
            // selected. Filter these out defensively at the source.
            if ("date_separator".equals(m.type) || "security_event".equals(m.type)
                    || "unread_divider".equals(m.type)) continue;
            if ("system".equals(m.type)) continue;
            String id = m.messageId != null ? m.messageId : m.id;
            if (id != null && selectedMessageIds.contains(id)) result.add(m);
        }
        return result;
    }

    private static final int TAG_KEY_SELECTED = 0x7F_0B_0001;

    /** v448: unregister only when this holder actually registered (skips the map op on ~every bind). */
    private static void expiryUnregister(@NonNull VH h) {
        if (h.expiryRegistered) {
            com.callx.app.utils.ExpiryTickManager.get().unregister(h);
            h.expiryRegistered = false;
        }
    }

    private void applySelectionHighlight(VH h, Message m) {
        String id = m.messageId != null ? m.messageId : m.id;
        boolean selected = id != null && selectedMessageIds.contains(id);
        if (multiSelectMode) {
            h.itemView.setAlpha(selected ? 1.0f : 0.55f);
            Boolean was = (Boolean) h.itemView.getTag(TAG_KEY_SELECTED);
            if (was == null || was != selected) {
                // PERF/OVERDRAW: setBackground(null) instead of a TRANSPARENT
                // ColorDrawable — a transparent color still queues a full-row
                // draw/blend pass (shows up as +1 layer in GPU overdraw debug),
                // whereas null background is skipped by View#draw() entirely.
                // Every row is "not selected" almost all the time, so this was
                // a wasted paint pass on nearly every bind during scroll.
                if (selected) {
                    h.itemView.setBackgroundColor(0x336200EE);
                } else {
                    h.itemView.setBackground(null);
                }
                h.itemView.setTag(TAG_KEY_SELECTED, selected);
            }
        } else {
            if (h.itemView.isActivated() || h.itemView.getTag(TAG_KEY_SELECTED) != null) {
                h.itemView.setAlpha(1.0f);
                h.itemView.setBackground(null);
                h.itemView.setTag(TAG_KEY_SELECTED, null);
            }
        }
    }

    public MessagePagingAdapter(String currentUid, boolean isGroup) {
        super(DIFF);
        this.currentUid = currentUid;
        this.isGroup    = isGroup;
        try {
            String mp = com.callx.app.utils.FirebaseUtils.getCurrentPhotoUrl(); // in-memory auth profile, no I/O
            this.myPhotoUrl = mp != null ? mp : "";
        } catch (Throwable ignored) { /* keep "" -> placeholder */ }
        // NOTE: setHasStableIds(true) + custom getItemId() was attempted here
        // but PagingDataAdapter.getItemId(int) is FINAL — it already manages
        // item identity internally via the DiffUtil.ItemCallback (DIFF above
        // handles areItemsTheSame() by messageId), so a custom getItemId()
        // isn't possible and isn't needed: DiffUtil already gives correct
        // identity tracking across submitData() calls, including the
        // warm-cache-list → real-Paging-list transition.

        // Bubble-tail staleness: a row's tail depends on the row ABOVE it (run head), so only
        // the row right after an insert/remove point needs re-evaluating (cheap payload,
        // no re-measure). Needed for every chat type, hence outside the isGroup block.
        registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            // v1129: every dispatched change invalidates the isGroupNameRunHead memo.
            @Override public void onChanged() { runHeadEpoch++; }
            @Override public void onItemRangeChanged(int positionStart, int itemCount) { runHeadEpoch++; }
            @Override public void onItemRangeChanged(int positionStart, int itemCount, @Nullable Object payload) {
                runHeadEpoch++;
            }
            @Override public void onItemRangeInserted(int positionStart, int itemCount) {
                runHeadEpoch++;
                refreshBubbleTailRow(positionStart + itemCount);
                refreshChipAbove(positionStart - 1);
            }
            @Override public void onItemRangeRemoved(int positionStart, int itemCount) {
                runHeadEpoch++;
                refreshBubbleTailRow(positionStart);
                refreshChipAbove(positionStart - 1);
            }
            @Override public void onItemRangeMoved(int fromPosition, int toPosition, int itemCount) {
                runHeadEpoch++;
                int lo = Math.min(fromPosition, toPosition);
                int hi = Math.max(fromPosition, toPosition) + itemCount;
                for (int p = Math.max(0, lo); p <= hi && p - lo < 30; p++) refreshBubbleTailRow(p);
            }
        });

        {
            // Run-boundary staleness fix (every chat type now that 1:1 shows avatars too):
            // whether a row shows the chat
            // AVATAR (tail-bound, v807) depends on the PREVIOUS row (isBubbleRunHead) and
            // whether it shows the sender NAME depends on the PREVIOUS row
            // (isGroupNameRunHead), but DiffUtil only rebinds a row whose OWN
            // content changed. A new same-sender message appended after row
            // N would leave N drawing an avatar it should now hide (two
            // avatars in one run); an older page prepended above the oldest
            // row would leave its name showing under a same-sender message.
            // Re-evaluate the rows on both sides of every insert/remove
            // point via the cheap payload path.
            registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
                // Row ABOVE the change point: its NEXT row changed (nothing avatar/tail-related since v807).
                // Row BELOW it: its PREVIOUS row changed (name run-head) — this
                // is also what fixes the oldest row when an older page is
                // prepended, and the row after a deleted message.
                @Override public void onItemRangeChanged(int positionStart, int itemCount) {
                    // v443: a changed row below may be some own row's "next own row".
                    // v1123: only if an own row (or an unloaded one) is in the range — a changed RECEIVED row can't move a face.
                    if (isGroup && rangeMayAffectSeenBy(positionStart, itemCount)) bumpSeenByEpoch();
                }
                @Override public void onItemRangeChanged(int positionStart, int itemCount, @Nullable Object payload) {
                    // v1123: the int-flag payloads (status/reactions/poll/edited/text/media-ready), group-sender and search
                    // never touch readBy or the photo map → they keep every memoized strip. readBy changes bump in their own
                    // paths (applyRealtimeUpdate / notifyReadByChanged / onMemberPhotosChanged); the read_by payload and any
                    // unknown payload still bump here as a safety net.
                    if (isGroup && !(payload instanceof Integer) && !PAYLOAD_GROUP_SENDER.equals(payload)
                            && !PAYLOAD_GROUP_LABEL.equals(payload)
                            && !PAYLOAD_SEARCH.equals(payload)) bumpSeenByEpoch();
                }
                @Override public void onItemRangeInserted(int positionStart, int itemCount) {
                    if (isGroup && rangeMayAffectSeenBy(positionStart, itemCount)) bumpSeenByEpoch(); // v1123: received-only inserts keep the memos
                    refreshGroupSenderRow(positionStart - 1);
                    refreshGroupSenderRow(positionStart + itemCount); // avatar (tail) + name depend on the PREVIOUS row
                    // A new own row below changes which readers the own row above shows.
                    if (isGroup && rangeHasOwnRow(positionStart, itemCount)) refreshSeenByOwnRowAbove(positionStart - 1);
                }
                @Override public void onItemRangeRemoved(int positionStart, int itemCount) {
                    if (isGroup) bumpSeenByEpoch();
                    refreshGroupSenderRow(positionStart - 1);
                    refreshGroupSenderRow(positionStart);   // row after the removed one: its PREVIOUS row changed
                    if (isGroup) {
                        refreshSeenByOwnRowAbove(positionStart - 1); // removed row may have been the "next own row"
                    }
                }
                @Override public void onItemRangeMoved(int fromPosition, int toPosition, int itemCount) {
                    if (isGroup) bumpSeenByEpoch();
                    int lo = Math.min(fromPosition, toPosition) - 1;
                    int hi = Math.max(fromPosition, toPosition) + itemCount;
                    for (int p = Math.max(0, lo); p <= hi && p - lo < 30; p++) {
                        refreshGroupSenderRow(p);
                    }
                }
            });
        }
    }

    // PERF: one cached RequestManager for the RecyclerView's whole attached
    // lifetime instead of calling glide(ctx) on every single bind().
    // Glide.with() isn't free — it walks up to the right Activity/Fragment,
    // finds-or-creates a lifecycle-aware RequestManager, and registers a
    // support-fragment observer the first time. With ~24 call sites across
    // onBindViewHolder for a chat screen that rebinds constantly during
    // scroll, that lookup was repeating on every bind of every media bubble.
    // Grabbing it once here (same Activity context either way — the
    // RecyclerView and every itemView in it share the same Activity) and
    // reusing it is the standard Glide "attach a manager, don't re-fetch it"
    // pattern, and still fully respects Activity lifecycle (pause/resume/
    // clear on destroy) since it's the same underlying RequestManager Glide
    // would have handed back anyway.
    private com.bumptech.glide.RequestManager glideRequestManager;
    // PERF ADV: needed so enterMultiSelectMode()/exitMultiSelectMode() can
    // limit their notify to the actually-visible range instead of the whole
    // list — see attachedRecyclerView usage below.
    private RecyclerView attachedRecyclerView;

    // ── O(1) message-id lookup for live row updates ────────────────────────
    // Reaction/upload/local-media callbacks used to scan every item in the
    // Paging snapshot. That is especially expensive for long chats because
    // those callbacks can arrive repeatedly while a row is being recycled.
    // Positions are cached opportunistically as rows bind. Paging can shift
    // positions when a page is inserted, so every hit is validated against
    // the current item and the small map is cleared on a count change.
    private final java.util.HashMap<String, Integer> messagePositionIndex =
            new java.util.HashMap<>(128);
    private int messagePositionIndexItemCount = -1;

    private void ensureMessagePositionIndexGeneration() {
        int currentCount = getItemCount();
        if (currentCount != messagePositionIndexItemCount) {
            messagePositionIndex.clear();
            messagePositionIndexItemCount = currentCount;
        }
    }

    private static boolean messageHasId(@Nullable Message message, String id) {
        return message != null && id != null
                && (id.equals(message.messageId) || id.equals(message.id));
    }

    private void indexMessagePosition(int position, @Nullable Message message) {
        if (message == null || position < 0) return;
        ensureMessagePositionIndexGeneration();
        // v829: skip put() (Integer boxing + hash write) when the entry is already correct.
        final String mid = message.messageId;
        if (mid != null) {
            Integer cur = messagePositionIndex.get(mid);
            if (cur == null || cur != position) messagePositionIndex.put(mid, position);
        }
        final String id = message.id;
        if (id != null && !id.equals(mid)) {
            Integer cur = messagePositionIndex.get(id);
            if (cur == null || cur != position) messagePositionIndex.put(id, position);
        }
    }

    /**
     * Resolves a currently loaded message id without making normal live
     * updates walk the entire Paging snapshot. A stale position (possible
     * after a same-size refresh) is validated and falls back to one repair
     * scan; subsequent callbacks use the repaired entry.
     */
    /** Indexed id -> adapter position (O(1) when already indexed / bound). RecyclerView.NO_POSITION (-1) if unknown. */
    public int positionOfMessage(@Nullable String id) { return findMessagePositionById(id); }

    private int findMessagePositionById(String id) {
        if (id == null || id.isEmpty()) return RecyclerView.NO_POSITION;
        ensureMessagePositionIndexGeneration();

        Integer indexed = messagePositionIndex.get(id);
        if (indexed != null && indexed >= 0 && indexed < getItemCount()) {
            if (messageHasId(getItem(indexed), id)) return indexed;
            messagePositionIndex.remove(id);
        }

        // Reaction taps and upload ticks normally hit a bound holder. Check
        // that small attached set before the defensive snapshot fallback.
        if (attachedRecyclerView != null) {
            for (int childIndex = 0;
                    childIndex < attachedRecyclerView.getChildCount();
                    childIndex++) {
                View child = attachedRecyclerView.getChildAt(childIndex);
                RecyclerView.ViewHolder raw = attachedRecyclerView.getChildViewHolder(child);
                if (!(raw instanceof VH)) continue;
                VH holder = (VH) raw;
                if (!messageHasId(holder.boundMessage, id)) continue;
                int position = holder.getBindingAdapterPosition();
                if (position != RecyclerView.NO_POSITION) {
                    indexMessagePosition(position, holder.boundMessage);
                    return position;
                }
            }
        }

        // Defensive path for an id that has not been bound yet (for example,
        // an off-screen gallery reply target). This is now a rare miss rather
        // than the cost paid by every live callback.
        androidx.paging.ItemSnapshotList<Message> current = snapshot();
        for (int i = 0; i < current.size(); i++) {
            Message message = current.get(i);
            if (messageHasId(message, id)) {
                indexMessagePosition(i, message);
                return i;
            }
        }
        return RecyclerView.NO_POSITION;
    }

    /**
     * Live on-screen rect of a bubble's media slot (single bubble, or one cell
     * of a grouped message), for MediaViewerActivity's dock-back-on-close
     * animation. Null when that bubble is not currently on screen.
     */
    @Override
    @Nullable
    public android.graphics.Rect rectForMedia(@Nullable String messageId, int subIndex) {
        final RecyclerView rv = attachedRecyclerView;
        if (rv == null || messageId == null || messageId.isEmpty() || !rv.isAttachedToWindow()) return null;
        for (int i = 0; i < rv.getChildCount(); i++) {
            RecyclerView.ViewHolder raw = rv.getChildViewHolder(rv.getChildAt(i));
            if (!(raw instanceof VH)) continue;
            final VH h = (VH) raw;
            final Message m = h.boundMessage;
            if (m == null) continue;
            final String mid = (m.messageId != null && !m.messageId.isEmpty()) ? m.messageId : m.id;
            if (!messageId.equals(mid)) continue;

            android.graphics.Rect r = null;
            if (h.llMediaGroup != null && h.llMediaGroup.getVisibility() == View.VISIBLE) {
                View cell = MediaGroupLayoutHelper.findCell(h.llMediaGroup, Math.max(0, subIndex));
                if (cell != null && cell.isShown()) r = com.callx.app.utils.MediaViewerSourceRect.ofView(cell);
            }
            if (r == null && h.canvasView != null) r = h.canvasView.getMediaRectOnScreen();
            if (r == null && h.ivImage != null && h.ivImage.isShown()) {
                r = com.callx.app.utils.MediaViewerSourceRect.ofView(h.ivImage);
            }
            if (r == null && h.flVideo != null && h.flVideo.isShown()) {
                r = com.callx.app.utils.MediaViewerSourceRect.ofView(h.flVideo);
            }
            if (r == null) return null;

            // Bubble scrolled out of the list's visible area → nothing to dock into.
            int[] loc = new int[2];
            rv.getLocationOnScreen(loc);
            android.graphics.Rect listBounds =
                    new android.graphics.Rect(loc[0], loc[1], loc[0] + rv.getWidth(), loc[1] + rv.getHeight());
            // Mostly scrolled out (under 60% visible): docking into a sliver looks broken, so report "not
            // visible" and let the viewer scroll the chat to the bubble first (ensureMediaVisible) or fade.
            android.graphics.Rect vis = new android.graphics.Rect(r);
            if (!vis.intersect(listBounds)) return null;
            final long full = (long) r.width() * r.height();
            final long shown = (long) vis.width() * vis.height();
            return (full > 0 && shown * 10L >= full * 6L) ? r : null;
        }
        return null;
    }

    /**
     * True photo aspect (w/h) of the message's media — the bubble itself only shows a centre-crop of it.
     * Lets MediaViewerActivity lay out its frame-1 bubble bitmap with the real aspect. 0 = unknown.
     * Visible holders only (the viewer was opened from one), never triggers any load.
     */
    @Override
    public float aspectForMedia(@Nullable String messageId, int subIndex) {
        final RecyclerView rv = attachedRecyclerView;
        if (rv == null || messageId == null || messageId.isEmpty()) return 0f;
        for (int i = 0; i < rv.getChildCount(); i++) {
            RecyclerView.ViewHolder raw = rv.getChildViewHolder(rv.getChildAt(i));
            if (!(raw instanceof VH)) continue;
            final VH h = (VH) raw;
            final Message m = h.boundMessage;
            if (m == null) continue;
            final String mid = (m.messageId != null && !m.messageId.isEmpty()) ? m.messageId : m.id;
            if (!messageId.equals(mid)) continue;
            if (h.llMediaGroup != null && h.llMediaGroup.getVisibility() == View.VISIBLE) return 0f; // grid cells: per-cell size unknown
            if (h.canvasView != null) {
                float a = h.canvasView.getMediaAspectRatio();
                if (a > 0f) return a;
            }
            if (m.mediaAspectRatio != null && m.mediaAspectRatio > 0f) return m.mediaAspectRatio;
            if (m.mediaWidth != null && m.mediaHeight != null && m.mediaWidth > 0 && m.mediaHeight > 0) {
                return m.mediaWidth / (float) m.mediaHeight;
            }
            return 0f;
        }
        return 0f;
    }

    /**
     * Viewer swiped to a photo whose bubble is off-screen: scroll the chat to it (Telegram-style) so the
     * close animation can dock into the real bubble. Only already-loaded Paging items are searched
     * (peek() never triggers a page load); returns false when the message is not in memory.
     */
    @Override
    public boolean ensureMediaVisible(@Nullable String messageId) {
        final RecyclerView rv = attachedRecyclerView;
        if (rv == null || messageId == null || messageId.isEmpty() || !rv.isAttachedToWindow()) return false;
        if (rectForMedia(messageId, 0) != null) return true;
        final int n = getItemCount();
        for (int i = 0; i < n; i++) {
            final Message m = peek(i);
            if (m == null) continue;
            final String mid = (m.messageId != null && !m.messageId.isEmpty()) ? m.messageId : m.id;
            if (messageId.equals(mid)) {
                rv.scrollToPosition(i);
                return true;
            }
        }
        return false;
    }

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onAttachedToRecyclerView(recyclerView);
        com.callx.app.conversation.canvas.MessageBubbleCanvasView.armChatOpenPreRecord(); // v885: chat open -> faster record-ahead drain
        ChatAvatarPrefs.ensureLoaded(recyclerView.getContext()); // v810: before the first bind
        glideRequestManager = com.bumptech.glide.Glide.with(recyclerView.getContext());
        attachedRecyclerView = recyclerView;
        if (isGroup && pagesWarmListener == null) {
            pagesWarmListener = this::warmSenderNamesFromPages;
            addOnPagesUpdatedListener(pagesWarmListener);   // v1335
        }
        // v1271 PERF: spare MediaPlayer is no longer built on every chat open - only once an audio bubble actually binds (lazy).
        sActiveAdapter = new java.lang.ref.WeakReference<>(this);   // v1270
        GlobalVoicePlaybackManager.getInstance().attachContext(recyclerView.getContext());   // v1270: audio focus
        // Media viewer asks this adapter, at CLOSE time, where the media it is showing sits now.
        com.callx.app.utils.MediaViewerRectProvider.register(this);
        sWarmAppContext = recyclerView.getContext().getApplicationContext();
        registerGridTrim(sWarmAppContext); // v1059
        sWarmUid = currentUid;
        sWarmDecodeBudget.set(com.callx.app.utils.DeviceTier.isLowRamDevice(recyclerView.getContext()) ? 4 : 8);
        keptTtlMs = com.callx.app.utils.DeviceTier.isLowRamDevice(recyclerView.getContext()) ? 30_000L : 120_000L;   // v1277 (#6)
        sWarmGridBudget.set(com.callx.app.utils.DeviceTier.isLowRamDevice(recyclerView.getContext()) ? 6 : 12); // v1058
        sWarmVideoBudget.set(com.callx.app.utils.DeviceTier.isLowRamDevice(recyclerView.getContext()) ? 3 : 6); // v878/v880
        attachMediaPreloader(recyclerView);
        GlobalVoicePlaybackManager.getInstance().addListener(globalPlaybackListener);
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onDetachedFromRecyclerView(recyclerView);
        if (pagesWarmListener != null) { removeOnPagesUpdatedListener(pagesWarmListener); pagesWarmListener = null; }
        com.callx.app.utils.MediaViewerRectProvider.unregister(this);
        com.callx.app.utils.ChatMediaGalleryWarmer.stop();
        glideRequestManager = null;
        detachMediaPreloader(recyclerView);
        recyclerView.removeCallbacks(senderAvatarPrefetchRunnable);
        senderAvatarPrefetchQueued = false;
        recyclerView.removeCallbacks(memberPhotoFlushRunnable); // v1123
        photoFlushQueued = false;
        pendingPhotoUids.clear();
        recyclerView.removeCallbacks(deferredTailRunnable);
        deferredTailPosted = false;
        deferredTailCount = 0;
        attachedRecyclerView = null;
        GlobalVoicePlaybackManager.getInstance().removeListener(globalPlaybackListener);
        cancelTouchPrepare();   // v1277

        // v1347: live / paused clip -> app-wide player (shared with onChatScreenDestroyed)
        handOffPlayback();
        player = null;
        if (sparePlayer != null) { releasePlayerAsync(sparePlayer); sparePlayer = null; }   // v1255
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(spareLazyRunnable); spareLazyPosted = false;   // v1271
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextPrepRunnable);   // v1270
        dropNextClip();
        dropKeptPlayer();   // v1275
        nextCandPath = null; nextCandTs = -1L; nextCandMusic = false;
        if (sActiveAdapter != null && sActiveAdapter.get() == this) sActiveAdapter = null;
        playingVH = null;
        playingPos = -1;
        seekHandler.removeCallbacks(seekUpdater); cancelSeekTick();
    }

    /**
     * Renders a resolved link-preview Result onto the Canvas bubble —
     * title/domain card plus thumbnail (cache-hit-synchronous or
     * Glide-async as needed). Shared by both the synchronous cache-peek
     * path and the async fetch() callback in bindText() above, so a
     * cached preview and a freshly-fetched one render identically.
     */
    // ── PERF ADV #3: disk-backed link-preview thumbnail cache ──────────────
    // LinkPreviewCacheEntity (Room) only ever stored URL/title/domain/
    // imageUrl metadata — the actual decoded thumbnail bitmap was never
    // persisted at the app level, only opportunistically by Glide's own
    // disk cache (a cache Glide is free to evict independently, with no
    // guarantee tied to what this app actually wants kept warm). Reuses
    // the same generic AvatarL3DiskCache (core module) every avatar
    // pipeline already relies on for its own cold-start disk tier — own
    // subdir/budget, independent of every *AvatarL2Cache's L3 instance.
    private static final long LINK_PREVIEW_L3_MAX_BYTES = 3L * 1024 * 1024; // 3 MB
    private static volatile com.callx.app.cache.AvatarL3DiskCache sLinkPreviewL3;

    private static com.callx.app.cache.AvatarL3DiskCache linkPreviewL3(Context ctx) {
        com.callx.app.cache.AvatarL3DiskCache instance = sLinkPreviewL3;
        if (instance == null) {
            synchronized (MessagePagingAdapter.class) {
                instance = sLinkPreviewL3;
                if (instance == null) {
                    instance = new com.callx.app.cache.AvatarL3DiskCache(ctx, "link_preview", LINK_PREVIEW_L3_MAX_BYTES);
                    sLinkPreviewL3 = instance;
                }
            }
        }
        return instance;
    }

    private void bindLinkPreviewResult(
            @NonNull VH h,
            com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
            android.content.Context ctx,
            String previewUrl,
            com.callx.app.utils.LinkPreviewFetcher.Result r) {
        boolean hasThumb = r.imageUrl != null && !r.imageUrl.isEmpty();
        cv.setLinkPreview(r.url, r.title, r.domain, hasThumb);
        if (!hasThumb) return;
        // PERF #4: density-aware width; keep 2:1 aspect for link-preview card.
        // Check the dedicated link-preview pool synchronously first — a hit
        // renders the thumb in the very same frame as the title/domain text,
        // zero flash. Only a genuine miss falls back to async Glide.
        final int lpW = thumbPx(ctx), lpH = thumbPx(ctx) / 2;
        final String poolKey = poolKey(r.imageUrl, lpW, lpH);
        android.graphics.Bitmap lpHit = LINK_PREVIEW_BITMAP_CACHE.get(poolKey);
        if (lpHit != null && !lpHit.isRecycled()) {
            cv.setLinkPreviewThumbBitmap(lpHit);
            return;
        }
        h.linkPreviewFireToken = h.canvasBindToken;
        h.linkPreviewPoolKey = poolKey;
        h.linkPreviewTagAtFire = previewUrl;
        // L3 disk check BEFORE the network round-trip: process-death/cold-
        // start case (memory pool empty, but this thumbnail was decoded and
        // persisted on a previous app run) paints from disk with no network
        // hit at all. Genuine miss (or a token/tag change while the disk
        // read was in flight) falls through to the same reusable Glide
        // target the network path always used.
        final int fireToken = h.linkPreviewFireToken;
        linkPreviewL3(ctx).getAsync(poolKey, bitmap -> {
            if (h.canvasBindToken != fireToken) return; // recycled/rebound while disk read was in flight
            if (bitmap != null && !bitmap.isRecycled()) {
                putBitmapSafely(LINK_PREVIEW_BITMAP_CACHE, poolKey, bitmap);
                if (previewUrl.equals(cv.getTag())) cv.setLinkPreviewThumbBitmap(bitmap);
                return;
            }
            // PERF ADV: reusable per-holder target (same pattern as
            // getOrCreateImageBindTarget()) instead of a fresh anonymous
            // CustomTarget on every bind, PLUS the canvasBindToken staleness
            // guard already used elsewhere in this file. Explicitly cleared
            // in onViewRecycled() below so a recycled/off-screen row's
            // in-flight network+decode is actually cancelled — not just
            // ignored on arrival like the old per-call CustomTarget was.
            glide(ctx).asBitmap().load(r.imageUrl).apply(THUMB_RGB565)
                    .override(lpW, lpH).centerCrop()
                    .into(h.getOrCreateLinkPreviewTarget());
        });
    }

    // ── PERF ADV #4: velocity-based link-preview prefetch ──────────────────
    // Mirrors CallAvatarBinder.prefetch() / every other *AvatarBinder.prefetch()
    // in the app: fast fling → skip entirely (wasted work, user blows past
    // the row before a decode would even finish); slow/deliberate scroll →
    // warm a few rows ahead. Bytes-only (DiskCacheStrategy.DATA) + Priority.LOW
    // preload of the thumbnail — no speculative CPU decode, and never
    // competes with whatever row is actually visible right now. Only fires
    // for messages whose link metadata is ALREADY known (LinkPreviewFetcher
    // cache hit) — deliberately does NOT speculatively trigger a fresh
    // metadata fetch (title/domain/OG-scrape) for a row the user may never
    // actually reach; that stays a real-bind-time-only cost, same as before.
    private static final float LINK_PREVIEW_FAST_FLING_THRESHOLD = 3.5f;  // px/ms
    private static final float LINK_PREVIEW_SLOW_SCROLL_THRESHOLD = 1.0f; // px/ms
    private static final int LINK_PREVIEW_PREFETCH_DEPTH_DEFAULT = 1;
    private static final int LINK_PREVIEW_PREFETCH_DEPTH_SLOW    = 4;
    private static final int LINK_PREVIEW_PREFETCH_DEPTH_FAST    = 0;

    public void prefetchLinkPreviews(@NonNull android.content.Context ctx, int fromIndex, float velocityPxPerMs) {
        int depth;
        if (velocityPxPerMs >= LINK_PREVIEW_FAST_FLING_THRESHOLD) depth = LINK_PREVIEW_PREFETCH_DEPTH_FAST;
        else if (velocityPxPerMs <= LINK_PREVIEW_SLOW_SCROLL_THRESHOLD) depth = LINK_PREVIEW_PREFETCH_DEPTH_SLOW;
        else depth = LINK_PREVIEW_PREFETCH_DEPTH_DEFAULT;
        if (depth == 0) return;
        android.content.Context appCtx = ctx.getApplicationContext();
        int count = getItemCount();
        int lpW = thumbPx(appCtx), lpH = lpW / 2;
        for (int i = Math.max(0, fromIndex); i < fromIndex + depth && i < count; i++) {
            Message m = peek(i);
            if (m == null || m.text == null) continue;
            String url = com.callx.app.utils.LinkPreviewFetcher.extractFirstUrl(m.text);
            if (url == null) continue;
            com.callx.app.utils.LinkPreviewFetcher.Result cached = com.callx.app.utils.LinkPreviewFetcher.peek(url);
            if (cached == null || cached.imageUrl == null || cached.imageUrl.isEmpty()) continue; // metadata not resolved yet — real bind will fetch it
            String poolKey = poolKey(cached.imageUrl, lpW, lpH);
            if (LINK_PREVIEW_BITMAP_CACHE.get(poolKey) != null) continue; // already warm in memory
            glide(appCtx).load(cached.imageUrl)
                    .diskCacheStrategy(DiskCacheStrategy.DATA) // bytes only — decode deferred to a real bind
                    .priority(Priority.LOW)                     // never competes with a visible row's own request
                    .preload(lpW, lpH);
        }
    }

    /** Cached RequestManager if attached; falls back to glide(ctx) so callers never null-check. */
    private com.bumptech.glide.RequestManager glide(Context ctx) {
        return glideRequestManager != null ? glideRequestManager : com.bumptech.glide.Glide.with(ctx);
    }

    // ═════════════════════════════════════════════════════════════════════
    // PERF (v611): owned bitmap pipeline + bind-time work off the main thread
    // ═════════════════════════════════════════════════════════════════════

    /**
     * Owned-decode replacement for
     * {@code glide(ctx).asBitmap().load(file).apply(THUMB_RGB565).override(w,h).into(slotTarget)}.
     * The decode runs on BubbleBitmapPipeline's executor and delivers a bitmap that is
     * cached WITHOUT a copy (see putBitmapSafely). A recycled/rebound holder
     * (token mismatch) skips the decode entirely. If the decode fails, the legacy Glide
     * path runs as a fallback so no image regresses.
     */
    private void loadFileBitmap(final Context ctx, final VH h, final int slot,
                                final java.io.File file, final int tw, final int th,
                                final int token, final BitmapReadyCallback ready,
                                @Nullable final BitmapClearedCallback cleared) {
        loadFileBitmap(ctx, h, slot, file, tw, th, false, token, ready, cleared);
    }

    /** v1321: {@code cover=true} -> center-cropped to exactly tw x th (album cells); false = classic CENTER_OUTSIDE. */
    private void loadFileBitmap(final Context ctx, final VH h, final int slot,
                                final java.io.File file, final int tw, final int th, final boolean cover,
                                final int token, final BitmapReadyCallback ready,
                                @Nullable final BitmapClearedCallback cleared) {
        h.cancelBitmapSlot(glide(ctx), slot); // drop any Glide load still bound to this slot
        final BubbleBitmapPipeline.Callback cb = new BubbleBitmapPipeline.Callback() {
            @Override public void onDecoded(@NonNull Bitmap owned) {
                ready.onReady(owned);
            }
            @Override public void onFailed() {
                if (h.canvasBindToken != token) return;
                com.bumptech.glide.RequestBuilder<Bitmap> rb =
                        glide(ctx).asBitmap().load(file).apply(THUMB_RGB565).override(tw, th);
                if (cover) rb = rb.centerCrop();
                rb.into(h.prepareBitmapTarget(glide(ctx), slot, ready, cleared));
            }
        };
        if (cover) BubbleBitmapPipeline.decodeFileCover(file, tw, th, () -> h.canvasBindToken == token, cb);
        else BubbleBitmapPipeline.decodeFile(file, tw, th, () -> h.canvasBindToken == token, cb);
    }

    /**
     * Owned-decode version of the single-image bind (the shared imageBindTarget path).
     * Same observable behaviour as imageBindTarget.onResourceReady(): aspect ratio is
     * recorded and the pool filled regardless of whether the holder still shows this
     * image; only the final setMediaBitmap() is token-guarded.
     */
    private void loadMainImageOwned(final Context ctx, final VH h, final java.io.File file,
                                    final int token, @Nullable final String aspectKey,
                                    @Nullable final String poolKey) {
        h.releaseImageBindGlideTarget(glide(ctx));
        final int tw = thumbPx(ctx);
        BubbleBitmapPipeline.decodeFile(file, tw, tw, () -> h.canvasBindToken == token,
                new BubbleBitmapPipeline.Callback() {
                    @Override public void onDecoded(@NonNull Bitmap owned) {
                        if (owned.getHeight() > 0 && aspectKey != null) {
                            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                    .cacheAspectRatio(aspectKey, (float) owned.getWidth() / owned.getHeight());
                        }
                        if (poolKey != null && !poolKey.isEmpty()) {
                            putBitmapSafely(MEDIA_BITMAP_CACHE, poolKey, owned);
                            dashboardRecordDecoded(ctx, poolKey, owned);
                        }
                        if (h.canvasBindToken != token) return;
                        if (h.canvasView != null) h.canvasView.setMediaBitmap(owned);
                    }
                    @Override public void onFailed() {
                        if (h.canvasBindToken != token) return;
                        h.imageBindFireToken = token;
                        h.imageBindAspectCacheKey = aspectKey;
                        h.imageBindPoolKey = poolKey;
                        glide(ctx).asBitmap().load(file).apply(THUMB_RGB565)
                                .override(tw, tw).into(h.getOrCreateImageBindTarget());
                    }
                });
    }

    // ── Bind precompute (runs on the Paging load thread, never on main) ──
    private static volatile Context sWarmAppContext;

    /**
     * Called from ChatActivity/GroupChatActivity.buildModelUncached() — already on ioExecutor,
     * before the Message reaches the adapter — alongside the existing StaticLayout / aspect-ratio
     * precompute. It front-loads the two pieces of media bind work that used to run on the main
     * thread on the first bind of each row:
     *   1. the "is this received image already on disk" File.exists()+length() stat
     *      (getCachedFileFast memo, positive hits only — same memo the bind path reads), and
     *   2. the ThumbHash placeholder decode into ThumbHashPlaceholder's L1 cache, so bind-time
     *      getAsync() resolves inline instead of hopping to a decode thread.
     * Safe no-op until the adapter has been attached once (needs an application Context).
     */
    // v829: chat-open decode budget (reset on attach). Warm-decodes the first few already-downloaded
    // received images from buildModelUncached() (IO thread) so the first on-screen bind is a pool hit.
    private static final java.util.concurrent.atomic.AtomicInteger sWarmDecodeBudget =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile String sWarmUid;
    // v1058: separate per-chat-open budget for album cell pre-decodes (reset on attach).
    private static final java.util.concurrent.atomic.AtomicInteger sWarmGridBudget =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * v1059: ONE pre-decode path for album cells (warm on IO thread + look-ahead). Decodes at the exact px/key
     * bind() reads, on the low-priority preload thread, and publishes on main (dedupes against a bind-time decode
     * that won the race and returns the loser to the inBitmap pool).
     */
    private static void preDecodeGridCell(@NonNull final String key, @NonNull final java.io.File f,
                                          final int tw, final int th) {
        BubbleBitmapPipeline.runPreload(key, () -> {
            if (MEDIA_GRID_BITMAP_CACHE.get(key) != null) return;
            final Bitmap b = BubbleBitmapPipeline.decodeCoverBlocking(f, tw, th);   // v1321: same crop as bind()
            if (b == null) return;
            BubbleBitmapPipeline.postMain(() -> {
                final Bitmap existing = MEDIA_GRID_BITMAP_CACHE.get(key);
                if (existing != null && !existing.isRecycled()) {
                    BubbleBitmapPipeline.recycleUnused(b);
                    return;
                }
                putBitmapSafely(MEDIA_GRID_BITMAP_CACHE, key, b);
            });
        });
    }

    /** v1058/v1059: IO-thread prep for a multi_media row (received-downloaded AND sent-local cells). Best-effort. */
    private static void warmAlbumBind(final Context ctx, @NonNull final Message m) {
        final java.util.List<java.util.Map<String, Object>> items = m.mediaItems;
        if (items == null || items.isEmpty() || Boolean.TRUE.equals(m.deleted)) return;
        final GroupBindCache gbc = groupBindCache(ctx, m, items);
        final String uid = sWarmUid;
        final boolean sentAlbum = uid != null && uid.equals(m.senderId);
        final int visible = Math.min(items.size(), gbc.px.length);
        for (int i = 0; i < visible; i++) {
            final java.util.Map<String, Object> item = items.get(i);
            final Object mt = item.get("mediaType");
            if (mt != null && !"image".equals(mt)) continue; // video/audio/file cells: no local decode in the bind path
            final java.io.File f;
            if (sentAlbum) {
                final Object su = item.get("url");
                f = sentCellFile(ctx, item, su instanceof String ? (String) su : null);
            } else {
                final Object u = item.get("url");
                if (!(u instanceof String) || ((String) u).isEmpty()) continue;
                f = getCachedFileFast(ctx, (String) u);   // stat here, memo hit at bind
            }
            if (f == null) continue;
            final String key = f.getAbsolutePath() + gbc.sfx[i];
            if (MEDIA_GRID_BITMAP_CACHE.get(key) != null) continue;
            if (sWarmGridBudget.getAndDecrement() <= 0) return;
            preDecodeGridCell(key, f, gbc.px[i][0], gbc.px[i][1]);
        }
    }

    // v1059: the grid pool is now heap/20 — give memory back under pressure instead of waiting for an OOM.
    private static volatile boolean sTrimRegistered;
    private static void registerGridTrim(@NonNull final Context appCtx) {
        if (sTrimRegistered) return;
        sTrimRegistered = true;
        appCtx.registerComponentCallbacks(new android.content.ComponentCallbacks2() {
            @Override public void onTrimMemory(int level) {
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                    MEDIA_GRID_BITMAP_CACHE.evictAll();
                } else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                    MEDIA_GRID_BITMAP_CACHE.trimToSize(Math.max(1, MEDIA_GRID_BITMAP_CACHE.size() / 2));
                }
            }
            @Override public void onConfigurationChanged(@NonNull android.content.res.Configuration c) { }
            @Override public void onLowMemory() { MEDIA_GRID_BITMAP_CACHE.evictAll(); }
        });
    }

    public static void warmMediaBindCaches(@Nullable Message m) {
        final Context ctx = sWarmAppContext;
        if (m == null || ctx == null || m.type == null) return;
        try {
            final boolean image = "image".equals(m.type);
            final boolean video = "video".equals(m.type);
            // v1287: documents — fill the positive memo before bind, so a downloaded file records once with "Open"
            // (no bg check -> setFileCached -> second record / icon flip on a fresh app start).
            if ("file".equals(m.type)) {
                final String fu = m.mediaUrl;
                if (Boolean.TRUE.equals(m.deleted)) return;
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.precomputeFileName(m.fileName, ctx);
                // v1289: own document - probe the local original here (IO thread) so bind shows "Open" on the first record.
                final String lp = m.mediaLocalPath;
                if (lp != null && !lp.isEmpty() && LOCAL_AVAIL_CACHE.get(lp) == null) {
                    LOCAL_AVAIL_CACHE.put(lp, com.callx.app.utils.LocalMediaAvailability.isAvailable(ctx, lp));
                }
                if (lp != null && !lp.isEmpty() && Boolean.TRUE.equals(LOCAL_AVAIL_CACHE.get(lp))) return;   // v1290
                // v1288: remember a miss too, so bind does not queue a second disk check for the same url.
                if (fu != null && !fu.isEmpty() && getCachedFileFast(ctx, fu) == null
                        && CACHED_FILE_CHECK.get(fu) == null) {
                    FILE_MISS.put(fu, android.os.SystemClock.uptimeMillis());   // LruCache is thread-safe
                }
                return;
            }
            // v982: voice notes — do the disk stat HERE (IO thread) so bindAudio's getCachedFileFast is a memo hit
            // and an already-downloaded voice note never needs the main-thread stat / warm path at all.
            if ("audio".equals(m.type)) {
                // v1268 PERF: waveform-mask bake lives HERE now (IO thread) so EVERY path that warms a message - initial list,
                // paging refresh AND a live incoming voice note - gets its ALPHA_8 mask built off-main. Before, the live-incoming
                // path missed it and the first draw built the mask (~35 KB bitmap + 28 bars) on the UI thread. Idempotent: a hit is
                // one cache lookup. Same seed the adapter binds with (voiceSeedFor), otherwise the baked mask would never be hit.
                if (!isMusicMsg(m)) {
                    com.callx.app.conversation.canvas.MessageBubbleCanvasView.precomputeAudioWaveformBitmapsIfPossible(
                            com.callx.app.conversation.canvas.MessageBubbleCanvasView.voiceSeedFor(
                                    m.wave, m.mediaUrl != null ? m.mediaUrl : m.text, m.messageId, m.id));
                }
                final String au = m.mediaUrl != null ? m.mediaUrl : m.text;
                if (au != null && !au.isEmpty() && !audioWarmDone(au)) {
                    if (getCachedFileFast(ctx, au) != null) markAudioWarm(au);
                    else prefetchFreshVoiceNote(ctx, m, au);   // v1247
                }
                warmAudioKey(ctx, m);   // v1257
                return;
            }
            // v983: GIF / sticker — stat + first-frame decode off the main thread, so bind finds the pool warm and the
            // aspect ratio cached (no placeholder -> real-bitmap relayout + 2nd record on chat open).
            if ("gif".equals(m.type) || "sticker".equals(m.type)) {
                final String gu = m.mediaUrl != null ? m.mediaUrl : "";
                if (!gu.isEmpty() && !Boolean.TRUE.equals(m.deleted)) {
                    final java.io.File gf = getCachedFileFast(ctx, gu);
                    if (gf != null) warmDecodeGifSticker(ctx, gu, gf, "gif".equals(m.type));
                    else if ("sticker".equals(m.type)) {
                        // KB-sized: fetch + decode ahead of bind so the first on-screen bind is a pool hit.
                        com.callx.app.utils.MediaCache.getWithProgress(ctx, gu,
                                new com.callx.app.utils.MediaCache.ProgressCallback() {
                            @Override public void onProgress(int percent) { }
                            @Override public void onReady(java.io.File file) {
                                CACHED_FILE_CHECK.put(gu, file);
                                warmDecodeGifSticker(ctx, gu, file, false);
                            }
                            @Override public void onError(String reason) { }
                        });
                    }
                }
                return;
            }
            // v1058: albums — stat every cell, build the GridItem/px memo and pre-decode the first received cells
            // into MEDIA_GRID_BITMAP_CACHE here (IO thread), so the first on-screen bind is a pool hit.
            if ("multi_media".equals(m.type)) {
                warmAlbumBind(ctx, m);
                return;
            }
            if (!image && !video) return;
            if (image) {
                String url = m.mediaUrl != null ? m.mediaUrl : m.text;
                if (url != null && !url.isEmpty()) {
                    final java.io.File f = getCachedFileFast(ctx, url);
                    final String uid = sWarmUid;
                    if (f != null && !Boolean.TRUE.equals(m.deleted)
                            && (uid == null || !uid.equals(m.senderId))
                            && MEDIA_BITMAP_CACHE.get(url) == null
                            && sWarmDecodeBudget.getAndDecrement() > 0) {
                        warmDecodeReceivedImage(ctx, url, f);
                    }
                }
            }
            // v878: video rows also warm their poster / E2E envelope / real frame here (IO thread), so the
            // first bind is sync and single-record. Safe no-op for anything already warm.
            if (video && !Boolean.TRUE.equals(m.deleted)) {
                warmVideoBind(ctx, m, true, true);
            }
            // E2E rows keep their placeholder inside the encrypted envelope — warmVideoBind() above
            // decrypts it off-main for videos; here only plain hashes can be warmed.
            if (m.mediaKeyEnc == null && m.blurHash != null && !m.blurHash.isEmpty()) {
                final Bitmap th = ThumbHashPlaceholder.get(m.blurHash, 32, 32);
                // v878: a ThumbHash that will actually be shown (no poster) -> pre-blur it for the slot size
                // so the first draw is not followed by a 2nd record when the blur lands.
                if (image || m.inlineThumbB64 == null || m.inlineThumbB64.isEmpty()) prewarmThumbBlur(ctx, m, th);
            }
        } catch (Throwable ignored) {
            // precompute must never affect the message list
        }
    }

    // v878: per-chat-open budget for warming videos' real (https) frames. Posters/envelopes are tiny and
    // unbudgeted; only the real-frame fetch for poster-less legacy rows is capped.
    private static final java.util.concurrent.atomic.AtomicInteger sWarmVideoBudget =
            new java.util.concurrent.atomic.AtomicInteger(6);
    // v880: one low-priority thread for poster-less video frames: Glide disk-cache file -> owned decode -> pool.
    private static final java.util.concurrent.ExecutorService VIDEO_FRAME_WARM_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "VideoFrameWarm");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                t.setDaemon(true);
                return t;
            });

    /**
     * v878 — single-record video bind prep. Runs OFF the main thread (Paging load thread via
     * warmMediaBindCaches, or look-ahead). Idempotent and best-effort:
     *   1. poster in the row (plaintext / sender local mirror)  -> decode into VideoPosterPrewarm L1
     *   2. E2E receiver (poster is inside the envelope)         -> ratchet-decrypt envelope now, cache it by
     *      messageId, decode its poster + ThumbHash, so bind reads everything synchronously
     *   3. poster-less plaintext row with a thumbnailUrl        -> warm the real frame (file:// decoded into
     *      the pool; https preloaded into Glide's memory/disk cache), capped by sWarmVideoBudget
     */
    private static void warmVideoBind(final Context ctx, final Message m, final boolean useBudget,
                                      final boolean allowFrame) {
        try {
            final String uid = sWarmUid;
            final boolean own = uid != null && uid.equals(m.senderId);
            final String msgId = m.messageId != null ? m.messageId : m.id;

            // v878: gate state resolved BEFORE bind: local-file availability (so the first bind knows the
            // answer instead of showing a gate and then doing a full rebind) + the positive cached-file memo.
            if (!own) warmVideoGateState(ctx, m);

            if (m.inlineThumbB64 != null && !m.inlineThumbB64.isEmpty()) {
                com.callx.app.utils.VideoPosterPrewarm.warm(m.inlineThumbB64, m.blurHash);
                return;
            }
            if (!own && m.mediaKeyEnc != null && msgId != null) {
                if (com.callx.app.utils.VideoEnvelopeCache.peek(msgId) == null) {
                    final String enc = m.mediaKeyEnc;
                    final String sid = m.senderId;
                    com.callx.app.utils.E2eeDecryptExecutor.execute(sid, () -> {
                        try {
                            if (com.callx.app.utils.VideoEnvelopeCache.peek(msgId) != null) return;
                            com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env =
                                    com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(ctx, enc, sid, msgId);
                            if (env == null) return;
                            com.callx.app.utils.VideoEnvelopeCache.put(msgId, env);
                            com.callx.app.utils.VideoPosterPrewarm.warm(env.inlineJpegB64, env.blurHash);
                            if ((env.inlineJpegB64 == null || env.inlineJpegB64.isEmpty())
                                    && env.blurHash != null && !env.blurHash.isEmpty()) {
                                prewarmThumbBlur(ctx, m,
                                        ThumbHashPlaceholder.get(env.blurHash, 32, 32));
                            }
                        } catch (Throwable ignored) { /* bind falls back to its own async resolve */ }
                    });
                }
                return;
            }
            final String turl = m.thumbnailUrl;
            if (!allowFrame || own || turl == null || turl.isEmpty() || m.mediaKeyEnc != null) return;
            if (MEDIA_BITMAP_CACHE.get(turl) != null) return;
            if (useBudget && sWarmVideoBudget.getAndDecrement() <= 0) return;
            final int tw = thumbPx(ctx);
            BubbleBitmapPipeline.runPreload(turl, () -> {
                if (MEDIA_BITMAP_CACHE.get(turl) != null) return;
                if (turl.startsWith("file://")) {
                    final android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                    o.inPreferredConfig = android.graphics.Bitmap.Config.RGB_565;
                    final Bitmap b = android.graphics.BitmapFactory.decodeFile(turl.substring(7), o);
                    if (b == null) return;
                    try { b.prepareToDraw(); } catch (Throwable ignored) { } // v878: GPU upload off the draw path
                    BubbleBitmapPipeline.postMain(() -> {
                        final Bitmap existing = MEDIA_BITMAP_CACHE.get(turl);
                        if (existing != null && !existing.isRecycled()) return;
                        MEDIA_BITMAP_CACHE.put(turl, b);
                    });
                } else {
                    // v880: https frame of a poster-less (legacy) row: fetch the file through Glide's disk cache,
                    // decode it into an OWNED bitmap and park it in the media pool -> the bind is a SYNC pool hit
                    // (real frame in the first pass) instead of ThumbHash first + async swap (2nd/3rd record).
                    VIDEO_FRAME_WARM_EXEC.execute(() -> {
                        try {
                            if (MEDIA_BITMAP_CACHE.get(turl) != null) return;
                            java.io.File f = com.bumptech.glide.Glide.with(ctx).asFile().load(turl)
                                    .submit().get(8, java.util.concurrent.TimeUnit.SECONDS);
                            if (f == null || !f.exists()) return;
                            final Bitmap b = BubbleBitmapPipeline.decodeBlocking(f, tw, tw);
                            if (b == null) return;
                            try { b.prepareToDraw(); } catch (Throwable ignored) { }
                            BubbleBitmapPipeline.postMain(() -> {
                                final Bitmap existing = MEDIA_BITMAP_CACHE.get(turl);
                                if (existing != null && !existing.isRecycled()) {
                                    BubbleBitmapPipeline.recycleUnused(b);
                                    return;
                                }
                                MEDIA_BITMAP_CACHE.put(turl, b);
                                if (b.getHeight() > 0) {
                                    com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                            .cacheAspectRatio(turl, (float) b.getWidth() / b.getHeight());
                                }
                            });
                        } catch (Throwable ignored) { /* bind falls back to its own Glide load */ }
                    });
                }
            });
        } catch (Throwable ignored) {
            // warm-up must never affect the message list
        }
    }

    /** v878: resolve local-file availability + cached-file memo off the main thread (never blocks a bind). */
    private static void warmVideoGateState(final Context ctx, final Message m) {
        final Runnable r = () -> {
            try {
                final String lp = m.mediaLocalPath;
                if (lp != null && !lp.isEmpty() && LOCAL_AVAIL_CACHE.get(lp) == null) {
                    LOCAL_AVAIL_CACHE.put(lp, com.callx.app.utils.LocalMediaAvailability.isAvailable(ctx, lp));
                }
                final String vu = m.mediaUrl != null ? m.mediaUrl : m.text;
                if (vu != null && !vu.isEmpty()) getCachedFileFast(ctx, vu); // fills the positive memo
            } catch (Throwable ignored) { }
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) LOCAL_AVAIL_EXECUTOR.execute(r);
        else r.run();
    }

    /** v878: pre-compute the adaptive blur of a ThumbHash placeholder for this message's slot (off-main). */
    private static void prewarmThumbBlur(final Context ctx, final Message m, @Nullable final Bitmap th) {
        try {
            if (th == null || th.isRecycled()) return;
            final float ratio = (m.mediaAspectRatio != null && m.mediaAspectRatio > 0f)
                    ? m.mediaAspectRatio
                    : (m.mediaWidth != null && m.mediaHeight != null && m.mediaWidth > 0 && m.mediaHeight > 0)
                    ? (float) m.mediaWidth / m.mediaHeight : 0f;
            final android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .prewarmPlaceholderBlur(th, ratio, Math.round(dm.widthPixels * 0.75f), dm.density);
        } catch (Throwable ignored) { }
    }

    // ── Look-ahead decode: warm MEDIA_BITMAP_CACHE for the next few images ──
    private static final int MEDIA_PRELOAD_AHEAD = 6;
    // v878: videos get a smaller, cheaper look-ahead of their own (poster / envelope decode is tiny, the real
    // frame is the expensive part and is skipped entirely while a fling is settling).
    private static final int VIDEO_PRELOAD_AHEAD = 3;
    private static final int VIDEO_PRELOAD_AHEAD_LOW_RAM = 1;
    private static final int MEDIA_PRELOAD_AHEAD_LOW_RAM = 3;
    private static final long MEDIA_PRELOAD_MIN_INTERVAL_MS = 80L;
    private RecyclerView.OnScrollListener mediaPreloadListener;
    private long lastMediaPreloadUptime;

    private void attachMediaPreloader(@NonNull RecyclerView rv) {
        if (mediaPreloadListener != null) rv.removeOnScrollListener(mediaPreloadListener);
        mediaPreloadListener = new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (dy == 0) return;
                final long now = android.os.SystemClock.uptimeMillis();
                if (now - lastMediaPreloadUptime < MEDIA_PRELOAD_MIN_INTERVAL_MS) return;
                lastMediaPreloadUptime = now;
                preloadMediaAhead(recyclerView, dy);
            }
        };
        rv.addOnScrollListener(mediaPreloadListener);
        // v829: no scroll happens on chat open, so kick the look-ahead once after first layout
        // (both directions; out-of-range positions are skipped). Retries a few frames if not laid out yet.
        final Runnable initialPreload = new Runnable() {
            int tries = 0;
            @Override public void run() {
                if (attachedRecyclerView != rv) return;
                final RecyclerView.LayoutManager lm = rv.getLayoutManager();
                if (getItemCount() == 0 || !(lm instanceof androidx.recyclerview.widget.LinearLayoutManager)
                        || ((androidx.recyclerview.widget.LinearLayoutManager) lm).findFirstVisibleItemPosition()
                                == RecyclerView.NO_POSITION) {
                    if (++tries <= 6) rv.postDelayed(this, 50);
                    return;
                }
                preloadMediaAhead(rv, 1);
                preloadMediaAhead(rv, -1);
            }
        };
        rv.postDelayed(initialPreload, 50);
    }

    private void detachMediaPreloader(@NonNull RecyclerView rv) {
        if (mediaPreloadListener != null) rv.removeOnScrollListener(mediaPreloadListener);
        mediaPreloadListener = null;
    }

    private void preloadMediaAhead(@NonNull RecyclerView rv, int dy) {
        final RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (!(lm instanceof androidx.recyclerview.widget.LinearLayoutManager)) return;
        final androidx.recyclerview.widget.LinearLayoutManager llm =
                (androidx.recyclerview.widget.LinearLayoutManager) lm;
        final int first = llm.findFirstVisibleItemPosition();
        final int last = llm.findLastVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return;
        final int count = getItemCount();
        if (count == 0) return;
        final Context ctx = rv.getContext();
        final int ahead = com.callx.app.utils.DeviceTier.isLowRamDevice(ctx)
                ? MEDIA_PRELOAD_AHEAD_LOW_RAM : MEDIA_PRELOAD_AHEAD;
        // dy > 0 moves toward the layout END; with reverseLayout (chat) that is DEcreasing positions.
        final boolean towardHigher = (dy > 0) != llm.getReverseLayout();
        final boolean fling = rv.getScrollState() == RecyclerView.SCROLL_STATE_SETTLING;
        final int vidAhead = com.callx.app.utils.DeviceTier.isLowRamDevice(ctx)
                ? VIDEO_PRELOAD_AHEAD_LOW_RAM : VIDEO_PRELOAD_AHEAD;
        int videoWarmed = 0;
        for (int i = 1; i <= ahead; i++) {
            final int pos = towardHigher ? last + i : first - i;
            if (pos < 0 || pos >= count) break;
            final Message m = peek(pos); // peek(): never triggers a Paging load hint
            if (m != null && "video".equals(m.type) && !Boolean.TRUE.equals(m.deleted)) {
                if (videoWarmed < vidAhead) {
                    videoWarmed++;
                    // poster / E2E envelope are tiny; the real frame is skipped while a fling is settling
                    warmVideoBind(ctx, m, false, !fling);
                }
                continue;
            }
            if (m == null || !"image".equals(m.type) || Boolean.TRUE.equals(m.deleted)) continue;
            if (currentUid != null && currentUid.equals(m.senderId)) continue; // sent rows use local/remote paths
            final String url = m.mediaUrl != null ? m.mediaUrl : m.text;
            preloadReceivedImage(ctx, url);
        }
    }

    /** Warms MEDIA_BITMAP_CACHE[url] with the exact decode the bind path would do. */
    /** v829: same decode as preloadReceivedImage(), file already resolved by the caller (IO thread). */
    private static void warmDecodeReceivedImage(final Context ctx, final String url, final java.io.File f) {
        final int tw = thumbPx(ctx);
        BubbleBitmapPipeline.runPreload(url, () -> {
            if (MEDIA_BITMAP_CACHE.get(url) != null) return;
            final Bitmap b = BubbleBitmapPipeline.decodeBlocking(f, tw, tw);
            if (b == null) return;
            BubbleBitmapPipeline.postMain(() -> {
                final Bitmap existing = MEDIA_BITMAP_CACHE.get(url);
                if (existing != null && !existing.isRecycled()) {
                    BubbleBitmapPipeline.recycleUnused(b);
                    return;
                }
                MEDIA_BITMAP_CACHE.put(url, b);
                if (b.getHeight() > 0) {
                    com.callx.app.conversation.canvas.MessageBubbleCanvasView
                            .cacheAspectRatio(url, (float) b.getWidth() / b.getHeight());
                }
            });
        });
    }

    /** v983: warms GIF_/STICKER_BITMAP_CACHE[file path] (the exact key the bind path uses) + the aspect ratio. */
    private static void warmDecodeGifSticker(final Context ctx, final String url, final java.io.File f,
                                             final boolean gif) {
        final android.util.LruCache<String, Bitmap> pool = gif ? GIF_BITMAP_CACHE : STICKER_BITMAP_CACHE;
        final String key = f.getAbsolutePath();
        if (pool.get(key) != null) return;
        final int px = gif ? gifStickerPx(ctx) : stickerPx(ctx);
        BubbleBitmapPipeline.runPreload(key, () -> {
            if (pool.get(key) != null) return;
            final Bitmap b = BubbleBitmapPipeline.decodeBlocking(f, px, px);
            if (b == null) return;
            BubbleBitmapPipeline.postMain(() -> {
                final Bitmap existing = pool.get(key);
                if (existing != null && !existing.isRecycled()) {
                    BubbleBitmapPipeline.recycleUnused(b);
                    return;
                }
                putBitmapSafely(pool, key, b);
                if (gif && b.getHeight() > 0) { // sticker slot is a fixed square: no aspect cache
                    com.callx.app.conversation.canvas.MessageBubbleCanvasView
                            .cacheAspectRatio(url, (float) b.getWidth() / b.getHeight());
                }
            });
        });
    }

    private void preloadReceivedImage(final Context ctx, @Nullable final String url) {
        if (url == null || url.isEmpty()) return;
        if (MEDIA_BITMAP_CACHE.get(url) != null) return;
        final int tw = thumbPx(ctx);
        BubbleBitmapPipeline.runPreload(url, () -> {
            if (MEDIA_BITMAP_CACHE.get(url) != null) return;
            final java.io.File f = getCachedFileFast(ctx, url); // disk stat: background thread
            if (f == null) return; // not downloaded yet: the bind path owns the gate/download UI
            final Bitmap b = BubbleBitmapPipeline.decodeBlocking(f, tw, tw);
            if (b == null) return;
            BubbleBitmapPipeline.postMain(() -> {
                final Bitmap existing = MEDIA_BITMAP_CACHE.get(url);
                if (existing != null && !existing.isRecycled()) {
                    BubbleBitmapPipeline.recycleUnused(b); // lost a race with a real bind
                    return;
                }
                MEDIA_BITMAP_CACHE.put(url, b);
                if (b.getHeight() > 0) {
                    com.callx.app.conversation.canvas.MessageBubbleCanvasView
                            .cacheAspectRatio(url, (float) b.getWidth() / b.getHeight());
                }
            });
        });
    }


    public void setActionListener(ActionListener l) {
        this.actionListener = l;
    }

    // ──────────────────────────────────────────────────────────────
    @Override
    public int getItemViewType(int position) {
        return viewTypeOf(getItem(position));
    }

    /**
     * Body of getItemViewType(), split out so neighbor-aware logic (see
     * isGroupAvatarRunTail) can ask "what view type would THAT message get"
     * from a peek()ed Message without a position-based getItem() call.
     *
     * PERF (ultra-advanced pass): the same Message instance gets asked this
     * up to 3x per scroll — its own getItemViewType(), the row ABOVE it
     * peeking ahead in isGroupAvatarRunTail()/willShowGroupSenderAvatar(),
     * and (for the user's own sent rows) canShowSeenBy() on every "seen by"
     * strip rebind. The result is a pure function of this object's own
     * (immutable-once-set — see Message#cachedAdapterViewType's doc) fields,
     * so it's memoized directly on the object: first call runs the full
     * branch chain below, every later call on the SAME instance is a field
     * read. A content change never mutates this instance in place — DiffUtil
     * hands the adapter a fresh Message object instead (see DIFF's
     * areContentsTheSame doc), which starts with a fresh, uncached slot.
     */
    private int viewTypeOf(@Nullable Message m) {
        if (m == null) return TYPE_RECEIVED;
        if (m.cachedAdapterViewType != 0) return m.cachedAdapterViewType;
        int type = computeViewTypeOf(m);
        m.cachedAdapterViewType = type;
        return type;
    }

    /** The actual branch chain — see {@link #viewTypeOf} for the memoizing wrapper. */
    private int computeViewTypeOf(@NonNull Message m) {
        // "security_event" (E2EE security-code-change notice) reuses the
        // same standalone pill-chip rendering as date separators — see
        // ChatMessageSender#insertSecurityEventIfPending. Both are
        // synthetic/local-only rows, never real messages.
        if ("date_separator".equals(m.type)) { m.chipKind = 2; return TYPE_DATE_SEPARATOR; }
        if ("security_event".equals(m.type)) { m.chipKind = 3; return TYPE_DATE_SEPARATOR; }
        if ("unread_divider".equals(m.type)) { m.chipKind = 1; return TYPE_DATE_SEPARATOR; }
        // Feature 8: a "system" row that's ABOUT a single member (someone
        // joined/left — m.eventUid set at post time) reuses the same
        // standalone pill-chip rendering, now with a small avatar of that
        // member drawn next to the text (see DateSeparatorCanvasView#setAvatar).
        // WhatsApp-style: EVERY "system" row (rename, icon change, admin
        // promote, settings change, add/remove — with or without eventUid)
        // is a centered chip, never a left-side "System" bubble. Rows with
        // no eventUid simply draw no avatar.
        if ("system".equals(m.type)) { m.chipKind = 4; return TYPE_DATE_SEPARATOR; }
        // status_seen / reel_seen — now rendered on Canvas (always the
        // "received" shape, left-aligned) instead of item_status_seen_
        // bubble.xml / item_reel_seen_bubble.xml. TYPE_STATUS_SEEN/
        // TYPE_REEL_SEEN + their legacy bind*Bubble() methods are kept
        // only as an unused fallback.
        if ("status_seen".equals(m.type)) {
            // BUG FIX: this used to unconditionally return TYPE_CANVAS_RECEIVED,
            // so the "seen your status" bubble rendered on BOTH sides of the
            // chat — the viewer who watched the status also saw it in their
            // own chat, not just the status owner. Mirrors the reel_seen fix
            // right below: only the status OWNER should ever see this bubble.
            String statusOwnerUid = (m.statusOwnerUid != null && !m.statusOwnerUid.isEmpty())
                    ? m.statusOwnerUid : m.senderId;
            return currentUid.equals(statusOwnerUid) ? TYPE_CANVAS_RECEIVED : TYPE_HIDDEN;
        }
        if ("reel_seen".equals(m.type)) {
            // Bubble must show ONLY to the reel's owner (the person who got
            // watched), never to the viewer who did the watching — otherwise
            // both sides see "watched your reel" for every reel view.
            return currentUid.equals(m.reelOwnerUid) ? TYPE_CANVAS_RECEIVED : TYPE_HIDDEN;
        }
        // call_entry — now rendered on Canvas as a bubbleless pill
        // (MessageBubbleCanvasView.bindCallEntry) instead of
        // item_call_entry_bubble.xml. Aligned to whichever side placed
        // the call, same as the legacy row's dynamic gravity.
        // TYPE_CALL_ENTRY + bindCallEntryBubble() are kept only as an
        // unused fallback.
        if ("call_entry".equals(m.type)) {
            return currentUid.equals(m.senderId) ? TYPE_CANVAS_SENT : TYPE_CANVAS_RECEIVED;
        }
        // Feature 13: View Once — now rendered on Canvas (all 3 states)
        // instead of item_view_once_bubble/sent_waiting/expired.xml.
        // TYPE_VIEW_ONCE_* + their legacy bind methods are kept only as
        // an unused fallback.
        if (Boolean.TRUE.equals(m.viewOnce)) {
            if (com.callx.app.conversation.controllers.ChatViewOnceController.isExpired(m)) {
                // Opened/expired/removed card follows the actual sender/
                // receiver of the message, same alignment the legacy
                // TYPE_VIEW_ONCE_EXPIRED row always had either way.
                return currentUid.equals(m.senderId) ? TYPE_CANVAS_SENT : TYPE_CANVAS_RECEIVED;
            }
            // Sender sees their own un-opened message as "Waiting to be opened" (lock state)
            // Only after receiver actually opens it does it become the expired/opened card
            if (currentUid.equals(m.senderId)) return TYPE_CANVAS_SENT;
            return TYPE_CANVAS_RECEIVED;
        }
        boolean sentFlag = currentUid.equals(m.senderId);
        if (isCanvasEligible(m, sentFlag)) {
            return sentFlag ? TYPE_CANVAS_SENT : TYPE_CANVAS_RECEIVED;
        }
        if (sentFlag) { sLegacySentSeen = true; return TYPE_SENT; }
        sLegacyRecvSeen = true;
        return TYPE_RECEIVED;
    }

    /**
     * True if MessageBubbleCanvasView (Phase 1) can fully render this
     * message on its own. Deliberately conservative — anything this
     * returns false for keeps using the existing item_message_sent/
     * received.xml + bindMessage() path, unchanged. See
     * MessageBubbleCanvasView's class doc for the full list of what it
     * does/doesn't handle; this method must stay in sync with that list.
     */
    private boolean isCanvasEligible(@NonNull Message m, boolean sentFlag) {
        // "This message was deleted" text swap is now modeled
        // (MessageBubbleCanvasView.setDeletedStyle) — a deleted message
        // always renders as the plain-text placeholder regardless of its
        // original type (mirrors bindMessage()'s early return), so it's
        // eligible here no matter what m.type says.
        if (Boolean.TRUE.equals(m.deleted)) return true;
        // edited label (setGroupSender/footer suffix), forwarded label
        // (setForwardedFrom), and broadcast badge (setGroupSender) are now
        // modeled — no longer disqualifying.
        // pinned is now modeled (MessageBubbleCanvasView.setPinned) — no longer disqualifying
        // reactions are now modeled (MessageBubbleCanvasView.setReactions) — no longer disqualifying
        // isGroup is now modeled for received messages (MessageBubbleCanvasView.setGroupSender) — no longer disqualifying
        if (m.expiresAt != null && m.expiresAt > 0) {
            // Disappearing-message countdown (setExpiryText) is now modeled
            // for the plain-text footer, the captioned/captionless media
            // pill (image/video/gif/multi_media reuse the same pill), the
            // audio/file/poll footer row, and now a small top-corner expiry
            // pill on the contact/location cards + the reel-share card's
            // existing bottom-end timestamp pill — every bubble type has
            // somewhere to draw it now.
            String expiryType = m.type != null ? m.type : "text";
            switch (expiryType) {
                case "text":
                case "image":
                case "video":
                case "gif":
                case "file":
                case "audio":
                case "multi_media":
                case "poll":
                case "contact":
                case "location":
                case "reel_share":
                case "reel_link":
                case "sticker":
                    break; // eligible — footer/pill models expiry
                default:
                    return false;
            }
        }

        String type = m.type != null ? m.type : "text";
        if ("text".equals(type)) return true;
        if ("image".equals(type)) {
            // Manual download-overlay pill (mirrors fl_download_overlay) is
            // now modeled (MessageBubbleCanvasView.setMediaDownloadGate) —
            // received images are eligible too, same as sent.
            //
            // Feature: Voice Caption on Photo — Canvas now draws + hit-tests
            // its own play-badge overlay (MessageBubbleCanvasView#setVoiceCaption
            // / MediaRenderer#drawVoiceBadge), so an image that also carries
            // a short attached voice note (m.voiceUrl != null) no longer
            // needs to fall back to the legacy View-based bubble
            // (content_frame/fl_voice_on_image) — it's fully Canvas-eligible
            // like every other image now.
            return true;
        }
        if ("multi_media".equals(type)) {
            // Both sent and received groups are eligible now — the
            // manual per-cell download-gate + master "Download N photos"
            // pill is modeled in MessageBubbleCanvasView (setGroupDownloadGate)
            // for the received case, same as MediaGroupLayoutHelper's old
            // View-based grid. Per-item captions are now modeled too
            // (MessageBubbleCanvasView.GridItem.caption / drawMediaGroup's
            // per-cell strip). Mixed-type groups (audio/file cells alongside
            // image/video) are now modeled too — MediaGroupRenderer draws a
            // dark placeholder + glyph + filename/duration label for those
            // cells (GridItem.isAudio/isFile/label), same visual as
            // MediaGroupLayoutHelper.buildCell()'s isAudio||isFile branch.
            if (m.mediaItems == null || m.mediaItems.isEmpty()) return false;
            for (java.util.Map<String, Object> item : m.mediaItems) {
                if (item == null) return false;
                Object mtObj = item.get("mediaType");
                // FIX: every binder (grid/gate/viewer) treats a missing mediaType as "image".
                // Treating it as "" here sent forwarded / echo-stripped albums to the legacy
                // XML bubble (blank media + old overlay time pill) instead of the Canvas bubble.
                String mt = (mtObj instanceof String && !((String) mtObj).isEmpty())
                        ? (String) mtObj : "image";
                if (!"image".equals(mt) && !"video".equals(mt)
                        && !"audio".equals(mt) && !"file".equals(mt)) return false;
            }
            return true;
        }
        if ("reel_share".equals(type) || "reel_link".equals(type)) {
            // Reel-share card (MessageBubbleCanvasView.bindReelShare) —
            // bubbleless 165×237dp Instagram-style card, same shape sent
            // and received. Deleted/expiry are already handled above this
            // check — its always-shown bottom-end timestamp pill now also
            // reserves space for + draws the expiry countdown.
            return true;
        }
        if ("video".equals(type)) {
            // Single video message (MessageBubbleCanvasView.bindVideo) —
            // reuses the same 180dp-square slot as "image", just with the
            // play-glyph + duration-badge overlay. No caption support,
            // same as the legacy fl_video case.
            return true;
        }
        if ("audio".equals(type)) {
            // Voice-message row (MessageBubbleCanvasView.bindAudio) — play/
            // pause button + waveform + elapsed-time label, same visual as
            // layout_msg_audio.xml. Playback itself is still driven by the
            // adapter's shared MediaPlayer (toggleAudio/playAudioFromPath),
            // just pushed through cv.setAudioPlaying()/setAudioProgress()/
            // setAudioElapsedText() instead of btnPlayPause/seekAudio/tvAudioDur.
            return true;
        }
        if ("contact".equals(type)) {
            // Contact-share card (MessageBubbleCanvasView.bindContact) —
            // bubbleless 165dp-wide card, same shape sent and received.
            // No regular timestamp/tick footer (matches item_msg_contact.xml
            // having none), but now shows a small top-corner expiry pill
            // when a disappearing-message timer is running. Deleted/expiry
            // already handled above this check.
            return true;
        }
        if ("location".equals(type)) {
            // Location-share card (MessageBubbleCanvasView.bindLocation) —
            // bubbleless 165dp-wide card, same shape family as the contact
            // card. No regular timestamp/tick footer (matches
            // item_msg_location.xml having none), but now shows a small
            // top-corner expiry pill when a disappearing-message timer is
            // running. Deleted/expiry already handled above this check.
            return true;
        }
        if ("poll".equals(type)) {
            // Poll card rendered by MessageBubbleCanvasView.bindPoll() —
            // same Canvas bubble path as contact/location. Replaces the
            // old ensurePollInflated / ViewStub path entirely.
            return true;
        }
        // v59: GIF and file bubbles now render on Canvas
        if ("gif".equals(type))  return true;
        if ("file".equals(type)) return true;
        // Sticker — bubbleless-feeling single-image slot (MessageBubbleCanvasView.bindSticker),
        // reuses the GIF layout path minus the badge pill.
        if ("sticker".equals(type)) return true;
        return false;
    }

    // ── PERF ADV: static shared RecycledViewPool across chat opens ──────────
    // Previously ChatActivity created `new RecyclerView.RecycledViewPool()`
    // fresh on EVERY chat open, then immediately warmed it with 6 Canvas
    // ViewHolders (each ~30 Paint/TextPaint fields) — a real allocation cost
    // paid again even for reopening the SAME chat in the same process. A
    // single process-wide pool means the second (and every subsequent) chat
    // open in a session finds already-warm Canvas ViewHolders waiting.
    //
    // Correctness note: a pooled Canvas ViewHolder's OnBubbleClickListener
    // is built once (see onCreateViewHolder) and closes over the adapter
    // instance that created it. Reusing the SAME ViewHolder object under a
    // DIFFERENT MessagePagingAdapter (a different chat's activity) would
    // fire the OLD chat's listener if left unchecked — onBindViewHolder's
    // canvasListenerOwner check (see there) detects the mismatch and
    // rebuilds the listener for whichever adapter binds it, so this is
    // handled on the read side. See trimSharedCanvasPool() for the
    // corresponding write-side (leak) safeguard.
    private static RecyclerView.RecycledViewPool sSharedCanvasPool;

    /** Call once, from setupPagingRecyclerView(), instead of `new RecycledViewPool()`. */
    public static RecyclerView.RecycledViewPool getSharedCanvasPool() {
        if (sSharedCanvasPool == null) {
            sSharedCanvasPool = new RecyclerView.RecycledViewPool();
        }
        return sSharedCanvasPool;
    }

    /**
     * Call from ChatActivity.onDestroy(). A closing chat's Canvas
     * ViewHolders may still be sitting in the now-shared pool with their
     * click listener pointing back at THIS (dying) adapter/Activity. Since
     * the pool itself outlives any one chat, those references would
     * otherwise keep this Activity reachable from a static field until some
     * future chat happens to reuse those exact pooled slots. Trimming each
     * canvas type to 0 and immediately back up forces the pool to drop
     * (and let GC reclaim) every currently-held instance right now, instead
     * of leaving that to chance.
     */
    public static void trimSharedCanvasPool() {
        if (sSharedCanvasPool == null) return;
        // v612: restore to the tracked capacity instead of a hard-coded 18 (which
        // silently overrode the low-RAM sizing from configureSharedPool()).
        int sent = sPoolMax[TYPE_CANVAS_SENT];
        int recv = sPoolMax[TYPE_CANVAS_RECEIVED];
        sSharedCanvasPool.setMaxRecycledViews(TYPE_CANVAS_SENT, 0);
        sSharedCanvasPool.setMaxRecycledViews(TYPE_CANVAS_RECEIVED, 0);
        sSharedCanvasPool.setMaxRecycledViews(TYPE_CANVAS_SENT, sent);
        sSharedCanvasPool.setMaxRecycledViews(TYPE_CANVAS_RECEIVED, recv);
    }

    /** v1228: reaction maps are equal when both are empty/null. The warm-snapshot copy of a row has null reactions while the
     *  Room copy has an empty map; plain equals() called them different, so every such row was rebound (and re-recorded)
     *  when the first Room generation replaced the snapshot on chat open. */
    static boolean sameReactionMaps(java.util.Map<String, String> x, java.util.Map<String, String> y) {
        final boolean xe = x == null || x.isEmpty();
        final boolean ye = y == null || y.isEmpty();
        if (xe || ye) return xe && ye;
        return x.equals(y);
    }

    // ── v612: single source of truth for the shared pool's per-type capacity ──
    // The pool is process-wide, but ChatActivity and GroupChatActivity each used
    // to call setMaxRecycledViews() with their own numbers (18 vs 10 for the hot
    // types). Last writer won, and a smaller value TRIMS already-pooled holders,
    // so opening a group chat after a 1:1 chat dropped warm canvas holders and
    // shrank the pool for the next fling. Capacity is now only ever RAISED
    // (never shrunk), from one table, with a smaller table on low-RAM devices
    // (each canvas holder carries ~30 Paints + a RenderNode display list).
    private static final int[] sPoolMax = new int[13];

    /** Per-type capacity: {hot canvas/bubble types, date separator, rare types}. */
    public static void configureSharedPool(@NonNull android.content.Context ctx,
                                           @NonNull RecyclerView.RecycledViewPool pool) {
        final boolean low = com.callx.app.utils.DeviceTier.isLowRamDevice(ctx);
        final int hot  = low ? 10 : 24; // room for mixed fling churn
        final int date = low ? 4 : 6; // chip holders are lean now; ~3-5 chips fit on screen
        final int rare = low ? 3 : 6;
        raisePoolMax(pool, TYPE_SENT,                  hot);
        raisePoolMax(pool, TYPE_RECEIVED,              hot);
        raisePoolMax(pool, TYPE_CANVAS_SENT,           hot);
        raisePoolMax(pool, TYPE_CANVAS_RECEIVED,       hot);
        raisePoolMax(pool, TYPE_DATE_SEPARATOR,        date);
        raisePoolMax(pool, TYPE_STATUS_SEEN,           rare);
        raisePoolMax(pool, TYPE_REEL_SEEN,             rare);
        raisePoolMax(pool, TYPE_CALL_ENTRY,            rare);
        raisePoolMax(pool, TYPE_HIDDEN,                rare);
    }

    private static void raisePoolMax(RecyclerView.RecycledViewPool pool, int type, int max) {
        if (max > sPoolMax[type]) {
            sPoolMax[type] = max;
            pool.setMaxRecycledViews(type, max);
        }
    }

    // ── PERF (v176): RecycledViewPool pre-warm ──────────────────────────────
    // Everything else in this file avoids paying inflation/construction cost
    // *during* scroll — but the very first fling after cold-open still has to
    // pay it at least once per view type, because the pool starts empty.
    // Build a few TYPE_CANVAS_SENT/RECEIVED holders (the two hottest,
    // highest-pool-size types — see setupPagingRecyclerView()'s
    // pool.setMaxRecycledViews calls) up front and drop them straight into
    // the RecycledViewPool, so the very first scroll finds warm views
    // waiting instead of triggering onCreateViewHolder() +
    // MessageBubbleCanvasView's Paint/RectF field init on the UI thread
    // mid-fling.
    //
    // Call ONCE, after setRecycledViewPool(pool), posted to the next frame
    // (not inline) so it never competes with the cold-open path this
    // adapter already special-cases elsewhere in this file.
    public void warmUpRecycledViewPool(@NonNull ViewGroup parent,
                                        @NonNull RecyclerView.RecycledViewPool pool,
                                        int countPerType) {
        // PERF ADV: pool is now shared/static across chat opens (see
        // getSharedCanvasPool()) — a second+ chat opened in the same
        // process usually finds it already warm from a previous chat.
        // Only top up whatever's actually missing instead of unconditionally
        // creating countPerType MORE holders on top of what's already there.
        int haveSent     = pool.getRecycledViewCount(TYPE_CANVAS_SENT);
        int haveReceived = pool.getRecycledViewCount(TYPE_CANVAS_RECEIVED);
        for (int i = haveSent; i < countPerType; i++) {
            VH svh = createViewHolder(parent, TYPE_CANVAS_SENT);
            if (svh.canvasView != null) svh.canvasView.presetGroupSenderAvatarPlaceholder();
            pool.putRecycledView(svh);
        }
        // Group chats: the received holders are the ones that draw the 20dp
        // sender avatar, and until a photo resolves that's the flat-gray
        // placeholder bitmap. Build the shared placeholder bitmap here, on
        // the pre-warm frame — even when the (shared) pool was already full
        // and no holder gets created below — and pre-set it on every
        // received holder we DO create, so the first unresolved avatar of the
        // first scroll draws with no build/lookup cost. 1:1 chat skips this.
        com.callx.app.conversation.canvas.MessageBubbleCanvasView
                .prewarmGroupAvatarPlaceholder(parent.getContext());
        com.callx.app.conversation.canvas.MessageBubbleCanvasView
                .prewarmForwardButton(parent.getContext());   // v1375: idle forward bitmap off-main
        for (int i = haveReceived; i < countPerType; i++) {
            VH vh = createViewHolder(parent, TYPE_CANVAS_RECEIVED);
            if (vh.canvasView != null) {
                vh.canvasView.presetGroupSenderAvatarPlaceholder();
            }
            pool.putRecycledView(vh);
        }
        // Date/chip row: lean holder (plain custom View), so 2 are enough to cover the first screen's
        // chips; also triggers DateSeparatorCanvasView's shared Paint/metrics init on this frame
        // instead of inside the first fling.
        final int haveDate = pool.getRecycledViewCount(TYPE_DATE_SEPARATOR);
        for (int i = haveDate; i < Math.min(2, countPerType); i++) {
            pool.putRecycledView(createViewHolder(parent, TYPE_DATE_SEPARATOR));
        }
    }

    /**
     * PERF v836: incremental variant of {@link #warmUpRecycledViewPool}. Creates AT MOST ONE
     * missing canvas holder per call (~3.5ms) so the caller can spread the 12-holder warm-up
     * (~100ms in one go) across idle slots after the first frame instead of one main-thread block.
     * @return true if more work remains (call again), false when the pool is topped up.
     */
    public boolean warmUpRecycledViewPoolStep(@NonNull ViewGroup parent,
                                              @NonNull RecyclerView.RecycledViewPool pool,
                                              int countPerType) {
        // v1441: remember across app launches that legacy rows exist, so the first one is warmed too.
        final android.content.SharedPreferences legacy = parent.getContext()
                .getSharedPreferences("callx_row_warm", android.content.Context.MODE_PRIVATE);
        if (sLegacySentSeen) { if (!legacy.getBoolean("sent", false)) legacy.edit().putBoolean("sent", true).apply(); }
        else sLegacySentSeen = legacy.getBoolean("sent", false);
        if (sLegacyRecvSeen) { if (!legacy.getBoolean("recv", false)) legacy.edit().putBoolean("recv", true).apply(); }
        else sLegacyRecvSeen = legacy.getBoolean("recv", false);
        if (pool.getRecycledViewCount(TYPE_CANVAS_SENT) < countPerType) {
            sWarmCreate = true;
            VH svh;
            try { svh = createViewHolder(parent, TYPE_CANVAS_SENT); } finally { sWarmCreate = false; }
            if (svh.canvasView != null) svh.canvasView.presetGroupSenderAvatarPlaceholder();
            pool.putRecycledView(svh);
            return true;
        }
        if (pool.getRecycledViewCount(TYPE_CANVAS_RECEIVED) < countPerType) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .prewarmGroupAvatarPlaceholder(parent.getContext());
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .prewarmForwardButton(parent.getContext());   // v1375
            sWarmCreate = true;
            VH vh;
            try { vh = createViewHolder(parent, TYPE_CANVAS_RECEIVED); } finally { sWarmCreate = false; }
            if (vh.canvasView != null) vh.canvasView.presetGroupSenderAvatarPlaceholder();
            pool.putRecycledView(vh);
            return true;
        }
        // v1280: legacy XML rows (viewType 1/2) cost ~25 ms each to inflate. Once ANY such row has been seen in this
        // process (sLegacySentSeen/sLegacyRecvSeen are static, so a 2nd chat open already knows), keep ONE warm
        // holder per type in the pool, built in an idle slot instead of inside a scroll frame.
        if (sLegacySentSeen && pool.getRecycledViewCount(TYPE_SENT) < 1) {
            sWarmCreate = true;
            try { pool.putRecycledView(createViewHolder(parent, TYPE_SENT)); } finally { sWarmCreate = false; }
            return true;
        }
        if (sLegacyRecvSeen && pool.getRecycledViewCount(TYPE_RECEIVED) < 1) {
            sWarmCreate = true;
            try { pool.putRecycledView(createViewHolder(parent, TYPE_RECEIVED)); } finally { sWarmCreate = false; }
            return true;
        }
        return false;
    }

    /** v1280: true only while the idle warm-up itself is inside onCreateViewHolder (so the perf report can split warm vs scroll-time creates). */
    private static volatile boolean sWarmCreate;
    /** v1280: a legacy (XML) sent/received row was bound at least once in this process. */
    private static volatile boolean sLegacySentSeen, sLegacyRecvSeen;

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        final long _t = System.nanoTime();
        VH _r = onCreateViewHolderInner(parent, viewType);
        final long _cdt = System.nanoTime() - _t;
        com.callx.app.debug.OpenPerfLog.acc("adapter.onCreateVH", _cdt);
        if (com.callx.app.debug.BubblePerfStats.on) {
            com.callx.app.debug.BubblePerfStats.create(_cdt);
            final RecyclerView.RecycledViewPool _p = sSharedCanvasPool;
            com.callx.app.debug.BubblePerfStats.createType(viewType, _cdt,
                    sWarmCreate ? -1 : (_p == null ? 0 : _p.getRecycledViewCount(viewType)));
        }
        return _r;
    }

    @NonNull
    private VH onCreateViewHolderInner(@NonNull ViewGroup parent, int viewType) {
        if (viewType == TYPE_HIDDEN) {
            View v = new View(parent.getContext());
            v.setLayoutParams(new ViewGroup.LayoutParams(0, 0));
            return new VH(v, true);
        }
        if (viewType == TYPE_DATE_SEPARATOR) {
            // Canvas replacement for item_date_separator.xml — see
            // DateSeparatorCanvasView's class doc. Kept as a plain View
            // (not added to the shared MessageBubbleCanvasView pool) since
            // its shape/frequency has nothing in common with message rows.
            com.callx.app.conversation.canvas.DateSeparatorCanvasView dv =
                    new com.callx.app.conversation.canvas.DateSeparatorCanvasView(parent.getContext());
            dv.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            VH vh = new VH(dv, true); // lean: no findViewById / owned drawable for a plain custom View
            vh.dateSeparatorView = dv;
            return vh;
        }
        if (viewType == TYPE_CANVAS_SENT || viewType == TYPE_CANVAS_RECEIVED) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView cv =
                    new com.callx.app.conversation.canvas.MessageBubbleCanvasView(parent.getContext());
            RecyclerView.LayoutParams cvLp = new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT);
            // Placeholder margins for the very first measure pass — real
            // values are set per-position in onBindViewHolder (see
            // applyGroupedSpacing()) since grouping depends on the
            // neighboring message, which isn't known at creation/recycle
            // time. Recycled views always get rebound before layout, so
            // this initial value is never actually visible.
            cv.setLayoutParams(cvLp);
            cv.setSaveEnabled(false);
            VH vh = new VH(cv);
            vh.canvasView = cv;
            // WhatsApp-level fix: OnBubbleClickListener built ONCE per VH,
            // here at creation, instead of a brand-new ~570-line anonymous
            // class on every bindCanvasMessage() call. See
            // createBubbleClickListener() doc for details.
            cv.setOnBubbleClickListener(createBubbleClickListener(vh));
            vh.canvasListenerOwner = this;
            return vh;
        }
        int layout;
        if (viewType == TYPE_SENT)               layout = R.layout.item_message_sent;
        else if (viewType == TYPE_STATUS_SEEN) layout = R.layout.item_status_seen_bubble;
        else if (viewType == TYPE_REEL_SEEN)   layout = R.layout.item_reel_seen_bubble;
        else if (viewType == TYPE_CALL_ENTRY)  layout = R.layout.item_call_entry_bubble;
        else                                   layout = R.layout.item_message_received;
        View v = LayoutInflater.from(parent.getContext()).inflate(layout, parent, false);
        // PERF: item-level micro-optimizations (applied once at create time)
        // setSaveEnabled(false) — skip useless per-item state parcelling
        // LAYER_TYPE_NONE       — ensure no stray software layer from XML
        v.setSaveEnabled(false);
        v.setLayerType(View.LAYER_TYPE_NONE, null);
        VH vh = new VH(v);
        // ── One-time constant setup — keeps onBindViewHolder lean ────────────
        if (vh.tvMessage != null) {
            vh.tvMessage.setTypeface(TF_NORMAL);
            vh.tvMessage.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP,
                    com.callx.app.utils.MessageFontSizeManager.get(parent.getContext()).getFontSizeSp());
        }
        // ── Apply 70% screen-width cap ──
        int screenW = parent.getContext().getResources().getDisplayMetrics().widthPixels;
        int maxW = (int) (screenW * 0.75f);
        if (vh.tvMessage != null) vh.tvMessage.setMaxWidth(maxW);
        // llAudio / llFile / flVideo / llLinkPreview / llPoll are now ViewStubs —
        // their LayoutParams are set via android:layout_width in the stub tag
        // (= @dimen/msg_bubble_max_width), so no runtime width override is needed.
        // NOTE: ivImage is intentionally NOT forced to maxW here anymore —
        // it now uses wrap_content + adjustViewBounds (see item_message_sent/
        // received.xml) so it sizes itself to the photo's own aspect ratio
        // instead of always rendering as a fixed-width square crop.
        // ── PERF: build the voice-on-image play-badge listener ONCE per VH ──
        // Same pattern as createBubbleClickListener() above (see its comment)
        // — this used to be a fresh lambda captured with (h, m.voiceUrl,
        // position) allocated on EVERY bindVoiceOnImage() call, i.e. every
        // scroll rebind of a combo photo+voice bubble. Reads h.boundMessage
        // + the live adapter position at CLICK time instead (taps are rare,
        // binds are per-frame) — same allocation-avoidance win, and a
        // correctness bonus: the position is never stale after a list
        // reorder, unlike the old captured-at-bind-time int.
        // v425 PERF: the voice-on-image badge click listener is no longer
        // wired here — flVoiceOnImage lives behind a ViewStub now and its
        // listener is attached when ensureLegacyVoiceOverlay() inflates it.
        return vh;
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position,
                                 @NonNull java.util.List<Object> payloads) {
        final long _t = System.nanoTime();
        onBindViewHolderPayloadInner(h, position, payloads);
        com.callx.app.debug.OpenPerfLog.acc("adapter.bind(payloads)", System.nanoTime() - _t);
    }

    private void onBindViewHolderPayloadInner(@NonNull VH h, int position,
                                 @NonNull java.util.List<Object> payloads) {
        boolean hasReadByPayload = false;
        boolean hasMemberAvatarPayload = false;
        boolean hasLabelPayload = false;
        boolean hasTailPayload = false;
        int handledPayloadCount = 0;
        int intPayloadCount = 0; // bit-flag payloads (FLAG_*) — handled by the Integer branch below
        for (Object payload : payloads) {
            if (payload instanceof Integer) {
                intPayloadCount++;
            } else if (PAYLOAD_READ_BY.equals(payload)) {
                hasReadByPayload = true;
                handledPayloadCount++;
            } else if (PAYLOAD_GROUP_SENDER.equals(payload)) {
                hasMemberAvatarPayload = true;
                handledPayloadCount++;
            } else if (PAYLOAD_GROUP_LABEL.equals(payload)) {
                hasLabelPayload = true;
                handledPayloadCount++;
            } else if (PAYLOAD_BUBBLE_TAIL.equals(payload)) {
                hasTailPayload = true;
                handledPayloadCount++;
            }
        }
        if (hasReadByPayload || hasMemberAvatarPayload || hasLabelPayload || hasTailPayload) {
            // The same Firebase snapshot can change a receipt map and a
            // delivery tick. Handle both payloads when RecyclerView merges
            // them instead of letting the first one hide the second.
            Message m = getItem(position);
            if (m != null) {
                if (hasReadByPayload) bindSeenByStrip(h, m, position);
                // Member-photo payload: swap ONLY the 20dp sender-avatar
                // bitmap (invalidate, no re-measure) — see
                // bindGroupSenderOnly().
                if (hasMemberAvatarPayload) bindGroupSenderOnly(h, position, m);
                // v1130: name/role only. The full sender path above already re-sets the label, so skip if merged.
                else if (hasLabelPayload) bindGroupLabelOnly(h, position, m);
                // Tail payload: just flip the tail on this canvas bubble (redraw only).
                if (hasTailPayload && h.canvasView != null) {
                    h.canvasView.setBubbleTailShown(isBubbleRunHead(position, m));
                } else if (hasTailPayload && h.dateSeparatorView != null) {
                    // v1331: a neighbour of this event chip was inserted/removed -> re-evaluate its spacing only.
                    viewTypeOf(m);
                    if (m.chipKind == 3 || m.chipKind == 4) applyChipGaps(h.dateSeparatorView, position);
                }
            }
            // Every merged payload was one of the two handled above
            // (duplicates of the same payload included) — nothing left
            // to route, skip the full-bind fallthrough.
            if (handledPayloadCount == payloads.size()) return;
        }
        // PERF: combined bit-flag payload from DIFF.getChangePayload() —
        // status/reactions/poll/edited may all be set together in one
        // Integer when multiple of these fields changed in the same diff
        // pass, so this runs every matching fast-path bind in a single
        // onBindViewHolder call instead of falling through to a full
        // rebind just because no single "only X changed" branch matched.
        if (intPayloadCount > 0) {
            // RecyclerView merges notifies for the same row into one payload
            // list; OR every Integer so a FLAG_TEXT that arrives together
            // with a tick/reaction flag in the same frame is never dropped.
            int flags = 0;
            for (int pi = 0; pi < payloads.size(); pi++) {
                Object po = payloads.get(pi);
                if (po instanceof Integer) flags |= (Integer) po;
            }
            Message m = getItem(position);
            if (m != null) {
                if ((flags & FLAG_TEXT) != 0) {
                    // Text-only fast path. Returns false when it had to fall
                    // back to a full bind (non-canvas/other type) — that bind
                    // already refreshed everything else, so we're done.
                    if (!bindTextOnly(h, m, position)) return;
                }
                if ((flags & FLAG_STATUS) != 0) {
                    // FIX: this used to only update the legacy tv_status
                    // TextView (bindStatusTick below) — but canvas-eligible
                    // bubbles (the common case: plain text, images, etc.,
                    // see isCanvasEligible()) don't have a tv_status at all,
                    // so their tick silently never updated on a sent→
                    // delivered→read transition. bindStatusTick still runs
                    // for the legacy/non-canvas fallback views; the canvas
                    // view now gets its own cheap, draw-only update too.
                    if (h.tvStatus != null) {
                        bindStatusTick(h, m);
                    }
                    if (h.canvasView != null) {
                        boolean isRead = "read".equals(m.status);
                        boolean isDelivered = isRead || "delivered".equals(m.status);
                        h.canvasView.setDeliveryStatus(isRead, isDelivered);
                    }
                }
                if ((flags & FLAG_REACTIONS) != 0) {
                    bindReactionsOnly(h, m);
                }
                if ((flags & FLAG_POLL) != 0) {
                    bindPollOnly(h, m);
                }
                if ((flags & FLAG_EDITED) != 0 && (flags & FLAG_TEXT) == 0) {
                    // FLAG_TEXT's bindTextOnly() already rebuilt the footer
                    // (incl. the "edited" suffix) in the same pass.
                    bindEditedOnly(h, m);
                }
                if ((flags & FLAG_MEDIA_READY) != 0) {
                    bindMediaReadyOnly(h, m);
                }
            }
            // Mixed lists ([read_by, flags], [flags, search], ...) used to skip or drop
            // part of the payloads. Return only when every payload was accounted for;
            // anything else falls through to the remaining branches / full bind.
            if (handledPayloadCount + intPayloadCount == payloads.size()) return;
        }
        if (!payloads.isEmpty() && PAYLOAD_VIDEO_LOCAL.equals(payloads.get(0))) {
            // v878: file is on device -> live gate clear only (no Glide, no re-bind).
            if (h.canvasView != null) h.canvasView.clearMediaDownloadGate();
            return;
        }
        if (!payloads.isEmpty() && PAYLOAD_PRESENCE.equals(payloads.get(0))) {
            // Fast path: a viewing/typing-reply/playback broadcast changed —
            // update only the dot/glow/badge, skip full bind entirely.
            Message m = getItem(position);
            if (m != null) {
                bindPresenceOnly(h, m);
            }
            return;
        }
        if (!payloads.isEmpty() && PAYLOAD_MEDIA_PROGRESS.equals(payloads.get(0))) {
            // Fast path: an in-flight upload's percentage ticked — update
            // only the spinner ring, skip Glide reloads / full bind entirely.
            Message m = getItem(position);
            if (m != null && h.canvasView != null) {
                String id = m.messageId != null ? m.messageId : m.id;
                int percent = uploadProgressTracker.getProgress(id);
                if (percent >= 0) {
                    h.canvasView.setMediaDownloadProgress(percent);
                    h.canvasView.setMediaUploadDetail(uploadProgressTracker.getStage(id),
                            uploadSizeText(h.canvasView.getContext(), id));
                } else if (isPendingSentUpload(m)) {
                    // no live percent: indeterminate ring, or the static "no network" pill while offline
                    applyUploadGate(h.canvasView.getContext(), h.canvasView, id);
                }
            }
            return;
        }
        if (!payloads.isEmpty() && PAYLOAD_GROUP_UPLOAD.equals(payloads.get(0))) {
            // Fast path: a cell of a SENT media group started/finished/failed uploading or its percentage
            // ticked — refresh only the per-cell overlays, no Glide reloads / full bind.
            Message m = getItem(position);
            if (m != null && h.canvasView != null && "multi_media".equals(m.type)
                    && currentUid != null && currentUid.equals(m.senderId)) {
                applyGroupUploadState(h.canvasView, m, true, true);
            }
            return;
        }
        if (!payloads.isEmpty() && PAYLOAD_SELECTION.equals(payloads.get(0))) {
            // Selection changes only affect the holder chrome (alpha +
            // highlight background). Keep the already-bound message content,
            // Glide requests and Canvas layout untouched.
            Message m = getItem(position);
            if (m != null) {
                applySelectionHighlight(h, m);
            }
            return;
        }
        if (!payloads.isEmpty() && (PAYLOAD_THEME.equals(payloads.get(0))
                || PAYLOAD_BUBBLE_COLOR.equals(payloads.get(0)))) {
            h.colorEpoch = com.callx.app.utils.BubbleColorStore.sEpoch;   // v930
            h.insetEpoch = com.callx.app.utils.BubbleColorStore.sInsetEpoch;
            Message m = getItem(position);
            if (m != null && h.canvasView != null) {
                // Canvas bubbles can swap their theme paints/drawable without
                // repeating media loads, linkification or measurement.
                if (PAYLOAD_BUBBLE_COLOR.equals(payloads.get(0))) h.canvasView.refreshBubbleColors();
                else h.canvasView.refreshThemeColors();
                applySelectionHighlight(h, m);
            } else {
                // Legacy holders have several theme-dependent child views
                // (polls, replies, status labels, etc.); retain the full bind
                // fallback for correctness, but only for visible/buffered rows.
                onBindViewHolder(h, position);
            }
            return;
        }
        // NOTE: standalone PAYLOAD_REACTIONS/PAYLOAD_POLL/PAYLOAD_EDITED
        // branches used to live here — they're now handled by the combined
        // bit-flag `instanceof Integer` branch above (a lone flag is just a
        // 1-bit mask, so notifyItemChanged(i, PAYLOAD_REACTIONS)-style
        // single-flag calls still route through the same fast path).
        if (!payloads.isEmpty() && PAYLOAD_SEARCH.equals(payloads.get(0))) {
            // Fast path: only the search query changed — repaint just the
            // highlight, skip Glide/Linkify/full canvas rebind entirely.
            Message m = getItem(position);
            if (m != null) bindSearchHighlightOnly(h, m);
            return;
        }
        // Full bind
        onBindViewHolder(h, position);
    }

    /**
     * Applies a live status/tick update through the adapter's existing
     * message-id index. A linear snapshot scan is kept inside
     * findMessagePositionById() only as a rare repair path when Paging shifts
     * positions; normal Firebase status callbacks are O(1).
     */
    public boolean updateMessageStatus(String messageId, @Nullable String status) {
        if (messageId == null || messageId.isEmpty() || status == null) return false;
        int position = findMessagePositionById(messageId);
        if (position == RecyclerView.NO_POSITION) return false;
        Message message = getItem(position);
        if (!messageHasId(message, messageId)) return false;
        if (status.equals(message.status)) return true;
        message.status = status;
        notifyItemChanged(position, PAYLOAD_STATUS);
        return true;
    }

    // ── Local edit fast path ─────────────────────────────────────────────
    // messageId -> editedAt of edits THIS device applied through applyLocalEdit().
    // Main-thread only. Used to recognise the Firebase echo of our own edit as
    // redundant (see isRedundantEditEcho) so it doesn't trigger a second Room
    // write + Paging invalidation + page re-query + diff.
    private final java.util.LinkedHashMap<String, Long> localEditMarks =
            new java.util.LinkedHashMap<String, Long>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> eldest) {
                    return size() > 16;
                }
            };

    /**
     * Applies this device's own text edit: mutates the bound Message (and the
     * adapter's copy when it is a different instance) and sends EXACTLY ONE
     * targeted FLAG_TEXT rebind. Main thread only. Call it AFTER the new text's
     * StaticLayout/markdown/emoji spans were pre-warmed off-thread
     * (MessageBubbleCanvasView#precomputeTextLayoutIfPossible) so the rebind
     * is a cache hit.
     *
     * @return the Message instance that now carries the edit (the adapter's
     *         copy when loaded, else {@code bound}) — the caller persists THAT
     *         one so a stale bound instance can never regress status/reactions
     *         in Room; null if an equal-or-newer edit was already applied.
     */
    @Nullable
    public Message applyLocalEdit(@Nullable Message bound, @NonNull String newText, long editedAt,
                                  @Nullable java.util.List<java.util.Map<String, Object>> history) {
        if (bound == null) return null;
        final String id = bound.messageId != null ? bound.messageId : bound.id;
        if (id == null || id.isEmpty()) return null;
        android.os.Trace.beginSection("Msg#applyLocalEdit");
        try {

        int position = findMessagePositionById(id);
        Message current = position != RecyclerView.NO_POSITION ? peek(position) : null;
        if (current != null && !messageHasId(current, id)) current = null;

        final Long seenAt = current != null ? current.editedAt : bound.editedAt;
        if (seenAt != null && seenAt.longValue() >= editedAt) return null; // newer/same edit already in

        bound.text = newText;
        bound.edited = true;
        bound.editedAt = editedAt;
        bound.editHistory = history;
        if (current != null && current != bound) {
            current.text = newText;
            current.edited = true;
            current.editedAt = editedAt;
            current.editHistory = history;
        }
        localEditMarks.put(id, editedAt);
        if (current != null) notifyItemChanged(position, PAYLOAD_TEXT);
        return current != null ? current : bound;
        } finally {
            android.os.Trace.endSection();
        }
    }

    /** v1132: cheap main-thread pre-check — only a message this device edited recently can be a redundant echo. */
    public boolean hasLocalEditMark(@Nullable String id) {
        return id != null && !localEditMarks.isEmpty() && localEditMarks.containsKey(id);
    }

    /**
     * True when {@code incoming} (a Firebase onChildChanged snapshot) is just
     * the echo of an edit this device already applied via applyLocalEdit() and
     * already wrote to Room directly, AND carries nothing else new relative to
     * the row the adapter shows. The caller then skips queueRoomWrite() — the
     * row in Room is already identical. MUST be called BEFORE
     * applyRealtimeUpdate(incoming), which overwrites the adapter's copy.
     * Main thread only.
     */
    public boolean isRedundantEditEcho(@Nullable Message incoming) {
        if (incoming == null || localEditMarks.isEmpty()) return false;
        final String id = incoming.messageId != null ? incoming.messageId : incoming.id;
        if (id == null || id.isEmpty() || incoming.editedAt == null) return false;
        final Long mark = localEditMarks.get(id);
        if (mark == null || mark.longValue() != incoming.editedAt.longValue()) return false;
        final int position = findMessagePositionById(id);
        if (position == RecyclerView.NO_POSITION) return false;
        final Message cur = peek(position);
        if (cur == null || !messageHasId(cur, id)) return false;
        final boolean thumbSame = java.util.Objects.equals(cur.thumbnailUrl, incoming.thumbnailUrl)
                || ((incoming.thumbnailUrl == null || incoming.thumbnailUrl.isEmpty())
                        && cur.thumbnailUrl != null && cur.thumbnailUrl.startsWith("file://"));
        return java.util.Objects.equals(cur.text, incoming.text)
                && java.util.Objects.equals(cur.type, incoming.type)
                && java.util.Objects.equals(cur.mediaUrl, incoming.mediaUrl)
                && thumbSame
                && java.util.Objects.equals(cur.caption, incoming.caption)
                && java.util.Objects.equals(cur.deleted, incoming.deleted)
                && java.util.Objects.equals(cur.edited, incoming.edited)
                && java.util.Objects.equals(cur.editedAt, incoming.editedAt)
                && java.util.Objects.equals(cur.status, incoming.status)
                && java.util.Objects.equals(cur.deliveredAt, incoming.deliveredAt)
                && java.util.Objects.equals(cur.readAt, incoming.readAt)
                && sameReactionMaps(cur.reactions, incoming.reactions)
                && java.util.Objects.equals(cur.readBy, incoming.readBy)
                && java.util.Objects.equals(cur.deliveredBy, incoming.deliveredBy)
                && (incoming.viewOnceState == null
                        || java.util.Objects.equals(cur.viewOnceState, incoming.viewOnceState))
                && (incoming.openedAt == null
                        || java.util.Objects.equals(cur.openedAt, incoming.openedAt));
    }

    /**
     * v1133: true when {@code incoming} (a group onChildChanged snapshot) differs from the row this adapter
     * currently shows ONLY in receipts (deliveredBy / readBy / status / deliveredAt / readAt). The caller can then
     * persist just those columns (MessageDao#updateGroupReceipts) instead of building + merging a full entity.
     * Deliberately conservative: any content / reaction / poll / pin / edit / media difference, an unloaded row, or
     * a multi-media payload returns false so the normal full-upsert path runs. MUST be called BEFORE
     * applyRealtimeUpdate(incoming), which overwrites the adapter's copy. Main thread only.
     */
    public boolean isReceiptOnlyChange(@Nullable Message incoming) {
        if (incoming == null) return false;
        final String id = incoming.messageId != null ? incoming.messageId : incoming.id;
        if (id == null || id.isEmpty()) return false;
        if (incoming.mediaItems != null) return false;
        final int position = findMessagePositionById(id);
        if (position == RecyclerView.NO_POSITION) return false;
        final Message cur = peek(position);
        if (cur == null || !messageHasId(cur, id)) return false;
        final boolean thumbSame = java.util.Objects.equals(cur.thumbnailUrl, incoming.thumbnailUrl)
                || ((incoming.thumbnailUrl == null || incoming.thumbnailUrl.isEmpty())
                        && cur.thumbnailUrl != null && cur.thumbnailUrl.startsWith("file://"));
        return java.util.Objects.equals(cur.text, incoming.text)
                && java.util.Objects.equals(cur.type, incoming.type)
                && java.util.Objects.equals(cur.mediaUrl, incoming.mediaUrl)
                && thumbSame
                && java.util.Objects.equals(cur.caption, incoming.caption)
                && java.util.Objects.equals(cur.deleted, incoming.deleted)
                && java.util.Objects.equals(cur.edited, incoming.edited)
                && java.util.Objects.equals(cur.editedAt, incoming.editedAt)
                && sameReactionMaps(cur.reactions, incoming.reactions)
                && java.util.Objects.equals(cur.pinned, incoming.pinned)
                && java.util.Objects.equals(cur.expiresAt, incoming.expiresAt)
                && java.util.Objects.equals(cur.pollOptions, incoming.pollOptions)
                && java.util.Objects.equals(cur.pollVotes, incoming.pollVotes)
                && java.util.Objects.equals(cur.pollClosed, incoming.pollClosed)
                && java.util.Objects.equals(cur.senderName, incoming.senderName)
                && java.util.Objects.equals(cur.senderPhoto, incoming.senderPhoto)
                && (incoming.viewOnceState == null
                        || java.util.Objects.equals(cur.viewOnceState, incoming.viewOnceState))
                && (incoming.openedAt == null
                        || java.util.Objects.equals(cur.openedAt, incoming.openedAt));
    }

    /**
     * Applies a realtime update to an already loaded row without invalidating
     * the whole keyset PagingSource. Firebase sends the complete message node
     * for status/reaction/read-receipt changes, but those changes do not need a
     * new page or a full bubble bind. New/unknown ids return false so the
     * caller can request one structural Paging refresh.
     */
    public boolean applyRealtimeUpdate(@Nullable Message incoming) {
        if (incoming == null) return false;
        String incomingId = incoming.messageId != null
                ? incoming.messageId : incoming.id;
        if (incomingId == null || incomingId.isEmpty()) return false;
        int position = findMessagePositionById(incomingId);
        if (position == RecyclerView.NO_POSITION) return false;
        Message current = getItem(position);
        if (current == null || !messageHasId(current, incomingId)) return false;

        // v873: keep the sender's local file:// video poster when the server echo
        // (which never carries it) has none.
        final String effThumbUrl =
                ((incoming.thumbnailUrl == null || incoming.thumbnailUrl.isEmpty())
                        && current.thumbnailUrl != null && current.thumbnailUrl.startsWith("file://"))
                        ? current.thumbnailUrl : incoming.thumbnailUrl;
        boolean contentChanged =
                !java.util.Objects.equals(current.text, incoming.text)
                || !java.util.Objects.equals(current.type, incoming.type)
                || !java.util.Objects.equals(current.mediaUrl, incoming.mediaUrl)
                || !java.util.Objects.equals(current.thumbnailUrl, effThumbUrl)
                || !java.util.Objects.equals(current.caption, incoming.caption)
                || !java.util.Objects.equals(current.deleted, incoming.deleted)
                || !java.util.Objects.equals(current.viewOnceState, incoming.viewOnceState)
                || !java.util.Objects.equals(current.openedAt, incoming.openedAt)
                || !java.util.Objects.equals(current.edited, incoming.edited)
                || !java.util.Objects.equals(current.editedAt, incoming.editedAt);
        // Only text/edited/editedAt differ (everything else in the content set
        // is identical) AND it's a plain canvas text bubble -> FLAG_TEXT
        // text-only rebind instead of a full notifyItemChanged(position).
        final boolean textOnlyChange = contentChanged
                && java.util.Objects.equals(current.type, incoming.type)
                && java.util.Objects.equals(current.mediaUrl, incoming.mediaUrl)
                && java.util.Objects.equals(current.thumbnailUrl, effThumbUrl)
                && java.util.Objects.equals(current.caption, incoming.caption)
                && java.util.Objects.equals(current.deleted, incoming.deleted)
                && java.util.Objects.equals(current.viewOnceState, incoming.viewOnceState)
                && java.util.Objects.equals(current.openedAt, incoming.openedAt)
                && isPlainTextBody(incoming);
        final int oldViewType = viewTypeOf(current);
        boolean statusChanged =
                !java.util.Objects.equals(current.status, incoming.status)
                || !java.util.Objects.equals(current.deliveredAt, incoming.deliveredAt)
                || !java.util.Objects.equals(current.readAt, incoming.readAt);
        boolean reactionsChanged = !sameReactionMaps(current.reactions, incoming.reactions);
        boolean readByChanged = !java.util.Objects.equals(current.readBy, incoming.readBy)
                || !java.util.Objects.equals(current.deliveredBy, incoming.deliveredBy);

        // Mutate the object PagingData already exposes. PagingDataAdapter's
        // differ cannot be replaced from here, but a targeted notify is safe
        // and avoids creating a second full Message model for every tick.
        //
        // PERF (ultra-advanced pass) CORRECTNESS NOTE: viewTypeOf()'s memoized
        // cachedAdapterViewType assumes a Message instance's type-relevant
        // fields never change in place — true everywhere EXCEPT here, the one
        // spot in the codebase that mutates an already-bound `current` object
        // instead of DiffUtil handing over a fresh one. `type` and `deleted`
        // both feed computeViewTypeOf(), so the cached slot MUST be reset
        // whenever this runs, or a deleted / retyped message would keep
        // rendering under its old (now-wrong) view type forever.
        current.cachedAdapterViewType = 0;
        current.chipKind = 0;
        current.nonGroupingMemo = 0;
        current.text = incoming.text;
        current.type = incoming.type;
        current.mediaUrl = incoming.mediaUrl;
        current.thumbnailUrl = effThumbUrl;
        current.caption = incoming.caption;
        current.deleted = incoming.deleted;
        if (incoming.viewOnceState != null) current.viewOnceState = incoming.viewOnceState;
        if (incoming.openedAt != null) current.openedAt = incoming.openedAt;
        current.edited = incoming.edited;
        current.editedAt = incoming.editedAt;
        current.status = incoming.status;
        current.deliveredAt = incoming.deliveredAt;
        current.readAt = incoming.readAt;
        current.reactions = incoming.reactions;
        current.readBy = incoming.readBy;
        current.deliveredBy = incoming.deliveredBy;
        // FIX: type/deleted may have flipped Canvas <-> legacy. A payload bind would keep the stale holder.
        final boolean viewTypeChanged = viewTypeOf(current) != oldViewType;
        // v443 → v1126: a view-type flip can change WHICH rows carry a strip (chain shifts) → global bump.
        // A readBy-only change stales just this row + the strip row above it. Nothing else → memos stay.
        if (viewTypeChanged) bumpSeenByEpoch();
        else if (readByChanged && isGroup) invalidateSeenByRows(position);

        if ((contentChanged && !textOnlyChange) || viewTypeChanged) {
            notifyItemChanged(position);
        } else {
            int flags = 0;
            if (textOnlyChange) flags |= FLAG_TEXT;
            if (statusChanged) flags |= FLAG_STATUS;
            if (reactionsChanged) flags |= FLAG_REACTIONS;
            if (readByChanged) notifyItemChanged(position, PAYLOAD_READ_BY);
            if (flags != 0) notifyItemChanged(position, flags);
        }
        // The own row above shows only readers who have NOT read this one —
        // a receipt change here can move a face between the two strips.
        if (readByChanged && isGroup) refreshSeenByOwnRowAbove(position - 1);
        return true;
    }

    /**
     * Midnight / timezone change: re-binds only the VISIBLE date-separator rows (payload bind, so no
     * change animation) so "Today"/"Yesterday" re-resolve. Off-screen rows resolve when they bind.
     */
    public void refreshVisibleDateRows(@NonNull RecyclerView rv) {
        final RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (!(lm instanceof androidx.recyclerview.widget.LinearLayoutManager)) return;
        final androidx.recyclerview.widget.LinearLayoutManager llm =
                (androidx.recyclerview.widget.LinearLayoutManager) lm;
        final int first = llm.findFirstVisibleItemPosition();
        final int last = llm.findLastVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return;
        for (int i = first; i <= last; i++) {
            final Message m = peek(i);
            if (m != null && m.chipKind == 2) notifyItemChanged(i, Boolean.TRUE);
        }
    }

    /**
     * Chip rows (TYPE_DATE_SEPARATOR holders): date separator, security event, unread divider, system.
     * Dispatches on the memoized int {@link Message#chipKind} instead of a string-equals chain.
     * Date rows resolve "Today"/"Yesterday" here (bind time), so the label is never stale.
     */
    private void bindChipRow(@NonNull VH h, @NonNull Message m, int position) {
        final com.callx.app.conversation.canvas.DateSeparatorCanvasView dv = h.dateSeparatorView;
        switch (m.chipKind) {
            case 2: // date_separator
                dv.setTag(null);   // v1332: a late avatar callback from this holder's previous system row must not land here
                dv.setLabel(PagingDateLabels.displayLabel(m));
                dv.setShowRules(true);
                dv.setAvatar(null);
                return;
            case 3: // security_event
                dv.setTag(null);
                dv.bindEvent(m.text, null, chipGapTop(position), chipGapBottom(position));
                return;
            case 1: { // unread_divider
                unreadDividerBound = true;
                if (unreadDividerLabel == null) {
                    int n = Math.max(1, unreadDividerCount);
                    unreadDividerLabel = h.itemView.getResources()
                            .getQuantityString(R.plurals.chat_unread_divider, n,
                                    java.text.NumberFormat.getInstance().format(n));
                }
                dv.setTag(null);
                dv.setLabel(unreadDividerLabel);
                dv.setShowRules(true);
                dv.setAvatar(null);
                return;
            }
            default: { // 4 = system (join/leave/admin/...), same chip with optional member avatar
                // v1332 zero-overhead avatar path: URL resolved ONCE (memoized), sync hot/L2 peek, and the whole row
                // (label + avatar + gaps) lands in ONE bindEvent() invalidation. The hit path (the scroll case, warmed by
                // the eventPhoto prefetch) allocates nothing; only a cold miss builds a callback + goes async.
                final boolean gt = chipGapTop(position), gb = chipGapBottom(position);
                final String photo = (m.eventUid != null && !m.eventUid.isEmpty()) ? m.eventPhoto : null;
                final android.content.Context ctx = h.itemView.getContext();
                final String url = (photo != null && !photo.isEmpty())
                        ? com.callx.app.cache.ChatAvatarBinder.inlineUrl(ctx, photo) : null;
                if (url == null) {
                    dv.setTag(null);
                    dv.bindEvent(m.text, null, gt, gb);
                    return;
                }
                final android.graphics.Bitmap l2 = com.callx.app.cache.ChatAvatarBinder.peekResolved(ctx, url);
                if (l2 != null) {
                    dv.setTag(null);   // invalidates any older in-flight load for this recycled holder
                    dv.bindEvent(m.text, l2, gt, gb);
                    return;
                }
                dv.bindEvent(m.text, null, gt, gb);   // clears any stale bitmap from a recycled holder
                final String expectedTag = m.messageId != null ? m.messageId : m.eventUid;   // no per-bind String concat
                dv.setTag(expectedTag);
                com.callx.app.cache.ChatAvatarBinder.bindResolved(ctx, url, resource -> {
                    if (!expectedTag.equals(dv.getTag())) return; // recycled/rebound since this fetch started
                    dv.setAvatar(resource);
                });
            }
        }
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        final long _t = System.nanoTime();
        onBindViewHolderFullInner(h, position);
        final long _dt = System.nanoTime() - _t;
        com.callx.app.debug.OpenPerfLog.acc("adapter.bind(full)", _dt);
        if (com.callx.app.debug.BubblePerfStats.on) com.callx.app.debug.BubblePerfStats.bind(_dt);
    }

    private void onBindViewHolderFullInner(@NonNull VH h, int position) {
        // TraceSectionMetric("Msg#bind") -- full bind cost per message row.
        // Target: median < 2ms, P99 < 8ms.
        android.os.Trace.beginSection("Msg#bind");
        try {
        h.colorEpoch = com.callx.app.utils.BubbleColorStore.sEpoch;   // v930: holder is current for this theme epoch
        h.insetEpoch = com.callx.app.utils.BubbleColorStore.sInsetEpoch;   // v1428
        final long _sp = com.callx.app.debug.BubblePerfStats.t();
        Message m = getItem(position);
        if (m == null) {
            // Placeholder — show shimmer or empty
            if (h.tvMessage != null) h.tvMessage.setVisibility(View.GONE);
            return;
        }

        // A full rebind can happen without RecyclerView calling
        // onViewRecycled() first (for example after a realtime content
        // update). Cancel every reusable bitmap slot here as well, so an old
        // request cannot keep decoding while this holder is rebound.
        // v829: plain-text holders never create Glide targets -> skip glide(ctx) + the slot loop entirely.
        if (h.hasAnyBitmapTarget()) {
            final com.bumptech.glide.RequestManager gm = glide(h.itemView.getContext());
            h.cancelReusableBitmapTargets(gm);
            if (h.imageBindTarget != null) gm.clear(h.imageBindTarget);
            if (h.linkPreviewTarget != null) gm.clear(h.linkPreviewTarget);
        }

        // Date separators are never looked up by id -> skip the position-index map read/write for them.
        if (m.sepDayKey == Long.MIN_VALUE) indexMessagePosition(position, m);
        
        // Store reference for height caching on recycle
        h.boundMessage = m;

        // PERF: chip rows (date separator / security / unread divider / system) take a dedicated
        // fast path keyed by the memoized int kind: no bitmap-target scan, no send-anim check,
        // no listener check, no string-equals chain. These holders are lean (no bubble views).
        if (h.dateSeparatorView != null) {
            viewTypeOf(m); // memoizes m.chipKind (field read after the first call)
            bindChipRow(h, m, position);
            return;
        }

        // PERF ADV: cross-adapter pool sharing safety net.
        // createBubbleClickListener() closes over THIS adapter instance
        // (multiSelectMode, selectedMessageIds, actionListener, chatId —
        // all instance fields) and is normally set ONCE at
        // onCreateViewHolder time, never touched again on ordinary binds —
        // that's the whole point of the fix documented there. That's safe
        // as long as a VH only ever gets bound by the SAME adapter that
        // created it.
        // Now that the RecycledViewPool itself is a static/shared instance
        // (see getSharedCanvasPool()) so a freshly-opened chat can reuse
        // another chat's already-warm Canvas ViewHolders instead of paying
        // the ~30-Paint-field allocation again, a VH can arrive here having
        // been created (and last listener-bound) by a DIFFERENT
        // MessagePagingAdapter — a different, possibly-finished
        // ChatActivity. onViewRecycled() already nulls the listener out
        // before a holder goes back into the pool (breaks the reference so
        // the old Activity isn't leaked), so canvasListenerOwner != this
        // is exactly "this holder's listener is missing or stale" — cheap
        // to check, and only ever pays the small re-create cost on that
        // first cross-chat bind, never on ordinary same-chat scrolling.
        if (h.canvasView != null && h.canvasListenerOwner != this) {
            h.canvasView.setOnBubbleClickListener(createBubbleClickListener(h));
            h.canvasListenerOwner = this;
        }

        // TELEGRAM-STYLE SEND ANIMATION — one-shot spring rise+fade, only
        // for the bubble we just sent (see markMessageForSendAnimation /
        // playSendInAnimation). Every other bind takes the cheap reset path
        // so a recycled holder can never bleed a stray transform onto
        // unrelated content (see resetSendAnimState).
        if (m.id != null && m.id.equals(pendingSendAnimMessageId)) {
            pendingSendAnimMessageId = null; // consume once
            playSendInAnimation(h);
        } else {
            resetSendAnimState(h);
        }
        
        // v824: the old row-height pin (messagHeightCache -> lp.height) was removed: it forced EXACTLY
        // measures with a stale height (edit/reaction/expand/font-scale) and was never reset to WRAP_CONTENT.
        // ── CANVAS PATH — text/media/contact/location/poll/view-once/
        // seen-system-rows etc. all render through MessageBubbleCanvasView
        // now; checked before any of the legacy per-type branches below so
        // getItemViewType's TYPE_CANVAS_SENT/RECEIVED routing actually
        // takes effect for them (status_seen/reel_seen/view_once included).
        if (h.canvasView != null) {
            com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_PRE, _sp);
            final long _t1 = com.callx.app.debug.BubblePerfStats.t();
            applyGroupedSpacing(h, position, m);
            com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_SPACING, _t1);
            final long _t2 = com.callx.app.debug.BubblePerfStats.t();
            bindCanvasMessage(h, m, position);
            com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_CANVAS, _t2);
            return;
        }
        // ── STATUS SEEN BUBBLE — special system event row (legacy fallback,
        // unreachable now that getItemViewType() routes these to Canvas) ──
        if ("status_seen".equals(m.type)) {
            String statusOwnerUid = (m.statusOwnerUid != null && !m.statusOwnerUid.isEmpty())
                    ? m.statusOwnerUid : m.senderId;
            if (!currentUid.equals(statusOwnerUid)) return; // hidden for the viewer side
            bindStatusSeenBubble(h, m);
            return;
        }
        // ── REEL SEEN BUBBLE — special system event row (legacy fallback,
        // unreachable now that getItemViewType() routes these to Canvas) ──
        if ("reel_seen".equals(m.type)) {
            if (!currentUid.equals(m.reelOwnerUid)) return; // hidden for the viewer side
            bindReelSeenBubble(h, m);
            return;
        }
        // ── CALL ENTRY BUBBLE — system call log row in chat ──────────────────
        if ("call_entry".equals(m.type)) {
            bindCallEntryBubble(h, m);
            return;
        }
        // v1372: legacy XML view-once fallback removed — getItemViewType() always routes view-once to Canvas.
        bindMessage(h, m, position);
        // Update "Seen by" strip for sent group messages
        bindSeenByStrip(h, m, position);
        } finally {
            android.os.Trace.endSection();
        }
    }

    // ──────────────────────────────────────────────────────────────
    // CALL ENTRY BUBBLE — centered system call log row in chat.
    // Layout: item_call_entry_bubble.xml
    //   tv_call_entry_icon  — emoji (📞 audio, 📹 video)
    //   tv_call_entry_label — e.g. "Audio call • 2:30" or "Missed video call"
    //   tv_call_entry_time  — formatted timestamp (hh:mm a)
    // No long-press / reactions — it's a system event.
    // ──────────────────────────────────────────────────────────────
    private void bindCallEntryBubble(@NonNull VH h, @NonNull Message m) {
        android.widget.TextView tvIcon  = h.tvCallEntryIcon;
        android.widget.TextView tvLabel = h.tvCallEntryLabel;
        android.widget.TextView tvTime  = h.tvCallEntryTime;
        android.view.View llRoot = h.llCallEntryRoot;
        android.view.View llPill = h.llCallEntryPill;

        boolean isVideoCall = "video".equals(m.fileName);
        boolean isMissed    = "missed".equals(m.text);
        boolean iAmCaller   = currentUid != null && currentUid.equals(m.senderId);

        // Align bubble to the caller's side — right if I called, left if they called.
        if (llRoot instanceof android.widget.LinearLayout) {
            ((android.widget.LinearLayout) llRoot).setGravity(
                    iAmCaller ? android.view.Gravity.END : android.view.Gravity.START);
        }
        if (llPill != null) {
            android.widget.LinearLayout.LayoutParams lp =
                    (android.widget.LinearLayout.LayoutParams) llPill.getLayoutParams();
            lp.gravity = iAmCaller ? android.view.Gravity.END : android.view.Gravity.START;
            llPill.setLayoutParams(lp);
        }

        // Icon
        if (tvIcon != null) tvIcon.setText(isVideoCall ? "📹" : "📞");

        // Label text
        String label;
        if (isMissed) {
            if (iAmCaller) {
                label = isVideoCall ? "No answer (video)" : "No answer";
            } else {
                label = isVideoCall ? "Missed video call" : "Missed call";
            }
            if (tvLabel != null) tvLabel.setTextColor(android.graphics.Color.parseColor("#FF5555"));
        } else {
            // Call was connected — show duration
            String durStr = "";
            if (m.duration != null && m.duration > 0) {
                durStr = " • " + formatVoiceDuration(m.duration);
            }
            if (iAmCaller) {
                label = isVideoCall ? ("Video call" + durStr) : ("Audio call" + durStr);
            } else {
                label = isVideoCall ? ("Incoming video call" + durStr) : ("Incoming call" + durStr);
            }
            if (tvLabel != null) tvLabel.setTextColor(0xFFFFFFFF);
        }
        if (tvLabel != null) tvLabel.setText(label);

        // Time
        if (tvTime != null && m.timestamp != null && m.timestamp > 0) {
            tvTime.setText(formatTime(m.timestamp));
        }
    }

    // ──────────────────────────────────────────────────────────────
    // STATUS SEEN BUBBLE — "👁 Seen your status" system event row.
    // Layout: item_status_seen_bubble.xml
    //   • iv_status_seen_avatar  → circular avatar (Glide)
    //   • fl_status_seen_thumb   → thumbnail container (visible for image/video statuses)
    //   • iv_status_seen_thumb   → status thumbnail (tappable → StatusViewerActivity)
    //   • iv_status_seen_eye     → eye overlay icon on thumbnail
    //   • tv_status_seen_label   → "Seen your status" (set in XML)
    //   • tv_status_seen_name    → sender name (group only)
    //   • tv_status_seen_time    → formatted timestamp
    // No long-press / reactions / reply — it's a system event.
    // ──────────────────────────────────────────────────────────────
    private void bindStatusSeenBubble(@NonNull VH h, @NonNull Message m) {
        Context ctx = h.itemView.getContext();

        // Avatar
        de.hdodenhof.circleimageview.CircleImageView ivAvatar = h.ivStatusSeenAvatar;
        if (ivAvatar != null) {
            // FIX (avatar-optimization — reuse core pipeline): was a flat,
            // un-tiered Glide load into the shared AVATAR_BITMAP_CACHE with
            // a hardcoded 96×96 override — now routed through
            // ChatAvatarBinder.bind() at SEEN_AVATAR_TIER (36dp, matches
            // the canvas seen-bubble fix above), so this shares
            // ChatAvatarL2Cache/L3 + CDN analytics with every other chat
            // avatar surface instead of its own private pool.
            String photo = m.senderPhoto != null ? m.senderPhoto : "";
            com.callx.app.cache.ChatAvatarBinder.bind(ctx, ivAvatar, photo, 0L,
                    R.drawable.ic_person, SEEN_AVATAR_TIER);
        }

        // Status thumbnail
        android.view.View flThumb = h.flStatusSeenThumb;
        android.widget.ImageView ivThumb = h.ivStatusSeenThumb;
        android.widget.ImageView ivEye   = h.ivStatusSeenEye;
        if (ivThumb != null && flThumb != null) {
            String thumbB64 = m.statusThumbBase64;
            String thumb = m.statusThumbUrl != null ? m.statusThumbUrl : "";
            if (thumbB64 != null && !thumbB64.isEmpty()) {
                // WhatsApp-level: this bubble carries its own copy of the
                // thumbnail (embedded at write time — see
                // StatusSeenTracker#doWriteSeenBubble via ThumbnailEmbedder),
                // so it renders straight from local bytes: no network call,
                // unaffected by the original status later expiring or being
                // deleted. Same in-memory pool as the URL path so repeat
                // rebinds don't re-decode the same JPEG.
                flThumb.setVisibility(View.VISIBLE);
                if (ivEye != null) ivEye.setVisibility(View.VISIBLE);
                // PERF: decode at the real 120×80dp display size (seenThumbPxW/H,
                // same fix already applied to the canvas-based bindSeenBubble()
                // path) instead of a hardcoded 240×240 square — that was
                // 2x-oversized on width and ~3x-oversized on height.
                final int seenThumbPxW = seenThumbPxW(ctx);
                final int seenThumbPxH = seenThumbPxH(ctx);
                String b64PoolKey = poolKey("b64:" + thumbB64.hashCode(), seenThumbPxW, seenThumbPxH);
                ivThumb.setImageResource(R.drawable.bg_skeleton_rect);
                decodeB64ThumbAsync(thumbB64, b64PoolKey, SEEN_THUMB_BITMAP_CACHE, decoded -> {
                    if (h.getBindingAdapterPosition() == RecyclerView.NO_POSITION) return;
                    if (decoded != null) {
                        ivThumb.setImageBitmap(decoded);
                    } else {
                        ivThumb.setImageResource(R.drawable.bg_skeleton_rect);
                    }
                });
            } else if (!thumb.isEmpty()) {
                flThumb.setVisibility(View.VISIBLE);
                if (ivEye != null) ivEye.setVisibility(View.VISIBLE);
                // PERF: same density-aware sizing as the b64 branch above.
                final int seenThumbPxW = seenThumbPxW(ctx);
                final int seenThumbPxH = seenThumbPxH(ctx);
                // Same fix as the avatar above — sync seen-thumb pool
                // check before falling back to an async load.
                android.graphics.Bitmap statusThumbHit = SEEN_THUMB_BITMAP_CACHE.get(poolKey(thumb, seenThumbPxW, seenThumbPxH));
                if (statusThumbHit != null && !statusThumbHit.isRecycled()) {
                    dashboardRecordHit(ctx, thumb);
                    ivThumb.setImageBitmap(statusThumbHit);
                } else {
                    ivThumb.setImageResource(R.drawable.bg_skeleton_rect);
                    glide(ctx).asBitmap()
                        .load(thumb)
                        .apply(THUMB_RGB565)
                        .override(seenThumbPxW, seenThumbPxH)
                        .centerCrop()
                        .listener(com.callx.app.cache.CacheDashboardStats.glideListener(
                                ctx, thumb))
                        .into(h.prepareBitmapTarget(glide(ctx), TARGET_STATUS_SEEN,
                                new BitmapReadyCallback() {
                            @Override public void onReady(@NonNull Bitmap resource) {
                                putBitmapSafely(SEEN_THUMB_BITMAP_CACHE, poolKey(thumb, seenThumbPxW, seenThumbPxH), resource);
                                dashboardRecordDecoded(ctx, thumb, resource);
                                if (h.getBindingAdapterPosition() == RecyclerView.NO_POSITION) return;
                                ivThumb.setImageBitmap(resource);
                            }
                        }, null));
                }
            } else {
                flThumb.setVisibility(View.GONE);
                if (ivEye != null) ivEye.setVisibility(View.GONE);
            }
        }

        // Click on whole bubble or thumbnail → open StatusViewerActivity
        final String ownerUid  = (m.statusOwnerUid != null && !m.statusOwnerUid.isEmpty())
                                 ? m.statusOwnerUid : m.senderId;
        final String ownerName = m.statusOwnerName != null ? m.statusOwnerName
                                 : (m.senderName != null ? m.senderName : "");
        android.view.View.OnClickListener openStatus = v -> {
            if (ownerUid == null || ownerUid.isEmpty()) return;
            android.content.Intent intent = new android.content.Intent(
                    com.callx.app.utils.Constants.ACTION_OPEN_STATUS);
            intent.putExtra("ownerUid",  ownerUid);
            intent.putExtra("ownerName", ownerName);
            intent.setPackage(ctx.getPackageName());
            try { ctx.startActivity(intent); }
            catch (android.content.ActivityNotFoundException e) {
                android.widget.Toast.makeText(ctx, "Status viewer not available",
                        android.widget.Toast.LENGTH_SHORT).show();
            }
        };
        h.itemView.setOnClickListener(openStatus);
        if (flThumb != null) flThumb.setOnClickListener(openStatus);

        // Sender name (shown in group chat only)
        android.widget.TextView tvName = h.tvStatusSeenName;
        if (tvName != null) {
            if (isGroup && m.senderName != null && !m.senderName.isEmpty()) {
                tvName.setText(m.senderName);
                tvName.setVisibility(View.VISIBLE);
            } else {
                tvName.setVisibility(View.GONE);
            }
        }

        // Time
        android.widget.TextView tvTime = h.tvStatusSeenTime;
        if (tvTime != null && m.timestamp != null && m.timestamp > 0) {
            tvTime.setText(formatTime(m.timestamp));
        }
    }

    // ──────────────────────────────────────────────────────────────
    // REEL SEEN BUBBLE — "🎬 Watched your reel" system event row.
    // Layout: item_reel_seen_bubble.xml
    //   • iv_reel_seen_avatar   → circular avatar (Glide)
    //   • fl_reel_seen_thumb    → FrameLayout container (tappable → opens reel)
    //   • iv_reel_seen_thumb    → reel thumbnail
    //   • iv_reel_seen_play     → play icon overlay on thumbnail
    //   • tv_reel_seen_label    → "Watched your reel" (set in XML)
    //   • tv_reel_seen_name     → sender name (group only)
    //   • tv_reel_seen_time     → formatted timestamp
    // No long-press / reactions / reply — system event.
    // ──────────────────────────────────────────────────────────────
    private void bindReelSeenBubble(@NonNull VH h, @NonNull Message m) {
        Context ctx = h.itemView.getContext();

        // Avatar
        de.hdodenhof.circleimageview.CircleImageView ivAvatar = h.ivReelSeenAvatar;
        if (ivAvatar != null) {
            // FIX (avatar-optimization — reuse core pipeline): same fix as
            // bindStatusSeenBubble above — routed through
            // ChatAvatarBinder.bind() at SEEN_AVATAR_TIER instead of a flat
            // 96×96 load into the private AVATAR_BITMAP_CACHE.
            String photo = m.senderPhoto != null ? m.senderPhoto : "";
            com.callx.app.cache.ChatAvatarBinder.bind(ctx, ivAvatar, photo, 0L,
                    R.drawable.ic_person, SEEN_AVATAR_TIER);
        }

        // Click handler — reelId se reel kholo (thumb ho ya na ho, always kaam kare)
        final String reelId = m.reelId;
        android.view.View.OnClickListener openReel = v -> {
            if (reelId == null || reelId.isEmpty()) return;
            android.content.Intent intent = new android.content.Intent(
                    com.callx.app.utils.Constants.ACTION_OPEN_REEL);
            intent.putExtra("reelId", reelId);
            intent.setPackage(ctx.getPackageName());
            ctx.startActivity(intent);
        };

        // Reel thumbnail + play icon
        android.view.View flThumb = h.flReelSeenThumb;
        android.widget.ImageView ivThumb = h.ivReelSeenThumb;
        android.widget.ImageView ivPlay  = h.ivReelSeenPlay;
        if (ivThumb != null) {
            String thumbB64 = m.reelThumbBase64;
            String thumb = m.reelThumbUrl != null ? m.reelThumbUrl : "";
            if (thumbB64 != null && !thumbB64.isEmpty()) {
                // WhatsApp-level: this bubble carries its own copy of the
                // thumbnail (embedded at write time — see
                // ReelSeenTracker#doWriteNew/updateExistingBubble via
                // ThumbnailEmbedder), so it renders straight from local
                // bytes: no network call, unaffected by the reel later
                // expiring or being deleted. Same in-memory pool as the URL
                // path so repeat rebinds don't re-decode the same JPEG.
                ivThumb.setVisibility(android.view.View.VISIBLE);
                if (ivPlay != null) ivPlay.setVisibility(android.view.View.VISIBLE);
                // PERF: decode at the real 120×80dp display size (seenThumbPxW/H,
                // same fix already applied to the canvas-based bindSeenBubble()
                // path) instead of a hardcoded 240×240 square.
                final int seenThumbPxW = seenThumbPxW(ctx);
                final int seenThumbPxH = seenThumbPxH(ctx);
                String b64PoolKey = poolKey("b64:" + thumbB64.hashCode(), seenThumbPxW, seenThumbPxH);
                ivThumb.setImageResource(R.drawable.bg_skeleton_rect);
                decodeB64ThumbAsync(thumbB64, b64PoolKey, SEEN_THUMB_BITMAP_CACHE, decoded -> {
                    if (h.getBindingAdapterPosition() == RecyclerView.NO_POSITION) return;
                    if (decoded != null) {
                        ivThumb.setImageBitmap(decoded);
                    } else {
                        ivThumb.setImageResource(R.drawable.bg_skeleton_rect);
                    }
                });
            } else if (!thumb.isEmpty()) {
                ivThumb.setVisibility(android.view.View.VISIBLE);
                if (ivPlay != null) ivPlay.setVisibility(android.view.View.VISIBLE);
                // PERF: same density-aware sizing as the b64 branch above.
                final int seenThumbPxW = seenThumbPxW(ctx);
                final int seenThumbPxH = seenThumbPxH(ctx);
                // Same fix — sync seen-thumb pool check before an
                // async load, same as the status-seen thumb above.
                android.graphics.Bitmap reelSeenThumbHit = SEEN_THUMB_BITMAP_CACHE.get(poolKey(thumb, seenThumbPxW, seenThumbPxH));
                if (reelSeenThumbHit != null && !reelSeenThumbHit.isRecycled()) {
                    ivThumb.setImageBitmap(reelSeenThumbHit);
                } else {
                    ivThumb.setImageResource(R.drawable.bg_skeleton_rect);
                    glide(ctx).asBitmap()
                        .load(thumb)
                        .apply(THUMB_RGB565)
                        .override(seenThumbPxW, seenThumbPxH)
                        .centerCrop()
                        .into(h.prepareBitmapTarget(glide(ctx), TARGET_REEL_SEEN,
                                new BitmapReadyCallback() {
                            @Override public void onReady(@NonNull Bitmap resource) {
                                putBitmapSafely(SEEN_THUMB_BITMAP_CACHE, poolKey(thumb, seenThumbPxW, seenThumbPxH), resource);
                                if (h.getBindingAdapterPosition() == RecyclerView.NO_POSITION) return;
                                ivThumb.setImageBitmap(resource);
                            }
                        }, null));
                }
            } else {
                ivThumb.setVisibility(android.view.View.GONE);
                if (ivPlay != null) ivPlay.setVisibility(android.view.View.GONE);
            }
        }
        // Click on FrameLayout container, play icon, AND whole item
        if (flThumb != null) flThumb.setOnClickListener(openReel);
        if (ivPlay  != null) ivPlay.setOnClickListener(openReel);
        h.itemView.setOnClickListener(openReel);

        // Sender name (group only)
        android.widget.TextView tvName = h.tvReelSeenName;
        if (tvName != null) {
            if (isGroup && m.senderName != null && !m.senderName.isEmpty()) {
                tvName.setText(m.senderName);
                tvName.setVisibility(android.view.View.VISIBLE);
            } else {
                tvName.setVisibility(android.view.View.GONE);
            }
        }

        // Time
        android.widget.TextView tvTime = h.tvReelSeenTime;
        if (tvTime != null && m.timestamp != null && m.timestamp > 0) {
            tvTime.setText(formatTime(m.timestamp));
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Core bind logic (mirrors MessageAdapter)
    // ──────────────────────────────────────────────────────────────
    // ──────────────────────────────────────────────────────────────
    // Date separator helper — returns "Today", "Yesterday", or "3 Jan 2025"
    // PERF: result is cached per midnight-truncated timestamp so Calendar
    // isn't allocated on every row during a scroll.
    // ──────────────────────────────────────────────────────────────
    private String formatDateLabel(long timestamp) {
        long dayKey = (timestamp / 86_400_000L) * 86_400_000L;
        String cached = dateLabelCache.get(dayKey);
        if (cached != null) return cached;

        java.util.Calendar msgCal = java.util.Calendar.getInstance();
        msgCal.setTimeInMillis(timestamp);
        java.util.Calendar today = java.util.Calendar.getInstance();
        java.util.Calendar yesterday = java.util.Calendar.getInstance();
        yesterday.add(java.util.Calendar.DAY_OF_YEAR, -1);

        boolean isToday = msgCal.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR)
                && msgCal.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR);
        boolean isYesterday = msgCal.get(java.util.Calendar.YEAR) == yesterday.get(java.util.Calendar.YEAR)
                && msgCal.get(java.util.Calendar.DAY_OF_YEAR) == yesterday.get(java.util.Calendar.DAY_OF_YEAR);

        String label;
        if (isToday) {
            label = "Today";
        } else if (isYesterday) {
            label = "Yesterday";
        } else {
            boolean sameYear = msgCal.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR);
            reuseDate.setTime(timestamp);
            label = (sameYear ? dateLabelFmt : dateLabelOtherYearFmt)
                    .format(reuseDate);
        }
        // Don't cache "Today" / "Yesterday" — they become stale at midnight.
        // Cache only absolute date strings which never change.
        if (!label.equals("Today") && !label.equals("Yesterday")) {
            if (dateLabelCache.size() >= 64) dateLabelCache.clear();
            dateLabelCache.put(dayKey, label);
        }
        return label;
    }

    // PERF: isSameDay — cached by combined day-truncated key pair.
    // Avoids two Calendar.getInstance() + setTimeInMillis on every row.
    private boolean isSameDay(long ts1, long ts2) {
        long day1 = ts1 / 86_400_000L;
        long day2 = ts2 / 86_400_000L;
        if (day1 == day2) return true;          // fast path — same millisecond-day bucket
        long cacheKey = (day1 << 20) ^ day2;    // combine; collisions harmless (fallback to Calendar)
        Boolean hit = sameDayCache.get(cacheKey);
        if (hit != null) return hit;
        java.util.Calendar c1 = java.util.Calendar.getInstance();
        java.util.Calendar c2 = java.util.Calendar.getInstance();
        c1.setTimeInMillis(ts1);
        c2.setTimeInMillis(ts2);
        boolean same = c1.get(java.util.Calendar.YEAR) == c2.get(java.util.Calendar.YEAR)
                && c1.get(java.util.Calendar.DAY_OF_YEAR) == c2.get(java.util.Calendar.DAY_OF_YEAR);
        if (sameDayCache.size() >= 32) sameDayCache.clear();
        sameDayCache.put(cacheKey, same);
        return same;
    }

    /**
     * Binds a message to a MessageBubbleCanvasView holder (see
     * isCanvasEligible()). Covers plain-text messages, a sent single
     * image, or a sent/received multi-image/video group (all cells plain
     * image/video, no per-item captions) — optionally with a reply,
     * reactions, pinned/forwarded/broadcast labels, and (plain-text only)
     * a disappearing-message countdown. A deleted message always renders
     * as the plain-text placeholder regardless of its original type.
     * Every other shape is filtered out before a holder ever gets here.
     */
    /**
     * TELEGRAM-STYLE GROUPING: consecutive messages from the same sender
     * (with no date-separator/system row between them) sit close together
     * — only a conversation "turn" (sender change or a date boundary) gets
     * the full gap. Previously every bubble got a fixed 4dp/4dp margin
     * regardless of neighbors, which is the "every message is its own
     * pill, evenly spaced" look. Must run per-bind (not at view creation)
     * since grouping depends on the neighboring item, and recycled views
     * are rebound to a different position on every reuse.
     */
    private int spacingTightPx = -1, spacingFullPx = -1;

    private void applyGroupedSpacing(@NonNull VH h, int position, @NonNull Message m) {
        View v = h.canvasView;
        ViewGroup.LayoutParams raw = v.getLayoutParams();
        if (!(raw instanceof RecyclerView.LayoutParams)) return;
        RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) raw;

        // v1129: px values resolved once (was a Resources/DisplayMetrics lookup + 3 Math.round per bind).
        if (spacingTightPx < 0) {
            final float density = v.getContext().getResources().getDisplayMetrics().density;
            spacingTightPx = Math.round(1.5f * density); // within a group
            spacingFullPx  = Math.round(6f * density);   // between groups/turns
        }
        final int tightGap = spacingTightPx;
        final int fullGap  = spacingFullPx;
        final int bottomGap = spacingTightPx; // small fixed trailer (1.5dp); next item's topMargin does the real work

        boolean grouped = isGroupedWithPrevious(position, m);
        int newTop = grouped ? tightGap : fullGap;
        if (lp.topMargin != newTop || lp.bottomMargin != bottomGap) {
            lp.topMargin = newTop;
            lp.bottomMargin = bottomGap;
            // v866: a holder being bound for (re)attach has no parent yet; RecyclerView measures it with
            // these LayoutParams anyway, so skip setLayoutParams()'s requestLayout() in that case.
            if (v.getParent() != null) v.setLayoutParams(lp);
        }
    }

    /** True if `m` should visually group with the message immediately above it. */
    private boolean isGroupedWithPrevious(int position, @NonNull Message m) {
        if (m.senderId == null || isNonGroupingRow(m)) return false;
        if (position <= 0) return false;
        Message prev;
        // v866: peek(), not getItem(): getItem() fires a Paging load hint (loadAround) on every bind;
        // measured bind.spacing avg 561 us / 437 ms per 60 s. The row at `position` already hinted.
        try { prev = peek(position - 1); } catch (Exception e) { return false; }
        if (prev == null || prev.senderId == null || isNonGroupingRow(prev)) return false;
        return prev.senderId.equals(m.senderId);
    }

    /** Memoized on the Message (hot path: runs for every neighbor peek on every message bind). */
    static boolean isNonGroupingRow(@NonNull Message m) {
        byte memo = m.nonGroupingMemo;
        if (memo == 0) {
            memo = isNonGroupingType(m.type) ? (byte) 2 : (byte) 1;
            m.nonGroupingMemo = memo;
        }
        return memo == 2;
    }

    /** System/utility rows never group with their neighbors — always full gap. */
    private static boolean isNonGroupingType(String type) {
        return "date_separator".equals(type) || "security_event".equals(type)
                || "unread_divider".equals(type) || "status_seen".equals(type) || "reel_seen".equals(type)
                || "view_once".equals(type) || "system".equals(type);
    }

    /**
     * v807: the chat avatar sits on the SAME bubble as the bubble tail — the FIRST bubble of a
     * same-sender run (isBubbleRunHead). One rule, one neighbor (the PREVIOUS row), so tail and
     * avatar can never end up on different bubbles. Rows that draw no tail (seen/reel cards,
     * contact, location, call, view-once) never carry an avatar.
     *
     * Uses peek() (never getItem()) so no Paging load hints. DiffUtil never rebinds a row
     * when only its previous neighbor changed — see the AdapterDataObserver in the constructor
     * (refreshGroupSenderRow on the row BELOW each insert/remove).
     */
    private boolean isGroupAvatarRunTail(int position, @NonNull Message m) {
        return drawsTailCapableBubble(m) && isBubbleRunHead(position, m);
    }

    /**
     * WhatsApp-style name gating: the sender NAME is shown only on the FIRST
     * bubble of a run of consecutive messages from one sender (mirror image
     * of isGroupAvatarRunTail, which puts the avatar on the LAST). True when
     * the row at {@code position} starts a run: it's the oldest loaded row,
     * or the row above is a different sender / a system row (date
     * separator etc.) / a broadcast message / has no name of its own.
     *
     * Broadcast messages are handled by the caller (they always show their
     * name, since it carries the per-message 📢 badge) and also break a run
     * on either side, so a broadcast never hides — or hides under — a
     * neighbor's name.
     *
     * peek(), not getItem(): no Paging load hints. An unloaded row above
     * (null) counts as "head" — showing a name too often is harmless, and
     * when the older page later loads the observer re-evaluates this row.
     */
    // v1129: 1-entry memo — one bind asks this 2-3x for the same row (full bind, spacing, payload path).
    // Keyed by row identity AND the identity of the row above, plus an epoch bumped on every structural /
    // content change the adapter dispatches, so it can never return a stale neighbour answer.
    private int runHeadEpoch = 0;
    private int runHeadMemoEpoch = -1;
    private int runHeadMemoPos = -1;
    @Nullable private Message runHeadMemoMsg, runHeadMemoPrev;
    private boolean runHeadMemoResult;

    private boolean isGroupNameRunHead(int position, @NonNull Message m) {
        if (position <= 0) return true;
        Message prev = peek(position - 1);
        if (runHeadMemoEpoch == runHeadEpoch && runHeadMemoPos == position
                && runHeadMemoMsg == m && runHeadMemoPrev == prev) return runHeadMemoResult;
        final boolean r = computeGroupNameRunHead(m, prev);
        runHeadMemoEpoch = runHeadEpoch; runHeadMemoPos = position;
        runHeadMemoMsg = m; runHeadMemoPrev = prev; runHeadMemoResult = r;
        return r;
    }

    private static boolean computeGroupNameRunHead(@NonNull Message m, @Nullable Message prev) {
        if (prev == null || prev.senderId == null || m.senderId == null) return true;
        if (!prev.senderId.equals(m.senderId)) return true;
        if (isNonGroupingRow(prev)) return true;
        if (Boolean.TRUE.equals(prev.broadcast)) return true;
        return prev.senderName == null || prev.senderName.isEmpty();
    }

    /**
     * WhatsApp-style bubble tail: only the FIRST bubble of a run of consecutive messages
     * from one sender (sent or received, 1:1 or group) draws the little triangle. Same
     * run rule as isGroupNameRunHead but without the group/name requirements. peek(),
     * so no Paging load hints; an unloaded row above counts as "head" and is
     * re-evaluated via PAYLOAD_BUBBLE_TAIL when the older page arrives.
     */
    private int tailMemoEpoch = -1, tailMemoPos = -1;
    @Nullable private Message tailMemoMsg, tailMemoPrev;
    private boolean tailMemoResult;

    // 1-entry memo (same keys/epoch as the name run-head memo): one bind asks this for the tail AND the avatar.
    private boolean isBubbleRunHead(int position, @NonNull Message m) {
        if (position <= 0) return true;
        final Message prev = peek(position - 1);
        if (tailMemoEpoch == runHeadEpoch && tailMemoPos == position
                && tailMemoMsg == m && tailMemoPrev == prev) return tailMemoResult;
        final boolean r = computeBubbleRunHead(m, prev);
        tailMemoEpoch = runHeadEpoch; tailMemoPos = position;
        tailMemoMsg = m; tailMemoPrev = prev; tailMemoResult = r;
        return r;
    }

    private boolean computeBubbleRunHead(@NonNull Message m, @Nullable Message prev) {
        if (prev == null || prev.senderId == null || m.senderId == null) return true;
        if (!prev.senderId.equals(m.senderId)) return true;
        if (isNonGroupingRow(prev)) return true;
        // A previous row that draws NO tail-capable bubble (contact / location / reel card,
        // call entry, view-once, or a legacy non-canvas row) can't carry the run's tail,
        // so this row must — otherwise the whole run would end up without one.
        return !drawsTailCapableBubble(prev);
    }

    private boolean drawsTailCapableBubble(@NonNull Message m) {
        if (Boolean.TRUE.equals(m.deleted)) return true;          // text placeholder bubble
        if (Boolean.TRUE.equals(m.viewOnce)) return false;
        final int vt = viewTypeOf(m);                              // memoized on the Message
        if (vt != TYPE_CANVAS_SENT && vt != TYPE_CANVAS_RECEIVED) return false;   // legacy / system rows
        final String t = m.type;
        if (t == null) return true;
        // switch on String = one cached hashCode + 1 equals, vs 7 sequential equals() per bind
        switch (t) {
            case "contact": case "location": case "reel_share": case "reel_link":
            case "call_entry": case "status_seen": case "reel_seen":
                return false;
            default:
                return true;
        }
    }

    // Rows whose tail refresh had to wait because the RecyclerView was computing layout.
    // Pre-allocated queue + ONE reusable Runnable (no lambda allocation per deferral).
    private int[] deferredTailPos = new int[8];
    private int deferredTailCount = 0;
    private boolean deferredTailPosted = false;
    private final Runnable deferredTailRunnable = new Runnable() {
        @Override public void run() {
            deferredTailPosted = false;
            final RecyclerView rv = attachedRecyclerView;
            if (rv == null) { deferredTailCount = 0; return; }
            if (rv.isComputingLayout()) {               // still in layout: try again next message
                deferredTailPosted = true;
                rv.post(this);
                return;
            }
            // Not computing layout here, so refreshBubbleTailRow() cannot re-queue into the array
            // while we iterate it.
            final int n = deferredTailCount;
            deferredTailCount = 0;
            for (int i = 0; i < n; i++) {
                final int code = deferredTailPos[i];
                if ((code & 1) == 0) refreshBubbleTailRow(code >> 1);
                else refreshGroupSenderRow(code >> 1);
            }
        }
    };

    /** kind 0 = bubble tail refresh, 1 = chat-avatar refresh (low bit of the queued code). */
    private void deferRowRefresh(RecyclerView rv, int pos, int kind) {
        final int code = (pos << 1) | kind;
        for (int i = 0; i < deferredTailCount; i++) if (deferredTailPos[i] == code) return;   // dedupe
        if (deferredTailCount == deferredTailPos.length) {
            deferredTailPos = java.util.Arrays.copyOf(deferredTailPos, deferredTailCount * 2);
        }
        deferredTailPos[deferredTailCount++] = code;
        if (!deferredTailPosted) {
            deferredTailPosted = true;
            rv.post(deferredTailRunnable);
        }
    }

    /**
     * Cheap "is there any chance this adapter position is bound right now?" test: the
     * children are laid out in adapter order, so a position outside [first child, last child]
     * has no bound holder and the O(children) findViewHolderForAdapterPosition() scan is
     * pointless (the common case when an older page is prepended off-screen, or when
     * DiffUtil dispatches many small inserts).
     */
    private static boolean mayBeBound(@NonNull RecyclerView rv, int pos) {
        final int cc = rv.getChildCount();
        if (cc == 0) return false;
        final RecyclerView.ViewHolder a = rv.getChildViewHolder(rv.getChildAt(0));
        final RecyclerView.ViewHolder b = rv.getChildViewHolder(rv.getChildAt(cc - 1));
        final int pa = a != null ? a.getAbsoluteAdapterPosition() : RecyclerView.NO_POSITION;
        final int pb = b != null ? b.getAbsoluteAdapterPosition() : RecyclerView.NO_POSITION;
        if (pa == RecyclerView.NO_POSITION || pb == RecyclerView.NO_POSITION) return true;   // unsure -> do the full lookup
        return pos >= Math.min(pa, pb) && pos <= Math.max(pa, pb);
    }

    /** v1331: the row ABOVE an insert/remove point is an event chip -> its bottom spacing depends on the new neighbour. */
    private void refreshChipAbove(int pos) {
        if (pos < 0 || pos >= getItemCount()) return;
        Message m = peek(pos);
        if (m == null || viewTypeOf(m) != TYPE_DATE_SEPARATOR) return;
        if (m.chipKind != 3 && m.chipKind != 4) return;
        refreshBubbleTailRow(pos);   // reuses the cheap tail payload (handled for chip holders in the payload bind)
    }

    /** v1331: chip gap = full outer spacing unless the neighbour on that side is itself a chip row. peek(): no load hints. */
    private boolean chipGapTop(int position) {
        final Message prev = position > 0 ? peek(position - 1) : null;
        return prev == null || viewTypeOf(prev) != TYPE_DATE_SEPARATOR;
    }

    private boolean chipGapBottom(int position) {
        final Message next = position + 1 < getItemCount() ? peek(position + 1) : null;
        return next == null || viewTypeOf(next) != TYPE_DATE_SEPARATOR;
    }

    private void applyChipGaps(@NonNull com.callx.app.conversation.canvas.DateSeparatorCanvasView dv, int position) {
        dv.setGaps(chipGapTop(position), chipGapBottom(position));
    }

    private void refreshBubbleTailRow(int pos) {
        if (pos < 0) return;
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return;
        if (rv.isComputingLayout()) {
            deferRowRefresh(rv, pos, 0);
            return;
        }
        if (pos >= getItemCount()) return;
        // PERF: if the row is currently bound/visible and its tail state already matches
        // what it should be (the common case when a page is prepended or a message is
        // appended in the middle of a run), skip the payload round-trip entirely. A row
        // that is NOT bound (off-screen / cached holder) is still notified — a cached
        // holder would otherwise keep a stale tail.
        try {
            if (mayBeBound(rv, pos)) {
                RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(pos);
                if (vh instanceof VH && ((VH) vh).canvasView != null) {
                    Message m = peek(pos);
                    if (m != null && ((VH) vh).canvasView.isBubbleTailShown() == isBubbleRunHead(pos, m)) return;
                }
            }
        } catch (Throwable ignored) { /* fall through to the safe path */ }
        notifyItemChanged(pos, PAYLOAD_BUBBLE_TAIL);
    }

    /** The sender-name string for a received group row — 📢 prefix for a broadcast. v1129: live member name
     *  (falls back to the message's stored name), broadcast prefix cached per name (no per-bind concat). */
    private String groupSenderLabel(@NonNull Message m) {
        String name = m.senderName;
        if (m.senderId != null) {
            final String live = groupMemberNames.get(m.senderId);
            if (live != null && !live.isEmpty() && !"Member".equals(live)) name = live;
        }
        if (!Boolean.TRUE.equals(m.broadcast)) return name;
        String b = broadcastLabelCache.get(name);
        if (b == null) {
            if (broadcastLabelCache.size() >= 256) broadcastLabelCache.clear();
            b = "\uD83D\uDCE2 " + name;
            broadcastLabelCache.put(name, b);
        }
        return b;
    }

    /** Re-evaluate one row's sender name + avatar run state (payload path, no full bind). */
    private void refreshGroupSenderRow(int pos) {
        if (pos < 0) return;
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return; // nothing bound yet — first bind computes it fresh
        if (rv.isComputingLayout()) {
            deferRowRefresh(rv, pos, 1);   // no per-call lambda; one reusable Runnable drains the queue
            return;
        }
        if (pos >= getItemCount()) return;
        { // v832: own rows carry neither name nor avatar -> no payload round-trip
            final Message own = peek(pos);
            if (own != null && currentUid != null && currentUid.equals(own.senderId)) return;
        }
        if (!isGroup) {
            // 1:1: only the avatar's tail-bound state can be stale (no name row). If the row is
            // bound and already right, skip the payload round-trip (O(1) range check first).
            try {
                if (mayBeBound(rv, pos)) {
                    RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(pos);
                    if (vh instanceof VH && ((VH) vh).canvasView != null) {
                        final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = ((VH) vh).canvasView;
                        Message m = peek(pos);
                        if (m != null) {
                            final boolean sentRow = vh.getItemViewType() == TYPE_CANVAS_SENT;
                            final boolean want = avatarEligible(m, sentRow) && isGroupAvatarRunTail(pos, m);
                            final boolean have = cv.isGroupSenderAvatarVisible() && cv.isGroupSenderAvatarShown();
                            if (want == have) return;
                        }
                    }
                }
            } catch (Throwable ignored) { /* fall through to the safe path */ }
        }
        notifyItemChanged(pos, PAYLOAD_GROUP_SENDER);
    }

    // WhatsApp-level fix: this OnBubbleClickListener used to be a brand-new
    // anonymous class (15 overridden methods, ~570 lines of bytecode)
    // allocated on EVERY single bindCanvasMessage() call — i.e. on every
    // bind of every canvas-rendered bubble, which is now almost every
    // message in the chat (see isCanvasEligible()). That's the real
    // "chat item allocates on every open/bind" hot spot — far bigger than
    // the legacy bindMessage() view-based listeners, which isCanvasEligible()
    // routes around for the overwhelming majority of messages.
    //
    // Fix: build this listener exactly ONCE per VH, at onCreateViewHolder
    // time (see TYPE_CANVAS_SENT/TYPE_CANVAS_RECEIVED branch), same pattern
    // ChatListAdapter's installStaticListeners() uses. Every method below
    // reads the CURRENT message off h.boundMessage (already kept up to date
    // by onBindViewHolder — see "Store reference for height caching on
    // recycle") and re-derives whatever per-message state it needs (type
    // flags, sent/received, the current canvasBindToken) at CLICK time
    // instead of at BIND time — clicks are rare, binds happen on every
    // scroll frame, so recomputing a few booleans per tap is free while
    // skipping a 570-line object allocation per scroll-bound row is not.
    private com.callx.app.conversation.canvas.OnBubbleClickListener createBubbleClickListener(final VH h) {
        return new com.callx.app.conversation.canvas.OnBubbleClickListener() {
            @Override
            public void onBubbleClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                if (multiSelectMode) {
                    String id = m.messageId != null ? m.messageId : m.id;
                    if (id != null) {
                        if (selectedMessageIds.contains(id)) selectedMessageIds.remove(id);
                        else selectedMessageIds.add(id);
                        // FIX: don't rely on h.getAdapterPosition() here — it can
                        // return NO_POSITION right after a long-press-triggered
                        // notifyItemRangeChanged (ViewHolder in a transient
                        // state), silently dropping the highlight refresh so the
                        // bubble LOOKS still-selected even though it was removed
                        // from selectedMessageIds. h/m are already in scope, so
                        // update this row's highlight directly instead.
                        applySelectionHighlight(h, m);
                        if (multiSelectListener != null) multiSelectListener.onSelectionChanged(selectedMessageIds.size());
                        if (selectedMessageIds.isEmpty()) exitMultiSelectMode();
                    }
                }
            }

            @Override
            public void onBubbleLongClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
                cv.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                if (!multiSelectMode) {
                    enterMultiSelectMode(m);
                    if (actionListener != null) showActionBottomSheet(ctx, m);
                } else {
                    h.itemView.performClick();
                }
            }

            @Override
            public boolean onLinkClick(String url) {
                // Tapping the link-preview CARD (setLinkPreview/drawLinkPreview)
                // fires here — mirrors the legacy ll_link_preview click
                // listener that opens the URL in a browser. Tap-on-a-URL-
                // SPAN-inside-the-text-itself (Linkify-equivalent) is still
                // not modeled — this method is only ever invoked for the
                // card's whole-card tap right now, never for an in-text span.
                if (url == null || url.isEmpty()) return false;
                Context ctx = h.itemView.getContext();
                android.content.Intent browserIntent = new android.content.Intent(
                        android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url));
                browserIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(browserIntent);
                return true;
            }

            @Override
            public void onReplyPreviewClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                if (actionListener != null && m.replyToId != null) {
                    actionListener.onNavigateToOriginal(m.replyToId, m.senderId);
                }
            }

            @Override
            public void onReactionsClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                if (actionListener != null) actionListener.onReactionTap(m);
            }

            @Override
            public void onForwardTapStart() {
                warmForwardTargets(h.itemView.getContext());
            }

            @Override
            public void onForwardClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                if (actionListener != null) actionListener.onForward(m);
            }

            @Override
            public void onGroupSenderAvatarClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                if (actionListener != null) actionListener.onGroupSenderAvatarClick(m);
            }

            @Override
            public boolean onGroupSenderNameClick() {
                Message m = h.boundMessage;
                if (m == null || multiSelectMode || actionListener == null
                        || m.senderId == null || m.senderId.isEmpty()) return false;
                actionListener.onGroupSenderNameClick(m);
                return true;
            }

            @Override
            public void onGroupSenderAvatarLongClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                if (actionListener != null) actionListener.onGroupSenderAvatarLongClick(m);
            }

            @Override
            public void onPollVotersClick() {
                Message m = h.boundMessage;
                if (m == null || multiSelectMode) return;
                if (actionListener != null) actionListener.onPollVotersTap(m);
            }

            @Override
            public void onSeenByClick() {
                Message m = h.boundMessage;
                if (m == null || multiSelectMode) return;
                if (seenByClickListener != null) seenByClickListener.accept(m);
            }

            @Override
            public void onImageClick() {
                final Message m = h.boundMessage;
                if (m == null) return;
                final Context ctx = h.itemView.getContext();
                final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
                final boolean sent = currentUid != null && currentUid.equals(m.senderId);
                final String type = m.type != null ? m.type : "text";
                final boolean isImage = "image".equals(type);
                final boolean isVideo = "video".equals(type);
                final boolean isReelShare = "reel_share".equals(type) || "reel_link".equals(type);
                final int myToken = h.canvasBindToken;
                // Circular video note: grow-in-place player instead of the full-screen viewer / action sheet.
                if (isVideo && !multiSelectMode && com.callx.app.utils.VideoNote.isNote(m)
                        && com.callx.app.videonote.VideoNotePlayerOverlay.play(
                                ctx, m, cv.getMediaRectOnScreen(), cv.getMediaBitmapForOverlay())) {
                    return;
                }
                if (isReelShare) {
                    // Shared reel cards open the full reel on a normal tap.
                    // A 3-second hold is handled separately by
                    // onReelPeekPreview() below.
                    String reelId = m.reelId != null ? m.reelId : "";
                    String reelUrl = m.reelShareUrl != null ? m.reelShareUrl : "";
                    if (reelId.isEmpty() && reelUrl.isEmpty()) return;
                    String deepLink = !reelId.isEmpty()
                            ? com.callx.app.utils.Constants.DEEP_LINK_BASE_URL + "/reel/" + reelId
                            : reelUrl;
                    try {
                        android.content.Intent ri = new android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(deepLink));
                        ri.setPackage(ctx.getPackageName());
                        ri.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(ri);
                    } catch (Exception ignored) {}
                } else if (isImage) {
                    // Still uploading / failed local-first bubble — no
                    // remote URL to open yet; the gate tap (onMediaDownloadClick)
                    // handles the failed-retry case instead.
                    if (sent && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                            && (m.mediaUrl == null || m.mediaUrl.isEmpty())) {
                        return;
                    }
                    String fullUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
                    // Telegram-style close animation — capture this bubble's
                    // on-screen image rect now (while `cv` is still laid
                    // out here) so the sheet's "View" action can hand it to
                    // MediaViewerActivity (see MediaViewerSourceRect).
                    // PERF: viewer shows the bubble's already-decoded bitmap on its first frame
                    // (no blank/black content while Glide decodes the full photo).
                    com.callx.app.utils.VideoOpenPrimer.offerShutter(cv.getMediaBitmapForViewer());
                    showImageActionSheet(ctx, m, fullUrl, fullUrl, cv.getMediaRectOnScreen());
                } else if (isVideo && sent && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                        && (m.mediaUrl == null || m.mediaUrl.isEmpty())) {
                    return; // still uploading / failed: no remote URL yet (gate tap handles retry/cancel)
                } else if (isVideo) {
                    // WhatsApp-style video tap, now mirroring the single-image
                    // flow exactly:
                    //   Sender / already-cached → open the same action sheet
                    //   an image tap opens (Play/Edit/Save/Share/Forward/
                    //   Star/Delete) instead of jumping straight into the
                    //   player — a video bubble used to have none of those
                    //   options reachable except via the long-press sheet
                    //   (which has no View/Edit/Save at all).
                    //   Receiver + not yet cached → this branch isn't even
                    //   reached (the bubble is showing the download gate —
                    //   see bindVideo's WhatsApp-style gate — so the tap
                    //   goes to onMediaDownloadClick instead); the fallback
                    //   download-then-open path below only covers the rare
                    //   edge case where this fires before the gate state
                    //   settles, and now opens the sheet too once ready
                    //   rather than force-launching the player.
                    final String vUrl2 = m.mediaUrl != null ? m.mediaUrl : m.text;
                    if (vUrl2 == null || vUrl2.isEmpty()) return;

                    // Check local availability: sender's original file or
                    // a previously downloaded cached copy.
                    boolean vHasLocal = m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                            && Boolean.TRUE.equals(checkLocalAvailabilityAsync(ctx,
                                    m.mediaLocalPath, m.messageId != null ? m.messageId : m.id));
                    java.io.File vCachedFile = vHasLocal ? null
                            : getCachedFileFast(ctx, vUrl2);

                    if (sent || vHasLocal || vCachedFile != null) {
                        // Already on device — same advanced-action sheet a
                        // single-image bubble gets.
                        String vLocalPath = vHasLocal ? m.mediaLocalPath
                                : (vCachedFile != null ? vCachedFile.getAbsolutePath() : null);
                        showMediaActionSheet(ctx, m, vUrl2, vUrl2, "video", vLocalPath,
                                null, -1, cv.getMediaRectOnScreen());
                    } else if (downloadingMediaUrls.contains(vUrl2)) {
                        // Already downloading — the gate shows progress; nothing to do.
                    } else {
                        // Not cached → download first, then play.
                        // (Same as tapping the download pill but initiated via the
                        // play-button tap so the UX feels seamless.)
                        downloadingMediaUrls.add(vUrl2);
                        cv.setMediaDownloadGate(true, 0, null);
                        MediaDownloadQueue.getInstance(ctx).enqueue(vUrl2, null, () -> {
                            com.callx.app.utils.MediaCache.getWithProgress(ctx, vUrl2,
                                    new com.callx.app.utils.MediaCache.ProgressCallback() {
                                @Override public void onProgress(int percent) {
                                    if (h.canvasBindToken != myToken) return;
                                    cv.setMediaDownloadGate(true, percent, null);
                                }
                                @Override public void onReady(java.io.File file) {
                                    MediaDownloadQueue.getInstance(ctx).markComplete(vUrl2);
                                    downloadingMediaUrls.remove(vUrl2);
                                    if (h.canvasBindToken != myToken) return;
                                    cv.clearMediaDownloadGate();
                                    ((android.app.Activity) ctx).runOnUiThread(() -> {
                                        // Telegram-style chat-wide gallery —
                                        // see openChatMediaViewer's doc.
                                        com.callx.app.utils.VideoOpenPrimer.offerShutter(cv.getMediaBitmapForViewer());
                                        openChatMediaViewer(ctx, chatId,
                                                m.messageId != null ? m.messageId : m.id, -1,
                                                vUrl2, videoShutterThumb(m, vUrl2), "video", null,
                                                file.getAbsolutePath(), null,
                                                cv.getMediaRectOnScreen(),
                                                currentUid != null && currentUid.equals(m.senderId));
                                    });
                                }
                                @Override public void onError(String reason) {
                                    MediaDownloadQueue.getInstance(ctx).markComplete(vUrl2);
                                    downloadingMediaUrls.remove(vUrl2);
                                    if (h.canvasBindToken != myToken) return;
                                    cv.setMediaDownloadGateRetry(ctx.getString(R.string.media_gate_retry));
                                }
                            });
                        });
                    }
                }
            }

            @Override
            public void onReelPeekPrefetch(boolean withBytes) {   // v1360
                final Message m = h.boundMessage;
                if (m == null) return;
                final String type = m.type;
                if ("reel_share".equals(type) || "reel_link".equals(type)) ReelSharePeekBridge.prefetch(h.itemView.getContext(), m, withBytes);
            }

            @Override
            public void onReelPeekPreview(android.view.View sourceView) {
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                String type = m.type != null ? m.type : "text";
                boolean isReelShare = "reel_share".equals(type) || "reel_link".equals(type);
                if (isReelShare) {
                    ReelSharePeekBridge.show(ctx, m, sourceView);
                }
            }

            @Override
            public void onMediaCancelClick() {
                final Message m = h.boundMessage;
                if (m == null || actionListener == null) return;
                final boolean sentByMe = currentUid != null && currentUid.equals(m.senderId);
                final boolean pendingUpload = sentByMe && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                        && (m.mediaUrl == null || m.mediaUrl.isEmpty()) && !"failed".equals(m.status);
                if (pendingUpload) actionListener.onCancelUpload(m);
            }

            @Override
            public void onMediaDownloadClick() {
                final Message m = h.boundMessage;
                if (m == null) return;
                final Context ctx = h.itemView.getContext();
                final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
                final boolean sent = currentUid != null && currentUid.equals(m.senderId);
                final String type = m.type != null ? m.type : "text";
                final boolean isImage = "image".equals(type);
                final boolean isVideo = "video".equals(type);
                final boolean isGif = "gif".equals(type);
                final int myToken = h.canvasBindToken;
                // WhatsApp-style local-first media bubble: this is a SENT
                // image whose gate is showing "Tap to retry" (upload failed)
                // rather than a RECEIVED download pill — route to the retry
                // flow instead of treating it as a download tap.
                if ((isImage || isVideo) && sent && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                        && (m.mediaUrl == null || m.mediaUrl.isEmpty())) {
                    if (actionListener != null) actionListener.onRetry(m);
                    return;
                }
                if (isGif) {
                    // FIX: previously wired via a separate setOnBubbleClickListener()
                    // set inside the isGif branch — always clobbered by this
                    // single unconditional call, so the GIF download-gate
                    // pill silently did nothing.
                    final String gifUrl = m.mediaUrl != null ? m.mediaUrl : "";
                    if (gifUrl.isEmpty() || !downloadingMediaUrls.add(gifUrl)) return;
                    cv.setMediaDownloadGate(true, 0, null);
                    com.callx.app.utils.MediaCache.getWithProgress(ctx, gifUrl,
                            new com.callx.app.utils.MediaCache.ProgressCallback() {
                        @Override public void onProgress(int percent) {
                            if (h.canvasBindToken != myToken) return;
                            cv.setMediaDownloadProgress(percent);
                        }
                        @Override public void onReady(java.io.File file) {
                            downloadingMediaUrls.remove(gifUrl);
                            CACHED_FILE_CHECK.put(gifUrl, file);
                            // PERF/UX: explicit user tap on the download gate =
                            // the same "manual save" moment WhatsApp/Telegram use
                            // — mirror the cached file into the public Gallery
                            // (Pictures/CallX) too. Fire-and-forget; failure here
                            // must never affect the in-chat render below.
                            com.callx.app.utils.MediaSaveHelper.save(ctx, file, "gif", gifUrl,
                                    new com.callx.app.utils.MediaSaveHelper.Callback() {
                                        @Override public void onSaved(android.net.Uri uri) {}
                                        @Override public void onError(String reason) {}
                                    });
                            if (h.canvasBindToken != myToken) return;
                            cv.clearMediaDownloadGate();
                            glide(ctx).asBitmap().load(file).apply(THUMB_RGB565)
                                    .override(gifStickerPx(ctx), gifStickerPx(ctx)) // PERF: match 180dp slot, avoid oversized decode
                                    .into(h.prepareBitmapTarget(glide(ctx), TARGET_CANVAS_PRIMARY,
                                            new BitmapReadyCallback() {
                                        @Override public void onReady(@NonNull android.graphics.Bitmap bmp) {
                                            if (h.canvasBindToken != myToken) return;
                                            cv.setGifBitmap(bmp);
                                        }
                                    }, null));
                        }
                        @Override public void onError(String reason) {
                            downloadingMediaUrls.remove(gifUrl);
                            if (h.canvasBindToken != myToken) return;
                            cv.setMediaDownloadGateRetry(ctx.getString(R.string.media_gate_retry));
                        }
                    });
                    return;
                }
                // ── Video download gate tap ──────────────────────────────────
                // Receiver taps the "Video / file-size" pill → download the
                // full video via MediaDownloadQueue, show progress, then open
                // the player from the cached local file.
                if (isVideo) {
                    final String vDlUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
                    if (vDlUrl == null || vDlUrl.isEmpty() || downloadingMediaUrls.contains(vDlUrl)) return;
                    downloadingMediaUrls.add(vDlUrl);
                    cv.setMediaDownloadGate(true, 0, null);
                    MediaDownloadQueue.getInstance(ctx).enqueue(vDlUrl, null, () -> {
                        com.callx.app.utils.MediaCache.getWithProgress(ctx, vDlUrl,
                                new com.callx.app.utils.MediaCache.ProgressCallback() {
                            @Override public void onProgress(int percent) {
                                if (h.canvasBindToken != myToken) return;
                                cv.setMediaDownloadGate(true, percent, null);
                            }
                            @Override public void onReady(java.io.File file) {
                                MediaDownloadQueue.getInstance(ctx).markComplete(vDlUrl);
                                downloadingMediaUrls.remove(vDlUrl);
                                // PERF/UX: see matching comment on the GIF path above.
                                com.callx.app.utils.MediaSaveHelper.save(ctx, file, "video", vDlUrl,
                                        new com.callx.app.utils.MediaSaveHelper.Callback() {
                                            @Override public void onSaved(android.net.Uri uri) {}
                                            @Override public void onError(String reason) {}
                                        });
                                if (h.canvasBindToken != myToken) return;
                                cv.clearMediaDownloadGate();
                                ((android.app.Activity) ctx).runOnUiThread(() -> {
                                    // Telegram-style chat-wide gallery —
                                    // see openChatMediaViewer's doc.
                                    com.callx.app.utils.VideoOpenPrimer.offerShutter(cv.getMediaBitmapForViewer());
                                    openChatMediaViewer(ctx, chatId,
                                            m.messageId != null ? m.messageId : m.id, -1,
                                            vDlUrl, videoShutterThumb(m, vDlUrl), "video", null,
                                            file.getAbsolutePath(), null,
                                            cv.getMediaRectOnScreen(),
                                            currentUid != null && currentUid.equals(m.senderId));
                                });
                            }
                            @Override public void onError(String reason) {
                                MediaDownloadQueue.getInstance(ctx).markComplete(vDlUrl);
                                downloadingMediaUrls.remove(vDlUrl);
                                if (h.canvasBindToken != myToken) return;
                                cv.setMediaDownloadGateRetry(ctx.getString(R.string.media_gate_retry));
                            }
                        });
                    });
                    return;
                }

                if (!isImage) return;
                final String fullUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
                if (fullUrl == null || fullUrl.isEmpty() || downloadingMediaUrls.contains(fullUrl)) return;
                downloadingMediaUrls.add(fullUrl);
                cv.setMediaDownloadGate(true, 0, null);

                // Media E2E (image) — see the matching comment on the
                // auto-download path above.
                final com.callx.app.utils.MediaE2ECrypto.KeyEnvelope tapDlEnv =
                        (!sent && m.mediaKeyEnc != null)
                        ? com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(ctx, m.mediaKeyEnc,
                                m.senderId, m.messageId != null ? m.messageId : m.id)
                        : null;
                final byte[] tapDlKey    = (tapDlEnv != null) ? tapDlEnv.fullKey() : null;
                final byte[] tapDlDigest = (tapDlEnv != null) ? tapDlEnv.fullDigest : null;
                // Progressive-JPEG sharpen-while-downloading (see
                // CloudinaryUploader#deriveProgressiveFullUrl): only for
                // plaintext images (tapDlKey null) — a Media-E2E fullUrl is
                // ciphertext, not something Cloudinary can re-transform.
                // fullUrl itself stays untouched as the cache/dedupe key
                // (see MediaCache#getWithProgress's cacheKeyUrl/fetchUrl doc)
                // so nothing else in the file that looks this image up by
                // fullUrl (pool, MediaCache.getCached, the viewer intent...)
                // ever sees a mismatch.
                final String tapFetchUrl = (tapDlKey == null)
                        ? com.callx.app.utils.CloudinaryUploader.deriveProgressiveFullUrl(fullUrl)
                        : fullUrl;
                // Advance #5: race a tiny HTTP Range preview (first ~28KB)
                // against the real download below — plaintext images only
                // (tapDlKey == null), same gating as the progressive-JPEG
                // transform itself. fullyLoaded flags once onReady (or a
                // later, sharper 20/45/70% partial) has already applied a
                // better frame, so a slow-to-decode early preview can never
                // clobber something sharper that already landed.
                final boolean[] tapFullyLoaded = {false};
                if (tapDlKey == null) {
                    com.callx.app.utils.MediaCache.fetchEarlyPreview(tapFetchUrl, partial -> {
                        if (h.canvasBindToken != myToken || tapFullyLoaded[0]) return;
                        cv.setMediaBitmapPartial(partial);
                    });
                }
                com.callx.app.utils.MediaCache.getWithProgress(ctx, fullUrl, tapFetchUrl, tapDlKey, tapDlDigest,
                        new com.callx.app.utils.MediaCache.ProgressCallback() {
                    @Override public void onProgress(int percent) {
                        if (h.canvasBindToken != myToken) return;
                        cv.setMediaDownloadProgress(percent);
                    }
                    @Override public void onPartialBitmap(android.graphics.Bitmap partial) {
                        if (h.canvasBindToken != myToken) return;
                        tapFullyLoaded[0] = true;
                        // Coarse-to-sharp in-place preview while still
                        // downloading — the gate/percentage overlay stays up
                        // (cleared only in onReady below) on top of it.
                        cv.setMediaBitmapPartial(partial);
                    }
                    @Override public void onReady(java.io.File file) {
                        downloadingMediaUrls.remove(fullUrl);
                        tapFullyLoaded[0] = true;
                        // PERF/UX: see matching comment on the GIF path above.
                        com.callx.app.utils.MediaSaveHelper.save(ctx, file, "image", fullUrl,
                                new com.callx.app.utils.MediaSaveHelper.Callback() {
                                    @Override public void onSaved(android.net.Uri uri) {}
                                    @Override public void onError(String reason) {}
                                });
                        if (h.canvasBindToken != myToken) return;
                        cv.clearMediaDownloadGate();
                        // PERF #4 + #1: density-aware size, store in pool on decode
                        // PERF (v611): owned background decode, pooled with no copy.
                        loadFileBitmap(ctx, h, TARGET_CANVAS_PRIMARY, file, thumbPx(ctx), thumbPx(ctx), myToken,
                                new BitmapReadyCallback() {
                                    @Override public void onReady(@NonNull Bitmap resource) {
                                        if (resource.getHeight() > 0) {
                                            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                                    .cacheAspectRatio(fullUrl, (float) resource.getWidth() / resource.getHeight());
                                        }
                                        // PERF #1: pool the decoded bitmap
                                        if (fullUrl != null && !fullUrl.isEmpty())
                                            putBitmapSafely(MEDIA_BITMAP_CACHE, fullUrl, resource);
                                        if (h.canvasBindToken != myToken) return;
                                        cv.setMediaBitmap(resource);
                                    }
                                }, null);
                    }
                    @Override public void onError(String reason) {
                        downloadingMediaUrls.remove(fullUrl);
                        if (h.canvasBindToken != myToken) return;
                        cv.setMediaDownloadGateRetry(ctx.getString(R.string.media_gate_retry));
                    }
                });
            }

            @Override
            public void onMediaCellClick(int index) {
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                String type = m.type != null ? m.type : "text";
                boolean isMultiMedia = "multi_media".equals(type);
                if (!isMultiMedia || m.mediaItems == null || index < 0 || index >= m.mediaItems.size()) return;
                java.util.Map<String, Object> item = m.mediaItems.get(index);
                Object urlObj = item.get("url");
                Object thumbObj = item.get("thumbUrl");
                Object mtObj = item.get("mediaType");
                String url = urlObj instanceof String ? (String) urlObj : "";
                String thumbUrl = thumbObj instanceof String ? (String) thumbObj : "";
                String mediaType = mtObj instanceof String ? (String) mtObj : "image";
                if (url.isEmpty()) return;
                // Audio/file cells have their own dedicated tap handling
                // elsewhere (no image/video viewer applies to them) — this
                // sheet is only for image/video cells, same restriction the
                // single-media bubble already has.
                if ("audio".equals(mediaType) || "file".equals(mediaType)) return;
                try {
                    String mediaItemsJson = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(m.mediaItems);
                    showMediaActionSheet(ctx, m, url, !thumbUrl.isEmpty() ? thumbUrl : url,
                            mediaType, null, mediaItemsJson, index);
                } catch (Exception ignored) {}
            }

            @Override
            public void onGroupDownloadAllClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
                String type = m.type != null ? m.type : "text";
                boolean isMultiMedia = "multi_media".equals(type);
                int myToken = h.canvasBindToken;
                if (!isMultiMedia || m.mediaItems == null) return;
                int visible = Math.min(m.mediaItems.size(), com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE);
                for (int i = 0; i < visible; i++) {
                    downloadGroupCell(ctx, h, cv, myToken, m.mediaItems.get(i), i, m.mediaItems);
                }
            }

            @Override
            public void onGroupCellRetryClick(int index) {
                // Failed cell of a SENT group — the host re-queues every failed cell of the group.
                final Message m = h.boundMessage;
                if (m == null || actionListener == null || !"multi_media".equals(m.type)) return;
                if (currentUid == null || !currentUid.equals(m.senderId)) return;
                actionListener.onRetry(m);
            }

            @Override
            public void onGroupCellDownloadClick(int index) {
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
                String type = m.type != null ? m.type : "text";
                boolean isMultiMedia = "multi_media".equals(type);
                int myToken = h.canvasBindToken;
                if (!isMultiMedia || m.mediaItems == null || index < 0 || index >= m.mediaItems.size()) return;
                downloadGroupCell(ctx, h, cv, myToken, m.mediaItems.get(index), index, m.mediaItems);
            }

            @Override
            public void onAudioPlayDown() {   // v1271 PERF (#1): prepare-on-touch-down
                final Message dm = h.boundMessage;
                if (dm == null || !"audio".equals(dm.type)) return;
                final String du = dm.mediaUrl != null ? dm.mediaUrl : dm.text;
                // v1277: ~50 ms later, and only if the finger is still a tap (cancelled by onAudioPlayCancel on MOVE past slop /
                // CANCEL / UP) - a scroll that merely starts on a song bubble no longer drops the ready clip or builds a player.
                if (du != null && !du.isEmpty()) scheduleTouchPrepare(du, dm.timestamp, isMusicMsg(dm));
            }

            @Override
            public void onAudioPlayCancel() {   // v1277
                cancelTouchPrepare();
            }

            @Override
            public void onAudioPlayPauseClick() {
                Message m = h.boundMessage;
                if (m == null) return;
                String type = m.type != null ? m.type : "text";
                boolean isAudio = "audio".equals(type);
                if (!isAudio) return;
                String aUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
                // v1247: local-first voice note of mine that has no URL yet (still uploading / failed).
                if ((m.mediaUrl == null || m.mediaUrl.isEmpty()) && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                        && currentUid != null && currentUid.equals(m.senderId)) {
                    if ("failed".equals(m.status)) {
                        if (actionListener != null) actionListener.onRetry(m);   // same tap-to-retry as image/video
                        return;
                    }
                    aUrl = m.mediaLocalPath;   // content:// / file:// -> played by playAudioFromPath's Uri branch
                }
                // v1257: no usable source (URL not set yet / lost) used to reach toggleAudio with null -> NPE crash
                // in ConcurrentHashMap. Fall back to the sender's local copy, else tell the user instead of crashing.
                if (aUrl == null || aUrl.isEmpty()) {
                    if (m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                            && currentUid != null && currentUid.equals(m.senderId)) {
                        aUrl = m.mediaLocalPath;
                    } else {
                        android.widget.Toast.makeText(h.itemView.getContext(),
                                "Audio isn't ready yet", android.widget.Toast.LENGTH_SHORT).show();
                        return;
                    }
                }
                final int tapPos = h.getAdapterPosition();
                if (tapPos == RecyclerView.NO_POSITION) return;
                toggleAudio(h, aUrl, tapPos);
            }

            @Override
            public void onVoiceCaptionPlayPauseClick() {
                // Feature: Voice Caption on Photo (Canvas) — mirrors
                // onAudioPlayPauseClick() above, just for the play-badge
                // overlaid on an image bubble instead of a standalone
                // audio bubble. toggleAudio()/setPlayPauseIcon() are both
                // already type-agnostic (see setPlayPauseIcon's javadoc),
                // so no other wiring is needed.
                Message m = h.boundMessage;
                if (m == null || m.voiceUrl == null || m.voiceUrl.isEmpty()) return;
                toggleAudio(h, m.voiceUrl, h.getAdapterPosition());
            }

            @Override
            public void onVoiceCaptionSpeedClick() {
                // Feature: Playback speed on the voice caption badge —
                // mirrors the standalone audio bubble's btnAudioSpeed chip
                // (1x → 1.5x → 2x → 0.5x → 1x). currentPlaybackSpeed is the
                // SAME shared field that chip uses, so speed picked here
                // also applies if the user later plays a standalone voice
                // note in this same chat session — same one-speed-at-a-time
                // precedent the legacy chip already has.
                Message m = h.boundMessage;
                if (m == null || m.voiceUrl == null || m.voiceUrl.isEmpty()) return;
                if      (currentPlaybackSpeed == 1.0f)  currentPlaybackSpeed = 1.5f;
                else if (currentPlaybackSpeed == 1.5f)  currentPlaybackSpeed = 2.0f;
                else if (currentPlaybackSpeed == 2.0f)  currentPlaybackSpeed = 0.5f;
                else                                     currentPlaybackSpeed = 1.0f;
                String label = (currentPlaybackSpeed == 0.5f) ? "0.5×"
                             : (currentPlaybackSpeed == 1.0f) ? "1×"
                             : (currentPlaybackSpeed == 1.5f) ? "1.5×" : "2×";
                if (h.canvasView != null) h.canvasView.setVoiceSpeedLabel(label);
                // Apply immediately only if THIS message's clip is the one
                // currently playing — otherwise the label change is purely
                // cosmetic until playback actually starts (which resets it
                // to 1x anyway — see playAudioFromPath's onPreparedListener).
                boolean isThisPlaying = isPlayingHolder(h);
                if (isThisPlaying && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    try {
                        android.media.PlaybackParams pp = new android.media.PlaybackParams();
                        pp.setSpeed(currentPlaybackSpeed);
                        audioPosEpoch++; player.setPlaybackParams(pp);
                    } catch (Exception ignored) {}
                }
            }

            @Override
            public void onVoiceCaptionDownloadClick() {
                // Feature: Save-audio button — saves ONLY the attached
                // voice clip to the device (MediaStore, "Music/CallX2"),
                // independent of the photo (which already has its own Save
                // via MediaViewerActivity's "more options" menu). Mirrors
                // that same Save-to-gallery pattern, just for audio and
                // callable straight from the chat bubble instead of the
                // fullscreen viewer.
                Message m = h.boundMessage;
                if (m == null || m.voiceUrl == null || m.voiceUrl.isEmpty()) return;
                saveVoiceCaptionToDevice(h.itemView.getContext(), m);
            }

            @Override
            public void onAudioLoopClick() {
                // v1349: song loop = MediaPlayer.setLooping (native, gapless; onCompletion never fires while on). Per clip.
                final Message m = h.boundMessage;
                final String mid = m != null ? midOf(m) : null;
                if (mid == null) return;
                com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_LOOP_TOGGLE);
                final boolean on = !java.util.Objects.equals(loopMid, mid);
                loopMid = on ? mid : null;
                if (isPlayingHolder(h)) { try { player.setLooping(on); } catch (Exception ignored) {} }
                if (h.canvasView != null) h.canvasView.setAudioLoop(on);
            }

            @Override
            public void onAudioSpeedClick() {
                // v1238: speed pill on the standalone audio bubble — same cycle + shared field as the legacy chip /
                // voice-caption badge (1x -> 1.5x -> 2x -> 0.5x -> 1x), applied live only if THIS clip is playing.
                Message m = h.boundMessage;
                if (m == null || !"audio".equals(m.type)) return;
                if      (currentPlaybackSpeed == 1.0f)  currentPlaybackSpeed = 1.5f;
                else if (currentPlaybackSpeed == 1.5f)  currentPlaybackSpeed = 2.0f;
                else if (currentPlaybackSpeed == 2.0f)  currentPlaybackSpeed = 0.5f;
                else                                     currentPlaybackSpeed = 1.0f;
                if (h.canvasView != null) h.canvasView.setAudioSpeedLabel(speedLabelFor(currentPlaybackSpeed));
                if (isPlayingHolder(h) && isPlayerPlaying
                        && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    try {
                        android.media.PlaybackParams pp = new android.media.PlaybackParams();
                        pp.setSpeed(currentPlaybackSpeed);
                        audioPosEpoch++; player.setPlaybackParams(pp);
                    } catch (Exception ignored) {}
                }
            }

            @Override
            public void onAudioSeek(float fraction) {
                Message m = h.boundMessage;
                if (m == null) return;
                String type = m.type != null ? m.type : "text";
                boolean isAudio = "audio".equals(type);
                if (!isAudio) return;
                // Only meaningful if THIS bubble is the one actually
                // playing right now — mirrors seekAudio.setOnSeekListener's
                // player.seekTo() call, just resolved dynamically here
                // since the canvas click callback doesn't capture durationMs.
                if (isPlayingHolder(h)) {
                    seekPlayerThrottled(fraction);   // v981: scrubbing fires a MOVE event per frame
                    if (!isPlayerPlaying && h.canvasView != null) h.canvasView.setAudioProgress(fraction);   // paused: show the new spot
                    return;
                }
                if (isMusicMsg(m)) {
                    // v1252: idle song, tap on the seekbar -> play from that point
                    pendingStartSeekFraction = fraction;
                    pendingStartSeekPos = h.getAdapterPosition();
                    pendingStartSeekAt = android.os.SystemClock.elapsedRealtime();
                    onAudioPlayPauseClick();
                }
            }

            @Override
            public void onContactViewClick() {
                // Mirrors ChatContactShareController.bindBubble's
                // btnViewContact click listener exactly: open the system
                // Contacts app filtered to this phone number, falling back
                // to the dial pad if nothing can resolve that lookup intent.
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                String type = m.type != null ? m.type : "text";
                boolean isContact = "contact".equals(type);
                if (!isContact || m.contactPhone == null) return;
                android.net.Uri uri = android.net.Uri.withAppendedPath(
                        android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                        android.net.Uri.encode(m.contactPhone));
                android.content.Intent viewIntent = new android.content.Intent(android.content.Intent.ACTION_VIEW, uri);
                if (viewIntent.resolveActivity(ctx.getPackageManager()) != null) {
                    ctx.startActivity(viewIntent);
                } else {
                    android.content.Intent dial = new android.content.Intent(
                            android.content.Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + m.contactPhone));
                    ctx.startActivity(dial);
                }
            }

            @Override
            public void onLocationOpenMapsClick() {
                // Mirrors ChatLocationShareController.bindBubble's
                // btnOpenMaps click listener exactly: try the Google Maps
                // app via a geo: intent first, falling back to a plain
                // maps.google.com URL if it isn't installed/resolvable.
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                String type = m.type != null ? m.type : "text";
                boolean isLocation = "location".equals(type);
                if (!isLocation) return;
                double lat = m.locationLat != null ? m.locationLat : 0;
                double lng = m.locationLng != null ? m.locationLng : 0;
                String geoUri = String.format(java.util.Locale.US, "geo:%.6f,%.6f?q=%.6f,%.6f", lat, lng, lat, lng);
                android.content.Intent mapIntent = new android.content.Intent(
                        android.content.Intent.ACTION_VIEW, android.net.Uri.parse(geoUri));
                mapIntent.setPackage("com.google.android.apps.maps");
                if (mapIntent.resolveActivity(ctx.getPackageManager()) != null) {
                    ctx.startActivity(mapIntent);
                } else {
                    android.content.Intent fallback = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(String.format(java.util.Locale.US,
                                    "https://maps.google.com/?q=%.6f,%.6f", lat, lng)));
                    ctx.startActivity(fallback);
                }
            }

            @Override
            public void onViewOnceClick() {
                // Fires for every variant — mirrors the legacy path's null
                // click listener on WAITING/EXPIRED (nothing happens) and
                // only actually opens the viewer for the RECEIVED
                // tap-to-open state, with the same 800ms debounce tag
                // bindViewOnceSent() used to guard against a rebind/
                // rapid-multi-tap double-fire.
                Message m = h.boundMessage;
                if (m == null) return;
                com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
                boolean sent = currentUid != null && currentUid.equals(m.senderId);
                boolean isViewOnceMsg = Boolean.TRUE.equals(m.viewOnce);
                boolean isViewOnceExpiredState = isViewOnceMsg
                        && com.callx.app.conversation.controllers.ChatViewOnceController.isExpired(m);
                boolean isViewOnceWaiting = isViewOnceMsg && !isViewOnceExpiredState && sent;
                if (!isViewOnceMsg || isViewOnceExpiredState || isViewOnceWaiting) return;
                Object lastClick = cv.getTag(com.callx.app.chat.R.id.ll_bubble);
                long now = System.currentTimeMillis();
                if (lastClick instanceof Long && now - (Long) lastClick < 800) return;
                cv.setTag(com.callx.app.chat.R.id.ll_bubble, now);
                if (viewOnceOpenListener != null) viewOnceOpenListener.onOpenViewOnce(m);
            }

            @Override
            public void onSeenBubbleClick() {
                // Mirrors bindStatusSeenBubble/bindReelSeenBubble's
                // openStatus/openReel click listeners exactly — same
                // deep-link intents, just fired from the canvas card tap.
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                boolean isReelSeen = "reel_seen".equals(m.type);
                boolean isStatusSeen = "status_seen".equals(m.type);
                boolean isSeen = isStatusSeen || isReelSeen;
                if (!isSeen) return;
                if (isReelSeen) {
                    if (m.reelId == null || m.reelId.isEmpty()) return;
                    android.content.Intent intent = new android.content.Intent(
                            com.callx.app.utils.Constants.ACTION_OPEN_REEL);
                    intent.putExtra("reelId", m.reelId);
                    intent.setPackage(ctx.getPackageName());
                    ctx.startActivity(intent);
                } else {
                    String ownerUid = (m.statusOwnerUid != null && !m.statusOwnerUid.isEmpty())
                            ? m.statusOwnerUid : m.senderId;
                    String ownerName = m.statusOwnerName != null ? m.statusOwnerName
                            : (m.senderName != null ? m.senderName : "");
                    if (ownerUid == null || ownerUid.isEmpty()) return;
                    android.content.Intent intent = new android.content.Intent(
                            com.callx.app.utils.Constants.ACTION_OPEN_STATUS);
                    intent.putExtra("ownerUid", ownerUid);
                    intent.putExtra("ownerName", ownerName);
                    intent.setPackage(ctx.getPackageName());
                    try {
                        ctx.startActivity(intent);
                    } catch (android.content.ActivityNotFoundException e) {
                        android.widget.Toast.makeText(ctx, "Status viewer not available",
                                android.widget.Toast.LENGTH_SHORT).show();
                    }
                }
            }

            @Override
            public void onGifClick() {
                // FIX: see the NOTE left in the isGif branch above — this
                // used to be wired via a listener that always got clobbered.
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
                String type = m.type != null ? m.type : "text";
                boolean isGif = "gif".equals(type);
                if (!isGif) return;
                final String gifUrl = m.mediaUrl != null ? m.mediaUrl : "";
                android.content.Intent i = new android.content.Intent().setClassName(
                        ctx.getPackageName(), "com.callx.app.activities.MediaViewerActivity");
                i.putExtra("url", gifUrl);
                i.putExtra("type", "gif");
                i.putExtra("gifIsVideo", Boolean.TRUE.equals(m.gifIsVideo));
                if (chatId != null) i.putExtra("chatId", chatId);
                String mid = m.messageId != null ? m.messageId : m.id;
                if (mid != null) i.putExtra("messageId", mid);
                com.callx.app.utils.MediaViewerSourceRect.attach(i, cv.getMediaRectOnScreen());
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                try { ctx.startActivity(i); } catch (Exception ignored) {}
            }

            @Override
            public void onFileDownloadClick() {
                final Message m = h.boundMessage;
                if (m != null) startFileDownload(h, m);
            }

            @Override
            public void onFileOpenClick() {
                // FIX: see the NOTE left in the isFile branch above — this
                // used to be wired via a listener that always got clobbered.
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                String type = m.type != null ? m.type : "text";
                boolean isFile = "file".equals(type);
                if (!isFile) return;
                final String fileUrl = m.mediaUrl != null ? m.mediaUrl : "";
                final boolean mine = currentUid != null && currentUid.equals(m.senderId);
                // v1289: a failed upload -> tap retries (same as the song bubble)
                if (mine && fileUrl.isEmpty() && "failed".equals(m.status)) {
                    if (actionListener != null) actionListener.onRetry(m);
                    return;
                }
                java.io.File cached = getCachedFileMemoOnly(fileUrl);   // v1285: memo first, disk only on a miss
                if (cached == null && !fileUrl.isEmpty()) cached = MediaCache.getCached(ctx, fileUrl);
                android.net.Uri localUri = null;
                if (cached == null && mine && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()) {
                    if (com.callx.app.utils.LocalMediaAvailability.isAvailable(ctx, m.mediaLocalPath)) {
                        localUri = android.net.Uri.parse(m.mediaLocalPath);
                    } else {
                        LOCAL_AVAIL_CACHE.put(m.mediaLocalPath, false);   // original deleted / permission gone
                    }
                }
                if (cached == null && localUri == null) {
                    if (!fileUrl.isEmpty()) { if (!mine) h.canvasView.setFileCached(false); onFileDownloadClick(); }   // v1293: sender keeps the Open glyph, even if the fetch fails
                    else android.widget.Toast.makeText(ctx, "File not found on this phone",
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    final String fileNameForOpen = m.fileName != null ? m.fileName : "File";
                    final String mimeForOpen = guessMimeFromFileName(fileNameForOpen);
                    final android.net.Uri uri;
                    if (localUri != null && "content".equals(localUri.getScheme())) {
                        uri = localUri;
                    } else {
                        uri = androidx.core.content.FileProvider.getUriForFile(ctx,
                                ctx.getPackageName() + ".fileprovider",
                                cached != null ? cached : new java.io.File(localUri.getPath()));
                    }

                    // WhatsApp-level: text and code files open in an in-app reader
                    // instead of bouncing out to an external app chooser.
                    if ("text/plain".equalsIgnoreCase(mimeForOpen)
                            || opensInTextViewer(fileNameForOpen)) {
                        com.callx.app.conversation.TextFileViewerActivity.start(
                                ctx, uri, fileNameForOpen);
                        return;
                    }

                    // PDFs open in the in-app PDF viewer (fast PdfRenderer, zoom, share/print/etc.)
                    if ("application/pdf".equalsIgnoreCase(mimeForOpen)
                            || fileNameForOpen.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
                        com.callx.app.pdf.PdfViewerActivity.start(ctx, uri, fileNameForOpen, true, false);
                        return;
                    }

                    android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                    intent.setDataAndType(uri, mimeForOpen.isEmpty() ? "*/*" : mimeForOpen);
                    intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        ctx.startActivity(intent);
                    } catch (android.content.ActivityNotFoundException noApp) {
                        // No app can handle this mime type — offer a chooser so the
                        // user isn't left with a silent no-op tap (WhatsApp shows
                        // "No application can open this file" + a chooser prompt).
                        try {
                            android.content.Intent chooser = android.content.Intent.createChooser(
                                    intent, "Open " + fileNameForOpen + " with");
                            chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            ctx.startActivity(chooser);
                        } catch (Exception ignored2) {
                            android.widget.Toast.makeText(ctx,
                                    "No app found to open this file", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }
                } catch (Exception ignored) { /* no app handles this type */ }
            }

            @Override
            public void onEditedTagClick() {
                // Mirrors the legacy tv_time click listener — tapping the
                // "✏️ edited" tag opens the edit-history sheet.
                Message m = h.boundMessage;
                if (m == null) return;
                if (actionListener != null) actionListener.onShowEditHistory(m);
            }

            @Override
            public void onPollOptionClick(int optionIndex) {
                // FIX: this used to be wired via a SECOND, poll-only
                // setOnBubbleClickListener() call made earlier in the
                // isPoll branch above — but this single unconditional
                // setOnBubbleClickListener() call (which runs for every
                // message type, poll included) always ran after it and
                // silently replaced it, so poll votes never fired. Voting
                // now lives here, in the one listener that actually stays
                // attached.
                Message m = h.boundMessage;
                if (m == null) return;
                Context ctx = h.itemView.getContext();
                String type = m.type != null ? m.type : "text";
                boolean isPoll = "poll".equals(type);
                if (!isPoll) return;
                if (Boolean.TRUE.equals(m.pollClosed)) {
                    android.widget.Toast.makeText(ctx, R.string.poll_closed_toast, android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                if (actionListener != null) actionListener.onPollVote(m, optionIndex);
            }
        };
    }


    /** v829: memoized "text contains a http(s) link" (was 2 full-string scans on every text bind). */
    /**
     * v1375: ONE type rule for the quick-forward button (legacy bindMessage path). Same set the canvas path uses
     * (image/video/audio/file/reel_share+reel_link/multi_media/gif/sticker + text with a URL); the canvas path
     * additionally excludes deleted / view-once / seen / call-entry rows itself.
     */
    private static java.lang.reflect.Method sWarmFwd;
    private static boolean sWarmFwdMissing;

    /** v1451: tap on quick-forward -> warm ContactsActivity (class, Room users, groups) while the neon animation plays. */
    private static void warmForwardTargets(android.content.Context ctx) {
        if (sWarmFwdMissing || ctx == null) return;
        try {
            if (sWarmFwd == null) {
                sWarmFwd = Class.forName("com.callx.app.activities.ContactsActivity")
                        .getMethod("warmForForward", android.content.Context.class);
            }
            sWarmFwd.invoke(null, ctx.getApplicationContext());
        } catch (Throwable t) { sWarmFwdMissing = true; }
    }

    private static boolean quickForwardEligibleType(@NonNull Message m) {
        final String t = m.type != null ? m.type : "text";
        switch (t) {
            case "image": case "video": case "audio": case "file":
            case "reel_share": case "reel_link": case "multi_media":
            case "gif": case "sticker":
                return true;
            case "text":
                return textHasUrl(m);
            default:
                return false;
        }
    }

    private static boolean textHasUrl(@NonNull Message m) {
        final String t = m.text;
        if (t == null) return false;
        if (m.cachedHasUrl != 0 && m.cachedUrlSrc == t) return m.cachedHasUrl == 2;
        final boolean has = t.contains("http://") || t.contains("https://");
        m.cachedUrlSrc = t;
        m.cachedHasUrl = (byte) (has ? 2 : 1);
        return has;
    }

    /**
     * Link-preview card for a plain canvas text bubble (extracted verbatim from
     * bindCanvasMessage so bindTextOnly() can refresh it after an edit that
     * adds/removes/changes a URL). cv's tag doubles as the staleness guard.
     */
    private void bindCanvasTextLinkPreview(@NonNull VH h,
            @NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
            @NonNull Context ctx, @NonNull Message m) {
        final String previewUrl = m.text != null
                ? com.callx.app.utils.LinkPreviewFetcher.extractFirstUrl(m.text) : null;
        cv.setTag(previewUrl);
        if (previewUrl == null) {
            cv.clearLinkPreview();
        } else {
            // FLICKER ROOT CAUSE (whole chat list junk on every send/
            // receive once a link message exists): this used to call
            // clearLinkPreview() UNCONDITIONALLY before firing fetch() —
            // even when the URL was already resolved and sitting in
            // LinkPreviewFetcher's cache. clearLinkPreview() collapses the
            // card to zero height (requestLayoutIfSizeChanged() sees a
            // real size change), and fetch()'s callback — even on a pure
            // cache hit — always lands a frame later via mainHandler.post(),
            // never synchronously. So every rebind of this row replayed a
            // collapse-then-expand cycle. And this row DOES get rebound on
            // every unrelated send/receive: reanchorPagingToBottom()
            // invalidates the live PagingSource on every write, reloading
            // the whole visible page as fresh Message objects. That
            // per-row height thrash is exactly what forces RecyclerView to
            // reflow every row below it — the "puri chat list
            // flickering/junk" the moment a link exists anywhere onscreen.
            //
            // Fix: peek the cache synchronously FIRST. The overwhelmingly
            // common case — a link that already resolved once — renders
            // in the very same frame with no clear/collapse step at all.
            // Only a genuine cache miss (URL never fetched before) still
            // falls back to clearLinkPreview() + async fetch().
            com.callx.app.utils.LinkPreviewFetcher.Result cachedPreview =
                    com.callx.app.utils.LinkPreviewFetcher.peek(previewUrl);
            if (cachedPreview != null) {
                bindLinkPreviewResult(h, cv, ctx, previewUrl, cachedPreview);
            } else {
                cv.clearLinkPreview(); // genuinely nothing to show yet — fetch in flight
                com.callx.app.utils.LinkPreviewFetcher.fetch(previewUrl,
                        new com.callx.app.utils.LinkPreviewFetcher.Callback() {
                    @Override public void onResult(com.callx.app.utils.LinkPreviewFetcher.Result r) {
                        if (!previewUrl.equals(cv.getTag())) return; // recycled/rebound since this fetch started
                        bindLinkPreviewResult(h, cv, ctx, previewUrl, r);
                    }
                    @Override public void onError(String url) {
                        if (!previewUrl.equals(cv.getTag())) return;
                        cv.clearLinkPreview();
                    }
                });
            }
        }
    }

    private void bindCanvasMessage(@NonNull VH h, @NonNull Message m, int position) {
        final Context ctx = h.itemView.getContext();
        final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
        final int myToken = ++h.canvasBindToken;
        final boolean sent = currentUid != null && currentUid.equals(m.senderId);
        final boolean isRead = "read".equals(m.status);
        final boolean isDelivered = isRead || "delivered".equals(m.status);
        // Same "  ✏️ edited" suffix bindMessage() appends to tv_time — flows
        // through into whichever bind*() call below via this one string, so
        // it shows up for text/image/multi_media/deleted-placeholder alike.
        String timeStr = (m.timestamp != null && m.timestamp > 0)
                ? (Boolean.TRUE.equals(m.edited) ? formatTimeEdited(m.timestamp) : formatTime(m.timestamp)) : "";
        if (Boolean.TRUE.equals(m.edited) && timeStr.isEmpty()) timeStr = EDITED_SUFFIX;
        // FIX: tell the canvas view whether the "✏️ edited" suffix above is
        // actually present, so its onTouchEvent knows to treat the footer's
        // hit-rect as tappable (see setEdited() doc) — without this the
        // pencil tag drew fine but was never clickable and edit history
        // never opened.
        cv.setEdited(Boolean.TRUE.equals(m.edited));
        // Bubble tail on the first bubble of a run (must be set BEFORE the bind*() calls
        // below resolve the bubble drawable).
        cv.setBubbleTailForBind(isBubbleRunHead(position, m));
        final String type = m.type != null ? m.type : "text";
        // v829: one String switch (cached hashCode + 1 equals) instead of 12 sequential equals().
        boolean tImage = false, tMulti = false, tReel = false, tVideo = false, tAudio = false,
                tContact = false, tLocation = false, tGif = false, tSticker = false, tFile = false, tPoll = false;
        switch (type) {
            case "image": tImage = true; break;
            case "multi_media": tMulti = true; break;
            case "reel_share": case "reel_link": tReel = true; break;
            case "video": tVideo = true; break;
            case "audio": tAudio = true; break;
            case "contact": tContact = true; break;
            case "location": tLocation = true; break;
            case "gif": tGif = true; break;
            case "sticker": tSticker = true; break;
            case "file": tFile = true; break;
            case "poll": tPoll = true; break;
            default: break;
        }
        final boolean isImage = tImage, isMultiMedia = tMulti, isReelShare = tReel, isVideo = tVideo,
                isAudio = tAudio, isContact = tContact, isLocation = tLocation, isGif = tGif,
                isSticker = tSticker, isFile = tFile, isPoll = tPoll;
        // v1278 PERF (#3): first audio/video bubble -> tell the chat screen to attach the partner-playback listener (lazy, once)
        if ((isAudio || isVideo) && !mediaBubbleNotified && actionListener != null) {
            mediaBubbleNotified = true;
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PRES_TRIGGER);
            actionListener.onMediaBubbleBound();
        }
        final boolean isDeleted = Boolean.TRUE.equals(m.deleted);
        final boolean isStatusSeen = "status_seen".equals(m.type);
        final boolean isReelSeen = "reel_seen".equals(m.type);
        final boolean isSeen = isStatusSeen || isReelSeen;
        final boolean isCallEntry = "call_entry".equals(m.type);
        final boolean isViewOnceMsg = Boolean.TRUE.equals(m.viewOnce);
        final boolean isViewOnceExpiredState = isViewOnceMsg
                && com.callx.app.conversation.controllers.ChatViewOnceController.isExpired(m);
        final boolean isViewOnceWaiting = isViewOnceMsg && !isViewOnceExpiredState && sent;

        // ── Quick Forward Button — media/link messages pe dikhao ──────────
        // Mirrors the legacy btnQuickForward.setVisibility() rule (see
        // bindMessage() above) — same message types, plus "gif" (canvas-only
        // type, added after that legacy list was written). Never shown for
        // deleted placeholders, view-once cards, seen-bubbles, or call-entry
        // pills — none of those were forwardable in the legacy path either.
        boolean showFwd = !isDeleted && !isViewOnceMsg && !isSeen && !isCallEntry
                && (isImage || isVideo || isAudio || isFile || isReelShare || isMultiMedia || isGif || isSticker
                    || ("text".equals(type) && textHasUrl(m)));
        cv.setQuickForwardVisible(showFwd);

        final long _c0 = com.callx.app.debug.BubblePerfStats.t();
        // FIX: view-once tombstones (opened/expired/revoked) always carry deleted=true;
        // let them fall through to the view-once branch below so the Opened/Expired/
        // Removed card renders instead of the generic "deleted" placeholder.
        if (isDeleted && !isViewOnceMsg) {
            // Mirrors bindMessage()'s deleted-message branch: always the
            // plain-text placeholder, regardless of the message's original
            // type — no media/group content is ever shown once deleted.
            String placeholder = sent ? "You deleted this message" : "This message was deleted";
            // v971: style first, then ONE bind (was bind() as normal text, then setDeletedStyle(true) = 2 passes).
            // v973: a deleted bubble shows no ticks, so tick/status flips must never invalidate it -> constant false/false
            cv.bindDeleted(placeholder, timeStr, sent, false, false);
            // Deleted placeholders are always short — clear any leftover
            // read-more state from a recycled holder.
            cv.setTextExpanded(false);
            cv.setReadMoreListener(null);
        } else if (isViewOnceMsg) {
            // Mirrors the legacy bindViewOnceSentWaiting/bindViewOnceSent/
            // bindViewOnceExpired trio (Feature 13) — same 3 states, just
            // pushed through cv.bindViewOnce() instead of item_view_once_*
            // .xml inflate. Time text always plain "h:mm a" here (no
            // "edited" suffix — view-once messages can't be edited).
            String voTime = (m.timestamp != null && m.timestamp > 0) ? formatTime(m.timestamp) : "";
            if (isViewOnceExpiredState) {
                String expiredLabel;
                boolean showOpenedAt;
                String openedAtText = "";
                if (com.callx.app.conversation.controllers.ChatViewOnceController.isTimerExpired(m)) {
                    expiredLabel = "Expired";
                    showOpenedAt = false;
                } else if (com.callx.app.conversation.controllers.ChatViewOnceController.isRevoked(m)) {
                    expiredLabel = "Removed";
                    showOpenedAt = false;
                } else {
                    expiredLabel = "Opened";
                    showOpenedAt = sent && m.openedAt != null;
                    if (showOpenedAt) {
                        // PERF: cached formatter — was `new SimpleDateFormat(...)` per bind
                        openedAtText = "Opened \u00b7 " + formatViewOnceTime(m.openedAt);
                    }
                }
                cv.bindViewOnce(com.callx.app.conversation.canvas.MessageBubbleCanvasView.VIEW_ONCE_EXPIRED,
                        null, expiredLabel, openedAtText, showOpenedAt, voTime, sent);
                // v1372: opened/expired/revoked -> nothing of it may stay in the RAM prefetch
                com.callx.app.conversation.controllers.ViewOnceRamPrefetch.release(m.messageId != null ? m.messageId : m.id);
            } else if (isViewOnceWaiting) {
                cv.bindViewOnce(com.callx.app.conversation.canvas.MessageBubbleCanvasView.VIEW_ONCE_WAITING,
                        null, null, null, false, voTime, true);
            } else {
                cv.bindViewOnce(com.callx.app.conversation.canvas.MessageBubbleCanvasView.VIEW_ONCE_RECEIVED,
                        buildTypeHint(m.type), null, null, false, voTime, false);
                // v1372: start the RAM-only image prefetch so the tap opens instantly (idempotent + capped)
                com.callx.app.conversation.controllers.ViewOnceRamPrefetch.maybePrefetch(cv.getContext(), m, cv);
            }
            cv.setDeletedStyle(false);
        } else if (isSeen) {
            // Mirrors the legacy bindStatusSeenBubble/bindReelSeenBubble
            // pair (system event rows) — same avatar + optional thumbnail
            // + sender-name-in-groups + time, just pushed through
            // cv.bindSeenBubble()/setSeenAvatarBitmap()/setSeenThumbBitmap()
            // instead of CircleImageView/ImageView/TextView calls.
            String seenTime = (m.timestamp != null && m.timestamp > 0) ? formatTime(m.timestamp) : "";
            final String thumbUrl = isReelSeen
                    ? (m.reelThumbUrl != null ? m.reelThumbUrl : "")
                    : (m.statusThumbUrl != null ? m.statusThumbUrl : "");
            // WhatsApp-level: prefer the self-contained embedded copy (see
            // ThumbnailEmbedder / ReelSeenTracker / StatusSeenTracker) —
            // renders from local bytes, unaffected by the source reel/status
            // later expiring or being deleted. thumbUrl above stays as the
            // fallback for older messages that only carry a URL.
            final String thumbB64 = isReelSeen ? m.reelThumbBase64 : m.statusThumbBase64;
            final boolean hasThumbB64 = thumbB64 != null && !thumbB64.isEmpty();
            final boolean hasThumb = hasThumbB64 || !thumbUrl.isEmpty();
            final String senderNameForSeen = (isGroup && m.senderName != null && !m.senderName.isEmpty())
                    ? m.senderName : null;
            // Batched reel-seen bubbles carry their display text directly in
            // m.text (e.g. "Watched 5 of your reels" — see ReelSeenTracker).
            // status_seen and legacy single-reel rows leave m.text as the
            // plain default, so we only pass it through as an override for
            // reel_seen — everything else keeps the static label.
            final String seenLabelOverride = (isReelSeen && m.text != null && !m.text.isEmpty())
                    ? m.text : null;
            cv.bindSeenBubble(isReelSeen, null, null, hasThumb, senderNameForSeen, seenTime, seenLabelOverride);
            cv.setDeletedStyle(false);

            final String avatarUrl = m.senderPhoto != null ? m.senderPhoto : "";
            if (!avatarUrl.isEmpty()) {
                // FIX (avatar-optimization — reuse core pipeline): was a
                // flat, un-tiered Glide load into this adapter's own
                // private AVATAR_BITMAP_CACHE — completely disconnected
                // from ChatAvatarBinder's ChatAvatarL2Cache/L3 + CDN
                // analytics every other chat avatar surface shares (same
                // fix already applied to the contact-share bubble above).
                // No avatarVersion tracked for senderPhoto, so unversioned
                // (0L), same as that fix. SEEN_AVATAR_TIER (36dp) keeps the
                // real display size instead of TIER_INLINE's default 24dp.
                com.callx.app.cache.ChatAvatarBinder.bindBitmap(ctx, avatarUrl, 0L, SEEN_AVATAR_TIER, resource -> {
                    if (h.canvasBindToken != myToken) return;
                    cv.setSeenAvatarBitmap(resource);
                });
            }
            if (hasThumb) {
                // FIX: same root cause as the reel-share 330×474 thumb flicker —
                // no cache check meant EVERY bind (including a plain scroll-recycle,
                // and every rebind of an on-screen seen-bubble row that a new
                // message send/receive elsewhere in the list triggers) unconditionally
                // re-fired an async Glide load, guaranteeing a blank/junk frame on
                // this thumbnail before the image popped back in. Now checks
                // Seen-thumb pool synchronously first, same as the other
                // seen-bubble path.
                // PERF: decode at the real 120×80dp display size (see
                // seenThumbPxW/H()) instead of a hardcoded 240×240 square —
                // that was 2x-oversized on width and ~3x-oversized on
                // height versus the actual non-square thumb slot.
                final int seenThumbPxW = seenThumbPxW(ctx);
                final int seenThumbPxH = seenThumbPxH(ctx);
                if (hasThumbB64) {
                    String b64PoolKey = poolKey("b64:" + thumbB64.hashCode(), seenThumbPxW, seenThumbPxH);
                    decodeB64ThumbAsync(thumbB64, b64PoolKey, SEEN_THUMB_BITMAP_CACHE, decoded -> {
                        if (h.canvasBindToken != myToken) return;
                        cv.setSeenThumbBitmap(decoded);
                    });
                } else {
                android.graphics.Bitmap seenThumbHit = SEEN_THUMB_BITMAP_CACHE.get(poolKey(thumbUrl, seenThumbPxW, seenThumbPxH));
                if (seenThumbHit != null && !seenThumbHit.isRecycled()) {
                    dashboardRecordHit(ctx, thumbUrl);
                    cv.setSeenThumbBitmap(seenThumbHit);
                } else {
                    glide(ctx).asBitmap().load(thumbUrl).apply(THUMB_RGB565)
                            .override(seenThumbPxW, seenThumbPxH).centerCrop()
                            .listener(com.callx.app.cache.CacheDashboardStats.glideListener(
                                    ctx, thumbUrl))
                            .into(h.prepareBitmapTarget(glide(ctx), TARGET_CANVAS_SEEN,
                                    new BitmapReadyCallback() {
                                @Override public void onReady(@NonNull Bitmap resource) {
                                    putBitmapSafely(SEEN_THUMB_BITMAP_CACHE, poolKey(thumbUrl, seenThumbPxW, seenThumbPxH), resource);
                                    dashboardRecordDecoded(ctx, thumbUrl, resource);
                                    if (h.canvasBindToken != myToken) return;
                                    cv.setSeenThumbBitmap(resource);
                                }
                            }, new BitmapClearedCallback() {
                                @Override public void onCleared() {
                                    if (h.canvasBindToken != myToken) return;
                                    cv.setSeenThumbBitmap(null);
                                }
                            }));
                }
                }
            }
        } else if (isCallEntry) {
            // Mirrors the legacy bindCallEntryBubble() exactly — same
            // icon/label/color/alignment logic, just pushed through
            // cv.bindCallEntry() instead of tv_call_entry_icon/label/time
            // + ll_call_entry_pill's gravity flip.
            boolean isVideoCall = "video".equals(m.fileName);
            boolean isMissed    = "missed".equals(m.text);
            String icon = isVideoCall ? "\uD83D\uDCF9" : "\uD83D\uDCDE";
            String label;
            int labelColor;
            if (isMissed) {
                if (sent) {
                    label = isVideoCall ? "No answer (video)" : "No answer";
                } else {
                    label = isVideoCall ? "Missed video call" : "Missed call";
                }
                labelColor = 0xFFFF5555;
            } else {
                String durStr = "";
                if (m.duration != null && m.duration > 0) {
                    durStr = " \u2022 " + formatVoiceDuration(m.duration);
                }
                if (sent) {
                    label = isVideoCall ? ("Video call" + durStr) : ("Audio call" + durStr);
                } else {
                    label = isVideoCall ? ("Incoming video call" + durStr) : ("Incoming call" + durStr);
                }
                labelColor = 0xFFFFFFFF;
            }
            String callTime = (m.timestamp != null && m.timestamp > 0) ? formatTime(m.timestamp) : "";
            cv.bindCallEntry(icon, label, labelColor, callTime, sent);
            cv.setDeletedStyle(false);
        } else if (isMultiMedia) {
            final java.util.List<java.util.Map<String, Object>> items = m.mediaItems;
            final int total = items != null ? items.size() : 0;
            int visible = Math.min(total, com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE);
            // v1056: GridItem list + per-cell decode px are memoized on the Message (keyed by mediaItems identity +
            // size + density) -> a scroll-back rebind allocates/computes nothing here.
            final GroupBindCache gbc = groupBindCache(ctx, m, items);
            final java.util.List<com.callx.app.conversation.canvas.GridItem> gridItems = gbc.grid;
            cv.bindMediaGroup(gridItems, m.caption, timeStr, sent, isRead, isDelivered);
            cv.setDeletedStyle(false); // clears any italic/dim state a recycled view carried from a deleted message
            wireCaptionReadMore(h, cv, m.messageId); // caption read-more/read-less

            // Per-cell thumbnail load, plus (received-only) the manual
            // download-gate flagging — mirrors MediaGroupLayoutHelper's
            // buildCell(): an already-cached image cell loads its sharp
            // local copy straight away with no gate; an un-cached one
            // shows a lightweight thumb and gets marked pending so
            // setGroupDownloadGate() can put up the master pill.
            // v1056: sent groups never mark cells pending -> share one immutable all-false array (the view only reads it).
            boolean[] cellPending = sent ? GROUP_ALL_FALSE : new boolean[visible];
            final int[][] gcAll = gbc.px;   // one layout pass for the whole album (memoized)
            // v1056: identical rebind of an album whose cells are all already decoded and which has no armed
            // download gate: the view kept its bitmaps/shaders/gate state, so there is nothing to load, probe or
            // re-arm. (Anything partial / gated still takes the full path below, exactly as before.)
            final boolean groupReuse = cv.wasLastGroupBindIdentical() && cv.areGroupBitmapsReady()
                    && !cv.isGroupGateActive();
            for (int i = 0; i < (groupReuse ? 0 : visible); i++) {
                java.util.Map<String, Object> item = items.get(i);
                Object urlObj = item.get("url");
                Object thumbObj = item.get("thumbUrl");
                Object mtObj = item.get("mediaType");
                String cellUrl = urlObj instanceof String ? (String) urlObj : "";
                String cellThumb = thumbObj instanceof String ? (String) thumbObj : "";
                String mediaType = mtObj instanceof String ? (String) mtObj : "image";
                boolean isImageCell = "image".equals(mediaType);
                boolean isAudioOrFileCell = "audio".equals(mediaType) || "file".equals(mediaType);
                final int cellIndex = i;

                // Audio/file cells have no thumbnail — MediaGroupRenderer
                // draws an icon+label placeholder for them directly, so skip
                // the Glide load entirely and never mark them pending (no
                // manual download gate for these, same as the legacy
                // MediaGroupLayoutHelper.buildCell() isAudio||isFile branch,
                // which never wires a download overlay for those cells).
                if (isAudioOrFileCell) continue;

                java.io.File cachedFile = (!sent && isImageCell && !cellUrl.isEmpty())
                        ? getCachedFileFast(ctx, cellUrl) : null;
                if (sent && isImageCell) cachedFile = sentCellFile(ctx, item, cellUrl); // v1321: MediaCache copy of the sent file, else local path

                String loadUrl;
                if (cachedFile != null) {
                    loadUrl = null; // loaded from the local File below instead
                } else if (!cellThumb.isEmpty()) {
                    loadUrl = cellThumb;
                } else if (isImageCell && !cellUrl.isEmpty()) {
                    // v1321: also for SENT cells with no local file/thumb (was the raw full-res url below).
                    // No thumbUrl on a received image — same fallback
                    // MediaGroupLayoutHelper uses: a derived low-res
                    // Cloudinary transform instead of the raw full url.
                    // PERF: explicit "webp" instead of "auto" — f_auto is a
                    // per-request content-negotiation guess (usually WebP/
                    // AVIF but not guaranteed), whereas forcing webp here
                    // gives a predictable, always-smaller (~30% vs JPEG)
                    // thumbnail payload for every chat bubble.
                    // v1060: size by the REAL cell px (bucketed so the CDN keeps few variants) and keep the aspect
                    // (c_limit) — was a fixed 200px square c_fill, upscaled 2-4x into big cells and cropped twice.
                    loadUrl = albumDerivedThumbUrl(cellUrl, gcAll[Math.min(cellIndex, gcAll.length - 1)],
                            com.callx.app.conversation.canvas.MediaGroupLayout.aspectOf(item));
                    if (!sent) cellPending[i] = true;
                } else {
                    loadUrl = cellUrl;
                }
                if (!sent && isImageCell && cachedFile == null && !cellUrl.isEmpty() && !cellThumb.isEmpty()) {
                    cellPending[i] = true; // has a thumb to show, but full-res still needs downloading
                }

                // PERF ADV: real per-cell px target instead of a flat 240×240
                // — see groupCellPx() above. `total` (not `visible`) is the
                // actual item count so a >9-item group still decodes at the
                // true 3×3 78dp slot for its visible cells.
                final int[] gcPx = gcAll[Math.min(cellIndex, gcAll.length - 1)];

                if (cachedFile != null) {
                    // FIX: same flicker root cause as reel-share/seen-bubble —
                    // grid cells had zero cache check, so every rebind of a
                    // media-group row (scroll, or a new message elsewhere
                    // triggering a rebind of this visible row) blanked every
                    // cell in the grid for a frame before Glide redecoded it.
                    // Pool key now carries the target px size (it varies by
                    // cell now, not a constant 240×240) so the same file
                    // reused across different grid slots/layouts can't hit a
                    // wrong-size cached bitmap.
                    final String cellPoolKey = cachedFile.getAbsolutePath() + gbc.sfx[Math.min(cellIndex, gbc.sfx.length - 1)];
                    android.graphics.Bitmap cellHit = MEDIA_GRID_BITMAP_CACHE.get(cellPoolKey);
                    if (cellHit != null && !cellHit.isRecycled()) {
                        cv.setMediaGroupBitmap(cellIndex, cellHit);
                    } else {
                        h.cancelCellFile(glide(ctx), cellIndex);
                        // v829: local cell -> app-owned decode (no Glide pool bitmap, no main-thread copy);
                        // falls back to the Glide path inside loadFileBitmap() on decode failure.
                        loadFileBitmap(ctx, h, TARGET_MEDIA_GRID_BASE + cellIndex, cachedFile,
                                gcPx[0], gcPx[1], true, myToken,
                                new BitmapReadyCallback() {
                                    @Override public void onReady(@NonNull Bitmap resource) {
                                        putBitmapSafely(MEDIA_GRID_BITMAP_CACHE, cellPoolKey, resource);
                                        if (h.canvasBindToken != myToken) return;
                                        cv.setMediaGroupBitmap(cellIndex, resource);
                                    }
                                }, new BitmapClearedCallback() {
                                    @Override public void onCleared() {
                                        if (h.canvasBindToken != myToken) return;
                                        cv.setMediaGroupBitmap(cellIndex, null);
                                    }
                                });
                    }
                } else if (loadUrl != null && !loadUrl.isEmpty()) {
                    final String finalLoadUrl = loadUrl;
                    final String remoteKey = finalLoadUrl + gbc.sfx[Math.min(cellIndex, gbc.sfx.length - 1)]; // == poolKey(url,w,h)
                    android.graphics.Bitmap cellHit = MEDIA_GRID_BITMAP_CACHE.get(remoteKey);
                    if (cellHit != null && !cellHit.isRecycled()) {
                        cv.setMediaGroupBitmap(cellIndex, cellHit);
                    } else {
                        final java.lang.Runnable legacyLoad = new java.lang.Runnable() {
                            @Override public void run() {
                                if (h.canvasBindToken != myToken) return;
                                glide(ctx).asBitmap().load(finalLoadUrl).apply(THUMB_RGB565).override(gcPx[0], gcPx[1]).centerCrop()
                                        .into(h.prepareBitmapTarget(glide(ctx), TARGET_MEDIA_GRID_BASE + cellIndex,
                                                new BitmapReadyCallback() {
                                            @Override public void onReady(@NonNull Bitmap resource) {
                                                putBitmapSafely(MEDIA_GRID_BITMAP_CACHE, remoteKey, resource);
                                                if (h.canvasBindToken != myToken) return;
                                                cv.setMediaGroupBitmap(cellIndex, resource);
                                            }
                                        }, new BitmapClearedCallback() {
                                            @Override public void onCleared() {
                                                if (h.canvasBindToken != myToken) return;
                                                cv.setMediaGroupBitmap(cellIndex, null);
                                            }
                                        }));
                            }
                        };
                        if (isHttpUrl(finalLoadUrl)) {
                            // v1321: remote thumb -> Glide only DOWNLOADS (disk cache, LOW priority), then our own cover decode
                            // (exact cell px, owned bitmap) lands in MEDIA_GRID_BITMAP_CACHE like local cells -> every scroll-back
                            // rebind is a sync pool hit (Glide HARDWARE results were never poolable).
                            h.cancelBitmapSlot(glide(ctx), TARGET_MEDIA_GRID_BASE + cellIndex);
                            glide(ctx).downloadOnly().load(finalLoadUrl)
                                    .into(h.prepareCellFile(glide(ctx), cellIndex, new VH.CellFileTarget.Ready() {
                                @Override public void onFile(@NonNull java.io.File f) {
                                    if (h.canvasBindToken != myToken) return;
                                    BubbleBitmapPipeline.decodeFileCover(f, gcPx[0], gcPx[1],
                                            () -> h.canvasBindToken == myToken,
                                            new BubbleBitmapPipeline.Callback() {
                                        @Override public void onDecoded(@NonNull Bitmap owned) {
                                            putBitmapSafely(MEDIA_GRID_BITMAP_CACHE, remoteKey, owned);
                                            if (h.canvasBindToken != myToken) return;
                                            cv.setMediaGroupBitmap(cellIndex, owned);
                                        }
                                        @Override public void onFailed() { legacyLoad.run(); }
                                    });
                                }
                                @Override public void onFail() { /* leave the placeholder, same as a failed Glide load */ }
                            }));
                        } else {
                            h.cancelCellFile(glide(ctx), cellIndex);
                            legacyLoad.run();   // content:// / file:// thumbs of a just-sent album keep the Glide path
                        }
                    }
                }
            }
            // For sent groups this is an all-false array (gate stays inert,
            // unchanged behavior); for received groups it arms the master
            // "Download N photos" pill iff at least one cell is pending.
            // Total size on the pill only when EVERY pending cell reports its sent-time fileSize
            // (a partial sum would understate the download).
            long pendingBytes = 0L;
            boolean allSizesKnown = true;
            boolean anyPending = false;
            for (int pi = 0; pi < (groupReuse ? 0 : visible); pi++) {
                if (!cellPending[pi]) continue;
                anyPending = true;
                Object fs = items.get(pi).get("fileSize");
                long fb = fs instanceof Number ? ((Number) fs).longValue() : 0L;
                if (fb > 0) pendingBytes += fb; else { allSizesKnown = false; break; }
            }
            if (!groupReuse) {
                cv.setGroupDownloadGate(cellPending,
                        anyPending && allSizesKnown ? formatFileSize(pendingBytes) : null);
            }
            // v1321: received album = same auto-download policy as a single image (MediaAutoDownloadPolicy "image",
            // e.g. Wi-Fi only) -> cells become local without a tap. Only FRESH albums (history is never bulk-downloaded),
            // once per url per process, through the shared max-3 MediaDownloadQueue. Policy "never" / mobile data keeps
            // the manual pill exactly as before.
            if (!groupReuse && !sent && anyPending && isFreshAlbum(m)
                    && MediaAutoDownloadPolicy.shouldAutoDownload(ctx, "image")) {
                for (int ai = 0; ai < visible; ai++) {
                    if (!cellPending[ai]) continue;
                    final java.util.Map<String, Object> ait = items.get(ai);
                    final Object au = ait != null ? ait.get("url") : null;
                    if (!(au instanceof String) || ((String) au).isEmpty()) continue;
                    if (ALBUM_AUTO_TRIED.put((String) au, Boolean.TRUE) != null) continue;
                    downloadGroupCell(ctx, h, cv, myToken, ait, ai, items);
                }
            }
            // v603: a SENT group that is still uploading (spinner/% per cell) or has failed cells (retry
            // arrow) — restored here after a rebind/scroll the same way a sent image's gate is.
            applyGroupUploadState(cv, m, sent, false);
        } else if (isImage) {
            final String fullUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
            // Known width/height captured at send time (see ChatMediaController)
            // beats waiting for Glide to decode — sizes the bubble correctly on
            // the very first layout pass even for images never seen before.
            // Advance #6: prefer the precomputed m.mediaAspectRatio (set once
            // at Room-insert time by MessageEntityMapper.fromModel — see that
            // field's javadoc) over re-deriving the division on every single
            // bind/rebind; fall back to computing it here only for a Message
            // that hasn't round-tripped through Room yet (e.g. this session's
            // own optimistic local-send object).
            float knownRatio = (m.mediaAspectRatio != null && m.mediaAspectRatio > 0f)
                    ? m.mediaAspectRatio
                    : (m.mediaWidth != null && m.mediaHeight != null
                            && m.mediaWidth > 0 && m.mediaHeight > 0)
                    ? (float) m.mediaWidth / m.mediaHeight : 0f;
            cv.bindMedia(null, m.caption, timeStr, sent, isRead, isDelivered, fullUrl, knownRatio);
            cv.setDeletedStyle(false); // clears any italic/dim state a recycled view carried from a deleted message
            wireCaptionReadMore(h, cv, m.messageId); // caption read-more/read-less

            // Feature: Voice Caption on Photo (Canvas) — attach/clear the
            // play-badge overlay. Icon state (isThisPlaying) mirrors
            // bindVoiceOnImage()'s own check: whether THIS message's voice
            // note is the one currently playing through the adapter's
            // shared MediaPlayer.
            boolean hasVoiceCaption = m.voiceUrl != null && !m.voiceUrl.isEmpty();
            if (hasVoiceCaption) {
                long voiceMs = m.voiceDuration != null ? m.voiceDuration : 0L;
                // PERF ULTRA: was String.format()'d fresh on every bind — see
                // formatVoiceDuration()'s cache doc above.
                String voiceDurText = formatVoiceDuration(voiceMs);
                cv.setVoiceCaption(m.voiceUrl, voiceDurText);
                final String capMid = midOf(m);
                if (player == null && capMid != null) {   // v1347: chat re-opened while this caption clip plays in the app-wide player
                    final GlobalVoicePlaybackManager gmC = GlobalVoicePlaybackManager.getInstance();
                    if (gmC.hasActiveMessage() && gmC.isActiveMessage(capMid)) adoptGlobalPlayer(h, m, h.getAdapterPosition());
                }
                final boolean capLive = isPlayingHolder(h);
                if (capLive) { playingVH = h; playingPos = h.getAdapterPosition(); }   // the tick follows the live bubble
                else if (playingVH == h) playingVH = null;
                boolean isThisVoicePlaying = capLive && isPlayerPlaying;
                cv.setAudioPlaying(isThisVoicePlaying);
                scheduleVoicePrefetch(h, m); // v847: warm the (tiny) clip so tap-to-sound is instant

                // BUG FIX: this used to auto-play the receiver's voice
                // caption once per message (walkie-talkie style). Removed —
                // it was firing again on every fresh chat-screen open (the
                // dedupe set lived on the adapter instance, which gets
                // recreated each time ChatActivity is), so a caption the
                // user had already heard kept re-downloading/decrypting/
                // playing itself unprompted. Tap-to-play only now, same as
                // a standalone voice message.
            } else {
                cv.setVoiceCaption(null, null);
            }

            // WhatsApp-style local-first media bubble: this SENT image was
            // just picked and is still uploading (or its upload failed) —
            // see ChatMediaController#uploadAndSend()'s insertLocalPendingMedia()
            // call. Neither case has a real mediaUrl yet, so render straight
            // from the local file the user picked, with an upload spinner /
            // tap-to-retry gate, instead of falling through to the normal
            // Glide-from-remote-URL path below.
            boolean localPendingMedia = sent && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                    && (fullUrl == null || fullUrl.isEmpty());
            if (localPendingMedia) {
                cv.clearMediaDownloadGate();
                h.imageBindFireToken = myToken;
                h.imageBindAspectCacheKey = null; // local pending preview — no aspect caching here
                h.imageBindPoolKey = null;        // not pool-worthy — still uploading, url may change
                final android.net.Uri pendingUri = android.net.Uri.parse(m.mediaLocalPath);
                final java.io.File pendingFile = BubbleBitmapPipeline.asLocalFile(pendingUri);
                if (pendingFile != null) {
                    // PERF (v611): plain local file → owned background decode.
                    loadMainImageOwned(ctx, h, pendingFile, myToken, null, null);
                } else {
                    glide(ctx).asBitmap()
                            .load(pendingUri)
                            .apply(THUMB_RGB565)
                            .override(thumbPx(ctx), thumbPx(ctx))
                            .into(h.getOrCreateImageBindTarget());
                }

                String mid = m.messageId != null ? m.messageId : m.id;
                if ("failed".equals(m.status)) {
                    uploadProgressTracker.clear(mid);
                    cv.setMediaUploadFailedGate(failedUploadLabel(ctx, mid));
                } else {
                    // Reuses the RECEIVED-side download spinner ring for the
                    // SENT-side upload — same visual language, opposite
                    // direction. Restores the last known % if this row was
                    // scrolled off-screen and back mid-upload.
                    applyUploadGate(ctx, cv, mid);
                }
            } else {
            // Mirrors bindDownloadOverlay(): sent images (and any received
            // image already local) load straight away; a not-yet-cached
            // RECEIVED image shows the manual download gate instead (idle
            // pill, or a live spinner/percentage if a download from an
            // earlier bind is still in flight) until the person taps it.
            java.io.File cachedFile = (!sent && fullUrl != null && !fullUrl.isEmpty())
                    ? getCachedFileFast(ctx, fullUrl) : null;

            // WhatsApp-style local-first render: a SENT image whose original
            // local file is still on the phone renders straight from it —
            // full quality, no network — instead of the (possibly
            // compressed) Cloudinary mediaUrl. The instant the user deletes
            // it from their device this naturally falls back to fullUrl,
            // since the cache entry gets recomputed on the next fresh path.
            // Availability is checked off the main thread (see
            // checkLocalAvailabilityAsync) so this never blocks a bind.
            String mid0 = m.messageId != null ? m.messageId : m.id;
            boolean useLocalSent = sent && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                    && Boolean.TRUE.equals(checkLocalAvailabilityAsync(ctx, m.mediaLocalPath, mid0));

            if (sent || cachedFile != null) {
                cv.clearMediaDownloadGate();
                Object loadSrc = useLocalSent ? android.net.Uri.parse(m.mediaLocalPath)
                        : (cachedFile != null ? cachedFile : fullUrl);
                if (loadSrc != null) {
                    // PERF #1: check in-memory Bitmap pool before firing a Glide decode.
                    // BUG FIX: this used to always key the pool by fullUrl, even when
                    // useLocalSent was true — so a SENT bubble whose original file is
                    // still on the phone could get served a stale bitmap that some
                    // earlier bind had decoded from the (possibly compressed) remote
                    // URL, silently breaking the "local-first, full quality, as long
                    // as it's on the device" guarantee above. Local-first renders now
                    // get their own pool key (the local path) so they never collide
                    // with — or get shadowed by — remote-keyed pool entries.
                    final String poolKey = useLocalSent ? m.mediaLocalPath
                            : (fullUrl != null ? fullUrl : "");
                    android.graphics.Bitmap poolHit = poolKey.isEmpty() ? null
                            : MEDIA_BITMAP_CACHE.get(poolKey);
                    if (poolHit != null && !poolHit.isRecycled()) {
                        if (poolHit.getHeight() > 0) {
                            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                    .cacheAspectRatio(fullUrl, (float) poolHit.getWidth() / poolHit.getHeight());
                        }
                        dashboardRecordHit(ctx, poolKey);
                        cv.setMediaBitmap(poolHit);
                    } else {
                    // PERF ADV: this image has no known width/height metadata
                    // (legacy message, or resolution failed at send time) and
                    // MEDIA_ASPECT_CACHE has nothing either (bindMedia() above
                    // already checked both) — the bubble is currently showing
                    // the square/4:3 placeholder and will only relayout once
                    // the FULL Glide decode below (downsample + RGB565
                    // convert) finishes. loadSrc is already a local File/Uri
                    // here (sent, or received+cached), so a header-only
                    // dimension read resolves in a fraction of that time —
                    // fire it in parallel so the bubble can relayout to its
                    // correct proportions well before the full bitmap is
                    // ready, shrinking the visible square→real "pop" down to
                    // roughly a header read instead of a full decode. No-op
                    // (checked inside applyKnownAspectRatioEarly) if the ratio
                    // becomes known some other way first.
                    if (knownRatio <= 0f && (loadSrc instanceof java.io.File || loadSrc instanceof android.net.Uri)) {
                        resolveAspectRatioEarly(ctx, loadSrc, fullUrl, cv, h, myToken);
                    }
                    // PERF #4: use density-aware thumb size instead of hard-coded 480px
                    final java.io.File ownedSrc = BubbleBitmapPipeline.asLocalFile(loadSrc);
                    if (ownedSrc != null) {
                        // PERF (v611): local file (received+cached, or sent+local) →
                        // owned background decode: no Glide pool bitmap, no main-thread
                        // cache copy, HARDWARE/RGB_565 chosen by the pipeline. Remote
                        // URLs (sent, not yet local) still go through Glide below.
                        loadMainImageOwned(ctx, h, ownedSrc, myToken, fullUrl, poolKey);
                    } else {
                    h.imageBindFireToken = myToken;
                    h.imageBindAspectCacheKey = fullUrl;
                    h.imageBindPoolKey = poolKey;
                    glide(ctx).asBitmap()
                            .load(loadSrc)
                            .apply(THUMB_RGB565)
                            .override(thumbPx(ctx), thumbPx(ctx))
                            .into(h.getOrCreateImageBindTarget());
                    }
                    }
                }
            } else if (fullUrl != null && !fullUrl.isEmpty()) {
                // ── BlurHash placeholder: show a blurred color preview the instant
                // the bubble appears, before any network download starts. ─────────
                // Media E2E (image): m.blurHash is intentionally left blank on
                // these messages (see ChatMediaController / Message#mediaKeyEnc)
                // — the placeholder string instead travels inside the encrypted
                // key envelope, so decrypt it here rather than reading m.blurHash.
                String blurHash = m.blurHash;
                boolean blurHashPending = false;
                if (!sent && m.mediaKeyEnc != null) {
                    // v426 PERF: cache hit = free; miss = off-main-thread
                    // decrypt on the partner's FIFO bucket (see
                    // resolveImageBlurHashAsync). Never decrypt on the main thread.
                    String peek = peekEnvelopeBlurHash(m);
                    if (peek == null) blurHashPending = true;
                    else blurHash = peek.isEmpty() ? null : peek;
                }
                if (blurHashPending) {
                    resolveImageBlurHashAsync(ctx, m, h, myToken, hash -> {
                        if (hash == null || hash.isEmpty()) return;
                        // isLowResPlaceholder=true — see the sync path below.
                        ThumbHashPlaceholder.getAsync(hash, 32, 32, placeholder -> {
                            if (h.canvasBindToken != myToken) return;
                            if (placeholder != null) cv.setMediaBitmap(placeholder, true);
                        });
                    });
                } else if (blurHash != null && !blurHash.isEmpty()) {
                    // Migrated from BlurHash → ThumbHash; ThumbHashPlaceholder
                    // returns null (falls through, no crash) for any leftover
                    // BlurHash-format strings on old in-flight/history messages.
                    // PERF #4: getAsync — an L1 hit still applies inline/instant
                    // (same as before), a miss decodes off-main and posts back;
                    // canvasBindToken guard skips a stale result if this row
                    // got recycled/rebound before the decode finished.
                    ThumbHashPlaceholder.getAsync(blurHash, 32, 32, placeholder -> {
                        if (h.canvasBindToken != myToken) return;
                        // isLowResPlaceholder=true — lets MediaRenderer apply its adaptive
                        // extra-blur pass scaled to this bubble's actual size (see
                        // MediaRenderer#resolvePlaceholderShaderSource).
                        if (placeholder != null) cv.setMediaBitmap(placeholder, true);
                    });
                }

                // ── WebP thumb stage removed (v419) ────────────────────────
                // Used to Glide-load m.thumbnailUrl (or decrypt an inline
                // envelope thumb) here as a low-res upgrade over the
                // ThumbHash placeholder above. New sends never populate
                // either one anymore (see ChatMediaController), so there is
                // nothing to load — the ThumbHash placeholder stays up until
                // the full-res image finishes downloading (auto or on tap)
                // below. Old messages that still carry a thumbnailUrl/inline
                // thumb from before this migration just skip straight to the
                // same placeholder-then-full-image behavior.

                boolean isDownloading = downloadingMediaUrls.contains(fullUrl);
                if (isDownloading) {
                    cv.setMediaDownloadGate(true, -1, null);
                } else if (MediaAutoDownloadPolicy.shouldAutoDownload(ctx, "image")) {
                    // ── Auto-download on WiFi (or per user policy) ─────────────
                    // Enqueue through the network-aware receiver download queue so
                    // we cap at 3 concurrent downloads even when many images are
                    // visible at once.
                    downloadingMediaUrls.add(fullUrl);
                    h.autoDlUrl = fullUrl; // v426: lets onViewRecycled() drop this download if it never started
                    cv.setMediaDownloadGate(true, 0, null);
                    final String capturedUrl = fullUrl;
                    // Media E2E v2 (v375: moved OFF the main thread — see
                    // resolveFullMediaKeyAsync's javadoc). Resolves both the
                    // derived full-purpose key AND its ciphertext digest
                    // (WhatsApp-style file-hash check — see MediaE2ECrypto /
                    // MediaCache#getWithProgress); null (either from a
                    // pre-E2E legacy message or a plaintext/no-digest
                    // envelope) just means MediaCache.getWithProgress falls
                    // back to its old plaintext behavior / skips the digest
                    // check, same as before.
                    resolveFullMediaKeyAsync(ctx, m, sent, h, myToken, (autoDlKey, autoDlDigest) -> {
                    MediaDownloadQueue.getInstance(ctx).enqueue(capturedUrl, null, () -> {
                        // Progressive-JPEG sharpen-while-downloading — see the
                        // matching comment on the manual-tap path
                        // (onMediaDownloadClick) above. autoDlKey null means
                        // this image is plaintext (or a legacy pre-E2E
                        // message), so the Cloudinary progressive-delivery
                        // transform is safe to request; capturedUrl itself
                        // stays the cache/dedupe key either way.
                        final String autoFetchUrl = (autoDlKey == null)
                                ? com.callx.app.utils.CloudinaryUploader.deriveProgressiveFullUrl(capturedUrl)
                                : capturedUrl;
                        // Advance #5: same Range-preview race as the manual
                        // tap-to-download path above — plaintext only, and
                        // guarded against clobbering a sharper frame that
                        // already landed.
                        final boolean[] autoFullyLoaded = {false};
                        if (autoDlKey == null) {
                            com.callx.app.utils.MediaCache.fetchEarlyPreview(autoFetchUrl, partial -> {
                                if (h.canvasBindToken != myToken || autoFullyLoaded[0]) return;
                                cv.setMediaBitmapPartial(partial);
                            });
                        }
                        com.callx.app.utils.MediaCache.getWithProgress(ctx, capturedUrl, autoFetchUrl, autoDlKey, autoDlDigest,
                                new com.callx.app.utils.MediaCache.ProgressCallback() {
                            @Override public void onProgress(int percent) {
                                if (h.canvasBindToken != myToken) return;
                                cv.setMediaDownloadGate(true, percent, null);
                            }
                            @Override public void onPartialBitmap(android.graphics.Bitmap partial) {
                                if (h.canvasBindToken != myToken) return;
                                autoFullyLoaded[0] = true;
                                cv.setMediaBitmapPartial(partial);
                            }
                            @Override public void onReady(java.io.File file) {
                                MediaDownloadQueue.getInstance(ctx).markComplete(capturedUrl);
                                downloadingMediaUrls.remove(capturedUrl);
                                autoFullyLoaded[0] = true;
                                if (h.canvasBindToken != myToken) return;
                                cv.clearMediaDownloadGate();
                                android.graphics.Bitmap poolHit =
                                        MEDIA_BITMAP_CACHE.get(capturedUrl);
                                if (poolHit != null && !poolHit.isRecycled()) {
                                    cv.setMediaBitmap(poolHit);
                                } else {
                                    // PERF (v611): owned background decode, pooled with no copy.
                                    loadFileBitmap(ctx, h, TARGET_AUTO_IMAGE, file, thumbPx(ctx), thumbPx(ctx), myToken,
                                            new BitmapReadyCallback() {
                                        @Override public void onReady(@NonNull android.graphics.Bitmap resource) {
                                            putBitmapSafely(MEDIA_BITMAP_CACHE, capturedUrl, resource);
                                            if (h.canvasBindToken != myToken) return;
                                            cv.setMediaBitmap(resource);
                                        }
                                    }, new BitmapClearedCallback() {
                                        @Override public void onCleared() {
                                            if (h.canvasBindToken != myToken) return;
                                            cv.setMediaBitmap(null);
                                        }
                                    });
                                }
                            }
                            @Override public void onError(String err) {
                                MediaDownloadQueue.getInstance(ctx).markComplete(capturedUrl);
                                downloadingMediaUrls.remove(capturedUrl);
                                if (h.canvasBindToken != myToken) return;
                                cv.setMediaDownloadGate(false, Integer.MIN_VALUE,
                                        "Tap to download");
                            }
                        });
                    });
                    }, () -> downloadingMediaUrls.remove(capturedUrl)); // end resolveFullMediaKeyAsync
                } else {
                    // Manual download: show size label on the idle pill —
                    // PERF: use the size already captured at send time
                    // (m.fileSize, same pattern as the video branch above)
                    // instead of firing a network round-trip just to show
                    // a label. Only falls back to getRemoteSize() for
                    // messages sent before fileSize existed.
                    if (m.fileSize != null && m.fileSize > 0) {
                        cv.setMediaDownloadGate(false, Integer.MIN_VALUE, formatFileSize(m.fileSize));
                    } else {
                    cv.setMediaDownloadGate(false, Integer.MIN_VALUE, ctx.getString(R.string.media_kind_photo));
                    com.callx.app.utils.MediaCache.getRemoteSize(ctx, fullUrl,
                            new com.callx.app.utils.MediaCache.SizeCallback() {
                        @Override public void onSize(long bytes) {
                            if (h.canvasBindToken != myToken) return;
                            if (!downloadingMediaUrls.contains(fullUrl)) {
                                cv.setMediaDownloadGate(false, Integer.MIN_VALUE,
                                        sizeOrKind(ctx, bytes, R.string.media_kind_photo));
                            }
                        }
                        @Override public void onError(String reason) { /* keep "Photo" label */ }
                    });
                    }
                }
            } else {
                cv.clearMediaDownloadGate();
            }
            }
        } else if (isReelShare) {
            // v985 (reel-share ultra-opt): everything that is already in memory
            // (avatar L1/L2, thumbnail pool, tiny embedded b64 thumb) is resolved
            // SYNCHRONOUSLY here and handed straight to bindReelShare(), so the
            // card's first record is its final one — no placeholder record
            // followed by 2-3 re-records (thumb / avatar / username) per bubble
            // every time a chat opens. Async work below runs only on a true miss.
            final String rUsername = m.reelShareUsername != null ? m.reelShareUsername : "";
            final String persistMsgId = m.messageId != null ? m.messageId : m.id;
            final int[] cardPx = reelCardPx(ctx);
            if (sReelAppCtx == null) sReelAppCtx = ctx.getApplicationContext();

            // ── Avatar: sync peek ──
            String avatarUrl = m.reelShareOwnerPhoto != null ? m.reelShareOwnerPhoto : "";
            if (avatarUrl.isEmpty() && !rUsername.isEmpty()) {
                String cachedAvatar = reelOwnerAvatarCache.get(rUsername);
                if (cachedAvatar != null) avatarUrl = cachedAvatar;
            }
            android.graphics.Bitmap avatarHit = null;
            if (!avatarUrl.isEmpty()) {
                try { avatarHit = com.callx.app.cache.ChatAvatarBinder.peekInline(ctx, avatarUrl); }
                catch (Throwable ignored) { avatarHit = null; }
                if (avatarHit != null && avatarHit.isRecycled()) avatarHit = null;
            }

            // ── Thumbnail: sync pool / tiny-b64 decode ──
            final String thumbB64 = m.reelShareThumbBase64;
            String thumb = m.reelShareThumb != null ? m.reelShareThumb : "";
            final String rKey = m.reelId != null ? m.reelId : "";
            if (thumb.isEmpty() && (thumbB64 == null || thumbB64.isEmpty()) && !rKey.isEmpty()) {
                String cachedThumb = reelThumbCache.get(rKey);
                if (cachedThumb != null) thumb = cachedThumb;
            }
            android.graphics.Bitmap thumbHit = null;
            String b64PoolKey = null;
            if (thumbB64 != null && !thumbB64.isEmpty()) {
                // Key by message id (not thumbB64.hashCode(): String.hashCode() is O(n) on
                // every bind whenever Paging hands over a fresh String instance).
                b64PoolKey = reelB64PoolKey(persistMsgId, thumbB64, cardPx);
                thumbHit = MEDIA_BITMAP_CACHE.get(b64PoolKey);
                if (thumbHit != null && thumbHit.isRecycled()) thumbHit = null;
                if (thumbHit == null && thumbB64.length() <= REEL_B64_SYNC_DECODE_MAX_CHARS) {
                    // Embedded card thumbs are ~160px (a few KB): <1ms, decoded once per
                    // message, then served from the pool. Removes the blank first frame.
                    android.graphics.Bitmap decodedB64 = decodeReplyThumbBounded(thumbB64);
                    if (decodedB64 != null) {
                        putBitmapSafely(MEDIA_BITMAP_CACHE, b64PoolKey, decodedB64);
                        thumbHit = decodedB64;
                    }
                }
            } else if (!thumb.isEmpty()) {
                thumbHit = MEDIA_BITMAP_CACHE.get(reelThumbPoolKey(thumb, cardPx));
                if (thumbHit != null && thumbHit.isRecycled()) thumbHit = null;
                if (thumbHit != null) dashboardRecordHit(ctx, thumb);
            }

            cv.bindReelShare(thumbHit, avatarHit, rUsername.isEmpty() ? null : rUsername,
                    m.reelShareCaption, timeStr, sent, isRead, isDelivered);
            cv.setDeletedStyle(false);

            // ── Avatar: async only on miss ──
            if (avatarHit == null && !avatarUrl.isEmpty()) {
                com.callx.app.cache.ChatAvatarBinder.bindBitmap(ctx, avatarUrl, 0L, resource -> {
                    if (h.canvasBindToken != myToken) return;
                    cv.setReelShareAvatarBitmap(resource);
                });
            } else if (avatarUrl.isEmpty() && !rUsername.isEmpty() && reelAvatarFetchInFlight.add(rUsername)) {
                final String fUKey = rUsername;
                final android.content.Context fCtxA = ctx.getApplicationContext();
                com.google.firebase.database.FirebaseDatabase.getInstance()
                        .getReference("usernames").child(rUsername).get()
                        .addOnSuccessListener(idxSnap -> {
                            String fUid = idxSnap.getValue(String.class);
                            if (fUid == null || fUid.isEmpty()) { reelAvatarFetchInFlight.remove(fUKey); return; }
                            com.google.firebase.database.FirebaseDatabase.getInstance()
                                    .getReference("users").child(fUid).get()
                                    .addOnSuccessListener(child -> {
                                reelAvatarFetchInFlight.remove(fUKey);
                                if (!child.exists()) return;
                                String photo = child.child("profileImage").getValue(String.class);
                                if (photo == null || photo.isEmpty()) photo = child.child("photoUrl").getValue(String.class);
                                if (photo == null || photo.isEmpty()) photo = child.child("profilePhoto").getValue(String.class);
                                if (photo == null || photo.isEmpty()) return;
                                reelOwnerAvatarCache.put(fUKey, photo);
                                // v985: persist so the next chat open needs zero network.
                                persistReelShareResolved(fCtxA, persistMsgId, null, photo, null, null);
                                if (h.canvasBindToken != myToken) return;
                                com.callx.app.cache.ChatAvatarBinder.bindBitmap(fCtxA, photo, 0L, resource -> {
                                    if (h.canvasBindToken != myToken) return;
                                    cv.setReelShareAvatarBitmap(resource);
                                });
                            }).addOnFailureListener(e -> reelAvatarFetchInFlight.remove(fUKey));
                        })
                        .addOnFailureListener(e -> reelAvatarFetchInFlight.remove(fUKey));
            }

            // ── Thumbnail: async only on miss ──
            if (thumbHit == null) {
                if (thumbB64 != null && !thumbB64.isEmpty()) {
                    final String fB64Key = b64PoolKey;
                    decodeB64ThumbAsync(thumbB64, fB64Key, MEDIA_BITMAP_CACHE, decoded -> {
                        if (h.canvasBindToken != myToken) return;
                        cv.setReelShareThumbBitmap(decoded);
                    });
                } else if (!thumb.isEmpty()) {
                    final String finalThumbUrl = thumb;
                    glide(ctx).asBitmap().load(finalThumbUrl).apply(THUMB_RGB565).override(cardPx[0], cardPx[1]).centerCrop()
                            .into(h.prepareBitmapTarget(glide(ctx), TARGET_REEL_THUMB,
                                    new BitmapReadyCallback() {
                                @Override public void onReady(@NonNull Bitmap resource) {
                                    // v985: pre-upload to GPU off the first-draw path.
                                    try { resource.prepareToDraw(); } catch (Throwable ignored) { }
                                    putBitmapSafely(MEDIA_BITMAP_CACHE, reelThumbPoolKey(finalThumbUrl, cardPx), resource);
                                    dashboardRecordDecoded(ctx, finalThumbUrl, resource);
                                    if (h.canvasBindToken != myToken) return;
                                    cv.setReelShareThumbBitmap(resource);
                                }
                            }, null));
                } else if (!rKey.isEmpty() && reelThumbFetchInFlight.add(rKey)) {
                    final android.content.Context fCtxT = ctx.getApplicationContext();
                    com.google.firebase.database.FirebaseDatabase.getInstance()
                            .getReference("reels").child(rKey)
                            .addListenerForSingleValueEvent(new com.google.firebase.database.ValueEventListener() {
                                @Override public void onDataChange(@androidx.annotation.NonNull com.google.firebase.database.DataSnapshot snap) {
                                    reelThumbFetchInFlight.remove(rKey);
                                    if (!snap.exists()) return;
                                    String t = snap.child("thumbUrl").getValue(String.class);
                                    if (t == null || t.isEmpty()) t = snap.child("thumbnailUrl").getValue(String.class);
                                    String u = snap.child("ownerName").getValue(String.class);
                                    if (u == null || u.isEmpty()) u = snap.child("username").getValue(String.class);
                                    String ap = snap.child("ownerPhoto").getValue(String.class);
                                    if (ap == null || ap.isEmpty()) ap = snap.child("profileImage").getValue(String.class);
                                    String c = snap.child("caption").getValue(String.class);
                                    if (t != null && !t.isEmpty()) reelThumbCache.put(rKey, t);
                                    if (u != null && !u.isEmpty() && ap != null && !ap.isEmpty()) reelOwnerAvatarCache.put(u, ap);
                                    // v985: persist everything resolved so the next chat open needs zero network.
                                    persistReelShareResolved(fCtxT, persistMsgId, t, ap, u, c);
                                    if (h.canvasBindToken != myToken) return;
                                    if (t != null && !t.isEmpty()) {
                                        final String ft = t;
                                        glide(fCtxT).asBitmap().load(ft).apply(THUMB_RGB565).override(cardPx[0], cardPx[1]).centerCrop()
                                                .into(h.prepareBitmapTarget(glide(fCtxT), TARGET_REEL_THUMB,
                                                        new BitmapReadyCallback() {
                                                    @Override public void onReady(@NonNull Bitmap resource) {
                                                        try { resource.prepareToDraw(); } catch (Throwable ignored) { }
                                                        putBitmapSafely(MEDIA_BITMAP_CACHE, poolKey(ft, cardPx[0], cardPx[1]), resource);
                                                        if (h.canvasBindToken != myToken) return;
                                                        cv.setReelShareThumbBitmap(resource);
                                                    }
                                                }, null));
                                    }
                                    if (u != null && !u.isEmpty()) cv.setReelShareUsername(u);
                                    if (ap != null && !ap.isEmpty()) {
                                        glide(fCtxT).asBitmap().load(ap).apply(THUMB_RGB565).override(96, 96).circleCrop()
                                                .into(h.prepareBitmapTarget(glide(fCtxT), TARGET_REEL_AVATAR,
                                                        new BitmapReadyCallback() {
                                                    @Override public void onReady(@NonNull Bitmap resource) {
                                                        if (h.canvasBindToken != myToken) return;
                                                        cv.setReelShareAvatarBitmap(resource);
                                                    }
                                                }, null));
                                    }
                                    if (c != null && !c.isEmpty()) cv.setReelShareCaption(c);
                                }
                                @Override public void onCancelled(@androidx.annotation.NonNull com.google.firebase.database.DatabaseError e) {
                                    reelThumbFetchInFlight.remove(rKey);
                                }
                            });
                }
            }
        } else if (isVideo) {
            // Mirrors the legacy "video" case (fl_video/iv_video_thumb) —
            // prefer the Cloudinary thumbnailUrl over the raw video URL
            // for the preview frame, same fallback order, and format the
            // duration badge the same "m:ss" way.
            final String vUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
            // BUG FIX (v44): Never fall back to the raw video URL for the
            // thumbnail.  If thumbnailUrl is null (e.g. because the Firebase
            // → Room mapping was broken before v44), Glide would try to decode
            // the full mp4 URL as a Bitmap — this triggered a complete video
            // download as a side-effect, causing "pura video download hota
            // chat kholte hi". Now we fall back to null so the canvas shows
            // the BlurHash (or a plain dark background) until the thumbnail
            // URL arrives via the fixed mapping.
            final String vThumbUrl = (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty()) ? m.thumbnailUrl : null;
            String durText = null;
            if (m.duration != null && m.duration > 0) {
                // PERF: shared m:ss cache (same "%d:%02d" label as voice) instead of a
                // fresh String.format() on every video bind — see formatVoiceDuration().
                durText = formatVoiceDuration(m.duration);
            }
            // Advance #6: same precomputed-ratio preference as the image
            // block above.
            float vKnownRatio = (m.mediaAspectRatio != null && m.mediaAspectRatio > 0f)
                    ? m.mediaAspectRatio
                    : (m.mediaWidth != null && m.mediaHeight != null
                            && m.mediaWidth > 0 && m.mediaHeight > 0)
                    ? (float) m.mediaWidth / m.mediaHeight : 0f;
            if (com.callx.app.utils.VideoNote.isNote(m)) {
                // circular video message: square slot + circle clip, no bubble frame
                cv.bindVideoNote(null, m.caption, durText, timeStr, sent, isRead, isDelivered, vThumbUrl);
                // PERF: receiver's first play. Prefetch only the head (~300KB = first GOP of a
                // 480p note) so the tap starts instantly instead of a cold network open.
                // Skipped for own notes and when a local file already exists.
                if (!sent && m.mediaUrl != null && !m.mediaUrl.isEmpty()
                        && m.mediaUrl.startsWith("http")
                        && (m.mediaLocalPath == null || m.mediaLocalPath.isEmpty())) {
                    final Context vnApp = h.itemView.getContext().getApplicationContext();
                    final String vnUrl = m.mediaUrl;
                    if (m.mediaKeyEnc != null && !m.mediaKeyEnc.isEmpty()) {
                        // Full-E2E note: the file is ciphertext, so a head-prefetch into the player cache is useless.
                        // Resolve the envelope (async) and, per the auto-download policy, download+decrypt the whole
                        // (small, <10 MB) note into the media cache so the first tap plays instantly from disk.
                        // Envelope without a digest = legacy plaintext note -> old head-prefetch.
                        if (com.callx.app.utils.MediaCache.getCached(vnApp, vnUrl) == null) {
                            resolveFullMediaKeyAsync(h.itemView.getContext(), m, sent, h, h.canvasBindToken,
                                    (key, digest) -> {
                                        if (key != null && digest != null) {
                                            if (com.callx.app.utils.MediaAutoDownloadPolicy.shouldAutoDownload(vnApp, "video")) {
                                                com.callx.app.utils.MediaCache.get(vnApp, vnUrl, key, digest,
                                                        new com.callx.app.utils.MediaCache.Callback() {
                                                            @Override public void onReady(java.io.File f) { }
                                                            @Override public void onError(String reason) { }
                                                        });
                                            }
                                        } else {
                                            com.callx.app.cache.UnifiedVideoCacheManager.preloadBytes(vnApp, vnUrl,
                                                    com.callx.app.cache.UnifiedVideoCacheManager.Module.CHAT, 300L * 1024L);
                                        }
                                    }, null);
                        }
                    } else {
                        com.callx.app.cache.UnifiedVideoCacheManager.preloadBytes(vnApp, vnUrl,
                                com.callx.app.cache.UnifiedVideoCacheManager.Module.CHAT, 300L * 1024L);
                    }
                }
            } else {
                cv.bindVideo(null, m.caption, durText, timeStr, sent, isRead, isDelivered, vThumbUrl, vKnownRatio);
            }
            cv.setDeletedStyle(false);
            wireCaptionReadMore(h, cv, m.messageId); // caption read-more/read-less

            // BlurHash placeholder: show blurred color preview before the video thumb loads.
            // If thumbnailUrl is present we load from server (no full download needed for preview).
            // ULTRA-FAST THUMBNAIL FIX: plaintext videos keep BlurHash in m.blurHash
            // (apply instantly — zero network, and PERF #4 below keeps even a
            // cold decode off the main thread). E2E videos carry it inside the
            // encrypted envelope instead (see ChatMediaController), so it needs the
            // async ratchet-decrypt path — same pattern as the thumb key resolve
            // right below, just for the hash string instead of the key bytes.
            // Migrated from BlurHash → ThumbHash (see image block above for why);
            // ThumbHashPlaceholder returns null for old BlurHash-format strings.
            final String vBlurHash = m.blurHash;
            // PERF #4: getAsync for both branches below — an L1 hit still
            // applies inline/instant, a miss decodes off the main thread
            // and posts back; canvasBindToken guard skips a stale result
            // if the row got recycled/rebound before the decode finished.
            // v873 — INLINE JPEG POSTER: video preview frame that rides inside the
            // message (plaintext field / E2E envelope "jt") — zero network. State:
            // 0 = nothing yet, 1 = inline poster shown, 2 = real (sharper) frame
            // shown. ThumbHash and the poster never override a higher state.
            final int[] vThumbState = {0};
            final String vInlineLocal = m.inlineThumbB64;
            // v878: the decoded real frame is already pooled (sender local first frame / scroll-back) -> it is
            // set synchronously below as the final bitmap; don't decode a poster / ThumbHash / envelope first.
            final android.graphics.Bitmap vPoolReady0 = vThumbUrl != null ? MEDIA_BITMAP_CACHE.get(vThumbUrl) : null;
            final boolean vPoolReady = vPoolReady0 != null && !vPoolReady0.isRecycled();
            if (!vPoolReady && vInlineLocal != null && !vInlineLocal.isEmpty()) {
                applyVideoInlineJpeg(vInlineLocal, h, myToken, cv, vThumbState);
            }
            if (vPoolReady) {
                // final bitmap is applied in the pool-hit block below
            } else if (vBlurHash != null && !vBlurHash.isEmpty()) {
                // v877: a poster in hand (state 1/2 after the sync apply above) is the final preview — never
                // show ThumbHash first and swap it (that was a 2nd full record). ThumbHash is only the
                // placeholder when there is no poster yet.
                if (vThumbState[0] == 0) {
                    ThumbHashPlaceholder.getAsync(vBlurHash, 32, 32, vBlurhashBmp -> {
                        if (h.canvasBindToken != myToken) return;
                        if (vThumbState[0] >= 1) return;
                        // isLowResPlaceholder=true — same adaptive-blur reasoning as the image block above.
                        if (vBlurhashBmp != null) cv.setMediaBitmap(vBlurhashBmp, true);
                    });
                }
            } else if (!sent && m.mediaKeyEnc != null) {
                resolveVideoEnvelopeAsync(ctx, m, sent, h, myToken, vEnv -> {
                    if (vEnv == null) return;
                    if (vEnv.inlineJpegB64 != null && !vEnv.inlineJpegB64.isEmpty()) {
                        applyVideoInlineJpeg(vEnv.inlineJpegB64, h, myToken, cv, vThumbState);
                    }
                    final String decryptedHash = vEnv.blurHash;
                    if (vThumbState[0] >= 1) return; // v878: poster in hand -> ThumbHash is never shown first
                    if (decryptedHash == null || decryptedHash.isEmpty()) return;
                    ThumbHashPlaceholder.getAsync(decryptedHash, 32, 32, vBlurhashBmp -> {
                        if (h.canvasBindToken != myToken) return;
                        if (vThumbState[0] >= 1) return;
                        if (vBlurhashBmp != null) cv.setMediaBitmap(vBlurhashBmp, true);
                    });
                });
            }

            // Media E2E (video, thumbnail-only): m.thumbnailUrl is ciphertext
            // (uploaded as resource_type=raw) when mediaKeyEnc is set — see
            // ChatMediaController#doStartVideoUploadWork. The video file
            // itself (vUrl, below) is never encrypted.
            // Media E2E v2: video thumbnails are encrypted with the
            // thumb-purpose subkey (see MediaE2ECrypto.PURPOSE_THUMB) — use
            // the matching decrypt helper, not the full-purpose one.
            if (vThumbUrl != null && !vThumbUrl.isEmpty()) {
                // PERF #1: check decoded-Bitmap pool before Glide decode
                final String vPoolKey = vThumbUrl;
                android.graphics.Bitmap vPoolHit = MEDIA_BITMAP_CACHE.get(vPoolKey);
                if (vPoolHit != null && !vPoolHit.isRecycled()) {
                    if (vPoolHit.getHeight() > 0) {
                        com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                .cacheAspectRatio(vThumbUrl, (float) vPoolHit.getWidth() / vPoolHit.getHeight());
                    }
                    dashboardRecordHit(ctx, vPoolKey);
                    vThumbState[0] = 2;
                    cv.setMediaBitmap(vPoolHit);
                } else {
                // LAZY VIDEO FRAME LOAD (see VIDEO_FRAME_LAZY_HANDLER doc):
                // hold off starting the real-frame fetch for a short beat so
                // the ThumbHash placeholder is what's actually on screen
                // first. Re-checks the bind token once the delay elapses —
                // a rebind/recycle in the meantime just skips this fetch,
                // exactly like every other h.canvasBindToken guard below.
                final long lazyBindToken = myToken;
                // v878: poster showing + ratio known -> the poster IS the preview; no real-frame fetch/swap.
                final boolean vSkipRealFrame = VIDEO_SKIP_REAL_FRAME_WHEN_POSTER && vKnownRatio > 0f;
                if (!(vSkipRealFrame && vThumbState[0] == 1))
                VIDEO_FRAME_LAZY_HANDLER.postDelayed(() -> {
                if (h.canvasBindToken != lazyBindToken) return;
                if (vSkipRealFrame && vThumbState[0] == 1) return; // poster landed during the lazy beat
                // v375: thumb-key decrypt moved off the main thread (see
                // resolveThumbMediaKeyAsync's javadoc) AND moved to only
                // happen on this pool-MISS path — previously it ran
                // unconditionally before the pool-hit check above, wasting a
                // ratchet-cache lookup on every already-cached video thumb.
                resolveThumbMediaKeyAsync(ctx, m, sent, h, myToken, vThumbKey -> {
                if (vThumbKey != null) {
                    // Encrypted thumb — decrypt via MediaCache before handing to Glide.
                    final String vThumbUrlF = vThumbUrl;
                    com.callx.app.utils.MediaCache.get(ctx, vThumbUrl, vThumbKey,
                            new com.callx.app.utils.MediaCache.Callback() {
                        @Override public void onReady(java.io.File file) {
                            if (h.canvasBindToken != myToken) return;
                            // NOTE: no TinyThumbBlurTransformation here — vr.thumbFile is a
                            // real 300-480px extracted video frame (see VideoCompressor
                            // .makeThumbnail), not a blocky ImageCompressor micro-thumb, so
                            // it's already sharp; blurring it would only throw away quality.
                            // PERF (v611): owned background decode, pooled with no copy.
                            loadFileBitmap(ctx, h, TARGET_CANVAS_PRIMARY, file, thumbPx(ctx), thumbPx(ctx), myToken,
                                    new BitmapReadyCallback() {
                                        @Override public void onReady(@NonNull Bitmap resource) {
                                            if (resource.getHeight() > 0) {
                                                com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                                        .cacheAspectRatio(vThumbUrlF, (float) resource.getWidth() / resource.getHeight());
                                            }
                                            putBitmapSafely(MEDIA_BITMAP_CACHE, vThumbUrlF, resource);
                                            if (h.canvasBindToken != myToken) return;
                                            vThumbState[0] = 2;
                                            cv.setMediaBitmap(resource);
                                        }
                                    }, null);
                        }
                        @Override public void onError(String reason) { /* BlurHash/placeholder stays up */ }
                    });
                } else {
                // PERF #4: density-aware override size
                // NOTE: no TinyThumbBlurTransformation here — same reasoning as the
                // E2E branch above, this is a real extracted video frame, not a
                // micro-thumb.
                glide(ctx).asBitmap()
                        .load(vThumbUrl)
                        .apply(THUMB_RGB565)
                        // v878: software bitmap -> putBitmapSafely can pool it (a HARDWARE one is skipped, so a
                        // scroll-back fell through to Glide instead of a sync pool hit).
                        .set(Downsampler.ALLOW_HARDWARE_CONFIG, false)
                        .thumbnail(0.1f)
                        .override(thumbPx(ctx), thumbPx(ctx))
                        .into(h.prepareBitmapTarget(glide(ctx), TARGET_CANVAS_PRIMARY,
                                new BitmapReadyCallback() {
                            @Override public void onReady(@NonNull Bitmap resource) {
                                // Same reasoning as the "image" case above: cache
                                // the real ratio unconditionally so a fast-scroll
                                // rebind doesn't silently drop this decode's result
                                // and force the square placeholder to flash again
                                // next time this video thumb scrolls into view.
                                if (resource.getHeight() > 0) {
                                    com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                            .cacheAspectRatio(vThumbUrl, (float) resource.getWidth() / resource.getHeight());
                                }
                                // PERF #1: store in pool for scroll-back reuse
                                putBitmapSafely(MEDIA_BITMAP_CACHE, vPoolKey, resource);
                                dashboardRecordDecoded(ctx, vPoolKey, resource);
                                if (h.canvasBindToken != myToken) return;
                                vThumbState[0] = 2;
                                cv.setMediaBitmap(resource);
                            }
                        }, new BitmapClearedCallback() {
                            @Override public void onCleared() {
                                if (h.canvasBindToken != myToken) return;
                                cv.setMediaBitmap(null);
                            }
                        }));
                }
                }); // end resolveThumbMediaKeyAsync
                }, VIDEO_FRAME_LAZY_DELAY_MS); // end VIDEO_FRAME_LAZY_HANDLER.postDelayed
                }
            }

            // ── WhatsApp-style video download gate (receiver side only) ──────
            // Sender already has the file locally (mediaLocalPath) so no gate.
            // Receiver must tap the download pill → video downloads to local
            // cache → tap play to open the player.  This is the same pattern
            // as the image download gate above, just gated on "video" type.
            if (!sent && vUrl != null && !vUrl.isEmpty()) {
                boolean vLocalAvail = m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                        && Boolean.TRUE.equals(checkLocalAvailabilityAsync(ctx, m.mediaLocalPath,
                                m.messageId != null ? m.messageId : m.id));
                java.io.File vCached = vLocalAvail ? null
                        : getCachedFileFast(ctx, vUrl);
                if (vLocalAvail || vCached != null) {
                    // Already on device — no gate needed.
                    cv.clearMediaDownloadGate();
                } else {
                    boolean vIsDownloading = downloadingMediaUrls.contains(vUrl);
                    if (vIsDownloading) {
                        cv.setMediaDownloadGate(true, -1, null);
                    } else {
                        // Show idle pill: file size if already known, "Video" otherwise.
                        if (m.fileSize != null && m.fileSize > 0) {
                            cv.setMediaDownloadGate(false, Integer.MIN_VALUE,
                                    formatFileSize(m.fileSize));
                        } else {
                            cv.setMediaDownloadGate(false, Integer.MIN_VALUE, ctx.getString(R.string.media_kind_video));
                            final String capturedVUrlSize = vUrl;
                            com.callx.app.utils.MediaCache.getRemoteSize(ctx, capturedVUrlSize,
                                    new com.callx.app.utils.MediaCache.SizeCallback() {
                                @Override public void onSize(long bytes) {
                                    if (h.canvasBindToken != myToken) return;
                                    if (!downloadingMediaUrls.contains(capturedVUrlSize)) {
                                        final String sizeLbl = sizeOrKind(ctx, bytes, R.string.media_kind_video);
                                        // v877: label is drawn live -> rect redraw, not a re-record. Falls back
                                        // to the full gate call only if the gate is no longer the plain idle pill.
                                        if (!cv.setMediaDownloadIdleLabel(sizeLbl)) {
                                            cv.setMediaDownloadGate(false, Integer.MIN_VALUE, sizeLbl);
                                        }
                                    }
                                }
                                @Override public void onError(String reason) {}
                            });
                        }
                    }
                }
            }
            // ── Sent video still uploading / failed (WhatsApp-style local-first bubble) ──
            // Same treatment as a sent image (see the image block): spinner ring with % while
            // compressing/uploading (X cancels), "Tap to retry" gate if it failed. Without this a
            // sent video showed no upload state at all and a rebind dropped the spinner.
            if (sent && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                    && (m.mediaUrl == null || m.mediaUrl.isEmpty())) {
                final String vMid = m.messageId != null ? m.messageId : m.id;
                if ("failed".equals(m.status)) {
                    uploadProgressTracker.clear(vMid);
                    cv.setMediaUploadFailedGate(failedUploadLabel(ctx, vMid));
                } else {
                    applyUploadGate(ctx, cv, vMid);
                }
            }
        } else if (isContact) {
            // Mirrors the legacy "contact" case (ChatContactShareController.
            // bindBubble) — just pushed through cv.bindContact()/
            // setContactAvatarBitmap() instead of CircleImageView/TextView
            // calls. No caption, no timestamp/tick footer for this type
            // (see MessageBubbleCanvasView's CONTACT_* doc).
            cv.bindContact(null, m.contactName, m.contactPhone, sent);
            cv.setDeletedStyle(false);

            final String contactPhotoUrl = m.contactPhotoUrl;
            if (contactPhotoUrl != null && !contactPhotoUrl.isEmpty()) {
                // FIX (avatar-optimization — reuse core pipeline): was a
                // flat un-tiered Glide load into this adapter's own private
                // decoded media pools — completely disconnected from
                // ChatAvatarBinder's ChatAvatarL2Cache/L3 + CDN analytics
                // every other chat avatar surface shares (same pattern the
                // reel-share avatar above already uses). No avatarVersion
                // tracked for a shared-contact photo, so unversioned (0L)
                // like the reel-share fallback path above.
                com.callx.app.cache.ChatAvatarBinder.bindBitmap(ctx, contactPhotoUrl, 0L, resource -> {
                    if (h.canvasBindToken != myToken) return;
                    cv.setContactAvatarBitmap(resource);
                });
            }
        } else if (isLocation) {
            // Mirrors the legacy "location" case (ChatLocationShareController.
            // bindBubble) — same address-or-"lat, lng" fallback text and the
            // same Google Static Maps thumbnail Glide load when an API key
            // is configured, just pushed through cv.bindLocation()/
            // setLocationMapBitmap() instead of ImageView/TextView calls.
            // No caption, no timestamp/tick footer for this type (see
            // MessageBubbleCanvasView's LOCATION_* doc).
            final double lat = m.locationLat != null ? m.locationLat : 0;
            final double lng = m.locationLng != null ? m.locationLng : 0;
            final String addr = (m.locationAddress != null && !m.locationAddress.isEmpty())
                    ? m.locationAddress
                    : String.format(java.util.Locale.getDefault(), "%.5f, %.5f", lat, lng);
            cv.bindLocation(null, addr, sent);
            cv.setDeletedStyle(false);

            String mapsKey = com.callx.app.conversation.controllers.ChatLocationShareController.getMapsApiKey();
            if (mapsKey != null && !mapsKey.isEmpty() && lat != 0) {
                final String thumbUrl = String.format(java.util.Locale.US,
                        "https://maps.googleapis.com/maps/api/staticmap"
                        + "?center=%.6f,%.6f&zoom=15&size=400x200&markers=%.6f,%.6f&key=%s",
                        lat, lng, lat, lng, mapsKey);
                // PERF: same in-memory decoded-Bitmap pool used for media/reel
                // thumbnails above — a Glide disk-cache hit still pays a
                // decode + host-lookup cost, so check the pool first. The
                // static-map URL is a stable, unique key per lat/lng (fixed
                // zoom/size), so scroll-back to the same location bubble is
                // an instant pool hit with zero network/disk/decode work.
                Bitmap locPoolHit = LOCATION_BITMAP_CACHE.get(thumbUrl);
                if (locPoolHit != null && !locPoolHit.isRecycled()) {
                    dashboardRecordHit(ctx, thumbUrl);
                    cv.setLocationMapBitmap(locPoolHit);
                } else {
                glide(ctx).asBitmap().load(thumbUrl).apply(THUMB_RGB565)
                        .override(720, 720)
                        .listener(com.callx.app.cache.CacheDashboardStats.glideListener(
                                ctx, thumbUrl))
                        .into(h.prepareBitmapTarget(glide(ctx), TARGET_CANVAS_PRIMARY,
                                new BitmapReadyCallback() {
                            @Override public void onReady(@NonNull Bitmap resource) {
                                // PERF: store for scroll-back reuse regardless
                                // of whether this holder still shows this bubble
                                putBitmapSafely(LOCATION_BITMAP_CACHE, thumbUrl, resource);
                                dashboardRecordDecoded(ctx, thumbUrl, resource);
                                if (h.canvasBindToken != myToken) return;
                                cv.setLocationMapBitmap(resource);
                            }
                        }, new BitmapClearedCallback() {
                            @Override public void onCleared() {
                                if (h.canvasBindToken != myToken) return;
                                cv.setLocationMapBitmap(null);
                            }
                        }));
                }
            }
        } else if (isAudio) {
            // Mirrors the legacy "audio" case (ll_audio/btn_play_pause/
            // seek_audio) — same MediaStreamCache preload-partial-first
            // trick so tapping play starts instantly, just pushed through
            // cv.bindAudio()/setAudioPlaying()/setAudioProgress()/
            // setAudioElapsedText() (see toggleAudio/playAudioFromPath)
            // instead of ImageButton/AudioWaveformView/TextView calls.
            // Always starts idle on a fresh bind — same as the legacy
            // seekAudio.setProgress(0f) — even if this message happens to
            // be the one currently playing (a rare rebind-mid-playback
            // edge case the legacy View path doesn't handle either).
            final String aUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
            // v1251: picked audio FILE (song) -> WhatsApp-style music bubble (headphone tile + seekbar + title);
            // recorded voice note -> unchanged waveform bubble. Same playback engine either way.
            // v1256 PERF: kind / title / seed are memoised on the Message - no per-bind scan, substring or concat.
            final boolean audioIsMusic = isMusicMsg(m);
            // v1276: spare MediaPlayer no longer built at bind - it is refilled after the first tap starts (prepListener post / takePlayer)
            if (audioIsMusic) {
                ensureMusicBindStrings(m);
                cv.bindAudio(m.cachedMusicSeed, timeStr, sent, isRead, isDelivered, m.cachedMusicTitle, m.cachedMusicDurText);
            } else {
                // v1247: waveform seed = the sender's real recorded waveform when present (Message#wave), else the old
                // stable URL seed. A voice note that is still uploading has no URL yet -> its message id keeps the shape stable.
                final String aSeed = com.callx.app.conversation.canvas.MessageBubbleCanvasView
                        .voiceSeedFor(m.wave, aUrl, m.messageId, m.id);   // v1266: same helper the off-thread precompute uses
                cv.bindAudio(aSeed, timeStr, sent, isRead, isDelivered);
            }
            cv.setDeletedStyle(false);
            // v1239: bindAudio() always resets to idle. If THIS holder is the one whose clip is audibly playing
            // (reaction / tick / payload rebind), put icon + speed pill + progress back instead of showing idle
            // while the sound keeps going.
            final String bindMid = midOf(m);
            if (player == null && bindMid != null) {   // v1347: chat re-opened while this song still plays in the app-wide player -> take it over
                final GlobalVoicePlaybackManager gm0 = GlobalVoicePlaybackManager.getInstance();
                if (gm0.hasActiveMessage() && gm0.isActiveMessage(bindMid)) adoptGlobalPlayer(h, m, h.getAdapterPosition());
            }
            if (player != null && bindMid != null && bindMid.equals(playingMid)) {
                playingVH = h;   // v1347: the live clip follows its bubble across recycle / re-attach
                playingPos = h.getAdapterPosition();
                if (isPlayerPlaying) {
                    if (!cv.audioBindKeptLiveState()) restoreAudioPlaybackUi(cv);   // v1264: fast path kept icon/progress -> no binder call
                } else {
                    if (cv.audioBindKeptLiveState()) resetAudioUi(h);
                    restorePausedAudioUi(cv);   // paused: idle glyph, but keep the position the user stopped at
                }
            } else {
                if (playingVH == h) playingVH = null;
                if (cv.audioBindKeptLiveState()) resetAudioUi(h);   // v1264: view still says "playing" but this holder is not the live one -> drop the stale state
            }
            // v1246: received voice note that is not local yet (policy + dwell + queue, see scheduleAudioAutoDownload).
            // v1256 PERF: NO disk stat on the main thread any more - memo-only check; a miss is verified once off-thread
            // and flips the bubble to "local" if the file is actually there.
            boolean audioNeedsDownload = false;
            String audioSizeLabel = null;
            // v1276 PERF: identical rebind (reaction / tick / payload) of a clip that was already local -> skip all bookkeeping below
            if (h.audioFastMsg == m && aUrl != null && aUrl.equals(h.audioFastUrl) && audioWarmDoneOrSent(sent, aUrl)) {
                // state already applied on the view by the previous full pass
                com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_ADP_FASTSKIP);
            } else {
            android.os.Trace.beginSection("AudioBind#bookkeeping");   // v1277 (#5)
            final long _bk = com.callx.app.debug.BubblePerfStats.t();
            try {
            h.audioFastMsg = null; h.audioFastUrl = null;
            if (aUrl != null && !aUrl.isEmpty() && !sent && m.timestamp != null)
            { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_NOTE_RECENT); noteRecentAudio(ctx, aUrl, m.timestamp, audioIsMusic); }   // v1274 (#6): feeds the post-generation-bump re-warm
            if (aUrl != null && !aUrl.isEmpty() && !sent && !audioWarmDone(aUrl)) {
                final java.io.File cachedAudio = getCachedFileMemoOnly(aUrl);
                if (cachedAudio != null) {
                    markAudioWarm(aUrl);                         // already local: never stat again
                    com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_LOCAL_MEMO);
                } else {
                    audioNeedsDownload = true;
                    com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_NEEDS_DL);
                    audioSizeLabel = compactAudioSize(m.fileSize != null ? m.fileSize : 0L);
                    if (audioNeedsDiskVerify(aUrl)) {
                        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_DISK_VERIFY);
                        FILE_CHECK_EXEC.execute(() -> {
                            if (getCachedFileFast(ctx, aUrl) == null) return;
                            markAudioWarm(aUrl);
                            BubbleBitmapPipeline.postMain(() -> {
                                if (h.canvasBindToken == myToken) {
                                    cv.setAudioDownloadState(false, null);
                                    if (m.timestamp != null) noteNextClipCandidate(aUrl, m.timestamp, audioIsMusic);   // v1274 (#6)
                                }
                            });
                        });
                    }
                    final boolean small = m.fileSize == null || m.fileSize <= 0 || m.fileSize <= AUDIO_AUTODL_MAX_BYTES
                            || (audioIsMusic && m.fileSize <= MUSIC_AUTODL_MAX_BYTES && musicUnmetered(ctx));   // v1252
                    if (small && !audioIsMusic && audioAutoDownloadAllowed(ctx)) scheduleAudioAutoDownload(h, m, aUrl, myToken);   // v1278 PERF (#2): songs = tap-to-download
                    else if (small && audioIsMusic) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_ADL_SKIP_SONG);
                }
            }
            cv.setAudioDownloadState(audioNeedsDownload, audioSizeLabel);
            // v1270 PERF: a received, already-local voice note is a candidate for "the clip the user taps next" (memo lookup only)
            if (!sent && !audioNeedsDownload && aUrl != null && !aUrl.isEmpty() && m.timestamp != null)
                noteNextClipCandidate(aUrl, m.timestamp, audioIsMusic);   // v1271: songs too (voice note wins when both exist)
            if (!audioNeedsDownload && aUrl != null && !aUrl.isEmpty()) { h.audioFastMsg = m; h.audioFastUrl = aUrl; }
            } finally { android.os.Trace.endSection(); com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_ADP_BOOK, _bk); }   // v1277 (#5)
            }   // v1276 end of skippable block
        } else if (isGif) {
            // ── v59: GIF Canvas bubble ────────────────────────────────────────
            // Reuses the single-image slot (same 180dp square, same download-gate)
            // with a "GIF" badge pill. Mirrors the legacy GifDrawable/Glide path.
            final String gifUrl = m.mediaUrl != null ? m.mediaUrl : "";
            final float gifKnownRatio = (m.mediaWidth != null && m.mediaHeight != null
                    && m.mediaWidth > 0 && m.mediaHeight > 0) ? (float) m.mediaWidth / m.mediaHeight : 0f;
            cv.bindGif(gifUrl, timeStr, sent, isRead, isDelivered, gifKnownRatio);
            cv.setDeletedStyle(false);

            java.io.File gifCached = getCachedFileFast(ctx, gifUrl);
            if (gifCached != null) {
                // FIX: disk-cached doesn't mean flicker-free — decode was
                // still async with zero in-memory pool check, so every
                // rebind (scroll, or a new message elsewhere triggering a
                // rebind of this visible GIF row) blanked it for a frame.
                String gifPoolKey = gifCached.getAbsolutePath();
                android.graphics.Bitmap gifHit = GIF_BITMAP_CACHE.get(gifPoolKey);
                if (gifHit != null && !gifHit.isRecycled()) {
                    dashboardRecordHit(ctx, gifPoolKey);
                    cv.setGifBitmap(gifHit);
                } else {
                    // Already on disk — decode first-frame and display immediately.
                    glide(ctx).asBitmap().load(gifCached).apply(THUMB_RGB565)
                            .override(gifStickerPx(ctx), gifStickerPx(ctx)) // PERF: match 180dp slot, avoid oversized decode
                            .listener(com.callx.app.cache.CacheDashboardStats.glideListener(
                                    ctx, gifPoolKey))
                            .into(h.prepareBitmapTarget(glide(ctx), TARGET_CANVAS_PRIMARY,
                                    new BitmapReadyCallback() {
                                @Override public void onReady(@NonNull android.graphics.Bitmap resource) {
                                    putBitmapSafely(GIF_BITMAP_CACHE, gifPoolKey, resource);
                                    dashboardRecordDecoded(ctx, gifPoolKey, resource);
                                    if (h.canvasBindToken != myToken) return;
                                    cv.setGifBitmap(resource);
                                }
                            }, null));
                }
            } else if (!gifUrl.isEmpty()) {
                // Not cached — show download gate. PERF: use m.fileSize
                // (captured at send time for uploaded GIFs/stickers — see
                // ChatMediaController/GroupChatActivity) instead of a
                // getRemoteSize() network round-trip when it's known.
                // Tenor-picker GIFs (direct CDN URL, never uploaded by us)
                // have no fileSize, so they still fall back to fetching it.
                if (m.fileSize != null && m.fileSize > 0) {
                    cv.setMediaDownloadGate(false, Integer.MIN_VALUE, formatFileSize(m.fileSize));
                } else {
                cv.setMediaDownloadGate(false, Integer.MIN_VALUE, ctx.getString(R.string.media_kind_gif));
                com.callx.app.utils.MediaCache.getRemoteSize(ctx, gifUrl,
                        new com.callx.app.utils.MediaCache.SizeCallback() {
                    @Override public void onSize(long bytes) {
                        if (h.canvasBindToken != myToken) return;
                        if (!downloadingMediaUrls.contains(gifUrl))
                            cv.setMediaDownloadGate(false, Integer.MIN_VALUE, sizeOrKind(ctx, bytes, R.string.media_kind_gif));
                    }
                    @Override public void onError(String reason) { /* keep "GIF" label */ }
                });
                }
            }

            // NOTE: GIF taps (onGifClick) and the download-gate pill
            // (onMediaDownloadClick) used to be wired via a separate
            // setOnBubbleClickListener() call right here — it was always
            // clobbered by the single unconditional setOnBubbleClickListener()
            // call at the end of this method, so tapping a GIF bubble did
            // nothing. That logic now lives in that surviving listener's
            // onGifClick()/onMediaDownloadClick() overrides (isGif-gated).

        } else if (isSticker) {
            // ── Sticker Canvas bubble ──────────────────────────────────────────
            // Reuses the single-image slot/download-gate (same path as GIF),
            // just no badge pill and no size label on the gate ("Sticker"
            // instead of a byte-count string once known — matches the
            // GIF gate's placeholder-then-size-label behavior).
            final String stickerUrl = m.mediaUrl != null ? m.mediaUrl : "";
            cv.bindSticker(stickerUrl, timeStr, sent, isRead, isDelivered);
            cv.setDeletedStyle(false);

            java.io.File stickerCached = getCachedFileFast(ctx, stickerUrl);
            if (stickerCached != null) {
                final String stickerPoolKey = stickerCached.getAbsolutePath();
                android.graphics.Bitmap stickerHit = STICKER_BITMAP_CACHE.get(stickerPoolKey);
                if (stickerHit != null && !stickerHit.isRecycled()) {
                    cv.setStickerBitmap(stickerHit);
                } else {
                    loadStickerOwned(ctx, h, stickerCached, myToken, stickerPoolKey);
                }
            } else if (!stickerUrl.isEmpty()) {
                // Stickers are KB-sized: auto-download, no gate, no HEAD size probe.
                // MediaCache dedups concurrent waiters per URL, so rebinds just join.
                com.callx.app.utils.MediaCache.getWithProgress(ctx, stickerUrl,
                        new com.callx.app.utils.MediaCache.ProgressCallback() {
                    @Override public void onProgress(int percent) { }
                    @Override public void onReady(java.io.File file) {
                        CACHED_FILE_CHECK.put(stickerUrl, file);
                        if (h.canvasBindToken != myToken) {
                            warmDecodeGifSticker(ctx, stickerUrl, file, false);
                            return;
                        }
                        loadStickerOwned(ctx, h, file, myToken, file.getAbsolutePath());
                    }
                    @Override public void onError(String reason) { /* stays transparent; next bind retries */ }
                });
            }

        } else if (isFile) {
            // ── v59: File Canvas bubble ───────────────────────────────────────
            // Card-style bubble: file-type icon circle, name+size row,
            // download/open button, footer. Mirrors the legacy ll_file row.
            final String fileUrl  = m.mediaUrl != null ? m.mediaUrl : "";
            final String fileName = m.fileName != null ? m.fileName : "File";
            // v1284: no mime lookup (bindFile resolves the extension once); size label is cached.
            final long   sizeRaw  = m.fileSize != null ? m.fileSize : 0L;
            final String sizeStr  = fileSizeLabel(sizeRaw);

            // v867: positive memo only on the main thread (no disk stat in bind). A miss is verified off-thread;
            // v1284: one pending check per url, and a "not cached" answer is trusted for FILE_MISS_TTL_MS.
            // v1289 local-first: my own document opens from the original on this phone (while uploading and after).
            // v1293: the SENDER never sees a Download glyph. Own documents always show Open; the tap path
            // (onFileOpenClick) opens the local original, or fetches from the server if that copy is gone.
            // (Before: an unknown/missing local probe -> fileCached=false -> Download flashed on my own file.)
            final boolean fileCached = sent
                    || (!fileUrl.isEmpty() && getCachedFileMemoOnly(fileUrl) != null);
            if (!fileCached && !fileUrl.isEmpty()) verifyFileCachedAsync(ctx, fileUrl, h, myToken);
            cv.bindFile(fileName, null, sizeStr, fileCached, timeStr, sent, isRead, isDelivered);
            if (!fileDownloads.isEmpty()) {   // v1285: re-attach a running download's ring to this row
                final FileDownload running = fileDownloads.get(fileUrl);
                if (running != null) {
                    running.holder = h;
                    cv.setFileDownloadState(true, running.percent);
                }
            }
            if (!sent && !fileCached && !fileUrl.isEmpty() && m.mediaKeyEnc == null
                    && sizeRaw > 0 && sizeRaw <= FILE_AUTODL_MAX_BYTES && !Boolean.TRUE.equals(m.deleted)
                    && !fileAutoTried.contains(fileUrl) && fileAutoDownloadAllowed(ctx)) {
                h.fileAdlUrl = fileUrl; h.fileAdlMsg = m; h.fileAdlToken = myToken;   // v1294: one reusable Runnable per holder (no lambda per bind)
                if (h.fileAutoDlRunnable == null) {
                    h.fileAutoDlRunnable = () -> {   // dwell: rows only flung past are skipped
                        final String url = h.fileAdlUrl; final Message fm = h.fileAdlMsg;
                        if (url == null || fm == null || h.canvasBindToken != h.fileAdlToken || !h.itemView.isAttachedToWindow()
                                || getCachedFileMemoOnly(url) != null || !fileAutoTried.add(url)) return;
                        startFileDownload(h, fm);
                    };
                }
                h.itemView.removeCallbacks(h.fileAutoDlRunnable);
                h.itemView.postDelayed(h.fileAutoDlRunnable, 300);
            }
            cv.setDeletedStyle(false);
            // NOTE: the download button (onFileDownloadClick) and open
            // button (onFileOpenClick) used to be wired via a separate
            // setOnBubbleClickListener() call right here — it was always
            // clobbered by the single unconditional setOnBubbleClickListener()
            // call at the end of this method, so both buttons silently did
            // nothing. That logic now lives in that surviving listener's
            // onFileDownloadClick()/onFileOpenClick() overrides (isFile-gated).

        } else if (isPoll) {
            // Mirrors the legacy ensurePollInflated / bindPoll(VH, ...) path —
            // pushed through cv.bindPoll() instead of ViewStub/LinearLayout calls.
            java.util.List<String> opts = m.pollOptions != null
                    ? m.pollOptions : java.util.Collections.emptyList();
            java.util.Map<String, java.util.List<Integer>> votesMap = m.pollVotes != null
                    ? m.pollVotes : java.util.Collections.emptyMap();
            int pollN = opts.size();
            // PERF: same reused-buffer pattern as bindPollOnly()'s live
            // vote fast path — this full-bind branch also runs on every
            // scroll-recycle of a poll row, not just the initial bind.
            if (h.pollCountsScratch == null || h.pollCountsScratch.length != pollN) {
                h.pollCountsScratch = new int[pollN];
            }
            if (h.pollMyVoteScratch == null || h.pollMyVoteScratch.length != pollN) {
                h.pollMyVoteScratch = new boolean[pollN];
            } else {
                java.util.Arrays.fill(h.pollMyVoteScratch, false);
            }
            int[] counts = pollCounts(m, votesMap, pollN, h.pollCountsScratch, false);
            int total    = com.callx.app.utils.PollJsonUtil.totalVotes(votesMap);
            boolean[] myVote = h.pollMyVoteScratch;
            if (currentUid != null) {
                java.util.List<Integer> mine = votesMap.get(currentUid);
                if (mine != null) {
                    for (int idx : mine) {
                        if (idx >= 0 && idx < myVote.length) myVote[idx] = true;
                    }
                }
            }
            cv.bindPoll(
                    m.pollQuestion,
                    opts,
                    counts,
                    myVote,
                    total,
                    Boolean.TRUE.equals(m.pollClosed),
                    Boolean.TRUE.equals(m.pollMultiChoice),
                    sent, timeStr, isRead, isDelivered,
                    com.callx.app.conversation.canvas.PollLayoutSet.of(m));   // v989: layouts + geometry live on the message
            bindPollVoters(cv, m, ctx, false); // group + non-anonymous only; clears itself otherwise
            cv.setDeletedStyle(false);
            // NOTE: poll-option tap → ActionListener.onPollVote() is wired
            // in the single setOnBubbleClickListener() call at the end of
            // this method (onPollOptionClick override) — a second,
            // poll-only listener used to be set right here, but it was
            // always clobbered by that later unconditional call, which is
            // exactly why voting silently did nothing. See that override's
            // comment for details.
        } else {
            // Feature 3: strip ||spoiler|| markers for canvas path (canvas can't render custom spans)
            String canvasText = m.text != null ? m.text : "";
            if (com.callx.app.utils.SpoilerTextHelper.hasSpoiler(canvasText)) {
                canvasText = com.callx.app.utils.SpoilerTextHelper.stripMarkers(canvasText);
            }
            cv.bind(canvasText, timeStr, sent, isRead, isDelivered);
            cv.setDeletedStyle(false); // clears any italic/dim state a recycled view carried from a deleted message
            cv.setSearchHighlight(activeSearchQuery);

            // ── Read-more / Read-less wiring ─────────────────────────────
            // PERF v890: per-holder cached listener (no new lambda per bind).
            wireCaptionReadMore(h, cv, m.messageId);

            // ── Link-preview card ─────────────────────────────────────
            // Mirrors the legacy ll_link_preview ViewStub path (same
            // LinkPreviewFetcher cache/fetch, same URL-detected-once
            // guard) — pushed through setLinkPreview()/
            // setLinkPreviewThumbBitmap() instead of TextView/ImageView
            // calls. Known simplification vs. the legacy path: the card
            // only appears once the fetch resolves — no reserved
            // "loading" space (legacy shows an INVISIBLE placeholder of
            // final size while fetching; a cache hit here is effectively
            // instant anyway, same as it is on the legacy path).
            // cv's own tag doubles as the staleness guard (equivalent to
            // h.llLinkPreview.getTag() there), since MessageBubbleCanvasView
            // has no ViewStub-backed child views to tag instead.
            bindCanvasTextLinkPreview(h, cv, ctx, m);
        }

        // ── Reply preview (also covers status-reply/status-reaction quote
        //    boxes — those are ordinary messages whose replyToId is
        //    "status_"+statusId, rendered through this exact same path) ──
        //
        // FIX: this used to unconditionally call setReply(..., null) first
        // and let the async Glide load fill the thumbnail in afterward —
        // even when the bitmap was already sitting in Glide's memory cache.
        // Every rebind (recycler reuse on scroll, AND every rebind of an
        // on-screen row triggered by an unrelated new message being
        // inserted elsewhere in the paging list) replayed that
        // blank→pop-in sequence, which is exactly the flicker/junk on
        // send/receive. Status-reply bubbles were hit hardest since they
        // almost always carry a thumbnail. Now: check the same in-memory
        // decoded-Bitmap pool the media bubbles use (PERF #1) synchronously
        // first — a cache hit renders the thumb in the very same frame as
        // the text, with zero flash. Only a genuine cache miss falls back
        // to the async Glide load, exactly like the media-bitmap path above.
        com.callx.app.debug.BubblePerfStats.secType(type, _c0);
        com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_TYPE, _c0);
        final long _cr = com.callx.app.debug.BubblePerfStats.t();
        // v975: a deleted (non view-once) tombstone is just "This message was deleted" + time (WhatsApp-style):
        // no reply quote / forwarded label / reactions. Skipping them also skips the reply-thumb pool/Glide work,
        // status-reply UI lookup, reaction memo + avatar strip on every tombstone bind.
        final boolean tomb = isDeleted && !isViewOnceMsg;
        if (!tomb && m.replyToId != null && !m.replyToId.isEmpty()) {
            final String replyThumbUrl = m.replyToMediaUrl;
            // still-encrypted blob (decrypt path skipped/failed) -> no thumb, never decode ciphertext
            final String replyThumbB64 = (com.callx.app.utils.E2EEncryptionManager.isEncrypted(m.replyToThumbBase64)
                        || com.callx.app.utils.GroupE2EManager.isEncrypted(m.replyToThumbBase64))
                    ? null : m.replyToThumbBase64;
            final boolean replyHasThumbSrc = (replyThumbB64 != null && !replyThumbB64.isEmpty())
                    || (replyThumbUrl != null && !replyThumbUrl.isEmpty());
            final boolean replyIsStatus = m.replyToId.startsWith("status_");
            // Label/key/type are resolved ONCE per message (LruCache) — a rebind is just a map hit.
            final StatusReplyUi sui = replyIsStatus ? statusUi(ctx, m) : null;
            final String replyLabel = sui != null ? sui.label : m.replyToSenderName;
            final boolean replyVideo = sui != null ? sui.video : "video".equals(m.replyToType);
            final boolean replyExpiredKnown = sui != null && sui.key != null && isStatusExpiredKnown(sui.key);
            cv.setReplyDecor(replyHasThumbSrc, replyVideo,
                    replyExpiredKnown ? ctx.getString(R.string.status_reply_expired) : null);
            // The callback lambda is only allocated when a lookup is actually due.
            if (sui != null && !replyExpiredKnown && sui.key != null
                    && statusExpiryCheckDue(sui.key, m.timestamp)) {
                checkStatusExpiredAsync(ctx, sui.key, expired -> {
                    if (!expired || h.canvasBindToken != myToken) return;
                    String tag = ctx.getString(R.string.status_reply_expired);
                    cv.setReplyDecor(replyHasThumbSrc, replyVideo, tag);
                    if (!replyHasThumbSrc) cv.setReply(replyLabel + " \u00B7 " + tag, m.replyToText, null);
                });
            }
            if (replyThumbB64 != null && !replyThumbB64.isEmpty()) {
                // WhatsApp-level: this message carries its own copy of the thumbnail
                // (embedded at send time — see StatusReplyBottomSheet#embedReplyThumbnail),
                // so it renders straight from local bytes: no network call, and
                // completely unaffected by the original status later expiring, being
                // deleted, or being moved into a Highlight. Same in-memory pool as the
                // URL path below so repeat rebinds don't re-decode the same JPEG.
                // v923 PERF: content-keyed (not msgId-keyed) so the sender's prewarm, repeat replies
                // to the same media, and rebinds all share ONE decoded bitmap; tiny thumbs decode
                // synchronously (no thread hop -> no blank->pop-in), big ones go async + deduped.
                Bitmap replySync = REPLY_THUMB_BITMAP_CACHE.get(replyThumbKey(replyThumbB64));
                if (replySync == null || replySync.isRecycled()) { // miss only: callback allocated here
                    replySync = resolveReplyThumb(replyThumbB64, new B64ThumbCallback() {
                        @Override public void onDecoded(Bitmap decoded) {
                            if (h.canvasBindToken != myToken) return;
                            cv.setReply(replyLabel, m.replyToText, decoded);
                        }
                    });
                }
                cv.setReply(replyLabel, m.replyToText, replySync);
            } else if (replyThumbUrl != null && !replyThumbUrl.isEmpty()) {
                android.graphics.Bitmap replyPoolHit = REPLY_THUMB_BITMAP_CACHE.get(replyUrlKey(replyThumbUrl));
                if (replyPoolHit != null && !replyPoolHit.isRecycled()) {
                    cv.setReply(replyLabel, m.replyToText, replyPoolHit);
                } else {
                    cv.setReply(replyLabel, m.replyToText, null);
                    glide(ctx).asBitmap()
                            .load(replyThumbUrl)
                            .apply(THUMB_RGB565)
                            .override(88, 88)
                            .into(h.prepareBitmapTarget(glide(ctx), TARGET_REPLY,
                                    new BitmapReadyCallback() {
                                @Override public void onReady(@NonNull Bitmap resource) {
                                    putBitmapSafely(REPLY_THUMB_BITMAP_CACHE, poolKey(replyThumbUrl, 88, 88), resource);
                                    if (h.canvasBindToken != myToken) return; // holder recycled/rebound since this load started
                                    cv.setReply(replyLabel, m.replyToText, resource);
                                }
                            }, null));
                }
            } else {
                cv.setReply(replyLabel, m.replyToText, null);
            }
        } else {
            cv.clearReply();
        }

        // Instagram-style big emoji badge: only for story/reel-reaction
        // messages (replyToId = "status_"+id, text = a single emoji) —
        // see StatusViewerActivity#sendReactionToChat. Every other reply
        // (normal text/media replies, and reactions whose text isn't a
        // lone emoji) keeps the plain small quote-box text as before.
        com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_REPLY, _cr);
        final long _c1 = com.callx.app.debug.BubblePerfStats.t();
        final boolean storyReaction = !tomb && isStoryReactionEmojiMessage(m);
        cv.setBigReactionEmoji(storyReaction ? m.text : null);
        if (storyReaction && m.id != null && m.timestamp != null
                && System.currentTimeMillis() - m.timestamp < 3000L && markPopped(m.id)) {
            cv.playBigReactionPop();
        }

        // ── Reaction badge ──
        final ReactionBound rxb = tomb ? null : reactionBoundFor(m); // v444: memoized text + reactor strip (v975: none on a tombstone)
        if (rxb != null && rxb.text != null) cv.setReactions(rxb.text);
        else cv.clearReactions();
        applyReactionAvatars(cv, rxb, ctx); // group: reactor faces after the emoji (clears itself otherwise)

        // ── Pinned label ──
        cv.setPinned(Boolean.TRUE.equals(m.pinned));

        // ── Group-chat sender name (received only — same gate bindMessage()
        // uses for tvSenderName) — also carries the 📢 broadcast badge,
        // exactly mirroring bindMessage()'s tv_sender_name block: a group
        // message gets a "📢 " prefix on the sender name, a 1:1 broadcast
        // shows the row solely for "📢 Broadcast". ──
        boolean isBroadcastMsg = Boolean.TRUE.equals(m.broadcast);
        if (!sent && isGroup && m.senderName != null && !m.senderName.isEmpty()) {
            // WhatsApp-style: the name shows only on the FIRST bubble of a
            // same-sender run (a broadcast always shows it — the 📢 badge is
            // per-message). Unlike the avatar below, hiding the name really
            // does shrink the bubble (its row isn't reserved), which is the
            // intended compact-run look; applyGroupedSpacing already tightens
            // the gap above non-head bubbles.
            if (isBroadcastMsg || isGroupNameRunHead(position, m)) {
                // Name row follows the run-head gate (first bubble of a same-sender run); broadcast always shows it.
                cv.setGroupSender(groupSenderLabel(m), m.senderId);
            } else {
                cv.clearGroupSender();
            }
        } else if (!sent && isBroadcastMsg) {
            cv.setGroupSender("\uD83D\uDCE2 Broadcast");
        } else {
            cv.clearGroupSender();
        }
        com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_RX, _c1);
        // Chat avatar beside the bubble (both sides, 1:1 + group; on the same bubble as the tail).
        final long _c2 = com.callx.app.debug.BubblePerfStats.t();
        bindChatAvatar(h, cv, position, m, sent, myToken);
        com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_AVATAR, _c2);

        // ── "Seen by" reader-avatar strip (sent group rows only; clears
        // itself on every other row so a recycled holder never keeps one) ──
        final long _c3 = com.callx.app.debug.BubblePerfStats.t();
        bindSeenByAvatars(h, m, position);
        com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_SEENBY, _c3);

        final long _c4 = com.callx.app.debug.BubblePerfStats.t();
        // ── Forwarded label ──
        if (!tomb && m.forwardedFrom != null && !m.forwardedFrom.isEmpty()) {
            cv.setForwardedFrom(m.forwardedFrom);
        } else {
            cv.clearForwarded();
        }

        // ── Disappearing-message countdown — same shared ExpiryTickManager
        // handler the legacy path uses, targeting the canvas view instead of
        // tv_expiry. Mirrors bindMessage(): skipped entirely once a message
        // is deleted (nothing left to count down to). ──
        expiryUnregister(h); // v448: skipped unless this holder had registered
        if (!isDeleted) {
            long expiresAt = m.expiresAt != null ? m.expiresAt : 0L;
            long remaining = expiresAt - System.currentTimeMillis();
            if (expiresAt > 0 && remaining > 0) {
                cv.setExpiryText("\u23F3 " + formatRemaining(remaining));
                h.expiryRegistered = true;
                com.callx.app.utils.ExpiryTickManager.get().register(h, expiresAt,
                        new com.callx.app.utils.ExpiryTickManager.Listener() {
                    @Override public void onTick(long ms) {
                        if (h.canvasView != null) h.canvasView.setExpiryText("\u23F3 " + formatRemaining(ms));
                    }
                    @Override public void onFinish() {
                        h.expiryRegistered = false; // manager already dropped the entry
                        if (h.canvasView != null) h.canvasView.clearExpiry();
                    }
                });
            } else {
                cv.clearExpiry();
            }
        } else {
            cv.clearExpiry();
        }

        // ── Selection highlight (multi-select mode) — works unmodified since
        // it only touches h.itemView's alpha/background/tag, which is cv itself. ──
        applySelectionHighlight(h, m);


        // PERF #8: Hardware layer — selectively promote complex bubbles to a
        // GPU-resident RenderNode texture.  On complex items (reactions badge
        // with shadow, image/video thumbnail, media-group grid, reel card)
        // Android must composite many draw calls per scroll frame.  A hardware
        // layer rasterises those calls once into an offscreen texture that the
        // GPU reuses on every subsequent frame until the view is invalidated —
        // cutting per-frame GPU work from O(draw-calls) to O(1) blit.
        //
        // Plain text / audio / call-entry bubbles stay LAYER_TYPE_NONE:
        // on those, the overhead of allocating + uploading a texture is higher
        // than the (few, cheap) draw calls it would replace.
        boolean hasReactions = !tomb && m.reactions != null && !m.reactions.isEmpty();
        boolean needsHwLayer = hasReactions || isImage || isVideo || isMultiMedia || isReelShare;
        // v826: bubbles already cache their draw ops in a RenderNode; an extra
        // HW layer = second offscreen texture + layer re-raster on every
        // invalidate. Always NONE here; HW layer is used only during the
        // send spring animation (see startSendAnim).
        int targetLayerType = View.LAYER_TYPE_NONE;
        if (h.lastCanvasLayerType != targetLayerType) {
            cv.setLayerType(targetLayerType, null);
            h.lastCanvasLayerType = targetLayerType;
        }

        // v827: record-ahead. A bind outside any layout/scroll pass is a RecyclerView
        // prefetch bind — schedule the bubble's RenderNode to be recorded in the next
        // idle gap so its first on-screen draw is a cache hit.
        final RecyclerView preRv = attachedRecyclerView;
        if (com.callx.app.debug.BubblePerfStats.on) { // v880: why is sched=0? count each gate outcome
            com.callx.app.debug.BubblePerfStats.preGateBind();
            if (preRv == null) com.callx.app.debug.BubblePerfStats.preGateNoRv();
            else if (preRv.isComputingLayout()) com.callx.app.debug.BubblePerfStats.preGateInLayout();
            else if (preRv.getWidth() <= 0) com.callx.app.debug.BubblePerfStats.preGateNoWidth();
        }
        // v881: dropped the !isComputingLayout() gate. RecyclerView's GapWorker prefetch runs inside
        // onEnterLayoutOrScroll(), so isComputingLayout() is TRUE for prefetch binds too (v880 report:
        // inLayout=52/52, sched=0). runPreRecord() already skips stale / on-screen / already-cached views.
        if (preRv != null && preRv.getWidth() > 0) {
            final ViewGroup.LayoutParams plp = cv.getLayoutParams();
            final int pm = (plp instanceof ViewGroup.MarginLayoutParams)
                    ? ((ViewGroup.MarginLayoutParams) plp).leftMargin
                      + ((ViewGroup.MarginLayoutParams) plp).rightMargin : 0;
            final int pw = preRv.getWidth() - preRv.getPaddingLeft() - preRv.getPaddingRight() - pm;
            if (pw > 0) cv.schedulePreRecord(View.MeasureSpec.makeMeasureSpec(pw, View.MeasureSpec.EXACTLY));
        }
        com.callx.app.debug.BubblePerfStats.sec(com.callx.app.debug.BubblePerfStats.SEC_TAIL, _c4);
    }

    /**
     * Starts (or no-ops if already in flight, or not an image cell) the
     * manual download for one cell inside a RECEIVED media-group grid —
     * mirrors MediaGroupLayoutHelper.startCellDownload(): dedupes against
     * the same downloadingMediaUrls set the single-image download pill
     * uses, drives the cell's spinner badge live, and swaps in the
     * full-res bitmap once ready.
     */
    private void downloadGroupCell(Context ctx, VH h, com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                    int myToken, java.util.Map<String, Object> item, int index,
                                    java.util.List<java.util.Map<String, Object>> allItems) {
        Object mtObj = item.get("mediaType");
        String mediaType = mtObj instanceof String ? (String) mtObj : "image";
        if (!"image".equals(mediaType)) return; // video/audio/file cells never gate
        Object urlObj = item.get("url");
        String url = urlObj instanceof String ? (String) urlObj : "";
        if (url.isEmpty() || downloadingMediaUrls.contains(url)) return;
        downloadingMediaUrls.add(url);
        cv.setGroupCellDownloading(index, true);

        // Enqueue through the receiver-side download queue (max-3-concurrent,
        // network-aware) so group-grid downloads don't flood bandwidth alongside
        // single-image downloads happening in the same scroll viewport.
        MediaDownloadQueue.getInstance(ctx).enqueue(url, null, () -> {
            com.callx.app.utils.MediaCache.getWithProgress(ctx, url,
                    new com.callx.app.utils.MediaCache.ProgressCallback() {
                @Override public void onProgress(int percent) {
                    // Grid cells are too small for a "%" label, but the badge's
                    // ring itself now sweeps live with real progress instead of
                    // a static partial-arc (see MessageBubbleCanvasView.drawProgressRing).
                    if (h.canvasBindToken == myToken) cv.setGroupCellProgress(index, percent);
                }
                @Override public void onReady(java.io.File file) {
                    MediaDownloadQueue.getInstance(ctx).markComplete(url);
                    downloadingMediaUrls.remove(url);
                    CACHED_FILE_CHECK.put(url, file);
                    if (h.canvasBindToken != myToken) return; // holder recycled/rebound since this started
                    // PERF ADV: real per-cell px target (see groupCellPx())
                    // instead of a flat 240×240 — this is the "tap this one
                    // cell's download badge" path, same grid the bulk-bind
                    // loop above already sizes correctly.
                    final int[] gcPx = groupCellPx(ctx, allItems, index);
                    // v1321: owned cover decode into the SAME pool key bind() reads (path + @WxH) -> the cell shows at once
                    // and every later rebind is a sync pool hit. No stillWanted: a recycled holder still warms the pool.
                    final String dlKey = file.getAbsolutePath() + "@" + gcPx[0] + "x" + gcPx[1];
                    BubbleBitmapPipeline.decodeFileCover(file, gcPx[0], gcPx[1], null,
                            new BubbleBitmapPipeline.Callback() {
                        @Override public void onDecoded(@NonNull Bitmap owned) {
                            putBitmapSafely(MEDIA_GRID_BITMAP_CACHE, dlKey, owned);
                            if (h.canvasBindToken != myToken) return;
                            cv.setMediaGroupBitmap(index, owned);
                            cv.markGroupCellDownloaded(index);
                        }
                        @Override public void onFailed() {
                            if (h.canvasBindToken != myToken) return;
                            glide(ctx).asBitmap().load(file).apply(THUMB_RGB565).override(gcPx[0], gcPx[1]).centerCrop()
                                    .into(h.prepareBitmapTarget(glide(ctx), TARGET_GROUP_DOWNLOAD_BASE + index,
                                            new BitmapReadyCallback() {
                                        @Override public void onReady(@NonNull Bitmap resource) {
                                            if (h.canvasBindToken != myToken) return;
                                            cv.setMediaGroupBitmap(index, resource);
                                            cv.markGroupCellDownloaded(index);
                                        }
                                    }, null));
                        }
                    });
                }
                @Override public void onError(String reason) {
                    MediaDownloadQueue.getInstance(ctx).markComplete(url);
                    downloadingMediaUrls.remove(url);
                    if (h.canvasBindToken != myToken) return;
                    cv.setGroupCellDownloading(index, false); // stays pending — tap the cell again to retry
                }
            });
        });
    }

    // Cached per-sender tint lists for the quote block background (12% alpha) — no allocation per bind.
    private static final android.util.SparseArray<android.content.res.ColorStateList> QUOTE_TINT_CACHE =
            new android.util.SparseArray<>();

    private static void applyQuoteTint(@NonNull VH h, int senderColor) {
        final boolean night = (h.itemView.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        final int key = senderColor ^ (night ? 0x1 : 0);
        if (h.lastReplyTintKey == key) return;                  // same sender colour as last bind: nothing to do
        h.lastReplyTintKey = key;
        // Dark mode: lift the accent toward white so name + bar keep contrast on the dark bubble.
        int c = senderColor;
        if (night) {
            final int r = ((c >> 16) & 0xFF), g = ((c >> 8) & 0xFF), b = (c & 0xFF);
            c = 0xFF000000 | ((r + (255 - r) * 35 / 100) << 16) | ((g + (255 - g) * 35 / 100) << 8)
                    | (b + (255 - b) * 35 / 100);
        }
        final int tintKey = c;
        android.content.res.ColorStateList csl;
        synchronized (QUOTE_TINT_CACHE) {
            csl = QUOTE_TINT_CACHE.get(tintKey);
            if (csl == null) {
                csl = android.content.res.ColorStateList.valueOf((c & 0x00FFFFFF) | (0x1F << 24)); // ~12%
                QUOTE_TINT_CACHE.put(tintKey, csl);
            }
        }
        h.llReplyPreview.setBackgroundTintList(csl);
        h.viewReplyQuoteBar.setBackgroundColor(c);
        if (h.tvReplySender != null) h.tvReplySender.setTextColor(c);
    }

    private void bindMessage(@NonNull VH h, @NonNull Message m, int position) {
        Context ctx = h.itemView.getContext();
        boolean sent = currentUid.equals(m.senderId);

        // ── "Someone is viewing this message right now" dot ───────────────
        if (h.viewSeenDot != null) {
            String mid = m.messageId != null ? m.messageId : m.id;
            boolean viewing = mid != null && currentlyViewedMessageIds.contains(mid);
            h.viewSeenDot.setVisibility(viewing ? View.VISIBLE : View.GONE);
        }

        // ── "Someone is currently playing this voice note / video" badge ──
        // Instagram-DM-style live indicator — independent of the dot above
        // (that one means "scrolled into view", this one means "actually
        // pressed play right now"). Audio/video only; harmless no-op for
        // text/image/poll bubbles since the badge just stays hidden.
        if (h.tvListeningBadge != null) {
            String mid = m.messageId != null ? m.messageId : m.id;
            boolean playing = mid != null && currentlyPlayingMessageIds.contains(mid);
            if (playing) {
                boolean isVideoMsg = "video".equals(m.type);
                h.tvListeningBadge.setText(isVideoMsg ? "▶ watching…" : "🎧 listening…");
            }
            h.tvListeningBadge.setVisibility(playing ? View.VISIBLE : View.GONE);
        }

        // ── Theme-aware bubble background ─────────────────────────────────
        // Instagram/WhatsApp style: image, gif, video, reel_share, and
        // grouped media (multi_media) are BUBBLELESS — no chat-bubble
        // background, the media card itself is the visual frame. Mirrors
        // MessageAdapter's (1:1 chat) existing behavior, which group chat
        // was missing entirely.
        android.view.View llBubble = h.llBubble;
        String bMsgType = m.type != null ? m.type : "text";
        boolean isMediaMsg = "image".equals(bMsgType) || "gif".equals(bMsgType)
                || "sticker".equals(bMsgType)
                || "video".equals(bMsgType) || "reel_share".equals(bMsgType)
                || "multi_media".equals(bMsgType);
        try {
            if (llBubble != null) {
                if (isMediaMsg) {
                    llBubble.setBackground(null);
                    llBubble.setPadding(0, 0, 0, 0);
                    // Force a real re-apply next time this holder shows a
                    // text bubble — background is null right now, not the
                    // GradientDrawable the cache key would imply.
                    h.lastBubbleReplyState = -1;
                } else {
                    boolean hasReply = m.replyToId != null && !m.replyToId.isEmpty();
                    int replyState = hasReply ? 1 : 0;
                    // ULTRA PERF: skip applyBubbleOwned()+setBackground()
                    // entirely when this holder already has the right
                    // bubble state from its previous bind — avoids even
                    // the cheap setColor()/setCornerRadii() re-apply + an
                    // invalidate/draw pass on nearly every scroll-triggered
                    // rebind, since hasReply flips far less often than the
                    // row itself gets recycled. When it DOES need re-apply
                    // (including every row's first bind on chat open),
                    // applyBubbleOwned() writes into this holder's own
                    // private ownedBubbleDrawable — no GradientDrawable
                    // allocation, unlike the old shared+mutate() path.
                    if (h.lastBubbleReplyState != replyState) {
                        com.callx.app.utils.ChatThemeManager
                                .get(ctx)
                                .applyBubbleOwned(llBubble, h.ownedBubbleDrawable, sent, hasReply);
                        h.lastBubbleReplyState = replyState;
                    }
                }
            }
        } catch (Exception ignored) {}

        // Dark scrim pill behind the timestamp/tick footer so it stays
        // readable when sitting directly on top of a photo/video thumbnail
        // instead of inside a solid-color bubble.
        try {
            android.view.View footer = h.itemView.findViewById(R.id.ll_msg_footer);
            if (footer != null) {
                footer.setBackgroundResource(isMediaMsg
                        ? R.drawable.bg_media_timestamp : 0);
            }
        } catch (Exception ignored) {}

        // ── "Someone is currently composing a reply to THIS message" glow ──
        // Finer-grained sibling of the viewing-dot above: lights up only the
        // exact bubble being replied to (not just "screen open" or "this
        // message is in view"), fed by chatTypingReply/{id}/{uid}=messageId.
        if (llBubble != null) {
            String mid = m.messageId != null ? m.messageId : m.id;
            boolean isReplyTarget = mid != null && replyTargetMessageIds.contains(mid);
            applyReplyTargetHighlight(h, llBubble, isReplyTarget);
        }

        // Reset visibility
        h.tvMessage.setVisibility(View.GONE);
        if (h.ivImage    != null) h.ivImage.setVisibility(View.GONE);
        if (h.llAudio    != null) h.llAudio.setVisibility(View.GONE);
        if (h.llFile     != null) h.llFile.setVisibility(View.GONE);
        if (h.llPoll     != null) h.llPoll.setVisibility(View.GONE);
        if (h.llReelShare!= null) h.llReelShare.setVisibility(View.GONE);
        if (h.llMediaGroup != null) h.llMediaGroup.setVisibility(View.GONE);
        if (h.llContact  != null) h.llContact.setVisibility(View.GONE);
        if (h.llLocation != null) h.llLocation.setVisibility(View.GONE);
        if (h.tvTime     != null) h.tvTime.setVisibility(View.VISIBLE);

        // ── Quick Forward Button — media/link messages pe dikhao ──────────
        if (h.btnQuickForward != null || h.vsQuickForward != null) {
            if (h.btnQuickForward != null) h.btnQuickForward.cancel();   // rebind: drop any animation/pending forward of the previous message
            final boolean showFwd = quickForwardEligibleType(m);   // v1375: shared rule + cached URL check
            if (showFwd && h.btnQuickForward == null && h.vsQuickForward != null) {
                final android.view.View inflated = h.vsQuickForward.getParent() != null
                        ? h.vsQuickForward.inflate() : h.itemView.findViewById(R.id.btn_quick_forward);
                if (inflated instanceof com.callx.app.conversation.canvas.ForwardNeonView) {
                    h.btnQuickForward = (com.callx.app.conversation.canvas.ForwardNeonView) inflated;
                    h.vsQuickForward = null;
                }
            }
            if (h.btnQuickForward != null) {
                h.btnQuickForward.setVisibility(showFwd ? View.VISIBLE : View.GONE);
                if (showFwd) {
                    h.fwdMsg = m;   // listener is set once per ViewHolder, reads the current message
                    if (!h.fwdListenerSet) {
                        h.fwdListenerSet = true;
                        h.btnQuickForward.setOnClickListener(v -> {
                            // Same neon animation as the canvas bubble (ForwardNeonView reuses
                            // ForwardNeonButton); the real forward fires at ACTION_AT_MS.
                            final Message fm = h.fwdMsg;
                            warmForwardTargets(v.getContext());   // v1451: load the forward screen's data during the animation
                            h.btnQuickForward.play(() -> {
                                if (actionListener != null && fm != null) actionListener.onForward(fm);
                            });
                        });
                    }
                }
            }
        }

        // Timestamp — append "(edited)" when applicable
        if (h.tvTime != null && m.timestamp > 0) {
            boolean isEdited = Boolean.TRUE.equals(m.edited);
            String timeStr = isEdited ? formatTimeEdited(m.timestamp) : formatTime(m.timestamp);
            h.tvTime.setText(timeStr);
            // Tap the "✏️ edited" tag to view every prior version of the text.
            if (isEdited) {
                h.tvTime.setOnClickListener(v -> {
                    if (actionListener != null) actionListener.onShowEditHistory(m);
                });
            } else {
                h.tvTime.setOnClickListener(null);
                h.tvTime.setClickable(false);
            }
        }

        // ── REPLY PREVIEW (SwipeReplySystem v1) ─────────────────────────
        if (h.llReplyPreview != null) {
            boolean hasReply = m.replyToId != null && !m.replyToId.isEmpty();
            h.llReplyPreview.setVisibility(hasReply ? View.VISIBLE : View.GONE);
            if (hasReply) {
                if (h.tvReplySender != null)
                    h.tvReplySender.setText(
                            m.replyToSenderName != null ? m.replyToSenderName : "");
                // Received bubbles: quote block takes the original sender's colour (12% bg, accent bar + name).
                if (h.viewReplyQuoteBar != null && !(currentUid != null && currentUid.equals(m.senderId))) {
                    applyQuoteTint(h, com.callx.app.chat.ui.ReplyPreviewBinder.colorFor(m.replyToSenderName));
                }
                if (h.tvReplyText != null)
                    h.tvReplyText.setText(
                            m.replyToText != null ? m.replyToText : "[Original message]");
                // Thumbnail
                if (h.ivReplyThumb != null) {
                    String thumbUrl = m.replyToMediaUrl;
                    if (thumbUrl != null && !thumbUrl.isEmpty()) {
                        h.ivReplyThumb.setVisibility(View.VISIBLE);
                        glide(ctx)
                                .load(thumbUrl)
                                .apply(THUMB_RGB565)
                                .override(120, 120)
                                .centerCrop()
                                .into(h.ivReplyThumb);
                    } else {
                        h.ivReplyThumb.setVisibility(View.GONE);
                    }
                }
                // Click → scroll to original message
                final String replyId = m.replyToId;
                final String replySenderId = m.senderId;
                h.llReplyPreview.setOnClickListener(v -> {
                    if (actionListener != null) {
                        actionListener.onNavigateToOriginal(replyId, replySenderId);
                    }
                });
            } else {
                h.llReplyPreview.setOnClickListener(null);
            }
        }

        // ── Reactions display ─────────────────────────────────────────
        bindReactionsOnly(h, m);

        // ── Forwarded label ─────────────────────────────────────────────
        if (h.tvForwarded != null) {
            boolean fwd = m.forwardedFrom != null && !m.forwardedFrom.isEmpty();
            h.tvForwarded.setVisibility(fwd ? View.VISIBLE : View.GONE);
            if (fwd) h.tvForwarded.setText("\u21AA Forwarded from " + m.forwardedFrom);
        }

        // Sender name (group chats) — also show broadcast badge for 1:1 received broadcast messages
        if (!sent && h.tvSenderName != null) {
            boolean isBroadcast = Boolean.TRUE.equals(m.broadcast);
            if (isGroup) {
                h.tvSenderName.setVisibility(View.VISIBLE);
                String sn = m.senderName != null ? m.senderName : "Member";
                // Prepend 📢 if this group message also carries the broadcast flag
                h.tvSenderName.setText(isBroadcast ? "📢 " + sn : sn);
            } else if (isBroadcast) {
                // 1:1 chat — show sender name row solely to display the broadcast badge
                h.tvSenderName.setVisibility(View.VISIBLE);
                h.tvSenderName.setText("📢 Broadcast");
            } else {
                h.tvSenderName.setVisibility(View.GONE);
            }
        } else if (h.tvSenderName != null) {
            h.tvSenderName.setVisibility(View.GONE);
        }

        // Deleted message
        if (Boolean.TRUE.equals(m.deleted)) {
            h.tvMessage.setVisibility(View.VISIBLE);
            h.tvMessage.setText(sent ? "You deleted this message" : "This message was deleted");
            h.tvMessage.setAlpha(0.6f);
            return;
        }

        // ── Render by type ───────────────────────────────────────
        String type = m.type != null ? m.type : "text";
        switch (type) {
            case "image":
            case "gif":
            case "sticker":
                if (h.ivImage != null) {
                    h.ivImage.setVisibility(View.VISIBLE);
                    String fullUrl  = m.mediaUrl != null ? m.mediaUrl : m.text;
                    String thumbUrl = m.thumbnailUrl;
                    boolean isGifMsg = "gif".equals(m.type) || "sticker".equals(m.type);

                    // BUG FIX (Voice Caption on Photo — combined send renders
                    // as blank grey placeholder): this legacy bubble is the
                    // ONLY path a SENT image ever reaches once m.voiceUrl is
                    // set (see isCanvasEligible), but unlike the Canvas path's
                    // "useLocalSent" local-first render (see bindMedia's
                    // localPendingMedia/useLocalSent handling), it never
                    // checked m.mediaLocalPath at all — it always went
                    // straight to a Glide load of the remote thumbUrl below.
                    // The item flips from Canvas type → this legacy type at
                    // the exact moment finalizeMediaMessage() runs (the
                    // instant m.voiceUrl gets set), i.e. the same frame the
                    // bubble is first shown as "sent" — so there was no time
                    // for the just-uploaded Cloudinary thumbnail to warm up,
                    // and the bubble sat on bg_skeleton_rect (grey) until
                    // that network fetch finally resolved. Mirror the Canvas
                    // path: a sent image whose original local file is still
                    // on the phone renders straight from it, same as every
                    // other sent-image bubble in this app.
                    String mid0 = m.messageId != null ? m.messageId : m.id;
                    boolean useLocalSent = sent && m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                            && Boolean.TRUE.equals(checkLocalAvailabilityAsync(ctx, m.mediaLocalPath, mid0));
                    if (useLocalSent) {
                        final String localPoolKey = m.mediaLocalPath;
                        Bitmap localPoolHit = MEDIA_BITMAP_CACHE.get(localPoolKey);
                        if (localPoolHit != null && !localPoolHit.isRecycled()) {
                            h.ivImage.setImageBitmap(localPoolHit);
                        } else {
                            glide(ctx)
                                    .asBitmap()
                                    .load(android.net.Uri.parse(m.mediaLocalPath))
                                    .apply(THUMB_RGB565)
                                    .override(200, 200)
                                    .placeholder(R.drawable.bg_skeleton_rect)
                                    .listener(new com.bumptech.glide.request.RequestListener<Bitmap>() {
                                        @Override
                                        public boolean onLoadFailed(@Nullable com.bumptech.glide.load.engine.GlideException e,
                                                Object model, com.bumptech.glide.request.target.Target<Bitmap> target,
                                                boolean isFirstResource) {
                                            return false; // fall through to Glide's own error drawable
                                        }
                                        @Override
                                        public boolean onResourceReady(Bitmap resource, Object model,
                                                com.bumptech.glide.request.target.Target<Bitmap> target,
                                                com.bumptech.glide.load.DataSource dataSource, boolean isFirstResource) {
                                            putBitmapSafely(MEDIA_BITMAP_CACHE, localPoolKey, resource);
                                            return false;
                                        }
                                    })
                                    .into(h.ivImage);
                        }
                    } else
                    // PERF FIX (WhatsApp-style lazy media): bubble shows ONLY
                    // the thumbnail — no eager full-res load/crossfade here.
                    // Scrolling through a chat with many image bubbles used
                    // to fire a full-res Glide request (720x720, disk-cached)
                    // for EVERY bound bubble, on top of the thumb — extra
                    // network + decode work competing with scroll, causing
                    // jank on fast flings through media-heavy chats.
                    // Full resolution now only loads on demand: when the
                    // user actually taps the bubble, MediaViewerActivity
                    // (opened via showImageActionSheet below) loads fullUrl
                    // itself. This matches WhatsApp: the chat thread only
                    // ever shows the lightweight thumbnail; full quality is
                    // fetched on open, not upfront.
                    if (thumbUrl != null && !thumbUrl.isEmpty() && !isGifMsg) {
                        // FIX: same flicker root cause as reel-share/seen-bubble/
                        // contact/location above — this was the one remaining
                        // spot with no in-memory cache check, so EVERY rebind
                        // of an on-screen image bubble (e.g. the Room→PagingSource
                        // requery that fires on every new message send, per
                        // CHAT_OPEN_LAG_FIX_NOTES.md) blanked it to the grey
                        // skeleton placeholder for a frame before Glide's
                        // memory/disk-cache hit swapped the real thumbnail back
                        // in — visible as "flicker / junk / rebuilding" on any
                        // chat that has image messages, never on text-only
                        // chats (text has no async placeholder step). A pool
                        // hit now sets the bitmap straight onto the ImageView
                        // with zero placeholder flash; a genuine miss (first
                        // load of this thumb) falls through to Glide exactly
                        // as before.
                        final String imgPoolKey = poolKey(thumbUrl, 200, 200);
                        Bitmap imgPoolHit = MEDIA_BITMAP_CACHE.get(imgPoolKey);
                        if (imgPoolHit != null && !imgPoolHit.isRecycled()) {
                            h.ivImage.setImageBitmap(imgPoolHit);
                        } else {
                            glide(ctx)
                                .asBitmap()
                                .load(thumbUrl)
                                .apply(THUMB_RGB565)
                                .override(200, 200)
                                // FIX: source thumbUrl is now a 24×24px
                                // compressed thumb (~99% smaller, see
                                // ImageCompressor THUMB_SIZE) upscaled ~8x to
                                // this 200x200 bubble slot — blur it so it
                                // reads as a soft preview instead of hard
                                // blocky pixels (WhatsApp-style pre-download
                                // placeholder look).
                                // PERF (ultra): blur itself now runs at a
                                // 32px working size internally (downscale ->
                                // blur -> upscale, see
                                // TinyThumbBlurTransformation), so radius=3
                                // here is the correctly-rescaled equivalent
                                // of the old radius=16 full-res blur — do
                                // NOT bump this back up to 16, it'll over-
                                // blur at the smaller working resolution.
                                .transform(new com.callx.app.utils.TinyThumbBlurTransformation(3))
                                .placeholder(R.drawable.bg_skeleton_rect)
                                .error(R.drawable.bg_skeleton_rect)
                                .listener(new com.bumptech.glide.request.RequestListener<Bitmap>() {
                                    @Override
                                    public boolean onLoadFailed(@Nullable com.bumptech.glide.load.engine.GlideException e,
                                            Object model, com.bumptech.glide.request.target.Target<Bitmap> target,
                                            boolean isFirstResource) {
                                        return false;
                                    }
                                    @Override
                                    public boolean onResourceReady(Bitmap resource, Object model,
                                            com.bumptech.glide.request.target.Target<Bitmap> target,
                                            com.bumptech.glide.load.DataSource dataSource, boolean isFirstResource) {
                                        putBitmapSafely(MEDIA_BITMAP_CACHE, imgPoolKey, resource);
                                        return false; // let Glide still deliver it to h.ivImage
                                    }
                                })
                                .into(h.ivImage);
                        }
                    } else if (!isGifMsg) {
                        // PERF FIX: this used to be the real remaining leak —
                        // any message missing a real thumbnailUrl (thumb
                        // upload failed, or an older client sent it without
                        // one) fell straight through to an EAGER full-res
                        // (720x720) download + a background MediaCache.get()
                        // full-file fetch, for every such bubble, on chat
                        // open/scroll. That's why full images kept
                        // downloading immediately even after the main
                        // thumbnail path was fixed.
                        //
                        // Fix: derive a lightweight Cloudinary transform URL
                        // from fullUrl (no thumbnailUrl needed, no extra
                        // upload — see CloudinaryUploader.deriveThumbUrl) and
                        // use that for the bubble instead. Full resolution
                        // still only loads on tap, via showImageActionSheet
                        // below, which is already passed the real fullUrl.
                        // PERF: force webp (see comment above) instead of
                        // f_auto's per-request negotiation guess.
                        String derivedThumb = com.callx.app.utils.CloudinaryUploader
                                .deriveThumbUrl(fullUrl, 200, "webp");
                        // FIX: same cache-first pattern as the thumbUrl branch
                        // above — otherwise this fallback path reintroduces
                        // the identical rebind-flicker for any image whose
                        // thumbnailUrl upload failed.
                        final String derivedPoolKey = poolKey(derivedThumb, 200, 200);
                        Bitmap derivedPoolHit = MEDIA_BITMAP_CACHE.get(derivedPoolKey);
                        if (derivedPoolHit != null && !derivedPoolHit.isRecycled()) {
                            h.ivImage.setImageBitmap(derivedPoolHit);
                        } else {
                            glide(ctx)
                                .asBitmap()
                                .load(derivedThumb)
                                .apply(THUMB_RGB565)
                                .override(200, 200)
                                // NOTE: no TinyThumbBlurTransformation here —
                                // derivedThumb is a real 200px Cloudinary
                                // webp transform (not the 24×24 ImageCompressor
                                // thumb), so it's already sharp; blurring it
                                // would just throw away quality for nothing.
                                .placeholder(R.drawable.bg_skeleton_rect)
                                .error(R.drawable.bg_skeleton_rect)
                                .listener(new com.bumptech.glide.request.RequestListener<Bitmap>() {
                                    @Override
                                    public boolean onLoadFailed(@Nullable com.bumptech.glide.load.engine.GlideException e,
                                            Object model, com.bumptech.glide.request.target.Target<Bitmap> target,
                                            boolean isFirstResource) {
                                        return false;
                                    }
                                    @Override
                                    public boolean onResourceReady(Bitmap resource, Object model,
                                            com.bumptech.glide.request.target.Target<Bitmap> target,
                                            com.bumptech.glide.load.DataSource dataSource, boolean isFirstResource) {
                                        putBitmapSafely(MEDIA_BITMAP_CACHE, derivedPoolKey, resource);
                                        return false;
                                    }
                                })
                                .into(h.ivImage);
                        }
                    } else {
                        // GIF: asGif() se URL directly load karo — MediaCache file use
                        // mat karo kyunki file mein .gif extension nahi hogi, Glide
                        // decode fail karta hai. Glide DiskCache GIF cache kar lega.
                        glide(ctx)
                            .asGif()
                            .load(fullUrl)
                            .apply(THUMB_RGB565)
                            .override(thumbPx(ctx), thumbPx(ctx)) // PERF #4: density-aware; GIFs are heavy at full res
                            .placeholder(R.drawable.bg_skeleton_rect)
                            .error(R.drawable.bg_skeleton_rect)
                            .into(h.ivImage);
                    }

                    // Click → WhatsApp-style image action bottom sheet, UNLESS
                    // we're in multi-select mode — then a tap should toggle
                    // this item's selection (same as text bubbles), not jump
                    // straight into the full-screen viewer.
                    h.ivImage.setOnClickListener(v -> {
                        if (multiSelectMode) {
                            h.itemView.callOnClick();
                            return;
                        }
                        showImageActionSheet(ctx, m, fullUrl, thumbUrl != null ? thumbUrl : fullUrl,
                                com.callx.app.utils.MediaViewerSourceRect.ofView(h.ivImage));
                    });
                    // Long-press → GAP FIX: this used to jump STRAIGHT to
                    // showActionBottomSheet(), skipping multi-select mode
                    // entirely — but that action sheet's option list (Reply/
                    // Copy/Star/Pin/Forward/Delete) has no "Info" entry at all.
                    // Text bubbles instead enter multi-select mode first (see
                    // h.itemView's long-click below), which shows the selection
                    // toolbar with an Info button wired to
                    // showMessageInfoDialog() — that's the ONLY way "Message
                    // Info" was reachable, and images never had a path to it.
                    // Now mirrors text exactly: first long-press selects (Info
                    // button available in the toolbar); a second long-press
                    // while already selecting still opens the full action sheet.
                    h.ivImage.setOnLongClickListener(v -> {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        if (!multiSelectMode) {
                            enterMultiSelectMode(m);
                            if (actionListener != null) showActionBottomSheet(ctx, m);
                        } else {
                            h.itemView.callOnClick();
                        }
                        return true;
                    });

                    // ── MANUAL DOWNLOAD OVERLAY (WhatsApp-style) ─────────────
                    // Received images only — bubble keeps showing the blurred
                    // low-res thumbnail underneath until the user taps the
                    // pill; only then is fullUrl actually fetched. Sent
                    // messages (sender's own upload) and GIFs skip this.
                    if (h.fl_download_overlay != null && !sent && !isGifMsg) {
                        bindDownloadOverlay(ctx, h, fullUrl, m);
                    } else if (h.fl_download_overlay != null) {
                        h.fl_download_overlay.setVisibility(View.GONE);
                    }

                    // GAP FIX: this legacy bubble is the ONLY place a
                    // combined image+voice+caption send ever renders (see
                    // isCanvasEligible), but it had no caption view at all —
                    // Canvas's cv.bindMedia(...) draws m.caption itself, the
                    // legacy layout never did, so the caption text the user
                    // typed silently never appeared. Same WhatsApp-style
                    // bottom scrim + text as the multi-photo group caption
                    // (see MediaGroupLayoutHelper) — now applied here too.
                    bindImageCaptionOnLegacyBubble(h, m);
                }
                break;
            // ── MULTI MEDIA (WhatsApp-style grid, multi-image send) ──────
            case "multi_media": {
                if (h.llMediaGroup != null && m.mediaItems != null && !m.mediaItems.isEmpty()) {
                    h.llMediaGroup.setVisibility(View.VISIBLE);
                    String groupMsgId = (m.id != null && !m.id.isEmpty()) ? m.id : m.messageId;
                    MediaGroupLayoutHelper.populate(ctx, h.llMediaGroup, m.mediaItems, m.caption,
                            chatId, groupMsgId);
                    // GAP FIX: same bug as the single-image/video bubbles —
                    // this jumped STRAIGHT to showActionBottomSheet(), whose
                    // option list (Reply/Copy/Star/Pin/Forward/Delete) has no
                    // "Info" entry at all. Now mirrors every other bubble
                    // type: first long-press enters multi-select mode (Info
                    // button available in the selection toolbar); a second
                    // long-press while already selecting opens the full
                    // action sheet.
                    h.llMediaGroup.setOnLongClickListener(v -> {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        if (!multiSelectMode) {
                            enterMultiSelectMode(m);
                            if (actionListener != null) showActionBottomSheet(ctx, m);
                        } else {
                            h.itemView.callOnClick();
                        }
                        return true;
                    });
                } else {
                    // Defensive fallback — if mediaItems somehow came through empty
                    // (e.g. legacy/partial data), at least show something instead
                    // of a blank bubble.
                    h.tvMessage.setVisibility(View.VISIBLE);
                    h.tvMessage.setText("\uD83D\uDCF7 Photos");
                }
                break;
            }
            case "video": {
                // POLISH: Use fl_video + iv_video_thumb (thumbnail + play overlay)
                // Prefer thumbnailUrl (Cloudinary thumb) over raw video URL for preview
                final String vMid = m.messageId != null ? m.messageId : m.id;
                ensureVideoInflated(h); // ViewStub lazy inflate
                if (h.flVideo != null && h.ivVideoThumb != null) {
                    h.flVideo.setVisibility(View.VISIBLE);
                    if (h.ivImage != null) h.ivImage.setVisibility(View.GONE);
                    String vUrl   = m.mediaUrl != null ? m.mediaUrl : m.text;
                    // BUG FIX (v44): Never fall back to the raw video URL —
                    // Glide.asBitmap() on an mp4 URL silently downloads the
                    // whole file trying to decode a frame.  Use null so the
                    // skeleton placeholder shows until thumbnailUrl is fixed
                    // by the @PropertyName mapping.
                    String thumbUrl = (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty())
                            ? m.thumbnailUrl : null;
                    if (thumbUrl != null) {
                    glide(ctx)
                        .load(thumbUrl)
                        .apply(THUMB_RGB565)
                        .thumbnail(0.1f) // PERF: render 10% low-res frame instantly, then upgrade
                        .override(thumbPx(ctx), thumbPx(ctx)) // PERF #4: density-aware size
                        // FIX: .transform() after .centerCrop() (or vice
                        // versa) overwrites the prior one in Glide — they
                        // must go in via a single MultiTransformation to
                        // both apply. Blur radius here matches the tiny
                        // 24×24-longest-side thumbUrl source (see
                        // ImageCompressor). ORDER FIX: blur now runs BEFORE
                        // centerCrop (was after) — blurring the still-tiny,
                        // aspect-preserved source is cheaper and correct;
                        // blurring AFTER centerCrop meant blurring an
                        // already-upscaled/cropped bubble bitmap, which is
                        // more work and can smear the crop's edges.
                        .transform(new com.bumptech.glide.load.MultiTransformation<>(
                                new com.callx.app.utils.TinyThumbBlurTransformation(3),
                                new com.bumptech.glide.load.resource.bitmap.CenterCrop()))
                        .placeholder(R.drawable.bg_skeleton_rect)
                        .into(h.ivVideoThumb);
                    } // else: BlurHash / skeleton stays until thumb URL arrives
                    // Duration overlay
                    if (h.tvDuration != null && m.duration != null && m.duration > 0) {
                        h.tvDuration.setText(formatVoiceDuration(m.duration));
                        h.tvDuration.setVisibility(View.VISIBLE);
                    }
                    // GAP FIX: this block never had a setOnLongClickListener
                    // at all — flVideo was only setOnClickListener (play),
                    // which makes it clickable but NOT long-clickable, so a
                    // long-press here did literally nothing (no multi-select,
                    // no action sheet, no way to reach "Message Info"). Same
                    // fix as the single-image bubble: tap opens the player
                    // normally, but a tap while already in multi-select mode
                    // toggles selection instead; long-press enters
                    // multi-select (Info button in the toolbar) the first
                    // time, and opens the full action sheet on a second
                    // long-press while already selecting.
                    h.flVideo.setOnClickListener(v -> {
                        if (multiSelectMode) {
                            h.itemView.callOnClick();
                            return;
                        }
                        // Telegram-style chat-wide gallery — see
                        // openChatMediaViewer's doc. WhatsApp-style
                        // local-first still applies (renders from
                        // m.mediaLocalPath full-quality when present).
                        // Also still lets MediaViewerActivity publish
                        // playback presence (chatPlayback/{chatId}/{uid})
                        // via the chatId/messageId extras it sets internally.
                        offerBubbleShutter(h.ivVideoThumb);
                        openChatMediaViewer(ctx, chatId, vMid, -1,
                                vUrl, videoShutterThumb(m, vUrl), "video", null,
                                m.mediaLocalPath, null,
                                com.callx.app.utils.MediaViewerSourceRect.ofView(h.flVideo),
                                currentUid != null && currentUid.equals(m.senderId));
                    });
                    h.flVideo.setOnLongClickListener(v -> {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        if (!multiSelectMode) {
                            enterMultiSelectMode(m);
                            if (actionListener != null) showActionBottomSheet(ctx, m);
                        } else {
                            h.itemView.callOnClick();
                        }
                        return true;
                    });
                } else if (h.ivImage != null) {
                    // Fallback: layout without fl_video — show thumbnail in ivImage
                    h.ivImage.setVisibility(View.VISIBLE);
                    String vUrl     = m.mediaUrl != null ? m.mediaUrl : m.text;
                    // BUG FIX: was falling back to vUrl (the raw video file)
                    // when thumbnailUrl was missing — same mistake called out
                    // above at the flVideo branch (BUG FIX v44): Glide tries
                    // to decode an mp4 as an image and ends up downloading
                    // the whole file. Now: only load when a real thumbnailUrl
                    // exists, else leave the skeleton placeholder up.
                    String thumbUrl = (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty())
                            ? m.thumbnailUrl : null;
                    if (thumbUrl != null) {
                        glide(ctx).load(thumbUrl)
                            .apply(THUMB_RGB565)
                            .override(thumbPx(ctx), thumbPx(ctx)) // PERF #4: density-aware size
                            .transform(new com.callx.app.utils.TinyThumbBlurTransformation(3))
                            .placeholder(R.drawable.bg_skeleton_rect)
                            .into(h.ivImage);
                    } else {
                        h.ivImage.setImageResource(R.drawable.bg_skeleton_rect);
                    }
                    h.ivImage.setOnClickListener(v -> {
                        if (multiSelectMode) {
                            h.itemView.callOnClick();
                            return;
                        }
                        // Telegram-style chat-wide gallery — see
                        // openChatMediaViewer's doc.
                        offerBubbleShutter(h.ivImage);
                        openChatMediaViewer(ctx, chatId, vMid, -1,
                                vUrl, videoShutterThumb(m, vUrl), "video", null,
                                m.mediaLocalPath, null,
                                com.callx.app.utils.MediaViewerSourceRect.ofView(h.ivImage),
                                currentUid != null && currentUid.equals(m.senderId));
                    });
                    // GAP FIX: same missing long-press wiring as the flVideo
                    // branch above — this fallback thumbnail had no way to
                    // reach multi-select/Message Info either.
                    h.ivImage.setOnLongClickListener(v -> {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        if (!multiSelectMode) {
                            enterMultiSelectMode(m);
                            if (actionListener != null) showActionBottomSheet(ctx, m);
                        } else {
                            h.itemView.callOnClick();
                        }
                        return true;
                    });
                }
                break;
            }
            case "audio":
                ensureAudioInflated(h, ctx, sent); // ViewStub lazy inflate
                if (h.llAudio != null && h.btnPlayPause != null) {
                    h.llAudio.setVisibility(View.VISIBLE);
                    String aUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
                    if (h.seekAudio != null) {
                        h.seekAudio.setSeed(aUrl);
                        h.seekAudio.setProgress(0f);
                    }
                    final int pos = position;
                    h.btnPlayPause.setOnClickListener(v -> toggleAudio(h, aUrl, pos));
                    // Feature 4: Speed toggle chip — 1x → 1.5x → 2x → 0.5x → 1x
                    if (h.btnAudioSpeed != null) {
                        h.btnAudioSpeed.setVisibility(View.VISIBLE);
                        h.btnAudioSpeed.setText("1×");
                        h.btnAudioSpeed.setOnClickListener(v -> {
                            // Cycle speed: 1.0 → 1.5 → 2.0 → 0.5 → 1.0
                            if      (currentPlaybackSpeed == 1.0f)  currentPlaybackSpeed = 1.5f;
                            else if (currentPlaybackSpeed == 1.5f)  currentPlaybackSpeed = 2.0f;
                            else if (currentPlaybackSpeed == 2.0f)  currentPlaybackSpeed = 0.5f;
                            else                                     currentPlaybackSpeed = 1.0f;
                            // Format label
                            String label = (currentPlaybackSpeed == 0.5f) ? "0.5×"
                                         : (currentPlaybackSpeed == 1.0f) ? "1×"
                                         : (currentPlaybackSpeed == 1.5f) ? "1.5×" : "2×";
                            h.btnAudioSpeed.setText(label);
                            // Apply to active player (API 23+)
                            if (player != null) {
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                                    try {
                                        android.media.PlaybackParams pp = new android.media.PlaybackParams();
                                        pp.setSpeed(currentPlaybackSpeed);
                                        audioPosEpoch++; player.setPlaybackParams(pp);
                                    } catch (Exception ignored) {}
                                }
                            }
                        });
                    }
                    // FIX v14: Audio preload — MediaStreamCache se pehle 512KB cache karo
                    // Taaki play button press karne par turant start ho, buffer nahi kare
                    java.io.File cachedAudio = MediaCache.getCached(ctx, aUrl);
                    if (cachedAudio == null && aUrl != null && !aUrl.isEmpty()) {
                        com.callx.app.cache.MediaStreamCache.getInstance(ctx)
                            .preloadPartial(aUrl, new com.callx.app.cache.MediaStreamCache.DownloadCallback() {
                                @Override public void onComplete(java.io.File file) {
                                    android.util.Log.d("PagingAdapter", "Audio preloaded: " + file.getName());
                                }
                                @Override public void onError(String error) {}
                                @Override public void onProgress(int percent) {}
                            });
                    }
                } else {
                    // Fallback if no audio layout
                    h.tvMessage.setVisibility(View.VISIBLE);
                    h.tvMessage.setText("Audio message");
                }
                break;
            case "file":
            case "document":
                ensureFileInflated(h, ctx, sent); // ViewStub lazy inflate
                if (h.llFile != null && h.tvFileName != null) {
                    h.llFile.setVisibility(View.VISIBLE);
                    String fName = m.fileName != null ? m.fileName : "File";
                    h.tvFileName.setText(fName);
                    if (h.btnDownload != null) {
                        String fUrl = m.mediaUrl != null ? m.mediaUrl : m.text;
                        h.btnDownload.setOnClickListener(v -> {
                            // Pehle local cache check karo
                            java.io.File cached = MediaCache.getCached(ctx, fUrl);
                            if (cached != null) {
                                FileUtils.openOrDownload(ctx, cached.toURI().toString(), fName);
                                return;
                            }
                            android.widget.Toast.makeText(ctx, R.string.media_gate_downloading_toast, android.widget.Toast.LENGTH_SHORT).show();
                            MediaCache.get(ctx, fUrl, new MediaCache.Callback() {
                                @Override public void onReady(java.io.File file) {
                                    FileUtils.openOrDownload(ctx, file.toURI().toString(), fName);
                                }
                                @Override public void onError(String reason) {
                                    FileUtils.openOrDownload(ctx, fUrl, fName);
                                }
                            });
                        });
                    }
                } else {
                    h.tvMessage.setVisibility(View.VISIBLE);
                    h.tvMessage.setText(m.fileName != null ? m.fileName : "File");
                }
                break;
            case "poll":
                // Canvas path — getItemViewType() now returns TYPE_CANVAS_SENT/RECEIVED for
                // poll messages (isCanvasEligible() returns true), so this case is never
                // reached for normal operation. Kept as a safety fallback only.
                h.tvMessage.setVisibility(View.VISIBLE);
                h.tvMessage.setText("\uD83D\uDCCA " + (m.pollQuestion != null ? m.pollQuestion : "Poll"));
                break;
            case "reel_share":
            case "reel_link": {
                // ── Inflate ViewStub on first use ──
                if (h.stubReelShare != null) {
                    h.stubReelShare.inflate();
                    h.llReelShare         = h.itemView.findViewById(R.id.ll_reel_share);
                    h.ivReelShareThumb    = h.itemView.findViewById(R.id.iv_reel_share_thumb);
                    h.ivReelShareAvatar   = h.itemView.findViewById(R.id.iv_reel_share_avatar);
                    h.tvReelShareUsername = h.itemView.findViewById(R.id.tv_reel_share_username);
                    h.tvReelShareCaption  = h.itemView.findViewById(R.id.tv_reel_share_caption);
                    // Apply circular clip to avatar via ShapeAppearance (no CircleImageView dep needed)
                    if (h.ivReelShareAvatar != null) {
                        h.ivReelShareAvatar.setClipToOutline(true);
                        h.ivReelShareAvatar.setOutlineProvider(new android.view.ViewOutlineProvider() {
                            @Override public void getOutline(android.view.View v, android.graphics.Outline outline) {
                                outline.setOval(0, 0, v.getWidth(), v.getHeight());
                            }
                        });
                    }
                    h.stubReelShare = null; // mark inflated
                }
                if (h.llReelShare == null) {
                    // Fallback: stub missing in layout, show text
                    h.tvMessage.setVisibility(View.VISIBLE);
                    h.tvMessage.setText(m.text != null ? m.text : "🎬 Reel");
                    break;
                }
                h.llReelShare.setVisibility(View.VISIBLE);

                // Username
                if (h.tvReelShareUsername != null) {
                    String uname = (m.reelShareUsername != null && !m.reelShareUsername.isEmpty())
                            ? "@" + m.reelShareUsername : "@callx_reel";
                    h.tvReelShareUsername.setText(uname);
                }
                // Avatar — load from reelShareOwnerPhoto; else in-memory cache;
                // else Firebase fallback (profileImage/photoUrl), ONCE per
                // username for the app's lifetime (PERF FIX #3).
                if (h.ivReelShareAvatar != null) {
                    String avatarUrl = m.reelShareOwnerPhoto != null ? m.reelShareOwnerPhoto : "";
                    String uKey = m.reelShareUsername != null ? m.reelShareUsername : "";
                    if (avatarUrl.isEmpty() && !uKey.isEmpty()) {
                        String cached = reelOwnerAvatarCache.get(uKey);
                        if (cached != null) {
                            avatarUrl = cached;
                            m.reelShareOwnerPhoto = cached;
                        }
                    }
                    if (!avatarUrl.isEmpty()) {
                        // FIX (advance avatar optimization): reused/connected
                        // to the same ChatAvatarBinder pipeline
                        // FollowConnectionsActivity-style rows use — L2/L3
                        // tier reuse, responsive URL, CDN/cache analytics —
                        // instead of a flat un-tiered Glide load, and shares
                        // its L2/L3 cache entries with the canvas reel-share
                        // path above for the same photo.
                        com.callx.app.cache.ChatAvatarBinder.bind(ctx, h.ivReelShareAvatar,
                                avatarUrl, 0L, android.R.drawable.ic_menu_camera,
                                com.callx.app.utils.AvatarSizeTier.forViewSizeDp(24));
                    } else if (!uKey.isEmpty()) {
                        h.ivReelShareAvatar.setImageResource(android.R.drawable.ic_menu_camera);
                        if (reelAvatarFetchInFlight.add(uKey)) {
                            final String fUKey = uKey;
                            final VH fhA = h;
                            final android.content.Context fCtxA = ctx.getApplicationContext();
                            com.google.firebase.database.FirebaseDatabase.getInstance()
                                .getReference("usernames").child(uKey).get()
                                .addOnSuccessListener(idxSnap -> {
                                    String fUid = idxSnap.getValue(String.class);
                                    if (fUid == null || fUid.isEmpty()) { reelAvatarFetchInFlight.remove(fUKey); return; }
                                    com.google.firebase.database.FirebaseDatabase.getInstance()
                                        .getReference("users").child(fUid).get()
                                        .addOnSuccessListener(child -> {
                                            reelAvatarFetchInFlight.remove(fUKey);
                                            if (!child.exists()) return;
                                            String photo = child.child("profileImage").getValue(String.class);
                                            if (photo == null || photo.isEmpty())
                                                photo = child.child("photoUrl").getValue(String.class);
                                            if (photo == null || photo.isEmpty())
                                                photo = child.child("profilePhoto").getValue(String.class);
                                            if (photo == null || photo.isEmpty()) return;
                                            reelOwnerAvatarCache.put(fUKey, photo);
                                            // Guard: only push into the ImageView if this row is
                                            // still showing the same username (it may have been
                                            // recycled to a different message by the time this
                                            // async Firebase callback returns).
                                            CharSequence curName = fhA.tvReelShareUsername != null
                                                    ? fhA.tvReelShareUsername.getText() : null;
                                            if (fhA.ivReelShareAvatar != null && curName != null
                                                    && curName.toString().equals("@" + fUKey)) {
                                                com.callx.app.cache.ChatAvatarBinder.bind(fCtxA, fhA.ivReelShareAvatar,
                                                        photo, 0L, android.R.drawable.ic_menu_camera,
                                                        com.callx.app.utils.AvatarSizeTier.forViewSizeDp(24));
                                            }
                                        })
                                        .addOnFailureListener(e -> reelAvatarFetchInFlight.remove(fUKey));
                                })
                                .addOnFailureListener(e -> reelAvatarFetchInFlight.remove(fUKey));
                        }
                    }
                }
                // Caption
                if (h.tvReelShareCaption != null) {
                    if (m.reelShareCaption != null && !m.reelShareCaption.isEmpty()) {
                        h.tvReelShareCaption.setText(m.reelShareCaption);
                        h.tvReelShareCaption.setVisibility(View.VISIBLE);
                    } else {
                        h.tvReelShareCaption.setVisibility(View.GONE);
                    }
                }
                // Thumbnail — same PERF FIX #3 pattern: in-memory cache keyed by
                // reelId, plus an in-flight guard so N rows sharing one reelId
                // (e.g. same reel forwarded/reshared multiple times in a chat)
                // only ever trigger ONE Firebase "reels/{id}" read for the
                // lifetime of the app process instead of one per bind.
                if (h.ivReelShareThumb != null) {
                    String thumbB64 = m.reelShareThumbBase64;
                    String thumb = m.reelShareThumb != null ? m.reelShareThumb : "";
                    String rKey = m.reelId != null ? m.reelId : "";
                    // Tag the row with the reelId it's currently bound to, so an
                    // async Firebase callback returning after this row got
                    // recycled to a different message can detect the mismatch
                    // and skip touching views that no longer belong to it.
                    h.itemView.setTag(R.id.iv_reel_share_thumb, rKey);
                    if (thumb.isEmpty() && (thumbB64 == null || thumbB64.isEmpty()) && !rKey.isEmpty()) {
                        String cachedThumb = reelThumbCache.get(rKey);
                        if (cachedThumb != null) {
                            thumb = cachedThumb;
                            m.reelShareThumb = cachedThumb;
                        }
                    }
                    if (thumbB64 != null && !thumbB64.isEmpty()) {
                        // WhatsApp-level: local decode, off the main thread — see
                        // ReelShareSheetFragment / ThumbnailEmbedder. Was a
                        // synchronous decode with no cache check at all (worse
                        // than the other embedded-thumb spots — this one
                        // re-decoded on EVERY bind, not just cache misses).
                        h.ivReelShareThumb.setImageResource(android.R.color.darker_gray);
                        // PERF/consistency: decodeB64ThumbAsync() decodes the
                        // embedded bytes at full resolution regardless of this
                        // key — the dimensions here only affect the
                        // decoded-pool key, not the actual decode size.
                        // This branch hardcoded a 240×240 key while the URL and
                        // Firebase-fetch branches just below already key on the
                        // card's real density-scaled size via reelCardPx() — so
                        // the same reel's thumbnail could land in the cache
                        // under two different keys depending on which branch
                        // bound it first. Matching the key here lets both
                        // branches share one cache entry for the same reel.
                        int[] cardPxB64 = reelCardPx(ctx);
                        String b64PoolKey = poolKey("b64:" + thumbB64.hashCode(), cardPxB64[0], cardPxB64[1]);
                        final String fRKeyTag = rKey;
                        decodeB64ThumbAsync(thumbB64, b64PoolKey, MEDIA_BITMAP_CACHE, decoded -> {
                            if (h.getBindingAdapterPosition() == RecyclerView.NO_POSITION) return;
                            Object curTag = h.itemView.getTag(R.id.iv_reel_share_thumb);
                            if (!fRKeyTag.equals(curTag)) return; // recycled/rebound to a different row
                            if (decoded != null) {
                                h.ivReelShareThumb.setImageBitmap(decoded);
                            } else {
                                h.ivReelShareThumb.setImageResource(android.R.color.darker_gray);
                            }
                        });
                    } else if (!thumb.isEmpty()) {
                        int[] cardPx = reelCardPx(ctx);
                        glide(ctx)
                                .load(thumb)
                                .apply(THUMB_RGB565)
                                .override(cardPx[0], cardPx[1]) // PERF: decode at the card's real density-scaled size, not a fixed guess
                                .centerCrop()
                                .placeholder(android.R.color.darker_gray)
                                .into(h.ivReelShareThumb);
                    } else if (!rKey.isEmpty() && reelThumbFetchInFlight.add(rKey)) {
                        final VH fh = h;
                        final String fRKey = rKey;
                        final android.content.Context fCtxT = ctx.getApplicationContext();
                        final int[] cardPxFb = reelCardPx(ctx);
                        com.google.firebase.database.FirebaseDatabase.getInstance()
                            .getReference("reels").child(rKey)
                            .addListenerForSingleValueEvent(new com.google.firebase.database.ValueEventListener() {
                                @Override public void onDataChange(@androidx.annotation.NonNull com.google.firebase.database.DataSnapshot snap) {
                                    reelThumbFetchInFlight.remove(fRKey);
                                    if (!snap.exists()) return;
                                    String t = snap.child("thumbUrl").getValue(String.class);
                                    if (t == null || t.isEmpty())
                                        t = snap.child("thumbnailUrl").getValue(String.class);
                                    boolean rowStillMatches = fRKey.equals(fh.itemView.getTag(R.id.iv_reel_share_thumb));
                                    if (t != null && !t.isEmpty()) {
                                        reelThumbCache.put(fRKey, t);
                                        if (fh.ivReelShareThumb != null && rowStillMatches) {
                                            glide(fCtxT).load(t)
                                                .apply(THUMB_RGB565)
                                                .override(cardPxFb[0], cardPxFb[1])
                                                .centerCrop()
                                                .into(fh.ivReelShareThumb);
                                        }
                                    }
                                    if (!rowStillMatches) return;
                                    String u = snap.child("ownerName").getValue(String.class);
                                    if (u == null || u.isEmpty())
                                        u = snap.child("username").getValue(String.class);
                                    if (u != null && !u.isEmpty() && fh.tvReelShareUsername != null)
                                        fh.tvReelShareUsername.setText("@" + u);
                                    // Also load avatar if not yet loaded, and warm the avatar cache.
                                    String ap = snap.child("ownerPhoto").getValue(String.class);
                                    if (ap == null || ap.isEmpty())
                                        ap = snap.child("profileImage").getValue(String.class);
                                    if (ap != null && !ap.isEmpty()) {
                                        if (u != null && !u.isEmpty()) reelOwnerAvatarCache.put(u, ap);
                                        if (fh.ivReelShareAvatar != null) {
                                            // FIX (avatar-optimization — reuse core pipeline): was a
                                            // flat, un-tiered 48x48 Glide load straight into the
                                            // ImageView — the one reel-share avatar spot that stayed
                                            // disconnected from ChatAvatarBinder/AvatarBinderCore.
                                            // Now shares the same responsive/version-tagged URL,
                                            // ChatAvatarL2Cache/L3 write-through, and
                                            // AvatarCacheAnalytics recording as the happy-path bind
                                            // above (24dp tier, same cache entries for this photo).
                                            com.callx.app.cache.ChatAvatarBinder.bind(fCtxT, fh.ivReelShareAvatar,
                                                    ap, 0L, android.R.drawable.ic_menu_camera,
                                                    com.callx.app.utils.AvatarSizeTier.forViewSizeDp(24));
                                        }
                                    }
                                    String c = snap.child("caption").getValue(String.class);
                                    if (c != null && !c.isEmpty() && fh.tvReelShareCaption != null) {
                                        fh.tvReelShareCaption.setText(c);
                                        fh.tvReelShareCaption.setVisibility(View.VISIBLE);
                                    }
                                }
                                @Override public void onCancelled(@androidx.annotation.NonNull com.google.firebase.database.DatabaseError e) {
                                    reelThumbFetchInFlight.remove(fRKey);
                                }
                            });
                    }
                }
                // Tap to open reel
                final String fReelId  = m.reelId      != null ? m.reelId      : "";
                final String fReelUrl = m.reelShareUrl != null ? m.reelShareUrl : "";
                h.llReelShare.setOnClickListener(v -> {
                    String deepLink = !fReelId.isEmpty()
                            ? com.callx.app.utils.Constants.DEEP_LINK_BASE_URL + "/reel/" + fReelId
                            : fReelUrl;
                    if (!deepLink.isEmpty()) {
                        try {
                            android.content.Intent ri = new android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(deepLink));
                            ri.setPackage(ctx.getPackageName());
                            ri.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            ctx.startActivity(ri);
                        } catch (Exception ignored) {}
                    }
                });
                break;
            }
            case "contact": {
                // Inflate stub on first use
                if (h.stubContact != null) {
                    h.llContact = h.stubContact.inflate();
                    h.stubContact = null;
                }
                if (h.llContact == null) {
                    h.tvMessage.setVisibility(View.VISIBLE);
                    h.tvMessage.setText(m.contactName != null ? "📇 " + m.contactName : "📇 Contact");
                    break;
                }
                h.llContact.setVisibility(View.VISIBLE);
                com.callx.app.conversation.controllers.ChatContactShareController
                        .bindBubble(h.llContact, m);
                h.llContact.setOnLongClickListener(v -> {
                    if (actionListener != null) showActionBottomSheet(ctx, m);
                    return true;
                });
                break;
            }
            case "location": {
                // Inflate stub on first use
                if (h.stubLocation != null) {
                    h.llLocation = h.stubLocation.inflate();
                    h.stubLocation = null;
                }
                if (h.llLocation == null) {
                    h.tvMessage.setVisibility(View.VISIBLE);
                    h.tvMessage.setText(m.locationAddress != null ? "📍 " + m.locationAddress : "📍 Location");
                    break;
                }
                h.llLocation.setVisibility(View.VISIBLE);
                com.callx.app.conversation.controllers.ChatLocationShareController
                        .bindBubble(h.llLocation, m);
                h.llLocation.setOnLongClickListener(v -> {
                    if (actionListener != null) showActionBottomSheet(ctx, m);
                    return true;
                });
                break;
            }
            default: // "text", "emoji", etc.
                h.tvMessage.setVisibility(View.VISIBLE);
                String txt = m.text != null ? m.text : "";
                // Feature 3: Spoiler text — parse ||hidden|| syntax before edited suffix
                final String spoilerMsgId = m.messageId != null ? m.messageId : m.id;
                if (com.callx.app.utils.SpoilerTextHelper.hasSpoiler(txt)) {
                    final String fTxt = txt;
                    final int fPos   = position;
                    java.util.Set<Integer> revealed = revealedSpoilers.computeIfAbsent(
                            spoilerMsgId, k -> new java.util.HashSet<>());
                    android.text.SpannableString spoilerSpan = com.callx.app.utils.SpoilerTextHelper.apply(
                            fTxt, revealed, () -> {
                                // Record which spans are now revealed via the span objects
                                android.text.SpannableString cur = null;
                                if (h.tvMessage.getText() instanceof android.text.SpannableString)
                                    cur = (android.text.SpannableString) h.tvMessage.getText();
                                if (cur != null) {
                                    com.callx.app.chat.ui.SpoilerSpan[] spans = cur.getSpans(
                                            0, cur.length(), com.callx.app.chat.ui.SpoilerSpan.class);
                                    if (spans != null) for (com.callx.app.chat.ui.SpoilerSpan sp : spans)
                                        if (sp.isRevealed()) revealed.add(cur.getSpanStart(sp));
                                }
                                notifyItemChanged(fPos);
                            });
                    if (spoilerSpan != null) {
                        if (Boolean.TRUE.equals(m.edited))
                            spoilerSpan = android.text.SpannableString.valueOf(
                                    android.text.TextUtils.concat(spoilerSpan, " (edited)"));
                        h.tvMessage.setText(spoilerSpan);
                        h.tvMessage.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
                        break; // skip the rest of the default case text binding
                    }
                }
                if (Boolean.TRUE.equals(m.edited)) txt += " (edited)";
                // ── Font Style — cached static Typeface, no allocation ────────
                h.tvMessage.setTypeface(TF_NORMAL);
                // ── Font Size — moved to onCreateViewHolder for constant case ──
                // Only call here for safety (noop if already set at create time)
                // ── Clickable links: URLs, phone numbers, emails ─────────────
                // PERF: check the linkify cache before running Linkify's regex
                // passes — see linkifiedTextCache field comment. Cache hit means
                // "spanned instanceof String" tells us there was no link (we
                // only ever store the plain String in that case), no need to
                // re-derive mightHaveLink.
                final String linkCacheKey = (m.messageId != null ? m.messageId : m.id) + "#" + txt.hashCode();
                CharSequence spanned;
                boolean mightHaveLink;
                synchronized (precomputeCacheLock) {
                    spanned = linkifiedTextCache.get(linkCacheKey);
                }
                if (spanned != null) {
                    mightHaveLink = !(spanned instanceof String);
                } else {
                    mightHaveLink = txt.contains("http://")
                            || txt.contains("https://")
                            || txt.contains("www.")
                            || txt.contains("@")
                            || (txt.length() >= 7 && txt.contains("+"));
                    // PERF/RAM: SpannableString always carries an internal span
                    // array even with zero spans attached — for the common
                    // plain-text message (no link) that's a pure-waste
                    // allocation on every single bind. Only pay for it when
                    // Linkify actually has something to attach.
                    if (mightHaveLink) {
                        android.text.SpannableString linkSpanned = new android.text.SpannableString(txt);
                        android.text.util.Linkify.addLinks(linkSpanned,
                            android.text.util.Linkify.WEB_URLS |
                            android.text.util.Linkify.PHONE_NUMBERS |
                            android.text.util.Linkify.EMAIL_ADDRESSES);
                        spanned = linkSpanned;
                    } else {
                        spanned = txt;
                    }
                    synchronized (precomputeCacheLock) {
                        linkifiedTextCache.put(linkCacheKey, spanned);
                    }
                }
                boolean isSentMsg = currentUid.equals(m.senderId);
                if (mightHaveLink) {
                    // Link color matching bubble theme
                    int linkColor = isSentMsg ? 0xFFB3E5FC : 0xFF1565C0;
                    h.tvMessage.setLinkTextColor(linkColor);
                    h.tvMessage.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
                    h.tvMessage.setHighlightColor(0x33FFFFFF);
                } else {
                    // Plain text — remove MovementMethod so RecyclerView keeps scroll events
                    h.tvMessage.setMovementMethod(null);
                }
                h.tvMessage.setAlpha(1f);
                h.tvMessage.setTextColor(
                    com.callx.app.utils.ChatThemeManager.get(ctx).getTextColor(ctx, isSentMsg));

                // ── BUG FIX (v45-4): PrecomputedTextCompat REMOVED entirely ──
                // The previous "perf" path replaced the just-set plain text
                // with a PrecomputedTextCompat result (sync or async) after
                // the fact. Even the "synchronous" branch swapped the
                // TextView's text a second time via
                // TextViewCompat.setPrecomputedText() with a layout built
                // from Params captured off a TextView whose width isn't
                // guaranteed final yet on a freshly-inflated/cold-open
                // holder — occasionally resolving to a different line count
                // than plain setText() would, so the bubble's measured
                // height (first pass) and its actually-drawn content
                // (second, silently-swapped pass) disagreed. That mismatch
                // is exactly the "kabhi pura bubble dikhta hai, kabhi thoda
                // sa dikhta hai" bug — and it could recur any time the swap
                // and the real layout width disagreed, not only in the old
                // async branch. Root-caused for good by removing the second
                // pass entirely: a single plain setText() call is the only
                // thing that ever sets tv_message's content, so there is
                // only ever ONE measurement of it, period. No swap, no
                // possible mismatch, no "thoda sa dikhta hai" — guaranteed,
                // not just in the common case.
                //
                // BUG FIX: footerReservePx used to be computed from
                // h.tvTime's CURRENT (possibly stale, recycled-from-a-
                // previous-message) text, read before this message's own
                // time was ever set on it. Now computed straight from this
                // message's own timestamp so the reserved gap always
                // matches the footer that will actually be drawn.
                String footerTimeStr = m.timestamp > 0 ? formatTime(m.timestamp) : null;
                int footerReservePx = computeFooterReservePx(h, m, isSentMsg, footerTimeStr);
                CharSequence displaySpanned = appendFooterReserve(spanned, footerReservePx);

                // Set message text directly. (An earlier "precompute"
                // path here called TextViewCompat.setTextFuture(), which
                // does not exist on TextViewCompat and never compiled as
                // written — removed. See v45-4 bug-fix note above: a single
                // plain setText() call is the only thing that should ever
                // set tv_message's content, so there is only ever ONE
                // measurement of it.)
                h.tvMessage.setText(displaySpanned);
                h.textBindToken++;

                // ── @mention blue highlight + search yellow highlight ─────────
                // Applied AFTER the single setText() so the underlying linkified
                // spans are already in place. We read the TextView's current text
                // into a SpannableStringBuilder (preserving link spans), append
                // our extra spans on top, then do one final setText(). This is
                // safe because we only reach this branch for text/emoji messages
                // whose content was just set a line above — no stale state risk.
                boolean hasMention = txt.contains("@");
                boolean hasSearch  = activeSearchQuery != null && !activeSearchQuery.isEmpty()
                                     && txt.toLowerCase(java.util.Locale.getDefault())
                                            .contains(activeSearchQuery.toLowerCase(java.util.Locale.getDefault()));
                if (hasMention || hasSearch) {
                    android.text.SpannableStringBuilder overlay =
                            new android.text.SpannableStringBuilder(h.tvMessage.getText());
                    // @mention — blue foreground
                    if (hasMention) {
                        java.util.regex.Matcher mm = MENTION_PATTERN.matcher(txt);
                        while (mm.find()) {
                            int ms = mm.start(), me = mm.end();
                            if (ms < overlay.length() && me <= overlay.length()) {
                                overlay.setSpan(
                                    new android.text.style.ForegroundColorSpan(MENTION_COLOR),
                                    ms, me,
                                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                        }
                    }
                    // Search — yellow background
                    if (hasSearch) {
                        String lq = activeSearchQuery.toLowerCase(java.util.Locale.getDefault());
                        String lt = txt.toLowerCase(java.util.Locale.getDefault());
                        int si = 0;
                        while ((si = lt.indexOf(lq, si)) != -1) {
                            int se = si + lq.length();
                            if (se <= overlay.length()) {
                                overlay.setSpan(
                                    new android.text.style.BackgroundColorSpan(0xFFFFEB3B),
                                    si, se,
                                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                            si = se;
                        }
                    }
                    h.tvMessage.setText(overlay);
                }
                // ── end mention/search overlay ─────────────────────────────────

                // ── Link preview (ViewStub lazy inflate) ─────────────────────
                // BUG FIX (cold-open big bubble / "shrinks on selection"):
                // ensureLinkPreviewInflated() used to run for EVERY text
                // message (any m.text != null), not just ones with a URL.
                // layout_msg_link_preview.xml's root has no
                // android:visibility="gone", so the moment the ViewStub
                // inflated, an EMPTY-but-VISIBLE match_parent-width preview
                // card appeared inside content_frame — stretching that
                // fresh bubble to full row width on first bind. The old
                // GONE-guard above only worked once h.llLinkPreview was
                // already non-null, i.e. AFTER a stub had already been
                // inflated once — which is exactly why entering selection
                // mode (forcing a rebind of the already-inflated holder)
                // made the bubble "shrink" to its correct size instead of
                // the underlying bug being fixed.
                //
                // Fix: detect the URL FIRST, and only inflate the stub
                // (and touch h.llLinkPreview) when a URL genuinely exists.
                // For plain text (the overwhelming majority of messages)
                // the stub is never inflated at all, and any leftover
                // preview card on a *recycled* holder is explicitly hidden.
                String cachedText = (String) h.tvMessage.getTag(R.id.tv_message);
                String previewUrl;
                if (m.text != null && m.text.equals(cachedText)) {
                    previewUrl = h.llLinkPreview != null ? (String) h.llLinkPreview.getTag() : null;
                    if (previewUrl == null) previewUrl = com.callx.app.utils.LinkPreviewFetcher.extractFirstUrl(m.text);
                } else {
                    if (m.text != null) h.tvMessage.setTag(R.id.tv_message, m.text);
                    previewUrl = m.text != null ? com.callx.app.utils.LinkPreviewFetcher.extractFirstUrl(m.text) : null;
                }

                if (previewUrl != null) {
                    ensureLinkPreviewInflated(h, isSentMsg); // inflate only when actually needed
                }

                if (h.llLinkPreview != null) {
                    if (previewUrl == null) {
                        // Recycled holder previously showed a link preview
                        // but this message has none — hide the leftover card.
                        h.llLinkPreview.setVisibility(View.GONE);
                    } else {
                        // Keep the preview slot laid out from the first bind.
                        // Previously it stayed INVISIBLE until the async OG
                        // callback, then VISIBLE (and the thumbnail changed
                        // GONE -> VISIBLE), which could trigger two extra
                        // RecyclerView measure/layout passes during a fling.
                        // The slot is now a stable 120dp placeholder; async
                        // work only replaces text/bitmap content.
                        if (h.tvLinkDomain != null) h.tvLinkDomain.setText("");
                        if (h.tvLinkTitle != null) h.tvLinkTitle.setText("");
                        if (h.ivLinkThumb != null) {
                            glide(ctx).clear(h.ivLinkThumb);
                            h.ivLinkThumb.setBackgroundColor(0xFF2A2A2A);
                            h.ivLinkThumb.setImageDrawable(null);
                            h.ivLinkThumb.setVisibility(View.VISIBLE);
                        }
                        h.llLinkPreview.setVisibility(View.VISIBLE);
                        // Tag itemView with URL so we detect stale VH on recycle
                        h.llLinkPreview.setTag(previewUrl);
                        // FIX: must be final for use inside anonymous inner class
                        final String finalPreviewUrl = previewUrl;
                        com.callx.app.utils.LinkPreviewFetcher.fetch(finalPreviewUrl,
                                new com.callx.app.utils.LinkPreviewFetcher.Callback() {
                            @Override public void onResult(com.callx.app.utils.LinkPreviewFetcher.Result r) {
                                // Guard against recycled VH
                                if (!finalPreviewUrl.equals(h.llLinkPreview.getTag())) return;
                                if (h.tvLinkDomain != null) h.tvLinkDomain.setText(r.domain);
                                if (h.tvLinkTitle  != null) h.tvLinkTitle.setText(r.title);
                                if (h.ivLinkThumb  != null) {
                                    if (r.imageUrl != null && !r.imageUrl.isEmpty()) {
                                        glide(ctx)
                                            .load(r.imageUrl)
                                            .apply(THUMB_RGB565)
                                            .override(300, 300)
                                            .centerCrop()
                                            .into(h.ivLinkThumb);
                                    }
                                }
                                // Tapping the card opens the URL in browser
                                h.llLinkPreview.setOnClickListener(v -> {
                                    Intent browserIntent = new Intent(
                                            Intent.ACTION_VIEW, android.net.Uri.parse(r.url));
                                    browserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                    ctx.startActivity(browserIntent);
                                });
                            }
                            @Override public void onError(String url) {
                                if (!finalPreviewUrl.equals(h.llLinkPreview.getTag())) return;
                                h.llLinkPreview.setVisibility(View.GONE);
                            }
                        });
                    }
                }
                break;
        }

        // ── Delivery status (sent messages only) ─────────────────
        if (sent && h.tvStatus != null) {
            h.tvStatus.setVisibility(View.VISIBLE);
            String status = m.status != null ? m.status : "sent";
            // TICK ADVANCE #4: WhatsApp-style symmetry — if I've turned OFF
            // read receipts myself, I don't get to see the other person's
            // blue tick either, even though the real Firebase status is
            // "read". Display-only downgrade; the real status is untouched.
            //
            // ULTRA-OPT (resurrected key-derivation bug): this used to call
            // `new SecurityManager(ctx)` directly instead of the singleton
            // accessor SecurityManager.get(ctx) — bypassing the exact fix
            // SecurityManager's own class doc describes (opening a chat
            // with N read/seen sent messages re-ran full AES256 key
            // derivation via EncryptedSharedPreferences.create(), ~100-300ms
            // EACH, once per visible tick instead of once per process).
            if (("read".equals(status) || "seen".equals(status))
                    && !com.callx.app.utils.SecurityManager.get(ctx).isReadReceiptsEnabled()) {
                status = "delivered";
            }
            switch (status) {
                case "seen":
                case "read":
                    h.tvStatus.setText("✓✓");
                    h.tvStatus.setTextColor(
                        com.callx.app.utils.ChatThemeManager.getTickColor(true));
                    break;
                case "delivered":
                    h.tvStatus.setText("✓✓");
                    h.tvStatus.setTextColor(
                        com.callx.app.utils.ChatThemeManager.getTickColor(false));
                    break;
                case "pending":
                    // Clock icon — sent locally, not yet reached Firebase
                    h.tvStatus.setText("🕐");
                    h.tvStatus.setTextColor(0xFFAAAAAA);
                    break;
                case "uploading":
                    // WhatsApp-style local-first media bubble — clock icon,
                    // same treatment as "pending" (the bubble's own spinner
                    // ring is what actually shows upload progress).
                    h.tvStatus.setText("🕐");
                    h.tvStatus.setTextColor(0xFFAAAAAA);
                    h.tvStatus.setOnClickListener(null);
                    break;
                case "failed":
                    // Error icon — Firebase push rejected; tap to retry
                    h.tvStatus.setText("⚠");
                    h.tvStatus.setTextColor(0xFFFF5555);
                    h.tvStatus.setOnClickListener(v -> {
                        if (actionListener != null) actionListener.onRetry(m);
                    });
                    break;
                default: // "sent" — one grey tick
                    h.tvStatus.setText("✓");
                    h.tvStatus.setTextColor(
                        com.callx.app.utils.ChatThemeManager.getTickColor(false));
                    h.tvStatus.setOnClickListener(null);
                    break;
            }
        } else if (h.tvStatus != null) {
            h.tvStatus.setVisibility(View.GONE);
        }

        // ── Disappearing message countdown ────────────────────────────────
        // PERF: shared ExpiryTickManager handler instead of a per-row CountDownTimer.
        expiryUnregister(h); // v448
        if (h.tvExpiry != null) {
            long expiresAt = m.expiresAt != null ? m.expiresAt : 0L;
            long remaining = expiresAt - System.currentTimeMillis();
            if (expiresAt > 0 && remaining > 0) {
                h.tvExpiry.setVisibility(View.VISIBLE);
                h.tvExpiry.setText("⏳ " + formatRemaining(remaining));
                h.expiryRegistered = true;
                com.callx.app.utils.ExpiryTickManager.get().register(h, expiresAt,
                        new com.callx.app.utils.ExpiryTickManager.Listener() {
                    @Override public void onTick(long ms) {
                        if (h.tvExpiry != null)
                            h.tvExpiry.setText("⏳ " + formatRemaining(ms));
                    }
                    @Override public void onFinish() {
                        h.expiryRegistered = false; // manager already dropped the entry
                        if (h.tvExpiry != null) h.tvExpiry.setVisibility(View.GONE);
                    }
                });
            } else {
                h.tvExpiry.setVisibility(View.GONE);
            }
        }

        // ── Long press — multi-select mode ya action sheet ─────────────────
        h.itemView.setOnLongClickListener(v -> {
            // FIX: Haptic feedback on long press — production apps always do this
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            if (!multiSelectMode) {
                // WhatsApp-style: select + show top toolbar + open the
                // reaction/action menu all in ONE long-press, not two.
                enterMultiSelectMode(m);
                if (actionListener != null) showActionBottomSheet(ctx, m);
            } else {
                // Already selecting — a long-press on another row just
                // toggles it, same as a normal tap would.
                v.performClick();
            }
            return true;
        });
        h.itemView.setOnClickListener(v -> {
            if (multiSelectMode) {
                String id = m.messageId != null ? m.messageId : m.id;
                if (id != null) {
                    if (selectedMessageIds.contains(id)) {
                        selectedMessageIds.remove(id);
                    } else {
                        selectedMessageIds.add(id);
                    }
                    // FIX: same NO_POSITION race as the canvas path — update
                    // this row's highlight directly instead of going through
                    // notifyItemChanged(h.getAdapterPosition()).
                    applySelectionHighlight(h, m);
                    if (multiSelectListener != null)
                        multiSelectListener.onSelectionChanged(selectedMessageIds.size());
                    if (selectedMessageIds.isEmpty()) exitMultiSelectMode();
                }
            }
        });
        applySelectionHighlight(h, m);
    }

    // ──────────────────────────────────────────────────────────────
    // POLL BUBBLE (advanced) — icon-badge header, frosted card,
    // radio OR checkbox vote indicator (single- vs multi-choice),
    // animated fill bars, leading-option highlight, and a status chip
    // for Closed/Anonymous polls.
    // Layout (per-bubble): ll_poll > header(iv_poll_icon, tv_poll_icon_label,
    // tv_poll_status_badge), tv_poll_question, tv_poll_subtitle,
    // ll_poll_options, tv_poll_total_votes. Each option row is
    // item_poll_option_row.xml, inflated dynamically since option count
    // is variable (2–10).
    //
    // Multi-choice polls (Message#pollMultiChoice == true) let a voter
    // tick any number of options — tapping a ticked option un-ticks it,
    // tapping an un-ticked one adds it. Single-choice polls keep the
    // original radio behaviour: tapping any option replaces your vote.
    // ──────────────────────────────────────────────────────────────
    private void bindPoll(@NonNull VH h, @NonNull Message m, boolean sent) {
        Context ctx = h.itemView.getContext();
        h.llPoll.setVisibility(View.VISIBLE);

        // PERF: memoized per-uiMode (same colors, no Resources lookup per poll bind)
        int textColor = com.callx.app.utils.ChatThemeManager.get(ctx).getTextColor(ctx, sent);

        // Recolor the fixed-white header icon to match the bubble's text color
        // so it stays legible on both light and dark bubble/theme combinations.
        if (h.ivPollIcon != null) {
            h.ivPollIcon.setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_IN);
        }

        if (h.tvPollQuestion != null) {
            h.tvPollQuestion.setText(m.pollQuestion != null ? m.pollQuestion : "");
        }

        boolean multiChoice = Boolean.TRUE.equals(m.pollMultiChoice);

        if (h.tvPollSubtitle != null) {
            h.tvPollSubtitle.setText(multiChoice ? R.string.poll_subtitle_multi_legacy : R.string.poll_subtitle_single);
            h.tvPollSubtitle.setTextColor((textColor & 0x00FFFFFF) | 0xAA000000);
        }

        java.util.List<String> options = m.pollOptions != null
                ? m.pollOptions : java.util.Collections.emptyList();
        java.util.Map<String, java.util.List<Integer>> votes = m.pollVotes != null
                ? m.pollVotes : java.util.Collections.emptyMap();
        int[] counts = com.callx.app.utils.PollJsonUtil.countVotes(votes, options.size());
        int total = com.callx.app.utils.PollJsonUtil.totalVotes(votes);
        java.util.List<Integer> myVotes = currentUid != null ? votes.get(currentUid) : null;
        if (myVotes == null) myVotes = java.util.Collections.emptyList();
        boolean closed = Boolean.TRUE.equals(m.pollClosed);
        boolean anonymous = Boolean.TRUE.equals(m.pollAnonymous);

        // Identify the leading option(s) so we can give them a subtle bold
        // treatment — but only when there IS a clear leader (skip when every
        // option is tied, including the all-zero-votes case).
        int maxCount = 0;
        for (int c : counts) if (c > maxCount) maxCount = c;
        boolean hasClearLeader = maxCount > 0;
        if (hasClearLeader) {
            int countAtMax = 0;
            for (int c : counts) if (c == maxCount) countAtMax++;
            if (countAtMax == options.size()) hasClearLeader = false;
        }

        if (h.llPollOptions != null) {
            // PERF: recycle existing option rows instead of removeAllViews + inflate
            int optCount = options.size();
            while (h.llPollOptions.getChildCount() > optCount) {
                h.llPollOptions.removeViewAt(h.llPollOptions.getChildCount() - 1);
            }
            for (int i = 0; i < optCount; i++) {
                final int optionIndex = i;
                View row;
                PollOptionRowViews rowViews;
                if (i < h.llPollOptions.getChildCount()) {
                    row = h.llPollOptions.getChildAt(i);
                    rowViews = (PollOptionRowViews) row.getTag();
                } else {
                    row = LayoutInflater.from(ctx)
                            .inflate(R.layout.item_poll_option_row, h.llPollOptions, false);
                    h.llPollOptions.addView(row);
                    rowViews = null;
                }
                // PERF: cache the 4 child views on the row itself via setTag().
                // findViewById() walks the row's view tree; with rows being
                // reused across binds (recycling, above) we'd otherwise pay
                // that walk cost every single bind even though the row's
                // structure never changes after first inflation.
                if (rowViews == null) {
                    rowViews = new PollOptionRowViews(row);
                    row.setTag(rowViews);
                }
                TextView  tvText  = rowViews.tvText;
                TextView  tvPct   = rowViews.tvPct;
                ImageView ivCheck = rowViews.ivCheck;
                View      vFill   = rowViews.vFill;

                int pct = total > 0 ? Math.round((counts[i] * 100f) / total) : 0;
                boolean isMyVote  = myVotes.contains(optionIndex);
                boolean isLeading = hasClearLeader && counts[i] == maxCount;

                if (tvText != null) {
                    tvText.setText(options.get(i));
                    tvText.setTextColor(textColor);
                    tvText.setTypeface(null, isLeading ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
                }
                if (tvPct != null) {
                    tvPct.setText(total > 0 ? (pct + "%") : "");
                    tvPct.setTextColor(textColor);
                }
                if (ivCheck != null) {
                    int filledRes     = multiChoice ? R.drawable.ic_poll_checkbox_filled     : R.drawable.ic_poll_check_filled;
                    int unselectedRes = multiChoice ? R.drawable.ic_poll_checkbox_unselected  : R.drawable.ic_poll_radio_unselected;
                    if (isMyVote) {
                        ivCheck.clearColorFilter();
                        ivCheck.setImageResource(filledRes);
                    } else {
                        ivCheck.setImageResource(unselectedRes);
                        int ringColor = (textColor & 0x00FFFFFF) | 0x80000000;
                        ivCheck.setColorFilter(ringColor, android.graphics.PorterDuff.Mode.SRC_IN);
                    }
                }

                row.setBackgroundResource(isMyVote
                        ? R.drawable.bg_poll_option_voted
                        : R.drawable.bg_poll_option);
                if (vFill != null) {
                    vFill.setBackgroundResource(isMyVote
                            ? R.drawable.bg_poll_option_fill_voted
                            : R.drawable.bg_poll_option_fill);

                    final View fillView = vFill;
                    final int fPct = pct;
                    vFill.post(() -> {
                        Object parentObj = fillView.getParent();
                        if (!(parentObj instanceof View)) return;
                        int parentWidth = ((View) parentObj).getWidth();
                        if (parentWidth <= 0) return;
                        int targetWidth = Math.round(parentWidth * (fPct / 100f));
                        android.view.ViewGroup.LayoutParams lp = fillView.getLayoutParams();
                        lp.width = targetWidth;
                        fillView.setLayoutParams(lp);
                        fillView.setTag(targetWidth);
                    });
                }

                row.setOnClickListener(v -> {
                    if (closed) {
                        android.widget.Toast.makeText(ctx, R.string.poll_closed_toast, android.widget.Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (actionListener != null) actionListener.onPollVote(m, optionIndex);
                });
            }
        }

        if (h.tvPollTotalVotes != null) {
            String label = total == 0 ? h.itemView.getContext().getString(R.string.poll_no_votes_yet)
                    : (total == 1 ? h.itemView.getContext().getString(R.string.poll_person_voted)
                    : h.itemView.getContext().getString(R.string.poll_people_voted, total));
            h.tvPollTotalVotes.setText(label);
        }

        // Status chip — shows the single most relevant state: Closed takes
        // priority over Anonymous since it affects whether the user can vote.
        if (h.tvPollStatusBadge != null) {
            if (closed) {
                h.tvPollStatusBadge.setText(R.string.poll_badge_closed);
                h.tvPollStatusBadge.setBackgroundResource(R.drawable.bg_poll_chip_closed);
                h.tvPollStatusBadge.setVisibility(View.VISIBLE);
            } else if (anonymous) {
                h.tvPollStatusBadge.setText(R.string.poll_badge_anonymous);
                h.tvPollStatusBadge.setBackgroundResource(R.drawable.bg_poll_chip_neutral);
                h.tvPollStatusBadge.setVisibility(View.VISIBLE);
            } else {
                h.tvPollStatusBadge.setVisibility(View.GONE);
            }
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Audio playback toggle
    // ──────────────────────────────────────────────────────────────
    /**
     * Feature: Save-audio button (voice-caption-on-photo). Downloads +
     * decrypts (if E2E'd) `m.voiceUrl` — completely independently of
     * whatever's happening with the photo's own mediaUrl/mediaKeyEnc — and
     * writes the plaintext clip into the device's public Music/CallX2
     * folder via MediaStore, exactly the same insert-then-stream-copy
     * pattern MediaViewerActivity#saveCurrentToGallery() already uses for
     * Save-to-gallery on the image/video. Runs entirely off the main
     * thread; only the two Toasts hop back to it.
     */
    // ── v847: voice-caption warm-up + off-main player release ───────────────
    // static: survives chat close/reopen, so an already-warmed clip is not re-checked
    private static final java.util.Set<String> voicePrefetched = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    // auto-download policy said no: don't schedule again on every bind for a while
    private static volatile long voicePolicyBlockedUntil;

    /** After the bubble has stayed bound for 400 ms (skips fast flings), download+decrypt the received
     *  clip into MediaCache on a background thread, so toggleAudio()'s cache-hit path plays at once. */
    private void scheduleVoicePrefetch(@NonNull VH h, @NonNull Message m) {
        if (m.voiceUrl == null || m.voiceUrl.isEmpty()) return;
        if (currentUid != null && currentUid.equals(m.senderId)) return; // own clip is already cached via put()
        final String mid = midOf(m);
        if (mid == null || voicePrefetched.contains(mid)) return;
        if (android.os.SystemClock.elapsedRealtime() < voicePolicyBlockedUntil) return;
        final String url = m.voiceUrl, keyEnc = m.voiceKeyEnc, sender = m.senderId;
        h.itemView.postDelayed(() -> {
            int pos = h.getAdapterPosition();
            if (pos < 0 || !h.itemView.isAttachedToWindow()) return;
            Message cur = getItem(pos);
            if (cur == null || !mid.equals(midOf(cur))) return;
            if (!voicePrefetched.add(mid)) return;
            final Context app = h.itemView.getContext().getApplicationContext();
            com.callx.app.utils.AppBgExecutor.execute(() -> {
                try {
                    // v848: respect the user's own auto-download policy for audio (default Wi-Fi only),
                    // so a metered / data-saver connection never pulls clips unprompted.
                    if (!com.callx.app.utils.MediaAutoDownloadPolicy.shouldAutoDownload(app, "audio")) {
                        voicePrefetched.remove(mid); // allow a later retry once the policy allows it
                        voicePolicyBlockedUntil = android.os.SystemClock.elapsedRealtime() + 30_000L;
                        return;
                    }
                    if (com.callx.app.utils.MediaCache.getCached(app, url) != null) return;
                    byte[] key = null;
                    if (keyEnc != null) {
                        key = com.callx.app.utils.MediaE2ECrypto.decryptVoiceCaptionKeyOnly(app, keyEnc, sender, mid);
                        if (key == null) { voicePrefetched.remove(mid); return; }
                    }
                    com.callx.app.utils.MediaCache.Callback cb = new com.callx.app.utils.MediaCache.Callback() {
                        @Override public void onReady(java.io.File file) { }
                        @Override public void onError(String reason) { voicePrefetched.remove(mid); }
                    };
                    if (key != null) com.callx.app.utils.MediaCache.get(app, url, key, cb);
                    else com.callx.app.utils.MediaCache.get(app, url, cb);
                } catch (Throwable t) {
                    voicePrefetched.remove(mid);
                }
            });
        }, 400);
    }

    /** MediaPlayer.stop()/release() can block for tens of ms — never do it on the tap's main-thread path. */
    private static void releasePlayerAsync(@Nullable MediaPlayer p) {
        if (p == null) return;
        AUDIO_REL_EXEC.execute(() -> {   // v1275: stop()+release() are binder calls - own thread, never in the tap/prepare queues
            try { p.stop(); } catch (Exception ignored) { }
            try { p.release(); } catch (Exception ignored) { }
        });
    }

    private void saveVoiceCaptionToDevice(@NonNull Context ctx, @NonNull Message m) {
        final String url = m.voiceUrl;
        if (url == null || url.isEmpty()) return;
        boolean sent = currentUid != null && currentUid.equals(m.senderId);
        final String messageId = m.messageId != null ? m.messageId : m.id;
        // Own outgoing clip: MediaCache was already seeded with the
        // plaintext at send time (see ChatMediaController
        // #uploadVoiceCaptionThenFinalize's MediaCache.put call) — no key
        // needed, same "sender renders locally" precedent used everywhere
        // else in this file for own-sent media.
        final byte[] voiceKey = (!sent && m.voiceKeyEnc != null)
                ? com.callx.app.utils.MediaE2ECrypto.decryptVoiceCaptionKeyOnly(ctx, m.voiceKeyEnc, m.senderId, messageId)
                : null;
        android.widget.Toast.makeText(ctx, "Saving audio…", android.widget.Toast.LENGTH_SHORT).show();
        com.callx.app.utils.MediaCache.Callback cb = new com.callx.app.utils.MediaCache.Callback() {
            @Override public void onReady(java.io.File source) {
                new Thread(() -> {
                    try {
                        String ext = ".m4a";
                        String lowerUrl = url.toLowerCase(java.util.Locale.ROOT);
                        if (lowerUrl.contains(".mp3")) ext = ".mp3";
                        else if (lowerUrl.contains(".ogg")) ext = ".ogg";
                        else if (lowerUrl.contains(".wav")) ext = ".wav";
                        String displayName = "CallX2_voice_" + System.currentTimeMillis() + ext;
                        android.content.ContentValues values = new android.content.ContentValues();
                        values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName);
                        values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "audio/*");
                        values.put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, "Music/CallX2");
                        android.net.Uri dest = ctx.getContentResolver()
                                .insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
                        if (dest == null) throw new java.io.IOException("MediaStore insert failed");
                        try (java.io.InputStream in = new java.io.FileInputStream(source);
                             java.io.OutputStream out = ctx.getContentResolver().openOutputStream(dest)) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                        }
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                                android.widget.Toast.makeText(ctx, "Audio saved to Music/CallX2", android.widget.Toast.LENGTH_SHORT).show());
                    } catch (Exception e) {
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                                android.widget.Toast.makeText(ctx, "Couldn't save audio", android.widget.Toast.LENGTH_SHORT).show());
                    }
                }).start();
            }
            @Override public void onError(String reason) {
                android.widget.Toast.makeText(ctx, "Couldn't download audio: " + reason, android.widget.Toast.LENGTH_SHORT).show();
            }
        };
        if (voiceKey != null) {
            com.callx.app.utils.MediaCache.get(ctx, url, voiceKey, cb);
        } else {
            com.callx.app.utils.MediaCache.get(ctx, url, cb);
        }
    }

    /** v1347: paused clip rebound to a bubble -> keep the spot the user stopped at (idle glyph, progress + elapsed text). */
    private void restorePausedAudioUi(@NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv) {
        final MediaPlayer p = player;
        final int dur = playingDurationMs;
        if (p == null || dur <= 0) return;
        try {
            final int cur = p.getCurrentPosition();
            cv.setAudioProgress((float) cur / dur);
            cv.setAudioElapsedText(formatVoiceDuration((cur / 1000) * 1000L));
        } catch (Exception ignored) {}
    }

    private void startSeekUpdater(final int durationMs, final boolean isMusic, final boolean captionOnPhoto) {
        if (seekUpdater != null) seekHandler.removeCallbacks(seekUpdater);
        cancelSeekTick();
        seekUpdater = makeSeekUpdater(durationMs, isMusic, captionOnPhoto);
        seekHandler.post(seekUpdater);
    }

    /** The 250/500 ms progress tick. v1347: it is no longer bound to the holder that was tapped (that holder is recycled for
     *  other messages on scroll); it paints into {@link #playingVH}, which bind / attach re-link to the live message. */
    private Runnable makeSeekUpdater(final int durationMs, final boolean __isMusic, final boolean __isVoiceCaptionOnPhoto) {
        return new Runnable() {
                        // v980: the label only changes once per second - format it once per second, not per 250ms tick
                        private int lastSec = -1;
                        private String lastElapsed = "0:00";
                        // v1264 PERF: position is extrapolated (elapsedRealtime x speed) between real getCurrentPosition() calls;
                        // a real call happens on the first tick, every ~1 s, and after any seek / speed change.
                        private int anchorPos = 0;
                        private long anchorAt = 0L;
                        private float anchorSpeed = 1f;
                        private int anchorEpoch = -1;
                        @Override public void run() {
                            if (player != null && isPlayerPlaying) {
                                // v1347: the tick follows playingVH (re-linked at bind / attach), never the holder of the tap.
                                // v1263 PERF: bubble off-screen (no holder) or RecyclerView mid-fling -> no binder call, no repaint.
                                // restoreAudioPlaybackUi() re-syncs on rebind; the next tick catches up after the fling.
                                final VH ph = playingVH;
                                final android.view.View __tv = ph == null ? null : (ph.canvasView != null ? ph.canvasView : ph.itemView);
                                if (__tv == null || !__tv.isAttachedToWindow() || !java.util.Objects.equals(midOf(ph.boundMessage), playingMid)) {
                                    scheduleSeekTick(this, 500);
                                    return;
                                }
                                final RecyclerView __rv = attachedRecyclerView;
                                if (__rv != null && __rv.getScrollState() == RecyclerView.SCROLL_STATE_SETTLING) {
                                    scheduleSeekTick(this, 250);
                                    return;
                                }
                                final long nowRt = android.os.SystemClock.elapsedRealtime();
                                final float spd = currentPlaybackSpeed;
                                int cur;
                                if (anchorEpoch != audioPosEpoch || spd != anchorSpeed
                                        || nowRt < anchorAt || nowRt - anchorAt >= 1000L) {
                                    cur = player.getCurrentPosition();
                                    anchorPos = cur; anchorAt = nowRt; anchorSpeed = spd; anchorEpoch = audioPosEpoch;
                                } else {
                                    cur = anchorPos + (int) ((nowRt - anchorAt) * spd);
                                    if (durationMs > 0 && cur > durationMs)
                                        cur = (loopMid != null && loopMid.equals(playingMid)) ? cur % durationMs : durationMs;   // v1352: loop wraps, no 1 s stuck-at-100%
                                }
                                final int curSec = cur / 1000;
                                if (curSec != lastSec) {
                                    lastSec = curSec;
                                    lastElapsed = formatVoiceDuration(curSec * 1000L);   // v1263: cached, no String.format
                                }
                                String elapsed = lastElapsed;
                                if (ph.canvasView != null) {
                                    if (__isVoiceCaptionOnPhoto) {
                                        // No waveform/seek-progress modeled for
                                        // this compact badge (see setVoiceCaption's
                                        // javadoc) — just the live elapsed label.
                                        ph.canvasView.setVoiceElapsedText(elapsed);
                                        if (durationMs > 0) ph.canvasView.setVoiceProgress((float) cur / durationMs);
                                    } else {
                                        if (durationMs > 0) ph.canvasView.setAudioProgress((float) cur / durationMs);
                                        ph.canvasView.setAudioElapsedText(elapsed);
                                    }
                                } else {
                                    if (durationMs > 0) ph.seekAudio.setProgress((float) cur / durationMs);
                                    if (ph.tvAudioDur != null) ph.tvAudioDur.setText(elapsed);
                                }
                                // v1238: at >=1.5x the played-px moves faster, tick quicker so the bar stays smooth
                                // (still px-throttled in setAudioProgress, so no extra invalidates)
                                final long baseDelay = currentPlaybackSpeed >= 1.5f
                                        ? (__isMusic ? 250 : 120) : (__isMusic ? 500 : 250);
                                long nextDelay = baseDelay;
                                // v1264 PERF (#2): ticks that cannot change a pixel or the m:ss label are skipped - sleep until
                                // the played width crosses its next whole pixel (or the next second), never below the old cadence.
                                if (ph.canvasView != null && !__isVoiceCaptionOnPhoto && durationMs > 0) {
                                    final float wpx = ph.canvasView.getAudioProgressWidthPx();
                                    final float sp = Math.max(0.25f, currentPlaybackSpeed);
                                    if (wpx >= 1f) {
                                        final int px = (int) (wpx * cur / durationMs);
                                        final float toPx = ((px + 1) * (float) durationMs / wpx - cur) / sp;
                                        final float toSec = (1000 - (cur % 1000)) / sp;
                                        final long skip = (long) Math.ceil(Math.min(toPx, toSec));
                                        if (skip > nextDelay) nextDelay = Math.min(skip, 1000L);
                                    }
                                }
                                scheduleSeekTick(this, nextDelay);
                            }
                        }
                    };
    }

    /**
     * v1347: this chat was (re)opened while the song/voice note it shows is still playing in the app-wide player
     * ({@link GlobalVoicePlaybackManager}, i.e. the mini player). Take that MediaPlayer over instead of showing an idle bubble
     * and starting a second player on top of it on the next tap.
     */
    private boolean adoptGlobalPlayer(@NonNull VH h, @NonNull Message m, int position) {
        final GlobalVoicePlaybackManager gm = GlobalVoicePlaybackManager.getInstance();
        final String mid = midOf(m);
        final MediaPlayer mp = gm.getActivePlayer();
        if (mp == null || mid == null || !gm.isActiveMessage(mid)) return false;
        final int dur;
        try { dur = mp.getDuration(); } catch (Exception e) { gm.stopAndClear(); return false; }
        player = mp;
        playerPrepared = true;
        isPlayerPlaying = gm.isPlaying();
        playingMid = mid;
        try { if (mp.isLooping()) loopMid = mid; } catch (Exception ignored) {}   // v1352: adopted player keeps its loop state
        playingPos = position;
        playingVH = h;
        playingDurationMs = Math.max(dur, 0);
        mp.setOnPreparedListener(null);
        mp.setOnCompletionListener(c -> {
            if (player != null && player != c) return;
            isPlayerPlaying = false;
            notifyPlaybackChanged(m, false);
            gm.notifyStopped(mid);
            if (seekUpdater != null) seekHandler.removeCallbacks(seekUpdater);
            cancelSeekTick();
            if (playingVH != null) resetAudioUi(playingVH);
            playingVH = null; playingMid = null; playingPos = -1;
            player = null;
            releasePlayerAsync(c);
        });
        mp.setOnErrorListener((e, what, extra) -> {
            isPlayerPlaying = false;
            notifyPlaybackChanged(m, false);
            gm.notifyStopped(mid);
            if (playingVH != null) setPlayPauseIcon(playingVH, false);
            playingVH = null; playingMid = null; playingPos = -1;
            player = null;
            releasePlayerAsync(e);
            return true;
        });
        audioPosEpoch++;
        final boolean capOnPhoto = "image".equals(m.type) && m.voiceUrl != null && !m.voiceUrl.isEmpty();
        startSeekUpdater(Math.max(dur, 0), isMusicMsg(m), capOnPhoto);
        if (isPlayerPlaying) notifyPlaybackChanged(m, true);   // the partner's "listening" badge was cleared when the old chat closed
        return true;
    }

    /**
     * v1347: the chat screen is going away (Activity destroyed - RecyclerView does NOT call onDetachedFromRecyclerView for that).
     * A live / paused clip is handed to the app-wide player: every listener that points at this adapter (-> Activity) is
     * replaced by one that only talks to the manager, so the old chat can be collected and the song keeps playing.
     */
    public void onChatScreenDestroyed() {
        handOffPlayback();
        if (sparePlayer != null) { releasePlayerAsync(sparePlayer); sparePlayer = null; }
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(spareLazyRunnable); spareLazyPosted = false;
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextPrepRunnable);
        dropNextClip();
        dropKeptPlayer();
        nextCandPath = null; nextCandTs = -1L; nextCandMusic = false;
        cancelTouchPrepare();
    }

    private void handOffPlayback() {
        if (seekUpdater != null) { seekHandler.removeCallbacks(seekUpdater); seekUpdater = null; }
        cancelSeekTick();
        final GlobalVoicePlaybackManager gm = GlobalVoicePlaybackManager.getInstance();
        gm.removeListener(globalPlaybackListener);
        final MediaPlayer p = player;
        final String mid = playingMid;
        if (p != null) {
            if (playerPrepared && mid != null && gm.isActiveMessage(mid) && gm.getActivePlayer() == p) {
                p.setOnPreparedListener(null);
                p.setOnCompletionListener(c -> { gm.notifyStopped(mid); releasePlayerAsync(c); });
                p.setOnErrorListener((c, w, e) -> { gm.notifyStopped(mid); releasePlayerAsync(c); return true; });
            } else {
                if (gm.getActivePlayer() == p) gm.stopAndClear();
                else releasePlayerAsync(p);
            }
        }
        player = null;
        playingVH = null;
        playingMid = null;
        playingPos = -1;
        isPlayerPlaying = false;
    }

    /** v1239: re-applies live playback state to a just-rebound audio bubble (see the audio branch of bindCanvasMessage). */
    private void restoreAudioPlaybackUi(@NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv) {
        cv.setAudioSpeedLabel(speedLabelFor(currentPlaybackSpeed));
        boolean __lp = loopMid != null && java.util.Objects.equals(loopMid, playingMid);
        if (!__lp && player != null && playingMid != null) {   // v1352: the player is the truth (adopted app-wide player / new adapter)
            try { if (player.isLooping()) { loopMid = playingMid; __lp = true; } } catch (Exception ignored) {}
        }
        cv.setAudioLoop(__lp);
        cv.setAudioPlaying(true);
        final MediaPlayer p = player;
        final int dur = playingDurationMs;
        if (p == null || dur <= 0) return;
        try {
            final int cur = p.getCurrentPosition();   // one binder call, only for the bubble that is actually playing
            cv.setAudioProgress((float) cur / dur);
            final int sec = cur / 1000;
            cv.setAudioElapsedText(formatVoiceDuration(sec * 1000L));
        } catch (Exception ignored) {}
    }

    // v1239: every toggleAudio() that has to fetch/decrypt first bumps this; a late fetch callback whose token is
    // no longer current (user tapped another clip / tapped again / scrolled away) is dropped instead of starting
    // a second player on top of the new one.
    private int audioLoadToken = 0;

    /** v1239: true while the fetch started with {@code token} is still the wanted one AND {@code h} still shows that message. */
    private boolean audioLoadStillWanted(@NonNull VH h, int token, int position) {
        if (token != audioLoadToken || playingPos != position) return false;
        final String want = midOf(getItem(position));
        final String have = midOf(h.boundMessage);
        return want != null && want.equals(have);
    }

    /** v1239: fetch/decrypt failed (or the bubble went away) - un-stick the optimistic pause glyph. */
    private void abortAudioLoad(@NonNull VH h, int token, int position) {
        if (token != audioLoadToken) return;
        if (playingPos == position && (player == null || !isPlayerPlaying)) {
            playingPos = -1;
            if (h.boundMessage != null && java.util.Objects.equals(midOf(h.boundMessage), midOf(getItem(position)))) {
                resetAudioUi(h);
            }
        }
    }

    private long perfTapNs;   // v1278: BubblePerfStats tap start (0 when not collecting)
    private long songTapAtMs;   // v1496: SystemClock.elapsedRealtime() of the last song tap that started a load (0 = none pending)

    /** v1496: tap -> first sound of a SONG, split by source. Always logged (tag SongTTFS); counted in BubblePerfStats when collecting. */
    private void recordSongTtfs(@Nullable android.media.MediaDataSource ds, boolean preparedAhead) {
        final long at = songTapAtMs;
        if (at <= 0L) return;
        songTapAtMs = 0L;
        final long ms = android.os.SystemClock.elapsedRealtime() - at;
        if (ms < 0L || ms > 60_000L) return;
        final int id;
        final String kind;
        if (ds instanceof com.callx.app.utils.PlainStreamingAudioSource) { id = com.callx.app.debug.BubblePerfStats.A_SONG_TTFS_PLAIN; kind = "plain-stream"; }
        else if (ds instanceof com.callx.app.utils.E2eStreamingAudioSource) { id = com.callx.app.debug.BubblePerfStats.A_SONG_TTFS_E2E; kind = "e2e-stream"; }
        else { id = com.callx.app.debug.BubblePerfStats.A_SONG_TTFS_LOCAL; kind = preparedAhead ? "local-prepared" : "local"; }
        android.util.Log.d("SongTTFS", kind + " " + ms + " ms");
        com.callx.app.debug.BubblePerfStats.ac(id, ms * 1_000_000L);
    }
    private void toggleAudio(@NonNull VH h, String url, int position) {
        android.os.Trace.beginSection("AudioTap#toggle");   // v1277 (#5)
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TAP);
        perfTapNs = com.callx.app.debug.BubblePerfStats.t();
        try { toggleAudioImpl(h, url, position); } finally { android.os.Trace.endSection(); com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_TAP_MS, perfTapNs); }
    }

    private void toggleAudioImpl(@NonNull VH h, String url, int position) {
        if (url == null || url.isEmpty() || position < 0) return;   // v1257: never start a load without a source
        final Message tapMsg = getItem(position);
        final String tapMid = midOf(tapMsg);
        if (player == null && tapMid != null) {   // v1347: tap landed before bind adopted the app-wide player
            final GlobalVoicePlaybackManager gmA = GlobalVoicePlaybackManager.getInstance();
            if (gmA.hasActiveMessage() && gmA.isActiveMessage(tapMid) && tapMsg != null) adoptGlobalPlayer(h, tapMsg, position);
        }
        final boolean sameClip = player != null && tapMid != null && tapMid.equals(playingMid);   // v1347: by message id, not position
        if (sameClip && isPlayerPlaying) {
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TAP_PAUSE);
            player.pause();
            isPlayerPlaying = false;
            setPlayPauseIcon(h, false);
            notifyPlaybackChanged(getItem(position), false);
            GlobalVoicePlaybackManager.getInstance().notifyToggled(midOf(getItem(position)), false);
            return;
        }
        // v1269 PERF: paused (already prepared) clip on the SAME bubble -> resume with start(); no release / new player /
        // setDataSource / prepare. Falls through to the full path if anything about the player state is off.
        if (sameClip && playerPrepared && !isPlayerPlaying && seekUpdater != null) {
            playingVH = h; playingPos = position;
            try {
                com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TAP_RESUME);
                audioPosEpoch++;   // seek-tick anchor must resync: elapsedRealtime kept running while paused
                GlobalVoicePlaybackManager.getInstance().setFocusMusic(getItem(position) != null && isMusicMsg(getItem(position)));   // v1277: songs = MUSIC/GAIN, voice = SPEECH/TRANSIENT
                GlobalVoicePlaybackManager.getInstance().requestFocus();   // v1270
                player.start();
                isPlayerPlaying = true;
                setPlayPauseIcon(h, true);
                notifyPlaybackChanged(getItem(position), true);
                GlobalVoicePlaybackManager.getInstance().notifyToggled(midOf(getItem(position)), true);
                seekHandler.removeCallbacks(seekUpdater); cancelSeekTick();
                seekHandler.post(seekUpdater);
                return;
            } catch (IllegalStateException ignored) { /* player not startable -> rebuild below */ }
        }
        if (playingPos != -1 && playingPos != position) {
            // Switching to a different bubble mid-playback — tell the
            // partner we stopped listening to the OLD one before the new
            // one's "started playing" callback fires.
            notifyPlaybackChanged(getItem(playingPos), false);
        }
        {   // v1347: another player is still sounding (old chat's song from the mini player) -> never start a second one on top of it
            final GlobalVoicePlaybackManager gmB = GlobalVoicePlaybackManager.getInstance();
            if (gmB.hasActiveMessage() && gmB.getActivePlayer() != player) gmB.stopAndClear();
        }
        if (player != null) {
            releasePlayerAsync(player);
            player = null;
        }
        // v1349: tap-time sync (optimistic pause glyph shows before prepare) - never a stale loop icon from a recycled bubble
        if (h.canvasView != null) h.canvasView.setAudioLoop(tapMid != null && java.util.Objects.equals(loopMid, tapMid));
        isPlayerPlaying = false;
        playingPos = position;
        playingMid = tapMid;
        final int loadToken = ++audioLoadToken;
        songTapAtMs = (tapMsg != null && isMusicMsg(tapMsg)) ? android.os.SystemClock.elapsedRealtime() : 0L;   // v1496: tap -> first sound
        setPlayPauseIcon(h, true);

        // v1247: own local-first voice note (no URL yet) - play the local file directly, no cache/network/E2E lookup.
        if (url != null && (url.startsWith("content://") || url.startsWith("file://"))) {
            playAudioFromPath(h, url, position);
            return;
        }

        // v1240: the tap path no longer touches disk / crypto on the main thread.
        //  1) memo-only cache check (zero I/O) -> instant play for an already-warm clip
        //  2) otherwise: disk stat on FILE_CHECK_EXEC, E2E key decrypt on the sender-serial E2eeDecryptExecutor,
        //     each hopping back to main only to continue the chain. Every hop re-checks loadToken.
        final Context tctx = h.itemView.getContext();
        final java.io.File memo = getCachedFileMemoOnly(url);
        if (memo != null) {
            touchMusicPin(tctx, url, tapMsg);   // v1492: LRU refresh + pin
            playAudioFromPath(h, memo.getAbsolutePath(), position);
            return;
        }
        final Message audioMsg = getItem(position);
        // v1257 UI: not instantly playable -> spinner ring on the song glyph until MediaPlayer is prepared
        if (h.canvasView != null && audioMsg != null && isMusicMsg(audioMsg)) h.canvasView.setAudioBuffering(true);
        final String uid = currentUid;
        AUDIO_TAP_EXEC.execute(() -> {
            final java.io.File cached = getCachedFileFast(tctx, url);
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                if (cached != null) { touchMusicPin(tctx, url, audioMsg); playAudioFromPath(h, cached.getAbsolutePath(), position); return; }
                fetchAudioThenPlay(h, url, position, loadToken, audioMsg, uid, tctx);
            });
        });
    }

    /** v1240: uncached path of toggleAudio() - runs on main, but the key decrypt itself is dispatched off-thread. */
    private void fetchAudioThenPlay(@NonNull VH h, String url, int position, int loadToken,
                                    @Nullable Message audioMsg, @Nullable String uid, @NonNull Context tctx) {
        // Media E2E (audio): see the long note that used to live in toggleAudio - a standalone voice note uses
        // Message#mediaKeyEnc, a voice-caption-on-photo clip uses its OWN Message#voiceKeyEnc (never the photo's).
        final boolean isVoiceCaptionClip = audioMsg != null && "image".equals(audioMsg.type)
                && audioMsg.voiceUrl != null && audioMsg.voiceUrl.equals(url);
        final String audioMsgId = audioMsg != null
                ? (audioMsg.messageId != null ? audioMsg.messageId : audioMsg.id) : null;
        final boolean incoming = audioMsg != null && uid != null && !uid.equals(audioMsg.senderId);
        final boolean needsStandaloneKey = incoming && "audio".equals(audioMsg.type) && audioMsg.mediaKeyEnc != null;
        final boolean needsCaptionKey = !needsStandaloneKey && isVoiceCaptionClip && incoming && audioMsg.voiceKeyEnc != null;
        // v1257: OWN E2E clip that is not in the local cache. The ratchet cannot decrypt our own outgoing key, and the
        // old code then STREAMED THE CIPHERTEXT URL into MediaPlayer (silent failure = "send ke baad play nahi hota").
        // Play the original local file instead; if that is gone, stop cleanly.
        final boolean ownEncrypted = audioMsg != null && uid != null && uid.equals(audioMsg.senderId)
                && ((!isVoiceCaptionClip && "audio".equals(audioMsg.type) && audioMsg.mediaKeyEnc != null)
                    || (isVoiceCaptionClip && audioMsg.voiceKeyEnc != null));
        if (ownEncrypted) {
            final String lp = isVoiceCaptionClip ? audioMsg.voiceLocalPath : audioMsg.mediaLocalPath;
            if (lp != null && !lp.isEmpty()) { playAudioFromPath(h, lp, position); return; }
            android.widget.Toast.makeText(tctx, "Original file not available on this device",
                    android.widget.Toast.LENGTH_SHORT).show();
            abortAudioLoad(h, loadToken, position);
            return;
        }
        if (needsStandaloneKey || needsCaptionKey) {
            final String encKey = needsStandaloneKey ? audioMsg.mediaKeyEnc : audioMsg.voiceKeyEnc;
            final String senderId = audioMsg.senderId;
            if (needsStandaloneKey && audioMsgId != null) {
                final byte[] memoKey = AUDIO_KEY_MEMO.get(audioMsgId);   // v1257: warm -> skip the decrypt-queue hop
                if (memoKey != null) { fetchAudioWithKey(h, url, position, loadToken, isVoiceCaptionClip, memoKey, tctx); return; }
            }
            com.callx.app.utils.E2eeDecryptExecutor.execute(senderId, () -> {
                final byte[] key = needsStandaloneKey
                        ? com.callx.app.utils.MediaE2ECrypto.decryptKeyOnly(tctx, encKey, senderId, audioMsgId)
                        : com.callx.app.utils.MediaE2ECrypto.decryptVoiceCaptionKeyOnly(tctx, encKey, senderId, audioMsgId);
                if (key != null && needsStandaloneKey && audioMsgId != null) AUDIO_KEY_MEMO.put(audioMsgId, key);
                MEDIA_KEY_MAIN_HANDLER.post(() -> {
                    if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                    if (key == null) {
                        // v1257: key could not be decrypted (no session / ratchet miss). Never fall through to the
                        // plaintext path - that would stream the ciphertext blob and fail silently.
                        android.util.Log.w("AudioPlay", "E2E audio key decrypt failed for " + audioMsgId);
                        android.widget.Toast.makeText(tctx, "Couldn't decrypt audio", android.widget.Toast.LENGTH_SHORT).show();
                        abortAudioLoad(h, loadToken, position);
                        return;
                    }
                    fetchAudioWithKey(h, url, position, loadToken, isVoiceCaptionClip, key, tctx);
                });
            });
            return;
        }
        fetchAudioWithKey(h, url, position, loadToken, isVoiceCaptionClip, null, tctx);
    }

    private void fetchAudioWithKey(@NonNull VH h, String url, int position, int loadToken,
                                   boolean isVoiceCaptionClip, @Nullable byte[] audioKey, @NonNull Context tctx) {
        // v1252: a tapped SONG is big - show its live download % in the bubble instead of a silent pause glyph.
        final Message amsg = getItem(position);
        if (!isVoiceCaptionClip && amsg != null && isMusicMsg(amsg)) {
            // v1255 PERF: a song no longer waits for its WHOLE download before the first sound.
            if (audioKey == null) {
                // v1493: plaintext song: Range-stream + tee into the cache file = ONE download serves player and cache
                startPlainMusicStream(h, url, position, loadToken, tctx);
                return;
            }
            // E2E song: decrypt 64 KB GCM chunks on demand through HTTP Range (E2eStreamingAudioSource); the verified
            // full copy is cached in the background afterwards. Any failure falls back to the classic full download.
            startEncryptedMusicStream(h, url, position, loadToken, audioKey, tctx);
            return;
        }
        if (audioKey != null) {
            // Feature: "downloading…" badge state — only the voice-caption canvas badge models this state;
            // standalone audio bubbles keep their "pause glyph shown early" look.
            if (isVoiceCaptionClip && h.canvasView != null) h.canvasView.setVoiceDownloading(true);
            com.callx.app.utils.MediaCache.get(tctx, url, audioKey,
                    new com.callx.app.utils.MediaCache.Callback() {
                @Override public void onReady(java.io.File file) {
                    if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                    playAudioFromPath(h, file.getAbsolutePath(), position);
                }
                @Override public void onError(String reason) {
                    android.util.Log.w("AudioPlay", "E2E audio decrypt/download failed: " + reason);
                    if (isVoiceCaptionClip && h.canvasView != null) h.canvasView.setVoiceDownloading(false);
                    abortAudioLoad(h, loadToken, position);
                }
            });
            return;
        }
        // v1246: the old MediaStreamCache.preloadPartial() saved only the first 512 KB under the cache key and then
        // treated that as the complete file (later calls returned it as "existing"), so a longer clip played cut-off.
        // Voice notes are small: fetch the whole file once into MediaCache (the same cache the bubble bind/auto-download
        // use). If that fails, stream straight from the URL as before.
        if (isVoiceCaptionClip && h.canvasView != null) h.canvasView.setVoiceDownloading(true);
        com.callx.app.utils.MediaCache.get(tctx, url, new com.callx.app.utils.MediaCache.Callback() {
            @Override public void onReady(java.io.File file) {
                if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                playAudioFromPath(h, file.getAbsolutePath(), position);
            }
            @Override public void onError(String reason) {
                android.util.Log.w("AudioPlay", "MediaCache failed, streaming URL: " + reason);
                if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                playAudioFromPath(h, url, position);
            }
        });
    }

    /** v1255: classic path for a tapped song - full download (+decrypt) with live % in the bubble, then play the local file. */
    private void fetchMusicViaCache(@NonNull VH h, String url, int position, int loadToken,
                                    @Nullable byte[] audioKey, @NonNull Context tctx) {
        com.callx.app.utils.MediaCache.getWithProgress(tctx, url, audioKey,
                new com.callx.app.utils.MediaCache.ProgressCallback() {
            @Override public void onProgress(int percent) {
                if (h.canvasView != null && audioLoadStillWanted(h, loadToken, position)) {
                    h.canvasView.setAudioDownloadProgress(percent);
                }
            }
            @Override public void onReady(java.io.File file) {
                onMusicCachedMain(tctx, url, file);   // v1256/v1492: memo + warm + pin + glyph off
                if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                playAudioFromPath(h, file.getAbsolutePath(), position);
            }
            @Override public void onError(String reason) {
                android.util.Log.w("AudioPlay", "music download failed: " + reason);
                if (h.canvasView != null) h.canvasView.setAudioDownloadProgress(-1);
                if (audioKey == null && audioLoadStillWanted(h, loadToken, position)) {
                    playAudioFromPath(h, url, position);   // plaintext: stream straight from the URL, as before
                } else {
                    abortAudioLoad(h, loadToken, position);
                }
            }
        });
    }

    /** v1255: Range-streams + decrypts an E2E song so playback starts after ~the first 0.8 MB instead of the whole file. */
    private void startEncryptedMusicStream(@NonNull VH h, String url, int position, int loadToken,
                                           @NonNull byte[] audioKey, @NonNull Context tctx) {
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            final com.callx.app.utils.E2eStreamingAudioSource src =
                    new com.callx.app.utils.E2eStreamingAudioSource(url, audioKey);
            // v1257/v1493: decrypted chunks are tee'd into a temp file as they are played. Complete -> renamed into MediaCache;
            // stream stopped early -> partial kept, only the MISSING chunks are fetched later (no re-download of heard bytes).
            try {
                final Context teeApp = tctx.getApplicationContext();
                if (songTeeAllowed(url)) {   // v1494: no second writer next to a running resume / another live stream
                    final java.io.File tee = songTeeFile(teeApp, url);
                    src.enableTee(tee, songTeeDone(teeApp, url, tee, src::setLocalFile), songTeeResume(teeApp, url, audioKey));
                    songTeeLive(url, src::isClosed);
                }
            } catch (Throwable ignored) { /* tee is optional */ }
            try {
                src.init();   // 1 Range request: header + first chunks; throws when streaming is impossible
            } catch (Exception e) {
                android.util.Log.w("AudioPlay", "stream init failed, full download: " + e.getMessage());
                // v1496: only a FATAL failure (Range ignored / not a stream) makes a partial useless; a network blip keeps it (+ bitmap)
                if (e instanceof com.callx.app.utils.E2eStreamingAudioSource.FatalStreamException) src.dropTeeCallbacks();   // v1493: the fallback below does the full download itself
                else src.keepPartialOnClose();
                src.close();
                MEDIA_KEY_MAIN_HANDLER.post(() -> {
                    if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                    fetchMusicViaCache(h, url, position, loadToken, audioKey, tctx);
                });
                return;
            }
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (!audioLoadStillWanted(h, loadToken, position)) { src.close(); abortAudioLoad(h, loadToken, position); return; }
                playAudioFromPath(h, url, position, src, () -> {
                    // v1496: mid-stream failure (network drop, tampered chunk): finish the song from the partial (only the
                    // MISSING chunks), then play the local file. Full verified download only when a resume cannot work.
                    recoverBrokenSong(h, url, position, audioKey, tctx, src);
                });
                // v1257: no cacheMusicInBackground() here any more - the tee above fills the cache from the very bytes
                // being played (it used to download the whole song a SECOND time, competing with the stream).
            });
        });
    }

    // ── v1496: rescue of a stream that broke mid-way ──────────────────────────────────────────────────────────────
    /** url -> latch released when the tee of that song was adopted into the cache (see songTeeDone). */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch> SONG_RECOVER_DONE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The player's stream failed. Before: the partial was deleted and the song came again from byte 0. Now the source keeps its
     * tee, fetches ONLY the chunks that are missing (big windows), and the finished cache file is played. Main thread.
     * Fatal (Range gone / tampered chunk) or no tee at all -> the old verified full download; a dead network keeps the partial
     * + bitmap so the next tap continues from them.
     */
    private void recoverBrokenSong(@NonNull VH h, @NonNull String url, int position, @Nullable byte[] key,
                                   @NonNull Context tctx, @NonNull com.callx.app.utils.ResumableSongSource src) {
        final int t = ++audioLoadToken;
        if (!audioLoadStillWanted(h, t, position)) { abortAudioLoad(h, t, position); return; }   // the source's close() queues the normal resume
        if (!src.beginRecovery()) {   // no tee on this stream: nothing to resume
            fetchMusicViaCache(h, url, position, t, key, tctx);
            return;
        }
        if (h.canvasView != null) h.canvasView.setAudioBuffering(true);
        final Context app = tctx.getApplicationContext();
        com.callx.app.utils.MediaCache.runSong(() -> {
            java.io.File cached = null;
            boolean fatal = false;
            final java.util.concurrent.CountDownLatch adopted = new java.util.concurrent.CountDownLatch(1);
            SONG_RECOVER_DONE.put(url, adopted);
            try {
                for (int attempt = 0; attempt < 2 && cached == null && !fatal; attempt++) {
                    if (attempt > 0) Thread.sleep(1200L);   // a fetch already retried twice (200/600 ms); give the network a moment
                    try {
                        src.completeTee();
                    } catch (com.callx.app.utils.E2eStreamingAudioSource.FatalStreamException fe) {
                        android.util.Log.w("AudioPlay", "song recovery impossible: " + fe.getMessage());
                        fatal = true;
                        break;
                    } catch (java.io.IOException ioe) {
                        android.util.Log.w("AudioPlay", "song recovery attempt " + attempt + " failed: " + ioe.getMessage());
                        continue;
                    }
                    cached = com.callx.app.utils.MediaCache.getCached(app, url);   // the tee may have been adopted already
                    if (cached == null) {
                        // every chunk is queued: wait for the writer to flush it and for the rename into the cache
                        adopted.await(8, java.util.concurrent.TimeUnit.SECONDS);
                        cached = com.callx.app.utils.MediaCache.getCached(app, url);
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable th) {
                android.util.Log.w("AudioPlay", "song recovery error: " + th.getMessage());
            } finally {
                SONG_RECOVER_DONE.remove(url, adopted);
                if (fatal) src.dropTeeCallbacks();   // a useless partial must not be kept; otherwise close() keeps it + its bitmap
                src.finishRecovery();
            }
            final java.io.File result = cached;
            final boolean wasFatal = fatal;
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (result != null) {
                    onMusicCachedMain(app, url, result);
                    if (!audioLoadStillWanted(h, t, position)) { abortAudioLoad(h, t, position); return; }
                    playAudioFromPath(h, result.getAbsolutePath(), position);
                } else if (!audioLoadStillWanted(h, t, position)) {
                    abortAudioLoad(h, t, position);
                } else if (wasFatal) {
                    fetchMusicViaCache(h, url, position, t, key, tctx);   // verified full download, with its own % and error handling
                } else {
                    // network is gone: the partial + bitmap stay on disk, the next tap continues from them
                    if (h.canvasView != null) { h.canvasView.setAudioBuffering(false); h.canvasView.setAudioDownloadProgress(-1); }
                    abortAudioLoad(h, t, position);
                }
            });
        });
    }

    // ── v1493: song tee helpers ───────────────────────────────────────────────────────────────────────────────────
    private static final java.util.Set<String> SONG_RESUMING =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private static java.io.File songTeeFile(@NonNull Context app, @NonNull String url) {
        return new java.io.File(com.callx.app.utils.MediaCache.songTeeDir(app), "songtee_" + Integer.toHexString(url.hashCode()) + ".tmp");   // v1497: filesDir
    }

    // v1494: which url has a live (not yet closed) stream that owns the tee file. A second writer on the same tmp would
    // download the missing chunks twice, so a new stream next to a live stream / a running resume plays WITHOUT a tee.
    private interface SongLive { boolean isClosed(); }
    private static final class SongLiveEntry {
        final SongLive live; final long at = android.os.SystemClock.elapsedRealtime();
        SongLiveEntry(SongLive l) { live = l; }
    }
    private static final java.util.concurrent.ConcurrentHashMap<String, SongLiveEntry> SONG_LIVE_TEE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void songTeeLive(@NonNull String url, @NonNull SongLive live) {
        if (SONG_LIVE_TEE.size() > 32) SONG_LIVE_TEE.clear();
        SONG_LIVE_TEE.put(url, new SongLiveEntry(live));
    }

    /** A stream that was never closed (leak) stops counting as live after 15 min, so it can never block a song's tee / resume for good. */
    private static boolean songStreamLive(@NonNull String url) {
        final SongLiveEntry e = SONG_LIVE_TEE.get(url);
        return e != null && !e.live.isClosed() && android.os.SystemClock.elapsedRealtime() - e.at < 15L * 60_000L;
    }

    private static boolean songTeeAllowed(@NonNull String url) {
        return !SONG_RESUMING.contains(url) && !songStreamLive(url);
    }

    /** Tee complete (every chunk seen): the temp file is RENAMED into MediaCache (no second copy of 20-50 MB). */
    private Runnable songTeeDone(@NonNull Context app, @NonNull String url, @NonNull java.io.File tee) {
        return songTeeDone(app, url, tee, null);
    }

    /** v1494: {@code sink} gets the finished cache file, so the still-playing stream serves seeks from it instead of the network. */
    private Runnable songTeeDone(@NonNull Context app, @NonNull String url, @NonNull java.io.File tee,
                                 @Nullable com.callx.app.utils.E2eStreamingAudioSource.LocalFileSink sink) {
        return () -> com.callx.app.utils.MediaCache.adopt(app, url, tee, () -> {
            com.callx.app.utils.MediaCache.deleteSongTee(tee);   // no-op after a successful rename (+ drops a leftover bitmap)
            final java.io.File cachedNow = com.callx.app.utils.MediaCache.getCached(app, url);
            if (cachedNow != null) {
                if (sink != null) { try { sink.onLocal(cachedNow); } catch (Throwable ignored) { } }
                MEDIA_KEY_MAIN_HANDLER.post(() -> onMusicCachedMain(app, url, cachedNow));
            }
            final java.util.concurrent.CountDownLatch rl = SONG_RECOVER_DONE.get(url);   // v1496: a song rescue is waiting for this
            if (rl != null) rl.countDown();
        });
    }

    /** Stream stopped early: finish the song in the background, fetching ONLY the chunks that are still missing. */
    private com.callx.app.utils.E2eStreamingAudioSource.TeeResume songTeeResume(
            @NonNull Context app, @NonNull String url, @Nullable byte[] key) {
        // v1494: a resume can take minutes for a big song -> dedicated song thread, never the shared 4-thread AppBgExecutor
        return (tmp, seen) -> com.callx.app.utils.MediaCache.runSong(() -> resumeSongTee(app, url, key, tmp, seen));
    }

    // v1497: no size / network limit on a resume - the user tapped this song, so (like WhatsApp) it is finished on ANY network.

    private void resumeSongTee(@NonNull Context app, @NonNull String url, @Nullable byte[] key,
                               @NonNull java.io.File tmp, @NonNull java.util.BitSet seen) {
        if (audioWarmDone(url)) { com.callx.app.utils.MediaCache.deleteSongTee(tmp); return; }
        if (songStreamLive(url)) return;       // v1494: a live stream owns the tee; its own close() queues the resume later
        if (!SONG_RESUMING.add(url)) return;   // one resume per song at a time
        try {
            final Runnable done = songTeeDone(app, url, tmp);
            // keep-callback: an unfinished resume (network gone) leaves the partial + saved bitmap for the next attempt
            final com.callx.app.utils.E2eStreamingAudioSource.TeeResume keep = (f, bits) -> { };
            if (key != null) {
                final com.callx.app.utils.E2eStreamingAudioSource s = new com.callx.app.utils.E2eStreamingAudioSource(url, key);
                s.enableTee(tmp, done, keep);
                s.seedTee(seen);
                try { s.completeTee(); }
                catch (com.callx.app.utils.E2eStreamingAudioSource.FatalStreamException fe) { s.dropTeeCallbacks(); throw fe; }
                finally { s.close(); }
            } else {
                final com.callx.app.utils.PlainStreamingAudioSource s = new com.callx.app.utils.PlainStreamingAudioSource(url);
                s.enableTee(tmp, done, keep);
                s.seedTee(seen);
                try { s.completeTee(); }
                catch (com.callx.app.utils.E2eStreamingAudioSource.FatalStreamException fe) { s.dropTeeCallbacks(); throw fe; }
                finally { s.close(); }
            }
        } catch (com.callx.app.utils.E2eStreamingAudioSource.FatalStreamException fe) {
            // Range ignored / tampered chunk: the partial is useless (its close() already deletes it) -> verified full download
            android.util.Log.w("AudioPlay", "song resume impossible, full download: " + fe.getMessage());
            com.callx.app.utils.MediaCache.getMusic(app, url, key, new com.callx.app.utils.MediaCache.Callback() {
                @Override public void onReady(java.io.File file) { onMusicCachedMain(app, url, file); }
                @Override public void onError(String reason) { }
            });
        } catch (Throwable t) {
            // transient network error (already retried twice per fetch): KEEP the partial + bitmap, do not restart from zero
            android.util.Log.w("AudioPlay", "song resume paused, partial kept: " + t.getMessage());
        } finally {
            SONG_RESUMING.remove(url);
        }
    }

    /** v1493: plaintext song = Range-stream + tee (one download for player AND cache). No Range support -> old URL stream + background copy. */
    private void startPlainMusicStream(@NonNull VH h, String url, int position, int loadToken, @NonNull Context tctx) {
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            final Context app = tctx.getApplicationContext();
            final com.callx.app.utils.PlainStreamingAudioSource src = new com.callx.app.utils.PlainStreamingAudioSource(url);
            try {
                if (songTeeAllowed(url)) {   // v1494: no second writer next to a running resume / another live stream
                    final java.io.File tee = songTeeFile(app, url);
                    src.enableTee(tee, songTeeDone(app, url, tee, src::setLocalFile), songTeeResume(app, url, null));
                    songTeeLive(url, src::isClosed);
                }
            } catch (Throwable ignored) { /* tee is optional */ }
            try {
                src.init();   // 1 Range request; throws when the server ignores Range
            } catch (Exception e) {
                android.util.Log.w("AudioPlay", "plain stream init failed, URL stream: " + e.getMessage());
                if (e instanceof com.callx.app.utils.E2eStreamingAudioSource.FatalStreamException) src.dropTeeCallbacks();   // v1496: a transient failure keeps the partial
                else src.keepPartialOnClose();
                src.close();
                MEDIA_KEY_MAIN_HANDLER.post(() -> {
                    if (!audioLoadStillWanted(h, loadToken, position)) { abortAudioLoad(h, loadToken, position); return; }
                    playAudioFromPath(h, url, position);
                    cacheMusicInBackground(app, url, null, true);   // tap = consent -> any network
                });
                return;
            }
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                if (!audioLoadStillWanted(h, loadToken, position)) { src.close(); abortAudioLoad(h, loadToken, position); return; }
                playAudioFromPath(h, url, position, src, () -> {
                    // v1496: stream broke mid-way: finish the song from the partial (only the MISSING chunks), then play the local file
                    recoverBrokenSong(h, url, position, null, tctx, src);
                });
            });
        });
    }

    /** v1492: a song is now fully local -> memo + warm flag, pin it (survives eviction), and drop the download glyph if its bubble is on screen. Main thread. */
    private void onMusicCachedMain(@NonNull Context ctx, @NonNull String url, @NonNull java.io.File file) {
        CACHED_FILE_CHECK.put(url, file);
        markAudioWarm(url);
        com.callx.app.utils.MediaCache.pin(ctx, url);
        final VH pv = playingVH;
        if (pv != null && pv.boundMessage != null && pv.canvasView != null) {
            final Message bm = pv.boundMessage;
            final String bu = bm.mediaUrl != null ? bm.mediaUrl : bm.text;
            if (url.equals(bu)) pv.canvasView.setAudioDownloadState(false, null);
        }
    }

    /** v1492: tapping a cached song refreshes its LRU timestamp + pins it (off-thread, no-op for non-songs). */
    private static void touchMusicPin(@NonNull Context ctx, @NonNull String url, @Nullable Message m) {
        if (m != null && isMusicMsg(m)) com.callx.app.utils.MediaCache.pin(ctx, url);
    }

    /** v1255/v1492: after a streamed song started, keep a verified local copy for instant replays. The user tapped play, so it
     *  is cached on ANY network ({@code force}); only the silent auto-fetch path stays Wi-Fi only. */
    private void cacheMusicInBackground(@NonNull Context ctx, @NonNull String url, @Nullable byte[] key, boolean force) {
        if (url == null || url.isEmpty() || audioWarmDone(url) || (!force && !musicUnmetered(ctx))) return;
        final Context app = ctx.getApplicationContext();
        MEDIA_KEY_MAIN_HANDLER.postDelayed(() -> {
            if (audioWarmDone(url)) return;
            final com.callx.app.utils.MediaCache.Callback cb = new com.callx.app.utils.MediaCache.Callback() {
                @Override public void onReady(java.io.File file) { onMusicCachedMain(app, url, file); }
                @Override public void onError(String reason) { }
            };
            com.callx.app.utils.MediaCache.getMusic(app, url, key, cb);   // v1493: dedicated low-priority song thread
        }, 2000L);   // give the live stream the bandwidth first
    }

    // v1255 PERF: one idle MediaPlayer is kept ready so a tap never pays the constructor (binder into mediaserver) on the main thread.
    // ── v1270 PERF: prepare-ahead ────────────────────────────────────────────────────────────────────────────────
    // The most likely next tap (newest received, already-local voice note on screen) is setDataSource()+prepared on a
    // background thread while the chat is idle. Tapping it then only costs start(). Single slot, dropped on detach, after
    // 2 min unused, and whenever a newer candidate shows up.
    private static final class NextClip {
        final String path; volatile MediaPlayer mp; volatile boolean ready, dead; volatile int durationMs;
        NextClip(String p) { path = p; }
    }
    private static volatile java.lang.ref.WeakReference<MessagePagingAdapter> sActiveAdapter;
    private volatile NextClip nextClip;
    private NextClip lastConsumedClip;   // v1275: its durationMs is read once by the tap that consumed it
    private String nextCandPath;
    private long nextCandTs = -1L;
    private boolean nextCandMusic;   // v1271
    private String currentClipPath;
    private int lastTapKind = 0;   // v1277 (#4): 0 = no tap yet, 1 = song, 2 = voice note
    private boolean mediaBubbleNotified;   // v1278 (#3)
    private final Runnable nextPrepRunnable = new Runnable() { @Override public void run() { prepareNextClipNow(); } };
    private final Runnable nextExpireRunnable = new Runnable() { @Override public void run() { dropNextClip(); nextCandPath = null; nextCandTs = -1L; nextCandMusic = false; } };

    /** Main thread. Cheap: memo lookup + two field writes; the real work is debounced. */
    private void noteNextClipCandidate(@NonNull String url, long ts, boolean music) {
        if (music) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_NOTE_SKIP_SONG); return; }   // v1278 PERF (#1): songs are never prepared ahead on open (codec + RAM); they prepare on touch-down only
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_NOTE_NEXT);
        if (attachedRecyclerView == null) return;
        final java.io.File f = getCachedFileMemoOnly(url);
        if (f == null) return;
        final String path = f.getAbsolutePath();
        if (path.equals(nextCandPath)) return;
        if (path.equals(keptPath)) return;   // v1275: already parked, start()-only
        // v1271: a voice note always beats a song as the candidate; among the same kind the NEWEST wins.
        // v1277 (#4): once the user has tapped a clip in this chat, the kind they tapped LAST (song vs voice) wins instead -
        // a song-listener's visible song is no longer pushed out by a newer voice note.
        if (nextCandPath != null) {
            if (lastTapKind != 0 && music != nextCandMusic) {
                if (music != (lastTapKind == 1)) return;   // candidate is the kind they do not use -> keep the current one
                nextCandTs = -1L;                          // candidate is their kind -> replaces the other kind
            } else if (lastTapKind == 0 && music && !nextCandMusic) return;
            else if (lastTapKind == 0 && !music && nextCandMusic) nextCandTs = -1L;
            else if (ts < nextCandTs) return;
        }
        if (player != null && path.equals(currentClipPath)) return;   // that one is already playing / loaded
        nextCandPath = path; nextCandTs = ts; nextCandMusic = music;
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextPrepRunnable);
        MEDIA_KEY_MAIN_HANDLER.postDelayed(nextPrepRunnable, 350);
    }

    // v1277 PERF (#1): touch-down prepare is debounced - a finger that turns into a scroll cancels it before any player is built.
    private static final long TOUCH_PREP_DELAY_MS = 50L;
    private String touchPrepUrl; private Long touchPrepTs; private boolean touchPrepMusic;
    private final Runnable touchPrepRunnable = new Runnable() {
        @Override public void run() {
            final String u = touchPrepUrl;
            touchPrepUrl = null;
            if (u != null) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TOUCH_RUN); prepareClipOnTouch(u, touchPrepTs, touchPrepMusic); }
        }
    };
    private void scheduleTouchPrepare(@NonNull String url, @Nullable Long ts, boolean music) {
        touchPrepUrl = url; touchPrepTs = ts; touchPrepMusic = music;
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TOUCH_SCHED);
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(touchPrepRunnable);
        MEDIA_KEY_MAIN_HANDLER.postDelayed(touchPrepRunnable, TOUCH_PREP_DELAY_MS);
    }
    private void cancelTouchPrepare() {
        if (touchPrepUrl != null) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TOUCH_CANCEL);
        touchPrepUrl = null;
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(touchPrepRunnable);
    }

    /** v1271 PERF (#1): main thread, memo lookup only. Finger down on a local clip's play zone -> prepare THAT clip now. */
    private void prepareClipOnTouch(@NonNull String url, @Nullable Long ts, boolean music) {
        if (attachedRecyclerView == null) return;
        final java.io.File f = getCachedFileMemoOnly(url);
        if (f == null) return;
        final String path = f.getAbsolutePath();
        if (player != null && path.equals(currentClipPath)) return;   // already loaded (paused / playing)
        if (path.equals(keptPath)) return;   // v1275
        final NextClip cur = nextClip;
        if (cur != null && path.equals(cur.path) && !cur.dead) return;   // already preparing / ready
        nextCandPath = path; nextCandMusic = music; nextCandTs = ts != null ? ts : -1L;
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextPrepRunnable);
        prepareNextClipNow();
    }

    private void prepareNextClipNow() {
        final String path = nextCandPath;
        final RecyclerView rv = attachedRecyclerView;
        if (path == null || rv == null) return;
        if (rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {      // never compete with a scroll
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PREP_DEFER);
            MEDIA_KEY_MAIN_HANDLER.postDelayed(nextPrepRunnable, 400);
            return;
        }
        final NextClip cur = nextClip;
        if (cur != null && path.equals(cur.path) && !cur.dead) return;    // already preparing / ready
        dropNextClip();
        final NextClip nc = new NextClip(path);
        nextClip = nc;
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextExpireRunnable);
        MEDIA_KEY_MAIN_HANDLER.postDelayed(nextExpireRunnable, 120_000L);
        final Context app = rv.getContext().getApplicationContext();
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PREP_BUILD);
        final long _p0 = com.callx.app.debug.BubblePerfStats.t();
        // v1280: reuse the idle spare MediaPlayer (already constructed off-main) instead of constructing a new one on the bg
        // thread. nc.mp is then non-null from the very first moment, so a tap ~100 ms after touch-down can ADOPT the
        // in-flight prepare. Listeners are attached here on main (before the bg thread starts), so a tap swapping them
        // can never be overwritten by the bg thread.
        final MediaPlayer spare = sparePlayer;
        if (spare != null) {
            sparePlayer = null;
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_SPARE_TAKE);
            attachNextClipListeners(spare, nc, _p0);
            nc.mp = spare;
            lazyScheduleSparePlayer();
        }
        AUDIO_PREP_EXEC.execute(() -> {
            MediaPlayer mp = spare;
            try {
                if (nc.dead) return;
                if (mp == null) {
                    mp = new MediaPlayer();   // no Looper on this thread -> events arrive on the main looper
                    com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_MP_NEW);
                    attachNextClipListeners(mp, nc, _p0);
                }
                if (path.startsWith("content://") || path.startsWith("file://")) {
                    mp.setDataSource(app, android.net.Uri.parse(path));
                } else {
                    final java.io.File f = new java.io.File(path);
                    if (!f.exists()) { nc.dead = true; nc.mp = null; releasePlayerAsync(mp); return; }
                    try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) { mp.setDataSource(fis.getFD()); }
                }
                if (spare == null) {
                    nc.mp = mp;
                    if (nc.dead) { nc.mp = null; releasePlayerAsync(mp); return; }   // dropped while we were building
                }
                mp.prepareAsync();
            } catch (Throwable t) {
                nc.dead = true;
                if (mp != null) { nc.mp = null; releasePlayerAsync(mp); }
            }
        });
    }

    private void attachNextClipListeners(@NonNull MediaPlayer mp, @NonNull NextClip nc, long p0) {
        com.callx.app.debug.BubblePerfStats.acN(com.callx.app.debug.BubblePerfStats.A_LISTENERS, 2);
        mp.setOnPreparedListener(x -> {
            if (nc.dead) return;
            com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_PREP_READY, p0);
            nc.ready = true;
            // v1275 (#4): getDuration() is a binder call - read it off the main thread so the tap's prepared body skips it
            AUDIO_PREP_EXEC.execute(() -> { try { if (!nc.dead) nc.durationMs = x.getDuration(); } catch (Throwable ignored) { } });
        });
        mp.setOnErrorListener((x, w, e) -> { nc.dead = true; return true; });
    }

    /** Main thread (or any): invalidates + releases the prepared-ahead player. */
    private void dropNextClip() {
        final NextClip n = nextClip;
        nextClip = null;
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextExpireRunnable);
        if (n == null) return;
        n.dead = true;
        final MediaPlayer m = n.mp;
        if (m != null) { n.mp = null; com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PREP_DROP); releasePlayerAsync(m); }
    }

    // v1275 PERF (#3): a finished clip's player is parked (seekTo(0), listeners cleared) instead of released, so tapping the SAME
    // clip again is start()-only. Dropped after 2 min, on detach, or when a different clip needs the slot.
    private MediaPlayer keptPlayer;
    private long keptTtlMs = 120_000L;   // v1277 (#6): 30 s on low-RAM devices (set at attach) - a parked decoder is the costly part
    private String keptPath;
    private int keptDurationMs;
    private final Runnable keptExpireRunnable = new Runnable() { @Override public void run() { dropKeptPlayer(); } };

    private void dropKeptPlayer() {
        final MediaPlayer k = keptPlayer;
        keptPlayer = null; keptPath = null; keptDurationMs = 0;
        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(keptExpireRunnable);
        if (k != null) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_KEPT_DROP); releasePlayerAsync(k); }
    }

    private MediaPlayer sparePlayer;
    private boolean spareBuilding = false;
    private boolean spareLazyPosted = false;   // v1271
    private final Runnable spareLazyRunnable = new Runnable() {
        @Override public void run() {
            spareLazyPosted = false;
            final RecyclerView rv = attachedRecyclerView;
            if (rv == null || sparePlayer != null || spareBuilding) return;
            final NextClip nc = nextClip;
            if (nc != null && !nc.dead) return;   // v1276: prepare-ahead owns the first tap; spare is re-requested after that tap starts (no 2.5 s polling)
            if (rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) { spareLazyPosted = true; MEDIA_KEY_MAIN_HANDLER.postDelayed(this, 400); return; }
            scheduleSparePlayer();
        }
    };
    /** v1271 PERF: first audio bind -> build the spare ~600 ms later, only when idle and only if prepare-ahead did not take the slot. */
    private void lazyScheduleSparePlayer() {
        if (sparePlayer != null || spareBuilding || spareLazyPosted || attachedRecyclerView == null) return;
        spareLazyPosted = true;
        MEDIA_KEY_MAIN_HANDLER.postDelayed(spareLazyRunnable, 600L);
    }
    private MediaPlayer takePlayer() {
        final MediaPlayer sp = sparePlayer;
        if (sp != null) { sparePlayer = null; com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_SPARE_TAKE); lazyScheduleSparePlayer(); return sp; }   // v1275: refill idle (~600 ms later), not in the start() window
        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_COLD_PLAYER); com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_MP_NEW);
        return new MediaPlayer();
    }
    /** v1269 PERF: the spare is now built on a background thread (no Looper there -> MediaPlayer events still go to the main
     *  looper) as soon as the adapter attaches, so even the FIRST tap in a chat skips the constructor. Refilled after each take. */
    private void scheduleSparePlayer() {
        if (sparePlayer != null || spareBuilding || attachedRecyclerView == null) return;
        spareBuilding = true;
        AUDIO_PREP_EXEC.execute(() -> {
            MediaPlayer mp = null;
            try { mp = new MediaPlayer(); com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_SPARE_BUILD); com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_MP_NEW); } catch (Throwable ignored) { mp = null; }
            final MediaPlayer built = mp;
            MEDIA_KEY_MAIN_HANDLER.post(() -> {
                spareBuilding = false;
                if (built == null) return;
                if (sparePlayer == null && attachedRecyclerView != null) sparePlayer = built;
                else releasePlayerAsync(built);
            });
        });
    }

    /** Sets the play/pause glyph on whichever UI this holder actually uses — the Canvas audio bubble (setAudioPlaying) if bound to one, else the legacy ImageButton, else (Feature: Voice Caption on Photo) the play-badge overlay on an image bubble. */
    private void setPlayPauseIcon(@NonNull VH h, boolean playing) {
        if (h.canvasView != null) {
            if (playing) {
                h.canvasView.setAudioSpeedLabel(speedLabelFor(currentPlaybackSpeed));   // v1238: keep pill in sync on (re)bind
                final String __lm = h.boundMessage != null ? midOf(h.boundMessage) : null;
                h.canvasView.setAudioLoop(__lm != null && __lm.equals(loopMid));        // v1352: pause->resume keeps the loop icon
            }
            h.canvasView.setAudioPlaying(playing);
        } else if (h.btnPlayPause != null) {
            h.btnPlayPause.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        }
    }

    /** Resets whichever UI this holder uses back to idle (icon → play, progress/elapsed → 0/blank) — mirrors the old per-field reset for both the legacy View path and the Canvas audio bubble. */
    private void resetAudioUi(@NonNull VH h) {
        if (h.canvasView != null) {
            h.canvasView.resetAudioPlayback();
        } else if (h.btnPlayPause != null) {
            h.btnPlayPause.setImageResource(R.drawable.ic_play);
            if (h.seekAudio != null) h.seekAudio.setProgress(0f);
        }
    }

    // v981: waveform scrubbing delivers onAudioSeek() on every MOVE event (60-120 Hz) and each used to call
    // MediaPlayer.seekTo() + getDuration() (binder/JNI + decoder flush) -> stutter. Now: at most one seek per
    // 80 ms, with a guaranteed trailing seek to the LAST finger position, and getDuration() cached at prepare time.
    private static final long AUDIO_SEEK_MIN_INTERVAL_MS = 80L;
    private long lastAudioSeekAtMs = 0L;
    private float pendingAudioSeekFraction = -1f;
    private boolean audioSeekFlushPosted = false;
    private int playingDurationMs = 0;
    // v1252: tap on an idle song's seekbar = start playing from that point (applied once the player is prepared)
    private float pendingStartSeekFraction = -1f;
    private int pendingStartSeekPos = -1;
    private long pendingStartSeekAt = 0L;
    private final Runnable audioSeekFlush = new Runnable() {
        @Override public void run() {
            audioSeekFlushPosted = false;
            final float f = pendingAudioSeekFraction;
            pendingAudioSeekFraction = -1f;
            if (f >= 0f) applyPlayerSeek(f);
        }
    };

    private void seekPlayerThrottled(float fraction) {
        final long now = android.os.SystemClock.uptimeMillis();
        final long since = now - lastAudioSeekAtMs;
        if (since >= AUDIO_SEEK_MIN_INTERVAL_MS && !audioSeekFlushPosted) {
            applyPlayerSeek(fraction);
            return;
        }
        pendingAudioSeekFraction = fraction;
        if (!audioSeekFlushPosted) {
            audioSeekFlushPosted = true;
            seekHandler.postDelayed(audioSeekFlush, Math.max(1L, AUDIO_SEEK_MIN_INTERVAL_MS - since));
        }
    }

    private void applyPlayerSeek(float fraction) {
        final MediaPlayer p = player;
        if (p == null) return;
        try {
            int durationMs = playingDurationMs > 0 ? playingDurationMs : p.getDuration();
            if (durationMs > 0) {
                final int target = (int) (fraction * durationMs);
                // v1252: API 26+ snaps to the nearest sync frame - far cheaper than an exact seek on a long mp3
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    p.seekTo(target, MediaPlayer.SEEK_CLOSEST_SYNC);
                } else {
                    p.seekTo(target);
                }
                audioPosEpoch++;
                lastAudioSeekAtMs = android.os.SystemClock.uptimeMillis();
            }
        } catch (Exception ignored) {}
    }

    private void playAudioFromPath(@NonNull VH h, String path, int position) {
        playAudioFromPath(h, path, position, null, null);
    }

    /** @param ds when non-null (v1255) the player reads decrypted bytes from this streaming source instead of {@code path};
     *  @param onStreamFailed runs on main if that stream errors out (fallback to the full download). */
    private void playAudioFromPath(@NonNull VH h, String path, int position,
                                   @Nullable final android.media.MediaDataSource ds,
                                   @Nullable final Runnable onStreamFailed) {
        try {
            // Feature: "downloading…" badge state — clear it here (single
            // choke point for every call site: cache-hit, E2E decrypt
            // success, and MediaStreamCache success/fallback) rather than
            // duplicating the clear in each caller.
            if (h.canvasView != null) { h.canvasView.setVoiceDownloading(false); h.canvasView.setAudioDownloadState(false, null); h.canvasView.setAudioDownloadProgress(-1); }
            // FIX [P3-1]: Reset previous VH UI so two bubbles don't show "pause" at the same time
            if (playingVH != null && playingVH != h) {
                seekHandler.removeCallbacks(seekUpdater); cancelSeekTick();
                resetAudioUi(playingVH);
            }
            if (player != null) { releasePlayerAsync(player); }
            // v1270 PERF: the clip the user taps was prepared ahead (idle, bg thread) -> only start() is left.
            MediaPlayer preparedAhead = null;
            MediaPlayer inFlight = null;   // v1280: touch-down prepare still running when the tap lands -> adopt it, no cold player
            {
                final NextClip nc = nextClip;
                if (nc != null && path.equals(nc.path)) {
                    final MediaPlayer pm = nc.mp;
                    if (ds == null && !nc.dead && nc.ready && pm != null) { nc.mp = null; nc.dead = true; nextClip = null; preparedAhead = pm; lastConsumedClip = nc; }
                    else if (ds == null && !nc.dead && !nc.ready && pm != null) {
                        // Prepared event is delivered on THIS (main) looper and has not run yet, so swapping the
                        // listeners below is race-free. nc stays alive (not dead) so the bg thread still calls prepareAsync().
                        nc.mp = null; nextClip = null; inFlight = pm; lastConsumedClip = null;
                        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextExpireRunnable);
                    }
                    else if (nc.dead || !nc.ready) dropNextClip();   // v1280: dead, or still building with no player yet -> release instead of wasting a codec
                }
            }
            // v1275 (#3): replay of the clip that just finished -> parked player, already at 0
            int preDurTmp = 0;
            boolean keptHit = false;
            if (preparedAhead == null && ds == null && keptPlayer != null && path.equals(keptPath)) {
                keptHit = true;
                preparedAhead = keptPlayer; preDurTmp = keptDurationMs;
                keptPlayer = null; keptPath = null; keptDurationMs = 0;
                MEDIA_KEY_MAIN_HANDLER.removeCallbacks(keptExpireRunnable);
            } else if (preparedAhead != null) {
                final NextClip nc0 = lastConsumedClip; preDurTmp = nc0 != null ? nc0.durationMs : 0;
            }
            final int preDur = preDurTmp;
            final MediaPlayer preReady = preparedAhead;
            if (preparedAhead == null && inFlight != null) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TAP_PREPARED);
            else if (preparedAhead == null) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TAP_FRESH);
            else if (keptHit) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TAP_KEPT); com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_KEPT_USED); }
            else { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TAP_PREPARED); com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_PREP_USED); }
            final boolean adoptedInFlight = preparedAhead == null && inFlight != null;
            player = preparedAhead != null ? preparedAhead : (adoptedInFlight ? inFlight : takePlayer());   // v1255: pre-built spare when available
            currentClipPath = path;   // v1270
            { final Message __tm = getItem(position); if (__tm != null) lastTapKind = isMusicMsg(__tm) ? 1 : 2; }   // v1277 (#4)
            playerPrepared = false;   // v1269
            playingDurationMs = 0;            // v981: new clip - never seek with the previous clip's duration
            pendingAudioSeekFraction = -1f;
            playingVH = h;
            playingMid = midOf(getItem(position));   // v1347

            // Snapshot of who/what this clip belongs to — handed to
            // GlobalVoicePlaybackManager below so the mini player can show
            // "You" (outgoing) or the sender's name+avatar (incoming) even
            // after this chat screen is gone.
            final Message __voiceMsg = getItem(position);
            final String __voiceMid = midOf(__voiceMsg);
            final boolean __outgoing = __voiceMsg != null && currentUid != null
                    && currentUid.equals(__voiceMsg.senderId);
            final String __voiceName = __outgoing
                    ? "You"
                    : (__voiceMsg != null && __voiceMsg.senderName != null && !__voiceMsg.senderName.isEmpty()
                        ? __voiceMsg.senderName : "Voice message");
            final String __voiceAvatar = __outgoing ? null : (__voiceMsg != null ? __voiceMsg.senderPhoto : null);
            // Always the OTHER party's uid (see partnerUid field javadoc) — NOT
            // __voiceMsg.senderId, which is our own uid for outgoing clips.
            final String __voicePartnerUid = this.partnerUid;
            // Feature: elapsed/total on the voice-caption-on-photo badge —
            // distinguishes that case from a standalone audio bubble so
            // the seekUpdater below (shared by both) drives the right
            // canvas fields for each (see MessageBubbleCanvasView#
            // setVoiceElapsedText vs #setAudioElapsedText).
            // v1252: a song's thin seekbar moves ~1px per second -> half the ticks (500 ms; 250 ms at >=1.5x).
            final boolean __isMusic = __voiceMsg != null
                    && isMusicMsg(__voiceMsg);
            final boolean __isVoiceCaptionOnPhoto = __voiceMsg != null && "image".equals(__voiceMsg.type)
                    && __voiceMsg.voiceUrl != null && !__voiceMsg.voiceUrl.isEmpty();
            
            final MediaPlayer newPlayer = player;   // v1240: setDataSource/prepareAsync are queued after the listeners below
            final MediaPlayer.OnPreparedListener prepListenerBody = mp -> {
                // v1238: speed is sticky — keep the last chosen speed for the next clip and just show it
                final String speedLbl = speedLabelFor(currentPlaybackSpeed);
                final VH pv = (playingVH != null && java.util.Objects.equals(playingMid, __voiceMid)) ? playingVH : null;   // v1347
                if (pv != null && pv.btnAudioSpeed != null) pv.btnAudioSpeed.setText(speedLbl);
                if (pv != null && pv.canvasView != null) { pv.canvasView.setVoiceSpeedLabel(speedLbl); pv.canvasView.setAudioSpeedLabel(speedLbl); }
                if (loopMid != null && !loopMid.equals(__voiceMid)) loopMid = null;   // v1349: a different clip started -> loop was per clip
                final boolean __loop = java.util.Objects.equals(loopMid, __voiceMid);   // v1349 (also covers kept/prepared-ahead players: prep body always runs)
                try { mp.setLooping(__loop); } catch (Exception ignored) {}
                if (pv != null && pv.canvasView != null) pv.canvasView.setAudioLoop(__loop);
                mp.start();   // v1271: start first - audio focus (binder) moved after it, see the post below
                if (__isMusic) recordSongTtfs(ds, preReady != null);   // v1496
                com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_TAP_TO_SOUND, perfTapNs);   // v1278: tap -> start() latency
                isPlayerPlaying = true;
                if (player == mp) playerPrepared = true;   // v1269
                if (pv != null && pv.canvasView != null) pv.canvasView.setAudioBuffering(false);   // v1257
                if (pendingStartSeekPos == position && pendingStartSeekFraction >= 0f
                        && android.os.SystemClock.elapsedRealtime() - pendingStartSeekAt < 20_000L) {
                    final int pd = mp.getDuration();
                    if (pd > 0) mp.seekTo((int) (pendingStartSeekFraction * pd));
                }
                pendingStartSeekFraction = -1f; pendingStartSeekPos = -1;
                // Apply initial speed (API 23+) — usually 1x, but applied
                // to match any speed set before prepare completed.
                // v981: only apply a non-default speed (1x needs no PlaybackParams alloc / audio-track reconfigure).
                if (currentPlaybackSpeed != 1.0f && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    try {
                        android.media.PlaybackParams pp = new android.media.PlaybackParams();
                        pp.setSpeed(currentPlaybackSpeed);
                        mp.setPlaybackParams(pp);
                    } catch (Exception ignored) {}
                }
                if (pv != null) setPlayPauseIcon(pv, true);
                // v1271 PERF (#3): everything that is not "sound + icon" runs one message later, so the frame that shows
                // the pause glyph is not delayed by listener fan-out, the mini-player register or the audio-focus binder.
                MEDIA_KEY_MAIN_HANDLER.post(() -> {
                    if (player != mp) return;   // a newer tap already replaced this clip
                    notifyPlaybackChanged(getItem(position), true);
                    // WhatsApp-style persistent mini player: register this MediaPlayer +
                    // metadata as the app-wide "currently playing voice note" so it
                    // survives leaving this chat screen (see onDetachedFromRecyclerView).
                    GlobalVoicePlaybackManager.getInstance().notifyStarted(
                            mp, __voiceMid, isGroup ? voiceGroupId : chatId, __voicePartnerUid, __voiceName, __voiceAvatar,
                            __outgoing, isGroup,
                            __isMusic,
                            __voiceMsg != null && __voiceMsg.timestamp != null ? __voiceMsg.timestamp : 0L,
                            __isMusic && __voiceMsg != null ? com.callx.app.utils.AudioKind.title(__voiceMsg.fileName) : null);
                    GlobalVoicePlaybackManager.getInstance().setFocusMusic(__isMusic);   // v1277
                    GlobalVoicePlaybackManager.getInstance().requestFocus();   // v1270: call / music aware (after notifyStarted)
                    lazyScheduleSparePlayer();   // v1275 (#2): refill the spare idle, never while playback is starting
                });
                // v1347: live progress tick lives in makeSeekUpdater() (follows playingVH, survives recycle / scroll / re-open)
                {
                    final int durationMs = (preDur > 0 && mp == preReady) ? preDur : mp.getDuration();   // v1275 (#4)
                    playingDurationMs = durationMs;
                    if (__isMusic && durationMs > 0 && __voiceMsg != null
                            && (__voiceMsg.duration == null || __voiceMsg.duration <= 0)) {
                        // v1252: host reported no duration -> learn it from the player so the tile shows the total
                        __voiceMsg.duration = (long) durationMs;
                        if (pv != null && pv.canvasView != null) pv.canvasView.setAudioDurationText(formatVoiceDuration(durationMs));
                    }
                    startSeekUpdater(durationMs, __isMusic, __isVoiceCaptionOnPhoto);
                    // Allow user to scrub - canvas bubbles report seeks via OnBubbleClickListener.onAudioSeek(), so this is legacy-only.
                    if (pv != null && pv.seekAudio != null) {
                        pv.seekAudio.setOnSeekListener(fraction -> {
                            if (player != null && durationMs > 0) { audioPosEpoch++; player.seekTo((int) (fraction * durationMs)); }
                        });
                    }
                }
            };
            final MediaPlayer.OnPreparedListener prepListener = mp -> {   // v1277 (#5): Perfetto section around the whole prepared body
                android.os.Trace.beginSection("AudioTap#prepared");
                final long _pb = com.callx.app.debug.BubblePerfStats.t();
                try { prepListenerBody.onPrepared(mp); } finally { android.os.Trace.endSection(); com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_PREP_BODY, _pb); }
            };
            com.callx.app.debug.BubblePerfStats.acN(com.callx.app.debug.BubblePerfStats.A_LISTENERS, 3);   // prepared + completion + error (+ seek listener on the view)
            player.setOnPreparedListener(prepListener);
            player.setOnCompletionListener(mp -> {
                if (player != null && player != mp) return;   // v1347: a replaced clip never tears down the newer one
                isPlayerPlaying = false;
                notifyPlaybackChanged(__voiceMsg, false);   // v1347: the captured message - positions shift
                GlobalVoicePlaybackManager.getInstance().notifyStopped(__voiceMid);
                playingPos = -1;
                if (seekUpdater != null) seekHandler.removeCallbacks(seekUpdater);
                cancelSeekTick();
                if (playingVH != null && java.util.Objects.equals(playingMid, __voiceMid)) resetAudioUi(playingVH);
                playingVH = null; playingMid = null;
                player = null;
                // v1275 PERF (#3): park the finished player (seekTo(0), listeners cleared) -> replay is start()-only.
                boolean parked = false;
                if (ds == null && attachedRecyclerView != null && !path.startsWith("http")) {
                    try {
                        mp.setOnPreparedListener(null); mp.setOnCompletionListener(null);
                        mp.setOnErrorListener((x, w, e) -> true);
                        mp.seekTo(0);
                        final MediaPlayer old = keptPlayer;
                        keptPlayer = mp; keptPath = path; keptDurationMs = playingDurationMs;
                        com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_KEPT_PARK);
                        if (old != null && old != mp) releasePlayerAsync(old);
                        MEDIA_KEY_MAIN_HANDLER.removeCallbacks(keptExpireRunnable);
                        MEDIA_KEY_MAIN_HANDLER.postDelayed(keptExpireRunnable, keptTtlMs);
                        parked = true;
                    } catch (Throwable t) { parked = false; keptPlayer = null; keptPath = null; }
                }
                if (!parked) releasePlayerAsync(mp);   // v1240: release() off the main thread
                // v1271 PERF (#2): replay of the clip that just finished = most likely next tap -> prepare it ahead again
                // (only when the prepare-ahead slot is free, so a newer candidate is never evicted).
                if (!parked && ds == null && nextClip == null && attachedRecyclerView != null && !path.startsWith("http")) {
                    nextCandPath = path; nextCandMusic = __isMusic; nextCandTs = -1L;
                    MEDIA_KEY_MAIN_HANDLER.removeCallbacks(nextPrepRunnable);
                    MEDIA_KEY_MAIN_HANDLER.postDelayed(nextPrepRunnable, 500);
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                android.util.Log.e("AudioPlay", "Error: " + what + " extra: " + extra + " path: " + path);
                if (ds != null && onStreamFailed != null && player == mp) {
                    // v1255: streamed song failed -> drop this player, keep the pause glyph, retry via full download
                    seekHandler.removeCallbacks(seekUpdater); cancelSeekTick();
                    isPlayerPlaying = false;
                    player = null;
                    onStreamFailed.run();   // v1496: BEFORE the release - releasing the player closes the source, a rescue must take it over first
                    releasePlayerAsync(mp);
                    return true;
                }
                isPlayerPlaying = false;
                notifyPlaybackChanged(__voiceMsg, false);
                GlobalVoicePlaybackManager.getInstance().notifyStopped(__voiceMid);
                playingPos = -1;
                if (playingVH != null && java.util.Objects.equals(playingMid, __voiceMid)) setPlayPauseIcon(playingVH, false);
                playingVH = null; playingMid = null;
                return true;
            });
            // v1240: file open + setDataSource (binder into mediaserver) + prepareAsync were ~tens of ms on the main
            // thread right after a tap. Listeners are already set above, so the prepared/error events (always
            // delivered on the main looper - this MediaPlayer was created on main) can't be missed.
            if (preparedAhead != null) {
                prepListener.onPrepared(preparedAhead);   // v1270: already prepared -> run the "prepared" body right now
                return;
            }
            if (adoptedInFlight) return;   // v1280: prepareAsync already running on the bg thread; our listener fires when it completes
            AUDIO_TAP_EXEC.execute(() -> {   // v1275 (#1): own tap thread, not the shared AppBgExecutor pool
                try {
                    if (ds != null) {
                        newPlayer.setDataSource(ds);   // v1255: on-demand chunk-decrypting stream
                    } else if (path.startsWith("http")) {
                        newPlayer.setDataSource(path);
                    } else if (path.startsWith("content://") || path.startsWith("file://")) {
                        // v1247: own voice note straight from its local file (FileProvider / file URI)
                        newPlayer.setDataSource(h.itemView.getContext().getApplicationContext(), android.net.Uri.parse(path));
                    } else {
                        final java.io.File f = new java.io.File(path);
                        if (f.exists()) {
                            try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                                newPlayer.setDataSource(fis.getFD());
                            }
                        } else {
                            newPlayer.setDataSource(path);   // file gone -> URL-style attempt, same as before
                        }
                    }
                    newPlayer.prepareAsync();
                } catch (Exception e) {
                    // Player released by a newer tap meanwhile (IllegalStateException) is expected and silent.
                    MEDIA_KEY_MAIN_HANDLER.post(() -> {
                        if (player != newPlayer) return;
                        android.util.Log.e("AudioPlay", "setDataSource/prepare error: " + e.getMessage() + " path: " + path);
                        isPlayerPlaying = false;
                        try { newPlayer.release(); } catch (Exception ignored) {}
                        player = null;
                        playingPos = -1;
                        if (playingVH != null && java.util.Objects.equals(playingMid, __voiceMid)) setPlayPauseIcon(playingVH, false);
                        playingVH = null; playingMid = null;
                    });
                }
            });
        } catch (Exception e) {
            android.util.Log.e("AudioPlay", "playAudioFromPath error: " + e.getMessage() + " path: " + path);
            isPlayerPlaying = false;
            if (player != null) { try { player.release(); } catch (Exception ignored) {} player = null; }
        }
    }

    /**
     * v425 PERF: inflates the legacy voice-badge + caption-strip overlay
     * (layout_msg_voice_on_image.xml) the first time a legacy holder truly
     * needs it, wires the tap listener that used to be set eagerly in
     * onCreateViewHolder, and caches the child view refs on the VH.
     * @return true if the overlay views are now available.
     */
    private boolean ensureLegacyVoiceOverlay(@NonNull VH h) {
        if (h.tvImageCaption != null && h.viewImageCaptionScrim != null) return true;
        final android.view.ViewStub stub = h.stubVoiceOnImage;
        if (stub == null) return false;
        h.stubVoiceOnImage = null; // ViewStub.inflate() is one-shot
        final View root;
        try {
            root = stub.inflate();
        } catch (RuntimeException e) {
            return false;
        }
        h.viewImageCaptionScrim  = root.findViewById(R.id.view_image_caption_scrim);
        h.tvImageCaption         = root.findViewById(R.id.tv_image_caption);
        return h.tvImageCaption != null && h.viewImageCaptionScrim != null;
    }

    /**
     * Feature: Voice Caption on Photo — WhatsApp-style caption strip for the
     * legacy image bubble (see the call site's comment for why this exists).
     * Mirrors MediaGroupLayoutHelper's group-caption: bottom-pinned gradient
     * scrim + white text, overlapping the photo. When a voice note is ALSO
     * attached (the only way this legacy bubble is ever reached), the
     * play-badge pill is nudged up above the caption strip so the two never
     * overlap — see the extra bottom margin added to fl_voice_on_image below.
     *
     * PERF: the scrim's gradient is @drawable/bg_image_caption_scrim, set
     * directly in item_message_sent/received.xml — no setBackground() call
     * here, so no per-bind Drawable work at all, just the two visibility
     * flips below.
     */
    private void bindImageCaptionOnLegacyBubble(@NonNull VH h, @NonNull Message m) {
        boolean hasCaption = m.caption != null && !m.caption.isEmpty();
        if (h.tvImageCaption == null || h.viewImageCaptionScrim == null) {
            // v425: overlay lives behind a ViewStub — only inflate it when
            // there is actually a caption to show.
            if (!hasCaption || !ensureLegacyVoiceOverlay(h)) return;
        }
        if (!hasCaption) {
            h.tvImageCaption.setVisibility(View.GONE);
            h.viewImageCaptionScrim.setVisibility(View.GONE);
            return;
        }
        h.viewImageCaptionScrim.setVisibility(View.VISIBLE);
        h.tvImageCaption.setText(m.caption);
        h.tvImageCaption.setVisibility(View.VISIBLE);
    }

    /**
     * WhatsApp-style manual download pill for a received image bubble.
     * - Already cached locally → hide overlay, swap the bubble to the
     *   full-res local file (sharper than the 200x200 thumb).
     * - Not cached → show the pill with the remote file size, wired to
     *   start the download (with live % progress) on tap.
     *
     * BUG FIX (Voice Caption on Photo — image can't be opened after send):
     * this is the ONLY entry point that downloads the full-res image for
     * the legacy image bubble used when m.voiceUrl is set (see
     * isCanvasEligible()) — plain images never reach this method, they go
     * through the Canvas path's own decrypt-aware download-gate instead.
     * For a Media-E2E chat, m.mediaUrl/fullUrl is CIPHERTEXT
     * (resource_type=raw) — this used to call MediaCache.getWithProgress()
     * with no decrypt key at all, so it downloaded and cached the raw
     * ciphertext bytes as if they were a plain image, then handed that
     * undecodable file straight to Glide. Result: the download pill
     * "succeeds" but the bubble (and every viewer opened from it, since
     * showMediaActionSheet's VIEW falls back to this same cached file)
     * shows a broken image — exactly the "photo open nahi ho raha" report.
     * Now mirrors the Canvas path (see onImageClick's aWarmKey /
     * decryptKeyOnly pattern): derive the full-res subkey from m.mediaKeyEnc
     * up front and pass it through so MediaCache decrypts on the way down,
     * same as every other E2E media type already does.
     */
    private void bindDownloadOverlay(Context ctx, VH h, String fullUrl, @NonNull Message m) {
        if (fullUrl == null || fullUrl.isEmpty()) {
            h.fl_download_overlay.setVisibility(View.GONE);
            return;
        }
        // Guards async callbacks below against the holder having been
        // recycled onto a different message by the time they fire.
        h.fl_download_overlay.setTag(fullUrl);

        // Media E2E (image): derive the full-res subkey once up front so
        // both the cache lookup key-space and the actual download below
        // agree on plaintext — see method doc above.
        final byte[] dlMediaKey = (m.mediaKeyEnc != null)
                ? com.callx.app.utils.MediaE2ECrypto.decryptKeyOnly(ctx, m.mediaKeyEnc,
                        m.senderId, (m.messageId != null ? m.messageId : m.id))
                : null;

        java.io.File cachedFile = com.callx.app.utils.MediaCache.getCached(ctx, fullUrl);
        if (cachedFile != null) {
            h.fl_download_overlay.setVisibility(View.GONE);
            glide(ctx).load(cachedFile).override(480, 480).centerCrop().into(h.ivImage);
            return;
        }

        h.fl_download_overlay.setVisibility(View.VISIBLE);
        boolean isDownloading = downloadingMediaUrls.contains(fullUrl);
        setDownloadPillState(h, isDownloading, isDownloading ? -1 : Integer.MIN_VALUE, ctx.getString(R.string.media_kind_photo));

        if (!isDownloading) {
            // PERF: m.fileSize-first, same as the canvas media branches — see
            // MessagePagingAdapter's isImage/isGif/isSticker bind blocks.
            if (m.fileSize != null && m.fileSize > 0) {
                h.tv_download_size.setText(formatFileSize(m.fileSize));
            } else {
            // Fetch just the size for the label — doesn't download the file.
            com.callx.app.utils.MediaCache.getRemoteSize(ctx, fullUrl, new com.callx.app.utils.MediaCache.SizeCallback() {
                @Override public void onSize(long bytes) {
                    if (!fullUrl.equals(h.fl_download_overlay.getTag())) return; // recycled
                    if (!downloadingMediaUrls.contains(fullUrl)) {
                        h.tv_download_size.setText(sizeOrKind(ctx, bytes, R.string.media_kind_photo));
                    }
                }
                @Override public void onError(String reason) { /* keep "Photo" label */ }
            });
            }
        }

        h.ll_download_pill.setOnClickListener(v -> {
            if (downloadingMediaUrls.contains(fullUrl)) return; // already in flight
            downloadingMediaUrls.add(fullUrl);
            setDownloadPillState(h, true, 0, null);

            // Progressive-JPEG sharpen-while-downloading — see the matching
            // comment in the canvas path's onMediaDownloadClick. This legacy
            // View-based bubble has no live media ImageView to update mid-
            // download (only the pill shows progress; the ImageView swaps in
            // once at onReady), so there's no onPartialBitmap hookup here —
            // just the safe fetch-URL swap for plaintext images.
            final String legacyFetchUrl = (dlMediaKey == null)
                    ? com.callx.app.utils.CloudinaryUploader.deriveProgressiveFullUrl(fullUrl)
                    : fullUrl;
            com.callx.app.utils.MediaCache.getWithProgress(ctx, fullUrl, legacyFetchUrl, dlMediaKey, null,
                    new com.callx.app.utils.MediaCache.ProgressCallback() {
                @Override public void onProgress(int percent) {
                    if (!fullUrl.equals(h.fl_download_overlay.getTag())) return;
                    setDownloadPillState(h, true, percent, null);
                }
                @Override public void onReady(java.io.File file) {
                    downloadingMediaUrls.remove(fullUrl);
                    // PERF/UX: see matching comment on the canvas download-gate
                    // path (onMediaDownloadClick) — same explicit-tap-to-save.
                    com.callx.app.utils.MediaSaveHelper.save(ctx, file, "image", fullUrl,
                            new com.callx.app.utils.MediaSaveHelper.Callback() {
                                @Override public void onSaved(android.net.Uri uri) {}
                                @Override public void onError(String reason) {}
                            });
                    if (!fullUrl.equals(h.fl_download_overlay.getTag())) return;
                    h.fl_download_overlay.setVisibility(View.GONE);
                    glide(ctx).load(file).override(480, 480).centerCrop().into(h.ivImage);
                }
                @Override public void onError(String reason) {
                    downloadingMediaUrls.remove(fullUrl);
                    if (!fullUrl.equals(h.fl_download_overlay.getTag())) return;
                    setDownloadPillState(h, false, Integer.MIN_VALUE, ctx.getString(R.string.media_gate_retry));
                }
            });
        });
    }

    /** downloading=true + percent>=0 → spinner + "NN%". downloading=false → icon + label. */
    private void setDownloadPillState(VH h, boolean downloading, int percent, String idleLabel) {
        if (downloading) {
            h.iv_download_icon.setVisibility(View.GONE);
            h.pb_download_spinner.setVisibility(View.VISIBLE);
            h.tv_download_size.setText(percent >= 0 ? (percent + "%") : "0%");
        } else {
            h.iv_download_icon.setVisibility(View.VISIBLE);
            h.pb_download_spinner.setVisibility(View.GONE);
            if (idleLabel != null) h.tv_download_size.setText(idleLabel);
        }
    }

    
    /** Derives a best-guess MIME type from a filename extension — used for file
     *  bubbles since Message does not carry a mimeType field. */
    /** v1308: plain-text and source files the in-app reader can show. */
    private static boolean opensInTextViewer(String name) {
        final int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        switch (name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT)) {
            case "txt": case "md": case "log":
            case "kt": case "java": case "js": case "ts": case "py": case "c": case "cpp": case "h": case "cs":
            case "go": case "rs": case "php": case "html": case "htm": case "css": case "xml": case "json":
            case "yml": case "yaml": case "sh": case "sql": case "swift": case "dart": case "gradle": case "rb":
                return true;
            default:
                return false;
        }
    }

    private static String guessMimeFromFileName(@Nullable String name) {
        if (name == null) return "*/*";
        int dot = name.lastIndexOf('.');
        if (dot < 0) return "*/*";
        switch (name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT)) {
            case "pdf":  return "application/pdf";
            case "doc":  return "application/msword";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls":  return "application/vnd.ms-excel";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt":  return "application/vnd.ms-powerpoint";
            case "pptx": return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "zip":  return "application/zip";
            case "rar":  return "application/x-rar-compressed";
            case "mp3":  return "audio/mpeg";
            case "mp4":  return "video/mp4";
            case "jpg": case "jpeg": return "image/jpeg";
            case "png":  return "image/png";
            case "gif":  return "image/gif";
            case "sticker": return "image/webp";
            case "txt":  return "text/plain";
            default: {   // v1308: let the system table resolve the rest
                final String mime = android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
                return mime != null ? mime : "*/*";
            }
        }
    }

    /** Size string when known, otherwise the localized kind label (Photo/Video/GIF). */
    private static String sizeOrKind(android.content.Context ctx, long bytes, int kindRes) {
        return bytes > 0 ? formatFileSize(bytes) : ctx.getString(kindRes);
    }

    private static String formatFileSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return Math.round(bytes / 1024.0) + " kB";
        return String.format(java.util.Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /** Funnels a local audio play/pause/finish/error event out through
     *  ActionListener#onPlaybackStateChanged so ChatPlaybackPresenceController
     *  can publish (or clear) the chatPlayback/{chatId}/{uid} node. */
    private void notifyPlaybackChanged(Message m, boolean playing) {
        if (actionListener != null && m != null) actionListener.onPlaybackStateChanged(m, playing);
    }

    // ──────────────────────────────────────────────────────────────
    // Long-press bottom sheet actions
    // ──────────────────────────────────────────────────────────────
    /**
     * Telegram-style chat-wide media gallery — shared by every entry point
     * that opens MediaViewerActivity for a real chat message (the action
     * sheet's View/Play, and the video-download-gate "download → play"
     * direct-open paths): builds the full ordered photo/video list for
     * {@code chatId} off the UI thread (see ChatMediaGalleryBuilder +
     * MessageDao#getChatMediaRows), so swipe left/right in the viewer walks
     * through every media item in the chat, not just the tapped message.
     * Falls back to the old single-item / single-group Intent (using
     * fallbackMediaItemsJson/tappedSubIndex if present) when there's no
     * chatId/messageId to key the lookup off, the query fails, this item
     * hasn't synced into Room yet, or the chat simply has only this one
     * media item.
     *
     * @param fallbackMediaItemsJson pre-built single-message-group JSON
     *                               (grouped-media grid tap), or null for a
     *                               single image/video tap — only used by
     *                               the fallback path.
     * @param tappedSubIndex         index within fallbackMediaItemsJson
     *                               (or -1 when it's null) — also doubles
     *                               as the tapped cell index used to locate
     *                               the right position once the chat-wide
     *                               list resolves.
     */
    private void openChatMediaViewer(Context ctx, @Nullable String chatId, @Nullable String tappedMessageId,
                                      int tappedSubIndex, String fallbackUrl, String fallbackThumb,
                                      String mediaType, @Nullable String fallbackMediaItemsJson,
                                      @Nullable String localPath, @Nullable String mediaKeyB64,
                                      @Nullable android.graphics.Rect srcRect, boolean isOwnMessage) {
        openChatMediaViewer(ctx, chatId, tappedMessageId, tappedSubIndex, fallbackUrl, fallbackThumb,
                mediaType, fallbackMediaItemsJson, localPath, mediaKeyB64, srcRect, isOwnMessage,
                null, null, null);
    }

    /**
     * Background thread. Downloads the tapped photo's original into Glide's disk cache
     * (same DATA key the viewer's Glide request reads), so the viewer's first full-quality
     * decode doesn't wait on the network. Only when the viewer will itself load that url
     * through Glide (thumbUrl present and different, no E2E ciphertext, no local copy, not
     * already in MediaCache) — otherwise it would double-download.
     */
    private static void prewarmTappedImage(Context ctx, @Nullable java.util.Map<String, Object> item) {
        try {
            if (item == null || !"image".equals(String.valueOf(item.get("mediaType")))) return;
            Object u = item.get("url");
            Object t = item.get("thumbUrl");
            String url = (u instanceof String) ? (String) u : null;
            String thumb = (t instanceof String) ? (String) t : null;
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return;
            if (thumb == null || thumb.isEmpty() || thumb.equals(url)) return;
            if (item.get(com.callx.app.utils.ChatMediaGalleryBuilder.KEY_MEDIA_KEY_ENC) != null) return;
            Object lp = item.get(com.callx.app.utils.ChatMediaGalleryBuilder.KEY_LOCAL_PATH);
            if (lp instanceof String && !((String) lp).isEmpty()) return;
            Context app = ctx.getApplicationContext();
            if (MediaCache.getCached(app, url) != null) return;
            Glide.with(app).downloadOnly().load(url).preload();
        } catch (Throwable ignored) { }
    }

    /** Hands the bubble's already-decoded thumbnail (if it is a plain bitmap) to the viewer's shutter. */
    private static void offerBubbleShutter(android.widget.ImageView iv) {
        if (iv == null) return;
        android.graphics.drawable.Drawable d = iv.getDrawable();
        if (d instanceof android.graphics.drawable.TransitionDrawable) {
            android.graphics.drawable.TransitionDrawable td = (android.graphics.drawable.TransitionDrawable) d;
            d = td.getDrawable(td.getNumberOfLayers() - 1);
        }
        if (d instanceof android.graphics.drawable.BitmapDrawable) {
            com.callx.app.utils.VideoOpenPrimer.offerShutter(((android.graphics.drawable.BitmapDrawable) d).getBitmap());
        }
    }

    /** Real video thumbnail for the viewer's pre-first-frame shutter; falls back to the video url (viewer ignores it then). */
    private static String videoShutterThumb(Message m, String videoUrl) {
        return (m != null && m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty()) ? m.thumbnailUrl : videoUrl;
    }

    // Feature: Voice Caption on Photo — carries the attached voice note
    // through to MediaViewerActivity's fullscreen view too, not just the
    // chat bubble (was chat-only before this overload; the fullscreen
    // viewer had no way to know a voice note existed at all). voiceUrl/
    // voiceDurationText/voiceKeyB64 are null for any image without one —
    // showMediaActionSheet's hasVoiceCaption gate is the only place that
    // ever passes non-null here; every other call site (video, grouped
    // media) keeps going through the 12-arg overload above, which forwards
    // nulls, so nothing else changes behavior.
    private void openChatMediaViewer(Context ctx, @Nullable String chatId, @Nullable String tappedMessageId,
                                      int tappedSubIndex, String fallbackUrl, String fallbackThumb,
                                      String mediaType, @Nullable String fallbackMediaItemsJson,
                                      @Nullable String localPath, @Nullable String mediaKeyB64,
                                      @Nullable android.graphics.Rect srcRect, boolean isOwnMessage,
                                      @Nullable String voiceUrl, @Nullable String voiceDurationText,
                                      @Nullable String voiceKeyB64) {
        // PERF (video open): stamp the tap, and — for a video that is already on the device
        // (local file or MediaCache) — have the player resolved + prepared RIGHT NOW so codec
        // init / first frame overlap the viewer's open animation. The local-availability
        // verdict (LOCAL_AVAIL_CACHE) rides the Intent so the viewer needs no file I/O on its
        // UI thread. See VideoOpenPrimer / MediaViewerActivity#playVideo.
        final long tapUptimeMs = android.os.SystemClock.uptimeMillis();
        final Boolean localAvailVerdict = (localPath != null && !localPath.isEmpty())
                ? LOCAL_AVAIL_CACHE.get(localPath) : null;
        final int primedToken = "video".equals(mediaType)
                ? com.callx.app.utils.VideoOpenPrimer.prime(ctx, fallbackUrl, localPath, localAvailVerdict)
                : -1;

        // (Plain local interface, not java.util.function.Consumer — minSdk
        // 23 here has no core-library desugaring set up.)
        final MediaViewerExtrasAttacher attachCommonExtras = i2 -> {
            i2.putExtra(com.callx.app.utils.VideoOpenPrimer.EXTRA_TAP_UPTIME, tapUptimeMs);
            if (primedToken >= 0) {
                i2.putExtra(com.callx.app.utils.VideoOpenPrimer.EXTRA_TOKEN, primedToken);
            }
            if (localAvailVerdict != null) {
                i2.putExtra(com.callx.app.utils.VideoOpenPrimer.EXTRA_LOCAL_AVAIL, localAvailVerdict.booleanValue());
            }
            if (localPath != null && !localPath.isEmpty()) {
                i2.putExtra("localPath", localPath);
            }
            // FIX: chatId/messageId weren't passed before, so
            // MediaViewerActivity's own Edit pencil couldn't work once
            // inside the viewer either.
            if (chatId != null && tappedMessageId != null) {
                i2.putExtra("chatId",    chatId);
                i2.putExtra("messageId", tappedMessageId);
            }
            i2.putExtra("isOwnMessage", isOwnMessage);
            if (mediaKeyB64 != null) {
                i2.putExtra("mediaKeyB64", mediaKeyB64);
            }
            // Feature: Voice Caption on Photo — same play-badge drawables
            // (bg_voice_duration_pill / bg_voice_play_badge / ic_play /
            // ic_pause) the chat bubble uses, reused as-is by
            // MediaViewerActivity's own fl_voice_on_image overlay.
            if (voiceUrl != null && !voiceUrl.isEmpty()) {
                i2.putExtra("voiceUrl", voiceUrl);
                i2.putExtra("voiceDurationText", voiceDurationText);
                if (voiceKeyB64 != null) {
                    i2.putExtra("voiceKeyB64", voiceKeyB64);
                }
            }
            // Telegram-style open/close animation — see
            // MediaViewerSourceRect class doc. No-op if srcRect is null.
            com.callx.app.utils.MediaViewerSourceRect.attach(i2, srcRect);
            // Close target is re-resolved live from this chat list (see MediaViewerRectProvider).
            i2.putExtra(com.callx.app.utils.MediaViewerRectProvider.EXTRA_LIVE_RECT, true);
        };

        Runnable openSingleOrGroup = () -> {
            android.content.Intent i2 = new android.content.Intent()
                    .setClassName(ctx.getPackageName(),
                            "com.callx.app.activities.MediaViewerActivity");
            i2.putExtra("url",      fallbackUrl);
            i2.putExtra("thumbUrl", fallbackThumb);
            i2.putExtra("type",     mediaType);
            if (fallbackMediaItemsJson != null) {
                i2.putExtra("mediaItemsJson", fallbackMediaItemsJson);
                i2.putExtra("startIndex", tappedSubIndex);
            }
            attachCommonExtras.accept(i2);
            ctx.startActivity(i2);
        };

        // Telegram-style: swipe left/right walks through EVERY photo/video
        // in this chat, not just this one message's group — built fresh
        // from Room (cheap, (chatId,timestamp)-indexed query) on a
        // background thread so the tap itself never blocks the UI, and
        // completely decoupled from the chat screen's own scroll/bind
        // path, so normal chat performance is unaffected either way.
        if (chatId == null || tappedMessageId == null) {
            openSingleOrGroup.run();
            return;
        }
        // PERF (zero-hop open): the warmer keeps this chat's gallery cache verified fresh in the
        // background, so a tap is answered from memory right here on the UI thread — no executor
        // hop, no Room probe in front of the open animation. Not clean / cold -> async path below.
        com.callx.app.utils.ChatMediaGalleryWarmer.ensure(ctx, chatId);
        {
            com.callx.app.utils.ChatMediaGalleryBuilder.Result fastRes =
                    com.callx.app.utils.ChatMediaGalleryWarmer.tryFast(chatId, tappedMessageId, tappedSubIndex);
            if (fastRes != null) {
                com.callx.app.utils.ChatMediaGalleryBuilder.Window fastWin =
                        com.callx.app.utils.ChatMediaGalleryBuilder.window(fastRes);
                if (fastWin != null && fastWin.localStartIndex >= 0 && fastWin.items.size() > 1) {
                    final java.util.Map<String, Object> tappedItem = fastWin.items.get(fastWin.localStartIndex);
                    GALLERY_BUILD_EXECUTOR.execute(() -> prewarmTappedImage(ctx, tappedItem)); // keep disk I/O off the UI thread
                    android.content.Intent i2 = new android.content.Intent()
                            .setClassName(ctx.getPackageName(),
                                    "com.callx.app.activities.MediaViewerActivity");
                    int galleryToken = com.callx.app.utils.GalleryIntentHolder.put(fastWin.items);
                    i2.putExtra("galleryItemsToken", galleryToken);
                    i2.putExtra("startIndex", fastWin.localStartIndex);
                    i2.putExtra("url",      fallbackUrl);
                    i2.putExtra("thumbUrl", fallbackThumb);
                    i2.putExtra("type",     mediaType);
                    i2.putExtra("galleryChatId", chatId);
                    i2.putExtra("galleryWindowStart", fastWin.windowStartGlobal);
                    i2.putExtra("galleryTotalCount", fastWin.totalCount);
                    attachCommonExtras.accept(i2);
                    ctx.startActivity(i2);
                    return;
                }
            }
        }
        GALLERY_BUILD_EXECUTOR.execute(() -> {
            com.callx.app.utils.ChatMediaGalleryBuilder.Window win;
            try {
                com.callx.app.db.dao.MessageDao dao =
                        com.callx.app.db.AppDatabase.getInstance(ctx).messageDao();
                com.callx.app.db.ChatMediaFreshness freshness = dao.getChatMediaFreshness(chatId);
                // #1 In-memory gallery cache: peek() answers instantly (no
                // row query) if this chat is cached and still fresh; only
                // on a miss do we pay for the real row fetch + flatten.
                com.callx.app.utils.ChatMediaGalleryBuilder.Result res =
                        com.callx.app.utils.ChatMediaGalleryBuilder.peek(
                                chatId, freshness, tappedMessageId, tappedSubIndex);
                if (res == null) {
                    java.util.List<com.callx.app.db.ChatMediaRow> rows = dao.getChatMediaRows(chatId);
                    res = com.callx.app.utils.ChatMediaGalleryBuilder.resolve(
                            chatId, rows, freshness, tappedMessageId, tappedSubIndex);
                }
                // #2 Windowed loading: only ±WINDOW_RADIUS items go through
                // the Intent, not the whole (possibly huge) chat gallery —
                // MediaViewerActivity pulls further windows from the same
                // cache as the user swipes toward either edge.
                win = com.callx.app.utils.ChatMediaGalleryBuilder.window(res);
                // PERF: start fetching the tapped photo NOW so the download overlaps the
                // viewer's open animation instead of starting after the viewer is up.
                if (win != null && win.localStartIndex >= 0 && win.localStartIndex < win.items.size()) {
                    prewarmTappedImage(ctx, win.items.get(win.localStartIndex));
                }
            } catch (Exception e) {
                win = null;
            }
            final com.callx.app.utils.ChatMediaGalleryBuilder.Window finalWin = win;
            ((android.app.Activity) ctx).runOnUiThread(() -> {
                if (finalWin == null || finalWin.localStartIndex < 0 || finalWin.items.size() <= 1) {
                    // Query failed, this media hasn't synced into Room yet,
                    // or it's the only media item in the chat — single-item
                    // viewer is correct either way.
                    openSingleOrGroup.run();
                    return;
                }
                android.content.Intent i2 = new android.content.Intent()
                        .setClassName(ctx.getPackageName(),
                                "com.callx.app.activities.MediaViewerActivity");
                // #5 Serialization skip: hand the actual in-memory list
                // across via GalleryIntentHolder instead of JSON-encoding
                // it into a Binder-limited Intent extra — same process,
                // so no serialize/deserialize round-trip and zero
                // TransactionTooLargeException risk regardless of window
                // size. Plain-string fallback extras (url/thumbUrl/type)
                // still ride the Intent as normal so a stale/missed
                // token (e.g. process death between put() and onCreate())
                // degrades to the single-image view instead of a blank
                // screen — see GalleryIntentHolder's class doc.
                int galleryToken = com.callx.app.utils.GalleryIntentHolder.put(finalWin.items);
                i2.putExtra("galleryItemsToken", galleryToken);
                i2.putExtra("startIndex", finalWin.localStartIndex);
                i2.putExtra("url",      fallbackUrl);
                i2.putExtra("thumbUrl", fallbackThumb);
                i2.putExtra("type",     mediaType);
                // Lets MediaViewerActivity grow the window (from the same
                // in-memory cache, no extra DB hit) as the user nears
                // either edge — see ChatMediaGalleryBuilder#slice.
                i2.putExtra("galleryChatId", chatId);
                i2.putExtra("galleryWindowStart", finalWin.windowStartGlobal);
                i2.putExtra("galleryTotalCount", finalWin.totalCount);
                attachCommonExtras.accept(i2);
                ctx.startActivity(i2);
            });
        });
    }

    // ── WhatsApp-style image action bottom sheet ──────────────────
    private void showImageActionSheet(Context ctx, Message m, String fullUrl, String thumbForViewer) {
        showImageActionSheet(ctx, m, fullUrl, thumbForViewer, null);
    }

    // srcRect — this bubble's on-screen image rect at tap time, threaded
    // through to MediaViewerActivity's "View"/"Edit" intents so it can
    // open/close with the Telegram-style shrink-into-thumbnail animation
    // (see MediaViewerSourceRect). Null is a safe no-op — falls back to
    // the plain fade/translate close.
    private void showImageActionSheet(Context ctx, Message m, String fullUrl, String thumbForViewer,
                                       @Nullable android.graphics.Rect srcRect) {
        showMediaActionSheet(ctx, m, fullUrl, thumbForViewer, "image", null, null, -1, srcRect);
    }

    /**
     * WhatsApp-style media action sheet — View / Edit / Save / Share / Forward /
     * Star / Delete. Originally image-only (see showImageActionSheet above,
     * kept as a thin "image" wrapper for the legacy call site); now shared
     * with single-video bubbles too so a 1:1 video tap gets the exact same
     * advanced-action menu a 1:1 image tap has always had, instead of just
     * jumping straight into the player with no other options reachable
     * except the long-press sheet (Reply/Copy/Star/Pin/Forward/Delete, no
     * View/Edit/Save there).
     *
     * @param mediaType   "image" or "video" — drives the MediaViewerActivity
     *                    "type" extra, MediaSaveHelper's save-as target
     *                    (Pictures/CallX vs Movies/CallX, correct MIME type),
     *                    and whether autoEdit routes into an image or video
     *                    edit session. MediaEditActivity already fully
     *                    supports video (see MediaViewerActivity's Edit
     *                    handler), so Edit stays available for both types —
     *                    no feature gap to work around there.
     * @param localPathHint local on-device path/URI for the media, if
     *                    already known by the caller (sender's own file, or
     *                    an already-downloaded receiver copy) — passed
     *                    straight through as MediaViewerActivity's
     *                    "localPath" extra for the "View" action so it opens
     *                    from disk at full quality instead of re-fetching
     *                    the remote URL. Falls back to m.mediaLocalPath when
     *                    null, same as the original image-only behavior.
     */
    private void showMediaActionSheet(Context ctx, Message m, String fullUrl, String thumbForViewer,
                                       String mediaType, @Nullable String localPathHint) {
        showMediaActionSheet(ctx, m, fullUrl, thumbForViewer, mediaType, localPathHint, null, -1, null);
    }

    private void showMediaActionSheet(Context ctx, Message m, String fullUrl, String thumbForViewer,
                                       String mediaType, @Nullable String localPathHint,
                                       @Nullable String mediaItemsJson, int startIndex) {
        showMediaActionSheet(ctx, m, fullUrl, thumbForViewer, mediaType, localPathHint,
                mediaItemsJson, startIndex, null);
    }

    /**
     * Group-aware overload — same sheet, same seven actions, used for a tap
     * on one cell inside a multi-media grid (bindMediaGroup) so grouped
     * photos/videos get the exact same View/Play·Edit·Save·Share·Forward·
     * Star·Delete menu a single image/video bubble already has, instead of
     * jumping straight into the swipeable gallery with no shortcut menu at
     * all (the gallery's own toolbar has equivalent buttons once you're
     * inside it — see MediaViewerActivity's btnEdit/btnShare/btnSave/
     * btnMoreOptions/select-mode row — but there was no entry point to any
     * of that without first swiping to the right item and hunting the
     * overflow menu).
     *
     * @param mediaItemsJson pre-serialized {@link com.callx.app.utils.MediaItemsJsonUtil}
     *                       payload for the whole group, or null for a
     *                       non-grouped single image/video. When present,
     *                       "View"/"Play" opens the full swipeable gallery
     *                       (same as the old direct-tap behavior) instead of
     *                       a single-item viewer, starting at startIndex —
     *                       Edit/Save/Share still act on just this one cell.
     * @param startIndex     index of the tapped cell within mediaItemsJson;
     *                       ignored when mediaItemsJson is null.
     */
    private void showMediaActionSheet(Context ctx, Message m, String fullUrl, String thumbForViewer,
                                       String mediaType, @Nullable String localPathHint,
                                       @Nullable String mediaItemsJson, int startIndex,
                                       @Nullable android.graphics.Rect srcRect) {
        // REMOVED (WhatsApp-style direct open): this used to build a
        // BottomSheetDialog with View/Edit/Save/Share/Forward/Star/Delete
        // and make the user pick "View"/"Play" before the viewer actually
        // opened. Tapping media now opens MediaViewerActivity straight
        // away — View/Edit/Save/Share are already top-bar icons there, and
        // Forward/Star/Delete (the three actions that only existed in this
        // sheet) now live inside MediaViewerActivity's own "more options"
        // (ℹ) menu — see MediaViewerActivity#showMoreOptionsMenu().
        final String sheetMessageId = (m.messageId != null && !m.messageId.isEmpty()) ? m.messageId : m.id;
        boolean isOwnMsg = currentUid != null && currentUid.equals(m.senderId);

        // Media E2E — a Media-E2E image/video's fullUrl is CIPHERTEXT
        // (resource_type=raw); derive the full-res subkey the same way the
        // old sheet's View/Save actions did so the viewer can decrypt it.
        final byte[] sheetMediaKey = (!isOwnMsg && m.mediaKeyEnc != null)
                ? com.callx.app.utils.MediaE2ECrypto.decryptKeyOnly(ctx, m.mediaKeyEnc,
                        m.senderId, sheetMessageId)
                : null;
        final String sheetMediaKeyB64 = (sheetMediaKey != null)
                ? android.util.Base64.encodeToString(sheetMediaKey, android.util.Base64.NO_WRAP)
                : null;

        final String localPath = localPathHint != null ? localPathHint : m.mediaLocalPath;

        // Feature: Voice Caption on Photo — thread the attached voice note
        // through to MediaViewerActivity too (mediaItemsJson != null means
        // this tap opens the grouped gallery instead, which has its own
        // per-page message lookup — see GalleryPagerAdapter — so the voice
        // badge there is out of scope for this single-item path).
        final boolean hasVoiceCaption = mediaItemsJson == null && "image".equals(mediaType)
                && m.voiceUrl != null && !m.voiceUrl.isEmpty();
        String voiceUrlForViewer = null, voiceDurationTextForViewer = null, voiceKeyB64ForViewer = null;
        if (hasVoiceCaption) {
            voiceUrlForViewer = m.voiceUrl;
            voiceDurationTextForViewer = formatVoiceDuration(m.voiceDuration != null ? m.voiceDuration : 0L);
            // BUG FIX: same collision as toggleAudio() above — must use the
            // voice-specific cache-key variant, not the plain decryptKeyOnly
            // that the photo's own mediaKeyEnc (sheetMediaKey, above) uses.
            byte[] sheetVoiceKey = (!isOwnMsg && m.voiceKeyEnc != null)
                    ? com.callx.app.utils.MediaE2ECrypto.decryptVoiceCaptionKeyOnly(ctx, m.voiceKeyEnc,
                            m.senderId, sheetMessageId)
                    : null;
            voiceKeyB64ForViewer = (sheetVoiceKey != null)
                    ? android.util.Base64.encodeToString(sheetVoiceKey, android.util.Base64.NO_WRAP)
                    : null;
        }
        openChatMediaViewer(ctx, chatId, sheetMessageId, startIndex,
                fullUrl, thumbForViewer, mediaType, mediaItemsJson,
                localPath, sheetMediaKeyB64, srcRect, isOwnMsg,
                voiceUrlForViewer, voiceDurationTextForViewer, voiceKeyB64ForViewer);
    }


    private int dp(Context ctx, int value) {
        return (int)(value * ctx.getResources().getDisplayMetrics().density);
    }

    /** Pulls a reused View out of its previous parent (if any) so it can be
     *  re-added to a new wrapper — a View can only ever have one parent, and
     *  cachedEmojiBar/cachedEmojiGrid are now reused across dialog opens
     *  instead of being recreated each time. */
    private void detachFromParent(android.view.View v) {
        android.view.ViewParent p = v.getParent();
        if (p instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) p).removeView(v);
        }
    }

    private android.graphics.drawable.Drawable getRippleDrawable(Context ctx) {
        android.graphics.drawable.ColorDrawable content =
                new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT);
        android.content.res.ColorStateList rippleColor =
                android.content.res.ColorStateList.valueOf(
                        android.graphics.Color.parseColor("#33FFFFFF"));
        return new android.graphics.drawable.RippleDrawable(rippleColor, content, null);
    }

    private void showActionBottomSheet(Context ctx, Message m) {
        if (actionListener == null) return;

        // ── Step 1: Build emoji reaction row ──────────────────────────
        // PERF ADV: was 7 TextViews + 7 RippleDrawables + 2 LinearLayouts
        // rebuilt from scratch on EVERY long-press (measure+layout on the
        // main thread right as the chat list is settling from the touch).
        // Now a single custom View that paints everything in one onDraw()
        // pass — see ReactionQuickBarCanvasView for the full rationale.
        // PERF ADV 2: that single View is now built once and reused across
        // every long-press too, instead of `new`-ing a fresh instance (with
        // fresh Paint/RectF fields) each time — detachFromParent() below
        // pulls it out of whichever previous dialog's wrapper still holds
        // it before this call re-parents it.
        if (cachedEmojiBar == null) cachedEmojiBar = new com.callx.app.conversation.canvas.ReactionQuickBarCanvasView(ctx);
        com.callx.app.conversation.canvas.ReactionQuickBarCanvasView emojiBar = cachedEmojiBar;
        detachFromParent(emojiBar);
        String alreadyReacted = currentUid != null && m.reactions != null
                ? m.reactions.get(currentUid) : null;
        emojiBar.bind(alreadyReacted);

        // Wrap in a container so AlertDialog can host it as a custom title
        android.widget.LinearLayout wrapper = new android.widget.LinearLayout(ctx);
        wrapper.setOrientation(android.widget.LinearLayout.VERTICAL);
        wrapper.setGravity(android.view.Gravity.CENTER);
        int vPad = (int)(12 * ctx.getResources().getDisplayMetrics().density);
        wrapper.setPadding(0, vPad, 0, vPad);
        wrapper.addView(emojiBar);

        // Keep a dialog reference so emoji tap can dismiss it
        final android.app.AlertDialog[] holder = new android.app.AlertDialog[1];

        emojiBar.setListener(new com.callx.app.conversation.canvas.ReactionQuickBarCanvasView.OnEmojiPickListener() {
            @Override public void onEmojiPicked(String emoji) {
                actionListener.onReact(m, emoji);
                if (holder[0] != null) holder[0].dismiss();
            }
            @Override public void onMoreTapped() {
                if (holder[0] != null) holder[0].dismiss();
                showFullEmojiPicker(ctx, m);
            }
        });

        // ── Step 2: Build action items list ───────────────────────────
        boolean isOwnMsg     = currentUid != null && currentUid.equals(m.senderId);
        boolean isTextMsg    = m.text != null && !m.text.trim().isEmpty()
                               && (m.type == null || "text".equals(m.type));
        boolean canEdit      = isOwnMsg && isTextMsg && replyEnabled;
        boolean isStarred    = Boolean.TRUE.equals(m.starred);

        boolean isPinned = Boolean.TRUE.equals(m.pinned);
        boolean isPoll   = "poll".equals(m.type);
        boolean isPollClosed = Boolean.TRUE.equals(m.pollClosed);
        boolean hasEditHistory = Boolean.TRUE.equals(m.edited);

        // Feature 2: check if this message is currently saved in global bookmarks
        boolean isSaved = false;
        if (m.id != null) {
            try {
                isSaved = com.callx.app.db.AppDatabase.getInstance(ctx)
                        .savedMessageDao().isSaved(m.id) > 0;
            } catch (Exception ignored) {}
        }

        java.util.List<String> optList = new java.util.ArrayList<>();
        if (replyEnabled) optList.add("Reply");
        optList.add("Copy");
        if (isTextMsg) optList.add("Translate");
        optList.add(isStarred ? "Unstar" : "Star");
        optList.add(isSaved  ? "Unsave" : "Save");    // Feature 2
        optList.add(isPinned ? "Unpin" : "Pin");
        optList.add("Forward");
        if (canEdit) optList.add("Edit");
        if (hasEditHistory) optList.add("Edit history");
        if (isPoll && isOwnMsg) optList.add(isPollClosed ? "Reopen Poll" : "Close Poll");
        optList.add("Delete");
        String[] options = optList.toArray(new String[0]);

        android.app.AlertDialog.Builder builder =
                new android.app.AlertDialog.Builder(ctx)
                    .setCustomTitle(wrapper)
                    .setItems(options, (d, which) -> {
                        String choice = options[which];
                        switch (choice) {
                            case "Reply":   actionListener.onReply(m);   break;
                            case "Copy":    actionListener.onCopy(m);    break;
                            case "Translate": actionListener.onTranslate(m); break;
                            case "Star":    // fall-through
                            case "Unstar":  actionListener.onStar(m);    break;
                            case "Save":    actionListener.onSaveMessage(m, true);  break;  // Feature 2
                            case "Unsave":  actionListener.onSaveMessage(m, false); break;  // Feature 2
                            case "Pin":     // fall-through
                            case "Unpin":   actionListener.onPin(m);     break;
                            case "Forward": actionListener.onForward(m); break;
                            case "Edit":    actionListener.onEdit(m);    break;
                            case "Edit history": actionListener.onShowEditHistory(m); break;
                            case "Close Poll":  // fall-through
                            case "Reopen Poll": actionListener.onPollToggleClose(m); break;
                            case "Delete":  actionListener.onDelete(m);  break;
                        }
                    });
        android.app.AlertDialog dlgLongPress = builder.create();
        com.callx.app.utils.AlertDialogStyler.showRounded(dlgLongPress);
        holder[0] = dlgLongPress;
    }

    // FIX [P3-3]: Full emoji picker — 8-column scrollable grid of common emojis
    // PERF ADV: was GridView + ArrayAdapter(android.R.layout.simple_list_item_1)
    // — ~24-32 concurrent TextView inflate+bind passes the instant the dialog
    // opened, on the main thread, right as the RecyclerView (which the
    // long-press interrupted) is settling. Now ReactionGridCanvasView draws
    // all 80 emojis in one onDraw() pass with zero child-View inflation;
    // wrapped in a plain ScrollView (cheap: one child, no recycler
    // machinery) so the scrollable-grid UX is unchanged.
    private void showFullEmojiPicker(Context ctx, Message m) {
        if (actionListener == null) return;

        // PERF ADV 2: reused across opens, same as the quick-react bar above
        // — detachFromParent() pulls it out of whichever previous
        // ScrollView still holds it.
        if (cachedEmojiGrid == null) cachedEmojiGrid = new com.callx.app.conversation.canvas.ReactionGridCanvasView(ctx);
        com.callx.app.conversation.canvas.ReactionGridCanvasView grid = cachedEmojiGrid;
        detachFromParent(grid);

        android.widget.ScrollView scrollHost = new android.widget.ScrollView(ctx);
        int pad = (int) (12 * ctx.getResources().getDisplayMetrics().density);
        scrollHost.setPadding(pad, pad, pad, pad);
        scrollHost.addView(grid, new android.widget.ScrollView.LayoutParams(
                android.widget.ScrollView.LayoutParams.MATCH_PARENT,
                android.widget.ScrollView.LayoutParams.WRAP_CONTENT));

        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(ctx)
                .setTitle("Pick an emoji")
                .setView(scrollHost)
                .create();

        grid.setListener(emoji -> {
            actionListener.onReact(m, emoji);
            dialog.dismiss();
        });

        com.callx.app.utils.AlertDialogStyler.showRounded(dialog,
                com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  ViewStub inflation helpers — one-time inflate + child ref caching.
    //  Each method is a no-op after first call (h.flVideo != null, etc.).
    // ══════════════════════════════════════════════════════════════════════════

    private void ensureVideoInflated(@NonNull VH h) {
        if (h.flVideo != null || h.stubVideo == null) return;
        h.stubVideo.inflate(); h.stubVideo = null;
        h.flVideo      = h.itemView.findViewById(R.id.fl_video);
        h.ivVideoThumb = h.itemView.findViewById(R.id.iv_video_thumb);
        h.tvDuration   = h.itemView.findViewById(R.id.tv_duration);
    }

    private void ensureAudioInflated(@NonNull VH h, Context ctx, boolean sent) {
        if (h.llAudio != null || h.stubAudio == null) return;
        h.stubAudio.inflate(); h.stubAudio = null;
        h.llAudio        = h.itemView.findViewById(R.id.ll_audio);
        h.btnPlayPause   = h.itemView.findViewById(R.id.btn_play_pause);
        h.seekAudio      = h.itemView.findViewById(R.id.seek_audio);
        h.tvAudioDur     = h.itemView.findViewById(R.id.tv_audio_dur);
        h.btnAudioSpeed  = h.itemView.findViewById(R.id.btn_audio_speed); // Feature 4
        if (h.tvAudioDur != null) {
            try {
                int color = ctx.getResources().getColor(
                        sent ? R.color.bubble_sent_text : R.color.bubble_received_text);
                h.tvAudioDur.setTextColor(color);
            } catch (Exception ignored) {}
        }
    }

    private void ensureFileInflated(@NonNull VH h, Context ctx, boolean sent) {
        if (h.llFile != null || h.stubFile == null) return;
        h.stubFile.inflate(); h.stubFile = null;
        h.llFile      = h.itemView.findViewById(R.id.ll_file);
        h.tvFileName  = h.itemView.findViewById(R.id.tv_file_name);
        h.btnDownload = h.itemView.findViewById(R.id.btn_download);
    }

    private void ensurePollInflated(@NonNull VH h) {
        if (h.llPoll != null || h.stubPoll == null) return;
        h.stubPoll.inflate(); h.stubPoll = null;
        h.llPoll            = h.itemView.findViewById(R.id.ll_poll);
        h.llPollOptions     = h.itemView.findViewById(R.id.ll_poll_options);
        h.tvPollQuestion    = h.itemView.findViewById(R.id.tv_poll_question);
        h.tvPollTotalVotes  = h.itemView.findViewById(R.id.tv_poll_total_votes);
        h.tvPollStatusBadge = h.itemView.findViewById(R.id.tv_poll_status_badge);
        h.tvPollSubtitle    = h.itemView.findViewById(R.id.tv_poll_subtitle);
        h.ivPollIcon        = h.itemView.findViewById(R.id.iv_poll_icon);
    }

    private void ensureLinkPreviewInflated(@NonNull VH h, boolean sent) {
        if (h.llLinkPreview != null || h.stubLinkPreview == null) return;
        h.stubLinkPreview.inflate(); h.stubLinkPreview = null;
        h.llLinkPreview = h.itemView.findViewById(R.id.ll_link_preview);
        h.tvLinkTitle   = h.itemView.findViewById(R.id.tv_link_title);
        h.tvLinkDomain  = h.itemView.findViewById(R.id.tv_link_domain);
        h.ivLinkThumb   = h.itemView.findViewById(R.id.iv_link_thumb);
    }

    /**
     * PAYLOAD_POLL fast path — re-renders only the poll vote bars / percentages
     * inside an already-bound canvas or legacy poll bubble without touching
     * text, media, Glide loads, Linkify, or any other part of the bind.
     *
     * Canvas path: delegates to cv.bindPoll() which re-measures and invalidates
     * only the poll card section.  Legacy ViewStub path: re-calls bindPoll()
     * which updates the existing inflated option rows in place.
     */
    private void bindPollOnly(@NonNull VH h, @NonNull Message m) {
        if (!"poll".equals(m.type)) return;
        boolean sent = m.senderId != null && m.senderId.equals(currentUid);
        if (h.canvasView != null) {
            // Reconstruct full poll parameters — same logic as the isPoll branch
            // in bindCanvasMessage() but only called for vote-count changes, so
            // text/media/Glide paths are never touched.
            java.util.List<String> opts = m.pollOptions != null
                    ? m.pollOptions : java.util.Collections.emptyList();
            java.util.Map<String, java.util.List<Integer>> votesMap = m.pollVotes != null
                    ? m.pollVotes : java.util.Collections.emptyMap();
            int n = opts.size();
            // PERF: WhatsApp-level zero-alloc for the live vote-count path —
            // reuse this holder's scratch buffers when the option count
            // hasn't changed (the overwhelming common case: a vote arriving
            // never changes how many options a poll has), only grow them
            // when it actually has. See countVotes(...,out) overload.
            if (h.pollCountsScratch == null || h.pollCountsScratch.length != n) {
                h.pollCountsScratch = new int[n];
            }
            if (h.pollMyVoteScratch == null || h.pollMyVoteScratch.length != n) {
                h.pollMyVoteScratch = new boolean[n];
            } else {
                java.util.Arrays.fill(h.pollMyVoteScratch, false);
            }
            int[] counts = pollCounts(m, votesMap, n, h.pollCountsScratch, true); // live vote: map may be mutated in place
            int total    = com.callx.app.utils.PollJsonUtil.totalVotes(votesMap);
            boolean[] myVote = h.pollMyVoteScratch;
            if (currentUid != null) {
                java.util.List<Integer> mine = votesMap.get(currentUid);
                if (mine != null) {
                    for (int idx : mine) {
                        if (idx >= 0 && idx < myVote.length) myVote[idx] = true;
                    }
                }
            }
            final boolean editedRow = Boolean.TRUE.equals(m.edited);
            String timeStr = (m.timestamp != null && m.timestamp > 0)
                    ? (editedRow ? formatTimeEdited(m.timestamp) : formatTime(m.timestamp)) : "";
            if (editedRow && timeStr.isEmpty()) timeStr = EDITED_SUFFIX;
            boolean isRead      = "read".equals(m.status);
            boolean isDelivered = isRead || "delivered".equals(m.status);
            h.canvasView.bindPoll(
                    m.pollQuestion, opts, counts, myVote, total,
                    Boolean.TRUE.equals(m.pollClosed),
                    Boolean.TRUE.equals(m.pollMultiChoice),
                    sent, timeStr, isRead, isDelivered,
                    com.callx.app.conversation.canvas.PollLayoutSet.of(m));   // v989
            bindPollVoters(h.canvasView, m, h.itemView.getContext(), true); // live-vote path: force recompute
            return;
        }
        // Legacy non-canvas path — defer to the full poll bind helper.
        bindPoll(h, m, sent);
    }

    /**
     * PAYLOAD_EDITED fast path — updates only the "✏️ edited" suffix on the
     * footer timestamp view.  No text re-layout, no Glide, no full rebind.
     *
     * Canvas path: calls cv.setEdited() which only flips a flag and triggers
     * an invalidate (no measure).  Legacy path: appends/strips the suffix on
     * tv_time.
     */
    /**
     * v877: upload of a SENT image/video finished (mediaUrl appeared). The only visible change is the
     * upload gate going away — a live-layer update on a captionless bubble (no cached-node re-record),
     * instead of a full rebind. Idempotent: clearMediaDownloadGate() returns early when already clear.
     */
    private void bindMediaReadyOnly(@NonNull VH h, @NonNull Message m) {
        if (h.canvasView == null) return;
        if (currentUid == null || !currentUid.equals(m.senderId)) return;
        if (m.mediaUrl == null || m.mediaUrl.isEmpty() || "failed".equals(m.status)) return;
        if (!"video".equals(m.type) && !"image".equals(m.type)) return;
        h.canvasView.clearMediaDownloadGate();
    }

    /**
     * FLAG_TEXT fast path: re-binds ONLY what a text change can affect on a
     * plain canvas text bubble — body text (+ its cached layout), footer time/
     * "edited" label, search highlight, read-more state, quick-forward chip and
     * link preview. Skips avatar, reply decor, reactions, seen-by strip, Glide
     * and every other section of the full bind. Layout/spans come from the
     * static caches pre-warmed off-thread, so this is one measure + one record.
     *
     * @return true if handled on the fast path; false if it fell back to a
     *         full bind (holder has no canvas view / message isn't plain text)
     */
    private boolean bindTextOnly(@NonNull VH h, @NonNull Message m, int position) {
        final long t0 = System.nanoTime();
        android.os.Trace.beginSection("Msg#bindTextOnly");
        try {
            return bindTextOnlyInner(h, m, position);
        } finally {
            android.os.Trace.endSection();
            com.callx.app.debug.OpenPerfLog.acc("adapter.bind(textOnly)", System.nanoTime() - t0);
        }
    }

    private boolean bindTextOnlyInner(@NonNull VH h, @NonNull Message m, int position) {
        final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
        if (cv == null || !isPlainTextBody(m)) {
            onBindViewHolder(h, position);
            return false;
        }
        h.boundMessage = m;
        indexMessagePosition(position, m);
        final boolean sent = currentUid != null && currentUid.equals(m.senderId);
        final boolean isRead = "read".equals(m.status);
        final boolean isDelivered = isRead || "delivered".equals(m.status);
        final boolean edited = Boolean.TRUE.equals(m.edited);
        String timeStr = (m.timestamp != null && m.timestamp > 0)
                ? (edited ? formatTimeEdited(m.timestamp) : formatTime(m.timestamp)) : "";
        if (edited && timeStr.isEmpty()) timeStr = EDITED_SUFFIX;
        String canvasText = m.text != null ? m.text : "";
        if (com.callx.app.utils.SpoilerTextHelper.hasSpoiler(canvasText)) {
            canvasText = com.callx.app.utils.SpoilerTextHelper.stripMarkers(canvasText);
        }
        // bind() first, setEdited() second: bind() already bakes the suffix
        // into the footer text, so setEdited(true) afterwards only flips the
        // tap-target flag (no second size change / relayout request).
        cv.bind(canvasText, timeStr, sent, isRead, isDelivered);
        cv.setEdited(edited);
        cv.setDeletedStyle(false);
        cv.setSearchHighlight(activeSearchQuery);
        wireCaptionReadMore(h, cv, m.messageId);
        cv.setQuickForwardVisible(textHasUrl(m));
        bindCanvasTextLinkPreview(h, cv, h.itemView.getContext(), m);
        return true;
    }

    private void bindEditedOnly(@NonNull VH h, @NonNull Message m) {
        boolean isEdited = Boolean.TRUE.equals(m.edited);
        if (h.canvasView != null) {
            h.canvasView.setEdited(isEdited);
            return;
        }
        if (h.tvTime == null) return;
        long ts = m.timestamp != null ? m.timestamp : 0;
        String base = ts > 0 ? formatTime(ts) : "";
        h.tvTime.setText(isEdited ? (ts > 0 ? formatTimeEdited(ts) : EDITED_SUFFIX) : base);
    }

    /**
     * PERF fast path for PAYLOAD_SEARCH: repaints just the search
     * highlight, skipping the full bindMessage()/bindCanvasMessage() bind
     * (Glide reload, Linkify, footer, canvas re-measure, etc.) entirely.
     *
     * Canvas-rendered bubbles (the common case — see isCanvasEligible(),
     * "text" type is always canvas-eligible) just get a cheap
     * setSearchHighlight() call, which itself no-ops unless the query
     * actually changed and otherwise only invalidate()s — no re-layout.
     *
     * The legacy TextView path (item_message_sent/received.xml, used for
     * message types Canvas doesn't fully model yet) rebuilds its
     * BackgroundColorSpan overlay directly on the TextView's current
     * Spannable — reusing whatever mention/link spans a prior full bind
     * already applied — rather than rebuilding from scratch.
     */
    private void bindSearchHighlightOnly(@NonNull VH h, @NonNull Message m) {
        if (h.canvasView != null) {
            h.canvasView.setSearchHighlight(activeSearchQuery);
            return;
        }
        if (h.tvMessage == null) return;
        CharSequence current = h.tvMessage.getText();
        if (!(current instanceof android.text.Spannable)) return;
        android.text.Spannable sp = (android.text.Spannable) current;
        // Strip only our own old highlight spans, leaving mention/link
        // spans from the last full bind untouched.
        for (android.text.style.BackgroundColorSpan old :
                sp.getSpans(0, sp.length(), android.text.style.BackgroundColorSpan.class)) {
            sp.removeSpan(old);
        }
        if (activeSearchQuery != null && !activeSearchQuery.isEmpty()) {
            String lq = activeSearchQuery.toLowerCase(java.util.Locale.getDefault());
            String lt = sp.toString().toLowerCase(java.util.Locale.getDefault());
            int si = 0;
            while ((si = lt.indexOf(lq, si)) != -1) {
                int se = si + lq.length();
                sp.setSpan(new android.text.style.BackgroundColorSpan(0xFFFFEB3B),
                        si, se, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                si = se;
            }
        }
        h.tvMessage.invalidate();
    }

    @Override
    public void onViewRecycled(@NonNull VH holder) {
        super.onViewRecycled(holder);
        if (playingVH == holder) playingVH = null;   // v1347: the playing clip keeps going; the recycled row just stops being its bubble
        
        // FIX #3: Clear ALL ImageViews on recycle — not just ivImage.
        // Missing clears on ivReplyThumb/ivLinkThumb/ivVideoThumb/ivStatusSeenThumb/ivReelSeenThumb
        // caused Glide memory leaks and stale image flicker on fast scrolling.
        Context ctx = holder.itemView.getContext();
        if (holder.ivImage           != null) glide(ctx).clear(holder.ivImage);
        if (holder.ivReplyThumb      != null) glide(ctx).clear(holder.ivReplyThumb);
        if (holder.ivLinkThumb       != null) glide(ctx).clear(holder.ivLinkThumb);
        if (holder.ivVideoThumb      != null) glide(ctx).clear(holder.ivVideoThumb);
        if (holder.ivStatusSeenThumb != null) glide(ctx).clear(holder.ivStatusSeenThumb);
        if (holder.ivReelSeenThumb   != null) glide(ctx).clear(holder.ivReelSeenThumb);
        holder.cancelReusableBitmapTargets(glide(ctx));
        if (holder.imageBindTarget != null) glide(ctx).clear(holder.imageBindTarget);
        // PERF ADV #2: cancel any in-flight link-preview thumbnail
        // network+decode the instant this holder is recycled, instead of
        // letting it run to completion for an off-screen row (previously
        // only guarded by a tag check on arrival — the work itself kept
        // running). Safe no-op if no link-preview load was ever fired for
        // this holder (linkPreviewTarget stays null until first use).
        if (holder.linkPreviewTarget != null) glide(ctx).clear(holder.linkPreviewTarget);
        // Same staleness-guard idea as bindCanvasMessage()'s Glide
        // CustomTarget calls — invalidate any in-flight canvas image/reply-
        // thumb load the instant this holder is recycled.
        holder.canvasBindToken++;
        if (holder.audioAutoDlRunnable != null) holder.itemView.removeCallbacks(holder.audioAutoDlRunnable);   // v1256
        if (holder.fileAutoDlRunnable != null) { holder.itemView.removeCallbacks(holder.fileAutoDlRunnable); holder.fileAdlUrl = null; holder.fileAdlMsg = null; }   // v1294
        // v821: cancel this row's pending chat-avatar load (see loadChatAvatar).
        cancelChatAvatarLoad(holder);
        // v426 PERF: this row was scrolled away — if its auto-download is
        // still WAITING in the queue (not started), drop it so a fast fling
        // through 100 photos doesn't queue 100 downloads for rows nobody is
        // looking at. Neither onReady nor onError fires for a dropped job, so
        // clear the "downloading" marker here or a later rebind would show a
        // spinner with nothing behind it. A download that already started
        // keeps running (its result still warms the cache).
        if (holder.autoDlUrl != null) {
            final String dropUrl = holder.autoDlUrl;
            holder.autoDlUrl = null;
            if (MediaDownloadQueue.cancelPending(dropUrl)) { downloadingMediaUrls.remove(dropUrl); com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_ADL_DROP_REC); }
        }
        // v59: reset GIF and file bubble state so a recycled holder can't
        // bleed stale badge/icon/progress into the next item it's bound to.
        if (holder.canvasView != null) {
            holder.canvasView.resetGif();
            holder.canvasView.resetSticker();
            holder.canvasView.clearFileBubble();
            holder.canvasView.clearRecycledBitmaps();
        }
        // Invalidate the download-overlay binding guard so an in-flight
        // getRemoteSize/getWithProgress callback for the old message
        // can't touch this holder after it's been recycled for a new one.
        if (holder.fl_download_overlay != null) holder.fl_download_overlay.setTag(null);
        // Stop any pending tick updates from the shared manager to prevent leaks on recycled views
        expiryUnregister(holder); // v448
        // Invalidate any in-flight async PrecomputedText work for this
        // holder — it may still be running on TEXT_PRECOMPUTE_EXECUTOR
        // when the holder goes back into the pool. The posted callback
        // checks textBindToken before applying, so bumping it here makes
        // any such result a guaranteed no-op even if it lands while the
        // holder is sitting unused in the pool.
        holder.textBindToken++;
        // PERF ADV: reset hardware layer type on recycle so the view sitting
        // in the RecycledViewPool doesn't keep an allocated GPU texture alive
        // for content that may never be displayed again.  The next bindCanvasMessage()
        // call will set the correct layer type based on the new message's complexity.
        if (holder.canvasView != null) {
            holder.canvasView.setLayerType(android.view.View.LAYER_TYPE_NONE, null);
            holder.canvasView.releaseRenderCaches(); // v826: free display lists on recycle (not on detach)
        }
        // TELEGRAM-STYLE SEND ANIMATION: cancel + snap back any in-flight
        // send-in springs before this holder goes back into the pool — a
        // fast-scroll recycle mid-bounce must never leave the row's
        // transform (or its GPU layer) bleeding onto the next message this
        // holder gets rebound to.
        resetSendAnimState(holder);
    }

    /**
     * v930: a cached (off-screen) holder re-attached after Apply / a theme flip. ONE int compare when it is
     * current; otherwise canvas rows take the cheap refreshBubbleColors() (itself an int compare + repaint),
     * legacy rows fall back to a full bind. Replaces the old +-8 buffer-row refresh on Apply.
     */
    @Override
    public void onViewAttachedToWindow(@NonNull VH holder) {
        super.onViewAttachedToWindow(holder);
        if (playingVH != holder && player != null && playingMid != null && holder.boundMessage != null
                && playingMid.equals(midOf(holder.boundMessage))) {   // v1347: the live bubble is back on screen
            playingVH = holder;
            if (holder.canvasView != null) {
                if (isPlayerPlaying) restoreAudioPlaybackUi(holder.canvasView); else restorePausedAudioUi(holder.canvasView);
            }
        }
        final int ep = com.callx.app.utils.BubbleColorStore.sEpoch;
        final int iep = com.callx.app.utils.BubbleColorStore.sInsetEpoch;
        if (holder.canvasView != null) {
            if (holder.colorEpoch == ep && holder.insetEpoch == iep) return;
            holder.colorEpoch = ep;
            holder.insetEpoch = iep;
            com.callx.app.debug.BubblePerfStats.colorAttachFix();
            holder.canvasView.refreshBubbleColors();
        } else {
            // v1428: non-canvas rows (date / system chips) only care about colour/theme — a gap change is a no-op for them
            if (holder.colorEpoch == ep) return;
            holder.colorEpoch = ep;
            com.callx.app.debug.BubblePerfStats.colorAttachFix();
            final int pos = holder.getBindingAdapterPosition();
            if (pos != RecyclerView.NO_POSITION) onBindViewHolder(holder, pos);
        }
    }

    // PERF: onViewDetachedFromWindow — called when the ViewHolder scrolls off
    // the screen but hasn't been recycled yet. Stop audio playback for this
    // holder so a voice note playing in a bubble that scrolled off-screen stops
    // immediately rather than continuing silently (and tying up the MediaPlayer).
    @Override
    public void onViewDetachedFromWindow(@NonNull VH holder) {
        super.onViewDetachedFromWindow(holder);
        // v1347: scrolling the playing bubble off-screen must NOT stop the clip (it used to release the player here). Only the
        // holder link is dropped, so the tick stops painting into a row that is about to show another message; bind /
        // onViewAttachedToWindow re-link it when the bubble comes back.
        if (playingVH == holder) playingVH = null;
        // Stop any in-progress link-preview load for this row — the URL tag
        // was already used as a stale-result guard in the fetch callback, but
        // clearing it here prevents a VISIBLE slot from showing a loading card
        // for a URL that belongs to a different (now-recycled) message.
        if (holder.llLinkPreview != null) holder.llLinkPreview.setTag(null);
    }

    // ── Disappearing messages — format remaining time ─────────────────────
    private static String formatRemaining(long ms) {
        long secs  = ms / 1000;
        long mins  = secs / 60;
        long hours = mins / 60;
        long days  = hours / 24;
        if (days  > 0) return days  + "d";
        if (hours > 0) return hours + "h";
        if (mins  > 0) return mins  + "m";
        return secs + "s";
    }

    // ──────────────────────────────────────────────────────────────
    // Font Style — always default (typing style system removed)
    private static void applyFontStyle(android.widget.TextView tv, int styleId) {
        tv.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL));
    }

    // ──────────────────────────────────────────────────────────────
    // ViewHolder — covers all view IDs used in both item layouts
    // ──────────────────────────────────────────────────────────────
    /** Fast-path: rebind only the tick icon, called from payload-aware onBind. */
    private void bindStatusTick(@NonNull VH h, @NonNull Message m) {
        boolean sent = currentUid != null && currentUid.equals(m.senderId);
        if (!sent || h.tvStatus == null) {
            if (h.tvStatus != null) h.tvStatus.setVisibility(View.GONE);
            return;
        }
        h.tvStatus.setVisibility(View.VISIBLE);
        String s = m.status == null ? "" : m.status;
        // ULTRA-OPT: same resurrected key-derivation bug as bindMessage()'s
        // twin block above — SecurityManager.get() (singleton), not `new`.
        // This fast-path runs on every live read-receipt broadcast, so the
        // old `new SecurityManager(...)` here was arguably worse than the
        // one in the full-bind path: it re-ran full AES256 key derivation
        // on every single incoming "seen" tick update, not just on bind.
        if (("read".equals(s) || "seen".equals(s))
                && !com.callx.app.utils.SecurityManager.get(h.itemView.getContext()).isReadReceiptsEnabled()) {
            s = "delivered";
        }
        switch (s) {
            case "read":
                h.tvStatus.setText("✓✓");
                h.tvStatus.setTextColor(0xFF4FC3F7);
                h.tvStatus.setOnClickListener(null);
                break;
            case "delivered":
                h.tvStatus.setText("✓✓");
                h.tvStatus.setTextColor(0xAAFFFFFF);
                h.tvStatus.setOnClickListener(null);
                break;
            case "sending":
            case "pending":
            case "uploading":
                // "uploading" = WhatsApp-style local-first media bubble
                // (see ChatMessageSender#insertLocalPendingMedia) — same
                // clock-icon treatment as "sending"; the bubble's own
                // spinner ring shows the real upload progress.
                h.tvStatus.setText("🕐");
                h.tvStatus.setTextColor(0xFFAAAAAA);
                h.tvStatus.setOnClickListener(null);
                break;
            case "failed":
                h.tvStatus.setText("⚠");
                h.tvStatus.setTextColor(0xFFFF5555);
                break;
            default:
                h.tvStatus.setText("✓");
                h.tvStatus.setTextColor(0xAAFFFFFF);
                h.tvStatus.setOnClickListener(null);
                break;
        }
    }

    /**
     * ULTRA-OPT: applies (or clears) the "someone is replying to this
     * message" bubble glow without re-inflating a Drawable on every call.
     * See the ownedReplyTargetDrawable/lastReplyTargetState field doc in VH
     * for the full reasoning. Shared by both bindMessage()'s full path and
     * bindPresenceOnly()'s payload-only fast path so the two can't drift.
     */
    private void applyReplyTargetHighlight(@NonNull VH h, @NonNull View llBubble, boolean isReplyTarget) {
        int state = isReplyTarget ? 1 : 0;
        if (h.lastReplyTargetState == state) return; // already showing the right thing
        h.lastReplyTargetState = state;
        if (isReplyTarget) {
            if (h.ownedReplyTargetDrawable == null) {
                h.ownedReplyTargetDrawable =
                        ContextCompat.getDrawable(llBubble.getContext(), R.drawable.bg_reply_target_highlight);
            }
            llBubble.setForeground(h.ownedReplyTargetDrawable);
        } else {
            llBubble.setForeground(null);
        }
    }

    /** Fast-path: rebind ONLY the three presence-driven views — the
     *  "someone's viewing this" dot, the "someone's playing this" badge,
     *  and the "someone's replying to this" bubble glow. Called from the
     *  payload-aware onBind for PAYLOAD_PRESENCE, so a viewing/typing/
     *  playback broadcast no longer re-runs the whole bindMessage() (no
     *  Glide reload, no Linkify, no new GradientDrawable, no countdown
     *  restart) just to flip a dot. Logic mirrors the equivalent blocks
     *  inside bindMessage() exactly — keep both in sync if either changes. */
    private void bindPresenceOnly(@NonNull VH h, @NonNull Message m) {
        String mid = m.messageId != null ? m.messageId : m.id;

        if (h.canvasView != null) {
            // FEATURE PARITY: canvas-rendered bubbles previously had no
            // equivalent of the legacy h.viewSeenDot/h.tvListeningBadge
            // views below, so a viewing/playing presence broadcast just
            // silently did nothing for them. Wire the same two states onto
            // MessageBubbleCanvasView's own dirty-rect setters (see their
            // doc — presence updates never trigger a relayout).
            boolean viewing = mid != null && currentlyViewedMessageIds.contains(mid);
            h.canvasView.setViewingDot(viewing);

            boolean playing = mid != null && currentlyPlayingMessageIds.contains(mid);
            String badgeLabel = null;
            if (playing) {
                boolean isVideoMsg = "video".equals(m.type);
                badgeLabel = isVideoMsg ? "▶ watching…" : "🎧 listening…";
            }
            h.canvasView.setPlayingBadge(playing, badgeLabel);
            return;
        }

        if (h.viewSeenDot != null) {
            boolean viewing = mid != null && currentlyViewedMessageIds.contains(mid);
            h.viewSeenDot.setVisibility(viewing ? View.VISIBLE : View.GONE);
        }

        if (h.tvListeningBadge != null) {
            boolean playing = mid != null && currentlyPlayingMessageIds.contains(mid);
            if (playing) {
                boolean isVideoMsg = "video".equals(m.type);
                h.tvListeningBadge.setText(isVideoMsg ? "▶ watching…" : "🎧 listening…");
            }
            h.tvListeningBadge.setVisibility(playing ? View.VISIBLE : View.GONE);
        }

        if (h.llBubble != null) {
            boolean isReplyTarget = mid != null && replyTargetMessageIds.contains(mid);
            applyReplyTargetHighlight(h, h.llBubble, isReplyTarget);
        }
    }

    /** WhatsApp-style INSTANT reaction feedback. Previously a tapped emoji
     *  only became visible after the full round trip: Firebase write → Room
     *  mirror write (background thread) → Paging3 PagingSource invalidation
     *  → new page diffed → PAYLOAD_REACTIONS detected → rebind. That chain
     *  is correct for persistence/sync but is never instant — on a slow
     *  connection or a busy IO executor it could take a very visible beat.
     *  This mutates the already-bound Message object directly and rebinds
     *  right away, so the emoji appears the moment the user taps it. The
     *  Firebase + Room writes still happen (see ChatReactionController) to
     *  keep the reaction persisted and synced to the other device; when
     *  that round trip completes it diffs against what's already showing
     *  and is a no-op. */
    public void applyLocalReaction(String messageId, String uid, String emoji, boolean removing) {
        if (messageId == null || uid == null) return;
        int position = findMessagePositionById(messageId);
        if (position == RecyclerView.NO_POSITION) return;
        Message m = getItem(position);
        if (m == null) return;
        if (m.reactions == null) m.reactions = new java.util.LinkedHashMap<>();
        if (removing) {
            m.reactions.remove(uid);
        } else {
            m.reactions.put(uid, emoji);
        }
        m.cachedReactionBound = null; // v444: in-place mutation → drop the memoized badge/strip
        notifyItemChanged(position, PAYLOAD_REACTIONS);
    }

    /** Instant optimistic poll update: swaps in the new votes map on the already-bound Message and
     *  rebinds only the poll bars (PAYLOAD_POLL), so a tap shows immediately, even offline.
     *  Firebase/Room sync later diffs against this and is a no-op. Main thread. */
    public void applyLocalPollVotes(String messageId, java.util.Map<String, java.util.List<Integer>> votes) {
        if (messageId == null) return;
        int position = findMessagePositionById(messageId);
        if (position == RecyclerView.NO_POSITION) return;
        Message m = getItem(position);
        if (m == null) return;
        m.pollVotes = votes != null ? votes : new java.util.HashMap<>();
        notifyItemChanged(position, PAYLOAD_POLL);
    }

    /** Fast-path: rebind ONLY the reactions row. Called both from the full
     *  bindMessage() path AND from the payload-aware onBind for
     *  PAYLOAD_REACTIONS (someone tapped/removed an emoji), so a reactions
     *  update no longer re-runs the whole bindMessage() (no Glide reload,
     *  no Linkify, no new GradientDrawable, no countdown restart) just to
     *  refresh a 1-line TextView. */
    private void bindReactionsOnly(@NonNull VH h, @NonNull Message m) {
        if (h.canvasView != null) {
            final ReactionBound rxb = reactionBoundFor(m);
            final String formatted = rxb != null ? rxb.text : null;
            // Canvas path: setReactions()/clearReactions() handles its own
            // requestLayout()+invalidate(), and the tap target is wired
            // via onReactionsClick() in bindCanvasMessage()'s click
            // listener (set once per full bind — no separate listener to
            // reattach here, unlike the legacy llReactions view).
            if (formatted != null) h.canvasView.setReactions(formatted);
            else h.canvasView.clearReactions();
            applyReactionAvatars(h.canvasView, rxb, h.itemView.getContext());
            return;
        }
        String formatted = formatReactions(m.reactions);
        if (h.llReactions == null || h.tvReactions == null) return;
        if (formatted != null) {
            h.tvReactions.setText(formatted);
            h.llReactions.setVisibility(View.VISIBLE);
            h.llReactions.setOnClickListener(v -> {
                if (actionListener != null) actionListener.onReactionTap(m);
            });
        } else {
            h.llReactions.setVisibility(View.GONE);
            h.llReactions.setOnClickListener(null);
        }
    }

    /** Shared emoji-counting/formatting logic for both the legacy
     *  tv_reactions TextView and MessageBubbleCanvasView's reaction badge.
     *  Returns null if there are no reactions to show. */
    @Nullable
    private String formatReactions(@Nullable java.util.Map<String, String> rxMap) {
        if (rxMap == null || rxMap.isEmpty()) return null;
        java.util.LinkedHashMap<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (String emoji : rxMap.values()) {
            counts.put(emoji, counts.containsKey(emoji) ? counts.get(emoji) + 1 : 1);
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
            sb.append(e.getKey());
            if (e.getValue() > 1) sb.append(e.getValue());
            sb.append(" ");
            if (++shown >= 4) break; // max 4 distinct emojis shown
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? null : result;
    }

    /**
     * DiffUtil helper — returns true when the readBy map sizes match.
     * A change in readBy count triggers PAYLOAD_READ_BY so only the
     * "Seen by" strip is redrawn instead of a full rebind.
     */
    // ── Status-reply bubble polish helpers ───────────────────────────────────
    private static final java.util.Set<String> POPPED_REACTIONS = new java.util.HashSet<>();
    /** True the first time this message id is seen — the pop animation plays once per message. */
    private static boolean markPopped(String id) {
        synchronized (POPPED_REACTIONS) {
            if (POPPED_REACTIONS.size() > 64) POPPED_REACTIONS.clear();
            return POPPED_REACTIONS.add(id);
        }
    }

    /** Immutable per-message display data for a status reply/reaction quote box. */
    private static final class StatusReplyUi {
        final String label;
        @Nullable final String key;   // "ownerUid/statusId" (null until owner is known)
        final boolean video;
        StatusReplyUi(String label, @Nullable String key, boolean video) {
            this.label = label; this.key = key; this.video = video;
        }
    }
    private final android.util.LruCache<String, StatusReplyUi> statusUiCache =
            new android.util.LruCache<>(96);

    private StatusReplyUi statusUi(Context ctx, Message m) {
        final String id = m.id;
        if (id != null) {
            StatusReplyUi hit = statusUiCache.get(id);
            if (hit != null) return hit;
        }
        ensureExpiryLoaded(ctx);
        String owner = (currentUid != null && currentUid.equals(m.senderId)) ? partnerUid : currentUid;
        String key = (owner == null || owner.isEmpty() || m.replyToId == null) ? null
                : owner + "/" + m.replyToId.substring("status_".length());
        StatusReplyUi ui = new StatusReplyUi(statusReplyDisplayLabel(ctx, m), key,
                "video".equals(m.replyToType));
        // Only memoize once the owner is resolvable — partnerUid can be set after the first bind.
        if (id != null && key != null) statusUiCache.put(id, ui);
        return ui;
    }

    // ── Expiry knowledge: monotone ("gone stays gone"), persisted so reopening a chat never re-asks ──
    private interface ExpiredCb { void onResult(boolean expired); }
    private static final String EXPIRY_PREFS = "status_reply_expiry";
    private static final long EXPIRED_MARK = -1L;
    private static final long ALIVE_RECHECK_MS = 30L * 60L * 1000L;
    /** Statuses younger than this (since the reply was sent) are assumed live — no lookup. */
    private static final long STATUS_EXPIRY_CHECK_AFTER_MS = 55L * 60L * 1000L;
    private static final int MAX_CONCURRENT_EXPIRY_LOOKUPS = 6;
    private static final int MAX_EXPIRY_ENTRIES = 400;
    /** statusKey -> EXPIRED_MARK, or the epoch-ms of the last "still alive" check. */
    private static final java.util.Map<String, Long> STATUS_EXPIRY =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> STATUS_EXPIRY_PENDING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.atomic.AtomicBoolean EXPIRY_LOADED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile android.content.SharedPreferences expiryPrefs;

    private static void ensureExpiryLoaded(Context ctx) {
        if (EXPIRY_LOADED.get()) return;
        if (!EXPIRY_LOADED.compareAndSet(false, true)) return;
        try {
            android.content.SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences(EXPIRY_PREFS, Context.MODE_PRIVATE);
            expiryPrefs = sp;
            for (java.util.Map.Entry<String, ?> e : sp.getAll().entrySet()) {
                if (e.getValue() instanceof Long) STATUS_EXPIRY.put(e.getKey(), (Long) e.getValue());
            }
        } catch (Exception ignored) { }
    }

    private static boolean isStatusExpiredKnown(String key) {
        Long v = STATUS_EXPIRY.get(key);
        return v != null && v == EXPIRED_MARK;
    }

    private static boolean statusExpiryCheckDue(String key, @Nullable Long replySentAt) {
        if (replySentAt == null) return false;
        long now = System.currentTimeMillis();
        if (now - replySentAt < STATUS_EXPIRY_CHECK_AFTER_MS) return false;
        Long v = STATUS_EXPIRY.get(key);
        if (v != null && (v == EXPIRED_MARK || now - v < ALIVE_RECHECK_MS)) return false;
        // Burst guard: opening a chat full of old status replies must not fire dozens of reads at once;
        // skipped rows are retried by their next bind.
        return STATUS_EXPIRY_PENDING.size() < MAX_CONCURRENT_EXPIRY_LOOKUPS
                && !STATUS_EXPIRY_PENDING.contains(key);
    }

    private static void rememberExpiry(String key, long value) {
        STATUS_EXPIRY.put(key, value);
        android.content.SharedPreferences sp = expiryPrefs;
        if (sp == null) return;
        android.content.SharedPreferences.Editor ed = sp.edit();
        if (STATUS_EXPIRY.size() > MAX_EXPIRY_ENTRIES) {
            // Trim only the cheap-to-relearn "alive" entries; "expired" marks are permanent knowledge.
            for (java.util.Iterator<java.util.Map.Entry<String, Long>> it = STATUS_EXPIRY.entrySet().iterator();
                 it.hasNext(); ) {
                java.util.Map.Entry<String, Long> e = it.next();
                if (e.getValue() != EXPIRED_MARK) { ed.remove(e.getKey()); it.remove(); }
            }
        }
        ed.putLong(key, value).apply();
    }

    private void checkStatusExpiredAsync(Context ctx, String key, ExpiredCb cb) {
        ensureExpiryLoaded(ctx);
        if (!STATUS_EXPIRY_PENDING.add(key)) return; // one lookup per status
        final int slash = key.indexOf('/');
        // Read ONE tiny child ("type" always exists on a live status) instead of the whole node.
        com.callx.app.utils.FirebaseUtils.getUserStatusRef(key.substring(0, slash))
                .child(key.substring(slash + 1)).child("type")
                .addListenerForSingleValueEvent(new com.google.firebase.database.ValueEventListener() {
                    @Override public void onDataChange(@NonNull com.google.firebase.database.DataSnapshot snap) {
                        STATUS_EXPIRY_PENDING.remove(key);
                        boolean gone = !snap.exists();
                        rememberExpiry(key, gone ? EXPIRED_MARK : System.currentTimeMillis());
                        if (gone) new android.os.Handler(android.os.Looper.getMainLooper())
                                .post(() -> cb.onResult(true));
                    }
                    @Override public void onCancelled(@NonNull com.google.firebase.database.DatabaseError e) {
                        STATUS_EXPIRY_PENDING.remove(key);
                    }
                });
    }

    /**
     * Quote-box title for status replies/reactions (built once per message — see statusUi()):
     * partner → my status = "Your status"; type icon (📷/🎬/📝); and story
     * reactions read "Reacted to your status" / "You reacted to X's status".
     */
    private String statusReplyDisplayLabel(Context ctx, Message m) {
        String stored = m.replyToSenderName != null ? m.replyToSenderName : "";
        boolean mine = currentUid != null && currentUid.equals(m.senderId);
        boolean reaction = isStoryReactionEmojiMessage(m);
        String rest = stored.startsWith("\uD83D\uDCF7 ") ? stored.substring(3) : stored;
        if (reaction) {
            return mine ? ctx.getString(R.string.status_reply_you_reacted_to, rest)
                        : ctx.getString(R.string.status_reply_reacted_yours);
        }
        String icon = "video".equals(m.replyToType) ? "\uD83C\uDFAC"
                : "text".equals(m.replyToType) ? "\uD83D\uDCDD" : "\uD83D\uDCF7";
        return icon + " " + (mine ? rest : ctx.getString(R.string.status_reply_yours));
    }

    /**
     * True for a "You reacted 😍 to their story/reel" message: a plain text
     * message whose replyToId points at a status/reel-as-status
     * (StatusReplyBottomSheet/StatusViewerActivity#sendReactionToChat stamp
     * replyToId = "status_"+id; ReelSocialController#sendReaction stamps
     * replyToId = "reel_"+id, same convention ReelStickerReplyHelper
     * already uses for reel DMs) and whose text is exactly one emoji (no
     * caption typed alongside it). Used to trigger the big Instagram-style
     * reaction badge instead of the plain small quote-box text.
     */
    private static boolean isStoryReactionEmojiMessage(Message m) {
        if (m.replyToId == null) return false;
        if (!m.replyToId.startsWith("status_") && !m.replyToId.startsWith("reel_")) return false;
        if (m.type != null && !"text".equals(m.type)) return false;
        return isSingleEmojiText(m.text);
    }

    /** Single-pass, allocation-free check that `raw` is exactly one emoji
     *  (optionally followed by a variation-selector/ZWJ sequence) and
     *  nothing else — mirrors ChatEmojiBurstController#isEmojiOnly's
     *  codepoint-range approach but requires exactly one emoji "unit". */
    private static boolean isSingleEmojiText(String raw) {
        if (raw == null) return false;
        int len = raw.length();
        if (len == 0 || len > 16) return false;
        int i = 0;
        int emojiUnits = 0;
        while (i < len) {
            int cp = raw.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == 0xFE0F || cp == 0x200D) { i += charCount; continue; }
            boolean isEmojiCp = (cp >= 0x1F300 && cp <= 0x1FAFF)
                    || (cp >= 0x2600 && cp <= 0x27BF)
                    || (cp >= 0x1F1E6 && cp <= 0x1F1FF)
                    || (cp >= 0x2190 && cp <= 0x21FF)
                    || (cp >= 0x2B00 && cp <= 0x2BFF);
            if (!isEmojiCp) return false;
            emojiUnits++;
            if (emojiUnits > 1) return false;
            i += charCount;
        }
        return emojiUnits == 1;
    }

    private static boolean readByCountEquals(@NonNull com.callx.app.models.Message a,
                                              @NonNull com.callx.app.models.Message b) {
        int cA = (a.readBy != null) ? a.readBy.size() : 0;
        int cB = (b.readBy != null) ? b.readBy.size() : 0;
        return cA == cB;
    }

    /**
     * Partial-rebind path for PAYLOAD_READ_BY (and the tail of a full canvas
     * bind): refreshes the "Seen by" reader-avatar strip under one of MY sent
     * group bubbles. Canvas rows only — a legacy (non-canvas) sent bubble has
     * no strip, which is also why canShowSeenBy() requires TYPE_CANVAS_SENT
     * (readers are moved down to the next own row only if THAT row can show them).
     */
    private void bindSeenByStrip(@NonNull VH h, @NonNull com.callx.app.models.Message m, int position) {
        if (h.canvasView == null) return; // legacy holder — no strip
        bindSeenByAvatars(h, m, position);
    }

    // ── "Seen by" avatar strip (v437) ─────────────────────────────────────
    // Under one of MY sent group bubbles: small overlapping circles of the
    // members who have read it — Messenger-style, i.e. each reader shows
    // under the LAST of my messages they've read (their "read up to here"
    // marker), not repeated under every older message they also read.
    // A reader is therefore dropped from row N as soon as the next own row
    // below it also lists them in readBy.
    //
    // Staleness (same trap as the run-tail avatar): row N's strip depends on
    // the NEXT own row's readBy, which DiffUtil never rebinds when only that
    // neighbour changed. Fixed by refreshSeenByOwnRowAbove(), fired whenever a
    // row's readBy changes (notifyReadByChanged / applyRealtimeUpdate) and
    // whenever own rows are inserted/removed (constructor observer).
    private static final int SEEN_BY_MAX_CIRCLES = 5;      // avatars + optional "+N" chip
    private static final int SEEN_BY_SCAN_ROWS   = 80;     // how far to look for the neighbouring own row

    /** v1123: scratch for selectSeenByReaders (main thread only, cleared right after use). */
    private final String[] selUidScratch = new String[SEEN_BY_MAX_CIRCLES];
    private final long[] selTsScratch = new long[SEEN_BY_MAX_CIRCLES];

    private static final class SeenBySelection {
        final String[] uids; // earliest readers first, at most SEEN_BY_MAX_CIRCLES (or MAX-1 when a "+N" chip follows)
        final int total;     // all readers of this row (uids.length + overflow)
        SeenBySelection(String[] uids, int total) { this.uids = uids; this.total = total; }
    }

    /** True for a row that can carry a strip: my own real, canvas-rendered group message. */
    private boolean canShowSeenBy(@NonNull Message m) {
        if (!isGroup || currentUid == null || !currentUid.equals(m.senderId)) return false;
        if (isNonGroupingRow(m) || "call_entry".equals(m.type)) return false;
        if (Boolean.TRUE.equals(m.viewOnce) || Boolean.TRUE.equals(m.deleted)) return false;
        return viewTypeOf(m) == TYPE_CANVAS_SENT;
    }

    /**
     * Picks the readers to draw for the row at {@code position}: everyone in its
     * readBy (minus me) who is NOT also in the readBy of the next own row below
     * (they "moved down" to that row). Returns null when there is nobody to show.
     * peek() only — no Paging load hints; an unloaded row while scanning down
     * means "can't tell", so nothing is excluded (showing a face twice for a
     * moment is harmless; dropping it isn't).
     */
    @Nullable
    private SeenBySelection selectSeenByReaders(int position, @NonNull Message m) {
        java.util.Map<String, Long> rb = m.readBy;
        if (rb == null || rb.isEmpty()) return null;

        java.util.Map<String, Long> nextRb = null;
        int limit = Math.min(getItemCount() - 1, position + SEEN_BY_SCAN_ROWS);
        for (int i = position + 1; i <= limit; i++) {
            Message nm = peek(i);
            if (nm == null) break;
            if (canShowSeenBy(nm)) { nextRb = nm.readBy; break; }
        }

        // v1123: ONE pass over readBy (was two: count, then select) into reusable scratch arrays — keeps the K
        // earliest readers by timestamp (K = max circles) and counts the rest; one exact-size array at the end.
        final String[] su = selUidScratch;
        final long[] st = selTsScratch;
        int total = 0;
        int n = 0;
        for (java.util.Map.Entry<String, Long> e : rb.entrySet()) {
            final String uid = e.getKey();
            if (uid == null || uid.equals(currentUid)) continue;
            if (nextRb != null && nextRb.containsKey(uid)) continue;
            total++;
            final long t = e.getValue() != null ? e.getValue() : 0L;
            int j;
            if (n < SEEN_BY_MAX_CIRCLES) {
                j = n++;
            } else if (t < st[SEEN_BY_MAX_CIRCLES - 1]) {
                j = SEEN_BY_MAX_CIRCLES - 1; // displaces the current latest of the earliest
            } else {
                continue;
            }
            while (j > 0 && st[j - 1] > t) { st[j] = st[j - 1]; su[j] = su[j - 1]; j--; }
            st[j] = t;
            su[j] = uid;
        }
        if (total == 0) return null;

        // ≤5 readers → all as avatars; more → the 4 earliest + a "+N" chip (5 circles total).
        final int k = total <= SEEN_BY_MAX_CIRCLES ? total : SEEN_BY_MAX_CIRCLES - 1;
        final String[] uids = new String[k];
        System.arraycopy(su, 0, uids, 0, k);
        java.util.Arrays.fill(su, 0, n, null); // scratch must not keep uid strings alive
        return new SeenBySelection(uids, total);
    }

    /** Binds (or clears) the strip on a canvas holder. Reader photos come from the
     *  same live groupMemberPhotos map as the sender avatar, at the same 24dp
     *  TIER_INLINE (shares its L2/L3 entries — a 14dp circle just downsamples). */
    private void bindSeenByAvatars(@NonNull VH h, @NonNull Message m, int position) {
        final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv = h.canvasView;
        if (cv == null) return;
        if (!canShowSeenBy(m)) { cv.clearSeenBy(); return; }

        final android.content.Context ctx = h.itemView.getContext();
        final SeenByBound b = seenByBoundFor(position, m, ctx); // v443 memo (v1122: shared with the prefetch pass)
        if (b == null) { cv.clearSeenBy(); return; }

        final String key = b.key;
        final int shown = b.shown;
        if (cv.seenByMatches(key, shown, b.overflow)) return; // same readers already shown, bitmaps held

        // v1122: resolve every warm (hot/L2) slot first, hand them over in ONE setSeenBy (one state change,
        // one invalidate) — was setSeenBy + one invalidate per slot. URLs are pre-resolved in the memo.
        final android.graphics.Bitmap[] warm = seenByWarmScratch;
        boolean anyMiss = false;
        for (int i = 0; i < shown; i++) {
            final String ru = b.resolved[i];
            final android.graphics.Bitmap bm = ru == null ? null : com.callx.app.cache.ChatAvatarBinder.peekResolved(ctx, ru);
            warm[i] = bm;
            if (bm == null && ru != null) anyMiss = true;
        }
        final boolean changed = cv.setSeenBy(key, shown, b.overflow, warm);
        java.util.Arrays.fill(warm, 0, shown, null); // never keep bitmaps alive from the adapter
        if (!changed || !anyMiss) return;
        for (int i = 0; i < shown; i++) {
            final String ru = b.resolved[i];
            if (ru == null) continue; // no photo → placeholder circle
            if (com.callx.app.cache.ChatAvatarBinder.peekResolved(ctx, ru) != null) continue; // was a warm hit above
            final int slot = i;
            com.callx.app.cache.ChatAvatarBinder.bindResolved(ctx, ru,
                    resource -> cv.setSeenByAvatarBitmap(key, slot, resource)); // key-guarded + frame-coalesced in the view
        }
    }

    /** v1122: scratch for the warm-hit bitmaps of one bind (main thread only, cleared right after use). */
    private final android.graphics.Bitmap[] seenByWarmScratch = new android.graphics.Bitmap[SEEN_BY_MAX_CIRCLES];

    /**
     * v443 memo, now shared by bind AND prefetch: the strip is a pure function of (this row's readBy, the next
     * own row's readBy, groupMemberPhotos). All three change only through paths that call bumpSeenByEpoch(), so a
     * plain scroll re-bind (same epoch) skips the 80-row peek() scan, the readBy iteration, the StringBuilder key,
     * the String[] allocs, the photo-map lookups AND (v1122) the per-slot URL resolve. Null = nothing to show.
     */
    @Nullable
    private SeenByBound seenByBoundFor(int position, @NonNull Message m, @NonNull android.content.Context ctx) {
        final Object cached = m.cachedSeenBy;
        if (m.cachedSeenByEpoch == seenByEpoch && cached != null) {
            if (cached == SEEN_BY_NONE) return null;
            final SeenByBound sb = (SeenByBound) cached;
            if (sb.photoSeq == photoChangeSeq) return sb;
            // v1128: some member photo changed since this memo was verified — rebuild only if it is one of OURS.
            if (!photosStaleSince(sb.uids, sb.uids.length, sb.photoSeq)) { sb.photoSeq = photoChangeSeq; return sb; }
        }
        final SeenByBound b = computeSeenByBound(position, m, ctx);
        m.cachedSeenBy = (b != null) ? b : SEEN_BY_NONE;
        m.cachedSeenByEpoch = seenByEpoch;
        return b;
    }

    // ── v443: seen-by per-bind memoization ────────────────────────────────
    /** Frozen result of one strip computation (immutable once built). */
    private static final class SeenByBound {
        final String key; final String[] urls; final String[] resolved; final int shown; final int overflow;
        /** v1128: the uids this strip shows + the photoChangeSeq it was last verified against (mutable, main thread). */
        final String[] uids; int photoSeq;
        SeenByBound(String key, String[] urls, String[] resolved, int shown, int overflow,
                    String[] uids, int photoSeq) {
            this.key = key; this.urls = urls; this.resolved = resolved; this.shown = shown; this.overflow = overflow;
            this.uids = uids; this.photoSeq = photoSeq;
        }
    }
    /** Cached "nothing to show" marker (distinct from "not computed yet" = null). */
    private static final Object SEEN_BY_NONE = new Object();
    // Process-wide sequence so a Message instance that outlives an adapter
    // (message-model cache) can never match a NEW adapter's epoch by accident.
    private static int seenByEpochSeq = 0;
    private int seenByEpoch = ++seenByEpochSeq;
    /** Main thread only (same as every notify*()). Invalidates every cached strip. */
    private void bumpSeenByEpoch() { seenByEpoch = ++seenByEpochSeq; }
    /**
     * v1126: per-row seen-by invalidation for a readBy-only change at {@code position}. A strip is a pure function
     * of its own row's readBy and the readBy of the NEXT strip-capable row below it, and canShowSeenBy() does not
     * read readBy — so a receipt tick can only stale (a) this row's memo and (b) the memo of the nearest
     * strip-capable row above it (within SEEN_BY_SCAN_ROWS, the forward scan's reach). Everything else keeps its
     * memo: no re-select, no key StringBuilder, no URL re-resolve, no re-record on the next bind/prefetch.
     * An unloaded row in the way means "can't tell" → falls back to the global bump.
     */
    private void invalidateSeenByRows(int position) {
        final Message self = peek(position);
        if (self == null) { bumpSeenByEpoch(); return; }
        self.cachedSeenBy = null;
        if (!isGroup) return;
        final int lowest = Math.max(0, position - 1 - SEEN_BY_SCAN_ROWS);
        for (int i = position - 1; i >= lowest; i--) {
            final Message pm = peek(i);
            if (pm == null) { bumpSeenByEpoch(); return; }
            if (canShowSeenBy(pm)) { pm.cachedSeenBy = null; return; }
        }
    }

    /** For callers that mutate a bound Message's readBy without going through the adapter. */
    public void invalidateSeenByCache() { bumpSeenByEpoch(); }

    @Nullable
    private SeenByBound computeSeenByBound(int position, @NonNull Message m, @NonNull android.content.Context ctx) {
        final SeenBySelection sel = selectSeenByReaders(position, m);
        if (sel == null) return null;
        final int shown = sel.uids.length;
        final String[] urls = new String[shown];
        final String[] resolved = new String[shown]; // v1122: 24dp inline URL, resolved once per memo
        // Key = who is shown + which photo each has, so a changed profile
        // photo alone is enough to re-request the bitmap.
        StringBuilder kb = new StringBuilder(shown * 24 + 8);
        for (int i = 0; i < shown; i++) {
            String url = groupMemberPhotos.get(sel.uids[i]);
            urls[i] = url;
            resolved[i] = (url == null || url.isEmpty()) ? null
                    : com.callx.app.cache.ChatAvatarBinder.inlineUrl(ctx, url);
            kb.append(sel.uids[i]).append('@').append(url != null ? url.hashCode() : 0).append(',');
        }
        final String key = kb.append('+').append(sel.total - shown).toString();
        return new SeenByBound(key, urls, resolved, shown, sel.total - shown, sel.uids, photoChangeSeq);
    }

    /**
     * Call after a sent group row's readBy changed OUTSIDE applyRealtimeUpdate
     * (which already does this): refreshes that row's strip and the nearest own
     * row above it, whose strip depends on this row's readers.
     */
    public void notifyReadByChanged(int position) {
        if (position < 0 || position >= getItemCount()) { bumpSeenByEpoch(); return; }
        invalidateSeenByRows(position); // v1126: was bumpSeenByEpoch() — every strip re-resolved for one row's tick
        notifyItemChanged(position, PAYLOAD_READ_BY);
        if (isGroup) refreshSeenByOwnRowAbove(position - 1);
    }

    /** Re-evaluates the strip of the nearest strip-capable own row at or above {@code fromPos}. */
    private void refreshSeenByOwnRowAbove(int fromPos) {
        if (!isGroup || fromPos < 0) return;
        RecyclerView rv = attachedRecyclerView;
        if (rv == null) return; // nothing bound yet — first bind computes it fresh
        if (rv.isComputingLayout()) {
            rv.post(() -> refreshSeenByOwnRowAbove(fromPos));
            return;
        }
        int count = getItemCount();
        if (count == 0) return;
        int lowest = Math.max(0, fromPos - SEEN_BY_SCAN_ROWS);
        for (int i = Math.min(fromPos, count - 1); i >= lowest; i--) {
            Message pm = peek(i);
            if (pm == null) return;
            if (canShowSeenBy(pm)) {
                notifyItemChanged(i, PAYLOAD_READ_BY);
                return;
            }
        }
    }

    /**
     * v1123: can a change to rows [start, start+count) alter some strip? Only my own rows carry one and only own
     * rows' readBy feed them; an unloaded (null) row is "can't tell" → yes; a huge range → yes (cheaper than scanning).
     */
    private boolean rangeMayAffectSeenBy(int start, int count) {
        if (currentUid == null || count > 64) return true;
        final int end = Math.min(getItemCount(), start + count);
        for (int i = Math.max(0, start); i < end; i++) {
            final Message pm = peek(i);
            if (pm == null || currentUid.equals(pm.senderId)) return true;
        }
        return false;
    }

    /** True if any of the (up to 30) rows in [start, start+count) is one of my own messages. */
    private boolean rangeHasOwnRow(int start, int count) {
        if (currentUid == null) return false;
        int end = Math.min(getItemCount(), start + Math.min(count, 30));
        for (int i = Math.max(0, start); i < end; i++) {
            Message pm = peek(i);
            if (pm != null && currentUid.equals(pm.senderId)) return true;
        }
        return false;
    }

    // ── Mini avatar strips on reaction badges + poll footers (v439) ───────────
    // Same recipe as the seen-by strip: reader/reactor/voter photos come from the
    // live groupMemberPhotos map at TIER_INLINE (shared L2/L3 with every other
    // canvas avatar); a key of uid@photoHash lets a rebind with the same people
    // skip the loads, and lets the view drop a late bitmap for a stale set.
    private static final int MINI_STRIP_REACTORS = 3; // no "+N" chip — the badge text already carries counts

    private static final int MINI_KIND_REACTION = 0;
    private static final int MINI_KIND_POLL     = 1;

    // ── v444: memoized reaction badge text + reactor strip / poll-voter strip ─
    // Before: EVERY bind of a reacted row rebuilt the badge text (LinkedHashMap +
    // boxed Integers + StringBuilder), the uid[] array, the key StringBuilder,
    // N photo-map lookups + hashCodes, and two lambdas — for a result that only
    // changes when the reactions map / photo map change. Now frozen per Message.
    //
    // Validity signature = (source map IDENTITY, its size, photosEpoch):
    //  • DiffUtil / Room / Firebase / applyRealtimeUpdate hand over a NEW map → identity differs
    //  • member added/removed a reaction / vote in place → size differs
    //  • applyLocalReaction (only in-place emoji swap) explicitly nulls the cache
    //  • profile photo change → photosEpoch bumped (setGroupMemberPhotos / onMemberPhotosChanged)
    //  • live poll votes (bindPollOnly) pass force=true
    private static final class ReactionBound {
        final java.util.Map<String, String> src; final int size; final int photosEpoch;
        final String text;          // badge text ("😍2 👍"), null → nothing to show
        final String key;           // reactor-strip key (null when not group / no reactors)
        final String[] urls; final int n;
        /** v1128: reactor uids shown (first n valid) + photoChangeSeq this memo was last verified at. */
        final String[] uids; int photoSeq;
        ReactionBound(java.util.Map<String, String> src, int size, int photosEpoch,
                      String text, String key, String[] urls, int n, String[] uids, int photoSeq) {
            this.src = src; this.size = size; this.photosEpoch = photosEpoch;
            this.text = text; this.key = key; this.urls = urls; this.n = n;
            this.uids = uids; this.photoSeq = photoSeq;
        }
    }

    /** v988: memoized per-option tick counts for a poll message (identity + size keyed, like PollVoterBound). */
    private static final class PollTally {
        final java.util.Map<String, java.util.List<Integer>> src;
        final int size;
        final int[] counts;
        PollTally(java.util.Map<String, java.util.List<Integer>> src, int size, int[] counts) {
            this.src = src; this.size = size; this.counts = counts;
        }
    }

    /**
     * v988: tally without re-walking the votes Map (boxed Integer iteration) on every recycle/scroll-back bind.
     * {@code force} (live-vote path, map may be mutated in place with the same size) always recounts.
     */
    private static int[] pollCounts(@NonNull Message m,
                                    @NonNull java.util.Map<String, java.util.List<Integer>> votes,
                                    int n, @NonNull int[] scratch, boolean force) {
        final Object c = m.cachedPollTally;
        if (!force && c != null) {
            final PollTally t = (PollTally) c;
            if (t.src == votes && t.size == votes.size() && t.counts.length == n && scratch.length == n) {
                System.arraycopy(t.counts, 0, scratch, 0, n);
                return scratch;
            }
        }
        final int[] out = com.callx.app.utils.PollJsonUtil.countVotes(votes, n, scratch);
        m.cachedPollTally = new PollTally(votes, votes.size(), java.util.Arrays.copyOf(out, n));
        return out;
    }

    private static final class PollVoterBound {
        final java.util.Map<String, java.util.List<Integer>> src; final int size; final int photosEpoch;
        final String key; final String[] urls; final int n; final int overflow;
        /** v1128: voter uids shown (first n valid) + photoChangeSeq this memo was last verified at. */
        final String[] uids; int photoSeq;
        PollVoterBound(java.util.Map<String, java.util.List<Integer>> src, int size, int photosEpoch,
                       String key, String[] urls, int n, int overflow, String[] uids, int photoSeq) {
            this.src = src; this.size = size; this.photosEpoch = photosEpoch;
            this.key = key; this.urls = urls; this.n = n; this.overflow = overflow;
            this.uids = uids; this.photoSeq = photoSeq;
        }
    }

    private int photosEpoch = ++seenByEpochSeq;
    private void bumpPhotosEpoch() { photosEpoch = ++seenByEpochSeq; }

    // ── v1128: per-uid photo invalidation ────────────────────────────────────────────────────────────────────
    // A memo (seen-by strip / reactor strip / poll-voter strip) depends on groupMemberPhotos only through the
    // uids it shows. notePhotosChanged() stamps those uids with a fresh sequence number; a memo remembers the
    // sequence it was last verified at (photoSeq) and is rebuilt only if one of ITS uids was stamped after that.
    // Common case (photoSeq == photoChangeSeq) is a single int compare; after a change each memo pays at most
    // <= SEEN_BY_MAX_CIRCLES HashMap lookups ONCE, then is marked verified again. Main thread only.
    private int photoChangeSeq = ++seenByEpochSeq;
    private final java.util.HashMap<String, Integer> uidPhotoSeq = new java.util.HashMap<>();

    private void notePhotosChanged(@NonNull java.util.Collection<String> uids) {
        final int seq = ++seenByEpochSeq;
        photoChangeSeq = seq;
        for (String u : uids) if (u != null) uidPhotoSeq.put(u, seq);
    }

    /** True when any of uids[0..n) had its photo changed after the memo was last verified at {@code verifiedSeq}. */
    private boolean photosStaleSince(@Nullable String[] uids, int n, int verifiedSeq) {
        if (uids == null || uidPhotoSeq.isEmpty()) return false;
        for (int i = 0; i < n; i++) {
            final String u = uids[i];
            if (u == null) continue;
            final Integer s = uidPhotoSeq.get(u);
            if (s != null && s > verifiedSeq) return true;
        }
        return false;
    }

    /** Builds the strip key (who + which photo) and fills {@code urlsOut}. */
    private String buildMiniKey(@NonNull String[] uids, int n, int overflow, @NonNull String[] urlsOut) {
        StringBuilder kb = new StringBuilder(n * 24 + 8);
        for (int i = 0; i < n; i++) {
            String url = groupMemberPhotos.get(uids[i]);
            urlsOut[i] = url;
            kb.append(uids[i]).append('@').append(url != null ? url.hashCode() : 0).append(',');
        }
        return kb.append('+').append(overflow).toString();
    }

    /** Memoized badge text + reactor strip for {@code m}; null when it has no reactions. */
    @Nullable
    private ReactionBound reactionBoundFor(@NonNull Message m) {
        final java.util.Map<String, String> rx = m.reactions;
        if (rx == null || rx.isEmpty()) return null;
        final Object c = m.cachedReactionBound;
        if (c != null) {
            final ReactionBound cb = (ReactionBound) c;
            if (cb.src == rx && cb.size == rx.size() && cb.photosEpoch == photosEpoch) {
                if (cb.photoSeq == photoChangeSeq) return cb;
                if (!photosStaleSince(cb.uids, cb.n, cb.photoSeq)) { cb.photoSeq = photoChangeSeq; return cb; }
            }
        }
        final String text = formatReactions(rx);
        String key = null; String[] urls = null; int n = 0;
        String[] uids = null;
        if (isGroup) {
            uids = new String[MINI_STRIP_REACTORS];
            for (java.util.Map.Entry<String, String> e : rx.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                uids[n++] = e.getKey();
                if (n == MINI_STRIP_REACTORS) break;
            }
            if (n > 0) { urls = new String[n]; key = buildMiniKey(uids, n, 0, urls); }
        }
        final ReactionBound nb = new ReactionBound(rx, rx.size(), photosEpoch, text, key, urls, n, uids, photoChangeSeq);
        m.cachedReactionBound = nb;
        return nb;
    }

    /** Applies (or clears) the reactor strip from a memoized bound. Zero alloc when the view already shows it. */
    private void applyReactionAvatars(@NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                      @Nullable ReactionBound rb, @NonNull android.content.Context ctx) {
        if (!isGroup || rb == null || rb.n == 0 || rb.key == null) { cv.clearReactionAvatars(); return; }
        applyMiniStrip(cv, MINI_KIND_REACTION, ctx, rb.key, rb.urls, rb.n, 0);
    }

    private void applyMiniStrip(@NonNull final com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                final int kind, @NonNull android.content.Context ctx,
                                @NonNull final String key, @NonNull String[] urls, int n, int overflow) {
        final boolean changed = (kind == MINI_KIND_REACTION)
                ? cv.setReactionAvatars(key, n)
                : cv.setPollVoters(key, n, overflow);
        if (!changed) return; // same people already shown, bitmaps held
        for (int i = 0; i < n; i++) {
            final String url = urls[i];
            if (url == null || url.isEmpty()) continue; // no photo → placeholder circle
            final int slot = i;
            final android.graphics.Bitmap l2 = com.callx.app.cache.ChatAvatarBinder.peekInline(ctx, url);
            if (l2 != null) { // v445: L2 hit → set inline, no lambda
                if (kind == MINI_KIND_REACTION) cv.setReactionAvatarBitmap(key, slot, l2);
                else cv.setPollVoterBitmap(key, slot, l2);
                continue;
            }
            com.callx.app.cache.ChatAvatarBinder.bindBitmap(ctx, url, 0L, resource -> {
                if (kind == MINI_KIND_REACTION) cv.setReactionAvatarBitmap(key, slot, resource);
                else cv.setPollVoterBitmap(key, slot, resource); // key-guarded in the view
            });
        }
    }

    /**
     * Voter avatars in a group poll's footer row. NEVER for anonymous polls —
     * showing who voted would defeat the point. ≤5 voters → all; more → 4 + "+N".
     * {@code force}: skip the memo (live-vote path, where the votes map may have
     * been mutated in place by the vote handler).
     */
    private void bindPollVoters(@NonNull com.callx.app.conversation.canvas.MessageBubbleCanvasView cv,
                                @NonNull Message m, @NonNull android.content.Context ctx, boolean force) {
        final java.util.Map<String, java.util.List<Integer>> votes = m.pollVotes;
        if (!isGroup) {
            // 1:1: no avatar strip, but the "N votes" footer itself opens the who-voted list
            // (non-anonymous polls with at least one vote).
            cv.clearPollVoters();
            cv.setPollFooterTappable(!Boolean.TRUE.equals(m.pollAnonymous) && votes != null && !votes.isEmpty());
            return;
        }
        cv.setPollFooterTappable(false);
        if (Boolean.TRUE.equals(m.pollAnonymous) || votes == null || votes.isEmpty()) {
            cv.clearPollVoters();
            return;
        }
        PollVoterBound b;
        final Object c = m.cachedPollVoterBound;
        final PollVoterBound cb = (c != null) ? (PollVoterBound) c : null;
        if (!force && cb != null && cb.src == votes && cb.size == votes.size() && cb.photosEpoch == photosEpoch
                && (cb.photoSeq == photoChangeSeq || !photosStaleSince(cb.uids, cb.n, cb.photoSeq))) {
            cb.photoSeq = photoChangeSeq;   // v1128: verified against every photo change so far
            b = cb;
        } else {
            int total = 0;
            for (java.util.Map.Entry<String, java.util.List<Integer>> e : votes.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) total++;
            }
            if (total == 0) {
                b = new PollVoterBound(votes, votes.size(), photosEpoch, "", null, 0, 0, null, photoChangeSeq);
            } else {
                final int k = total <= SEEN_BY_MAX_CIRCLES ? total : SEEN_BY_MAX_CIRCLES - 1;
                final String[] uids = new String[k];
                int n = 0;
                for (java.util.Map.Entry<String, java.util.List<Integer>> e : votes.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                    uids[n++] = e.getKey();
                    if (n == k) break;
                }
                final String[] urls = new String[n];
                final String key = buildMiniKey(uids, n, total - n, urls);
                b = new PollVoterBound(votes, votes.size(), photosEpoch, key, urls, n, total - n, uids, photoChangeSeq);
            }
            m.cachedPollVoterBound = b;
        }
        if (b.n == 0) { cv.clearPollVoters(); return; }
        applyMiniStrip(cv, MINI_KIND_POLL, ctx, b.key, b.urls, b.n, b.overflow);
    }

    /** PERF: tiny view-cache for a poll option row, stashed via row.setTag().
     *  See bindPoll() — avoids repeat findViewById() on every rebind of a
     *  recycled poll-option row. */
    private static final class PollOptionRowViews {
        final TextView  tvText;
        final TextView  tvPct;
        final ImageView ivCheck;
        final View      vFill;
        PollOptionRowViews(View row) {
            tvText  = row.findViewById(R.id.tv_poll_option_text);
            tvPct   = row.findViewById(R.id.tv_poll_option_pct);
            ivCheck = row.findViewById(R.id.iv_poll_option_check);
            vFill   = row.findViewById(R.id.v_poll_option_fill);
        }
    }

    static class VH extends RecyclerView.ViewHolder {
        /** v930: BubbleColorStore.sEpoch this holder's colours were last resolved for. */
        int colorEpoch = -1;
        /** v1428: BubbleColorStore.sInsetEpoch this holder (canvas rows) last re-laid-out for. */
        int insetEpoch = -1;
        /**
         * One Glide target instance can be re-armed for a holder slot. The
         * callback is deliberately detached before RequestManager.clear():
         * Glide invokes onLoadCleared synchronously, and an old callback must
         * never mutate the new message that is about to use this slot.
         */
        static final class ReusableBitmapTarget
                extends com.bumptech.glide.request.target.CustomTarget<Bitmap> {
            BitmapReadyCallback ready;
            BitmapClearedCallback cleared;

            ReusableBitmapTarget prepare(com.bumptech.glide.RequestManager manager,
                                         BitmapReadyCallback next,
                                         BitmapClearedCallback nextCleared) {
                ready = null;
                cleared = null;
                manager.clear(this);
                ready = next;
                cleared = nextCleared;
                return this;
            }

            void cancel(com.bumptech.glide.RequestManager manager) {
                ready = null;
                cleared = null;
                manager.clear(this);
            }

            @Override
            public void onResourceReady(@NonNull Bitmap resource,
                    @Nullable com.bumptech.glide.request.transition.Transition<? super Bitmap> transition) {
                BitmapReadyCallback cb = ready;
                if (cb != null) cb.onReady(resource);
            }

            @Override
            public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) {
                BitmapClearedCallback cb = cleared;
                if (cb != null) cb.onCleared();
            }
        }

        private final ReusableBitmapTarget[] reusableBitmapTargets =
                new ReusableBitmapTarget[TARGET_SLOT_COUNT];

        /** v1321: reusable Glide download-only target for ONE album cell (remote thumb -> disk file -> owned decode). */
        static final class CellFileTarget extends com.bumptech.glide.request.target.CustomTarget<java.io.File> {
            interface Ready { void onFile(@NonNull java.io.File f); void onFail(); }
            Ready ready;

            CellFileTarget prepare(com.bumptech.glide.RequestManager manager, Ready next) {
                ready = null;
                manager.clear(this);
                ready = next;
                return this;
            }

            void cancel(com.bumptech.glide.RequestManager manager) {
                ready = null;
                manager.clear(this);
            }

            @Override
            public void onResourceReady(@NonNull java.io.File resource,
                    @Nullable com.bumptech.glide.request.transition.Transition<? super java.io.File> transition) {
                Ready r = ready;
                if (r != null) r.onFile(resource);
            }

            @Override
            public void onLoadFailed(@Nullable android.graphics.drawable.Drawable errorDrawable) {
                Ready r = ready;
                if (r != null) r.onFail();
            }

            @Override
            public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) { }
        }

        private final CellFileTarget[] cellFileTargets =
                new CellFileTarget[com.callx.app.conversation.canvas.MediaGroupLayout.MAX_VISIBLE];

        CellFileTarget prepareCellFile(com.bumptech.glide.RequestManager manager, int index, CellFileTarget.Ready ready) {
            CellFileTarget t = cellFileTargets[index];
            if (t == null) { t = new CellFileTarget(); cellFileTargets[index] = t; }
            return t.prepare(manager, ready);
        }

        void cancelCellFile(com.bumptech.glide.RequestManager manager, int index) {
            if (index < 0 || index >= cellFileTargets.length) return;
            CellFileTarget t = cellFileTargets[index];
            if (t != null) t.cancel(manager);
        }

        ReusableBitmapTarget prepareBitmapTarget(com.bumptech.glide.RequestManager manager,
                int slot, BitmapReadyCallback ready, BitmapClearedCallback cleared) {
            ReusableBitmapTarget target = reusableBitmapTargets[slot];
            if (target == null) {
                target = new ReusableBitmapTarget();
                reusableBitmapTargets[slot] = target;
            }
            return target.prepare(manager, ready, cleared);
        }

        /** Cancels the Glide request (if any) behind one reusable slot, without firing its callbacks. */
        void cancelBitmapSlot(com.bumptech.glide.RequestManager manager, int slot) {
            ReusableBitmapTarget target = reusableBitmapTargets[slot];
            if (target != null) target.cancel(manager);
        }

        /**
         * Cancels an in-flight Glide load on the shared image-bind target before this
         * holder switches to the owned decode path. The token is poisoned for the
         * duration of the clear so onLoadCleared() cannot blank the bubble that is
         * about to be shown.
         */
        void releaseImageBindGlideTarget(com.bumptech.glide.RequestManager manager) {
            if (imageBindTarget == null) return;
            final int saved = imageBindFireToken;
            imageBindFireToken = Integer.MIN_VALUE;
            try { manager.clear(imageBindTarget); } finally { imageBindFireToken = saved; }
        }

        /** v829: true once any Glide target was ever created for this holder (they are created lazily). */
        boolean hasAnyBitmapTarget() {
            if (imageBindTarget != null || linkPreviewTarget != null) return true;
            for (ReusableBitmapTarget t : reusableBitmapTargets) if (t != null) return true;
            for (CellFileTarget t : cellFileTargets) if (t != null) return true;
            return false;
        }

        void cancelReusableBitmapTargets(com.bumptech.glide.RequestManager manager) {
            for (ReusableBitmapTarget target : reusableBitmapTargets) {
                if (target != null) target.cancel(manager);
            }
            for (CellFileTarget target : cellFileTargets) {
                if (target != null) target.cancel(manager);
            }
        }

        TextView     tvMessage, tvTime, tvSenderName, tvFileName;
        // ── TELEGRAM-STYLE SEND ANIMATION (single-spring, multi-property) ──
        // One physics simulation drives translationY + scale + alpha off a
        // shared 0→1 progress value (see playSendInAnimation) — cheaper
        // than running 3-4 independent SpringAnimations, since each spring
        // is its own Choreographer frame-callback registration. Live ref
        // kept here (not a local) so onViewRecycled() can cancel it the
        // instant this holder is reused for an unrelated message; otherwise
        // a fast-scroll recycle mid-bounce would leave a stray transform
        // bleeding onto whatever gets bound next.
        androidx.dynamicanimation.animation.SpringAnimation sendSpringProgress;
        // Phase 1 Canvas rendering — non-null ONLY for TYPE_CANVAS_SENT/
        // TYPE_CANVAS_RECEIVED holders (see onCreateViewHolder). When set,
        // onBindViewHolder routes to bindCanvasMessage() instead of the
        // normal findViewById-based fields below, all of which stay null
        // for this holder (harmless — a bare custom View has no ids to find).
        com.callx.app.conversation.canvas.MessageBubbleCanvasView canvasView;
        // PERF ADV: which MessagePagingAdapter instance last wired
        // canvasView's OnBubbleClickListener. Only relevant now that the
        // RecycledViewPool is shared/static across chat opens — see
        // getSharedCanvasPool()/canvasListenerOwner check in
        // onBindViewHolder for why this can legitimately differ from the
        // currently-binding adapter.
        MessagePagingAdapter canvasListenerOwner;
        // v425 PERF: per-VH caption read-more listener (built once) + the id
        // of the message it is currently bound to. See wireCaptionReadMore().
        com.callx.app.conversation.canvas.MessageBubbleCanvasView.ReadMoreListener readMoreListenerCached;
        String readMoreMsgId;
        // v426 PERF: url of the auto-download this holder queued (if any) —
        // see onViewRecycled().
        String autoDlUrl;
        // v1256: reusable audio auto-download post (see scheduleAudioAutoDownload)
        Runnable audioAutoDlRunnable;
        String fileCheckUrl; int fileCheckToken;   // v1305: pending cached-file check
        Runnable fileAutoDlRunnable; String fileAdlUrl; Message fileAdlMsg; int fileAdlToken;   // v1294: reusable document auto-download post
        Message audioFastMsg; String audioFastUrl;   // v1276: last audio bind that ended 'local, nothing pending' -> identical rebind skips the whole bookkeeping block
        String adlUrl, adlKeyEnc, adlSender, adlMsgId;
        int adlToken;
        // v425 PERF: lazily-inflated legacy voice/caption overlay — see
        // ensureLegacyVoiceOverlay(). Null once inflated (or if the layout
        // has no such stub, e.g. Canvas holders).
        android.view.ViewStub stubVoiceOnImage;
        // Bumped on every bindCanvasMessage() call and checked before an
        // async Glide result (image bitmap / reply thumb) is applied — a
        // slow load that resolves after this holder has been recycled and
        // rebound to a different message must NOT paint onto the new one.
        // Unlike Glide's ImageView targets (which auto-cancel via view
        // attachment), the raw CustomTarget<Bitmap> used for canvas binds
        // has no such lifecycle tie-in, so this token is the only thing
        // preventing that race.
        volatile int canvasBindToken = 0;
        /** v821: pending chat-avatar load for this holder's run-tail circle (null when none). */
        com.callx.app.cache.AvatarBitmapPipeline.Cancelable avatarLoad;
        // PERF ULTRA: reusable Glide target for the single-image (isImage,
        // non-group) bind path — previously a fresh anonymous
        // CustomTarget<Bitmap> was allocated on EVERY bind that fired a
        // Glide decode (cache miss), even though the vast majority of that
        // object's logic (aspect-ratio caching, bitmap-pool storage, the
        // canvasBindToken staleness guard) is identical bind to bind. This
        // holder now owns exactly one target instance for its whole
        // lifetime; each fire just restashes the small bits of per-load
        // state below immediately before calling .into(), instead of
        // capturing them in a new closure. See getOrCreateImageBindTarget().
        com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap> imageBindTarget;
        int imageBindFireToken;
        String imageBindAspectCacheKey; // fullUrl to record decoded aspect ratio under, or null to skip
        String imageBindPoolKey;        // MEDIA_BITMAP_CACHE key to store the decoded bitmap under, or null/empty to skip

        com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap> getOrCreateImageBindTarget() {
            if (imageBindTarget == null) {
                imageBindTarget = new com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap>() {
                    @Override
                    public void onResourceReady(@NonNull android.graphics.Bitmap resource,
                            @Nullable com.bumptech.glide.request.transition.Transition<? super android.graphics.Bitmap> transition) {
                        // Record the real aspect ratio / pool entry regardless of
                        // whether this holder still shows this image — fast
                        // scrolling recycles/rebinds the view long before Glide's
                        // callback fires, and gating these on the token below
                        // would repeat the square-placeholder flash on every
                        // scroll-past instead of only an image's very first view.
                        if (resource.getHeight() > 0 && imageBindAspectCacheKey != null) {
                            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                    .cacheAspectRatio(imageBindAspectCacheKey, (float) resource.getWidth() / resource.getHeight());
                        }
                        if (imageBindPoolKey != null && !imageBindPoolKey.isEmpty()) {
                            putBitmapSafely(MEDIA_BITMAP_CACHE, imageBindPoolKey, resource);
                            dashboardRecordDecoded(canvasView.getContext(), imageBindPoolKey, resource);
                        }
                        if (canvasBindToken != imageBindFireToken) return; // holder recycled/rebound since this load started
                        if (canvasView != null) canvasView.setMediaBitmap(resource);
                    }
                    @Override
                    public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) {
                        if (canvasBindToken != imageBindFireToken) return;
                        if (canvasView != null) canvasView.setMediaBitmap(null);
                    }
                };
            }
            return imageBindTarget;
        }

        // PERF ADV: reusable Glide target for the link-preview thumbnail —
        // mirrors imageBindTarget above (one instance per holder lifetime,
        // small per-load state restashed right before .into()). See
        // bindLinkPreviewResult() and LINK_PREVIEW_BITMAP_CACHE. Cleared
        // explicitly in onViewRecycled() so a recycled row's in-flight
        // network+decode is actually cancelled, not just ignored on arrival.
        com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap> linkPreviewTarget;
        int linkPreviewFireToken;
        String linkPreviewPoolKey;   // LINK_PREVIEW_BITMAP_CACHE key to store the decoded bitmap under
        String linkPreviewTagAtFire; // cv.getTag() value expected at delivery time (same guard bindLinkPreviewResult used to do inline)

        com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap> getOrCreateLinkPreviewTarget() {
            if (linkPreviewTarget == null) {
                linkPreviewTarget = new com.bumptech.glide.request.target.CustomTarget<android.graphics.Bitmap>() {
                    @Override
                    public void onResourceReady(@NonNull android.graphics.Bitmap resource,
                            @Nullable com.bumptech.glide.request.transition.Transition<? super android.graphics.Bitmap> transition) {
                        if (linkPreviewPoolKey != null) {
                            putBitmapSafely(LINK_PREVIEW_BITMAP_CACHE, linkPreviewPoolKey, resource);
                            if (canvasView != null) {
                                linkPreviewL3(canvasView.getContext()).put(linkPreviewPoolKey, resource);
                            }
                        }
                        if (canvasBindToken != linkPreviewFireToken) return; // holder recycled/rebound since this load started
                        if (canvasView != null && linkPreviewTagAtFire != null
                                && linkPreviewTagAtFire.equals(canvasView.getTag())) {
                            canvasView.setLinkPreviewThumbBitmap(resource);
                        }
                    }
                    @Override
                    public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) {
                        if (canvasBindToken != linkPreviewFireToken) return;
                        if (canvasView != null) canvasView.setLinkPreviewThumbBitmap(null);
                    }
                };
            }
            return linkPreviewTarget;
        }
        // PERF: reused buffers for bindPollOnly()'s live vote-count fast
        // path (fires once per incoming vote on an active poll) — grown
        // only when the option count actually changes, instead of a fresh
        // int[]/boolean[] on every single vote tick. See countVotes(...,out)
        // overload and bindPollOnly() below.
        int[] pollCountsScratch;
        boolean[] pollMyVoteScratch;
        // PERF #8b: last hardware-layer type actually applied to canvasView.
        // -1 means "unknown / force re-apply" (fresh holder). Lets
        // bindCanvasMessage() skip the setLayerType() call entirely when
        // this holder's hw-layer need hasn't changed since its last bind —
        // the common case while scrolling (most adjacent bubbles share the
        // same image/video/reactions-or-not shape). Avoids redundant
        // texture-transition churn, which is real per-frame GPU work and,
        // on RecyclerView items that flip type on rapid successive rebinds
        // (e.g. several rows rebinding at once when a new message arrives),
        // was a source of the reaction-badge flicker/junk on send/receive.
        int lastCanvasLayerType = -1;
        /** v448: true while this holder may have an entry in ExpiryTickManager. Set on every
         *  register(); cleared by our own unregister + onFinish. It is a SUPERSET of "manager
         *  has an entry" (the manager can drop an entry on its own, e.g. finish), so a stale
         *  true only costs one harmless no-op unregister — a false-while-registered is impossible. */
        boolean expiryRegistered = false;
        // Canvas replacement for item_date_separator.xml's tv_date_label —
        // non-null only for TYPE_DATE_SEPARATOR holders. tvDateHeader below
        // is unused dead-fallback state, same status as tvMessage/etc. are
        // for TYPE_CANVAS_SENT/RECEIVED holders.
        com.callx.app.conversation.canvas.DateSeparatorCanvasView dateSeparatorView;
        TextView     tvDateHeader;   // date separator chip (Today / Yesterday / MMM d) — legacy fallback, unreachable
        ImageView    ivImage;
        // Feature: Voice Caption on Photo — overlay sitting exactly on top
        // of ivImage (same 180x180dp slot in content_frame's FrameLayout),
        // shown only for image messages carrying m.voiceUrl. See
        // isCanvasEligible()'s image branch for why these route here
        // instead of Canvas, and bindMessage()'s "image" case for the bind.
        // Feature: Voice Caption on Photo — WhatsApp-style caption strip on
        // the legacy image bubble. See bindImageCaptionOnLegacyBubble().
        View      viewImageCaptionScrim;
        TextView  tvImageCaption;
        TextView     tvStatus;   // tv_status in both item layouts
        // Manual media download overlay (WhatsApp-style) — received images only.
        // Null in item_message_sent.xml (sender already has the local file).
        android.widget.FrameLayout fl_download_overlay;
        LinearLayout ll_download_pill;
        ImageView    iv_download_icon;
        ProgressBar  pb_download_spinner;
        TextView     tv_download_size;

        // ASYNC PrecomputedTextCompat staleness guard — bumped on every
        // full text-bind AND on recycle (see onViewRecycled). A pending
        // background precompute result is only applied if this still
        // matches the token it captured at dispatch time.
        volatile int textBindToken = 0;

        // WHATSAPP-STYLE HEIGHT CACHE: Track the Message object currently
        // bound to this holder so we can cache its measured height on recycle.
        Message boundMessage = null;

        // PERF: last bubble-background state actually applied to llBubble —
        // -1 means "unknown / force re-apply" (fresh holder, or last bind
        // was a bubbleless media message). Lets bindMessage() skip
        // applyBubbleOwned()+setBackground() entirely when this holder's
        // hasReply state hasn't changed since its last bind (the common
        // case while scrolling — sent/received view type never changes for
        // a given recycled holder, only hasReply can flip).
        int lastBubbleReplyState = -1;

        // ULTRA PERF (bubble drawable): this holder's own private
        // GradientDrawable, allocated ONCE here and never shared with any
        // other View. Wires up ChatThemeManager.applyBubbleOwned() (which
        // already existed but was never called from anywhere — the adapter
        // was still going through the old applyBubble()+mutate() path,
        // which allocates a brand-new GradientDrawable ConstantState copy
        // on every single bubble's first bind after recycle — i.e. on
        // every message visible the moment a chat screen opens). Because
        // this instance belongs exclusively to this holder for its entire
        // lifetime, rebinding it is just setColor()+setCornerRadii() on
        // the existing object — zero allocation, on chat-open and on
        // every scroll-triggered rebind alike.
        // Assigned in the full VH(View) constructor only (null on lean date/hidden holders, which never use it).
        android.graphics.drawable.GradientDrawable ownedBubbleDrawable;

        // ULTRA-OPT ("someone is replying to this" glow): same shared-vs-
        // owned issue as the bubble background above. The old code called
        // ContextCompat.getDrawable(ctx, R.drawable.bg_reply_target_highlight)
        // fresh every single time isReplyTarget was true — a real inflate
        // (new Drawable + its ConstantState) on every bind where the glow
        // is active, unconditionally re-checked on every full bindMessage()
        // call (every recycle), not just when the state actually flips.
        // This holder now inflates the drawable ONCE, lazily (most holders
        // never show this glow at all, since it only lights up for the one
        // message currently being replied to — no reason to pay for it
        // up front), and reuses that same instance for the rest of the
        // holder's lifetime; the framework re-applies bounds automatically
        // whenever setForeground() runs, so — unlike the bubble background
        // — no per-View mutate() copy is needed here even though the
        // Drawable itself is stateful, because it's never shared with any
        // other View. A separate last-applied flag skips the setForeground()
        // call entirely when the reply-target state hasn't changed since
        // the previous bind, avoiding a redundant invalidate/draw pass on
        // the (very common) case of no reply-target activity at all.
        android.graphics.drawable.Drawable ownedReplyTargetDrawable;
        int lastReplyTargetState = -1; // -1 unknown, 0 = off, 1 = on

        // ── ViewStub refs — each replaced in-place on first inflate ──────────
        // After inflate() the stub removes itself from the view tree;
        // we null the field to signal "already inflated" to ensure*Inflated().
        android.view.ViewStub stubVideo;
        android.view.ViewStub stubAudio;
        android.view.ViewStub stubFile;
        android.view.ViewStub stubPoll;
        android.view.ViewStub stubLinkPreview;
        android.view.ViewStub stubReelShare;
        android.view.ViewStub stubContact;
        android.view.ViewStub stubLocation;

        // ── Heavy view refs — null until their stub is inflated ──────────────
        LinearLayout llAudio, llFile;
        ImageButton  btnPlayPause;
        ImageView    btnDownload;
        // FIX: AudioWaveformView — pre-rendered bitmap waveform, wired for live progress updates
        com.callx.app.chat.ui.AudioWaveformView seekAudio;
        TextView     tvAudioDur;
        // Feature 4: playback speed chip (1x → 1.5x → 2x → 0.5x → 1x)
        TextView     btnAudioSpeed;
        // SwipeReplySystem v1: reply preview views
        LinearLayout llReplyPreview;
        View         viewReplyQuoteBar;
        int          lastReplyTintKey;      // sender colour (+night bit) currently applied to the quote block
        TextView     tvReplySender, tvReplyText;
        ImageView    ivReplyThumb;
        // Reactions row (ll_reactions / tv_reactions in both item layouts)
        LinearLayout llReactions;
        TextView     tvReactions;
        // POLISH: Video — proper FrameLayout with thumbnail + play overlay
        android.widget.FrameLayout flVideo;
        ImageView    ivVideoThumb;
        TextView     tvDuration;
        // POLISH: Link preview card — visible only for text messages with URLs
        LinearLayout llLinkPreview;
        TextView     tvLinkTitle, tvLinkDomain;
        ImageView    ivLinkThumb;
        // ── Reel share card ──
        LinearLayout llReelShare;
        ImageView    ivReelShareThumb;
        ImageView    ivReelShareAvatar;
        TextView     tvReelShareUsername, tvReelShareCaption;
        // ── Contact share card ──
        android.view.View llContact;
        // ── Location share card ──
        android.view.View llLocation;
        // ── Disappearing messages ──
        TextView                  tvExpiry;
        // ── Polls ──
        LinearLayout llPoll, llPollOptions;
        TextView     tvPollQuestion, tvPollTotalVotes, tvPollStatusBadge, tvPollSubtitle;
        ImageView    ivPollIcon;
        // "Currently viewing this message" live dot (per-message granularity)
        View         viewSeenDot;
        // "Currently playing this voice note / video" live badge (sibling
        // of viewSeenDot above, but for playback instead of scroll position)
        TextView     tvListeningBadge;
        // PERF: bubble background container — was looked up via
        // itemView.findViewById() on every single bindMessage() call (i.e.
        // every text/image/audio row, every bind). Cached here instead since
        // it's the hottest path in the adapter.
        View         llBubble;
        // ── Multi-image grouping (WhatsApp-style grid) ──
        LinearLayout llMediaGroup;
        // ── Quick Forward Button ──
        com.callx.app.conversation.canvas.ForwardNeonView btnQuickForward;
        android.view.ViewStub vsQuickForward;
        Message fwdMsg;
        boolean fwdListenerSet;
        // ── Forwarded label ("↪ Forwarded from X") ──
        TextView tvForwarded;

        // PERF: the following are for the rarer system-row layouts
        // (status_seen / reel_seen / call_entry). They used to be looked
        // up with itemView.findViewById() inside the bind*Bubble() methods
        // on every bind. Cached here instead — null on layouts that don't
        // contain them, which is fine since those bind methods are never
        // called for the wrong view type.
        de.hdodenhof.circleimageview.CircleImageView ivStatusSeenAvatar;
        View      flStatusSeenThumb;
        ImageView ivStatusSeenThumb, ivStatusSeenEye;
        TextView  tvStatusSeenName, tvStatusSeenTime;

        de.hdodenhof.circleimageview.CircleImageView ivReelSeenAvatar;
        View      flReelSeenThumb;
        ImageView ivReelSeenThumb, ivReelSeenPlay;
        TextView  tvReelSeenName, tvReelSeenTime;

        TextView  tvCallEntryIcon, tvCallEntryLabel, tvCallEntryTime;
        View      llCallEntryRoot, llCallEntryPill;

        /** Lean holder for plain custom-View rows (date/system chip, hidden): nothing to look up. */
        VH(@NonNull View v, boolean lean) {
            super(v);
        }

        VH(@NonNull View v) {
            super(v);
            ownedBubbleDrawable = com.callx.app.utils.ChatThemeManager.newOwnedBubbleDrawable();
            tvMessage      = v.findViewById(R.id.tv_message);
            tvTime         = v.findViewById(R.id.tv_time);
            tvSenderName   = v.findViewById(R.id.tv_sender_name);
            tvDateHeader   = null; // removed from item layouts — date chip is now a separate ViewHolder type
            ivImage        = v.findViewById(R.id.iv_image);
            // Feature: Voice Caption on Photo — overlay views on top of ivImage
            // v425 PERF: these five are now behind a ViewStub (null until
            // ensureLegacyVoiceOverlay() inflates it) — see layout_msg_voice_on_image.xml.
            stubVoiceOnImage      = v.findViewById(R.id.stub_voice_on_image);
            viewImageCaptionScrim = null;
            tvImageCaption        = null;
            fl_download_overlay = v.findViewById(R.id.fl_download_overlay);
            ll_download_pill    = v.findViewById(R.id.ll_download_pill);
            iv_download_icon    = v.findViewById(R.id.iv_download_icon);
            pb_download_spinner = v.findViewById(R.id.pb_download_spinner);
            tv_download_size    = v.findViewById(R.id.tv_download_size);
            llMediaGroup   = v.findViewById(R.id.ll_media_group);
            tvStatus       = v.findViewById(R.id.tv_status);
            // ── ViewStub bindings — heavy child layouts inflate only on demand ──
            stubVideo       = v.findViewById(R.id.stub_video);
            stubAudio       = v.findViewById(R.id.stub_audio);
            stubFile        = v.findViewById(R.id.stub_file);
            stubPoll        = v.findViewById(R.id.stub_poll);
            stubLinkPreview = v.findViewById(R.id.stub_link_preview);
            stubReelShare   = v.findViewById(R.id.stub_reel_share);
            stubContact     = v.findViewById(R.id.stub_contact);
            stubLocation    = v.findViewById(R.id.stub_location);
            // Heavy child refs start null; populated by ensure*Inflated() below
            llAudio = null; btnPlayPause = null; seekAudio = null; tvAudioDur = null; btnAudioSpeed = null;
            llFile  = null; tvFileName   = null; btnDownload = null;
            flVideo = null; ivVideoThumb = null; tvDuration  = null;
            llLinkPreview = null; tvLinkTitle = null; tvLinkDomain = null; ivLinkThumb = null;
            llPoll = null; llPollOptions = null; tvPollQuestion = null;
            tvPollTotalVotes = null; tvPollStatusBadge = null; tvPollSubtitle = null;
            ivPollIcon = null;
            // SwipeReplySystem v1
            llReplyPreview = v.findViewById(R.id.ll_reply_preview);
            viewReplyQuoteBar = v.findViewById(R.id.view_reply_quote_bar);
            tvReplySender  = v.findViewById(R.id.tv_reply_sender);
            tvReplyText    = v.findViewById(R.id.tv_reply_text);
            ivReplyThumb   = v.findViewById(R.id.iv_reply_thumb);
            if (ivReplyThumb != null) {
                if (sReplyThumbCornerPx < 0f) {
                    sReplyThumbCornerPx = REPLY_THUMB_CORNER_DP
                            * v.getResources().getDisplayMetrics().density;
                }
                ivReplyThumb.setOutlineProvider(REPLY_THUMB_OUTLINE);
                ivReplyThumb.setClipToOutline(true);
            }
            // Reactions
            llReactions    = v.findViewById(R.id.ll_reactions);
            tvReactions    = v.findViewById(R.id.tv_reactions);
            // Disappearing messages
            tvExpiry       = v.findViewById(R.id.tv_expiry);
            // PERF: these are rarely shown — GONE by default avoids measure cost
            if (tvExpiry != null) tvExpiry.setVisibility(android.view.View.GONE);
            viewSeenDot       = v.findViewById(R.id.view_seen_dot);
            tvListeningBadge  = v.findViewById(R.id.tv_listening_badge);
            llBubble          = v.findViewById(R.id.ll_bubble);
            vsQuickForward    = v.findViewById(R.id.vs_quick_forward);   // v1202: inflated on first forwardable message
            btnQuickForward   = v.findViewById(R.id.btn_quick_forward);
            tvForwarded       = v.findViewById(R.id.tv_forwarded);

            // System-row layouts (status_seen / reel_seen / call_entry) —
            // these IDs only exist on their respective layouts, so they'll
            // simply resolve to null on the other view types. That's fine:
            // the bind*Bubble() method for one type never runs against a
            // VH inflated from a different type's layout.
            ivStatusSeenAvatar = v.findViewById(R.id.iv_status_seen_avatar);
            flStatusSeenThumb  = v.findViewById(R.id.fl_status_seen_thumb);
            ivStatusSeenThumb  = v.findViewById(R.id.iv_status_seen_thumb);
            ivStatusSeenEye    = v.findViewById(R.id.iv_status_seen_eye);
            tvStatusSeenName   = v.findViewById(R.id.tv_status_seen_name);
            tvStatusSeenTime   = v.findViewById(R.id.tv_status_seen_time);

            ivReelSeenAvatar = v.findViewById(R.id.iv_reel_seen_avatar);
            flReelSeenThumb  = v.findViewById(R.id.fl_reel_seen_thumb);
            ivReelSeenThumb  = v.findViewById(R.id.iv_reel_seen_thumb);
            ivReelSeenPlay   = v.findViewById(R.id.iv_reel_seen_play);
            tvReelSeenName   = v.findViewById(R.id.tv_reel_seen_name);
            tvReelSeenTime   = v.findViewById(R.id.tv_reel_seen_time);

            tvCallEntryIcon  = v.findViewById(R.id.tv_call_entry_icon);
            tvCallEntryLabel = v.findViewById(R.id.tv_call_entry_label);
            tvCallEntryTime  = v.findViewById(R.id.tv_call_entry_time);
            llCallEntryRoot  = v.findViewById(R.id.ll_call_entry_root);
            llCallEntryPill  = v.findViewById(R.id.ll_call_entry_pill);
        }
    }
    // v1372: legacy bindViewOnceSent / bindViewOnceSentWaiting / bindViewOnceExpired removed (unreachable).

    private static String buildTypeHint(String type) {
        if (type == null) return "Tap to open";
        switch (type) {
            case "image": return "📷  Photo · Tap to open";
            case "multi_media": return "📷  Photos · Tap to open";
            case "video": return "🎬  Video · Tap to open";
            case "audio": return "🎵  Audio · Tap to open";
            case "file":  return "📄  File · Tap to open";
            case "contact":  return "📇  Contact · Tap to view";
            case "location": return "📍  Location · Tap to open";
            default:      return "Tap to open";
        }
    }

    /** Callback interface — ChatActivity implements this to wire ViewOnceController. */
    public interface ViewOnceOpenListener {
        void onOpenViewOnce(com.callx.app.models.Message message);
    }

    private ViewOnceOpenListener viewOnceOpenListener;

    public void setViewOnceOpenListener(ViewOnceOpenListener l) {
        this.viewOnceOpenListener = l;
    }

    /**
     * Feature 3: Callback interface — ChatActivity implements this to handle revoke confirmation dialog.
     * Called when sender long-presses their pending lock bubble.
     */
    public interface ViewOnceRevokeListener {
        void onRevokeViewOnce(com.callx.app.models.Message message);
    }

    private ViewOnceRevokeListener viewOnceRevokeListener;

    public void setViewOnceRevokeListener(ViewOnceRevokeListener l) {
        this.viewOnceRevokeListener = l;
    }



    public void setOnSeenByClickListener(java.util.function.Consumer<com.callx.app.models.Message> l) {
        this.seenByClickListener = l;
    }

    /**
     * PERF FIX (v341): this used to call notifyDataSetChanged() on every
     * call — a full rebind (destroy+recreate every visible ViewHolder,
     * losing in-flight item animations) triggered whenever GroupChatActivity
     * syncs member photos.
     *
     * Traced where `memberPhotos` is actually read: nowhere. bindSeenByStrip()
     * below is a no-op stub ("canvas view renders its own read-by overlay —
     * no extra work needed here") — the seen-by-strip avatar rendering this
     * field's javadoc/call-site comment ("Keep pagingAdapter in sync so
     * avatar circles in 'Seen by' strip stay fresh", see GroupChatActivity)
     * describes was never actually wired up. So the notify was forcing a
     * full-list rebind for a field the bind path never consumes — zero
     * visual effect, all of the cost.
     *
     * The field is still stored (and the public setter kept, so the
     * existing GroupChatActivity call site keeps compiling) in case a
     * future pass finishes that seen-by-avatar wiring — but that work
     * should call notifyItemChanged(pos, PAYLOAD) targeted at just the
     * affected sent-message rows once it reads memberPhotos in bind, not
     * reintroduce a blanket notifyDataSetChanged() here.
     *
     * NOTE: the 20dp group SENDER avatar on received rows does NOT go
     * through this setter — it reads groupMemberPhotos (setGroupMemberPhotos())
     * and refreshes via onMemberPhotosChanged() + PAYLOAD_GROUP_SENDER.
     *
     * UPDATE (v437): the seen-by avatar strip described above IS wired now
     * (bindSeenByAvatars), but it reads groupMemberPhotos too (same live map,
     * same TIER_INLINE bitmaps as the sender avatar) and refreshes through
     * onMemberPhotosChanged() + PAYLOAD_READ_BY — so this legacy field is
     * still unused, and this setter is still a stored-only no-op.
     */
    public void setMemberPhotos(java.util.Map<String, String> photos) {
        this.memberPhotos = photos;
    }
}
