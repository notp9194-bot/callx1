# v1192 NeonDrawablesCode
New `core/.../ui/NeonDrawables.java` replaces the neon XML drawables (rows, badge, chip, search, header ovals/dot)
with code drawables. Row/search/chip bake once per size into a shared static bitmap (draw = 1 drawBitmap);
badge/avatar/btn/dot draw straight to canvas with pre-built Paints (no alloc in draw()).
Backgrounds are set once per ViewHolder/view (not per bind) and removed from the neon layouts.
XML drawables are left in place (non-neon + fallback).
