# v1478 — Chat open path: header/display-mode polish (Normal + Full screen)
Not built / not run (no Android SDK). Build in Android Studio first.

1. ChatDisplayModePrefs: mode + "asked" flag cached in static volatiles (written through by setMode/markAsked).
   applyChatDisplayMode() runs on create + resume + every focus gain -> no SharedPreferences lookup per call any more.
2. ImmersiveModeUtils.barsAlreadyInState: window not attached yet (cold open: onCreate -> first onResume) = already applied
   by this activity -> skip the duplicate decorFitsSystemWindows/show/hide/bar-colour pass. First focus gain still re-checks real state.
3. ImmersiveModeUtils.applyTopInsetPadding: in Normal mode no inset listener / requestApplyInsets / lambda (inset is always 0).
   Bars that skipped it are remembered (weak) and hooked up by applyMode() if the user switches to full screen.
4. ChatHeaderBar: pill Paint + RectF allocated lazily on first floating draw; bar + divider Paints lazily in static mode
   (a chat open creates only the set its mode needs). List clip listener is now a field of the bar (no static WeakHashMap).
5. First apply before layout: no requestLayout/invalidate on the bar and no setLayoutParams on the date chip
   (the pending first measure/layout pass reads the new values).
Files: ChatDisplayModePrefs, ImmersiveModeUtils (core); ChatHeaderBar, ChatHeaderMode (feature-chat).
