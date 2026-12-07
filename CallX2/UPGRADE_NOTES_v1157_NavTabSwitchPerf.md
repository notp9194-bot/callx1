# v1157 - Bottom nav / tab switching perf

Not built or device-tested. Build once in Android Studio.

## Changes
1. **Header no longer resizes the pager.** ViewPager2 top margin is fixed at 0 (activity_main.xml and
   MainActivity.setMainNavVisible). ChatsFragment root (fragment_chats.xml) has paddingTop=56dp instead.
   AppBarLayout is now declared after the pager in activity_main.xml so it always draws/touches on top.
   Chats <-> other tabs now only flips header visibility; pager size is unchanged.
2. **FAB icons cached.** updateFab() keeps one Drawable per tab (AppCompatResources) instead of
   setImageResource re-inflating the vector on each switch.
3. **Badge listener work trimmed.** Contacts listener fingerprints the contact key set in its existing loop and
   calls syncStatusBadgeListeners / maybeStartLegacyStoryNotif only when contacts were added/removed
   (the status feed callback still re-runs them on feed changes). Fingerprint resets on detach.
4. **Tab layout prewarm.** New startup stage prewarmTabLayouts(): inflates fragment_status, fragment_calls,
   fragment_reels once on a MIN_PRIORITY worker thread and discards them (warms class/resource/drawable
   caches). Failures are ignored.

## Not changed (needs more than a client edit)
- Single `unreadCounts/{uid}` node: needs a Cloud Function + Firebase rules.
- Reels edge-to-edge always-on: needs inset handling in every tab, high regression risk without a device.
- ReelChatDockedPlayer reuse: constructor is cheap, real cost is in show(); reuse risks stale state.
- Root setBackgroundColor: already cached by chromeBackgroundColor.

## Check on device
- Header visible/clean on Chats; nothing hidden under it; Status/Calls start at the very top.
- Selection bar (long-press chat) still shows below the header.
- Voice mini player / return-to-call banner still show over the list.
