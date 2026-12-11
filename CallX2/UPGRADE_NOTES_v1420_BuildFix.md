# v1420 — compile fixes (CI log from v1419)

1. ChatActivity: `emptyChatView` was declared twice (my v1418 added a second field). Removed it; canShift() uses the existing field,
   which is assigned when the empty-state ViewStub is inflated.
2. ChatActivity (pre-existing since v1403): `postDelayed(this::onChatFirstFrameDone, ...)` sat inside an anonymous OnPreDrawListener,
   so `this` was the listener -> `ChatActivity.this::onChatFirstFrameDone`.
3. GroupChatActivity (pre-existing since v1405): `ContextCompat.deleteSharedPreferences` does not exist. Uses Context.deleteSharedPreferences
   on API 24+, clear() + file delete below (minSdk 23).
