# v1064 — Header open-path, round 3 (on top of v1063)

1. NEW ChatHeaderBar (feature-chat/chat/ui): the header is ONE flat single-pass ViewGroup:
   bar -> [ChatHeaderBackView, avatar, ChatHeaderTextView, ChatHeaderActionsView]. Removed: toolbar LinearLayout,
   pill LinearLayout (0dp+weight children = measured twice), pill GradientDrawable background (painted in dispatchDraw).
   Same geometry as before; RTL mirrored. Child ORDER in activity_chat.xml matters (0 back, 1 avatar, 2 text, 3 actions).
   id ll_header_pill is gone; ChatNightModeRefresher calls b.toolbar.refreshColors().
2. Avatar: layout no longer sets android:src=ic_person (CircleImageView built + drew a vector Bitmap on every open even when
   a cached avatar replaced it a moment later). Placeholder is now set only when no avatar is known (ChatActivity / GroupChatActivity).
3. ImmersiveModeUtils.applyTopInsetPadding: last known status-bar inset is applied immediately, so the first inset dispatch
   no longer triggers an extra setPadding/requestLayout pass on the header after the first frame.
4. Night flip: back arrow + verified badge bitmaps use 2-slot (day/night) caches, and prewarmOppositeTheme now also
   pre-draws header icons / arrow / badge for the other mode (flip does no drawing on main).
5. Verified-badge batch prefetch for the header: already done by ChatListAdapter (VerifiedBadgeUtils.prefetch) -> no change.
6. Story ring: StoryRingGradientDrawable wrapper is already tiny and its bitmap is cached by size -> no change.
