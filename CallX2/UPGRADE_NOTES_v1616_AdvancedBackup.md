# v1616 - Advanced chat backup

- Backup now includes multiple photos, polls, location, contact, reel/status cards, starred, pinned, reactions, forwarded label.
- Backup now / Restore / daily backup run in a foreground worker with a progress notification.
- A stopped backup shows a notification and "Aakhri koshish" on the backup screen.
- "Backup now" reuses the saved key; "Backup password badlo" changes it.
- Optional: media files copied to Drive (off by default). Only files present on the phone are copied.
  Restored files are pinned in the media cache (pin limit 400; beyond it the 200 MB cache may evict them).

Not compiled or device-tested when written.

# v1617 - Backup speed
- Chats appear as soon as messages are restored; media downloads in its own worker.
- 4 files upload/download at once; no gzip on media; files up to 5 MB go in one request.
- Large uploads resume from where Drive stopped.
- Daily backup builds the encrypted file only when something changed (still reads all rows; not incremental).

# v1618
- Incremental backup: one full file, then small change files (new, edited and removed messages).
  A new full file after 20 change files, a large change, or a new password / recovery key.
- "Delete backup from Drive" button.
- Screen shows the space the backup takes on Drive.
- Backup settings, pinned / archived chats and chat folders are restored too.
