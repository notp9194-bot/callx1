# v1276 - Song/voice bubble: skip identical-rebind bookkeeping, no bind-time spare player, no 2.5 s spare polling
File: feature-chat/.../conversation/MessagePagingAdapter.java
#1 Audio bind block (noteRecentAudio, audioWarmDone, memo lookup, auto-download scheduling, noteNextClipCandidate, size label)
   is skipped when the holder re-binds the SAME already-local message (VH.audioFastMsg/audioFastUrl).
#2 Spare MediaPlayer is no longer scheduled at audio bind; it is refilled after the first tap starts (existing prepListener post / takePlayer).
#3 spareLazyRunnable no longer polls every 2.5 s while prepare-ahead is alive.
Not compiled/profiled here: build once; test song bubble open, tap, reaction rebind, clear cache + reopen, tap twice.
