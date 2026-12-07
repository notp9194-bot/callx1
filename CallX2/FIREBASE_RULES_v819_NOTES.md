# firebase_rules_FINAL_v819 (on top of v818)
One additive line, nothing existing touched:
- `contacts/$ownerUid/$partnerUid/unread` `.validate`: `newData.isNumber() && newData.val() >= 0`
  (every writer in the app already writes a number: setValue(0), ServerValue.increment(1), server Admin SDK bypasses rules).
Root multi-path updates from the v1144 client (`contacts/{me}/{partner}/...` + `contacts/{partner}/{me}/...`) are covered by the
existing `$partnerUid .write` (owner OR partner) — each path is checked at its own location, so no other rule change is needed.
Deploy: any time (client works on v818 too). Unchanged on purpose: partner may still write any child of the row.
