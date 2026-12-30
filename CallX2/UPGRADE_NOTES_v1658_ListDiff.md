# v1658 - reels list refresh performance

- New feed/SignatureDiff: DiffUtil over id + content signature.
- SoundSearch, SavedSounds, CloseFriends, SearchHistory and the Home stories tray
  update only changed rows instead of notifyDataSetChanged().
- SoundSearch keeps old results until new ones arrive (no blank flash).
- CloseFriends drops out-of-order search answers.
- Click handlers read the current row by adapter position.

Not compiled or device-tested.
