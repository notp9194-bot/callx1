# v1491 StripFast2 (on top of v1490)
- ChatActivity/GroupChatActivity: strip jump resolved synchronously in the same Paging pass (no post), and BEFORE the enter-transition reveal -> first drawn frame is already on the bubble.
- Group: indexed positionOfMessage (no peek() scan, no 200/400/600ms retries); small anchored window (15 before / 30 after) like 1:1.
- 1:1: initial load capped to the jump window (never the unread-sized 400).
- MessageHighlightAnimator.scrollCentered: bubble lands in the upper third (WhatsApp-like) for strip jumps.
