# v1118 — Chats-tab avatar pipeline: ultra-advanced pass (on top of v1117)

The row view (ChatRowAvatarView: one bitmap blit, zero per-row allocations), the L1/L2 caches, the snapshot PNG
seeding and the look-ahead were already tight. What was left was in the layers UNDER them:

1. Priority inversion (AvatarBitmapPipeline). A visible row (HIGH) that joined a still-queued look-ahead (LOW) load
   inherited LOW and waited behind every other queued request. bind() now re-issues the Glide request at the higher
   priority (generation counter; the superseded request's late callbacks are ignored, waiters/cancel semantics intact).
2. HTTP concurrency (AvatarHttpCache + CallxGlideModule). OkHttp's default is 5 concurrent calls PER HOST and all avatars
   live on one CDN host: a cold list loaded in waves of 5 and queued behind chat-media downloads. Avatar-sized Cloudinary
   URLs (`/upload/w_…,c_fill`) now route to a dedicated dispatcher (24/host, 48 total; same cache + connection pool,
   HTTP/2-multiplexed). Everything else keeps the old client.
3. Glide executors (CallxGlideModule). Source threads min(4,cores) -> 4..6, disk-cache threads 1 -> 2 (non-low-RAM devices
   only): RESOURCE disk-cache reads for 20+ avatars no longer serialize behind one thread.
4. Connection pre-warm (AvatarHttpCache.warmConnection). CallxApp evicts the whole connection pool on UI_HIDDEN, so every
   return to the app made the first cold avatar pay DNS+TCP+TLS. A debounced (20 s) HEAD on the CDN host root now opens
   the connection at cold start (parallel with the decodes), on first-frame seed and on ChatsFragment.onResume.
5. Re-seed on every open (ChatSnapshotCache.ensureAvatarsSeeded). No longer gated by a one-shot flag: bitmaps evicted
   during a long background stay are re-seeded from the tiny PNGs (top 8 rows, decode only on a real miss) before the list binds.

No server/rules/Functions change.
