# v1003 — tierPx double-density fix (app-wide) + scroll-ahead warm that matches bind

- AvatarUrlBuilder.tierPx(): was dpToPx(dp) * bucket (density applied twice -> 64dp@2.75 = 528px vs CDN 192px, ~7x too big).
  Now dp * bucket = the CDN image's real pixel size. Fixes reels, status, community, search, profile, mentions, composite strips.
- AvatarBinderCore.prefetch(..., BindOptions): warms with bind()'s exact request (override/format/circleCrop/RESOURCE)
  instead of DATA bytes a RESOURCE bind never reads. Used by FollowAvatarBinder, TemplateUsesActivity.
- ChatAvatarBinder: cdnPx -> tierPx, prefetchImageRows() for ImageView-bound lists (GroupMemberAdapter),
  hot cache 4 MB (1.5 MB low-RAM).
- CallAvatarBinder: bind + prefetch share one options object with override(tierPx) (previously never shared a key).

## v1003b — chats tab avatar ultra pass
- Row avatar decoded at the exact draw size (47dp = 50dp box - 2x1.5dp border) and blitted 1:1 via an integer Rect
  (no per-frame resample, crisper, ~13% fewer bytes).
- AvatarBitmapPipeline.bind(..., Priority, cb): visible rows HIGH, look-ahead warms LOW (look-ahead never queues
  ahead of a visible row). Cold-open warms stay NORMAL.
- ChatAvatarBinder.prefetch: sliding-window dedupe (1 new row per step instead of 8 url builds + peeks),
  fast fling cancels still-queued look-ahead loads.
- ChatSnapshotCache: avatar folder v3 (old v2 folder deleted once), seed budget 2 MB.

## v1004b — group rows no longer pop in after open
Root cause: group rows come only from GroupChatListSource, which starts AFTER the first frame, then a Room query +
60 ms debounce; the instant snapshot held 1:1 rows only. So every open: 1:1 rows first, groups built in later
(plus partial emits from per-group Firebase events replaced the Room list one group at a time).
- ChatSnapshotCache (FORMAT 2): persists group rows (+ lastSenderName/pinned/muted/memberCount), merged with 1:1 by
  recency; loadInstantGroups(); their avatars are restored/warmed like the 1:1 ones.
- ChatsFragment: seeds groupRows from the snapshot before the first diff; saves snapshot with groups on every
  contacts/groups change; chatAvatarSource() now indexes the DISPLAYED adapter list (was `contacts` -> wrong rows
  warmed whenever groups were merged in).
- GroupChatListSource: no emit before the Room restore finished (no partial lists); warms top group avatars on the
  Room bg thread.

## v1006 — group side polish + Firebase rules v806
- Group typing moved OUT of the group node: groups/{id}/typing -> groupTyping/{id}/{uid} (FirebaseUtils.getGroupTypingRef;
  every reader/writer already goes through it). Before, each keystroke-toggle changed the node that every member's
  chat-list listener watches -> re-parse + list rebuild on every member's device. DEPLOY firebase_rules_FINAL_v806.json
  (only addition vs v805: the groupTyping node) BEFORE shipping this app build, or typing writes get PERMISSION_DENIED.
  Old app versions still write the old path, so typing indicators don't cross between old and new builds.
- GroupTypingHub: one ref-counted listener per group shared by all rows, 20 s linger (max 16 idle) so fling/scroll-back
  doesn't send listen/unlisten per row; re-attached rows get the last state instantly.
- GroupChatListSource: emit signature dedupe (no callback if nothing the list shows changed; archived set included).
- ChatSnapshotCache: save debounced 400 ms (latest wins; logout clear cancels a pending save); merge keeps pinned tier.

## v1007 — media viewer "Couldn't load · Tap to retry" did nothing (GalleryPagerAdapter)
- Retry only did notifyItemChanged() = rebind through the SAME failing source; it failed again instantly and the pill
  re-appeared identical (and a retried video re-prepared paused with the pill hidden).
- Now retryLoad(): instant "Retrying…" feedback, offline detection ("No connection"), received media -> proper download
  path (E2E key decrypt + real progress, damaged cache copy dropped), sent media -> bypass failing cache copy and try the
  remote, Glide memory cleared (OOM recovery), retried active video autoplays, "Still can't load" on repeat.
- startGateDownload: a download entry whose callbacks never returned no longer blocks every later tap (45 s stale guard).

## v1008 — media viewer polish
- mayPrefetch(): never key-less-prefetch a Media-E2E image (its remote url is ciphertext; MediaCache.get() saved it as if
  it were the photo -> undecodable "cached" copy -> "Couldn't load", never auto-deleted for sent items). Likely root of the
  sporadic failure; only the keyed download path fetches such items now.
- holderForItem (identity map): async download progress/error update the holder that shows the item NOW, not a recycled one.
- Glide.clearMemory() on retry only after an OOM-type failure (it dropped every avatar/thumb the chat needs again).

## v1009 — media viewer: no more double downloads
- Image (no thumb, not cached): Glide AND MediaCache.get() both fetched the same url at once (bytes twice, competing).
  Now one download via MediaCache, then the file is shown (bindCachedImage). Media-E2E items (ciphertext url) are never
  fetched key-less here (also removes another source of ciphertext-as-photo cache poisoning).
- Remote video: ExoPlayer streams the url; MediaCache.get() of the same file started at the same moment and fought it for
  bandwidth. File download now starts from onRenderedFirstFrame.
- HighResImageDecoder.isOversized() (file header read on the MAIN thread each bind) memoized; crossfade 400 -> 150 ms.

## v1010 — media viewer Firebase touchpoint
- MediaViewerActivity: chatPlayback presence is skipped when chatId doesn't contain the uid (group viewer opens with the
  groupId; the rule rejects it -> wasted write + onDisconnect round trip ending in PERMISSION_DENIED).
- Rules: no change needed for the viewer (gallery = Room/MediaCache; chatPlayback rule is already O(1), no root lookups).
