# v1450 - Quick forward: full neon animation, then forward

- ForwardNeonButton.ACTION_AT_MS = DURATION_MS (was 300 ms): the forward screen opens when the 1.6 s animation ends.
  Same single postDelayed as before: no extra timer, thread or call.
- Canvas bubble: the fire runnable no longer relies on fwdAnimStart (draw() resets it at 1.6 s, which would have
  swallowed the forward); own `fwdFirePending` flag, cleared on recycle/detach. Extra taps ignored until it fires.
- Legacy ForwardNeonView: extra taps ignored while an action is pending.
- Unchanged: reduced-motion / TalkBack still forward immediately; scrolling the bubble off-screen or leaving the chat
  before the animation ends cancels the forward (same as before).
