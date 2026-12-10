# v1338 — Group bubble name row tap + "View profile"

- Group chat: tapping the sender-name row at the top of a received bubble opens the same member sheet as the avatar tap.
- Member sheet: new "View profile" row (opens UserProfileActivity; hidden for your own uid).

Perf (zero extra draw/inflate/layout/paint cost):
- No new view, rect, paint or draw call. Hit-test is touch-only, computed from fields draw already maintains
  (groupNameX / groupNameShownW / groupSenderBaselineY / groupSenderTextHeight).
- Gated by hasGroupSender && groupSenderUid != null -> sent / non-group / cleared rows do zero work.
- ACTION_DOWN is not consumed: scroll, long-press and multi-select behave as before. Tap is swallowed
  (synthetic CANCEL to gestureDetector) only when the name tap is handled; multi-select mode falls through
  to the normal bubble tap.
- No adapter bind change, no per-bind flag, no extra allocation except one MotionEvent on a successful name tap.

- Admin/Creator pill after the sender name removed: all 3 bind sites now pass ROLE_NONE (no groupRoleFor lookup,
  no pill geometry/bitmap/draw). Member sheet still shows "Group admin/creator" text.

## Name-row perf cleanup (pill fully removed)
- Deleted GroupBadgePillCache + prebakeGroupPills (off-thread pill bake), pill paints/rect/fields, role setters,
  applyRoleFields, role width in nameNeedW, role colour work in setGroupSender. setGroupSender(name, uid) only.
- MessagePagingAdapter: removed groupRoleFor/ROLE_* ; 3 bind sites call setGroupSender(label, uid).
- layoutGroupBadge -> layoutGroupName: only resolves x + ellipsized text. Geometry is invalidated once in onMeasure
  (after bubbleRect.set) / on name change; draw now does a single flag check + one drawText (was 4 compares + pill blit).

## Member sheet perf
- Sheet built once (buildMemberSheet) and re-bound per tap; no dialog/view-tree rebuild. Dismissed in onDestroy.
- Double-tap guard (isShowing). prefetchFullPhoto once per url. selectableItemBackground resolved once.
- Canvas touch slop cached (was ViewConfiguration.get on every MOVE).
- Header avatar: ChatAvatarBinder.bind already paints L2 hits instantly, so no extra peek path was added.

## Final polish
- Member sheet pre-built on main-looper idle after group wiring (first tap is as fast as later ones).
- Sheet opens straight expanded (skipCollapsed + STATE_EXPANDED).
- Removed dead role code: adapter groupMemberRoles/setGroupMemberRoles, GroupSenderTextMetrics ROLE_*/badge widths/roleFromLabel.

## Sender avatar perf
- Adapter: isBubbleRunHead 1-entry memo (same epoch/keys as name run-head memo) -> tail + avatar share one compute per bind.
- Async avatar callback ignores rows that are no longer the run tail; setGroupSenderAvatarBitmap skips invalidate when hidden / same bitmap.
- GroupChatActivity: prefetchBatch (LOW, skips L2 hits) for restored member photos on open and for changed photos on presence flush.
- Not changed: avatar draw scaling (32dp TINY-tier bitmap -> 28dp rect). Hardware canvas scales for free; a 1:1 draw would need a 32dp avatar size (visual change).

## Final avatar/sheet polish
- INLINE_PERSIST_MAX 12 -> 32 (more members restored decoded on cold open).
- Member sheet prebuild delayed 600ms + idle (no contention with first load).
- GROUP_AVATAR_SIZE_DP 28 -> 32 (matches TINY tier bitmap -> 1:1 blit). Bubble text column is 4dp narrower; revert const to 28f to undo.
- Removed unused import in GroupSenderTextMetrics.
- Reverted GROUP_AVATAR_SIZE_DP back to 28f (look/width unchanged). The 1:1 blit branch in drawGroupSenderAvatar stays; it only triggers when bitmap size == rect size.
- Name row spacing: NAME_IN_TOP_PAD_DP 6 -> 4, NAME_IN_GAP_DP 3 -> 1 (name bubbles 4dp shorter, WhatsApp-like).
