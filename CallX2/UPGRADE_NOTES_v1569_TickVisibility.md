# v1569 — Status icons and visibility
- Legacy rows: vector icons (sent/double/pending/failed) replace text glyphs, same shape as canvas tick.
- Legacy fast-path used blue/white while full bind used gold/grey; both now use getTickColor().
- Custom sent bubble: read tick falls back to pale/deep gold instead of the text colour; unread slightly stronger.
- No animation. Not built or device-tested.
