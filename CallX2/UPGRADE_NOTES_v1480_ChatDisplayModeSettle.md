# v1480 — Chat Display Mode: second pass (switch double-apply + small allocs)
Not built / not run (no Android SDK). Build in Android Studio first.

1. ImmersiveModeUtils.applyMode: per-activity ModeState (mode + settle deadline). After a RUNTIME switch the bars hide/show
   asynchronously; the sheet's dismissal returns window focus at once and onWindowFocusChanged(true) -> applyMode() saw the
   OLD bars in barsAlreadyInState() and ran the full enter/exit pass a 2nd time. For 400 ms after our own switch a non-forced
   re-check for the same mode is skipped. Cold open, rotation (force) and focus re-asserts later are unchanged.
2. barsAlreadyInState: API 30+ reads the framework's cached WindowInsets directly (isVisible) -> no WindowInsetsCompat
   wrapper allocation on every resume / focus gain. < 30 keeps the compat path.
3. isLightBar: last (colour -> light) result cached in one volatile long -> no 3x Math.pow per enter/exit / applyBarColors.
4. ChatDisplayModeBottomSheet: the 3 Typeface.create() lookups are resolved once per process.
5. ChatMoreMenu warm-up worker: loads BottomSheetDialog / BottomSheetBehavior / ChatDisplayModeBottomSheet classes off the
   main thread, so the first sheet open does not pay the class load.

Deliberately NOT changed (checked):
- Explicit requestApplyInsets(decor) on a mode switch: ViewRootImpl coalesces every request into ONE dispatch per traversal and
  the bar show/hide already schedules one in the same frame, so removing it saves ~nothing and risks a stale header padding.
- onResume vs onWindowFocusChanged duplicate check: on cold open it already returns at once (window not attached); on a normal
  resume it is now one cached insets read. Skipping the resume pass could show the bars for a frame on return -> kept.
- Sheet theme stays Theme_Material3_Light_BottomSheetDialog like every other sheet in the app (its colours are already
  day/night via values-night).

Files: ImmersiveModeUtils (core); ChatDisplayModeBottomSheet, ChatMoreMenu (feature-chat).
