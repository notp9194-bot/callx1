# v1339 — Group bubble: role (Admin/Owner/Creator) leftovers removed

Received group bubble name row = sirf naam. Role pill v1338 me hi hat chuki thi (draw/bind/layout code gone);
is version me uske bache hue extra-cost paths hataye:

- GroupChatActivity: role change par ab visible name-row rebind nahi hota (pehle first members burst me har member ka
  role "change" gina jata tha -> label refresh + flush). Ab role change sirf memberSnapDirty set karta hai
  (member sheet ke liye snapshot persist hota rahe).
- toggleMemberAdmin: pendingMemberLabelUids + scheduleMembersFlush hataya.
- MessagePagingAdapter: unused onMemberRolesChanged() hataya; stale pill comments saaf.
- MessageBubbleCanvasView / GroupSenderTextMetrics / GroupMemberSnapshot: stale pill/role comments saaf (no logic change).

Not changed: member sheet ka "Group admin/creator" text, GroupInfo/member list badges (alag screens).
Not compile-tested here (no Android SDK) — brace/paren balance check only; normal build chalao.

## Name row tap = poori row
- isInGroupNameHit: ab sirf name text nahi, poori name row tappable. Inside-bubble row: bubble ki full width x top band
  (bubbleRect.top .. +nameInH). Outside/pinned row: bubble left .. view right x name line.
- Perf: sirf float compares, pehle se maintained fields; zero allocation/draw/layout change. DOWN abhi bhi consume nahi hota.
