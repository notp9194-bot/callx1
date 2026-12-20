# v1484 - swipe-reply perf + bug polish (on top of v1483 ReplyBarFixedHeight)

Not built here (no Gradle) - compile + device test needed.

1. describe() cache (ReplyPreviewBinder): one resolve per message (identity + field fingerprint + 4s TTL); arm prefetch, release bind and base64 build now share it. Callers get a copy.
2. Lazy quote thumb (new chat/reply/ReplyThumbLoader, used by ChatActivity + GroupChatActivity): base64 build starts ~300ms after the bar shows, cancelled on retarget/cancel/destroy. If sent before the timer fires it is built inline once (E2E quote keeps its thumb).
4. Stale accent: ReplyPreviewBinder.setAccent() compares the view's REAL colour (no private tag); ensureReplyBarViews in both activities use it.
5. Group: received E2E image/video now gets the same async ThumbHash fallback as 1:1.
6. Dead code removed: ReplyBarView.java (+ keep rule in multidex-config.pro), unused helpers in ReplyStateManager.

Not done: #3 keyboard auto-open (behaviour change), #7 single reply-state source (bigger refactor).
Test: swipe+cancel fast, retarget image->video, send within 300ms of swiping an E2E image, theme change with bar open, group E2E image reply, font 1.3, RTL, dark.
