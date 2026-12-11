# v1404 — Emoji burst final pass (first-burst latency + animation off main thread)

Chat-open cost of the burst was already ~0 (v1402/v1403). This pass targets the first burst and the animation itself.

1. No AsyncLayoutInflater: `EmojiBurstCanvasView` is built directly on `ChatIoExecutor` (single childless View, no XML parse).
   It no longer queues behind the recording-bar stub inflates; the 400 ms sync-inflate fallback is removed.
   Main thread only swaps the ViewStub for the view (one layout pass, first burst only).
2. `OvershootInterpolator` -> `PathInterpolator(0.34, 1.56, 0.64, 1)` (same curve, native, RenderThread-eligible).
3. Square 300dp -> 240dp (stub + layout_emoji_burst.xml), FIT_WIDTH_DP 276 -> 220: ~36% smaller hardware-layer texture.
4. Rest state INVISIBLE instead of VISIBLE+alpha 0 (INVISIBLE<->VISIBLE only invalidates; never GONE).

Verify on device: Perfetto / `dumpsys gfxinfo` during a burst (frames should show no UI-thread animation work), and
that the burst still centers correctly with large font scale + multi-emoji messages.

## v1404b — clock-skew guard + Perfetto markers
- Timestamp is the SENDER's `System.currentTimeMillis()`; the old `now - ts > 8s` test let a fast-clock partner's old
  backlog emoji pass (negative age) and dropped live bursts from a slow-clock partner.
- `isBurstCandidate(m, uid, live)`: before the initial replay finishes -> strict window on both sides (age in [-5s, 8s]);
  once live -> only reject stale (>60s), so clock skew up to a minute no longer kills the burst.
- `live` comes from a single-value listener on the primary message query (never calls getValue; one empty callback),
  with a lazy 6 s fallback (no timer) if it never fires. Reset on every re-attach.
- Trace sections `emojiBurst.build|swapIn|play` for Perfetto (nothing added to the per-message hot path).
