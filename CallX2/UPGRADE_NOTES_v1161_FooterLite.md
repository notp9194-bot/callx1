# v1161 — FooterLite (bottom nav + FAB perf)

1. Pager always full-size (margin 64dp removed). Chats/Status/Calls roots pad bottom 64dp themselves; Reels stays full-bleed. Reels <-> tabs = no pager relayout.
2. `setMainNavVisible`: no root `setBackgroundColor`, no `setLayoutParams`. Nav/FAB/divider use INVISIBLE (not GONE).
3. Overdraw: CoordinatorLayout background removed; nav bg = solid `?attr/colorSurface`; 1px `nav_divider` view (bg_bottom_nav.xml deleted).
4. Badges: BadgeDrawable kept per tab (styled once); `clearBadge` = `setVisible(false)`, no removeBadge/getOrCreateBadge churn.
5. FAB: fixed 56dp, `fabCustomSize`, `borderWidth=0`, elevation 2dp, no pressed/hover translationZ.
6. Nav labels: active/inactive same size + weight (sans-serif-medium 12sp), only colour differs.
7. Reels nav avatar: decoded 24dp circle cached in cacheDir (`reels_nav_avatar_<hash>.png`), cold start decodes PNG instead of Glide.

Test: Reels <-> Chats/Status/Calls switch, divider light+dark, badges show/hide, FAB icon per tab, Status/Calls FABs and list bottoms not hidden behind nav, Reels avatar after app restart.
