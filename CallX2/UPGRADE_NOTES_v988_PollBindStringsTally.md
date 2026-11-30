# v988 — Poll bubble: #2 string cache + #4 vote tally cache (follow-up to v987)

## #2 Poll strings (MessageBubbleCanvasView.bindPoll)
- Old: 3-4 `res.getString` + footer `getString(fmt, total)` (Formatter alloc) on every bind/recycle.
- New: static per-locale cache. Fixed strings (label, chip live/closed, subtitle closed/multi/single) fetched once;
  footer cached per (multi, total) for total < 100 (>= 100 falls back to getString). Cache resets when the locale changes.
- #3 (`measureText("100%")` once) was already done in v987.

## #4 Vote tally (MessagePagingAdapter)
- New `Message.cachedPollTally` (transient) + `PollTally` + `pollCounts()`.
- Full bind (`bindCanvasMessage` poll branch, scroll-recycle / chat open): counts copied from cache when
  votes-map identity + size match — no Map / boxed Integer iteration.
- Live vote path (`bindPollOnly`) passes `force=true` (map may be mutated in place with same size), so it always recounts and refreshes the cache.

## Not done
- #7 (static vs rows child RenderNode split) — optional, skipped.

## Verify after build
- Poll counts correct after reopen/scroll-back; live vote in group poll updates counts + percentages.
- Footer text: 0 / 1 / N votes, multi-choice "voters"; language switch updates strings.
