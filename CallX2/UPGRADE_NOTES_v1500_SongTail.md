# v1500 SongTail (on top of v1499)
NOT built with Gradle / not device-tested.

1. Tail prefetch (SongNet): last 384 KB of a song is prefetched next to the head, so a prepare-time read of the file END
   (m4a moov, MP3 ID3v1/Xing) is answered from RAM. Self-learning: only switched on after a stream was seen reading its tail within
   3 s of opening (logcat tag `SongNet`: "prepare reads the song tail -> tail prefetch on"), in-memory per process.
2. Touch-down on one of the newest 2 received songs starts the head prefetch immediately (no 50 ms scroll debounce).
3. Head/tail join timeout 4 s -> 1.5 s (after that the tap sends its own request).
Files: SongNet, E2eStreamingAudioSource, PlainStreamingAudioSource, MessagePagingAdapter.
