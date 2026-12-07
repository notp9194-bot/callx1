# v1129 — Group sender name + Admin/Creator pill: "ultra" pass

Build NOT verified here (no Android SDK in the sandbox; Java parse-checked only) — compile + device-check before shipping.

## View (`MessageBubbleCanvasView` + new `canvas/GroupSenderTextMetrics`)
- **Name row moved to the overlay layer** (`drawDynamicOverlayLayer`, like the v895 pinned label). Removed from
  `computeSharedDecor()` -> rename / role / colour change = overlay redraw, never a node re-record; group rows
  from different senders can now share text nodes.
- **No measuring in `onMeasure`**: font metrics are static per text size (`ensureName`), name width comes from a
  process-wide name->width cache (set in `setGroupSender()` only when the name changes).
- **Size signature** keys only the row's presence (`'G'`), not the name string (width never affected size).
- **Role as byte**: `setGroupSenderRole(byte)` (ROLE_NONE/ADMIN/CREATOR); pill widths are 2 static values.
  `setGroupSenderBadge(String)` kept as a thin wrapper.
- **Pill geometry + colours precomputed** (`layoutGroupBadge`, `applyGroupBadgeColors`) on name/role/layout/width
  change; draw = one `drawRoundRect` + one `drawText`.
- `precomputeGroupSenderNames(names)`: off-thread width warm-up (bg executor).

## Adapter (`MessagePagingAdapter`)
- `groupRoleFor(uid)` -> byte (String switch). Old `groupBadgeFor` removed.
- `setGroupMemberNames(map)`: name row shows the member's **live** name (fallback: name stored on the message,
  also when the live name is the "Member" placeholder).
- Broadcast "📢 name" label cached per name (no concat per bind).
- `isGroupNameRunHead` 1-entry memo (row + row-above identity + epoch bumped on every dispatched change).
- `applyGroupedSpacing` px values resolved once (no DisplayMetrics lookup per bind).
- `onMemberLabelsChanged(uids)` (name OR role): HashSet lookups; broadcast rows included.
  `onMemberRolesChanged` delegates to it.

## Activity (`GroupChatActivity`)
- Members listener: `ValueEventListener` -> **`ChildEventListener`**. One member changes = only that child arrives.
  Bursts (initial load, many changes) are coalesced into one `flushMemberChanges()` per main-loop turn.
- Restored members who left while closed: one `addListenerForSingleValueEvent` on the same ref (served from
  the synced data) prunes by keys only.
- Name widths warmed off-thread from the restored snapshot and from every rename.
- Fixes: `toggleMemberAdmin` local put hid the change from the listener diff -> pill never updated; now refreshed.
  Profile-resolved names now update the visible name rows too.

Files: conversation/canvas/MessageBubbleCanvasView.java, conversation/canvas/GroupSenderTextMetrics.java (new),
conversation/MessagePagingAdapter.java, group/GroupChatActivity.java
