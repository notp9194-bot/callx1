# v1023 — front camera: result no longer left/right swapped vs the preview

Cause: CameraX shows a MIRRORED preview for the front lens but saves/records the un-mirrored image, so after a photo/video
(chat camera, and the swipe-up circular video-note camera) left and right looked swapped. Fix = result matches what you saw.
(Back camera is unaffected.)

1. Video (ChatCameraActivity + VideoNoteRecorder.buildKit): VideoCapture built with
   setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY) (CameraX 1.3.1). Follows the lens across flips; preview untouched.
2. Photo (ChatCameraActivity): front-lens shots go through core/FrontPhotoMirror.flipInPlace() on a background thread —
   decode (<=4096px side) -> bake EXIF rotation -> mirror -> JPEG q95 -> overwrite same Uri, then finishWithResult.
   Why not ImageCapture.Metadata.setReversedHorizontal: it only writes an EXIF flip tag, and ImageCompressor (send path)
   honours EXIF rotation only, so the mirror would vanish on send. Cost: ~0.2-0.4 s on front photos only; failure/OOM leaves
   the original photo (never loses it).

Not changed: Reel / Status / other camera screens (only chat camera + video-note camera were reported).
Not compiled/run here. Test: front photo + front video in chat camera, front circular video via camera swipe-up,
camera flip back<->front mid-session, back camera unchanged, send and view the received media (text/hand side matches preview).
If your team prefers WhatsApp-old behaviour (saved image un-mirrored), drop the two changes above.
