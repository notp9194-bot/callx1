# v989 - Poll bubble: #1 per-message layout holder, #2 measure memo, #3 static/vote RenderNode split

Files: `PollLayoutSet.java` (new), `PollRenderer.java`, `MessageBubbleCanvasView.java`, `MessagePagingAdapter.java`, `core/.../Message.java`.
Not built / not profiled (no Android toolchain in this session) - please build and run the checklist at the bottom.

## #1 Layout cache: no key String, no lock, no LRU mutation on measure
- `Message.cachedPollLayouts` (transient) -> `PollLayoutSet`: question layout + option layouts per message.
- Valid for (width, text, density/fontScale fingerprint). Text compare is `equals()` (identity hit first); `sync()` in
  `bindPoll` drops layouts if the text differs, so a holder can never serve other text.
- measure hit = plain field reads. The static LRUs are now only the 2nd level (precompute fills them) and the miss path.

## #2 Measure memo (poll part)
- Header/subtitle heights, row heights, first-row offset and `pollTotalCardH` are memoized in the holder.
  Unchanged (innerW, optTextW, env) -> measure restores them with field copies + one arraycopy.
- Row heights / first-row offset are now precomputed (`pollRowH[]`, `pollRowsTopRel`) - PollRenderer no longer
  re-derives them on every record.
- Deliberately NOT skipped: the shared outer part of `onMeasureInner` (pinned/sender rows, reply box, reaction/seen-by
  rects, bubbleLeft/Top). It reads inputs that are not in the size signature (e.g. reaction text width,
  avatar column), so a blanket skip could leave stale rects. Only the poll-specific work is memoized.

## #3 Vote re-record -> small node only
- Poll card = 2 child RenderNodes:
  - STATIC: header (icon/label/chip), question, subtitle, option TEXT.
  - VOTE:   option bg, fill bar, stroke, radio/check icon, pct text, votes footer, row/voters hit rects.
- Replay order VOTE first, STATIC second, so the translucent fill stays UNDER the option text (same as before).
- A vote (`bindPollOnly`) -> `invalidatePollRegion` -> `trySwapPollFast` re-records only the VOTE node.
- Option bg stayed in the VOTE node (not static): the voted tint REPLACES the neutral bg, so a static bg would
  double-blend and change the look.
- Even an unrelated outer re-record (reaction, reply press...) now re-uses both nodes if the geometry snapshot
  (w, h, bubbleLeft/Top, bubble width, card height) is unchanged. Footer anchor is re-armed on every outer pass.
- Dirty flags: STATIC dirty on text/closed/multi/label change or layout rebuild; VOTE dirty on every real bind,
  voters strip, footer cue. Inline fallback (software canvas) draws vote then static directly.

## Verify after build
- Poll: 0 votes, partial, 100% fill, multi-choice, closed chip, long option text (2 lines).
- Live vote in group poll: percentages + gold leader + my-vote green update; Perfetto `Bubble.record` count should be 0 per vote.
- Add a reaction to a poll bubble: poll card should not re-record text.
- Scroll away/back, rotate / font-size change, tap options, tap voters footer (1:1 and group), TalkBack on options.
