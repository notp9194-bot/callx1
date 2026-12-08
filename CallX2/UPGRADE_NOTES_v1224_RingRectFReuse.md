# v1224 — ring drawable fallback RectF reuse

- StoryRingGradientDrawable / HighlightRingDrawable: fallback path `new RectF` per draw() -> one reused field (`fallbackOval`).
  Zero allocation in draw() on every path now.

Deliberately NOT changed (risk > gain without a device/build):
- Status rebuild on a background thread: statusMap / seenMap / myStatuses are plain HashMaps mutated on the main thread by
  many Firebase/Room callbacks; moving the loop off-main needs a full snapshot + generation guard, or it races. The rebuild is
  already debounced (150 ms), signature-skipped (bsig) and dirty-gated (v952), and getSeenAt / prefs reads are memoised.
- Calls/Status shared RecycledViewPool: Calls already pre-inflates into its pool (v951) and Status has StatusCardViewPool;
  the two rows are different view types, so a shared pool gives no reuse.

Not build-tested (no Gradle/SDK here). Measure with TabOpenPerfLog / StatusPerf ("StatusTab#rebuild") before doing more.

## + item_status_card badge icons (default theme card create)
- item_status_card.xml: removed android:src / android:tint from iv_card_type, iv_card_muted, iv_card_cf, iv_card_add_big, iv_card_add
  (5 vectors/tints were parsed on EVERY card inflate even while GONE). iv_card_avatar placeholder src kept (always visible).
- StatusListAdapter: badge() sets play/muted/cf-star once, on first show, from DefaultDrawables shared state;
  whitePlus() uses the shared pre-tinted NeonIconCache bitmap for both "+" badges.
- Verify: video badge, muted badge (stacked under video badge), close-friends star, my-card "+" (big tile and small badge, white), hidden tile.

## v1226 — ic_person placeholders + hidden row (create-time only)
- item_status_card (avatar) and item_highlight_album (cover): android:src="@drawable/ic_person" removed; set once in the ViewHolder
  constructor from DefaultDrawables.res() (shared ConstantState) instead of an XML vector parse per inflate.
- item_status_hidden_row (Hidden updates screen): ?attr background + 2 android:src removed; set in VH ctor from DefaultDrawables.
- Not touched: item_call_history_sheet (two VHs, tiny bottom sheet) and item_status_seen_bubble (chat MessagePagingAdapter path).

## v1227 — Chats tab reopen + chat call-history sheet
- ChatsFragment.onCreateView: pinned/archived prefs are read + copied into the sets ONCE per Fragment instance (`listPrefsLoaded`),
  not on every view re-create. Safe: the sets are updated in place and persisted by pin/archive; CallxApp only reads that prefs file.
- ChatsFragment.ChatCallHistoryAdapter (call sheet opened from chat list): same treatment ContactCallHistoryAdapter got in v951 —
  no parseColor / toLowerCase / SimpleDateFormat+Date per bind, label/icon/tint only on style change, time + duration only on change,
  quick-call listener created once per ViewHolder (was a new lambda per bind). Direction rules and time/duration text are unchanged.
- Verify: Chats tab reopen keeps pinned/archived order; pin/archive still persist across app restart; call sheet from a chat row shows
  missed (red) / incoming (green) / outgoing (purple), voice vs video icon, duration, and the quick-call button starts a call.

## v1228 — chat open (from on-device logs, DEBUG build)
Evidence: chat-open log showed list growing 22 -> 37 -> 52 -> 68 in ~250 ms with a reanchor REFRESH, and the first ~19 rows reported
areContentsTheSame=FALSE with ONLY `reactions=false`.
- ChatActivity: new PAGING_INITIAL_LOAD = 45 used only for PagingConfig. INITIAL_LOAD (20) stays for the Room warm fetch / Firebase
  limitToLast. With PREFETCH_DIST=30, a 20-row first page made Paging chain-load more rows right after open; one first page
  >= prefetch + visible replaces the chain with a single insert. (Paging source already uses max(pageSize, loadSize).)
- MessagePagingAdapter: `sameReactionMaps()` — null reactions == empty reactions (warm snapshot rows carry null, Room rows an empty
  map; plain equals() said "different" => full rebind + re-record of those rows on open). Used by DiffUtil.areContentsTheSame and the
  two Objects.equals(cur/current.reactions, incoming.reactions) rebind checks.
- CallxApp: two diagnostic marks ("first main-looper message after onCreate", "main looper first idle") to locate the ~2.4 s gap
  between Application.onCreate end and MainActivity.onCreate (main busy vs system-side).
Not changed: viewHolder pool sizes (251 creates cost 414 ms / 28 s — not the frame bottleneck, root cause not proven), Firebase
setPersistenceEnabled (must stay first FirebaseDatabase call, sync), RenderThread cost (cmdIssue/gpu ~6.5 ms each) — needs a
GPU-overdraw / profile-GPU-rendering capture; release/baseline-profile build is also needed before trusting these numbers.
