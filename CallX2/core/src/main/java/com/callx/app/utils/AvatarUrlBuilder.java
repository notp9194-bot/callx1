package com.callx.app.utils;

import android.content.Context;

/**
 * Central helper for avatar image URLs — every avatar load call (reel
 * player, comments, profile, story ring, contact rows, etc.) should go
 * through build()/buildPx() instead of loading a stored thumbUrl/photoUrl
 * directly.
 *
 * Why this exists: we only ever generate 2 static variants at upload time
 * (100×100 thumb, 800×800 full — see CloudinaryUploader#uploadAvatar), but
 * an avatar is rendered at many different sizes across the app (34dp reel
 * player, 36dp comments, 42dp lists, larger profile screens...). Loading
 * the same 100×100 thumb everywhere either over-downloads for small views
 * or under-resolves for larger ones. Cloudinary can resize+reformat any
 * already-uploaded image on the fly by inserting a transform segment right
 * after "/upload/" in the delivery URL — CDN caches the resized variant on
 * first request, no extra upload/storage needed. This helper is the single
 * place that builds that transform segment, so every screen asks for
 * exactly the pixels it needs.
 *
 * g_face (gravity: face) keeps a face centered in the crop when the source
 * photo isn't already a tight square headshot — matters more for the
 * 800×800 full photo than the pre-cropped 100×100 thumb, but is harmless
 * either way and future-proofs this if the thumb generation ever changes.
 */
public final class AvatarUrlBuilder {

    private AvatarUrlBuilder() {}

    /**
     * Build a resized avatar URL for a shared {@link AvatarSizeTier}, with an
     * explicit avatar version appended as a cache-busting query param.
     *
     * Why: Cloudinary already gives every fresh upload a brand-new
     * public_id/URL, so the CDN-level URL itself never collides with an old
     * one. The gap this closes is upstream of that — every screen that shows
     * an avatar (reel owner, comments, follow list, mentions...) resolves it
     * from a URL string it already has cached locally (Room's UserEntity,
     * Firebase snapshot listeners, in-memory LruCaches like
     * ReelCommentsAdapter#avatarCache) which can still be holding the OLD
     * url string for a few seconds/minutes after a profile update, before
     * that particular cache happens to refresh from Firebase. Appending
     * &v=<avatarVersion> means even if two different call sites end up
     * passing the exact same (stale) baseUrl for the same user, callers that
     * DO have the fresh version (e.g. this device's own ProfileActivity,
     * right after upload) immediately produce a different Glide cache key
     * from the still-stale one — no waiting on LRU eviction for the switch
     * to take effect locally. version <= 0 omits the param entirely
     * (unversioned — same behavior as before), so existing callers that
     * don't have a version handy keep working unchanged.
     */
    public static String build(Context ctx, String baseUrl, AvatarSizeTier tier, long avatarVersion) {
        return appendVersion(build(ctx, baseUrl, tier), avatarVersion);
    }

    /** Appends "&v=<avatarVersion>" (or "?v=" if the URL has no query yet) to any URL. No-op if version <= 0 or url is empty. */
    public static String appendVersion(String url, long avatarVersion) {
        if (url == null || url.isEmpty() || avatarVersion <= 0) return url;
        return url + (url.indexOf('?') >= 0 ? "&v=" : "?v=") + avatarVersion;
    }

    /**
     * Build a resized avatar URL for a shared {@link AvatarSizeTier}, at 2x for retina.
     * Prefer this over the raw-dp overload below — every call site asking for the
     * same tier produces the identical URL (and therefore Glide cache key), so a
     * user's avatar is decoded once per tier and reused across every screen instead
     * of once per screen. Pick the tier with {@link AvatarSizeTier#forViewSizeDp}.
     * If you have the user's current avatarVersion available, prefer the
     * 4-arg overload above instead — it guarantees a cache-key change the
     * moment a fresher version is known, without waiting for baseUrl itself
     * to be refetched.
     */
    public static String build(Context ctx, String baseUrl, AvatarSizeTier tier) {
        return buildPx(ctx, baseUrl, tierPx(ctx, tier));
    }

    /**
     * The exact px Glide's .override() should decode to for a tier. Always pair
     * this with {@link #build(Context, String, AvatarSizeTier)} for the SAME tier,
     * so the downloaded size and the decode size match exactly.
     *
     * FIX (density-aware override): was a flat "* 2" for every device — an
     * mdpi/hdpi phone was decoding the same retina-2x pixels as an xxxhdpi
     * flagship, over-downloading and over-decoding for no visible benefit.
     * Now scales with the device's actual density bucket via
     * {@link #densityMultiplier}. Deliberately BUCKETED (not the raw exact
     * density) — using the raw density would mean two devices at 2.0 vs 2.75
     * produce two different override sizes for the same tier, which
     * fragments both the Glide disk-cache key AND the Cloudinary CDN edge
     * cache per device model instead of per tier. Bucketing keeps the "one
     * URL per tier" cache-sharing win from AvatarSizeTier intact while still
     * being visually sharp on every density class.
     */
    public static int tierPx(Context ctx, AvatarSizeTier tier) {
        AvatarSizeTier effective = AvatarSizeTier.effectiveTier(ctx, tier); // FIX: low-RAM devices drop one tier
        // v1003: density was applied TWICE (dpToPx already * density, then * bucket) -> 64dp @2.75 = 528 px while the CDN
        // image (w_64, dpr_3) is only 192 px; Glide upscaled every avatar ~7x (~1.1 MB each). Now dp * bucket ONLY =
        // exactly the CDN pixel size, same sharpness, ~7x fewer bytes/decode time on every screen.
        return Math.max(1, Math.round(effective.dp * densityMultiplier(ctx)));
    }

    /**
     * Buckets the device's exact display density into one of 3 cache-friendly
     * retina multipliers, always rounding UP so we never under-resolve:
     *   density <= 1.0  (mdpi and below)      → 1.5x
     *   density <= 2.0  (hdpi/xhdpi)          → 2.0x
     *   density  > 2.0  (xxhdpi/xxxhdpi+)     → 3.0x
     * Avatars are small (max tier 150dp) so even the top bucket stays cheap
     * to decode — this only controls how sharp the smallest/cheapest devices
     * over-fetch, not how much the biggest devices under-fetch.
     */
    private static float densityMultiplier(Context ctx) {
        float density = ctx.getResources().getDisplayMetrics().density;
        if (density <= 1.0f) return 1.5f;
        if (density <= 2.0f) return 2.0f;
        return 3.0f;
    }

    /**
     * @deprecated Raw dp values fragment the Glide cache — the same avatar photo
     * requested at 28dp on one screen and 32dp on another produces two different
     * URLs/cache entries even though nothing about the image differs. Use
     * {@link #build(Context, String, AvatarSizeTier)} with a shared tier instead.
     */
    @Deprecated
    public static String build(Context ctx, String baseUrl, int sizeDp) {
        int sizePx = dpToPx(ctx, sizeDp) * 2;
        return buildPx(ctx, baseUrl, sizePx);
    }

    /**
     * @deprecated no {@link Context} available here means no adaptive
     * network-quality signal (see {@link AvatarNetworkQuality}) — this
     * always requests the flat "q_auto" level. Prefer
     * {@link #buildPx(Context, String, int)} wherever a Context is
     * reachable, which is every real call site left in the app (this
     * overload has no remaining callers — kept only as a safety net for
     * any external/reflective caller this pass didn't find).
     */
    @Deprecated
    public static String buildPx(String baseUrl, int sizePx) {
        return buildPx(baseUrl, sizePx, "q_auto");
    }

    /** Build a resized avatar URL for an exact target pixel size (already
     *  2x'd if needed), with the Cloudinary quality level chosen adaptively
     *  from the device's current connection (FIX #14 — see
     *  {@link AvatarNetworkQuality}). */
    public static String buildPx(Context ctx, String baseUrl, int sizePx) {
        String q = AvatarNetworkQuality.qAutoParam(AvatarNetworkQuality.current(ctx));
        return buildPx(baseUrl, sizePx, q);
    }

    private static String buildPx(String baseUrl, int sizePx, String qAuto) {
        if (baseUrl == null || baseUrl.isEmpty()) return baseUrl;
        String marker = "/upload/";
        int idx = baseUrl.indexOf(marker);
        if (idx < 0) return baseUrl; // not a Cloudinary delivery URL — return as-is, no-op

        // FIX (AVIF fallback detection): was f_auto (Cloudinary content-
        // negotiates the format from the request's Accept header) — but
        // Glide's OkHttp client doesn't send an image-format Accept header
        // the way a browser does, so f_auto had nothing real to negotiate
        // against here. Now picks the format explicitly from the device's
        // actual decode capability instead: platform AVIF decode
        // (BitmapFactory/ImageDecoder) landed at API 31 (Android 12) — below
        // that there's no native AVIF path, so WebP (universally decodable
        // since API 14) is requested instead. Still composes with the
        // (tier × density-bucket) split above, so each combination resolves
        // to exactly one cached CDN variant, now also split by this
        // OS-version format bucket.
        //
        // FIX (#14 — adaptive quality per network): qAuto is no longer
        // hardcoded "q_auto" — see AvatarNetworkQuality. A slow 2G/3G
        // connection requests a cheaper q_auto:eco/q_auto:low variant
        // instead, which is ALSO a distinct Cloudinary-cached CDN variant
        // (same "one URL per real input combination" property the
        // tier/density/format split already relies on), so this never
        // collides with the GOOD-network variant's cache entry.
        String transform = "w_" + sizePx + ",h_" + sizePx
                + ",c_fill,g_face," + qAuto + "," + bestFormatParam() + "/";
        return baseUrl.substring(0, idx + marker.length())
                + transform
                + baseUrl.substring(idx + marker.length());
    }

    /** AVIF where the platform can actually decode it (API 31+), WebP everywhere else. */
    private static String bestFormatParam() {
        return android.os.Build.VERSION.SDK_INT >= 31 ? "f_avif" : "f_webp";
    }

    // ── Responsive srcset (server-side, DPR-aware) ──────────────────────────
    //
    // build()/buildPx() above compute the FINAL retina pixel count on the
    // client (tier.dp * densityMultiplier) and bake that raw number into
    // w_/h_ — Cloudinary just delivers whatever exact pixel size it's told.
    // That's correct, but it means all the "how sharp should this be for
    // THIS device" math happens client-side, and two devices in the same
    // density bucket that ended up with a slightly different computed px
    // value would fragment the CDN cache further than necessary.
    //
    // buildResponsive() instead asks Cloudinary to do that math server-side:
    // it sends the tier's plain CSS-like size (w_<tier.dp>, h_<tier.dp>) and
    // a SEPARATE dpr_<bucket> parameter, and Cloudinary itself multiplies
    // them into the delivered pixel size at the edge. The client still only
    // ever issues ONE request for exactly the pixels it needs — same "one
    // smart URL" outcome as build()/buildPx() — but the retina computation
    // is now the CDN's job, and every device in the same (tier, dpr bucket)
    // pair is guaranteed to hit the exact same cached CDN variant, since the
    // two dimensions (logical size vs. density) are expressed as Cloudinary's
    // own independent transform params instead of pre-multiplied by hand.

    /**
     * v1117: sentinel avatarVersion for GROUP icons. Group icons are logos/collages, not faces, so the row
     * variant is cropped from the centre ({@code c_fill} without {@code g_face} — no face-detection pass when the
     * CDN derives a new variant) and carries no {@code ?v=} suffix (appendVersion ignores values <= 0).
     * Every place that builds a group row URL (row bind, look-ahead, cold-start seed, snapshot PNG name) must pass
     * this same value so they all produce the identical cache key.
     */
    public static final long GROUP_ROW_VERSION = -1L;

    /** Responsive variant of {@link #build(Context, String, AvatarSizeTier, long)} — see class doc above. */
    public static String buildResponsive(Context ctx, String baseUrl, AvatarSizeTier tier, long avatarVersion) {
        return appendVersion(buildResponsiveInternal(ctx, baseUrl, tier, avatarVersion == GROUP_ROW_VERSION), avatarVersion);
    }

    /**
     * v1119: chat-list ROW variant (DM avatar thumb OR group icon). Always the FLAT variant: centre crop, no
     * {@code g_face}. DM rows are fed from the 100x100 thumb (already a tight square crop made at upload), so a
     * face-detection pass on the CDN buys nothing and makes every first-time derivative slower. Because the
     * transform is now identical for DMs and groups, uploads can pre-generate it with one shared eager list
     * (CloudinaryUploader#rowEagerTransforms must mirror this string exactly). Group icons keep passing
     * {@link #GROUP_ROW_VERSION} (no ?v= suffix); DMs pass their avatarVersion as before.
     */
    public static String buildRowResponsive(Context ctx, String baseUrl, AvatarSizeTier tier, long avatarVersion) {
        return appendVersion(buildResponsiveInternal(ctx, baseUrl, tier, true), avatarVersion);
    }

    /** Responsive variant of {@link #build(Context, String, AvatarSizeTier)} — see class doc above. */
    public static String buildResponsive(Context ctx, String baseUrl, AvatarSizeTier tier) {
        return buildResponsiveInternal(ctx, baseUrl, tier, false);
    }

    private static String buildResponsiveInternal(Context ctx, String baseUrl, AvatarSizeTier tier, boolean group) {
        if (baseUrl == null || baseUrl.isEmpty()) return baseUrl;
        String marker = "/upload/";
        int idx = baseUrl.indexOf(marker);
        if (idx < 0) return baseUrl; // not a Cloudinary delivery URL — return as-is, no-op

        AvatarSizeTier effective = AvatarSizeTier.effectiveTier(ctx, tier); // same low-RAM downgrade as tierPx()
        // FIX (#14 — adaptive quality per network): see AvatarNetworkQuality —
        // same q_auto:<level> degrade-on-slow-connection buildPx() now does,
        // applied here too since buildResponsive() is the path ~95% of real
        // avatar binds actually go through (see AvatarBinderCore#url).
        // v1117: STABLE KEY for small tiers (<= 64dp: chat-list rows, member rows). The delivered bytes of a
        // 64dp avatar are ~2-4 KB whatever the q_auto level, so adaptive quality saves nothing here — but it put
        // the live network estimate INTO the URL, which is the key of the hot LRU, the L2 cache, the snapshot PNG
        // file name and Glide's disk cache. Whenever the estimate flipped (wifi<->mobile, bandwidth jitter) every
        // row missed all of them and the avatars were re-fetched / re-decoded and "built" on screen again.
        String qAuto = effective.dp <= 64
                ? "q_auto"
                : AvatarNetworkQuality.qAutoParam(AvatarNetworkQuality.current(ctx));
        // v1119: tiers <= 64dp request WebP on every API level. At that size AVIF saves ~1 KB but its CPU decode is
        // slower than WebP and Cloudinary's FIRST derivative generation for AVIF is much slower (same reason
        // buildCard() uses f_webp). Larger tiers keep AVIF on API 31+.
        String fmt = effective.dp <= 64 ? "f_webp" : bestFormatParam();
        String transform = "w_" + effective.dp + ",h_" + effective.dp
                + ",c_fill" + (group ? "" : ",g_face") + ",dpr_" + dprBucket(ctx) + "," + qAuto + "," + fmt + "/";
        return baseUrl.substring(0, idx + marker.length())
                + transform
                + baseUrl.substring(idx + marker.length());
    }

    /**
     * Same 3-bucket split as {@link #densityMultiplier}, expressed as a
     * Cloudinary dpr_ transform value instead of a client-multiplied pixel
     * count — kept as its own bucketing (not a raw density passthrough) for
     * the identical cache-fragmentation reason densityMultiplier documents.
     */
    private static String dprBucket(Context ctx) {
        float density = ctx.getResources().getDisplayMetrics().density;
        if (density <= 1.0f) return "1.5";
        if (density <= 2.0f) return "2.0";
        return "3.0";
    }

    // ── v557: status carousel card (100x160dp) server-side crop ─────────────
    private static final java.util.regex.Pattern CARD_VERSION = java.util.regex.Pattern.compile("/v\\d+/");
    private static final java.util.regex.Pattern CARD_OLD_LIMIT =
            java.util.regex.Pattern.compile("^c_limit,w_\\d+,h_\\d+,q_auto,f_auto/$");

    /**
     * Exact-size card crop: {@code w_<wDp>,h_<hDp>,c_fill,g_auto,dpr_<bucket>,q_auto<:level>,f_webp}.
     * The CDN delivers just the pixels the card needs (no client-side centerCrop work, far fewer bytes
     * than the old 320px c_limit thumb or a full-size mediaUrl fallback).
     *
     * Safe by construction: non-Cloudinary URLs, URLs without a version segment, and URLs that already carry a
     * transformation chain we don't recognise are returned unchanged. The legacy
     * {@code c_limit,w_N,h_N,q_auto,f_auto} thumb chain is replaced (cropping from the original, not from the
     * 320px derivative). WebP (not AVIF) on purpose: first-hit derivative generation on a brand-new status is
     * much faster than AVIF encoding.
     */
    public static String buildCard(Context ctx, String url, int wDp, int hDp) {
        if (url == null || url.isEmpty() || wDp <= 0 || hDp <= 0) return url;
        final String marker = "/upload/";
        final int idx = url.indexOf(marker);
        if (idx < 0) return url;
        final java.util.regex.Matcher m = CARD_VERSION.matcher(url);
        if (!m.find(idx)) return url;
        final int tStart = idx + marker.length();
        final int verSlash = m.start();
        if (verSlash < tStart - 1) return url;
        final String chain = url.substring(tStart, verSlash + 1);
        final String kept;
        if (chain.isEmpty()) kept = "";
        else if (CARD_OLD_LIMIT.matcher(chain).matches()) kept = "";
        else return url; // unknown chain (eager/video derivative etc.) — don't stack transforms on it
        final String qAuto = AvatarNetworkQuality.qAutoParam(AvatarNetworkQuality.current(ctx));
        final String t = "w_" + wDp + ",h_" + hDp + ",c_fill,g_auto,dpr_" + dprBucket(ctx) + "," + qAuto + ",f_webp/";
        return url.substring(0, tStart) + kept + t + url.substring(verSlash + 1);
    }

    public static int dpToPx(Context ctx, int dp) {
        return (int) (dp * ctx.getResources().getDisplayMetrics().density);
    }
}
