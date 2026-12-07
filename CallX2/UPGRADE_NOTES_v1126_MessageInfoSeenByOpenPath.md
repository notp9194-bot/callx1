# v1126 — Group Message Info / Seen-by open path

## Changes
1. **Sheet row pool actually works now + idle prewarm** (`MessageInfoBottomSheet`)
   - Old static `SHEET_VIEW_POOL` was cleared on every open: `setAdapter()` on a fresh RV (attachCount 0) and
     `setAdapter(null)` in `onDestroyView` both call `RecycledViewPool.clear()`. Now `swapAdapter()` both ways.
   - Pool is owned by the host (`SheetPoolHost`, implemented by `GroupChatActivity`) — no static views holding
     a dead Activity context.
   - `prewarmPool()` inflates preview + status + 3 headers + 10 member rows at idle on group chat open,
     2 per idle pass. First Info tap binds instead of inflating during the expand animation.
2. **Seen-by strip tap opens the same sheet** instead of `GroupReadByActivity` (no new Window/toolbar/theme,
   no cold RV, no `groups/{id}/members` read, no second receipt listener). Double-tap guarded.
3. **One Firebase listener per open**: removed the extra `addListenerForSingleValueEvent` fresh read; the
   persistent `GroupMessageReadObserver` first callback delivers the same snapshot.
4. **Observer tick**: remembered row index (no full paged-list scan per tick) and skips the bubble rebind when
   receipts are unchanged.
5. **DiffUtil payloads** in `MessageInfoAdapter`: live ticks rebind only changed fields (time/tick/name/avatar);
   tick `setImageResource` and name `setTextColor` guarded by last-shown value.
6. **Per-row seen-by memo invalidation** (`MessagePagingAdapter.invalidateSeenByRows`): readBy tick stales only
   its own row + the strip row above it, instead of `bumpSeenByEpoch()` wiping every strip. Used by
   `notifyReadByChanged()` and `applyRealtimeUpdate()` (global bump kept for view-type flips / unloaded rows).

## Not changed
- `item_message_info_member.xml` is already a single-level row — nothing to flatten.
- `GroupReadByActivity` is no longer launched from chat; class/layout kept (manifest entry) and can be deleted.

## Check on device
- Info tap and Seen-by tap: sheet opens, rows show, live Delivered→Read move works.
- Perfetto: `MessageInfo#prewarm` slices at idle after chat open; no `inflate` inside the sheet open.
