# v962 — Input bar: last per-open trims (1:1 chat)

| # | Per-open work (before) | Now |
|---|------------------------|-----|
| 1 | `btn_view_once` resolved + inflated a borderless RippleDrawable (`?attr/selectableItemBackgroundBorderless`) on every open | Removed from `activity_chat.xml`; the same ripple is attached in the idle handler right after the first frame (`setupInputBar`) |
| 2 | Restored long / multi-line draft: first `ChatInputBarContainer.onMeasure` measured the EditText narrow, then wide (2 text-layout passes) | `ChatInputBarContainer.presetMultiMode()` is set from `seedDraftFromMirror()` (draft has `\n` or > 32 chars) -> straight to the wide measure (1 pass). Wrong guess self-corrects via the existing `fitsSingleRow` hysteresis |
| 3 | `et_message` took part in Autofill / Content Capture (session + view-structure work on focus and on text change) | `importantForAutofill="no"` + `importantForContentCapture="no"` on `et_message` |

Not changed (measured as negligible or risky): GifAwareEditText watcher/ActionMode allocation (2 tiny objects), IconTintCache lookups
(cached bitmaps), ChatIconBarView paints, hint StaticLayout (framework, needed for first frame).
No duplicate copies of these files exist in `app`, so the edits in `feature-chat` are the ones that run.

Files: activity_chat.xml, ChatInputBarContainer.java, ChatActivity.java
Not build-tested (no Gradle/SDK here); brace check + diff review only.
Verify: open chat with empty / short / long / multi-line draft -> looks identical; view-once button ripple shows on tap;
Autofill/password-manager suggestions no longer appear on the message field; group chat unchanged.
