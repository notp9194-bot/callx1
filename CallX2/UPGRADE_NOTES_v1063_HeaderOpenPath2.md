# v1063 — Header open-path, round 2 (on top of v1062)

1. ChatHeaderActionsView: icons = process-wide IconTintCache bitmaps (was 3x getDrawable + mutate() + setTint per open,
   3 vector draws per frame). onDraw = 3 drawCircle + 3 drawBitmap. Header icons are prewarmed in IconTintCache.prewarmChatInput.
2. ChatHeaderTextView: verified badge is NOT loaded in the constructor any more; rasterised once per (size, day/night) per
   process on the first verified draw; refreshColors() no longer reloads it.
3. ChatHeaderTextView: content description built lazily in onInitializeAccessibilityNodeInfo / onPopulateAccessibilityEvent
   (was string concat + setContentDescription + a11y event on every setName/setStatus presence tick).
4. ChatHeaderTextView.onMeasure: no measureText when width is EXACTLY (0dp + weight child, measured up to twice).
5. ChatAvatarBinder.bind(5-arg): BindOptions memoised (was one allocation per bind). (AvatarBinderCore already did the
   synchronous L2 peek + same-url skip, so no extra peek needed.)
6. StatusCacheManager.ringState(uid): hasUnseen + hasStatus in ONE pass, StorySeenState prefs lookup only when needed.
   ChatActivity.updateHeaderStoryRing uses it.
7. NEW ChatHeaderBackView: back circle as one leaf view (was ImageButton + GradientDrawable bg + tint + borderless ripple).
   Header is now 3 custom leaf views + pill. Pressed = translucent overlay; click/sound/a11y via stock View.
   ChatNightModeRefresher calls btnBack.refreshColors().
8. ChatMoreMenu.warm(): returns immediately when the process-wide part is done and there is no chatId (no Runnable/executor hop).
