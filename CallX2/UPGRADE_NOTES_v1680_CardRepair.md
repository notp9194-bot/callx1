# v1680 - received contact / invite cards without details

- CardRepair: on chat open (1:1 and group), card rows with no contactName are re-read from Firebase by id.
- Push carries sentAt; the FCM insert stores it instead of the receiver's clock.
- Server: redeploy index.js so sentAt is passed through. Older servers keep the previous behaviour.
- Not compiled or device-tested.
