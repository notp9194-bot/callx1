# v1417 — newest message hiding behind the floating input bar (1:1 chat)

Cause: the list's bottom padding zone lies under the floating capsule. A new tail row is laid out there (stackFromEnd keeps the old tail
pinned) and only the posted reveal scroll brought it up. That runnable returned silently when the list was not IDLE (burst of messages,
send right after a reveal, list settling) -> row stayed behind the capsule.

Fix (ChatActivity):
1. Reveal runnable: finger down -> gesture wins; own message -> stopScroll() + reveal; otherwise retries every 40 ms (max 12x).
2. snapTailClearOfInputStack(): after every reveal and after every input-stack-driven padding change, if the newest row's bottom is below
   (height - paddingBottom) it is scrolled up by the difference (only when the user is at the bottom, not touching the list).
3. Perf: the voice-recording strip is cached (was findViewById over the whole tree on every keyboard-animation frame in applyImeShift/apply).

Not build-tested (no SDK here). Verify: send/receive single + burst, send while list is flinging, multi-line send, reply bar open/close,
keyboard open/close with a message arriving.
