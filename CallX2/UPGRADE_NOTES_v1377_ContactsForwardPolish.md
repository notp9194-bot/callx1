# v1377 — Forward target screen + send hop polish (on top of v1376)
1. ChatActivity hop: heavy extras (>8K chars) via ForwardHandoff; ChatActivity.readIntentExtras() merges them back.
2. ContactsActivity search: lowercase names precomputed per rebuild, DiffUtil instead of notifyDataSetChanged (unchanged rows are
   not rebound), item animator off.
3. Cache TTL 2 min: contacts + N+1 group reads skipped when fresh.
4. Cache is account-bound (sCacheUid): any logout/account switch drops it automatically, no per-signOut wiring needed.
5. Adapter: click listeners once per ViewHolder (position-based), selection look applied only on change, no key concat when
   nothing is selected, O(1) toggle position.
NOT done: headless multi-target send (see reply) — the send logic lives inside ChatActivity (buildOutgoing/pushMessage/E2E).
