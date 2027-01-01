# v34 — Chat link preview polish

## Visuals
- Card, title, domain, placeholder colours now come from bubble fill + message text colour (light / dark / custom). Fixes white/yellow text on light bubbles.
- Play button on YouTube thumbnails: same disc + PlayGlyph (ic_play_rounded outline) as chat video bubbles.
- Press highlight on the card (live overlay layer, cached node is not re-recorded).
- One-line description / channel name under the title.

## Performance / smoothness
- Skeleton card while fetching (YouTube: full size; other links: compact, grows if the page has an image).
- Failed URLs are cached for 2 minutes: no refetch on every bind.
- youtube.com/shorts, /live, /embed use the fast oEmbed path.

## Also
- Long-press on the card no longer opens the link on release.

## Files
- feature-chat: MessageBubbleCanvasView, LinkPreviewRenderer, MessagePagingAdapter, LinkPreviewFetcher

## Not verified
No Android SDK here: not compiled or run on a device. Test light + dark, sent + received, a Shorts link, a dead link, airplane mode.
