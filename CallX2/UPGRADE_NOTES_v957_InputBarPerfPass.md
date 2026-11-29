# v957 — Input bar performance pass (typing hot path)

Audit of everything that runs per keystroke / per measure pass in the chat input bar. The earlier passes
(frame-coalesced text dispatcher, single custom container, canvas icon bar) were already good, so this pass
removes the REMAINING real per-keystroke costs. Behaviour is unchanged.

## What was costing time on every keystroke, and the fix
| # | Where | Cost per keystroke (before) | Now |
|---|-------|-----------------------------|-----|
| 1 | `ChatMentionController` / `GroupMentionController` text watcher | `s.toString()` copy of the WHOLE text (up to 4000 chars) + `dismissSuggestions()` -> `findViewById` over the ENTIRE activity view tree (fails every time while the lazy stub isn't inflated) | `findAtBefore(CharSequence)` scans in place (stops at first whitespace); list visibility tracked in `suggestionsShown`, so "nothing showing" is an O(1) return. No tree walk, no copy. |
| 2 | `ChatActivity.handleMessageTextChanged` — send/mic debounce | `removeCallbacks` + new Runnable + `postDelayed` EVERY frame even when empty<->non-empty state hadn't changed | Nothing scheduled in steady state; only a real flip posts the debounced update (and a flip-back cancels it). |
| 3 | same — typing-stop timer | `removeCallbacks` + `postDelayed` every frame | Re-armed at most every 400 ms (stop still fires 1.6–2.0 s after last key); throttle reset on send/pause/destroy/empty. |
| 4 | `ChatActivity.scheduleDraftSave` | new Runnable + `removeCallbacks` + `postDelayed` every keystroke | One reusable tick; keystrokes only stamp a timestamp, the tick re-posts itself for the remaining slack (same 650 ms trailing debounce, zero allocation). `flushDraftSave()` unchanged. |
| 5 | `GroupChatActivity` text watcher | `s.toString().trim()` (2 String copies) | `TextUtils.getTrimmedLength(s)` (no allocation). |
| 6 | `ChatInputBarContainer` measure/layout | ~8 child-scans by id per pass | 4 static children cached on first lookup. |

## Small correctness fix found on the way
Mention list: typing again while the 120 ms hide animation ran left the list visible-then-GONE
(its end-listener fired after the re-show). Re-show now cancels the running hide (`hiding` flag).

## Already optimal (left alone)
GifAwareEditText frame-coalesced dispatcher, ChatIconBarView canvas drawing (no allocations in onDraw),
CapsuleRevealAnimator clip-bounds reveal (no per-frame requestLayout), lazy ViewStubs (mentions, pending media, reply),
v955 SINGLE/MULTI decision inside the existing onMeasure (no TextWatcher), cached full-screen editor dialog.

## Files
ChatMentionController.java, GroupMentionController.java, ChatActivity.java, GroupChatActivity.java,
ChatInputBarContainer.java

Not build-tested here (no Gradle/SDK) and not profiled on a device — the gains above are from removing work
(allocations, handler churn, tree walks), so verify with a Perfetto/Systrace typing trace if you want numbers.
Verify: type fast in 1:1 and group (no jank, typing indicator appears and stops ~2 s after you stop),
@mention list shows/filters/hides and re-shows while typing quickly, draft restored after leaving the chat,
send/mic icon flips correctly when text goes empty <-> non-empty (also with staged media).
