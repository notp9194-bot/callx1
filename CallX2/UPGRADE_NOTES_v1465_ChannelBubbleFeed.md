# v1461 Channel feed drawn as chat bubbles

- ChannelPostAdapter: text, single image, video (with thumbnail), document and deleted posts use the shared 1:1 MessageBubbleCanvasView (view type 1). Other post types (poll, audio, event, link preview, media group) keep the old card view (view type 0).
- Footer shows pin / views / comments / edited / time; reactions use the bubble's reaction badge; long-press keeps the existing post menu.
- ChannelViewerActivity: reverse layout (newest at the bottom, older posts load when scrolling up), pool sized for both view types.
- MessageBubbleCanvasView.setMaxBubbleWidthFraction(); channels use 0.92, chat stays 0.75.
- v1460 prototype activity/adapter removed.
- Not build-tested or device-tested.

# v1462 Remaining post types as bubbles
- poll (vote tap -> onVotePoll), audio (play/pause, own player), link (preview card + thumbnail), broadcast (priority prefix) now use the chat bubble view.
- Still on the old card: event (RSVP buttons) and unknown types.
- Not build-tested or device-tested.

# v1463 Date separators + swipe to comments (reused from 1:1 chat)
- ChannelDateDecoration: Today / Yesterday / date headers drawn with DateSeparatorCanvasView (ItemDecoration, no extra rows).
- SwipeReplyHandler attached to the channel feed; swipe opens the post's comments. Uses a lightweight shadow list of Message (id/sender/deleted/type).
- ChannelPostAdapter: getPostAt(), setOnListCommitted().
- Not reused on purpose: upload/download queues, voice recorder, search/pin/star, reaction controller, media viewer (tied to Message/Room/chat state).
- Not build-tested or device-tested.

# v1464 Channel media viewer: helpers reused from the 1:1 chat viewer
- onViewMedia now sends all image/video posts (oldest -> newest) + start index, so the viewer swipes between posts; caption and Forward follow the current page.
- Open animation from the tapped bubble (MediaViewerSourceRect + MessageBubbleCanvasView.getMediaRectOnScreen()).
- Video: VideoOpenPrimer prepares the player at tap time; players come from / return to ExoPlayerPool.
- The 1:1 MediaViewerActivity itself is NOT reused (lives in :app, tied to chat state).
- Not build-tested or device-tested.

# v1465 Wider channel bubbles (channel only)
- Channel bubble max width 0.92 -> 0.97; media slot fills the bubble (up to 420dp tall) via setWideMedia(true).
- Chat 1:1 / group never call either setter: defaults (0.75, 260dp media cap) unchanged.
- Not build-tested or device-tested.
