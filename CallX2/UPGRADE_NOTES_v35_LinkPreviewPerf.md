# v35 — Link preview data-path performance

1. Disk cache is read before the scroll guard: previously seen links resolve while scrolling.
2. Disk I/O has its own thread; slow sites no longer block cached cards.
3. YouTube thumbnail loads in the skeleton (URL built from the video ID), in parallel with oEmbed.
4. Prefetch warms metadata from disk (no network) after an app restart, then preloads the thumbnail.
5. HTML parse stops at </head> when og:title and og:image are present; otherwise reads up to 128 KB.

Includes all v34 changes.

Files: LinkPreviewFetcher, MessagePagingAdapter, LinkPreviewRenderer.

Not compiled or device-tested (no Android SDK here).
