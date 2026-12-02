# v1018 — chat media viewer: correct dock for EVERY aspect ratio + leaner animation

Bug: close (and open) docked correctly for screenshots only. Cause: dockGeometry() needed the photo's displayed rect;
currentPhotoDisplayRect() returned null for videos / zoomed photos / before decode, and gave a wrong aspect while Glide's
cross-fade TransitionDrawable or the bubble's centre-cropped placeholder was showing. Fallback = whole screen, which equals
the photo only when the media has screen ratio (screenshots).

1. MediaViewerActivity.mediaDisplayRect/currentMediaAspect: fit-rect from the TRUE aspect (photo drawable's last layer,
   Player.getVideoSize() incl. rotation + pixel ratio for single/gallery video). Unknown -> target slot's aspect (fit, no crop).
2. resetZoomForDock(): zoomed photo + back/X snaps to fit before docking.
3. core/BubbleCropDrawable: bubble bitmap is only a centre-crop (override(w,h).centerCrop()); frame-1 placeholder now reports
   the real aspect and paints the crop in place -> no pop when the full photo lands. Used by single viewer + GalleryPagerAdapter.
4. MediaViewerRectProvider.aspectForMedia / MessagePagingAdapter.aspectForMedia / MessageBubbleCanvasView.getMediaAspectRatio:
   true aspect handed to the viewer at open.
5. rectForMedia: bubble <60% visible -> null (viewer scrolls chat to it / fades) instead of flying into a sliver.
6. MediaSwipeReplyCloseHelper.setLiveClipRect: skip invalidateOutline for <0.5px moves (fewer native outline recomputes per frame).

Not compiled/run here (no SDK in the sandbox) - build + test: portrait photo, landscape photo, wide panorama, portrait video,
landscape video, zoomed photo close, grouped (grid) media, swipe to another photo then close.
