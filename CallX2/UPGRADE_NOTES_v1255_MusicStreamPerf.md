# v1255 - Music/song bubble: fastest first-play

Files changed
- core/.../utils/MediaCache.java
  - getCacheSizeBytes(): removed per-file Log.d (ran for every cached file on EVERY download).
  - evictIfNeeded(): dir scan at most once per 20 s (was before every download).
  - removed fos.getFD().sync() (3 places) - re-downloadable cache, tmp+rename stays atomic (50-300 ms per song).
  - copy buffers 8 KB -> 64 KB.
- core/.../utils/MediaE2ECrypto.java: public random-access helpers (STREAM_HEADER_LEN, FULL_FRAME_LEN, hasMagic, nonceOf, decryptChunk). Wire format untouched.
- core/.../utils/E2eStreamingAudioSource.java (NEW): MediaDataSource that Range-fetches + GCM-decrypts only the 64 KB chunks MediaPlayer needs (12-chunk read-ahead). Song starts after ~0.8 MB, seeks jump to the chunk. Per-chunk GCM auth kept. Unit-tested off-device (sequential, 200 random seeks, odd sizes, tamper).
- feature-chat/.../MessagePagingAdapter.java
  - E2E song tap: stream via E2eStreamingAudioSource; failure (no Range support / network / bad chunk) falls back to the old full download with % pill.
  - Plaintext song: plays from URL immediately.
  - Verified full copy cached in background after 3 s, Wi-Fi only (no surprise mobile data).
  - Spare MediaPlayer pre-built after a clip starts -> no constructor on the tap path.

Firebase rules / server (index.js, server_index.js): NO change needed. Streaming talks to the Cloudinary URL directly; rules already allow audio up to ~26 MB.
