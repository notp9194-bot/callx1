# v956 — Attach/camera stay visible while typing + media staged above the input bar

## 1. Attach + camera no longer disappear while typing
`ChatIconBarView`: `KEEP_ATTACH_CAMERA_WHILE_TYPING = true`. `setIconsExpanded(false)` is a no-op and
`snapTextState()` keeps the expanded layout, so with text present the bar shows
`[attach] [camera] [schedule] [send]` (set the constant to `false` to restore the old collapse).
The schedule slot now follows *real text only* (`textPresent`), not the send state.

## 2. Media selected -> staged above the input bar -> sent with the typed text as caption
- Attach sheet "Send" (`Callbacks.onMediaSend`) no longer sends immediately: it calls
  `PendingMediaController.stage(...)`. Thumbnails (rounded, video badge, small X to remove) appear in a strip right
  above the capsule (`stub_pending_media` ViewStub in activity_chat.xml -> `layout_chat_pending_media.xml`).
- While media is staged: input hint = "Add a caption…", the send icon shows even with empty text
  (`ChatIconBarView.setPendingMedia`), attach stays usable to add more media (de-duplicated, max 30).
  A caption typed inside the sheet seeds the input if it was empty.
- Send (button, full-screen editor send, etc.) -> `sendTextMessage()` / `sendText()` detect staged media, clear the
  composer, and ship the whole batch with the text as caption through the ORIGINAL pipelines:
  - 1:1: `ChatMediaController.dispatchMediaSend()` (= old onMediaSend body: single photo/video Advance-Edit prompt,
    else sendMediaItems; view-once & HD flags preserved).
  - Group: `dispatchGroupMediaSend()` (= old onMediaSend body; admin-only send permission still enforced).
- Pencil/Edit, camera tile, "See more"/"More apps" paths are unchanged.

## Performance
Strip is a lazy ViewStub (nothing inflated until first staging); it sits outside the capsule so typing never
re-measures it; thumbnails are plain ImageViews decoded by Glide at thumbnail size; icon bar learns about staged
media through one boolean.

## Files
ChatIconBarView.java, PendingMediaController.java (new), ChatMediaController.java, ChatActivity.java,
GroupChatActivity.java, activity_chat.xml, layout_chat_pending_media.xml, ic_pending_remove/ic_pending_video/
bg_pending_media_remove drawables (new).

## Limits
Staged media is in-memory: lost if the Activity is recreated (rotation / process death), like the old sheet selection.
Not build-tested here (no Gradle/SDK): brace + XML parse check only.
Verify: type text -> attach & camera still visible; attach -> pick media -> Send in sheet -> thumbnails above bar,
type caption, tap send -> media goes with caption (1:1 single photo shows the Advance-Edit prompt as before);
remove X works; add more media via attach; group chat same; empty text + staged media -> send icon (not mic).
