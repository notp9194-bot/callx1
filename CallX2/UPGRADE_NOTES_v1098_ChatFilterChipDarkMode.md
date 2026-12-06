# v1098 — Chats tab filter chips (All / Unread / Groups / Archived) unreadable in dark mode

Cause: unselected chip background `bg_folder_tab_unselected` had a hardcoded `#F0F2F5` solid, while the label colour
(`chat_chip_text` -> `text_primary`) flips to #E8E8E8 in dark mode => light text on a light pill.
Fix: the solid is now `@color/surface_input` (#F1F3F8 light, nearly identical to before; #1A1A1A dark, same surface as the
search bar above the chips). Label colours unchanged (readable on both). Selected chip unchanged (brand_primary + white).
Side effect (intended): the "+" add-folder chip in ChatsFragment uses the same drawable, so it is fixed too.
Pure resource change: no extra views, no runtime cost, no code touched.
Not compiled offline — run CI.
