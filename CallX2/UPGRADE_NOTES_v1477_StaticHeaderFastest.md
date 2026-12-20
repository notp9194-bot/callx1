# v1477 — Static header (Normal display mode) performance polish
Not built / not run (no Android SDK). Build in Android Studio first. Full-screen (floating capsule) mode: no change.

1. No overdraw: ChatHeaderMode.apply() (new) sets rv_messages top padding = bar height and clips the list with
   View.setClipBounds(0, barH, w, h) in Normal mode, so the part of the list hidden under the opaque bar is never drawn.
   Rect allocated only when the list size changes (keyboard). Full-screen mode: padding 78dp, clipBounds null (as before).
2. Bar is 56dp (was 68dp = 52dp pill + 16dp padding) in Normal mode; status-bar inset (if any) is still added on top.
   Sticky date chip follows (bar + 8dp); watching banner already anchors to ll_floating_top_stack.
3. Bar colour (chat_unified_bg) comes from ChatHeaderColors 2-slot day/night cache + prewarm (no getColor per open / flip).
4. Draw = 2 non-overlapping rects (bar h-1, 1px divider), no allocation.
5. Static bar skips pill rect/radius maths in onLayout and pill colour work on day/night flip (pill colour re-synced when
   switching back to floating mode).
Files: ChatHeaderBar, ChatHeaderColors, ChatHeaderMode (new), ChatActivity + GroupChatActivity (applyChatDisplayMode).
