# v1493 SongCache2 (on top of v1492)
- SongTee (new): positional temp-file writer + chunk bitmap. Stream stops early -> partial is KEPT; later pass fetches only the missing chunks (E2eStreamingAudioSource.completeTee / PlainStreamingAudioSource.completeTee). No re-download of already-heard bytes.
- PlainStreamingAudioSource (new): plaintext songs are Range-streamed (256 KB chunks) and tee'd into the cache file = ONE download for player + cache (was stream + a second full download). Server without Range -> old URL stream + background copy.
- MediaCache.adopt(): finished tee is RENAMED into the cache (was a full copy of 20-50 MB). Guard: never deletes an already-adopted result.
- MediaCache.getMusic(): songs download on their own low-priority single thread (images / voice notes keep the 3 shared threads). pin()/adopt() use a light single thread, pin() skips a song touched in the last 5 min.
- evictIfNeeded(): one dir listing for size check + eviction.
- Not done (on purpose): per-URL memo invalidation on eviction (eviction only runs past 200 MB), chat-open prefetch of the first chunks of uncached songs (extra data use).
