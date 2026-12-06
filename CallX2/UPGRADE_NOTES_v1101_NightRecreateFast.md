# v1101 — day/night rebuild of MainActivity: cheaper + smarter (on top of v1100)

1. Rebuild only when it is visible: onConfigurationChanged queues recreate() only if the activity is STARTED. If the flip
   happens while stopped/background, onResume() detects the mismatch (createdNightKey vs current uiMode) and rebuilds then —
   and returns BEFORE its dock/chrome/banner/mini-player work, which would be thrown away. A flip back to the original mode
   before the user returns (or before the posted runnable runs) cancels the rebuild entirely (re-checked at run time).
2. One coalesced request (`requestNightRecreate`, guarded by nightRecreatePending) — rapid dark/light toggles = one rebuild.
3. The rebuild no longer redoes once-per-launch background work: FCM token refresh, AppUpdateManager.check and
   YouTubeNotificationWorker.schedule are skipped when onCreate is a theme rebuild (static sNightRecreate marker, same process).
   Avatar / badge listeners / StatusCardViewPool warm-up still run (pool is owner-keyed, so it re-warms for the new instance).
4. Tab back-history (tabHistoryStack) is carried across the rebuild (static snapshot taken just before recreate()) -> back button
   behaves exactly as before the flip. (v1100 reset it.)
Not changed: manifest, deep-link/notification intent replay guard (v1100), rotation/screenSize never recreate.
Not compiled offline — run CI.
