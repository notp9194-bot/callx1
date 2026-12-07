# v1162 — Footer Lite 2 (nav / FAB / badge / tab-switch perf)

Files: `activities/MainActivity.java`, `views/LiteBottomNav.java` (new), `res/layout/activity_main.xml`.
Not built / not run on device (no Gradle here). Build in Android Studio first.

1. **Status par 3 FAB band**: shared `fab_action` Status tab par INVISIBLE (`setMainNavVisible`); fragment ka pencil + camera FAB hi dikhta hai.
2. **Tab tap frame halka**: `onPageSelected` me sirf nav/header/FAB visibility sync. `setImmersiveMode` / `setReelsSystemBarsVisible` + `notifyReelsTabVisibility` (Reels resume / docked player) next frame ke baad ek coalesced run me (`scheduleTabHeavyWork`, Choreographer -> handler). Quick taps me latest tab jeetta hai.
3. **Swipe**: Chats/Status/Calls par pager swipe OFF (sirf nav tap). Reels tab par ON (wahan nav hidden hai, swipe/back hi bahar ka raasta). `ReelTabSwipeLock` abhi bhi Reels par swipe rokta hai (multi-photo reel).
4. **LiteBottomNav**: Material BottomNavigationView hata, custom 4-tab view (no indicator/label animation, no BadgeDrawable, no menu inflate). Same look: 64dp, 24dp icon, 64x32 pill, 12sp medium label, outline/filled icons. Reels avatar `setIconOverride` se (untinted). `@menu/bottom_nav_menu` sirf ids (R.id.nav_*) ke liye rakha hai.
5. **Badge coalesce**: `setBadge` sirf pending count likhta hai, ek posted flush apply karta hai; `clearBadge` turant + pending hataata hai.
