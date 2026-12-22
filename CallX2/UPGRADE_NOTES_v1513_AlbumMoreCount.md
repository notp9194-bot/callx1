# v1513 — Album "+N" count

## Bug
Albums with more than 6 items showed 6 tiles and no "+N": the adapter builds GridItems only for the
visible cells, and MessageBubbleCanvasView.bindMediaGroup() took that list's size as the album size.

## Fix
- bindMediaGroup() now takes totalCount (the adapter already has it).
- Sent albums: failed/uploading state of items behind "+N" shows on the last tile.
- The "+N" tile draws a retry icon when an upload has failed.

No new allocations, requests, inflation or draw passes on the normal bind/draw path. The extra loop over
hidden items runs only while a sent album is uploading or failed.
