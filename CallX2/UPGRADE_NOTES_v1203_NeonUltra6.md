# v1203 NeonUltra6 (last neon drawable leftovers)
- `fg_chat_row_ripple_neon.xml` removed. Chat-row press ripple is now `NeonDrawables.chatRowRipple(ctx)` (code RippleDrawable, 30dp rounded mask, one shared ConstantState) set in `ChatListAdapter.VH`; `item_chat_neon.xml` no longer has `android:foreground`. No XML ripple/shape parse per ViewHolder.
- `NeonDrawables.Shape.onBoundsChange`: keeps the baked bitmap when the re-layout yields the same baked size (no LRU lookup / re-bake).
- `NeonBackground`: Paints/Paths built lazily (only when a raster is really needed); `blit` Paint is static.
- Not done on purpose: `NeonCardDrawable` 3-slice (its glow/stroke gradients scale with width and the fill with height, so slicing would change the pixels; it only holds ~2 bitmaps per size anyway).
- Not built/compiled in the sandbox (no Gradle/network) - compile once before shipping.
