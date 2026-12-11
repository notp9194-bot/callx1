# v1380 — Camera button (on top of v1379)
1. ChatIconBarView: long-press runnable only scheduled for the send slot while it shows "send"; removed the invalidate() on DOWN and in
   cancelPress() (nothing is drawn while pressed) and the never-drawn pressPaint.
2. ChatCameraActivity: MediaEditPreloadCache.warmUp() now starts right after the camera is bound (was only after the capture).
3. Shutter ring drawables (recording / idle) resolved once after the first bind instead of on every hold-start/stop.
4. Shared AppBgExecutor instead of a new single-thread executor per camera open.
NOT done: FrontPhotoMirror (EXIF flip would be ignored by downstream code that only handles rotate), PreviewView COMPATIBLE->PERFORMANCE.
