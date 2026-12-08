# v1198 NeonUltra
- `NeonExec` (core/ui): one shared 2-thread daemon bake pool + one main Handler + one prefs file (`neon_bake`) for NeonDrawables, NeonCardDrawable and NeonBackground (was 3 executors, 3 handlers, 3 prefs files at cold start). Saved sizes re-learn once on first run after update.
- `NeonDrawables`: badge / header avatar / header button / online dot now share read-only Paints from the static `Pal` (per VH only `Shape` + one `RectF` is allocated; was +2 Paints each).
- `NeonCardDrawable`: selection-overlay Paint is lazy (rows that are never tinted never allocate it).
- Not changed: card bitmap 3-slice (gradients are horizontal AND vertical, slicing would change pixels); `fg_chat_row_ripple_neon` (Resources already caches its ConstantState).
