package com.callx.app.cache;

import android.content.Context;
import android.graphics.Bitmap;
import androidx.annotation.Nullable;
import android.widget.ImageView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.Priority;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.RequestOptions;

import com.callx.app.utils.AvatarNetworkQuality;
import com.callx.app.utils.AvatarSizeTier;
import com.callx.app.utils.AvatarUrlBuilder;

/**
 * ChatAvatarBinder — the chat list's (ChatListAdapter / ChatsFragment /
 * GroupMemberAdapter) own thin wrapper around the shared
 * {@link AvatarBinderCore} pipeline in :core.
 *
 * bind()/cancel()/prefetch() used to each carry their own full copy of the
 * L2-check -> Glide-decode -> L2/L3-write-through logic (a second copy of
 * exactly what FollowAvatarBinder in feature-reels also carried) -- that
 * shared shape now lives once in AvatarBinderCore, and this class only
 * supplies what's genuinely chat-specific:
 *   - which cache instance    -- ChatAvatarL2Cache (its own TRIM_MEMORY_MODERATE
 *                                 lifecycle, independent of reels' cache -- see
 *                                 AvatarL2MemoryCache's class doc for why that
 *                                 per-module independence matters)
 *   - which tier(s)           -- TIER (list rows) / TIER_INLINE (canvas-drawn
 *                                 reel-share header)
 *   - bind knobs              -- circle-crop in software (chat rows aren't all
 *                                 CircleImageView), HARDWARE-eligible decode
 *                                 format, dashboard-stats recording
 *
 * bindBitmap() (the canvas-target variant, for MessageBubbleCanvasView which
 * isn't an ImageView Glide can .into()) stays chat-specific since
 * AvatarBinderCore's bind() is ImageView-only -- it still shares the same
 * ChatAvatarL2Cache/L3 entries as bind() above for an identical photo/tier.
 */
public final class ChatAvatarBinder {

    private ChatAvatarBinder() {}

    /**
     * Decode size for this module's avatar bitmaps = AvatarUrlBuilder#tierPx() = tier dp * density bucket = the CDN
     * image's real pixel size (w_<dp>, dpr_<bucket>). v1003: tierPx() itself no longer applies density twice (that
     * made every avatar ~7x too big app-wide), so this just delegates and the whole app shares one definition.
     */
    private static int cdnPx(Context ctx, AvatarSizeTier tier) {
        return AvatarUrlBuilder.tierPx(ctx, tier);
    }

    /**
     * Chat-list row avatar decode size = the EXACT pixel size ChatRowAvatarView draws it at: the 50dp avatar box minus
     * the 1.5dp border on each side = 47dp. v1003: was 50dp, so every draw down-scaled ~137 -> ~129 px (bilinear
     * resample per frame + a softer image + 13% extra bytes). Now the bitmap is blitted 1:1 (no scaling at all).
     */
    private static int rowPx(Context ctx) {
        return Math.max(1, Math.round(ROW_IMAGE_DP * ctx.getResources().getDisplayMetrics().density));
    }

    /** Must equal ChatRowAvatarView's AVATAR_DP - 2 * BORDER_DP. */
    public static final float ROW_IMAGE_DP = 47f;

    /** Chat list row avatar (~50dp, item_chat row) -- SMALL(48) under-resolves it, so this rounds up to MEDIUM(64). */
    private static final AvatarSizeTier TIER = AvatarSizeTier.forViewSizeDp(50);

    /** The exact tier ChatsFragment/ChatListAdapter bind chat list rows at —
     *  callers that need to warm this same cache slot ahead of time (e.g.
     *  AvatarPreWarmWorker's DM pre-warm) should reference this instead of
     *  re-deriving/duplicating the 50dp -> tier mapping themselves. */
    public static AvatarSizeTier tier() {
        return TIER;
    }

    /** Small inline avatars drawn straight onto a canvas (reel-share card
     *  header, 24dp) -- TINY tier, same bucket every other ~24-32dp avatar
     *  in the app shares (see AvatarSizeTier class doc on cross-screen
     *  cache reuse). */
    private static final AvatarSizeTier TIER_INLINE = AvatarSizeTier.forViewSizeDp(24);

    /**
     * v90-equivalent avatar decode format -- same API-level HARDWARE-bitmap
     * gate ChatListAdapter's original bind used (see that class's removed
     * AVATAR_FORMAT doc): PREFER_ARGB_8888 on API 26+ lets Glide promote the
     * decoded+circleCropped bitmap to Bitmap.Config.HARDWARE (zero-copy
     * GPU compositing); PREFER_RGB_565 below that, where HARDWARE bitmaps
     * don't exist.
     */
    public static final DecodeFormat AVATAR_FORMAT =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O
                    ? DecodeFormat.PREFER_ARGB_8888
                    : DecodeFormat.PREFER_RGB_565;

    /** Read-only view over whatever list a screen is scrolling. Extends
     *  AvatarBinderCore's own interface (rather than re-declaring the same
     *  3 methods) so every existing anonymous implementation across
     *  ChatListAdapter/GroupMemberAdapter/etc. keeps compiling unchanged
     *  while also satisfying AvatarBinderCore.prefetch()'s signature. */
    public interface AvatarSource extends com.callx.app.cache.AvatarBinderCore.AvatarSource {}

    /** This module's own L2/L3 cache pair, handed to AvatarBinderCore per
     *  call instead of AvatarBinderCore owning/sharing an instance -- keeps
     *  chat's cache lifecycle fully independent of reels'/any other
     *  module's, same as before this class delegated its plumbing. */
    private static final com.callx.app.cache.AvatarBinderCore.CacheProvider CACHE =
            new com.callx.app.cache.AvatarBinderCore.CacheProvider() {
                @Override public AvatarL2MemoryCache l2(Context ctx) { return ChatAvatarL2Cache.get(ctx); }
                @Override public AvatarL3DiskCache l3(Context ctx) { return ChatAvatarL2Cache.l3(ctx); }
                /** v821: nothing in the app ever reads ChatAvatarL2Cache's L3 -> skip the write on every decode. */
                @Override public boolean l3Readable() { return false; }
            };

    /**
     * v821: the shared canvas-bitmap pipeline (hot strong cache + one request per url + cancel) —
     * lives in :core now; CommunityAvatarBinder uses this same instance (same ChatAvatarL2Cache),
     * so a member shown as a post author / in the member list / as a bubble sender shares entries.
     * v1003: 4 MB hot (~55 row avatars at ~137px ARGB: visible rows + 8-row look-ahead + inline avatars fit),
     * 1.5 MB on RAM-constrained devices.
     */
    static final AvatarBitmapPipeline PIPELINE = new AvatarBitmapPipeline(
            CACHE, AVATAR_FORMAT, /*writeL3=*/false,
            /*hotBytes=*/4 * 1024 * 1024, /*hotBytesLowRam=*/1536 * 1024);

    /** Server-side responsive, version-tagged URL for one row -- thumbUrl-equivalent input, same as the reel owner avatar. */
    public static String url(Context ctx, String photo, long avatarVersion) {
        return com.callx.app.cache.AvatarBinderCore.url(ctx, photo, avatarVersion, TIER);
    }

    /**
     * FIX (advance avatar optimization -- reused from FollowAvatarBinder /
     * this class's own ImageView bind()): canvas-drawn avatars (e.g. the
     * chat reel-share card header, rendered by MessageBubbleCanvasView --
     * NOT an ImageView, so Glide can't .into() it directly) used to go
     * through a flat, un-tiered glide().asBitmap().load(rawUrl)
     * into a plain process-wide LruCache -- no responsive/version-tagged
     * URL (AvatarUrlBuilder#buildResponsive), no L2/L3 tier reuse with the
     * REST of chat's avatars, and none of the CDN/cache-tier analytics
     * every other avatar surface feeds into.
     *
     * This brings the exact same pipeline bind() above already gives
     * ImageView targets to a raw-Bitmap callback instead, so canvas
     * consumers get identical L2 memory fast-path, L2+L3 write-through on
     * a fresh decode, and AvatarCacheAnalytics recording -- sharing the
     * SAME ChatAvatarL2Cache entries an ImageView-bound avatar for the
     * same photo/tier would have populated (e.g. the legacy non-canvas
     * reel-share ViewHolder path, which now also calls bind() with
     * TIER_INLINE -- see MessagePagingAdapter).
     */
    public interface BitmapCallback extends AvatarBitmapPipeline.Callback {
        @Override void onBitmap(Bitmap bitmap);
    }

    public static void bindBitmap(Context ctx, String photo, long avatarVersion, BitmapCallback callback) {
        bindBitmap(ctx, photo, avatarVersion, TIER_INLINE, callback);
    }

    // ── v445: resolved-URL memo + synchronous L2 peek ─────────────────────
    // buildResponsive() is a pure function of (photo, tier, low-RAM flag, density
    // bucket, network bucket, image format). Tier is fixed here (TIER_INLINE);
    // low-RAM and format never change mid-process; density and the network
    // bucket CAN, so both are folded into a per-entry signature — a stale entry
    // is simply recomputed on its next lookup (no clear-races, no listeners).
    private static final class ResolvedUrl {
        final long sig; final String url;
        ResolvedUrl(long sig, String url) { this.sig = sig; this.url = url; }
    }
    private static final java.util.concurrent.ConcurrentHashMap<String, ResolvedUrl> INLINE_URL_MEMO =
            new java.util.concurrent.ConcurrentHashMap<>(64);
    private static final int INLINE_URL_MEMO_MAX = 512;

    private static long urlSignature(Context ctx) {
        long bucket = AvatarNetworkQuality.current(ctx).ordinal(); // 4s-TTL cached, no binder call on the hot path
        long density = Float.floatToIntBits(ctx.getResources().getDisplayMetrics().density) & 0xFFFFFFFFL;
        return (bucket << 32) | density;
    }

    /** Memoized {@code buildResponsive(ctx, photo, TIER_INLINE, 0)}. */
    static String resolveInlineUrl(Context ctx, String photo) {
        if (photo == null || photo.isEmpty()) return null;
        final long sig = urlSignature(ctx);
        final ResolvedUrl hit = INLINE_URL_MEMO.get(photo);
        if (hit != null && hit.sig == sig) return hit.url;
        final String url = AvatarUrlBuilder.buildResponsive(ctx, photo, TIER_INLINE, 0L);
        if (url == null) return null;
        if (INLINE_URL_MEMO.size() >= INLINE_URL_MEMO_MAX) INLINE_URL_MEMO.clear(); // bounded; correctness never depends on it
        INLINE_URL_MEMO.put(photo, new ResolvedUrl(sig, url));
        return url;
    }

    /**
     * Synchronous fast path for the 24dp inline tier: returns the decoded bitmap if it is already in
     * the strong hot cache (v821) or the shared L2 memory cache, else null (caller then falls back to
     * {@link #bindBitmap}). No callback object / lambda allocation — the common case on a scroll
     * re-bind of a recycled view.
     */
    public static Bitmap peekInline(Context ctx, String photo) {
        final String url = resolveInlineUrl(ctx, photo);
        return url == null ? null : PIPELINE.peek(ctx, url);
    }

    // ── Contact card (32dp) / invite card (38dp) avatars. warmCard / peekCard / bindCard resolve the same url + px
    // per card kind, so a warm is a real cache hit.
    //   contact: TINY, the same url/px as the inline sender avatars (shared cache entry, smaller bitmap).
    //   invite:  SMALL, flat centre crop (group/channel icons are logos: no g_face pass on the CDN).
    private static final java.util.concurrent.ConcurrentHashMap<String, ResolvedUrl> INVITE_URL_MEMO =
            new java.util.concurrent.ConcurrentHashMap<>(16);

    private static String cardUrl(Context ctx, String photo, boolean invite) {
        if (!invite) return resolveInlineUrl(ctx, photo);
        if (photo == null || photo.isEmpty()) return null;
        final long sig = urlSignature(ctx);
        final ResolvedUrl hit = INVITE_URL_MEMO.get(photo);
        if (hit != null && hit.sig == sig) return hit.url;
        final String url = AvatarUrlBuilder.buildRowResponsive(ctx, photo, AvatarSizeTier.SMALL, 0L);
        if (url == null) return null;
        if (INVITE_URL_MEMO.size() >= 128) INVITE_URL_MEMO.clear();
        INVITE_URL_MEMO.put(photo, new ResolvedUrl(sig, url));
        return url;
    }

    private static int cardPx(Context ctx, boolean invite) {
        return cdnPx(ctx, invite ? AvatarSizeTier.SMALL : TIER_INLINE);
    }

    public static Bitmap peekCard(Context ctx, String photo, boolean invite) {
        final String url = cardUrl(ctx, photo, invite);
        return url == null ? null : PIPELINE.peek(ctx, url);
    }

    public static AvatarBitmapPipeline.Cancelable bindCard(Context ctx, String photo, boolean invite,
                                                           BitmapCallback callback) {
        final String url = cardUrl(ctx, photo, invite);
        if (url == null) return AvatarBitmapPipeline.NOOP;
        final Context app = ctx.getApplicationContext();
        return PIPELINE.bind(ctx, url, cardPx(ctx, invite), Priority.HIGH, bmp -> {
            persistCard(app, url, bmp);
            callback.onBitmap(bmp);
        });
    }

    /** Safe from any thread (same contract as warmRow); a cached hit is a no-op. */
    public static void warmCard(Context ctx, String photo, boolean invite) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        final String url = cardUrl(app, photo, invite);
        if (url == null) return;
        if (PIPELINE.peek(app, url) == null) restoreCard(app, url);   // cold start: decoded pixels from disk
        PIPELINE.bind(app, url, cardPx(app, invite), Priority.NORMAL, bmp -> persistCard(app, url, bmp));
    }

    // ── Card icons survive a cold start: decoded pixels in AvatarRawStore, keyed by the resolved card url. ──
    /** Urls already saved (or being saved) by this process: one disk write per icon. */
    private static final java.util.Set<String> CARD_SAVED =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    /** One small raw-file read, no decode; seeds the hot cache + L2 so the first bind's peekCard() hits. */
    private static void restoreCard(Context app, String url) {
        try {
            final java.io.File f = new java.io.File(AvatarRawStore.dir(app), AvatarRawStore.name(url));
            if (!f.isFile()) return;
            final Bitmap bmp = AvatarRawStore.read(f);
            if (bmp == null) { //noinspection ResultOfMethodCallIgnored
                f.delete(); return; }
            PIPELINE.seed(app, url, bmp);
        } catch (Throwable ignored) { }
    }

    private static void persistCard(Context app, String url, Bitmap bmp) {
        if (bmp == null || bmp.isRecycled() || !CARD_SAVED.add(url)) return;
        try {
            // Private copy taken now: an L2 hit can be a Glide-pooled bitmap that is reused later.
            final Bitmap copy = bmp.copy(Bitmap.Config.ARGB_8888, false);
            if (copy == null) { CARD_SAVED.remove(url); return; }
            com.callx.app.utils.AppBgExecutor.execute(() -> {
                try {
                    final java.io.File dir = AvatarRawStore.dir(app);
                    final java.io.File f = new java.io.File(dir, AvatarRawStore.name(url));
                    if (f.exists()) { //noinspection ResultOfMethodCallIgnored
                        f.setLastModified(System.currentTimeMillis());   // keep it out of prune()
                        return;
                    }
                    final java.io.File tmp = new java.io.File(f.getPath() + ".card.tmp");
                    if (!AvatarRawStore.write(copy, tmp) || !tmp.renameTo(f)) {
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                        CARD_SAVED.remove(url);
                        return;
                    }
                    AvatarRawStore.prune(dir);
                } catch (Throwable t) {
                    CARD_SAVED.remove(url);
                }
            });
        } catch (Throwable t) {
            CARD_SAVED.remove(url);
        }
    }

    /**
     * Warms the card icons of a chat's restored last-messages snapshot. Snapshot messages skip entity mapping, and
     * warmMediaBindCaches() has no context before the first adapter attaches, so a cold start needs this.
     */
    public static void warmSnapshotCards(Context ctx, String chatId) {
        final java.util.List<com.callx.app.models.Message> list = LastMessagesCache.getInstance().get(chatId);
        if (list == null) return;
        for (com.callx.app.models.Message m : list) {
            if (m == null || Boolean.TRUE.equals(m.deleted)) continue;
            if ("contact".equals(m.type) || com.callx.app.utils.InviteShare.TYPE.equals(m.type)) {
                warmCard(ctx, m.contactPhotoUrl,
                        com.callx.app.utils.InviteShare.TYPE.equals(m.type));
            }
        }
    }

    // ── v1122: resolved-URL variants for canvas strips (resolve ONCE per memoized bind, not per slot per bind) ──
    /** Resolved 24dp inline URL for {@code photo} (memoized); null when there is no photo. */
    public static String inlineUrl(Context ctx, String photo) {
        return resolveInlineUrl(ctx, photo);
    }

    /** Synchronous hot/L2 hit for an already-resolved {@link #inlineUrl}; null on a miss. */
    public static Bitmap peekResolved(Context ctx, String resolvedUrl) {
        return resolvedUrl == null ? null : PIPELINE.peek(ctx, resolvedUrl);
    }

    /** Same pipeline request {@link #bindBitmap(Context, String, long, BitmapCallback)} makes, minus the URL re-resolve. */
    public static AvatarBitmapPipeline.Cancelable bindResolved(Context ctx, String resolvedUrl, BitmapCallback callback) {
        if (resolvedUrl == null) return AvatarBitmapPipeline.NOOP;
        return PIPELINE.bind(ctx, resolvedUrl, cdnPx(ctx, TIER_INLINE), Priority.HIGH, callback);
    }

    /** Same as {@link #bindBitmap(Context, String, long, BitmapCallback)} but
     *  for a caller-specified tier -- e.g. the ~36dp "seen this reel/status"
     *  bubble avatar, which under-resolves at the default 24dp TIER_INLINE. */
    public static void bindBitmap(Context ctx, String photo, long avatarVersion, AvatarSizeTier tier, BitmapCallback callback) {
        bindBitmapCancelable(ctx, photo, avatarVersion, tier, callback);
    }

    // ── v821: cancellable + de-duplicated bitmap bind (implementation: core AvatarBitmapPipeline) ──
    /** Same as {@link #bindBitmap(Context, String, long, BitmapCallback)} but returns a handle the
     *  caller cancels when its row is recycled / rebound. */
    public static AvatarBitmapPipeline.Cancelable bindBitmapCancelable(Context ctx, String photo, long avatarVersion, BitmapCallback callback) {
        return bindBitmapCancelable(ctx, photo, avatarVersion, TIER_INLINE, callback);
    }

    /**
     * Pipeline: hot LRU (strong) -> L2 (weak) -> ONE shared Glide load per url. See
     * {@link AvatarBitmapPipeline} for dedupe / cancel / owned-copy / no-L3-write details.
     */
    public static AvatarBitmapPipeline.Cancelable bindBitmapCancelable(Context ctx, String photo, long avatarVersion,
                                                  AvatarSizeTier tier, BitmapCallback callback) {
        if (photo == null || photo.isEmpty()) return AvatarBitmapPipeline.NOOP;
        // v445: the default 24dp inline tier / unversioned case (every canvas strip +
        // sender avatar) goes through the resolved-URL memo instead of re-running
        // indexOf + ~8 String concats + 2 substrings on every single bind.
        String url = (tier == TIER_INLINE && avatarVersion == 0L)
                ? resolveInlineUrl(ctx, photo)
                : AvatarUrlBuilder.buildResponsive(ctx, photo, tier, avatarVersion);
        if (url == null) return AvatarBitmapPipeline.NOOP;
        // v1120: a bind here is a VISIBLE avatar (sender / seen-by / reactor strips) -> HIGH, so it never sits behind
        // the NORMAL/LOW batch warms; an already-queued warm of the same url is upgraded in place (v1118).
        return PIPELINE.bind(ctx, url, cdnPx(ctx, tier), Priority.HIGH, callback);
    }

    /**
     * Request options for bindBitmap() live in {@link AvatarBitmapPipeline#request}. prefetchBatch()
     * builds from the same method on purpose (Glide's cache key covers url + override + transforms +
     * format + options, so a warm only hits if every one of those is IDENTICAL).
     */
    private static RequestBuilder<Bitmap> bitmapRequest(Context ctx, String url, int px) {
        return PIPELINE.request(ctx, url, px);
    }

    /**
     * Batch warm for canvas-drawn inline avatars (group sender avatar): fires
     * one preload per distinct photo, all at once, so a freshly-opened group's
     * first bind/scroll finds every visible member's avatar already in Glide's
     * memory cache (sync deliver) or its RESOURCE disk cache (no network).
     *
     * WHY NOT prefetch() ABOVE: that is the chat-LIST prefetch — (a) it warms
     * TIER (50dp -> MEDIUM) URLs, but bindBitmap() reads TIER_INLINE URLs, so
     * it would warm entries nothing here ever asks for; (b) it stores
     * DiskCacheStrategy.DATA (raw bytes), which a DiskCacheStrategy.RESOURCE
     * request such as bindBitmap()'s never reads — Glide skips the DATA_CACHE
     * stage entirely for RESOURCE — so the later bind would still hit the
     * network; (c) it's velocity/metered gated and depth-limited, none of
     * which applies to "warm these N members that are about to be on screen".
     * This method instead issues the exact same request bindBitmap() will
     * (see bitmapRequest()), so the later bind is a real cache hit. Glide's
     * Engine also coalesces an in-flight warm with a bind that lands on the
     * same key — no double fetch.
     *
     * Deliberately does NOT write ChatAvatarL2Cache/L3: L2 holds weak refs
     * (nothing would keep a warmed bitmap alive), and preload() releases the
     * bitmap straight back to Glide — the real bind fills L2/L3 as usual.
     */
    public static void prefetchBatch(Context ctx, java.util.Collection<String> photos) {
        if (ctx == null || photos == null || photos.isEmpty()) return;
        // v1120: warm THROUGH the pipeline (LOW) instead of Glide .preload(). preload() only warmed Glide's own
        // caches, so the later bind still had to cross Glide + an async main-thread hop (avatar one frame late).
        // Now the decode lands in hot cache + L2 as an owned copy, so the row's peekInline() hits synchronously on
        // the first draw. LOW is safe: a visible bind (HIGH) joining a queued warm upgrades it (v1118).
        final int px = cdnPx(ctx, TIER_INLINE);
        final Context app = ctx.getApplicationContext();
        for (String photo : photos) {
            if (photo == null || photo.isEmpty()) continue;
            final String url = resolveInlineUrl(app, photo);
            if (url == null) continue;
            final Bitmap l2Hit = ChatAvatarL2Cache.get(app).get(url);
            if (l2Hit != null && !l2Hit.isRecycled()) continue; // already decoded in memory
            PIPELINE.bind(app, url, px, Priority.LOW, WARM_CB);
        }
    }

    // ── v1120: group-chat 24dp avatars survive a cold open ─────────────────────────────────────────────────────
    // On every group open the member photos + their decoded avatars started from nothing (Firebase presence ->
    // url -> CDN/Glide -> decode). persistInlineAvatars() (on pause) stores the decoded bitmaps of the members
    // currently cached (raw files) plus a uid->photo list per group; restoreInlineAvatars() (onCreate) reads that
    // list, seeds the bitmaps into hot cache + L2 and returns uid->photo so the activity can pre-fill memberPhotos.
    // The first bind of every row is then a synchronous peekInline() hit. A changed photo arrives later through
    // the normal presence diff (new url -> payload refresh); until then the previous photo is shown.
    private static final int INLINE_PERSIST_MAX = 32;
    private static final int INLINE_GROUPS_MAX = 30;
    private static final String INLINE_PREFS = "group_inline_avatars";
    private static final String INLINE_ORDER_KEY = "_order";
    private static final char SEP_KV = '\u0001';
    private static final char SEP_ENTRY = '\u0002';

    /** Main thread: snapshots the map, persists on a background thread. */
    public static void persistInlineAvatars(Context ctx, String groupId, java.util.Map<String, String> uidToPhoto) {
        if (ctx == null || groupId == null || groupId.isEmpty() || uidToPhoto == null || uidToPhoto.isEmpty()) return;
        final Context app = ctx.getApplicationContext();
        final java.util.ArrayList<String[]> entries = new java.util.ArrayList<>(uidToPhoto.size());
        for (java.util.Map.Entry<String, String> e : uidToPhoto.entrySet()) {
            final String k = e.getKey(), v = e.getValue();
            if (k == null || k.isEmpty() || v == null || v.isEmpty()) continue;
            entries.add(new String[]{k, v});
        }
        if (entries.isEmpty()) return;
        com.callx.app.utils.AppBgExecutor.execute(() -> persistInlineBg(app, groupId, entries));
    }

    private static void persistInlineBg(Context app, String groupId, java.util.List<String[]> entries) {
        try {
            final java.io.File dir = AvatarRawStore.dir(app);
            final StringBuilder sb = new StringBuilder();
            int n = 0;
            for (String[] e : entries) {
                if (n >= INLINE_PERSIST_MAX) break;
                final String url = resolveInlineUrl(app, e[1]);
                if (url == null) continue;
                final Bitmap b = PIPELINE.peek(app, url);
                if (b == null || b.isRecycled()) continue;               // not decoded: nothing to restore
                final java.io.File f = new java.io.File(dir, AvatarRawStore.name(url));
                if (f.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.setLastModified(System.currentTimeMillis());       // keep recently used files out of prune()
                } else {
                    final java.io.File tmp = new java.io.File(f.getPath() + ".tmp");
                    if (!AvatarRawStore.write(b, tmp)) { //noinspection ResultOfMethodCallIgnored
                        tmp.delete(); continue; }
                    if (!tmp.renameTo(f)) { //noinspection ResultOfMethodCallIgnored
                        tmp.delete(); continue; }
                }
                if (n > 0) sb.append(SEP_ENTRY);
                sb.append(e[0]).append(SEP_KV).append(e[1]);
                n++;
            }
            if (n == 0) return;                                          // keep the previous record
            final android.content.SharedPreferences sp =
                    app.getSharedPreferences(INLINE_PREFS, Context.MODE_PRIVATE);
            // v1125: same record + group already first in the MRU list (the usual re-open/pause of the same chat) —
            // nothing to write: no Editor, no order-list rebuild, no apply(), no prune() directory scan.
            final String rec = sb.toString();
            final String prevOrder = sp.getString(INLINE_ORDER_KEY, "");
            if (rec.equals(sp.getString(groupId, null))
                    && (prevOrder.equals(groupId) || prevOrder.startsWith(groupId + ","))) return;
            final android.content.SharedPreferences.Editor ed = sp.edit();
            ed.putString(groupId, rec);
            // MRU list of groups, bounded: records of evicted groups are removed.
            final String order = sp.getString(INLINE_ORDER_KEY, "");
            final java.util.ArrayList<String> ids = new java.util.ArrayList<>();
            ids.add(groupId);
            if (!order.isEmpty()) for (String id : order.split(",")) if (!id.isEmpty() && !id.equals(groupId)) ids.add(id);
            while (ids.size() > INLINE_GROUPS_MAX) ed.remove(ids.remove(ids.size() - 1));
            ed.putString(INLINE_ORDER_KEY, android.text.TextUtils.join(",", ids));
            ed.apply();
            AvatarRawStore.prune(dir);
        } catch (Throwable ignored) { }
    }

    /**
     * onCreate: seeds the stored avatars of this group into the inline caches (a few raw-file reads, no decode)
     * and returns the stored uid->photo pairs (empty if none). Never null.
     */
    public static java.util.Map<String, String> restoreInlineAvatars(Context ctx, String groupId) {
        final java.util.LinkedHashMap<String, String> out = new java.util.LinkedHashMap<>();
        if (ctx == null || groupId == null || groupId.isEmpty()) return out;
        try {
            final Context app = ctx.getApplicationContext();
            final String rec = app.getSharedPreferences(INLINE_PREFS, Context.MODE_PRIVATE).getString(groupId, null);
            if (rec == null || rec.isEmpty()) return out;
            final java.io.File dir = AvatarRawStore.dir(app);
            final String[] parts = rec.split(String.valueOf(SEP_ENTRY));
            // Seed bottom-up so the first entries are the most recently used in the hot LRU.
            for (int i = parts.length - 1; i >= 0; i--) {
                final int kv = parts[i].indexOf(SEP_KV);
                if (kv <= 0 || kv >= parts[i].length() - 1) continue;
                final String uid = parts[i].substring(0, kv), photo = parts[i].substring(kv + 1);
                out.put(uid, photo);
                final String url = resolveInlineUrl(app, photo);
                if (url == null) continue;
                final Bitmap cached = ChatAvatarL2Cache.get(app).get(url);
                if (cached != null && !cached.isRecycled()) continue;     // already in memory
                final java.io.File f = new java.io.File(dir, AvatarRawStore.name(url));
                if (!f.isFile()) continue;
                final Bitmap bmp = AvatarRawStore.read(f);
                if (bmp == null) { //noinspection ResultOfMethodCallIgnored
                    f.delete(); continue; }
                PIPELINE.seed(app, url, bmp);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    /**
     * Feature 1 — full-screen avatar viewer warm-up. {@code DialogFullscreenHelper
     * #showAvatarZoom} deliberately loads the RAW (un-tiered) {@code photoUrl} —
     * a zoomable full-screen PhotoView needs the original resolution, not one of
     * this class's TIER_INLINE/TIER CDN-resized buckets, so it can never be an L2/
     * L3 hit off the small avatar's own cache entries (different URL = different
     * Glide cache key, same reasoning as {@link #prefetchBatch}'s doc on why the
     * chat-list prefetch can't warm this class's own bindBitmap() entries either).
     *
     * What CAN be shared: the underlying bytes. Call this the moment a member's
     * small avatar becomes tap-able (member sheet open, run-tail bind) — it issues
     * the exact same raw-URL request {@code showAvatarZoom}'s Glide load will, as
     * bytes-only/LOW-priority so it never competes with the small avatar's own
     * HIGH-priority decode. By the time the user actually taps "View photo" (a
     * sheet is up for at least a second), Glide's disk cache already has the full
     * photo's bytes — the fullscreen load decodes from disk instead of a cold
     * network round-trip. Glide's Engine coalesces this with a same-URL real load
     * that lands before the preload finishes, so a fast tap loses nothing either.
     *
     * Deliberately NOT routed through AvatarBinderCore.prefetch()/prefetchBatch()
     * above — both of those build TIER-bucketed, responsive (CDN-resized) URLs;
     * this needs the one raw URL the viewer itself will request, unmodified.
     */
    public static void prefetchFullPhoto(Context ctx, String photoUrl) {
        if (ctx == null || photoUrl == null || photoUrl.isEmpty()) return;
        Glide.with(ctx)
            .load(photoUrl)
            .diskCacheStrategy(DiskCacheStrategy.DATA) // bytes only — the viewer itself does the real decode
            .priority(Priority.LOW)                    // never queues ahead of a visible row's own HIGH bind
            .preload();
    }

    /**
     * Bind a VISIBLE row's avatar. Checks L2 memory first (instant paint,
     * survives MODERATE trim); otherwise a full RESOURCE-cached Glide
     * decode, analytics-wrapped so this row's hits feed the same
     * L2/L3/Glide/CDN split every other avatar screen records into. A
     * successful decode is written back into L2 (+ L3 disk) so the very
     * next bind of this exact URL (re-scroll, warm restart) is instant.
     */
    // ── v947: bitmap-only path for the chat-list row (ChatRowAvatarView draws the bitmap itself —
    //    no ImageView, no Glide target per row). Same url / L2 key / pipeline as bind(ImageView…). ──

    /** v1117: pass this as avatarVersion for GROUP icons (see AvatarUrlBuilder.GROUP_ROW_VERSION). */
    public static final long GROUP_ROW_VERSION = com.callx.app.utils.AvatarUrlBuilder.GROUP_ROW_VERSION;

    /** Row-tier (50dp) responsive URL for a user avatar or a group icon (group: pass {@link #GROUP_ROW_VERSION}). */
    public static String rowUrl(Context ctx, String photo, long avatarVersion) {
        if (photo == null || photo.isEmpty()) return null;
        // v1119: flat (no g_face) + WebP row variant for DMs and groups alike — see AvatarUrlBuilder#buildRowResponsive.
        return com.callx.app.utils.AvatarUrlBuilder.buildRowResponsive(ctx, photo, TIER, avatarVersion);
    }

    /** Cold-start seed of a row avatar decoded from disk (no Glide). See {@link AvatarBitmapPipeline#seed}. */
    public static void seedRow(Context ctx, @Nullable String url, @Nullable Bitmap bmp) {
        if (ctx == null) return;
        PIPELINE.seed(ctx.getApplicationContext(), url, bmp);
    }

    private static final AvatarBitmapPipeline.Callback WARM_CB = bmp -> { };

    /**
     * Cold-open warm-up for a chat-list row: decodes the avatar through the SAME pipeline, url, size and
     * caches the row bind uses (hot LRU + ChatAvatarL2Cache), so ChatRowAvatarView.setAvatar()'s synchronous
     * peekRow() hits on the very first frame instead of drawing the placeholder and popping the photo in later.
     * (The old Glide preload() warmed a DIFFERENT key — no override(px,px), original-size decode — so the row
     * bind never hit it.) Safe from any thread; results land in the caches on the main thread.
     */
    public static void warmRow(Context ctx, @Nullable String photo, long avatarVersion) {
        warmRow(ctx, photo, avatarVersion, Priority.NORMAL);
    }

    /** v1117: same as warmRow() but HIGH priority — for the rows that are on the very first frame. */
    public static void warmRowHigh(Context ctx, @Nullable String photo, long avatarVersion) {
        warmRow(ctx, photo, avatarVersion, Priority.HIGH);
    }

    private static AvatarBitmapPipeline.Cancelable warmRow(Context ctx, @Nullable String photo, long avatarVersion,
                                                           Priority priority) {
        if (ctx == null || photo == null || photo.isEmpty()) return AvatarBitmapPipeline.NOOP;
        final Context app = ctx.getApplicationContext();
        final String url = rowUrl(app, photo, avatarVersion);
        if (url == null || url.isEmpty()) return AvatarBitmapPipeline.NOOP;
        return PIPELINE.bind(app, url, rowPx(app), priority, WARM_CB);
    }

    // ── v1242: 1:1 chat HEADER avatar warm ────────────────────────────────────────────────────────────────
    // ChatActivity's toolbar avatar binds through bind(ImageView…) = TIER url (buildResponsive, version 0) and
    // reads ChatAvatarL2Cache synchronously. The chat-list row warms a DIFFERENT url (buildRowResponsive, row
    // tier), so it never helped the header: the first frame drew the placeholder and the photo popped in after
    // a Glide hop. This warms exactly the header's key through the shared pipeline, so bind()'s L2 peek hits.
    /** Max header warms remembered per process (key = resolved url); tiny, only de-dupes scroll-time repeats. */
    private static final java.util.Set<String> HEADER_WARMED =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /**
     * Warms the decoded header avatar of a 1:1 chat (same url / L2 key as {@link #bind(Context, ImageView, String,
     * long, int)} with version 0). Picks thumb first, then photo, exactly like ChatActivity's header.
     * Safe from any thread; a hit (already decoded) is a no-op. {@code high}: tapped chat (HIGH) vs scroll-ahead (LOW).
     */
    public static void warmHeader(Context ctx, @Nullable String thumb, @Nullable String photo, boolean high) {
        if (ctx == null) return;
        final String src = (thumb != null && !thumb.isEmpty()) ? thumb : photo;
        if (src == null || src.isEmpty()) return;
        final Context app = ctx.getApplicationContext();
        final String url = url(app, src, 0L);
        if (url == null || url.isEmpty()) return;
        if (PIPELINE.peek(app, url) != null) return;                    // already decoded: nothing to do
        if (!high && HEADER_WARMED.contains(url)) return;               // scroll-ahead: asked once already
        if (HEADER_WARMED.size() > 256) HEADER_WARMED.clear();          // bounded; correctness never depends on it
        HEADER_WARMED.add(url);
        PIPELINE.bind(app, url, cdnPx(app, TIER), high ? Priority.HIGH : Priority.LOW, WARM_CB);
        // The partner's in-bubble avatar (24dp inline tier) is bound from the same source url
        // (ChatActivity -> pagingAdapter.setPartnerPhotoUrl): warm it too so the bubbles' first draw hits.
        if (high) prefetchBatch(app, java.util.Collections.singleton(src));
    }

    /** Synchronous L1/L2 peek for a row URL — null on miss (never decodes, never blocks). */
    @Nullable
    public static Bitmap peekRow(Context ctx, String url) {
        return url == null ? null : PIPELINE.peek(ctx, url);
    }

    /** Async load of a row URL (L2 hit is delivered synchronously). Cancel via the returned handle. */
    public static AvatarBitmapPipeline.Cancelable bindRow(Context ctx, String url, AvatarBitmapPipeline.Callback cb) {
        if (url == null || url.isEmpty()) return AvatarBitmapPipeline.NOOP;
        return PIPELINE.bind(ctx, url, rowPx(ctx), Priority.HIGH, cb);   // a visible row: never behind look-ahead warms
    }

    public static void bind(Context ctx, ImageView iv, String photo, long avatarVersion, int placeholderRes) {
        // v1063 PERF: BindOptions (immutable) memoised per placeholder instead of one allocation per bind
        // (header avatar, member rows, ... all bind with the default TIER and the same few placeholders).
        com.callx.app.cache.AvatarBinderCore.BindOptions o = sBindOpts;
        if (o == null || o.placeholderRes != placeholderRes) {
            o = new com.callx.app.cache.AvatarBinderCore.BindOptions(
                    TIER, AVATAR_FORMAT, /*circleCrop=*/true, /*dontAnimate=*/true,
                    /*recordDashboardStats=*/true, placeholderRes);
            sBindOpts = o;
        }
        com.callx.app.cache.AvatarBinderCore.bind(ctx, iv, photo, avatarVersion, CACHE, o);
    }

    private static com.callx.app.cache.AvatarBinderCore.BindOptions sBindOpts;

    /** Built once (prefetch runs per scroll tick): exactly bind()'s options, minus the per-call placeholder. */
    private static final com.callx.app.cache.AvatarBinderCore.BindOptions IMAGEVIEW_PREFETCH_OPTS =
            new com.callx.app.cache.AvatarBinderCore.BindOptions(
                    TIER, AVATAR_FORMAT, /*circleCrop=*/true, /*dontAnimate=*/true,
                    /*recordDashboardStats=*/true, 0);

    /**
     * Scroll-ahead warm for lists whose rows bind through {@link #bind(Context, ImageView, String, long, int)}
     * (e.g. GroupMemberAdapter): same TIER url + tierPx override + circle-crop + RESOURCE as that bind, so the Glide
     * key matches. {@link #prefetch} is only for the chat list, whose rows draw via the bitmap pipeline at rowPx.
     */
    public static void prefetchImageRows(Context context, AvatarSource source, int fromIndex, float velocityPxPerMs) {
        if (context == null || source == null) return;
        com.callx.app.cache.AvatarBinderCore.prefetch(context, source, fromIndex, velocityPxPerMs, TIER, CACHE,
                IMAGEVIEW_PREFETCH_OPTS);
    }

    /** Same as {@link #bind(Context, ImageView, String, long, int)} but for
     *  a caller-specified tier -- e.g. TIER_INLINE for the ~24dp reel-share
     *  avatar, so it shares L2/L3 cache entries with bindBitmap()'s canvas
     *  path for the same photo instead of decoding/caching a second,
     *  differently-sized copy under the chat-list row's MEDIUM tier. */
    public static void bind(Context ctx, ImageView iv, String photo, long avatarVersion, int placeholderRes, AvatarSizeTier tier) {
        com.callx.app.cache.AvatarBinderCore.bind(ctx, iv, photo, avatarVersion,
                CACHE, new com.callx.app.cache.AvatarBinderCore.BindOptions(
                        tier, AVATAR_FORMAT, /*circleCrop=*/true, /*dontAnimate=*/true,
                        /*recordDashboardStats=*/true, placeholderRes));
    }

    /**
     * FIX (lifecycle-aware cancel): call from ChatListAdapter's
     * onViewRecycled(). Stops an in-flight request for a row that just
     * scrolled off screen instead of letting it keep competing for
     * bandwidth/decode time against whatever's now actually visible.
     */
    public static void cancel(Context ctx, ImageView iv) {
        com.callx.app.cache.AvatarBinderCore.cancel(ctx, iv);
    }

    /**
     * FIX (velocity-based prefetch + disk-only gate): fast fling past the
     * chat list -> skip prefetch entirely (would be wasted work -- the user
     * blows past a row before its avatar even finishes decoding); slow/
     * deliberate scroll -> warm several rows ahead. Uses
     * DiskCacheStrategy.DATA -- raw bytes cached, NOT the full
     * decoded bitmap -- for rows that might still get flung past without
     * ever binding; the full RESOURCE decode only happens in bind()
     * once a row genuinely becomes visible, so this never pays CPU decode
     * cost speculatively, only the (cheap, disk-cached) network fetch.
     */
    // ── v1003: look-ahead bookkeeping (main thread: only called from scroll listeners) ──────────────────────────
    /** Index range [from, end) already requested for the current list. A window that moves by one row re-requests
     *  ONE row instead of re-building 8 urls + 8 cache peeks per step. */
    private static int sAheadFrom = 0, sAheadEnd = 0, sAheadSize = -1;
    /** Handles of the LOW-priority look-ahead loads, cancelled on a fast fling (rows the user already blew past). */
    private static final java.util.ArrayList<AvatarBitmapPipeline.Cancelable> sAheadHandles = new java.util.ArrayList<>(32);
    private static final int AHEAD_HANDLES_MAX = 48;

    private static void cancelAhead() {
        for (int k = 0; k < sAheadHandles.size(); k++) sAheadHandles.get(k).cancel();
        sAheadHandles.clear();
        sAheadFrom = sAheadEnd = 0;
    }

    public static void prefetch(Context context, AvatarSource source, int fromIndex, float velocityPxPerMs) {
        // Look-ahead rows are decoded through the SAME pipeline/url/size/caches the row bind uses (RESOURCE, rowPx),
        // so they are hot-cache hits (synchronous peek) by the time they scroll in. v1003:
        //  - LOW priority: a look-ahead decode never queues in front of a visible row's HIGH bind;
        //  - only NEW indices are requested (sliding-window dedupe);
        //  - a fast fling cancels the look-ahead loads still queued for rows that were flung past.
        if (context == null || source == null) return;
        final int depth = velocityPxPerMs < 1.0f ? 8 : (velocityPxPerMs < 2.5f ? 4 : 0); // fast fling: skip
        if (depth == 0) { cancelAhead(); return; }
        final Context app = context.getApplicationContext();
        if (!com.callx.app.utils.AppThermalManager.get(app).canBackgroundPreload()) return;
        final int size = source.size();
        final int from = Math.max(0, fromIndex);
        final int end = Math.min(size, from + depth);
        if (from >= end) return;
        if (size != sAheadSize || from > sAheadEnd || end < sAheadFrom) {   // list changed / jumped: new window
            sAheadSize = size; sAheadFrom = from; sAheadEnd = from;
        }
        for (int i = from; i < end; i++) {
            if (i >= sAheadFrom && i < sAheadEnd) continue;                   // already requested
            final AvatarBitmapPipeline.Cancelable h =
                    warmRow(app, source.photo(i), source.avatarVersion(i), Priority.LOW);
            if (h != AvatarBitmapPipeline.NOOP) {
                if (sAheadHandles.size() >= AHEAD_HANDLES_MAX) sAheadHandles.remove(0);   // oldest: just forget it
                sAheadHandles.add(h);
            }
        }
        sAheadFrom = Math.min(sAheadFrom, from);
        sAheadEnd = Math.max(sAheadEnd, end);
    }
}
