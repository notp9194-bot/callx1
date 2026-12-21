# v1499 SongHead (on top of v1498) - first-sound: no network round trip, fewer hops
NOT built with Gradle / not device-tested.

1. SongNet.prefetchHead: first 512 KB of a song kept in RAM (6 entries, 5 min). Stream init (Range 0-..) is answered from it, or
   joins the fetch still in flight. Replaces the v1498 1-byte pre-connect.
   Triggers: touch-down on a not-local song (any network) and bind of the newest 2 received songs (unmetered network only).
2. Tap path: NOT_CACHED_GEN memo (set by touch-down / bind / earlier tap, cleared in onMusicCachedMain, ignored after a cache
   generation bump) lets a tap skip the AUDIO_TAP_EXEC disk check + main-post hop.
3. Stream MediaPlayer is created and setDataSource()d on the song thread right after init (prebuildStreamPlayer); the tap only
   attaches listeners + prepareAsync.
Files: SongNet, MessagePagingAdapter.
