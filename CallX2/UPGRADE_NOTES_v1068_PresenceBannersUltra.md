# v1068 — Presence banners ultra pass (Watching / Typing / Live-typing / Recording)

Per-toggle (partner typing / arrives / leaves) cost is now ~zero on the main thread.

1. WatchingBannerCanvasView / TypingStripCanvasView / LiveTypingCanvasView are FIXED-SIZE views.
   setName()/avatar2/badge/preview text only re-centre what is drawn + invalidate(); no requestLayout() anywhere
   (the 20s "active Xm pehle" ticker and every keystroke preview used to relayout).
2. setVisibility(GONE) is mapped to INVISIBLE inside the 3 views; XML starts "invisible". show/hide = no measure/layout pass.
   Callers unchanged (they only compare against VISIBLE).
3. Typing dots = AnimatedVectorDrawable (drawable/avd_typing_dots + vd_typing_dots), RenderThread-driven. Choreographer loop,
   per-frame invalidate(rect), LUT and low-RAM 30fps throttle removed (the old clip-skip never worked on a hardware-recorded canvas).
4. hasOverlappingRendering()=false on all 3 views: BannerPriorityCoordinator / just-left alpha dimming no longer allocates a saveLayer.
   (Side effect: where the 2 watching avatars overlap, the overlap is slightly visible at 0.55 alpha.)
5. Pills are drawn by the views themselves (BannerShared.PILL, shared Paints) — no bg_watching_strip drawable inflated on first show / every chat open
   (LiveTyping had it in XML on every open); watching-banner ripple foreground replaced by a pressed overlay on the pill.
   Touches outside the drawn content fall through to the message list.
6. ChatPresenceController: hideVoiceRecordingStrip() no longer inflates the ViewStub (the initial "not recording" callback was inflating it at +160ms
   during chat open). Strip is pre-inflated on an IdleHandler ~1.2s after open instead, so the first partner recording is instant.

Not verified on device here (no Android SDK in the sandbox): please run a Perfetto/FrameTimeline check while the partner types, and
confirm the AVD dots animate on your min/target API devices. Syntax of touched Java/XML parsed OK.
