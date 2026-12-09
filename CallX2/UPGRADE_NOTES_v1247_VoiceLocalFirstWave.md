# v1247 - Voice note: local-first send, background encrypt, real waveform, fresh-message prefetch

Not compiled/run - only parse-checked with javac (no syntax errors; Android-class symbol errors are expected in the sandbox). Build and test.

## 1:1 chat (ChatMediaController)
- Recorded voice note (and picked audio) is now LOCAL-FIRST: bubble appears at once (clock tick), plays the local file on tap.
  Upload finalizes the SAME row. Failed -> tap to retry (retryFailedMediaUpload has an audio branch); X cancels.
- File read + AES + SHA-256 + ratchet encrypt moved off the main thread onto one serial thread ("voice-prep"), so notes keep tap order.
- Duration read off-main with MediaMetadataRetriever; 25 MB limit kept (rules allow 26 MB).

## Waveform
- VoiceWave (core): recorder amplitude history -> 28 chars (64-level alphabet) -> Message.wave (+ MessageEntity.wave,
  Room 74 -> 75 MIGRATION_74_75). Bubble draws it (seed "w|<wave>"); no wave = old seeded shape (picked audio, old messages).
- Group chat also attaches the waveform (GroupChatActivity). Group voice was already local-first (v1135).

## Receive
- warmMediaBindCaches (IO thread) prefetches a FRESH (<10 min) received voice note: policy allows, <= 2 MB or unknown,
  shared MediaDownloadQueue, failure backoff. Old history is never bulk-downloaded.

## Rules v821
- Only change vs v820: `wave` must be a string of length 28 (both /chats/$chatId/messages and /messages/$chatId).
- Group message paths have no per-field rules; `wave` is not validated there.

## Server
- No change (no message-field whitelist found in server_index.js / index.js).

## Test
- Send voice: bubble instant, play before upload ends, long note, airplane mode, kill app mid-upload then retry.
- Receive on Wi-Fi: clip already downloaded when you open chat; on mobile data with policy "never": arrow + tap.
- Waveform matches the speech; old messages unchanged. App upgrade keeps chats (migration 74->75).
- Deploy rules v821, Rules Playground: wave of 28 chars allowed, 5 chars denied.
Known: offline outbox still uploads audio without E2E (unchanged).
