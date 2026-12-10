# v1371 — View Once input-bar ultra-optimization

Per-chat-open work removed for the input-bar View Once toggle:

- `btn_view_once`: `ImageButton` -> flat `ViewOnceIconView` (draws one cached bitmap, press = 50% dim).
  No ImageView plumbing, no RippleDrawable.
- Removed per-open idle handler work: `TypedValue` + `resolveAttribute` + `setBackgroundResource(ripple)`.
- Opposite-theme prewarm idle handler / IO task registered only if not already warmed this process
  (`ChatNightModeRefresher.isWarmed()`).
- `ChatViewOnceController.isMaintenanceDue`: in-memory per-chat "known clean" memo
  (`isMaintenanceKnownClean`, main-thread safe). Re-open of a clean chat = no bg hop, no SharedPreferences read.
  Memo invalidated when a pending delete is queued, expires after the 24h purge interval.
- Click listener = method reference; picker option/duration tables + active color int are `static final`
  (no per-tap/per-toggle allocation, no `Color.parseColor`).

Files: activity_chat.xml, ViewOnceIconView.java (new), ChatNightModeRefresher.java,
ChatViewOnceController.java, ChatActivity.java.
