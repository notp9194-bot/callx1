# v1516 — Repeat status views

- New node statusViewTimes/{owner}/{statusId}/{viewer}: +1 once per viewer open. Owner-read only.
- Viewers list shows "Viewed N×" when N > 1. Total views stay unique-per-user.
- Fix: swiping to another user's status wrote earlier users' views under the last owner.
- Publish firebase_rules_FINAL_v828.json (v827 + statusViewTimes).

Not built; rules not tested against Firebase.
