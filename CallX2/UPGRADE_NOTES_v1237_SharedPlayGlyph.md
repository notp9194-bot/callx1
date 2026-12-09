# v1237 — one shared rounded play button (UserReelsActivity grid style) across chat

Shape = `ic_play_rounded` (the play button on the UserReelsActivity grid cells).

Canvas bubbles (new `conversation/canvas/PlayGlyph.java`, static unit-space Path built once; draw = save/translate/scale/drawPath/restore):
- MediaRenderer single video, MediaGroupRenderer album cell: no per-draw / per-size Path rebuild.
- Audio bubble button: no per-layout-pass path build any more (MessageBubbleCanvasView isAudio branch).
- Reply thumbnail play badge.
- ReelShareRenderer + SeenBubbleRenderer (seen reel): were a "▶" text glyph (font lookup + blur setShadowLayer);
  now the glyph + one cheap offset shadow copy. reelPlayIconPaint.setShadowLayer removed.

XML overlays switched to `@drawable/ic_play_rounded`: item_carousel_media, item_community_media_grid,
item_attach_selected_thumb, item_media_strip_thumb, item_reel_seen_bubble, AttachSheetRecentMediaBinder (programmatic).

Not touched on purpose: play/pause TOGGLE controls (voice preview, audio row, view-once, video-note overlays) —
they swap ic_play/ic_pause from Java.
Unused now: MessageBubbleCanvasView.audioPlayTrianglePath / replyPlayPath fields, ic_play_circle.xml (left in place).
