# v1683 — Invite-link join ke baad "Waiting for encryption key…"

## Wajah
1. Join se PEHLE ke messages: unki Sender Key naye member ko kabhi nahi mili, wo khul hi nahi sakte. App unhe placeholder ki tarah dikha raha tha.
2. Sender ki known-members list sirf group open karne par update hoti thi: join ke turant baad ki resend request "non-member" bolkar ignore hoti thi.
3. Checkpoint key-delivery ke time banta tha: join aur delivery ke beech ke messages hamesha locked.
4. Server "X joined" row groups/{id}/messages me likhta tha; app groupMessages/{id} padhta hai.

## Fix
- joinedAt se pehle ke unreadable messages hide/purge (readable history nahi chhedi).
- GroupE2EManager: noteMemberAdded(), resend se pehle server par membership check.
- GroupChatActivity: chat khuli ho to members watch.
- JoinGroupActivity: join se pehle prekey bundle publish, join ke baad key exchange.
- AddGroupMembers: joinedAt likhta hai.
- Server: join row sahi path par.
- Rules v831: hardening only (key/request sirf members ke beech). Bug ka fix rules par depend nahi karta.

## Deploy
1) server_deploy/index.js  2) firebase_rules_FINAL_v831.json  3) app (group ke SAB members update karein)
