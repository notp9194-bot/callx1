# v1113 — Group invite link: join flow fixed + polished

## Root cause
JoinGroupActivity read `groups/{id}` as a NON-member; the rules only allow members to read it → PERMISSION_DENIED →
"Error joining group". New people could never join through a link. Also: it wrote `users/{uid}/groups/{id}` but the
chat list reads `userGroups/{uid}` (joined groups would not show in Chats), and it downloaded the WHOLE group node
(all chat messages) just to check a token.

## Fix (server-side join)
- server_deploy/index.js + server_index.js: new `POST /group/join` (Firebase ID-token auth, 20 req/min/uid).
  Reads only name/iconUrl/inviteToken/approvalRequired/members/{uid}/joinRequests/{uid}/users/{uid} in parallel,
  checks the token (timing-safe), then returns joined | already_member | requested | pending.
  Join = ONE atomic update: members/{uid}, userGroups/{uid}/{gid}, joinRequest cleanup, "X joined" system row.
  Push fan-out (group_member_joined + group_key_resync) runs after the response.
- Browser fallback page `/join/:groupId` now keeps `?t=token` (it was dropped) and validates the id.

## App
- core/utils/GroupInviteClient.java (new): shared OkHttp client, non-blocking ID token, 1 auto-retry, warmUp().
- JoinGroupActivity: rewritten around the client; progress spinner; passes groupName + groupPhoto so the chat header paints instantly.
- DeepLinkRouterActivity: warms the server while the screen opens; saves a /join link tapped while logged out.
- MainActivity: resumes that saved link right after login (30 min window).
- GroupInfoActivity: Copy / Share / QR now carry the live `?t=` token (they dropped it after a reset, so freshly
  shared links failed); reset token is SecureRandom (was timestamp hex = guessable); the Topics-button visibility
  read was nested inside the Copy click listener — moved out (it only ran on Copy taps).

## Deploy
1) Deploy server  2) Publish firebase_rules_FINAL_v816.json  3) Install app.
