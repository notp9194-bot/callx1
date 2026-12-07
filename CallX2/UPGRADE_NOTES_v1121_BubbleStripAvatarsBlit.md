# v1121 — Group chat: avatars under the bubble (seen-by / reactors / poll voters) drawn as plain bitmap blits

Before: MessageBubbleCanvasView#drawSeenByStrip and MiniAvatarStrip#draw wrapped every avatar in a BitmapShader, re-aimed it with
Matrix + Shader#setLocalMatrix() on EVERY draw (setLocalMatrix discards the native shader -> rebuilt per frame per slot, up to 5 slots)
and clipped the circle a second time with drawCircle; the shaders were also dropped on every recycle (new BitmapShader per rebind).
Now: the bitmaps are already circle-cropped squares (pipeline circleCrop), so each slot is ONE canvas.drawBitmap(bmp, null, reusedRectF,
paint) — the same technique drawGroupSenderAvatar() has used since v821. No shader, no matrix, no per-rebind allocation; the overlap ring
and placeholder/"+N" chip drawing are unchanged.

Removed: seenByShaders / seenByShaderBmps / seenByShaderMatrix (view), shaders / shaderBmps / matrix (MiniAvatarStrip).
Files: conversation/canvas/MessageBubbleCanvasView.java, conversation/canvas/MiniAvatarStrip.java.
Not compile-tested (no Android SDK/Gradle here) — brace balance checked only; run a normal build.
