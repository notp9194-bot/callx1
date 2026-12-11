# v1381 — Camera open speed (on top of v1380)
1. Theme.ChatCamera (windowBackground black) for ChatCameraActivity + layout root background removed (no grey->black change, one less full-screen overdraw).
2. Camera launched with makeCustomAnimation(0,0): no window animation on open.
3. CameraX use-cases (Preview/ImageCapture/Recorder/VideoCapture) are built in parallel with the ProcessCameraProvider future; the first bind runs when BOTH are ready (bindCameraUseCases() is idempotent, also used by camera flip).
NOT done: lazy VideoCapture bind (preview glitch on hold-start, needs measuring), MediaEditActivity.onCreate work (unmeasured), FrontPhotoMirror.
