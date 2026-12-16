# v1452 - Softer, less pill-like chat bubbles

- MessageBubbleCanvasView.CORNER_RADIUS_DP 12 -> 8 (tail corner stays square, tail unchanged).
- Media + album corners decoupled: fixed MEDIA_CORNER_RADIUS_DP (8dp) instead of CORNER - inset (would have become 4dp).
  MediaViewerActivity's 8dp stays in sync.
- REPLY_CORNER_RADIUS_DP 8 -> 6 (stays inside the bubble corner).
- Draw cost unchanged (single drawRoundRect, radius-independent). Legacy XML bubble drawables (18dp) not touched.
Not built / not device tested.
