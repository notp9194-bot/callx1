# v1461 Channel feed drawn as chat bubbles

- ChannelPostAdapter: text, single image, video (with thumbnail), document and deleted posts use the shared 1:1 MessageBubbleCanvasView (view type 1). Other post types (poll, audio, event, link preview, media group) keep the old card view (view type 0).
- Footer shows pin / views / comments / edited / time; reactions use the bubble's reaction badge; long-press keeps the existing post menu.
- ChannelViewerActivity: reverse layout (newest at the bottom, older posts load when scrolling up), pool sized for both view types.
- MessageBubbleCanvasView.setMaxBubbleWidthFraction(); channels use 0.92, chat stays 0.75.
- v1460 prototype activity/adapter removed.
- Not build-tested or device-tested.
