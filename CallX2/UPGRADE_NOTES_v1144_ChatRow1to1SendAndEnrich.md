# v1144 — Chats-tab 1:1 contact row: send-side write diet + enrichment negative cache
Build NOT verified here (no Android SDK, no javac in this sandbox; brace/paren balance checked only).
Client-only + one additive rules line. Old app builds keep working (no node/shape change).

## Audit result
The 1:1 row read path was already lean (delta ChildEventListener, parse off-main, Room cache, prewarm pools,
ChatListAdapter bind audited in v947/v948). What was left sat on the WRITE side of a send and in enrichment.

## 1. Send: 3 network ops -> 1 root multi-path update
`FirebaseUtils.pushContactRows(me, partner, fields, bumpPartnerUnread[, resetMyUnread])`
- field-level keys under contacts/{me}/{partner}/ and contacts/{partner}/{me}/ (MERGES, never replaces name/photoUrl)
- partner unread = `ServerValue.increment(1)` (atomic, no read round trip, no lost counts with 2 senders)
- one round trip, one rules pass, no half-write if the app dies mid-send
Used by: ChatMessageSender (live send), ChatScheduledMessageWorker, AddNoteActivity (voice/video note),
NotificationReplyWorker (reply from notification; also zeroes my unread in the same write).
The message node write itself is unchanged (its success/failure listeners drive ticks + outbox).

## 2. ChatsFragment.enrichContactFromUsers
- negative cache `ENRICH_TRIED` (me/partner pair, per process): a photo-less user used to re-read users/{uid} on EVERY
  row update, forever. Now once per session; cleared only when the read is cancelled so a failed try can retry.
- reads only name / photoUrl / thumbUrl (3 tiny parallel reads) instead of the whole users/{uid} node; applied once
  when the last lands. Behaviour on success identical (writes missing fields back to contacts, rebinds that row).

## Not changed on purpose
- User.class reflection parse in processContactsDelta: already on AppBgExecutor, no jank; manual parse = CPU/battery only.
- Server: nothing to move — a muted chat sends no push, so the partner row cannot be server-driven. server_index.js and
  functions/index.js are byte-identical to v1143.
- contacts/$owner/$partner .write still lets the partner write any child (needed by tick/typing/other writers across the
  app). Tightening per-field needs a full writer audit — separate step.

## Rules
firebase_rules_FINAL_v819.json = v818 + `contacts/$owner/$partner/unread .validate: number >= 0` (see FIREBASE_RULES_v819_NOTES.md).

## Device check
Send a text: Firebase profiler shows ONE root update for contacts (not 3 ops); partner unread goes +1 with no read.
Open Chats with a photo-less contact and receive 5 messages: users/{uid} read happens once, not 5 times.
