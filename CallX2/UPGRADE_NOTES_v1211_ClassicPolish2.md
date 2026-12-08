# v1211 — classic status/calls polish 2

- item_status / item_my_status: removed android:src="@drawable/circle_status_unseen" from the ring ImageView
  (an XML GradientDrawable was inflated per new holder and immediately replaced by NeonRing). Bind always sets the ring.
- StatusAvatarBinder.setInitialsIfNoPhoto: skips setImageDrawable when the same cached initials bitmap is already shown.
- MyStatusVH: ic_person placeholder set once per empty-state (placeholderShown flag), not on every bind.
- Deliberately NOT done: shared rasterised ic_person placeholder (vector uses @color/text_secondary; a process-wide
  bitmap would go stale on day/night flip) and shared bg_call_row/ripple state (Resources already caches the ConstantState).
- Still unverified: classic overdraw (fragment colorSurface vs window background) — needs Debug GPU overdraw on device.
