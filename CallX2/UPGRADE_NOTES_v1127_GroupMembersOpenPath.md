# v1127 — Group members on every chat open

1. **Names + roles persisted per group** (`GroupMemberSnapshot`, new): restored in `onCreate` next to the
   inline-avatar restore. The first `groups/{id}/members` callback is now a no-op diff, so
   `onMemberRolesChanged(all)` → `PAYLOAD_GROUP_SENDER` rebind of every visible name-run head no longer
   happens on each open. Info sheet / mentions / member count have data from the first frame.
2. **`applyResolvedProfile` dirty-check**: flush only when `putMemberPhoto()` reports a real change or a
   name actually changes (was: any non-empty photo → flush every open).
3. **`membersListener` diff-only**: scratch set reused; no `put` for unchanged names; a resolved/restored
   name is never overwritten by "Member"; `resolveMemberProfileIfNeeded` once per uid per screen;
   `refreshSubtitle` only when the count changes; `updateMembers` only on name/membership change.
4. **Presence = `ChildEventListener`**: a lastSeen tick delivers one member, not the whole group.
   Initial burst coalesced: one subtitle refresh + one batched `onMemberPhotosChanged` per frame.
5. **Dirty-only persists in `runPauseWork`**: `persistInlineAvatars` only when a photo url changed;
   member snapshot only when names/roles changed.
6. Subtitle painted once from restored state when listeners attach.

Device check: open a group twice — no sender-row rebind ~600ms after the 2nd open (Perfetto / layout
inspector), admin pills present on first frame, online count still live, a renamed/removed member updates.
