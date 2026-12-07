# v1117 — Chats tab: group-row avatar "building on every open" → fastest path

## 1. Stable cache key (AvatarUrlBuilder)
Row URLs carried the LIVE network-quality level (q_auto / q_auto:eco / q_auto:low). That URL is the key of the hot LRU,
the L2 cache, the snapshot PNG file name and Glide's disk cache, so whenever the bandwidth estimate flipped every row
missed everything and re-fetched/re-decoded. Tiers <= 64dp (chat rows, member rows) now use a fixed `q_auto`
(a 64dp avatar is 2-4 KB at any level). Larger tiers keep adaptive quality.

## 2. Group-specific row variant (GROUP_ROW_VERSION = -1)
Group icons are cropped from the centre (`c_fill`, no `g_face` face-detection pass) and use one shared key across
row bind, look-ahead, cold-start seed, snapshot PNG and Room-restore warm. Sites switched: ChatListAdapter (x2),
ChatsFragment.chatAvatarSource, ChatSnapshotCache (x2), GroupChatListSource.
(One-time: group rows request a new CDN variant once per group, then it's cached.)

## 3. Group icons upload small + pre-generated (CloudinaryUploader.uploadGroupIcon)
Icons were uploaded at full camera resolution. Now: 512px JPEG 85% on-device, and Cloudinary `eager` pre-generates the
exact row variants (64dp, dpr 2/3, avif/webp) at upload time. If eager is rejected it retries without it. Used by
GroupInfoActivity + NewGroupActivity. (/cloudinary/sign already echoes+signs `eager`; no server change.)
Existing big icons benefit from #1/#2; re-uploading the icon also gets #3.

## 4. Cold-start seeding coverage (ChatSnapshotCache)
- WARM_AVATARS 14 -> 22 (seed budget 2.5 MB) — covers ~2 screens of DMs + groups.
- Fallback: if the first frame binds before background prewarm() finished, loadInstantSnapshot/loadInstantGroups seed the
  top 8 rows' avatars from their PNGs synchronously (a few ms).
- requestAvatarFlush(): after any row avatar decodes, the not-yet-saved top avatars are persisted (debounced 1.5 s) instead of
  waiting for the next snapshot save — so a changed icon is on disk for the next cold start.

## 5. Room-restore warm for groups (GroupChatListSource)
First 8 group icons are warmed with HIGH priority (were NORMAL on a bg thread -> lost the race to the row bind).

No server/rules/Functions change in this version.
