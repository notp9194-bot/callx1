# v37 — Compact premium link card (chat + group chat)

- Link bubble fixed at 210dp, 3dp border, 5dp card corners; tail-side top corner stays sharp like the bubble.
- 2:1 thumbnail, darker info panel, 12sp title, subtitle, letter badge + domain; time and ticks inside the card.
- Raw URL hidden when the message is only the link.
- Play button: same PlayGlyph on a smaller dark disc.
- Thumbnail decoded at card size (YouTube capped at hqdefault's 480px).
- Channel posts keep the previous card.

Includes v34, v35, v36.

Files: MessageBubbleCanvasView, LinkPreviewRenderer, MessagePagingAdapter.

Not compiled or device-tested (no Android SDK here).
Check: sent/received with and without tail, link-only and text+link, reply + link, group chat name row, long text + link, light theme.
