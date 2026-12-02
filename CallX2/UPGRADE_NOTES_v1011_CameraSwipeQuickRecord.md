# v1011 — Camera swipe-up quick recording shortcut

- Added a camera-slot-only upward swipe recognizer to `ChatIconBarView`; ordinary taps retain the existing photo/video camera flow.
- The gesture uses the existing `ChatMediaController` launcher and warmed `CameraProviderCache` / CameraX implementation.
- Quick-record mode starts recording as soon as the camera use cases are bound, stops on the shutter tap, and enforces a 60-second cap.
- Captured media continues through the existing `MediaEditActivity` and upload path. No APK was built.

## Important scope note
This ZIP adds the swipe-up quick-record entry point and capture path. It does **not** yet implement the requested circular video-note message type, trim-in-circle editor, or in-chat expanding circular ExoPlayer playback. Captures currently use the app's existing standard video editor/send flow. Those pieces require coordinated changes to message persistence, canvas bubble rendering, adapter playback lifecycle, and media upload metadata; they are not represented as completed here.
