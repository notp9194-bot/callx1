# v1710 - forwarded contact / channel / group cards arrived without details
- Cause: forwarding opens the chat, whose once-per-open pending retry re-sent the just-queued card from a
  partial hand-made copy (no contact* fields); setValue() overwrote the full node.
- Retry (1:1 and group) now maps the whole row with MessageEntityMapper.toModel().
- Ids already in flight are skipped: no second write.
- Group retry keeps the encrypted wire text (it used to go out as plaintext) and hands un-uploaded media to
  the upload queue. Encrypted rows no longer put plaintext in the chat-list preview.
- No rules, server, DB or UI change. Not compiled or device-tested.
