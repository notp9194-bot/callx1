# v1199 NeonUltra2 (Status tab polish)
- `StatusFragment`: `setHasFixedSize(true)` + `setItemViewCacheSize(4)` on `rv_status` (Calls tab already had both; Status only had `setItemAnimator(null)`). RV is match_parent, so fixed-size is safe.
- `StatusListAdapter.bindMyStatus`: the "time · N updates · Expires in…" line is cached on `MyStatusVH` and rebuilt only when timestamp, count, expiry label or `FastTime` epoch change. Before: `new Date` + `SimpleDateFormat.format` + plurals lookup + 2 concats on every bind.
- Already present, so NOT changed: idle row-pool warm for Status (`warmStatusRowPool`, v1197, keyed by the ConcatAdapter's real view types — covers the pre-inflate/cold-start item), `ContactVH` time cache (`boundTs`/`boundEpoch`), and `NeonDrawables.row()` bitmap prewarm (`CallxApp`).
- `VERSION_CODE` 169.
