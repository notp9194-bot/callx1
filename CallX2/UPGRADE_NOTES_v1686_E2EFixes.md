# v1686 — plaintext fallback, server auth, stuck retry
- Group text: live send, scheduled, notification reply aur offline retry ab plaintext nahi bhejte.
- /notify/group_join aur /notify/group_key_rotate par Firebase auth + membership check.
- Stuck "Waiting" messages ki key request group kholne par dobara jati hai (5 min cooldown).
- Deploy: pehle app, phir server. Purani app ke ye do push 401 honge.
- Baaki: group edit, share/forward jaise raaste aur media abhi encrypted nahi.
