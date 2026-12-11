# v1407 — Unread divider: faster open

1. Both `insertSeparators` passes run inline (`SEPARATOR_EXECUTOR`) instead of hopping to ioExecutor per pair.
2. Opens without `unreadHint` (notification / deep link) count rows newer than the last-seen boundary
   (indexed COUNT, off main) before building the Pager, so the first page includes the divider.
   Note: only rows already in Room at that moment are counted.
3. Unread initial load cap 200 -> 400. Anchor is also posted when the divider arrives above the warm seed.
4. Removed unreachable chip-row blocks in `onBindViewHolderFullInner` (`bindChipRow` handles them).

Not built or run. Verify: unread 0 / 5 / 100 / 300, from chat list and from notification; Perfetto before/after.
