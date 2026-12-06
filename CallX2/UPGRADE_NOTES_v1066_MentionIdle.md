# v1066
ChatActivity.setupMentionController: controller construction + attach() (MentionSuggestAdapter + TextWatcher) moved to a
one-shot idle handler after onCreate. All mentionController uses were already null-checked (back handler, send, onDestroy).

Reviewed and deliberately NOT deferred (cheap listener registrations, state used by other paths -> NPE risk for ~0 gain):
setupSwipeToReply (creates replyController used by restoreReplyIfAny/startReply), setupFabBackToLatest,
setupStickyDateHeader, attachUnifiedMessagesScrollListener, prewarmBubblePool (4 drawables, must exist before first bind).
Further gains need a device trace of the existing mark() timeline (setupInputBar, setupPagingRecyclerView rv0-rv5, inflate).
