# v1479 — Chat Display Mode switch (3-dot menu → Display Mode): remaining polish
Not built / not run (no Android SDK). Build in Android Studio first.

What a mode switch did before: sheet tap → prefs write → window bars + header + list padding + insets, all in the SAME frame
the sheet window was being torn down in. Now:

1. ChatDisplayModeBottomSheet: the tap persists the choice (cached, async disk) and dismisses; the host gets
   onChatModeSelected() from onDismiss(), i.e. AFTER the sheet has slid out (setDismissWithAnimation(true), 3-dot flow).
   No window/layout work during the exit animation. Double tap guarded (pendingMode). First-visit chooser
   (non-cancelable => not hideable) falls back to the normal immediate dismiss, still delivered from onDismiss().
2. ChatDisplayModePrefs: setMode() returns when the mode is unchanged; markAsked() returns when already asked
   (no SharedPreferences edit/disk write on a same-mode tap or on every later pick).
3. ImmersiveModeUtils.enterImmersive: window.setAttributes() (forces a WindowManager re-layout) only when the
   cutout mode really changes. It used to run on every enter (mode switch, rotation, night flip).
4. ImmersiveModeUtils.keepWallpaperPinned: when the ROOT HEIGHT changes (bars shown/hidden by the mode switch) the wallpaper is
   re-pinned inside the same layout pass (ViewRootImpl re-runs layout for a requestLayout made during layout in the same
   frame) instead of post() = one frame + one extra pass later. Keyboard / other changes keep the posted path.
5. ImmersiveModeUtils.applyTopInsetPadding / applyMode: switching TO Normal now removes the header's inset listener
   (it always returned 0 there but fired on every keyboard-animation frame), restores the header's base padding and parks it
   in DEFERRED_TOP so switching back to full screen re-installs it (v1478 mechanism).
6. ChatHeaderMode.ClipTop: one reusable Rect (View.setClipBounds copies it) — zero allocation when the list size changes,
   incl. every frame of the keyboard slow path in Normal mode.
7. ChatDisplayModeBottomSheet build: density + 3 theme colours resolved once per sheet (was getResources()/getColor() per
   dp() call / row / text).

Checked, no change needed: BottomSheetBehavior.setState(EXPANDED) in onViewCreated runs before layout, so it does not animate;
the legacy setSystemUiVisibility write in enterImmersive is already skipped by View when the flags are unchanged.

Files: ChatDisplayModePrefs, ImmersiveModeUtils (core); ChatDisplayModeBottomSheet, ChatHeaderMode (feature-chat).
