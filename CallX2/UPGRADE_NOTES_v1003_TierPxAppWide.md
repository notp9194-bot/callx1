# v1003 — tierPx double-density fix (app-wide) + scroll-ahead warm that matches bind

- AvatarUrlBuilder.tierPx(): was dpToPx(dp) * bucket (density applied twice -> 64dp@2.75 = 528px vs CDN 192px, ~7x too big).
  Now dp * bucket = the CDN image's real pixel size. Fixes reels, status, community, search, profile, mentions, composite strips.
- AvatarBinderCore.prefetch(..., BindOptions): warms with bind()'s exact request (override/format/circleCrop/RESOURCE)
  instead of DATA bytes a RESOURCE bind never reads. Used by FollowAvatarBinder, TemplateUsesActivity.
- ChatAvatarBinder: cdnPx -> tierPx, prefetchImageRows() for ImageView-bound lists (GroupMemberAdapter),
  hot cache 4 MB (1.5 MB low-RAM).
- CallAvatarBinder: bind + prefetch share one options object with override(tierPx) (previously never shared a key).
