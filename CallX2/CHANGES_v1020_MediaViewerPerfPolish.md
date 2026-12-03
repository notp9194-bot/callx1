# v1020 — media viewer open/close: perf polish

1. Lazy inflate: PlayerView (+PlayerControlView) and ViewPager2 are ViewStubs now (view_media_viewer_player.xml /
   view_media_viewer_pager.xml); MediaViewerActivity.playerView()/pagerView() inflate on first use. A photo open
   inflates neither. All former binding.player/mediaPager uses go through those accessors; "hide" / "is it there"
   checks use playerViewRef/pagerViewRef so they never inflate.
2. Baseline profile: viewer + gallery + swipe helper + BubbleCropDrawable + primer/shutter + gallery builder + ImmersiveModeUtils
   (wildcard HSP rules + class rules). Regenerate with macrobenchmark on a device for measured numbers.
3. Per-frame work in dock/fade animations: setChromeAlpha() skips hidden chrome views; setScrimAlpha() skips unchanged values.
4. Gallery window growth (prepend/append chunks) waits for the pager to be idle (runWhenPagerIdle) instead of
   notifyItemRangeInserted + setCurrentItem mid-swipe.

Not changed: video-open shutter aspect (needs VideoShutter internals + first-frame size; shutter stays bubble-aspect until the
first frame), GroupChatActivity pause/resume skip, chat-side ensureMediaVisible timing.
Not compiled/run here. Test: photo open/close, video open/close, gallery swipe near window edges, select mode,
voice-on-image, rotate while open, back during open animation.

## v1021 — Telegram-style close target
Removed scheduleDockTargetVisible()/ensureDockTargetRunnable: swiping between photos no longer scrolls the chat behind
the viewer. Close = dock if that message's bubble is visible (>=60%) right now, else fade (already in closeViewer()).
MediaViewerRectProvider.ensureVisible stays as unused API.

## v1022 — more viewer polish
1. Neighbour prefetch (MediaCache + thumb preloads) runs when the pager is IDLE, not on every selected page of a flick.
2. Gallery pages: cross-fade only on the tapped page (bubble bitmap -> sharp photo); other pages swap instantly
   (no TransitionDrawable alloc / blended draws while swiping). Single viewer keeps its cross-fade (always the tapped page).
3. Video shutter: VideoShutter paints the bubble crop inside the true-aspect frame (openAspectHint / startShutterAspect),
   so the first video frame replaces it without a pop. Unknown aspect = old behaviour.
4. GroupChatActivity: same viewer pause/resume deferral as ChatActivity (presence, typing, snapshot, typing strip); deferred work
   runs in onStop if the app is backgrounded from the viewer. Day/night change forces ImmersiveModeUtils re-apply.
Not done: Glide pauseRequests() during swipe (pages bound mid-fling would stay blank until idle) — prefetch gating is the safe
half; TextureView->SurfaceView swap for long video playback (needs device testing; PlayerView surface type is fixed at inflate).
Not compiled/run here.
