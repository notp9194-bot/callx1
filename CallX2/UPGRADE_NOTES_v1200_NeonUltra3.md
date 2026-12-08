# v1200 NeonUltra3 (Status tab bind polish)
- `StatusListAdapter.bindContact` + `bindMyStatus`: row thumbnail Glide request only when the URL changes (`thumbKey` on the holder). Seen/mute/time DiffUtil rebinds with the same URL no longer start a request.
- `bindContact`: ring `setImageResource` only when the resource actually changes (`ringRes`).
- `StatusCardAdapter.bind`: text-status gradient cached per holder by (c1, c2); no new `GradientDrawable` + `int[]` per bind.
- `StatusCardAdapter`: density and fontScale resolved once in `ensureDims`; "5m ago" label cached per holder (`timeKeyBound`) and `setText` only when the bucket changes. Also applied in `bindTimeOnly`.
- `StatusFragment` avatar-prefetch scroll listener: velocity computed first and a fast fling (>= 3.5 px/ms, same as `StatusAvatarBinder.FAST_FLING_THRESHOLD`) returns before `findLastVisibleItemPosition`; app context resolved once.
- Not built/compiled in the sandbox (no Gradle/network) - compile once before shipping.
- `VERSION_CODE` 170.
