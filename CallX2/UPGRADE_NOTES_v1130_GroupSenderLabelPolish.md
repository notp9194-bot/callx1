# v1130 — Group sender name row: polish pass (on top of v1129)

Build NOT verified here (no Android SDK; Java parse-checked only) — compile + device-check before shipping.

## 1. Name row in its own RenderNode (`MessageBubbleCanvasView`)
- `drawGroupSenderName()` records name + Admin/Creator pill into a per-view `RenderNode` ("gname") and replays it
  from the overlay layer. Re-recorded only when label / role / colour changed (`groupNameNodeDirty`) or the row
  geometry moved (view w/h, `bubbleRect.left`, baseline). Footer tick / seen-by / reaction / highlight redraws
  no longer re-shape the name glyphs or rebuild the pill. Software canvas -> inline fallback.

## 2. Label-only payload (`MessagePagingAdapter`)
- New `PAYLOAD_GROUP_LABEL` (used by `onMemberLabelsChanged`) -> `bindGroupLabelOnly()`: setGroupSender +
  setGroupSenderRole only. No avatar resolve, tail check or spacing pass. If merged with `PAYLOAD_GROUP_SENDER`,
  the full sender path handles both. Excluded from the seen-by epoch bump.

## 3. Real bold face
- `groupSenderPaint` / `groupBadgeTextPaint`: `Typeface.DEFAULT_BOLD` instead of `setFakeBoldText(true)`
  (no per-glyph stroke pass). `GroupSenderTextMetrics` warm paint mirrors it. Visual: true bold, slightly
  different glyph shapes/widths.

## 4. Members reconciliation (`GroupChatActivity`)
- The one-shot value read is attached only when members were restored from `GroupMemberSnapshot`, and skips the
  key walk when `getChildrenCount() == memberNames.size()` (memberNames is a superset -> equal sets).

## 5. Child parsing
- `applyMemberChild`: raw `getValue()` + `instanceof String` (skips the class-mapper path). A non-string
  name now falls back to the "Member" placeholder instead of throwing.

Note: snapshot persist was already on onPause (`runPauseWork`, v1127) — no change needed there.

Files: conversation/canvas/MessageBubbleCanvasView.java, conversation/canvas/GroupSenderTextMetrics.java,
conversation/MessagePagingAdapter.java, group/GroupChatActivity.java
