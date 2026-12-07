# v1116 — Crash fix: GroupChatActivity.onDestroy NPE "Can't pass null for argument 'pathString' in child()"

Stack: onDestroy → setMyTyping → FirebaseUtils.getChatTypingReplyRef(groupId=null).

Root cause: GroupChatActivity reads the extra "groupId", but GroupNotificationHelper's group-message, mention and
member-joined notification taps put only Constants.EXTRA_GROUP_ID ("extra_group_id"). groupId was null →
onCreate finish()ed immediately → onDestroy still ran setMyTyping(false) → child(null) → crash.
(The member-joined push is now actually delivered by POST /group/join, which is why it surfaced.)

Fixes (3 layers):
1. GroupChatActivity.onCreate: falls back to Constants.EXTRA_GROUP_ID / EXTRA_GROUP_NAME when "groupId"/"groupName" are missing.
2. GroupNotificationHelper: the 3 GroupChatActivity launchers now also put "groupId"/"groupName".
3. GroupChatActivity.setMyTyping: returns early when groupId or currentUid is null (any early-finish path can no longer crash in onDestroy/onPause).
