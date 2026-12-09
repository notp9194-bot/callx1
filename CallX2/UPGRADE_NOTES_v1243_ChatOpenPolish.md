# v1243 — 1:1 open polish (on top of v1242). Client-only; rules + server files unchanged (byte-identical).
Build NOT verified (no javac/Android SDK in sandbox). Not measured on device.

1. Bind prep for snapshot-restored messages (ChatOpenPrefetch + ChatActivity.precomputeBindWork)
   buildModelUncached's off-main prep (text/caption/poll/reply StaticLayouts, waveform, media bind caches, day key) only ran
   for Room-mapped messages. Messages restored from the disk snapshot skipped it, so the first bind of the warm seed built
   every layout on the MAIN thread. Extracted as ChatActivity.precomputeBindWork(Message); ChatOpenPrefetch now loads the
   snapshot on the bg pool and runs it for the cached 20. No snapshot -> ChatRepository warm (Room) as before.
   Note: precomputeLayout no-ops until MessageBubbleCanvasView knows its text width (first chat of a fresh process).
   NOT done: pre-building withDateSeparators - 20 items with cached labels is microseconds; no gain.
2. In-bubble partner avatar (24dp inline tier) warmed together with the header avatar on a tap (ChatAvatarBinder.warmHeader).
3. Scroll-time header warm now runs entirely on AppBgExecutor (url build, cache peek, Glide request) - no extra main work per scroll step.
4. ChatRepository.warmLastMessagesCaches primes Room hidden ids (merge, before seed) for scroll-warmed chats too,
   not only the tapped one. Cost: one small indexed query per not-yet-warm chat (empty for groups).

Check: Perfetto "ChatActivity#onCreate" / first-bind time on a cold open, before vs after; delete-for-me message must not flash back.
