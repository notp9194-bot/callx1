# v1419 — received message appears ~80 ms sooner (ChatActivity)

Receive path was: Firebase event -> +30 ms WRITE_FLUSH_DEBOUNCE -> Room tx -> +50 ms PAGING_REFRESH_DEBOUNCE -> paging reload.
Our own send already used fastNextPagingRefresh (0 ms).

1. scheduleWriteFlush(): leading edge — once the list is rendered and the last flush was >=150 ms ago, the flush runs at once
   (bursts and the chat-open backlog still batch for 30 ms into one transaction).
2. flushPendingRoomWrites(): a batch of <=3 upserts with no removals, reader at bottom (not windowed) sets fastNextPagingRefresh so the
   paging refresh fires with 0 ms delay.

Not done: in-memory tail insert (skip the paging reload per message). Needs a Perfetto trace first and touches paging sever/reanchor/dedupe.
Not build-tested. Verify: receive single message (appears faster, no double bubble / jump), burst of 5+ messages, receive while scrolled up
(chip, no jump), open chat with unread backlog (still one render), read ticks, delete/edit from partner.
