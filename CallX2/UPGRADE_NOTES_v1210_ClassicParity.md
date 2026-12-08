# v1210 — Classic theme parity with Neon (status + calls)

- item_call_history / item_status / item_my_status: de.hdodenhof CircleImageView -> NeonCircleImageView
  (shared outline clip; no BitmapShader/Matrix/Bitmap per setImage).
- Calls row: android:tint removed; phone icon now from shared NeonIconCache in classic too.
- My-status (+) badge: android:tint + fully-transparent #006200EE background removed; shared NeonIconCache bitmap in classic too.
- Status carousel edge fades: gradient built once per surface colour (ConstantState), holders use newDrawable().
- NOT changed: overdraw (fragment colorSurface over window bg) — needs "Debug GPU overdraw" check on device.
