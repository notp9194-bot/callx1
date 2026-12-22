# v1517 - status view count performance
- Viewers sheet downloads only repeat viewers (orderByValue().startAt(2)).
- Repeat counts are written in one updateChildren per owner (per-status retry if rejected).
- Publish firebase_rules_FINAL_v829.json (adds .indexOn ".value").
