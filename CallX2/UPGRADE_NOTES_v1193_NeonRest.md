# v1193 NeonRest (#6-#9)
6. NeonBackground.prewarm(app) from CallxApp.onCreate: last window size persisted (prefs neon_bg_size), sBmp rasterised off-thread before MainActivity's first frame.
7. LiteBottomNav: neon bar (Inset+Gradient), tints and every item's selected/idle drawable built once (ensureNeon); setNeon switch = setBackground of a cached drawable.
8. ic_brush_neon: 9 <path> circles merged into 1 path (same look).
9. ForwardNeonView: android:src removed from item_message_sent/received (vector was inflated but never drawn); idle/pressed = one drawBitmap of ForwardNeonButton.staticBitmap, ForwardNeonButton painter now lazy (only when animation plays).

# v1194 NeonPolish
- NeonDrawables: static Pal (colours/sig) + static ripple highlight; baked kinds no longer allocate Paints; bake is a thread-safe static fn; sizes persisted (prefs neon_drawables_sizes) and re-baked + prepareToDraw off-thread by NeonDrawables.prewarm (CallxApp).
- LiteBottomNav.render: per-item cached pill drawable; text colour / tint / selected / icon only set when changed.
- ForwardNeonView.prewarm: idle bitmaps (dark+light) baked off-thread from last-run size.
- NOT done: NeonBackground RGB_565 (quantises neon_bg -> visible seam vs views painted with the exact colour).
