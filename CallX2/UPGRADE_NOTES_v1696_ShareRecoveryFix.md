# v1696 Share recovery and speed
- Share uploads (image, file, audio, group album) cut off by app kill are resumed on next app start.
- Offline outbox no longer uploads a shared 1:1 file/audio as plaintext when there is no E2E session.
- Photo pre-compress: up to 30 (was 8), 2 threads on 6+ core phones; unused results are dropped on picker close.
- Not done: headless multi-chat send; recovery of 1:1 video (tap to retry).
- Not compiled or device tested.
