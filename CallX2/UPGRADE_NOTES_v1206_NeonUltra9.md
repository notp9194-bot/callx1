# v1206 NeonUltra9 (fix 8 + 9, last remaining neon items)
- Fix 8: new core `NeonRing` (code ring, 1.5dp oval stroke, one pre-colored Paint, same brand_accent/text_muted tokens as `circle_status_unseen/seen.xml`). `StatusListAdapter` (my-status + contact rows) and `CallHistoryAdapter.applyRing` use it; no GradientDrawable inflate per row, no-op when the same ring is already set. `ring` ImageViews in `item_status_neon` / `item_my_status_neon` lost `android:src`. Classic layouts and the 3 XML drawables are untouched (still used elsewhere).
- Fix 9: `ForwardNeonView.prewarm()` / `persistSize()` use `NeonExec.io()` (now public) instead of raw `new Thread()`. Dark flag is cached per uiMode (one int compare on attach / config change).
- Not built/compiled in the sandbox (no Gradle/network) - compile once before shipping.

# v1207 NeonUltra10
- `item_my_status_neon` add (+) icon: `android:tint`/`src` removed; `MyStatusVH` sets the shared pre-tinted `NeonIconCache` bitmap (fallback to resource + color filter if the cache returns null).
- Baseline profile: added rules for `NeonCircleImageView`, `NeonRing`, `NeonIconCache`, `NeonExec` and `ForwardNeonView$*` (were missing, so they ran interpreted on first open). Regenerate with `./gradlew :macrobenchmark:generateBaselineProfile` on a device for a measured profile.
- `NeonCardDrawable`: left as is on purpose. Bitmaps are already shared per (w,h,state) via the 16-entry LRU and pre-baked off-thread; the per-ViewHolder drawable is a RectF + a few fields, so bucketing would gain nothing.
- Overdraw (window NeonBackground + row background + canvas views) needs a device check with "Debug GPU overdraw"; not changed.
- Not built/compiled in the sandbox (no Gradle/network) - compile once before shipping.
