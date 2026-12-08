# v1197 — Neon final polish
1. baseline-prof.txt: neon classes added (NeonDrawables/NeonCardDrawable/NeonBackground/NeonTheme/ForwardNeon*/chip/nav/prewarm). Regenerate measured profile with Neon ON for best result.
2. StatusFragment: idle-time row pool warm keyed by the ConcatAdapter's real view types (my-status, carousel, headers, contact rows, channel rows). Calls + Chats were already prewarmed.
3. Overdraw: verified in code — fragments are transparent over the single NeonBackground window layer; LiteBottomNav replaces colorSurface with the baked bar on Chats. No code change; confirm on device (Debug GPU overdraw).
4. Startup: header buttons share one ConstantState; INVISIBLE badges built after first frame is queued; chip vector icons parsed once (ConstantState clone).
5. NeonCardDrawable: neon chat row height is fixed (58dp avatar + 8dp padding), so it is already one bitmap per width. No change.
Not compiled (no Android SDK here) — build + scroll Chats/Status/Calls once.
