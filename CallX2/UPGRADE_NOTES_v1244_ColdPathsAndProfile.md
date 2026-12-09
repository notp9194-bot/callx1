# v1244 — small safe wins from the app-wide scan. Client-only; rules + server files unchanged.
Build NOT verified (no javac/Android SDK in sandbox). Not measured on device.

1. ReelSequenceActivity: removed Thread.sleep(400) ("UX continuity") before launching the editor - pure added latency (bg thread, but it delayed the editor by 400 ms).
2. baseline-prof.txt: rules for ChatOpenPrefetch, ChatActivity.precomputeBindWork/buildModelUncached, ChatRepository.warmLastMessagesCaches
   (ChatAvatarBinder.warmHeader was already covered by the existing ChatAvatarBinder->*(**)** rule). The $start$0 lambda rule is a best
   guess at the synthetic name; if wrong it is ignored harmlessly. Real fix is still re-running :macrobenchmark:generateBaselineProfile on a device.
3. CallHistoryAdapter.openChat (Calls tab -> chat): warms the chat's last-messages snapshot via ChatRepository (own executor, not awaited).

## Looked at, deliberately NOT changed
- notifyDataSetChanged: the "344" count included comments. Real calls: 264 app-wide, HomeFragment 4 (one is documented as intentional),
  Calls tab already uses DiffUtil (v950). Blind refactor of 4+ screens without a build/device = regression risk, no measured gain.
- NeonTheme.save commit(): user-triggered theme switch that restarts the process; commit is intentional (state must persist before exit).
- Cold-start 2.4 s gap (CallxApp v1228 diag): needs a device log. Read "app: first main-looper message after onCreate": early = system-side
  launch delay; late = something queued on the main looper. Manifest only has the lean InitializationProvider (WorkManager initializer removed).
