# v960 — Input bar open-path pass (less work on every chat open)

Audit of what the input bar inflates / allocates / draws on every chat open, and the fixes.

| # | Per-open work (before) | Now |
|---|------------------------|-----|
| 1 | `btn_expand_editor` (v955) inflated on EVERY open — ImageButton + vector icon + ripple background — while permanently GONE for almost every chat | Removed from activity_chat.xml (id kept in `values/ids_chat_input.xml`). `ChatInputBarContainer.ensureExpandButton()` creates it the first time a message passes 10 lines. |
| 2 | `CapsuleRevealAnimator` (v958) allocated SpringAnimation + SpringForce + FloatValueHolder + Rect + 3 listeners at open even when the capsule never grows | Spring machinery created on the FIRST grow (`ensureSpring()`), reused afterwards. Only the tiny animator + one layout listener exist at open. |
| 3 | Restoring a saved draft fired the text watcher, which scheduled a Room write of the SAME draft ~650 ms after every open that had a draft | `restoredDraft` marker: the first save after a restore is skipped when the text is unchanged (any real edit saves normally; a send clears the marker). |
| 4 | `setViewOnceMode(false)` at open: `clearColorFilter()` + `setHint(getString(...))` — all redundant (defaults already false / hint already from XML) | Call skipped at open; later toggles still call it. |

## Checked, already fine (no change)
- Live-typing `init()` (Firebase listener) is already deferred: it runs in `deferredTasks.schedule(300)`, not on the open path.
- Icon bitmaps come from the process-wide `IconTintCache`; opposite-theme prewarm is idle + IO; ViewStubs for
  reply/recording/mention/link-preview/pending-media; scheduled-send controller is lazy.

## Not changed (needs a design decision)
- The saved draft only appears after the Room DB is ready (`onDbReady`), i.e. a frame or two after open. Showing it in
  the first frame would need a synchronous mirror of drafts (e.g. SharedPreferences) — a second store to keep
  consistent, so left out unless you want it.
- The biggest remaining open cost is inflating all of activity_chat.xml plus the EditText itself, not the custom
  input-bar code; measure with a Perfetto open trace before changing the screen structure.

## Files
ChatInputBarContainer.java, CapsuleRevealAnimator.java, ChatActivity.java, activity_chat.xml, ids_chat_input.xml (new)

Not build-tested here (no Gradle/SDK); brace check only.
Verify: open chats (empty / with draft): input bar looks and behaves as before; type 10+ lines -> expand icon appears
and opens the editor; capsule growth reveal animation still plays (first grow too); draft still restored and still
saved after edits; view-once toggle still changes hint/tint; group chat unaffected.
