# v1486 - swipe-reply: fire at release, fewer allocations, single reply state (on top of v1485)

Not built here (no Gradle) - compile + device test needed.

1. SwipeReplyHandler.DEFER_REPLY_UNTIL_RECOVER default false: reply bar starts right after release (was after the ~120ms spring-back). Safe now because the list rises with the capsule (v1485). Set true to get the old timing back.
2. LightEngine.startRecover: ONE reusable SpringAnimation/FloatValueHolder/SpringForce (was 3 allocations per swipe).
3. Arm-time thumb prefetch runs 80ms after arming and is cancelled if the finger drags back under the trigger.
4. ReplyPreviewBinder.fingerprint: no Objects.hash varargs array.
7. 1:1 reply state: ReplyController (-> ReplyStateManager) is the single source of truth. ChatActivity.replyingTo field removed (replyingTo() reads the controller; replyFallback only before the controller exists; ReplyController.adopt() for direct activation). Group already had a single field.

Not done: SHOW_KEYBOARD_ON_REPLY (behaviour change - flip ReplyKeyboard flag when wanted).
Test: quick swipe on 2 different rows back-to-back, drag past trigger then back (no reply, no prefetch), swipe on image/video, rotate with reply active (restore), cancel + send, TalkBack Reply action.
