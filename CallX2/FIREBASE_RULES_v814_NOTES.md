# firebase_rules_FINAL_v814 (on top of v813)

## New group "permission denied" — root cause
groups/$groupId/members/$uid `.validate` read the group's adminUid/createdBy/admins through
`data.parent().parent()` — i.e. the group as it was BEFORE the write. For a brand-new group that node does not
exist yet, so the creator's own member entry passed (`auth.uid === $uid`) but every OTHER member's entry
failed validation -> the whole group create was PERMISSION_DENIED.

Fix: new first alternative in both `.write` and `.validate`:
  (!data.parent().parent().exists() && newData.parent().parent().child('createdBy').val() === auth.uid)
i.e. "the group does not exist yet and this very write names me as its creator" (newData = post-write view).
Existing-group rules are unchanged (v813: creator/admin/adminAddOnly).

## Client (NewGroupActivity)
Step 1 groups/$id (setValue) then Step 2 ONE root updateChildren: userGroups/{uid}/{gid} for all members +
"created"/"added" system lines + chat-list preview (was N+3 separate fire-and-forget writes). Step 2 runs after
step 1 so userGroups/groupMessages rules (which read groups/$id/members/auth.uid) see the creator as member.
Failures now toast. Create button is guarded against double-tap.
