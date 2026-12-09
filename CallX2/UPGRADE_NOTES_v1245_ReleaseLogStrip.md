# v1245 — release logging cost. Client-only; rules + server files unchanged. Build NOT verified, not measured.
1. app/proguard-rules.pro: -assumenosideeffects for Log.v / Log.d -> R8 removes ~399 calls (+ their string-concat args) from release/benchmark builds. i/w/e kept.
2. OpenPerfLog.add / TabOpenPerfLog.mark: logcat Log.d only when core BuildConfig.DEBUG (a syscall per mark on the open path).
   The in-memory buffers are kept in ALL builds, so the on-device timing viewers (Chats-tab open log, chat "paging debug" dialog) still work.
   Tradeoff: `adb logcat -s OpenPerf TabOpenPerf` is empty on release/benchmark builds; use the in-app viewers.
Not done (need you): cold-start 2.4 s gap diag, baseline profile regen on device, release signingConfig (still debug - needs your keystore).
