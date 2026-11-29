# v961 — Input bar: draft in the FIRST frame + text-layout settings

Closes the remaining items from the v960 open-path audit.

## 1. Draft shows in the first frame (1:1 chat)
Before: the saved draft came from Room, so it was applied only after the DB was ready (a frame or two after open),
costing an extra `setText` + re-layout (and a possible multi-line mode flip) right after the screen appeared.

Now (same pattern the group chat already used via `DraftStore`):
- Every draft write goes through `ChatActivity.persistDraft(text)` = **DraftStore (SharedPreferences, key
  `chat_<chatId>`) + Room**. All 4 former `db.chatDao().saveDraft(...)` sites use it (debounced save, schedule-send clear,
  media-caption send clear, text send clear). Room stays the source of truth.
- `setupInputBar()` ends with `seedDraftFromMirror()`: synchronous read from DraftStore -> `snapTextState` + `setText`
  BEFORE the first layout, so the EditText is measured once, with its text.
- The drafts SharedPreferences file is warmed on a background thread right before the layout inflate
  (`AppBgExecutor`), so the synchronous read doesn't wait on disk (same warm-up added to GroupChatActivity).
- The old Room `restoreDraft()` still runs after DB ready but now only fills the field if it is EMPTY (covers drafts
  that exist in Room but not yet in the mirror — first open after this update — and backfills the mirror). It never
  overwrites a seeded draft or text the user already typed.
- v960's `restoredDraft` marker still prevents the redundant write-back of an unchanged draft.
- New open-trace mark: `draft seeded from mirror` (OpenPerfLog).

Known edge: if a chat's Room row is deleted by another flow, its mirror entry (`chat_<chatId>`) is not cleared and a
stale draft could reappear when the same chat id is reopened. No other code clears 1:1 drafts today (checked); if you add
such a flow, call `DraftStore.clear(ctx, "chat_" + chatId)` there.

## 2. EditText text-layout settings
`et_message`: `breakStrategy="simple"` + `hyphenationFrequency="none"` — the cheapest line-breaking path, so
re-layout of long multi-line text per keystroke does no hyphenation/balanced-break work. (On some OS versions these are
already the EditText defaults, in which case this is a harmless no-op.)

## Evaluated, deliberately not done
- Sharing/merging the 3 Paints in ChatIconBarView: sub-microsecond, not worth the shared-state risk.
- view-once button ripple in group chat: resource drawables are cached by the framework; negligible.
- Avoiding the message-list relayout when the capsule grows by a line: needs an overlay/bottom-padding restructure of the
  screen layout — high risk without device testing; say the word if you want it as its own version.

Files: ChatActivity.java, GroupChatActivity.java, activity_chat.xml
Not build-tested here (no Gradle/SDK); brace check only.
Verify: type text, leave the chat, reopen -> text is already there on the first frame, send icon state correct, no
attach/camera/mic animation replay; send a message, reopen -> no draft; clear text, reopen -> no draft; upgrade case: a draft
saved by the previous version still appears (via the Room fallback) and then loads instantly next time; group chat unchanged.
