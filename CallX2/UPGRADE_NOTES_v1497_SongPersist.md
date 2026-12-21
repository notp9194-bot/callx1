# v1497 SongPersist (on top of v1496) - WhatsApp-style "downloaded stays downloaded"
NOT built with Gradle / not device-tested.

1. Media cache moved from getCacheDir() to getFilesDir() (same folder name `callx_media_cache`, one-time rename migration, so
   nothing is re-downloaded). Android no longer wipes downloaded songs under storage pressure.
2. Partial songs (tee file + bitmap) live in filesDir/callx_song_tee and are kept 14 days untouched (was 24 h in cacheDir).
3. A resume of a partial has NO size / network limit any more (was: > 20 MB only on Wi-Fi). The user tapped the song = consent.
4. Eviction: the 200 MB soft limit removes only UNPINNED files (oldest first). Pinned = played/downloaded songs; they are dropped
   only beyond a 2 GB hard cap (oldest first). "Clear cache" (clearAll) still removes everything.
Unchanged on purpose: songs are still not auto-downloaded in the background (v1278 policy, tap = download + play).
Files: MediaCache, MessagePagingAdapter, baseline-prof.txt.
