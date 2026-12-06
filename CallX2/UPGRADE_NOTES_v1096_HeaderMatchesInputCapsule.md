# v1096 — chat header capsule + circles use the input-bar capsule colour

Header name pill (ChatHeaderBar), back circle (ChatHeaderBackView) and voice/video/⋮ circles (ChatHeaderActionsView)
were painted with `R.color.surface_input`. They now use `R.color.chat_input_bar_bg` — the exact fill of the input capsule
(light #E9E9EB, dark #1F2C34), so header and input bar match in both modes.

- Day/night flip: no extra code needed — each view's `refreshColors()` (called by ChatNightModeRefresher) re-resolves the colour.
- Group chat shares the same header block, so it matches too.
- Only the fill is matched (input capsule's 0.5dp stroke is not applied to the header).
- Not compiled offline — run CI.
