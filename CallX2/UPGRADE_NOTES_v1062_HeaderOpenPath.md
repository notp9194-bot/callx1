# v1062 — Header open-path optimizations (on top of v1061 floating header)

1. ChatMoreMenu: built lazily on first ACTION_DOWN of the ⋮ button (ChatActivity + GroupChatActivity), not at idle on every open.
   Rows share ONE click listener (id in view tag) and ONE Ripple ConstantState. Idle only runs the off-main-thread warm().
2. NEW ChatHeaderTextView (feature-chat/chat/ui): name + verified badge + status painted by ONE leaf view
   (replaces name-row LinearLayout, inner LinearLayout, tv_partner_name, iv_partner_name_verified, tv_status).
   Fixed height -> setStatus()/setVerified()/setName() only invalidate(); presence ticks never re-measure the header.
   API: setName / setVerified / setStatus / refreshColors (night flip). Binding id: chat_header_text.
3. Header pill is flat: [avatar(42dp, 2dp padding), ChatHeaderTextView]. Story ring = BACKGROUND of iv_partner_avatar
   (no ring ImageView / FrameLayout / ViewStub). Views in header: ~14 -> 8, depth 6 -> 3.
4. ImmersiveModeUtils.applyTopInsetPadding: setPadding only when the status-bar inset changed.
5. GroupChatActivity.refreshSubtitle: compares (online,total) ints first; String built only on change.

Deliberately NOT done (measured by reading, not worth it):
- narrowing the users/{uid} presence listener: key "status:"+uid is shared with ChatActivity profile reads, so extra
  child listeners would ADD work, not remove it.
- sharing the 4 ?attr/selectableItemBackgroundBorderless foregrounds: Resources already caches that drawable's ConstantState.

## Round 3 (micro + leak)
6. ChatActivity.updateHeaderStoryRing: StoryRingRegistry.register only once (was a synchronized map put per call).
7. LEAK FIX: ChatActivity.onDestroy now calls StoryRingRegistry.unregister(avatar). The static registry value
   (this::updateHeaderStoryRing) referenced the Activity and the key was reachable from it, so a destroyed chat
   Activity could never be collected.
8. GroupChatActivity.refreshSubtitle: online count is cached; the O(members) loop re-runs only when a member's lastSeen
   really changed (subtitleDirty) or an online member's 60 s window expired (onlineValidUntil). 30 s tick and
   photo-only presence snapshots skip the loop.
Not done: canvas "actions" view for the 4 circle ImageButtons (µs gain, high touch/a11y risk); presence parse (shared node).

## Round 4
9. android:forceHasOverlappingRendering="false" on toolbar, pill, avatar and the 4 circle buttons; ChatHeaderTextView
   overrides hasOverlappingRendering()=false -> no offscreen layer if the header's alpha is ever animated.

## Round 5
10. NEW ChatHeaderActionsView (feature-chat/chat/ui): voice / video / ⋮ circles painted by ONE leaf view
    (replaces 3 ImageButtons: bg shape + tint + ripple foreground each). Pressed feedback = translucent circle overlay.
    ACTION_DOWN callback prebuilds the ⋮ popup; ExploreByTouchHelper gives 3 accessible virtual nodes.
    Binding id: header_actions. Group: setCallsVisible(false). ⋮ popup anchors to this view (⋮ = right-most slot).
    Header now: toolbar -> [back, pill -> [avatar, text], actions] = 6 views (was ~14 in v1061).

## Round 6 (polish)
11. ChatHeaderActionsView: icon bounds computed in onLayout/direction change (was 3 setBounds per frame in onDraw).
12. ChatMoreMenu.warm(): one shared low-priority ThreadPoolExecutor (core 0, max 1, 60 s keep-alive) instead of a new Thread per chat open.
13. RTL (manifest has supportsRtl=true): ChatHeaderActionsView mirrors slot order/hit-testing/a11y bounds;
    ChatHeaderTextView right-aligns name/status at the start edge and puts the verified badge on the name's left.
Open decision: ChatHeaderTextView is clickable=true but has no listener (a11y "double tap" does nothing) -> wire to profile/group info, or drop clickable.
