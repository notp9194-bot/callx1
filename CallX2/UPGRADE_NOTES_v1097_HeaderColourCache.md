# v1097 — header fill colour: shared day/night cache

- NEW ChatHeaderColors (feature-chat/chat/ui): 2-slot (day/night) process-wide cache of R.color.chat_input_bar_bg.
  ChatHeaderBar / ChatHeaderBackView / ChatHeaderActionsView read it instead of each calling ContextCompat.getColor
  (3 resource lookups per open + 3 per flip -> 1 per mode per process).
- Night flip: opposite mode is pre-warmed on the background thread via ChatHeaderBackView.prewarm(other)
  (already called by ChatNightModeRefresher.prewarmOppositeTheme) -> flip does no colour resolve on main.
- ChatHeaderBar.refreshColors(): skips invalidate() when the colour did not change.
- onDraw paths untouched (already zero-alloc: drawCircle/drawRoundRect with prebuilt Paints).
- Not compiled offline — run CI.
