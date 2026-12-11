# v1375 — Quick-forward button perf (on top of v1374)
1. Idle neon bitmap (dark+light) prewarmed on a background thread (MessageBubbleCanvasView.prewarmForwardButton, called from the pool warm-up) -> first forwardable bubble draw is a cache hit.
2. Removed dead FORWARD_BTN_BITMAP_CACHE / getForwardButtonBitmap().
3. drawForwardButton: forwardBtnRect/forwardHitRect recomputed only when bubbleRect/side/density changed (was every overlay draw).
4. setQuickForwardVisible: no invalidate() while the view is not attached (first draw on attach covers it).
5. onTouchEvent: forward hit-test only on DOWN/UP/MOVE-while-pressed/CANCEL-while-pressed.
6. Legacy bindMessage path uses shared quickForwardEligibleType() (cached textHasUrl; same type set as canvas incl. gif/sticker/reel_link).
