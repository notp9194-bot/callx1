# v1378 (on top of v1377)
1. ForwardHandoff.approxChars now counts String lists (multi-forward). New offload(Intent)/merge(Intent): heavy Strings (>512 chars)
   and String lists leave the Intent for an in-process handoff, small extras stay. Used for Chat -> Contacts, Contacts -> ChatActivity
   AND Contacts -> GroupChatActivity (merge added in handleIncomingForward).
2. UserDao.getAllUsersLite() + UserLite: 5-column projection for the Contacts picker (was SELECT * of every column).
3. Room users now carry avatarVersion (same avatar cache key as the Firebase copy); sameUsers() compares it.
NOT done: headless multi-target send (still N ChatActivity launches) and async row pre-inflate.
