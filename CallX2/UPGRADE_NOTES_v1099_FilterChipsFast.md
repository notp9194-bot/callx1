# v1099 — Chats-tab filter chips: faster build + no-op refreshes

1. NEW ChatFilterChipView (feature-chat/chatlist): chip is built in code as a plain framework TextView.
   Was: LayoutInflater.inflate(item_chat_filter_chip) x4 -> XML parse + AppCompatTextView (AppCompat helpers, several
   obtainStyledAttributes per chip). Now: sizes (36dp / 14dp / 6dp) computed once per density, shared LayoutParams shape,
   ColorStateList chat_chip_text + selector bg_chat_chip (both resource-cached), hasOverlappingRendering()=false.
   Look/geometry identical to the XML chip (item_chat_filter_chip.xml is left in place, now unused).
2. Filter mode lives in a final int field on the chip (was Integer tag + instanceof/unboxing per click and per refresh).
3. ChatsFragment.refreshChatFilterChips(): early return when same chip views + same mode + same archived visibility/label were
   already applied. It is called on every group-row / archive / contacts change and almost always yields an identical result,
   so the child loop (setSelected / setVisibility / label compare) is skipped. Reset on chip rebuild and in onDestroyView.
   (The archived scans stay memoised per chatSearchDataVersion as in v949.)
Not changed: selected/unselected colours (v1098), click behaviour, chip order, "Archived" appears only when something is archived.
Not compiled offline — run CI.
