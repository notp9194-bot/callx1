# Official CallX account

Deploy order:
1. Publish firebase_rules_FINAL_v831.json (Firebase Console > Realtime Database > Rules).
2. Redeploy the Render server (server_deploy/: index.js + functions_index.js).
3. Build and install the app and the admin app.

Send: Admin app > System announcements > Official messages.

Notes:
- Only app versions with this change receive the new push; older APKs get none.
- A user subscribes to topic `official_all` when the Chats tab opens.
- Reserved names: callx / callx2 (+ official, support, team).
- Messages are stored per user under messages/{chatId}; a broadcast writes one copy per user.
