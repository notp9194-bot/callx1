# v959 — Show staged media above the input bar ONLY when the user typed something

Refines v956. Rule applied in the attach sheet's Send callback (1:1 `ChatMediaController.onMediaSend`,
group `GroupChatActivity` sheet callback), via new `PendingMediaController.shouldStage()`:

- Input bar has text (typed before opening the sheet, or while picking) -> media is STAGED above the input bar;
  the typed text is its caption and one Send ships both (as in v956).
- Input bar empty (user just selects media and taps Send in the sheet) -> NOT staged: sent straight away through the
  original pipeline (`dispatchMediaSend` / `dispatchGroupMediaSend`), with the sheet's own caption if any.
- Media already staged -> more media picked from the sheet keeps adding to the strip (even if the text was cleared),
  so the batch stays together.

Files: PendingMediaController.java, ChatMediaController.java, GroupChatActivity.java.
Not build-tested here (no Gradle/SDK); brace check only.
Verify: (a) type "hi" -> attach -> pick -> sheet Send -> thumbnails above bar, send -> media + caption "hi";
(b) empty bar -> attach -> pick -> sheet Send -> goes out immediately, nothing appears above the bar;
(c) stage with text, clear text, attach another media -> joins the strip; (d) same in group chat.
