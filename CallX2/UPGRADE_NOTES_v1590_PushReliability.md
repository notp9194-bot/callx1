# v1590 - push speed/reliability
- App: failed message push is retried (PushRetryWorker). Sender-side mute no longer blocks the partner's push.
- Server (server_index.js = server_deploy/index.js): group history read and payload removed; group collapseKey removed;
  /notify reads 3 user fields; duplicate retries dropped. DROP_GROUP_HISTORY env is no longer used.
- Deploy server first, then ship the app. Firebase rules and functions unchanged.
- Java not compile-checked (no Android SDK).
