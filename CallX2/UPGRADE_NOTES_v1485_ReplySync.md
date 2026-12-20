# v1485 - reply bar show/hide: list + capsule move together, less relayout (on top of v1484)

Not built here (no Gradle) - compile + device test needed.

1. List/capsule sync (new chat/ui/InputStackListSync): when the input stack GROWS, padding is set once, the list is translated back by the delta and a spring (same stiffness/damping as CapsuleRevealAnimator) slides it up with the capsule. Skipped while the IME shift owns rv.translationY (keyboard open/animating) -> old instant path. Shrink unchanged (already instant on both).
2. ReplyBarLayout = local layout boundary: content changes (setText / icon / thumb / Glide drawable) no longer requestLayout() the whole chat window; re-measured locally next animation frame. Real passes still used for GONE<->VISIBLE.
3. Retarget while shown = no-op (ReplyBarLayout.showForReply): no alpha/translation/visibility writes; retarget during exit anim still cancels it.
4. Group: list bottom padding now follows the input stack height (it never did -> bar/multi-line covered newest bubbles) + same rise animation.

Test: first swipe-reply (list & capsule rise together), cancel, retarget text->image->audio fast, keyboard open + reply, multi-line typing in group, RTL, font 1.3, Glide thumb arriving late.
