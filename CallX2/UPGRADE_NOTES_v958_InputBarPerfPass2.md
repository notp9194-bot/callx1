# v958 — Input bar performance pass 2 (live typing, link gate, capsule animator, row lookups)

v957 removed the main per-keystroke costs (mention watcher, debounce/timer churn, draft save). This pass goes one
layer deeper and removes what was left in the typing path and in capsule growth. Behaviour is unchanged.

| # | Where | Before | Now |
|---|-------|--------|-----|
| 1 | `ChatActivity.handleMessageTextChanged` | `changedText.toString()` — a full copy of the field (up to 4000 chars) on EVERY frame of typing, just to feed live-typing + link preview | Both consumers take the live `CharSequence`; a String is created only when a live-typing write is actually due, or once the text looks URL-ish |
| 2 | `ChatLiveTypingController` | per frame: `removeCallbacks` + new Runnable + `SystemClock` + `postDelayed` | One reusable tick; keystrokes only stamp a time, the tick re-posts itself for the remaining slack. Same rule as before: wait max(150 ms quiet, 400 ms since last write) from the latest keystroke. `clearOurPreview()` / `destroy()` cancel it. |
| 3 | `ComposeLinkPreviewController.mayContainUrl` | three scans per frame ('.' scan + two substring scans for "http"/"www") | ONE pass; plus a `CharSequence` entry point (`onTextChanged(CharSequence)`) so the no-URL case allocates nothing |
| 4 | Capsule grow animation (1:1) | `ChatActivity` allocated Rect + FloatValueHolder + SpringAnimation + SpringForce + 2 listeners on every line growth | 1:1 now uses the shared `CapsuleRevealAnimator` (same one the group chat uses), rewritten to reuse ONE spring/holder/force/Rect/listeners; the duplicate code in ChatActivity is removed. Visual behaviour identical (grow = bottom-anchored reveal, shrink = instant). |
| 5 | `ChatInputBarContainer` | reply/recording rows found by child-scan on every measure + layout pass | captured in `onViewAdded` (ViewStub inflate / XML) and cleared in `onViewRemoved`; lookup is a field read |

## Files
ChatActivity.java, ChatLiveTypingController.java, ComposeLinkPreviewController.java, CapsuleRevealAnimator.java,
ChatInputBarContainer.java

## Deliberately NOT changed
- Capsule height growth still re-lays-out the message list once per line added (LinearLayout weight). Avoiding it
  means restructuring the screen layout (overlay + list bottom padding) — a bigger, riskier change than this pass;
  say the word if you want it.
- Icon bar canvas drawing / touch (already allocation-free), GifAwareEditText frame coalescing, lazy stubs.

Not build-tested here (no Gradle/SDK) and not profiled on a device; braces checked and the diff vs v957 reviewed.
Verify: type fast in 1:1 (partner still sees the live preview ~150-400 ms after you pause), paste/type a URL
(link preview appears, disappears when URL removed), grow the capsule line by line (reveal animation smooth, no
clipped leftovers after it ends), reply bar + voice-recording bar still show/hide correctly, rotate/night mode.
