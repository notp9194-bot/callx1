# firebase_rules_FINAL_v816 (on top of v815)
Group invite-link join now goes through the server (POST /group/join, Admin SDK), so the rules stay strict:
`groups/$groupId` is still member-read-only (non-members never read the group or its invite token).

Changes (2, both write-time only — no extra reads, no hot-path cost):
- groups/$groupId/joinRequests/$uid `.write`: the requester (auth.uid === $uid) may now only DELETE (cancel) their own
  request. Creating a request is done by the server after it validated the invite token; admins approve/reject as before.
  Without this a non-member could write a join request straight into any group and skip the token check.
- groups/$groupId/inviteToken: `.validate` string, <= 64 chars (client now writes a 24-char SecureRandom hex token).

Known remaining gap (deliberately NOT changed, would break Community "OPEN" auto-join):
- groups/$groupId/members/$uid still allows `auth.uid === $uid` (CommunityRepository.resolveGroupAccessType writes
  groups/{gid}/members/{self}). Moving that call to the server lets a later version drop the self-add clause too.

Deploy order: 1) deploy server (server_deploy/index.js) 2) publish these rules 3) ship app v1113.
