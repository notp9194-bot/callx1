# v1120 — Group chat: sender / strip 24dp avatars (TIER_INLINE) — row-pipeline optimizations reused

1. Visible bind = HIGH (ChatAvatarBinder.bindBitmapCancelable). It was NORMAL, i.e. in the same queue as the 24-photo batch warm.
   A queued warm of the same url is upgraded in place (v1118 supersede), so no inversion.
2. prefetchBatch() warms THROUGH AvatarBitmapPipeline at LOW (was Glide .preload()): the decode now lands in hot cache + L2 as an
   owned copy, so the row's peekInline() hits synchronously on the first draw (preload only warmed Glide, bind was async + 1 frame late).
3. Cold open: ChatAvatarBinder.persistInlineAvatars() (GroupChatActivity.runPauseWork) stores the decoded avatars of up to 12 members as
   RAW files (new AvatarRawStore, cache dir inline_avatars_v1, pruned at 120 files) + a uid->photo list per group (SharedPreferences
   group_inline_avatars, 30 groups MRU). restoreInlineAvatars() (onCreate, before anything binds) seeds hot cache + L2 and pre-fills
   memberPhotos, so first-frame sender avatars are synchronous hits without waiting for Firebase presence / CDN. The presence + profile
   listeners still diff over it; a changed photo = new url = payload refresh (the previous photo shows until then).
4. CDN connection warm: GroupChatActivity opens the avatar CDN connection on create (restored sample url) or on the first presence photo.
5. Eager inline variants on the FULL avatar photo upload (CloudinaryUploader.uploadAvatar): w_32,h_32,c_fill,g_face,dpr_2.0|3.0,q_auto,f_webp
   — exactly what AvatarUrlBuilder produces for TIER_INLINE (the group sender avatar is derived from users/{uid}/photoUrl, the full photo).
   Retries once without eager. Existing users derive on demand once per variant.

Deliberately NOT done: switching memberPresence to thumbUrl (needs a functions/index.js mirrorUserPresence change — eager covers the cold derive);
reusing the 64dp row bitmap for 24dp (7x memory, 2.6x downscale per draw). No server/rules/Functions change.
