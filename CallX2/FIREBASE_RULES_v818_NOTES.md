# firebase_rules_FINAL_v818 (on top of v817)
Additive only — no existing `.read/.write/.validate` touched, nothing old breaks. Deploy FIRST.

New top-level nodes (all member-gated by `groups/$groupId/members/{uid}`):
- `groupSummary/$groupId`   read: member. NO client write (Cloud Functions only).
- `groupPresence/$groupId`  read: member. NO client write (Cloud Functions only).
- `groupAuditLog/$groupId/$logId`  read: member; create-only by group admins (same rule + validate as the legacy auditLog).
- `userGroupMeta/$uid/$groupId`  read/write: only `$uid` itself. `unread` number >= 0, `muted` boolean. Server writes via Admin SDK.

Not changed on purpose: `groups/$groupId/.write` (any member can still write any child). Tighten it only after
every client is on v1143+ and writes child-wise — otherwise old builds lose group edits.
