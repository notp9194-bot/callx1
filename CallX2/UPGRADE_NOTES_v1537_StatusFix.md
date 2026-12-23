# v1537 - Status fixes
- Carousel: same gap on every card (cards no longer stick after seen/unseen re-sort); paddingEnd 8dp.
- Feed: viewer rebuild uses the owner's contacts (same rule as owner sync); Status tab asks for a rebuild on open.
- Cold start: cards are drawn from statusFeed summaries until status/{uid} answers.
- Privacy: only / except / close friends filtered in the Status tab and viewer.
- Server: daily prune of old statusSeen marks.

Not compiled or run on a device. Deploy server_deploy/functions_index.js.
