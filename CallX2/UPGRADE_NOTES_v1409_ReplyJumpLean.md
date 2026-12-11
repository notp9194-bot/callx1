# v1409 — Swipe reply / jump to original

1. Jump to an unloaded original loads ~15 rows before and ~30 from the target (was up to 400 after it).
   The window behaves as "not at bottom" until it reaches the newest message; send / back-to-latest
   rebuilds the newest window.
2. Swipe overlay is created at idle (with the reply bar) instead of on the first touch.
3. Reply thumbnail rebind: cached pool key; decode callback allocated only on a cache miss.
4. Accessibility detach listener returns early when nothing is decorated.
Also: window sizing now applied after the previous generation's seeding (v1408 flag path was oversized).

Not built or run. Test: tap quote of a very old / recent message, scroll down to latest, send after a jump
(text + photo), receive while jumped, back-to-latest, chip, first swipe right after open, TalkBack reply.
