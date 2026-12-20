# v1482 — Chat Normal mode: same translate-only keyboard fast path as full screen (API 30+)
Not built / not run (no Android SDK). Build in Android Studio first, then TEST THE KEYBOARD IN BOTH MODES (open, close, rotate,
switch mode, with and without wallpaper, 3-button and gesture navigation).

Why: Normal mode = decorFitsSystemWindows(true) + windowSoftInputMode adjustResize -> the SYSTEM resized the whole chat on every
frame of the keyboard animation (full measure/layout of the screen per frame). Full screen mode already moves the bottom content with
translationY only and lays out once (v1415 fast path).

1. ImmersiveModeUtils.applySoftInputForMode (R+): Normal -> SOFT_INPUT_ADJUST_NOTHING, Full screen -> the manifest's ADJUST bits
   (captured per activity in ModeState.origAdjust). Only the ADJUST bits change (state bits kept) and only when they differ.
   IME insets + their animation are delivered regardless of the soft-input mode, so applyImeBottomPaddingAnimated drives Normal too.
2. ImmersiveModeUtils.effectiveImeBottom: Normal mode subtracts the navigation-bar inset from the IME inset (the decor is already
   padded by the nav bar and the IME inset is measured from the screen edge) -> no nav-bar-height gap above the keyboard. Used in
   onStart / onProgress / onEnd.
3. < R keeps the system resize (no IME insets are delivered without adjustResize there); the callback skips the animation as in v1481.

Checked, no change: the popup menu's tap -> sheet path. FragmentTransaction.commit() is already posted to the next loop iteration and
PopupWindow.dismiss() removes its window synchronously, so the sheet build is already apart from the popup removal. Deferring it
further would only add latency to every menu item.

If the input bar sits too high / low above the keyboard in Normal mode: revert applySoftInputForMode's NOTHING branch (one line)
and the behaviour is v1481's.

Files: ImmersiveModeUtils (core).
