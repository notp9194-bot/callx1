# v1501 SongGlyph (on top of v1500)
NOT built with Gradle / not device-tested.

Received SONG bubble, cache state unknown at bind (fresh process / cache generation bump): shows the PLAY glyph at once instead of
flashing the download glyph. The bind's disk check (FILE_CHECK_EXEC) flips it to download (with size label) only if the file is really
missing, and records it in NOT_CACHED_GEN. A song already known as not cached still binds with the download glyph. Voice notes unchanged.
File: MessagePagingAdapter.
