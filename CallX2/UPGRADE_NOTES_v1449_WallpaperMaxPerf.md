# v1449 - Wallpaper max perf (WallpaperApplier only)

1. Overdraw: root `chat_unified_bg` fill is dropped while an opaque wallpaper is painted (restored when wallpaper is
   removed / translucent / not painted yet). Original root bg is remembered per root view.
2. Solid colour: opaque colour is now the root background itself; the full-screen ImageView stays GONE
   (one fill, nothing to pin, keyboard translate-only path stays allowed). Translucent colour keeps the old ImageView path.
3. First open after process start: owned baked file no longer starts a second Glide decode. apply() waits for the
   decode preloadFor() already started (waiter list, painted on main thread when it lands). Glide is only the fallback
   if the decode fails. Software-bitmap fallback calls prepareToDraw() off the first frame.

Not built / not device tested. Check: light+dark mode, image + solid colour + no wallpaper, switch between them,
keyboard open/close, rotate, first open after force-stop.
