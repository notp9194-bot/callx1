# v1067 — advanced pass on ChatHeaderBar / ChatHeaderBackView / ChatHeaderAvatarView

ChatHeaderAvatarView
- extends plain ImageView (was AppCompatImageView: AppCompatImageHelper + background/tint helpers + 2 obtainStyledAttributes per open).
- requestLayout() is dropped once laid out. ImageView.setImageDrawable/Bitmap requests a layout whenever the intrinsic size
  changes (placeholder vector -> real bitmap ALWAYS does), which bubbled to ViewRootImpl = a full-window measure+layout pass
  when the header avatar finished loading. The view is fixed-size, so the pass was pure waste. Image still repaints (invalidate).
- onMeasure = setMeasuredDimension(size) (parent always passes EXACTLY).
  Constraint: this view must keep a fixed size / must not be toggled GONE<->VISIBLE (setVisibility's relayout is swallowed once laid out).
ChatHeaderBar
- clipToPadding=false, clipChildren=false (no per-draw clipRect / per-child clip), motion-event splitting off,
  keeps ViewGroup's default WILL_NOT_DRAW (dispatchDraw still runs and paints the pill), children cached in onFinishInflate
  (was getChildAt x4 per measure/layout), pill radius precomputed in onLayout.
ChatHeaderBackView
- circle centre/radius/arrow position precomputed in onSizeChanged / applyColors -> onDraw has no arithmetic.
Not done: HARDWARE bitmaps for the cached icons (throws if ever drawn on a software canvas, e.g. screenshots/thumbnails).
