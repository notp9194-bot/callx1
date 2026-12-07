# v1156 — Bottom nav: WhatsApp-style visibility + perf

Visibility
- Nav full-width (was wrap_content 260-380dp), 64dp tall (was 58), icons 24dp (was 22).
- Selected tab: light-green pill (nav_indicator), dark-green icon/label, bold 12sp active label,
  filled icon (ic_nav_*_filled) vs outline icon when inactive.
- Inactive colour darker in light mode (nav_inactive #475569); night keeps #9AA3AE.
- Badge: WhatsApp green (nav_badge) instead of red.
- Menu titles moved to @string (tab_chats / tab_reels / tab_status / tab_calls).
- 0.5dp top divider via bg_bottom_nav layer-list; elevation 8dp -> 0 (no shadow pass).
- ViewPager bottom margin 58 -> 64dp (XML + setMainNavVisible), FAB margin 72 -> 78dp.

Performance
- nav_container FrameLayout wrapper removed (1 view + 1 background layer less);
  MainActivity.navContainerView now points to bottom_nav.
- onPageSelected only calls setSelectedItemId when the selected id differs
  (no re-entrant listener call on tap, no bogus "reselected" event).
- Badge colours set only when the badge is (re)created, not on every count change.
- Reels avatar tint removal: direct findViewById(R.id.nav_reels) instead of looping the menu view.

New behaviour
- Re-tapping the Chats tab scrolls the chat list to top (ChatsFragment.scrollToTop()).
