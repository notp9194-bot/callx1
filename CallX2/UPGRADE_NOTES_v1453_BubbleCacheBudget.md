# v1453 - Bubble RenderNode cache budget + stale comments

- Shared RenderNode cache: count 192 -> 256, weight 288 -> 384 (scroll-back through long chats stays lookups).
  Low-RAM factor 0.5 -> 0.375 so low-RAM devices keep the old 96 / 144 budget; big devices still scale up to 2x.
- Comments in MessageBubbleCanvasView / MediaRenderer / MediaGroupRenderer updated to the 8dp bubble + fixed 8dp media corner.
- NOT changed on purpose: the 1dp shadow under light bubbles (recorded inside the cached node, replay cost ~0;
  removing it would hurt the look on light wallpapers).
Not built / not device tested.
