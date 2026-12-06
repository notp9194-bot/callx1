# v1073 — Wallpaper ultra perf pass (v1072 ke upar)

- **Zero-work repaint**: `ChatWallpaperManager.sVersion` har write par bump hota hai; `WallpaperApplier` view tag me (chatId, version, value) rakhta hai. onResume / theme apply par unchanged case me prefs lookup bhi nahi, sirf compare.
- **Early preload**: ChatActivity / GroupChatActivity chat id milte hi `WallpaperApplier.preloadFor()` — Glide decode layout inflate ke saath parallel chalta hai, baad ka `into()` memory-cache hit (no pop-in).
- **App idle warm-up** (`CallxApp` deferred init): wallpaper prefs parse + global wallpaper Glide memory cache me.
- **ImageDecoder (API 28+)**: preview decode ek pass me native scaled, EXIF khud handle (pehle 3 stream open + rotate copy). Purane devices par BitmapFactory fallback.
- **Off-main IO**: replaced file delete + `prefs.getAll()` ab background thread par; JPEG write buffered (64KB).
- **Orphan sweep**: bake ke baad pref likhne se pehle process mar jaye to bachi file 10 min baad auto-delete.
- `ChatWallpaperManager.get()` ab thread-safe.
