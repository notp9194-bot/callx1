# v1065 — Header micro pass (on top of v1064)

1. NEW ChatHeaderAvatarView replaces CircleImageView for iv_partner_avatar: round (circle-cropped) bitmaps from the avatar
   pipeline are blitted with drawBitmap (no BitmapShader / matrix / 3 Paints per setImageBitmap); vector placeholders
   (ic_person / ic_group) are clipped to the padded circle. Story-ring background unchanged (not clipped).
2. ChatHeaderActionsView: ExploreByTouchHelper is created lazily (a11y service already enabled at attach, or the first
   getAccessibilityNodeProvider() call) instead of on every open. Behaviour with TalkBack is unchanged.
3. ChatHeaderTextView: font metrics (2 native getFontMetrics calls) computed once per process / text-size change and shared.

Not done (gain below measurement noise, or already covered): per-open avatar URL string (same-URL tag check already skips
repeats), non-capturing lambdas / IdleHandler in setupToolbar, sharing Paint instances (per-view colour state).
