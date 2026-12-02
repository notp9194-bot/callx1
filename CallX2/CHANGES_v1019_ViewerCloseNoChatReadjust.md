# v1019 — closing the media viewer no longer re-adjusts the whole chat (Normal display mode)

Cause: in chat "Normal" display mode the chat shows system bars but MediaViewerActivity was fullscreen
(theme windowFullscreen + hideSystemUI). Open/close flipped the bar insets under the chat, and ChatActivity then
re-applied the display mode on onResume AND onWindowFocusChanged: exitImmersive() re-set decorFitsSystemWindows,
show(bars), legacy flags and both bar colours every time -> full relayout. Immersive mode looked fine because both
windows had bars hidden already.

1. ImmersiveModeUtils.applyMode: idempotent (remembers last mode per activity + checks real bar visibility, skips if
   already correct). applyMode(..., force=true) for config changes (day/night recolour) - ChatActivity.onConfigurationChanged.
2. MediaViewerActivity: opened from a chat in Normal mode -> theme Theme.CallX.Fullscreen.Translucent.KeepBars
   (no windowFullscreen, chat bar colours), no hideSystemUI, decorFitsSystemWindows untouched, status-bar icon contrast
   mirrors chat. Insets never change, so the chat is not re-laid-out during/after the dock animation.
   Chat in Immersive mode: unchanged behaviour.
3. ChatActivity: viewer is an overlay, user is still "in the chat". onPause/onResume heavy work (presence writes,
   typing clear, Room snapshot, draft flush, docked overlay detach/attach, date receiver, recording/screenshot hooks)
   is skipped for a viewer launch (startActivity override detects MediaViewerActivity) and mirrored on resume; if the app
   is backgrounded from the viewer, the skipped pause work runs in onStop. Reply/forward/edit bridges in onResume still run.

Not compiled/run here. Test: chat Normal mode -> open photo/video -> close (button, back, swipe) -> no chat jump;
chat Immersive mode same; day/night toggle while chat open; Home from viewer then return (partner should see presence
drop while backgrounded); swipe-up reply / forward from the viewer still lands in chat. GroupChatActivity not changed.
