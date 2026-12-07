# v1142 — Chats-tab group row + group open: listener / parse / write diet
Build NOT verified here (no Android SDK). javac parse-check clean; GroupChatListSource logic compiled against stubs and
unit-simulated (memberPresence / auditLog / other-member unread = no emit; own unread, lastMessage, mute, member count = emit).

## 1. GroupChatListSource (biggest) — whole-node listener per group -> narrow child listener
Old: one ValueEventListener on groups/{gid} per group. That node also holds memberPresence (Cloud Function writes it on every
member's online/lastSeen/photo change), the per-member unread map (every message bumps N counters), members, admins, auditLog,
joinRequests, groupSettings. Each such write from ANY member re-ran Group.fromSnapshot (reflection + 4 maps + "no setter"
logs) on main in EVERY member's Chats tab, then saveGroup signature, then buildRows() for ALL groups.
New: one first full read (same parse, once) + one ChildEventListener. Only name/description/iconUrl/createdBy/adminUid/last*/
createdAt/unread[me]/mutedBy[me]/member count are applied; every other key returns at the switch. Emit/saveGroup only on a
real change. Room save signature, archive-on-new-unread and mute logic unchanged.

## 2. GroupInfoActivity
- groups/{gid} snapshot: reads only the ~10 keys it shows (no Group.fromSnapshot), bails on an unchanged signature
  (stops description EditText being overwritten while an admin types), header icon re-bound only if the url changed, Room
  get+insert only if name/description/icon changed.
- groupSettings listener removed + topicsEnabled one-shot read removed: both come from the same groups/{gid} snapshot
  (3 Firebase calls -> 1 listener).
- persistMembersToRoom: skipped when uid/name/role/photo/thumb are unchanged (lastSeen/online ticks used to delete+reinsert
  the whole group_members set).

## 3. Open path (row tap -> GroupChatActivity)
- ChatListAdapter.openGroupChat passes `unreadHint`; GroupChatActivity skips groups/{gid}/unread/{me}=0 when it is 0
  (a write + rules eval + round trip per open). Notification / deep-link opens (no hint) still reset.
- draft-prefs warm-up uses AppBgExecutor instead of a new Thread per open.

Row bind itself (ChatListAdapter.onBindViewHolder, canvas views, prewarm pools, GroupTypingHub) re-audited: no per-bind inflate /
alloc / listener left for group rows — not changed.

Device check: Chats tab with a busy group -> Perfetto: no Group.fromSnapshot slices while members go online/offline.
Open group with unread=0 -> no write on groups/{gid}/unread/{me}. Group Info: change description from another device while
editing -> your typed text stays until you save.
