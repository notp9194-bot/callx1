# v1248/v1249/v1250 - Offline voice E2E fix + voice send fast path

Not compiled/run - only parse-checked with javac (no syntax errors; Android-class symbol errors are expected in the sandbox).
VoiceWave was compiled and run standalone (encode/decode/isValid checked). Build and test on a device.

## Fix: offline outbox sent voice/audio WITHOUT E2E (was "Known" in v1247)
Cause: ChatMediaController#sendAudioLocalFirst queued offline notes via queueOfflineMedia(); OutboxSyncWorker#uploadMedia then
uploaded the bare local file. Only the ONLINE path (startAudioUpload) encrypted.
Now (1:1 chats only; group media E2E is still out of scope, as before):
- NEW core/sync/OutboxAudioE2E: single-pass AES-256-GCM encrypt + SHA-256, ratchet-wrapped key envelope, into a DURABLE file
  filesDir/outbox_enc/<messageId>.enc (the old temp copy lived in cacheDir, which the OS may purge; the AES key only exists inside
  the ratchet envelope, so a lost ciphertext can't be rebuilt under the same key).
- ChatMediaController#queueOfflineAudio: prepares at TAP time, in tap order, on the "voice-prep" thread (ratchet counters follow
  message order, same as offline text/wireText), writes Message.mediaKeyEnc into the Room row (REPLACE-by-id, so it can't race the
  async local-pending insert), then enqueues the outbox upload.
- OutboxSyncWorker#uploadMedia: uploads the .enc file with the original file name (recorded notes are queued with fileName == null;
  the hint must carry a real extension), keeps mediaKeyEnc, deletes the .enc once URL+key are checkpointed. Fallback: op queued by an
  older build / .enc missing -> worker re-prepares with a fresh key (partner derived from chatId + senderId). It also fills
  fileSize/duration and seeds MediaCache with the plaintext so the sender's own bubble keeps playing.
- Plaintext fallback ONLY when there is no E2E session yet (identical to 1:1 text). A real crypto/IO failure now fails the row
  (tap to retry) instead of silently uploading the clip in the clear - this also applies to the online path (it used to swallow any
  exception and upload plaintext).
- cancelUpload() and weekly sweepOrphans() remove leftover .enc files. Retrying online marks the message as a foreground upload so the
  worker can't double-upload, and drops the stale outbox upload row on success.

## Speed
- Online voice send: encrypt + SHA-256 in ONE pass (encryptStreamToFileWithDigest) - the old path wrote the .enc and then re-read the
  whole file for sha256File().
- VoiceWave.decode/isValid: char->level lookup table instead of String.indexOf (up to 64 compares) per char on every bubble bind.

## v1249 - fewer network waits on E2E voice upload
- CloudinaryUploader.prefetchSign(folder, resourceType): fetches /cloudinary/sign in the background and caches it for 10 min
  (the server signs only folder+timestamp; Cloudinary tolerates ~1 h, so no server change). Fired when the user starts recording
  (also wakes a cold Render server), again at send (parallel with the encrypt), and in the outbox worker.
- upload(..., skipDedup=true, ...) for ciphertext: no content hash, no local/server dedup lookup, no register, signature from the
  cache -> upload starts with zero extra round trips. A stale cached signature (401/403) is dropped and the upload retried once
  with a fresh signature. Plaintext uploads (no E2E session yet) keep the normal dedup flow.
- Checked and left alone (already optimal): recorder amplitude is already sampled off-main into a reused, doubling float[] buffer;
  receiver playback already uses memo cache -> async disk check -> whole-file MediaCache, and v1246 prefetches fresh notes.

## v1250 - upload micro-polish (CloudinaryUploader)
- readBytes(): known file size -> ONE exactly-sized byte[] (64 KB reads) instead of ByteArrayOutputStream doubling from 8 KB reads
  (a 25 MB audio file used to be copied ~2x before upload started). Falls back to the growing buffer when the size is unknown.
- ProgressBody: 64 KB segments (was 16 KB) -> fewer sink writes per upload.
- warmCloudinaryConnection(): prefetchSign() also opens/parks the TLS connection to api.cloudinary.com (throttled to once per
  2 min, best effort), so the real upload skips DNS+TCP+TLS.
- Read and left alone: finalizeMediaMessage -> firebasePushMessage is already one Firebase write fired immediately after the
  upload callback, in parallel with the Room insert; the outbox/voice-prep split is already encrypt-serial / upload-parallel.

## Rules / server
- Rules v822 (see FIREBASE_RULES_v822_NOTES.md): `wave` must be 28 chars on groupMessages too.
- Server (server_index.js, functions/index.js): unchanged. /cloudinary/sign signs generically (folder + timestamp), raw ciphertext uploads
  work as-is, and there is no message-field whitelist.

## Test
- Airplane mode: record + send a voice note -> bubble instantly, clock tick. Turn network on -> it uploads and is delivered.
  On the receiver: plays normally (key envelope decrypts). In Cloudinary the file under callx/audio must NOT be a playable m4a.
- First voice send after opening the chat on a cold server: should start uploading right after encrypt (check logcat: no "Sign failed").
- Airplane mode, kill the app, reopen with network -> still delivered; sender's bubble still plays.
- Cancel (X) a queued note -> not sent; no .enc left in files/outbox_enc.
- Online send + retry after a forced failure still works. First-ever chat with a partner (no session yet) still sends.
- Group voice note still sends with waveform; Rules Playground per FIREBASE_RULES_v822_NOTES.md.
