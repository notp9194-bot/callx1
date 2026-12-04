# v1024 — video note: video no longer squeezed inside the circle (trim/preview + player)

Cause: VideoNoteOverlay (preview + trim step) and VideoNotePlayerOverlay draw ExoPlayer on a plain TextureView sized
MATCH_PARENT inside the square circle. ExoPlayer's setVideoTextureView() stretches the video to the view bounds — a 4:3 / 3:4
recording got squeezed into 1:1. The live camera (PreviewView FILL_CENTER) crops, so recording looked right and playback didn't.
Trimming itself is lossless (MediaMuxer, rotation hint kept) — the file was fine, only the display was wrong.

Fix: new videonote/CircleVideoFit.cover(): TextureView transform that scales the stretched content back to the video's true aspect
about the centre (cover/centre-crop); the circle's outline clip trims the overflow. Applied on onVideoSizeChanged and on layout
size change, in both overlays. Same framing as the live preview, no distortion.

Not changed: unappliedRotationDegrees 90/270 only swaps the aspect (no extra rotation) — modern devices report 0.
Not compiled/run here. Test: record front + back, open trim step (circle should be undistorted and match the live preview framing),
drag trim handles, play/pause, send, then tap the sent/received note to open the full-screen player.
