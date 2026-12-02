# v1016 — chat media viewer open/close polish

1. Live close target (core/MediaViewerRectProvider, MessagePagingAdapter.rectForMedia, MediaGroupLayoutHelper.findCell,
   ChatMediaGalleryBuilder.KEY_MSG_SUB, MediaViewerActivity.closeViewer): close docks into where the CURRENT media's
   bubble/grid cell is now (works after swiping to another photo / list scroll). Bubble off-screen -> short fade-out.
2. Open animation: first frame = bubble's decoded bitmap (VideoOpenPrimer.offerShutter for image taps; viewer + GalleryPagerAdapter
   use it as frame-1 content and as Glide placeholder). Setup now runs in first pre-draw (no 1-frame full-screen flash / black scrim).
   If no bubble bitmap, expand waits for first pixels (cap 90 ms).
3. Tapped photo is downloaded into Glide disk cache at tap time (MessagePagingAdapter.prewarmTappedImage).
4. Removed duplicate thumb .into() (single viewer + gallery adapter), 500 ms cross-fade -> 150 ms.
5. Scrim fade = one ColorDrawable.setAlpha (viewer root + MediaSwipeReplyCloseHelper.setScrimDrawable).
6. Single-image viewer decodes ARGB_8888 + ALLOW_HARDWARE_CONFIG (was RGB_565).
