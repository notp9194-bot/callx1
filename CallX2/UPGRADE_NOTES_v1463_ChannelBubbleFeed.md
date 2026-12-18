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
