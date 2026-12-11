package com.callx.app.conversation.controllers;

import android.animation.Animator;
import android.app.Activity;
import android.animation.AnimatorListenerAdapter;
import android.os.Handler;
import android.os.Looper;
import android.os.Trace;
import android.view.View;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.view.ViewGroup;
import android.view.ViewStub;

import com.callx.app.utils.ChatIoExecutor;
import com.callx.app.conversation.canvas.EmojiBurstCanvasView;
import com.callx.app.models.Message;

/**
 * ChatEmojiBurstController — big emoji pop-up, re-enabled with an
 * "ultra advanced" performance-safe implementation.
 *
 * WHY THE ORIGINAL WAS RIPPED OUT: the earlier version animated the burst
 * view on every onChildAdded — including the 30-message backlog replay that
 * fires the instant a chat is opened — and it re-inflated/re-measured things
 * on the main thread while the RecyclerView was doing its first layout +
 * scroll-to-bottom pass. That's exactly the kind of main-thread contention
 * that causes scroll jank on open. This version fixes all of that, and this
 * pass additionally strips every avoidable allocation and regex hit out of
 * the hot per-message path:
 *
 *  1. RECENCY GUARD — a message only qualifies for a burst if it arrived
 *     within RECENT_WINDOW_MS of "now". Historical backlog messages that
 *     stream in via onChildAdded when a chat is opened (or via delta sync)
 *     all carry OLD timestamps, so they're silently skipped. Zero cost:
 *     one long subtraction, no reflection, no view work.
 *
 *  2. SELF-MESSAGE GUARD — only the partner's incoming messages trigger it;
 *     your own echoed-back sends never do. Checked before any string work.
 *
 *  3. REGEX-FREE, ALLOCATION-FREE EMOJI DETECTION — the previous version
 *     ran String.replace()/replaceAll() (which COMPILES A NEW REGEX on
 *     every single call) and then, per character, allocated a substring
 *     and ran it through Pattern.matcher(...).matches(). That's a fresh
 *     Matcher + regex traversal for every codepoint of every incoming
 *     message. isEmojiOnly() now does one raw single-pass scan over the
 *     string's codepoints with plain integer range comparisons — no
 *     Pattern, no Matcher, no substring, no intermediate String at all.
 *
 *  4. CANVAS-RENDERED, SINGLE REUSED VIEW — no inflate, no allocation per
 *     burst. This talks to a plain custom View (EmojiBurstCanvasView) that
 *     paints the emoji with one canvas.drawText() call instead of a
 *     TextView, so changing the emoji is just an invalidate() — no
 *     Editable/StaticLayout rebuild, and critically no requestLayout(),
 *     since the view's size never depends on its content.
 *
 *  5. ZERO PER-BURST OBJECT CHURN — the interpolator, both animator
 *     listeners, and the hide Runnable are all built ONCE as final fields
 *     and reused for every burst, instead of `new`-ing a fresh
 *     OvershootInterpolator + AnimatorListenerAdapter + lambda every time
 *     an emoji arrives. The resolved EmojiBurstCanvasView reference is
 *     cached too (it can't change during the Activity's lifetime), so
 *     view()/getBinding() is only ever walked once. Less garbage means
 *     fewer GC pauses competing with scroll frames.
 *
 *  6. NO EXPLICIT HARDWARE LAYER — the previous pass toggled
 *     LAYER_TYPE_HARDWARE on/off around every burst. That's the right move
 *     for a view with an expensive onDraw() (e.g. a bitmap or complex
 *     canvas work), because it caches the rendered content in an offscreen
 *     texture so later frames are pure compositing. But this view's
 *     onDraw() is a single canvas.drawText() call — building/destroying an
 *     offscreen texture on every burst costs more than it saves. On a
 *     hardware-accelerated window (virtually all Android apps), the
 *     scaleX/scaleY/alpha ViewPropertyAnimator already drives the View's
 *     RenderNode as GPU transform + alpha uniforms without re-invoking
 *     onDraw() per frame, REGARDLESS of an explicit layer — so dropping
 *     setLayerType() entirely removes pure overhead with no animation-
 *     smoothness cost.
 *
 *  7. ONE ViewPropertyAnimator CHAIN — no ObjectAnimator/AnimatorSet
 *     allocation, no property-reflection lookups. Every call cancels the
 *     previous chain first so rapid-fire emoji spam can never stack
 *     animators or leak handlers.
 *
 *  8. COOLDOWN — a 4-second minimum gap between bursts, independent of the
 *     animation's own lifecycle, so a partner spamming emoji can't queue
 *     up dozens of pending pop-ups.
 *
 *  9. ISOLATED FROM CHAT LAYOUT — the burst view lives in the outer
 *     FrameLayout as an independent, match_parent sibling of the
 *     RecyclerView (see activity_chat.xml). Its own size is fixed and
 *     content-independent (EmojiBurstCanvasView#onMeasure), and FrameLayout
 *     measures siblings independently anyway, so nothing here ever triggers
 *     a measure/layout pass on the message list — smooth scrolling is
 *     completely unaffected.
 *
 * v1402 (zero cost at rest):
 *  A. The burst view is a ViewStub (stub_emoji_burst), inflated on a BACKGROUND thread the first time a burst is
 *     actually due. A chat open that never sees a partner emoji-only message holds no burst view, Paint or metrics.
 *  B. The qualification test ({@link #isBurstCandidate}) is static and runs on the decrypt thread, so the main thread
 *     never touches (or even constructs) this controller for ordinary messages / the backlog replay.
 *  C. The view is a fixed centered square, not match_parent: the scale/fade animation only damages that square.
 *     A hardware layer is held ONLY while a burst plays (square texture, a few MB) so every frame is a texture
 *     composite instead of re-drawing the 128sp colour glyph; it is dropped when the burst ends.
 *  D. Detection covers keycaps, ⌚ ▶ ‼ ™ ©, flag-subdivision tags, mahjong/cards; several emoji auto-fit the square.
 *
 * v1404 (first-burst + animation final pass):
 *  E. NO AsyncLayoutInflater / XML parse: the burst view is a single childless custom View, so it is now constructed
 *     directly with {@code new EmojiBurstCanvasView(activity)} on ChatIoExecutor (the constructor still pays the
 *     colour-emoji font load off the main thread). It no longer queues behind the recording-bar stub inflates on
 *     the shared AsyncLayoutInflater thread, and the 400 ms synchronous-inflate fallback is gone. Main thread only
 *     does the stub->view addView swap (one layout pass, first burst only).
 *  F. NATIVE INTERPOLATOR: OvershootInterpolator is a Java-only interpolator, which forces ViewPropertyAnimator onto
 *     the UI-thread ValueAnimator path. PathInterpolator(0.34, 1.56, 0.64, 1) is the same overshoot curve but is
 *     one of the interpolators RenderThread can run natively, so pop-in is driven off the main thread.
 *  G. 240dp square (was 300dp): the hardware layer texture drops ~36% (xxxhdpi ~5.8 MB -> ~3.7 MB) per burst.
 *  H. INVISIBLE at rest (was VISIBLE + alpha 0): a hidden burst view is skipped by draw/hit-test entirely. INVISIBLE
 *     <-> VISIBLE only invalidates (never GONE), so still no parent relayout.
 *
 * Net effect: the feature is fully back, animating only for a genuinely
 * new, genuinely partner, genuinely emoji-only message at most once every
 * 4 seconds — with a detection path that touches zero regex/allocation and
 * a render/animation path that allocates nothing per burst at all.
 */
public class ChatEmojiBurstController {

    /** Ignore onChildAdded events for messages older than this — filters out
     *  the initial backlog/delta-sync replay so opening a chat never fires it. */
    private static final long RECENT_WINDOW_MS = 8_000L;

    /** v1404: window for messages that arrive AFTER the initial replay finished (genuinely live). Wide on purpose: the
     *  timestamp is the SENDER's clock, so a partner whose clock runs up to a minute behind must still burst. */
    private static final long LIVE_WINDOW_MS = 60_000L;

    /** v1404: before the replay finishes, a timestamp more than this in the FUTURE is a fast partner clock, not a fresh
     *  message — without this guard {@code now - ts} goes negative and an old backlog emoji passed the recency test. */
    private static final long FUTURE_SKEW_MS = 5_000L;

    /** Minimum gap between two bursts, regardless of how many emoji arrive. */
    private static final long COOLDOWN_MS = 4_000L;

    private static final long POP_IN_MS   = 220L;
    private static final long HOLD_MS     = 650L;
    private static final long POP_OUT_MS  = 260L;

    /** Cap on how many emoji "units" a message may contain and still qualify. */
    private static final int MAX_EMOJI_UNITS = 12;

    /** Upfront O(1) length guard, checked before the per-codepoint scan. */
    private static final int MAX_RAW_LENGTH = 64;

    /** Interpolators are stateless — one shared instance for every burst. Native (RenderThread-runnable) overshoot. */
    private static final Interpolator POP_IN_INTERPOLATOR = new PathInterpolator(0.34f, 1.56f, 0.64f, 1f);

    private final ChatActivityDelegate delegate;
    private final Activity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private long lastBurstAtMs = 0L;
    private boolean hidePending = false;

    /** Null until the stub has been inflated (first burst of this chat session). */
    private EmojiBurstCanvasView cachedView;
    private boolean inflating;
    private String pendingEmoji;   // latest emoji waiting for the async inflate

    private final Runnable hideRunnable = this::playHideAnimation;
    /** v1403: Animator.cancel() fires onAnimationEnd too; callbacks must ignore that cancel-triggered "end". */
    private boolean animCancelled;

    /** v1403: false until the chat's first frame + enter transition are done; a burst due earlier waits (see markReady). */
    private boolean ready;
    private Message deferredMsg;

    private final Animator.AnimatorListener popInListener = new AnimatorListenerAdapter() {
        @Override public void onAnimationCancel(Animator animation) { animCancelled = true; }
        @Override public void onAnimationEnd(Animator animation) {
            if (animCancelled) { animCancelled = false; return; }
            hidePending = true;
            mainHandler.postDelayed(hideRunnable, HOLD_MS);
        }
    };
    private final Animator.AnimatorListener popOutListener = new AnimatorListenerAdapter() {
        @Override public void onAnimationCancel(Animator animation) { animCancelled = true; }
        @Override public void onAnimationEnd(Animator animation) {
            if (animCancelled) { animCancelled = false; return; }
            final EmojiBurstCanvasView v = cachedView;
            if (v == null) return;
            // Alpha stays the only show/hide mechanism (no GONE -> no parent relayout).
            v.setAlpha(0f);
            v.clearEmoji();
            v.setLayerType(View.LAYER_TYPE_NONE, null);   // drop the burst-only texture
            v.setVisibility(View.INVISIBLE);              // v1404: hidden views skip draw + hit-test (no relayout)
        }
    };

    public ChatEmojiBurstController(ChatActivityDelegate delegate, Activity activity) {
        this.delegate = delegate;
        this.activity = activity;
    }

    public void release() {
        mainHandler.removeCallbacksAndMessages(null);
        hidePending = false;
        inflating = false;
        pendingEmoji = null;
        deferredMsg = null;
        final EmojiBurstCanvasView v = cachedView;
        if (v != null) {
            v.animate().cancel();
            animCancelled = false;
            v.setAlpha(0f);
            v.clearEmoji();
            v.setLayerType(View.LAYER_TYPE_NONE, null);
            v.setVisibility(View.INVISIBLE);
        }
    }

    /**
     * Static, allocation-free qualification test — meant for the decrypt/IO thread (text is only readable after
     * decrypt). Cheapest checks first: type, sender, freshness, length, then the codepoint scan.
     */
    public static boolean isBurstCandidate(Message m, String currentUid) {
        return isBurstCandidate(m, currentUid, false);
    }

    /**
     * v1404: {@code live} = the chat's initial history/delta replay has finished, so this message really just arrived.
     * Live: only reject genuinely stale ones (reconnect re-sync), with a wide window that tolerates sender clock skew.
     * Not live (open-time replay): strict window on BOTH sides, so neither a slow nor a fast partner clock can turn an
     * old backlog emoji into a burst.
     */
    public static boolean isBurstCandidate(Message m, String currentUid, boolean live) {
        if (m == null) return false;
        if (m.type != null && !"text".equals(m.type)) return false;
        if (m.senderId == null || m.senderId.equals(currentUid)) return false;
        final Long ts = m.timestamp;
        if (ts == null) return false;
        final long age = System.currentTimeMillis() - ts;
        if (live) {
            if (age > LIVE_WINDOW_MS) return false;
        } else if (age > RECENT_WINDOW_MS || age < -FUTURE_SKEW_MS) {
            return false;
        }
        return m.text != null && isEmojiOnly(m.text);
    }

    /** Main thread. Call ONLY for messages that passed {@link #isBurstCandidate}. */
    public void onMessageReceived(Message m) {
        if (m == null || m.text == null) return;
        if (!ready) { deferredMsg = m; return; }   // chat still opening: never compete with its first frames
        final long now = System.currentTimeMillis();
        if (now - lastBurstAtMs < COOLDOWN_MS) return;
        lastBurstAtMs = now;
        showBurst(m.text.trim());   // String.trim() returns the same instance when nothing is trimmed
    }

    /**
     * v1403: the chat's first frame + enter transition are done. A burst that came due while it was still opening
     * (backlog / fresh message at open) plays now, if it is still recent. Main thread; idempotent.
     */
    public void markReady() {
        if (ready) return;
        ready = true;
        final Message d = deferredMsg;
        deferredMsg = null;
        if (d != null && d.timestamp != null
                && (System.currentTimeMillis() - d.timestamp) <= LIVE_WINDOW_MS) {   // already passed isBurstCandidate
            onMessageReceived(d);
        }
    }

    private void showBurst(String emoji) {
        final EmojiBurstCanvasView v = cachedView;
        if (v == null) {
            pendingEmoji = emoji;      // latest wins; played the moment the view exists
            if (!inflating) startInflate();
            return;
        }
        play(v, emoji);
    }

    private void startInflate() {
        final ViewStub stub = delegate != null && delegate.getBinding() != null
                ? delegate.getBinding().stubEmojiBurst : null;
        if (stub == null || stub.getParent() == null) {
            // Already swapped in by an earlier burst (or no binding): resolve the view directly.
            adoptInflated();
            return;
        }
        inflating = true;
        final Activity a = activity;
        // v1404: one childless custom View — build it directly off-main (no XML parse, no shared inflater thread).
        ChatIoExecutor.execute(() -> {
            EmojiBurstCanvasView built = null;
            Trace.beginSection("emojiBurst.build");   // v1404: Perfetto marker (no-op cost when tracing is off)
            try { built = new EmojiBurstCanvasView(a); } catch (Throwable ignored) { /* main-thread fallback below */ }
            finally { Trace.endSection(); }
            final EmojiBurstCanvasView result = built;
            mainHandler.post(() -> swapIn(stub, result));
        });
    }

    /** Main thread: replaces the stub with the (already constructed) view, exactly like ViewStub.inflate() would. */
    private void swapIn(ViewStub stub, EmojiBurstCanvasView built) {
        Trace.beginSection("emojiBurst.swapIn");
        try { swapInImpl(stub, built); } finally { Trace.endSection(); }
    }

    private void swapInImpl(ViewStub stub, EmojiBurstCanvasView built) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) { inflating = false; pendingEmoji = null; return; }
        if (cachedView != null) { inflating = false; return; }
        final ViewGroup parent = stub.getParent() instanceof ViewGroup ? (ViewGroup) stub.getParent() : null;
        if (parent == null) { adoptInflated(); return; }   // stub already gone: pick up the inflated view
        EmojiBurstCanvasView v = built;
        if (v == null) {
            try { v = new EmojiBurstCanvasView(activity); } catch (Throwable t) { inflating = false; pendingEmoji = null; return; }
        }
        final int index = parent.indexOfChild(stub);
        final int inflatedId = stub.getInflatedId();
        v.setId(inflatedId != View.NO_ID ? inflatedId : com.callx.app.chat.R.id.tv_emoji_burst);
        v.setAlpha(0f);
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        v.setVisibility(View.INVISIBLE);   // measured/laid out once now, then only INVISIBLE <-> VISIBLE (never GONE)
        final ViewGroup.LayoutParams lp = stub.getLayoutParams();
        parent.removeViewInLayout(stub);
        if (lp != null) parent.addView(v, index, lp); else parent.addView(v, index);
        onInflated(v);
    }

    private void adoptInflated() {
        final View v = delegate != null && delegate.getBinding() != null
                ? delegate.getBinding().getRoot().findViewById(com.callx.app.chat.R.id.tv_emoji_burst) : null;
        if (v instanceof EmojiBurstCanvasView) onInflated(v);
        else { inflating = false; pendingEmoji = null; }
    }

    private void onInflated(View inflated) {
        inflating = false;
        if (!(inflated instanceof EmojiBurstCanvasView)) { pendingEmoji = null; return; }
        if (cachedView == null) {
            cachedView = (EmojiBurstCanvasView) inflated;
            cachedView.setAlpha(0f);
        }
        final String e = pendingEmoji;
        pendingEmoji = null;
        if (e != null && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            play(cachedView, e);
        }
    }

    private void play(EmojiBurstCanvasView v, String emoji) {
        Trace.beginSection("emojiBurst.play");
        try { playImpl(v, emoji); } finally { Trace.endSection(); }
    }

    private void playImpl(EmojiBurstCanvasView v, String emoji) {
        // Cancel anything in flight so rapid messages never stack animators or leave a duplicate hide callback.
        if (hidePending) {
            mainHandler.removeCallbacks(hideRunnable);
            hidePending = false;
        }
        v.animate().cancel();
        animCancelled = false;   // the cancel above (if any) already delivered its callbacks synchronously

        v.setEmoji(emoji);
        // Square texture held only for the burst: every animation frame is a composite, not a glyph re-draw.
        v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        v.setAlpha(0f);
        v.setScaleX(0.35f);
        v.setScaleY(0.35f);
        v.setVisibility(View.VISIBLE);   // v1404: INVISIBLE at rest -> invalidate only, no relayout

        v.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(POP_IN_MS)
                .setInterpolator(POP_IN_INTERPOLATOR)
                .setListener(popInListener)
                .start();
    }

    private void playHideAnimation() {
        hidePending = false;
        final EmojiBurstCanvasView v = cachedView;
        if (v == null) return;
        v.animate()
                .alpha(0f)
                .scaleX(0.6f)
                .scaleY(0.6f)
                .setDuration(POP_OUT_MS)
                .setInterpolator(null)
                .setListener(popOutListener)
                .start();
    }

    /**
     * Single-pass, allocation-free, regex-free emoji-only check. Whitespace, FE0F and ZWJ are skipped in place;
     * keycaps (0-9 # * [FE0F] 20E3) count as one unit; everything else must be in an emoji range.
     */
    private static boolean isEmojiOnly(String raw) {
        final int len = raw.length();
        if (len == 0 || len > MAX_RAW_LENGTH) return false;

        int i = 0;
        int units = 0;
        while (i < len) {
            final int cp = raw.codePointAt(i);
            int next = i + Character.charCount(cp);

            if (Character.isWhitespace(cp) || cp == 0xFE0F || cp == 0x200D || cp == 0x20E3) {
                i = next;
                continue;
            }
            if (cp == '#' || cp == '*' || (cp >= '0' && cp <= '9')) {
                // Only a keycap sequence is an emoji: base [FE0F] 20E3.
                int j = next;
                if (j < len && raw.charAt(j) == 0xFE0F) j++;
                if (j >= len || raw.charAt(j) != 0x20E3) return false;
                next = j + 1;
            } else if (!isEmojiCodePoint(cp)) {
                return false;
            }
            if (++units > MAX_EMOJI_UNITS) return false;
            i = next;
        }
        return units > 0;
    }

    private static boolean isEmojiCodePoint(int cp) {
        return (cp >= 0x1F000 && cp <= 0x1FAFF)       // mahjong/cards/enclosed + pictographs + supplemental
                || (cp >= 0x2600 && cp <= 0x27BF)      // misc symbols + dingbats
                || (cp >= 0x1F1E6 && cp <= 0x1F1FF)    // regional indicators (flags) — also inside the range above
                || (cp >= 0x2190 && cp <= 0x21FF)      // arrows
                || (cp >= 0x2B00 && cp <= 0x2BFF)      // ⬛ ⭐ ⭕ ...
                || (cp >= 0x231A && cp <= 0x23FF)      // ⌚ ⌛ ⌨ ⏏ ⏩ ⏰ ⏳ ...
                || (cp >= 0x25AA && cp <= 0x25FE)      // ▪ ▫ ▶ ◀ ◻ ◼ ◽ ◾
                || (cp >= 0xE0020 && cp <= 0xE007F)    // tag chars (🏴 England / Scotland / Wales)
                || cp == 0x00A9 || cp == 0x00AE        // © ®
                || cp == 0x203C || cp == 0x2049        // ‼ ⁉
                || cp == 0x2122 || cp == 0x2139        // ™ ℹ
                || cp == 0x24C2                        // Ⓜ
                || cp == 0x2934 || cp == 0x2935        // ⤴ ⤵
                || cp == 0x3030 || cp == 0x303D        // 〰 〽
                || cp == 0x3297 || cp == 0x3299;       // ㊗ ㊙
    }
}
