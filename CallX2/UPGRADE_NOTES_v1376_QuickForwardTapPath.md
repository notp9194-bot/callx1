# v1376 — Quick-forward: tap path (on top of v1375)
1. ForwardNeonButton.ACTION_AT_MS 1400 -> 300: forward fires 300 ms after the tap (animation keeps playing under the launch transition).
2. ContactsActivity: shared static executor (was new thread per open), process-level user/group cache shown on the first frame,
   Firebase refresh skips the clear/rebuild when the data is identical (no flicker); ContactsActivity.prewarm() fills the user
   cache from Room on ChatActivity's first idle.
3. Heavy forward extras (> 8K chars: base64 thumbs, media-items JSON) go through core ForwardHandoff (in-process) instead of the
   startActivity Binder transaction; ContactsActivity merges them back into getIntent().
4. One shared ForwardNeonButton painter (built off-main in prewarm) instead of one per bubble view built on the first tap.
5. motionReduced() cached 3 s (was a Settings.Global binder read per tap).
6. ForwardNeonView.prewarm uses the canvas size formula (works on fresh install) + warms the shared painter.
