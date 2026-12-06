# firebase_rules_FINAL_v815 (on top of v814)
Message-info avatars and the group header photo needed NO rules change: both read paths were already allowed
(groups/$id/members + groups/$id/iconUrl via the member-read rule on groups/$id, users/$uid via `auth != null`).
Added cheap write-time validators only (no extra reads, no hot-path cost):
- groups/$groupId/iconUrl: string, <= 2000 chars (it is now listened to on every group open).
- groups/$groupId/members/$uid/name: string, <= 100 chars (member nodes are read by Info / Message-info / chat).

# App changes (v1111)
- Message info: member photos were read from groups/{id}/members/{uid}/photoUrl, which is never written
  (members only hold name/role/addedAt) -> placeholders. Now resolved from users/{uid} (photo/thumb/avatarVersion/name)
  through the new GroupMemberProfiles LRU: parallel, only missing uids fetched, repeat opens = 0 network.
  Ticks/lists do not wait for avatars. List uses AsyncListDiffer (rows moving Delivered->Read no longer rebind
  every avatar). Blank member names ("" from contacts without a name) fall back to the profile name.
- Group chat header: photo came only from the "groupPhoto" intent extra, which most entry points (new group,
  notifications, deep links, search) do not pass. Now: Room (instant/offline) then a single-string listener on
  groups/{id}/iconUrl, bound once (no rebind when unchanged), follows later icon changes, writes Room back.
  Placeholder is the group icon instead of the person icon.
