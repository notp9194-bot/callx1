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
