# v1657 - render performance

1. CollabAvatarStackView: software layer removed, composite rebuilt only on change.
2. SoundDetailFragment: per-frame infinite animator replaced by postDelayed (300ms / 800ms).
3. VideoTrimFilmstripView: software layer only below API 28; no per-draw Rect/RectF/float[] allocation.
4. DrawOverlayView: software layer removed. StatusDrawOverlayView: hardware layer.
5. YouTube video/comment/notification adapters: DiffUtil instead of notifyDataSetChanged().
6. ReelPhotoCollageView: empty overlay view removed.

Note: relative time labels ("5m ago") on unchanged YouTube rows refresh only when the row is rebound.
Not compiled or device-tested.
