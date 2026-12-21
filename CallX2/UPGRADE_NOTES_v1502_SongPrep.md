# v1502 SongPrep (on top of v1501) - song first-sound: pre-open stream on touch-down, cheaper E2E decrypt
NOT built with Gradle / not device-tested.

1. PRE-OPEN + PRE-PREPARE (adapter): touch-down (still a tap after 50 ms) on a not-yet-local RECEIVED song opens its stream source
   (first Range request answered from the prefetched head), builds the MediaPlayer and runs prepareAsync(). The tap only CLAIMS it
   (claimPreStream): prepared -> start(); still preparing -> listeners swapped on main. One slot, 20 s TTL, dropped on detach/destroy.
   Created WITHOUT a tee -> an unused one closes without queuing any resume / download. Tee is attached at claim (adoptTeeLate).
   E2E key: AUDIO_KEY_MEMO, else the same decrypt the tap would do, started at touch-down.
2. E2E decrypt (MediaE2ECrypto.decryptChunk): per-thread Cipher + SecretKeySpec cache, doFinal(buf, off, len); decodeFrames no longer
   copies each ciphertext frame. Encrypt/upload path untouched.
3. Tail-learning flag persisted (SongNet.ensureInit, SharedPreferences "song_net") - first song of a new process is tail-prefetched too.
4. Bind-time head prefetch for EVERY visible un-cached received song (Wi-Fi only, once / 60 s / url). SongNet keeps 12 heads (was 6).
5. Glyph race fix: the disk-check callback flips the newest holder that shows the url (SONG_GLYPH_HOLDER), not only the one that started it.
Files: MessagePagingAdapter, SongNet, MediaE2ECrypto, E2eStreamingAudioSource, PlainStreamingAudioSource.
