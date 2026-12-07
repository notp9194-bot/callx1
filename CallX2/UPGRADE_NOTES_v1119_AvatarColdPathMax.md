# v1119 — Chats-tab avatar: cold-path pass (on top of v1118)

1. Connection pool kept on UI_HIDDEN (CallxApp + AvatarHttpCache). UI_HIDDEN fires on every backgrounding; evicting the CDN
   pool there made every return pay DNS+TCP+TLS. Now UI_HIDDEN only flushes the HTTP cache journal (AvatarHttpCache.flushCache);
   the pool is evicted at TRIM_MEMORY_MODERATE+ (real pressure).
2. Eager row variants for DM avatars (CloudinaryUploader.uploadAvatar). The 100px thumb is uploaded with `eager`
   (w_64,h_64,c_fill,dpr_2.0|3.0,q_auto,f_webp) so the first viewer never waits for an on-the-fly derivative.
   Retries once without eager. Group icons use the same shared rowEagerTransforms(). Existing avatars derive on demand once.
3. WebP for tiers <= 64dp on every API level (AvatarUrlBuilder). AVIF saved ~1 KB at that size but decodes slower and its first
   CDN derivative is much slower. Larger tiers keep AVIF on API 31+. One-time cache-key change for <=64dp avatars app-wide.
4. Flat row variant (no g_face) for DM rows too: AvatarUrlBuilder.buildRowResponsive, used by ChatAvatarBinder.rowUrl (so row bind,
   look-ahead, snapshot, seed and warm all share the key). DM rows come from the 100x100 pre-cropped thumb; face detection added nothing.
   Other screens keep g_face.
5. Snapshot avatars are RAW ARGB_8888 files (ChatSnapshotCache, dir chat_row_avatars_v4) instead of PNG: restore = one read +
   copyPixelsFromBuffer, no inflate / BitmapFactory. ~75 KB per avatar in cacheDir. v2/v3 PNG folders are deleted once.
6. AvatarBitmapPipeline priority upgrade also works when the LOW request is still inside Glide's into() on another thread
   (previously skipped -> visible row stayed at LOW). startLoad() clears the stale request via the generation counter.
7. baseline-prof.txt: avatar pipeline classes (AvatarBitmapPipeline*, AvatarHttpCache, CallxGlideModule$AvatarRoutingFactory,
   ChatAvatarBinder, ChatSnapshotCache, AvatarUrlBuilder, AvatarSizeTier) added. Re-run :macrobenchmark:generateBaselineProfile
   on a device for the measured version.

Not done: ThumbHash placeholder for avatars (needs a stored hash per user: Firebase field + Room column/migration + upload change).
No server/rules/Functions change.
