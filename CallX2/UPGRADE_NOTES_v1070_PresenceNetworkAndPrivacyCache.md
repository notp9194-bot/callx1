# v1070 — presence: privacy-flag cache, batched typing writes, first-draw listener attach

1. SecurityManager flags (read receipts / chat-activity status) cached in ChatPresenceController, refreshed off-main at init and onResume.
   markRead() (per message) and writeViewingMessage() no longer hit EncryptedSharedPreferences on the main thread.
2. setOurTypingStatus(): typing + typingInbox written with ONE root updateChildren(); typingInbox onDisconnect re-armed at most once/min (was every flip).
3. ChatPresenceController.init(): batches 2/3 attach right after the first frame is drawn (OnPreDraw) instead of fixed +80/+160ms timers (600ms safety fallback).
4. ChatLiveTypingController partner preview listener -> ChatPresenceRepo (shared, grace-warm, properly unsubscribed).
5. One shared main Handler for ChatPresenceController / GroupWatchingController / ChatLiveTypingController.
6. PartnerPresence legacy fallback: 5 leaf listeners (online, lastSeen, privacy/ghost|incognito|lastSeenVisibility) instead of the whole users/{uid} node.
7. Recording strip prewarm also primes name + avatar, so the first partner recording needs no measure/decode/relayout.
Skipped on purpose: BannerPriorityCoordinator (already idempotent-guarded), GroupChatActivity typing label (built only on typing flips, negligible).
Not run on device (no Android SDK in the sandbox).
