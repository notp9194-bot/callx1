package com.callx.app.db.entity;

/**
 * Room projection (POJO, not an entity) for the Chats tab first-page read: only the columns a list
 * row needs. The full {@link ChatEntity} has ~24 columns (draft, muted, pinned, sync bookkeeping, ...)
 * that the list never reads — selecting them costs SQLCipher decrypt + allocation for nothing.
 * Field names must match the {@code chats} column names (see ChatDao#getChatListRowsSync).
 */
public class ChatListRow {
    public String chatId;
    public String partnerUid;
    public String partnerName;
    public String partnerPhoto;
    public String partnerThumb;
    public long   partnerAvatarVersion;
    public String lastMessage;
    public Long   lastMessageAt;
    public Long   unread;
    public String lastMessageType;
    public String lastMessageStatus;
    public String lastMessageSenderUid;
    public String lastMessageId;
}
