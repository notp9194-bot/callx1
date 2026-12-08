# v1182 — Neon theme: notification badges = Bright Red #FF1F1F (base: v1181, not built / not run)
Only when NeonTheme.ON. Default theme badges unchanged (green).

- core: new color `neon_badge` (#FF1F1F, day+night) + drawable `bg_neon_badge`
- Chat list unread pill (ChatRowMetaView) + groups unread pill (ChatListUnreadBadgeView) — muted stays grey
- Bottom nav badge (LiteBottomNav)
- Header bell badge + heart-contact badge (activity_main_neon.xml)
- Status unseen-count badge (item_status_neon.xml)
- Channel unread badge (ChannelSectionAdapter) + folder-tab unread badge (ChatsFragment.addFolderChip)

## v1183 polish (perf)
- NeonTheme.BADGE_COLOR: single constant, used by chat row / group pill / nav badge
- NeonTheme.ON no longer volatile (set once in CallxApp.onCreate; theme change restarts app) -> cheaper reads in bind paths
- ChatListUnreadBadgeView: colour cached in static COLOR_ACTIVE
- ChannelSectionAdapter: badge drawable set once in FollowedVH ctor, not per bind
- Status neon badge: wrap_content pill (fits 2-3 digits), capped "99+"

## v1184 ultra perf (badges)
- New core `BadgeLabels`: interned labels ("", "1".."99", "99+") + per-label measureText cache (recomputed only if text size changes)
- ChatRowMetaView / ChatListUnreadBadgeView: zero String alloc per bind; skip relayout+redraw when visible label unchanged (e.g. 100 -> 101 both "99+"); onMeasure no longer calls measureText
- LiteBottomNav, MainActivity bell + heart badges, Status + Channel adapters: use BadgeLabels, reference compare instead of equals
