# v1659 - sound screens loading

- Covers decoded at row size (48dp / 52dp) instead of 720x720.
- SoundSearch legacy fallback downloads once per screen.
- SavedSounds fetches metadata only for new IDs; stale answers are ignored.
- scripts/backfill_titleLower.js (dry run by default). After running it, the fallback can be removed.

Not compiled or device-tested.
