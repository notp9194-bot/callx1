# firebase_rules_FINAL_v827 (on top of v826)
The new "My status" screen (v1510) needs NO new permission: it only reads `status/{me}` (already `.read: auth != null`),
deletes through the existing owner write (`status/$uid` -> `auth.uid == $uid`), and reads `seenBy` like the viewer does.
So v827 only adds safe validators on fields that screen now parses (it never trusts them, but bad data is blocked at the source):
- `status/$uid/$statusId/bgColor`, `bgColor2`, `textColor`: if present must be a hex string `#RRGGBB` or `#AARRGGBB`.
  (NewStatusActivity writes `String.format("#%08X", ...)`, channel items write `#25D366`.)
- `status/$uid/$statusId/type`: if present must be a string of length <= 30 (longest real value is `status_reshare`).
Deploy: any time. Rules Playground: write status/<me>/<id>/bgColor = "#FF112233" -> allowed; "red" -> denied; "#12" -> denied.
Rollback: re-publish firebase_rules_FINAL_v826.json.
