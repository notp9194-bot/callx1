# v1481 — Chat Display Mode: Normal-mode keyboard + rotation
Not built / not run (no Android SDK). Build in Android Studio first, then test the keyboard in BOTH modes.

1. ImmersiveModeUtils.applyImeBottomPaddingAnimated: in Normal mode (decorFitsSystemWindows(true) + windowSoftInputMode
   adjustResize, targetSdk 34 so the system honours it) the SYSTEM already resizes the window for the keyboard. The callback
   (padding / translate-only path, written for the edge-to-edge full-screen regime) now skips the whole IME animation there:
   no per-frame custom work and no way to shift/pad on top of the system's own resize. If the mode was switched while the
   keyboard was up, the leftover full-screen padding/shift is cleared once. Full screen mode is unchanged (fast path intact).
2. ChatActivity.onConfigurationChanged: forced applyChatDisplayMode(true) only for a day/night flip (bar colours/contrast);
   rotation / screenSize / keyboardHidden now use the normal non-forced check (real bar state; re-asserts only if the system
   changed the bars). GroupChatActivity already behaved this way (it returns early unless the night mode changed).

NOT done (needs device verification, bigger change): giving Normal mode the same translate-only keyboard fast path. That means
running Normal edge-to-edge too (decorFits false) and re-wiring: header/list top = status inset + 56dp (dynamic), root bottom =
max(ime, nav), wallpaper pin base, nav/status band colours. Worth doing only with a device to check each of those.

Files: ImmersiveModeUtils (core); ChatActivity (feature-chat).
