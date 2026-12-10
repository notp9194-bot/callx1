# v1374 — View Once: in-flight prefetch join, light dialog, ExoPlayer, atomic expiry (on top of v1373)

1. ViewOnceRamPrefetch: new `claim()` + `Entry.Listener`. Tap while prefetch is still loading joins it (no 2nd download);
   on prefetch failure the dialog falls back to its own Glide load.
2. showViewOnceDialog: AlertDialog -> plain `Dialog` (no title/button/scroll panels), one root layout + one button.
3. Rounded drawable is now the dialog WINDOW background before show() (OnShowListener + decor re-background removed).
4. Video: VideoView/MediaPlayer -> ExoPlayer on SurfaceView, `prepare()` at dialog build; size from real video aspect ratio
   (max 75% width / 55% height). Uses media3-exoplayer already in feature-chat/build.gradle.
5. ViewOnceExpiryWorker: read + write -> single `runTransaction` (wipe only if state == sent). Fixes the opened->expired overwrite race.
6. MessageDao.getPendingViewOnceDeletes() removed (unused).
Not applied: `viewOnceState != 'hidden_me'` filter (profile first).
7. MessagePagingAdapter.makeSeekUpdater: 'return new Runnable(){...};;' -> '};' (javac 'unreachable statement', was already in v1373).
