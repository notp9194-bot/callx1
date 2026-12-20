# v1476 — Chat header: Normal mode = static solid bar, Full screen (Immersive) = floating capsule (unchanged)
Not built / not run (no Android SDK). Build in Android Studio first.

3-dot menu -> Display Mode:
- **Normal**: classic full-width solid header glued to top (chat_unified_bg, 1px divider, no pill, no grey circles;
  back arrow, avatar, name + status, call / video / ⋮ icons directly on the bar). Status bar colour already matches.
- **Full screen (Immersive)**: floating capsule header exactly as before (no change).

Files:
- ChatHeaderBar: setStaticBar(boolean); dispatchDraw paints solid bar + divider instead of pill when on; refreshColors handles day/night.
- ChatHeaderBackView / ChatHeaderActionsView: setCircleBackground(boolean) (circles skipped in Normal mode).
- ChatActivity + GroupChatActivity: applyChatDisplayMode() now also calls binding.toolbar.setStaticBar(!immersive)
  (runs on create / resume / mode pick, so switching mode in the sheet updates the header instantly).
Geometry / children / ids unchanged in both modes -> list padding, banners, watching banner anchors untouched.
