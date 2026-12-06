# v1115 — Group invite link: WhatsApp-style preview, join only on tap

## Problem
Opening an invite link joined the group immediately (JoinGroupActivity called /group/join on launch).
Link previews, accidental taps, forwarded links and anyone opening a link all caused instant membership.

## Now (WhatsApp behaviour)
1. Link opens a preview card: group icon, name, "Group · N members", description, and
   "Join group" (or "Request to join" when admin approval is on) + Cancel.
2. Nothing changes in the group until the person taps the button.
3. Already a member → no card, opens the chat directly.
4. Request already sent → button shows "Request sent · pending approval" (disabled).
5. Network failure on the tap → button comes back so they can retry from the same card.
6. Reset/invalid link → toast + close (the preview endpoint checks the token too, so a revoked link reveals nothing).

## Server (server_deploy/index.js, server_index.js)
- NEW POST /group/invite-info (auth required, read-only): groupName, groupPhoto, description, memberCount,
  approvalRequired, alreadyMember, requestPending. Reads 7 small nodes in parallel. Rate limit now 40/min/uid
  (preview + join share it).
- POST /group/join unchanged (it is only called from the button tap now).

## App
- core/utils/GroupInviteClient: preview() added (shared OkHttp, same retry/warm-up).
- JoinGroupActivity: preview card (res/layout/activity_join_group.xml, drawable/bg_invite_join_btn.xml).

## Deploy
Server first (Render), then app. Rules (v816) and Cloud Functions (v1114) unchanged.
