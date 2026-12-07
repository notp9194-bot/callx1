# v1131 — Group sender name row: remaining polish (on top of v1130)

Build NOT verified here (no Android SDK; javac syntax-only pass, no parse errors) — compile + device-check before shipping.

## 1. Long names ellipsize, pill always visible (#5) — `GroupSenderTextMetrics`, `MessageBubbleCanvasView`
- `layoutGroupBadge()` now reserves [gap + pill] first; if the name is wider than what is left it uses a cached
  "Nam…" form (`GroupSenderTextMetrics.ellipsize`): one breakText + one measureText on first use, then a map hit.
- Cache holds one entry per name (last width cap), so a hit allocates nothing (no `name+maxW` key string built).
  Never splits a surrogate pair; trims trailing space before the ellipsis. Cleared on text-size change.
- Pill is now hidden only if even the pill alone does not fit the row.

## 2. Pre-baked pill bitmap (#8) — new `GroupBadgePillCache`
- One ARGB bitmap per (name colour, role) at the current text size / pill height (process-wide, max 32, cleared on
  size change). Draw = one `drawBitmap` at a pixel-snapped origin instead of AA drawRoundRect + glyph run.
- Bitmaps are never recycled on eviction (a RenderNode may still reference one). Build failure (OOM) -> inline fallback.

## 3. Geometry cache key
- Name-row geometry is re-laid-out on width OR `bubbleRect.left` change (was width only); name node already keyed on both.

Files: conversation/canvas/{MessageBubbleCanvasView, GroupSenderTextMetrics, GroupBadgePillCache(new)}.java
