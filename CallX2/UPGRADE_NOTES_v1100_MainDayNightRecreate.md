# v1100 — Chats tab (MainActivity) did not re-theme on system light<->dark switch

Cause: MainActivity declares `uiMode` in configChanges, so a day/night flip never recreated it. onConfigurationChanged only
re-applied status/nav bar colours; everything inflated earlier (chat list rows, filter chips, bottom nav, header, status /
calls / reels tabs, cached drawables + ColorStateLists) stayed in the OLD theme.
Fix (MainActivity only):
- `createdNightKey` = day/night mode the instance was created under.
- onConfigurationChanged: when the system mode differs from createdNightKey -> queue ONE `recreate()` (decor.post, guarded by
  `nightRecreatePending` and isFinishing/isDestroyed). The framework then re-inflates every layout under the new configuration.
  Rotation / screenSize / keyboard changes are untouched (still no recreate).
- Selected tab: ViewPager2 restores its current item itself; bottom nav is re-selected by the page-change callback.
- onCreate: launch-intent handling (reel notification + `open_tab` deep link) now runs only when `savedInstanceState == null`,
  so a recreate does not replay it and yank the user back to the deep-link tab.
Trade-off: one brief activity rebuild on the (rare) theme flip, instead of a half-themed screen. Back-history of tabs resets.
Manifest unchanged (uiMode stays in configChanges so the flip is handled in code and rotation never recreates).
Not compiled offline — run CI.
