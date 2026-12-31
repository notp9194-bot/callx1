package com.callx.app.db.dao;

import androidx.annotation.WorkerThread;
import androidx.lifecycle.LiveData;
import androidx.paging.PagingSource;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Transaction;
import androidx.room.Update;

import com.callx.app.db.MessageMergePolicy;
import com.callx.app.db.entity.MessageEntity;

import java.util.List;

/**
 * Message DAO — all queries for the messages table.
 *
 * FIX #3 (MEDIUM): Ordering inconsistency fixed.
 *
 *   Old:
 *     getMessagesPagingSource() → ORDER BY timestamp ASC  (oldest → newest)
 *     getMessagesPaged()        → ORDER BY timestamp DESC (newest → oldest)
 *
 *   → CacheManager.preloadTopChats() filled MemoryCache with DESC-ordered lists.
 *     Any code path that consumed this cache and displayed it directly showed
 *     messages in REVERSE order (newest at top, oldest at bottom).
 *
 *   Fix: ALL queries that return messages for display use ASC order.
 *     getMessagesPaged() is now ASC to match getMessagesPagingSource().
 *     getLastMessage() still uses DESC LIMIT 1 — correct (it fetches one row).
 *     getStarredMessages() remains DESC — correct (newest starred first in list).
 */
@Dao
public interface MessageDao {

    // ─────────────────────────────────────────────────────────────
    // LIVE / REACTIVE QUERIES
    // ─────────────────────────────────────────────────────────────

    /** LiveData stream — UI auto-updates when DB changes. ASC = oldest → newest. */
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') ORDER BY timestamp ASC")
    LiveData<List<MessageEntity>> getMessages(String chatId);

    /**
     * Paging 3 — Room native PagingSource for smooth infinite scroll.
     * ASC order: messages load oldest → newest (standard chat layout).
     * PagingSource auto-invalidates when Room detects DB changes.
     */
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') ORDER BY timestamp ASC")
    PagingSource<Integer, MessageEntity> getMessagesPagingSource(String chatId);

    /**
     * Manual offset-based page — used by CacheManager.preloadTopChats().
     *
     * FIX #3: Changed from DESC to ASC.
     * Old: ORDER BY timestamp DESC → MemoryCache had reversed-order list.
     * New: ORDER BY timestamp ASC  → consistent with PagingSource order.
     * Result: preloaded cache matches what the pager shows → no reorder surprise.
     */
    @WorkerThread
    @Query("SELECT date(timestamp / 1000, 'unixepoch', 'localtime') FROM messages "
            + "WHERE chatId = :chatId AND timestamp > :since GROUP BY 1 HAVING COUNT(DISTINCT senderId) >= 2")
    java.util.List<String> getTwoSidedDays(String chatId, long since);

    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') ORDER BY timestamp ASC LIMIT :limit OFFSET :offset")
    List<MessageEntity> getMessagesPaged(String chatId, int limit, int offset);

    /** Topic/thread messages — local-first group topic chat window. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND topicId = :topicId " +
           "ORDER BY timestamp ASC, id ASC LIMIT :limit")
    List<MessageEntity> getTopicMessages(String chatId, String topicId, int limit);

    /** Export Chat feature: full synchronous fetch of every message in a chat, oldest first. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') ORDER BY timestamp ASC")
    List<MessageEntity> getAllMessagesForExport(String chatId);

    /**
     * In-chat text search (ChatSearchController). Uses a DB-side LIKE match
     * instead of pulling every row into memory and filtering in Java —
     * scales fine even on chats with tens of thousands of messages since it
     * hits the (chatId, timestamp) index for the chatId filter and only has
     * to scan `text` for the LIKE, all inside SQLite.
     *
     * `pattern` must already be wildcard-escaped by the caller (see
     * ChatSearchController#buildLikePattern) and wrapped in %...% —
     * this method does no escaping itself.
     *
     * No COLLATE NOCASE needed: SQLite's LIKE operator is already
     * case-insensitive for ASCII by default (which covers the Latin-script
     * Hinglish text this app mostly deals with) — COLLATE binds tighter
     * than LIKE...ESCAPE, so tacking it onto the end here would actually
     * apply to the escape-character literal, not the comparison.
     * Soft-deleted messages (deleted=1, text already blanked) are excluded.
     * Results are ASC (oldest → newest) so "Next"/"Prev" navigation moves
     * through the chat in reading order.
     */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (deleted IS NULL OR deleted != 1) " +
           "AND text LIKE :pattern ESCAPE '\\' ORDER BY timestamp ASC LIMIT :limit")
    List<MessageEntity> searchMessagesByText(String chatId, String pattern, int limit);

    /**
     * ULTRA-OPT: FTS4-backed counterpart of {@link #searchMessagesByText}
     * above — see AppDatabase#MIGRATION_59_60's doc for why `messages_fts`
     * exists and how it's kept in sync (SQL triggers on the real `messages`
     * table, not app code). Preferred entry point for
     * ChatSearchController; the LIKE version above is kept only as a
     * fallback / for any other existing caller.
     *
     * `ftsQuery` must already be built into valid FTS4 MATCH syntax by the
     * caller (see ChatSearchController#buildFtsQuery) — this method does
     * no escaping or token-splitting itself.
     *
     * @SkipQueryVerification: `messages_fts` has no corresponding Room
     * @Entity (it's a hand-managed virtual table — see the migration doc),
     * so Room's compile-time query checker doesn't know it exists and
     * would otherwise fail the build with "no such table".
     *
     * Soft-deleted messages need no explicit filter here (unlike the LIKE
     * version): softDelete() sets text='' via a plain UPDATE, the
     * messages_fts_au trigger re-syncs that empty string into
     * messages_fts, and an empty indexed document can never satisfy a
     * MATCH on real search terms — it's self-filtering.
     */
    @WorkerThread
    @androidx.room.SkipQueryVerification
    @Query("SELECT id FROM messages_fts WHERE chatId = :chatId AND messages_fts MATCH :ftsQuery " +
           "ORDER BY timestamp ASC LIMIT :limit")
    List<String> searchMessageIdsFts(String chatId, String ftsQuery, int limit);

    // ── Per-member ("messages from X") search — group chat avatar sheet ─────
    //
    // All three queries below return the NEWEST `limit` matching ids, then
    // re-sort them ASC (oldest → newest) so ChatSearchController's "lands on
    // the most recent match first, Prev walks back in time" convention holds
    // even when a chatty member has more than `limit` messages. (A plain
    // ORDER BY timestamp ASC LIMIT n would keep the OLDEST n instead, and the
    // "most recent" jump would land on a message from months ago.)
    //
    // Rows that carry a senderId but are not something a member "said"
    // (date separators, security events, status/reel-seen cards, view-once
    // placeholders) and soft-deleted rows are excluded — same set the
    // adapter treats as non-grouping rows.

    /**
     * Every message a member sent in this chat (empty search text — pure
     * "show me what X said" mode). Uses the (chatId, senderId, status,
     * timestamp) index prefix for the chatId + senderId filter.
     */
    @WorkerThread
    @Query("SELECT id FROM (SELECT id, timestamp FROM messages " +
           "WHERE chatId = :chatId AND senderId = :senderId " +
           "AND (deleted IS NULL OR deleted != 1) " +
           "AND (type IS NULL OR type NOT IN " +
           "('date_separator','security_event','status_seen','reel_seen','view_once')) " +
           "ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC")
    List<String> getMessageIdsBySender(String chatId, String senderId, int limit);

    /**
     * FTS4 text search restricted to one member. `messages_fts` has no
     * senderId column (adding one would need a schema migration + trigger
     * rewrite), so the FTS hit-set is intersected with `messages` by id —
     * MATCH still does the heavy lifting, the senderId check only runs on
     * the (small) set of text hits. See {@link #searchMessageIdsFts} for the
     * ftsQuery contract and why verification is skipped.
     */
    @WorkerThread
    @androidx.room.SkipQueryVerification
    @Query("SELECT id FROM (SELECT id, timestamp FROM messages " +
           "WHERE chatId = :chatId AND senderId = :senderId " +
           "AND id IN (SELECT id FROM messages_fts " +
           "WHERE chatId = :chatId AND messages_fts MATCH :ftsQuery) " +
           "ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC")
    List<String> searchMessageIdsFtsBySender(String chatId, String senderId, String ftsQuery, int limit);

    /**
     * LIKE fallback for {@link #searchMessageIdsFtsBySender} — same role as
     * {@link #searchMessagesByText} plays for the unfiltered search
     * (`pattern` already wildcard-escaped + %-wrapped by the caller).
     */
    @WorkerThread
    @Query("SELECT id FROM (SELECT id, timestamp FROM messages " +
           "WHERE chatId = :chatId AND senderId = :senderId " +
           "AND (deleted IS NULL OR deleted != 1) " +
           "AND text LIKE :pattern ESCAPE '\\' " +
           "ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC")
    List<String> searchMessageIdsLikeBySender(String chatId, String senderId, String pattern, int limit);

    /**
     * PERF: used by LastMessagesCache priming — fetches just the most recent
     * `limit` rows but returns them ASC (oldest→newest), matching the order
     * Room/Paging/RecyclerView already use. Inner query does DESC+LIMIT
     * (cheap, uses the chatId+timestamp index), outer query just re-sorts
     * those few rows ASC — no full-table scan, no large offset math.
     */
    @WorkerThread
    @Query("SELECT * FROM (SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC")
    List<MessageEntity> getLastMessagesAsc(String chatId, int limit);

    // ─────────────────────────────────────────────────────────────
    // KEYSET PAGINATION (see MessageKeysetPagingSource)
    //
    // PERF FIX: getMessagesPagingSource() above is Room's auto-generated
    // OFFSET-based PagingSource. Anchoring it near the END of a large chat
    // (initialKey = rowCount - 1, needed to open the chat scrolled to the
    // bottom) forces SQLite to walk/skip `OFFSET` rows before it can return
    // a page — cost grows with total message count in that chat. A chat
    // with a few messages loads instantly; a chat with thousands of
    // messages can visibly stall for a second or more, purely from the
    // OFFSET walk, even though the (chatId, timestamp) index is used.
    //
    // These queries back MessageKeysetPagingSource instead: pages are
    // fetched by comparing against a cursor (WHERE timestamp < :before /
    // > :after), which the (chatId, timestamp) index answers in effectively
    // constant time regardless of how many messages exist before/after that
    // point. No OFFSET, no scan proportional to history size — this is the
    // same technique Telegram/Signal-style chat apps use for large
    // conversations.
    //
    // ADVANCED FIX — compound (timestamp, id) cursor: a plain `timestamp`
    // boundary is only safe if timestamps are unique per chat, which they
    // are not (see MessageCursor's class doc for how a shared millisecond
    // timestamp silently skips or duplicates rows). Every boundary
    // comparison below breaks the timestamp tie with `id` (the primary
    // key, always unique), so the (timestamp, id) pair is a true total
    // order and every row is reachable exactly once no matter how many
    // messages land on the same millisecond.
    // ─────────────────────────────────────────────────────────────

    /** Most recent `limit` messages, newest-first (used for REFRESH / initial bottom-anchor).
     *  Secondary `id DESC` sort is just for deterministic ordering among
     *  same-timestamp rows — this query takes no cursor, so there's nothing
     *  to tie-break against, but a stable order still avoids the page
     *  looking like it "shuffled" same-timestamp rows across repeated
     *  REFRESH calls. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') ORDER BY timestamp DESC, id DESC LIMIT :limit")
    List<MessageEntity> getMessagesLatestDesc(String chatId, int limit);

    /**
     * Older page: strictly before the (beforeTimestamp, beforeId) cursor,
     * newest-first (caller reverses to ASC). The OR-clause is the compound
     * boundary: rows with an earlier timestamp qualify outright; rows that
     * tie on timestamp only qualify if their id also sorts before
     * beforeId, matching the ORDER BY below so no row is skipped or
     * repeated across pages.
     */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') AND " +
           "(timestamp < :beforeTimestamp OR (timestamp = :beforeTimestamp AND id < :beforeId)) " +
           "ORDER BY timestamp DESC, id DESC LIMIT :limit")
    List<MessageEntity> getMessagesBeforeDesc(String chatId, long beforeTimestamp, String beforeId, int limit);

    /**
     * Newer page: strictly after the (afterTimestamp, afterId) cursor,
     * oldest-first (already display order). Same compound-boundary
     * reasoning as getMessagesBeforeDesc, mirrored for the ASC direction.
     */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') AND " +
           "(timestamp > :afterTimestamp OR (timestamp = :afterTimestamp AND id > :afterId)) " +
           "ORDER BY timestamp ASC, id ASC LIMIT :limit")
    List<MessageEntity> getMessagesAfterAsc(String chatId, long afterTimestamp, String afterId, int limit);

    /**
     * JUMP-TO-MESSAGE FIX: inclusive variant of getMessagesAfterAsc — the
     * (fromTimestamp, fromId) row itself qualifies (`>=` on the compound
     * pair) instead of strictly `>`. Used by MessageKeysetPagingSource's
     * anchor-REFRESH window (see its class doc) to build a page that is
     * guaranteed to actually contain the target message, identified
     * unambiguously by its own (timestamp, id) pair — not just its
     * timestamp, which another message in the same chat may share.
     */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') AND " +
           "(timestamp > :fromTimestamp OR (timestamp = :fromTimestamp AND id >= :fromId)) " +
           "ORDER BY timestamp ASC, id ASC LIMIT :limit")
    List<MessageEntity> getMessagesFromAsc(String chatId, long fromTimestamp, String fromId, int limit);

    /**
     * 1-based position of a message within its chat's ASC ordering — subtract 1
     * for the 0-based adapter index. Used to seed the initialKey of a fresh
     * OFFSET-paged Pager anchored exactly at a message (see GroupChatActivity's
     * scrollToMessageId() fallback — the group Pager is Room's generated
     * Integer/OFFSET PagingSource, so an exact row index IS a valid anchor,
     * unlike the 1:1 chat's timestamp-keyset Pager).
     */
    @WorkerThread
    @Query("SELECT COUNT(*) FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') AND timestamp <= :timestamp")
    int getRankAsc(String chatId, long timestamp);

    // ─────────────────────────────────────────────────────────────
    // DELTA SYNC
    // ─────────────────────────────────────────────────────────────

    /** v1680: card rows that were stored without their details. */
    @WorkerThread
    @Query("SELECT id FROM messages WHERE chatId = :chatId AND type IN ('contact','invite_share') " +
           "AND (contactName IS NULL OR contactName = '') AND (deleted IS NULL OR deleted = 0) " +
           "ORDER BY timestamp DESC LIMIT 30")
    List<String> getIncompleteCardIds(String chatId);

    /** v1680: fills only the card columns, so the stored (decrypted) text is never touched. */
    @WorkerThread
    @Query("UPDATE messages SET contactName = :name, contactPhone = :phone, contactPhone2 = :phone2, " +
           "contactPhotoUrl = :photo WHERE id = :id")
    void fillCardFields(String id, String name, String phone, String phone2, String photo);

    /** Delta sync: only messages newer than lastTimestamp. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') AND timestamp > :lastTimestamp ORDER BY timestamp ASC")
    List<MessageEntity> getMessagesSince(String chatId, long lastTimestamp);

    /** Most recent message timestamp per chat — used for delta sync range. */
    @WorkerThread
    @Query("SELECT MAX(timestamp) FROM messages WHERE chatId = :chatId")
    Long getLastTimestamp(String chatId);

    /** Last message row — used for chat list preview. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') ORDER BY timestamp DESC LIMIT 1")
    MessageEntity getLastMessage(String chatId);

    // ─────────────────────────────────────────────────────────────
    // STARRED MESSAGES
    // ─────────────────────────────────────────────────────────────

    /** Starred messages — newest first (correct for starred list screen). */
    @Query("SELECT * FROM messages WHERE starred = 1 AND (deleted IS NULL OR deleted = 0) ORDER BY timestamp DESC")
    LiveData<List<MessageEntity>> getStarredMessages();

    /** Starred messages sync version — for offline background thread use. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE starred = 1 AND (deleted IS NULL OR deleted = 0) ORDER BY timestamp ASC")
    List<MessageEntity> getStarredMessagesSync();

    /** Chat-scoped variant used by StarredMessagesActivity. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND starred = 1 AND (deleted IS NULL OR deleted = 0) ORDER BY timestamp ASC")
    List<MessageEntity> getStarredMessagesSync(String chatId);

    // ─────────────────────────────────────────────────────────────
    // WRITE OPERATIONS
    // ─────────────────────────────────────────────────────────────

    /** v15: Pending messages jo offline the — retry ke liye (specific chat). */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND status = 'pending' ORDER BY timestamp ASC")
    List<MessageEntity> getPendingMessages(String chatId);

    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND status IN ('pending','failed') " +
            "ORDER BY timestamp ASC")
    List<MessageEntity> getRetryableMessages(String chatId);

    /** v1696: share-sheet media still "uploading" from an earlier process. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE status = 'uploading' AND senderId = :myUid " +
            "AND timestamp >= :since AND timestamp < :before " +
            "AND (mediaUrl IS NULL OR mediaUrl = '') AND (deleted IS NULL OR deleted = 0) " +
            "AND mediaLocalPath LIKE '%/shared_in/%' " +
            "AND (type IN ('image','file','audio') OR (type = 'multi_media' AND isGroup = 1))")
    List<MessageEntity> getInterruptedShares(String myUid, long since, long before);

    /** v18 IMPROVEMENT 5: Single message by id — media upload retry ke liye. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE id = :messageId LIMIT 1")
    MessageEntity getMessageById(String messageId);

    /**
     * Bulk counterpart used by the realtime/delta merge path. Keeping this
     * lookup set-based avoids one Room query per incoming message when
     * Firebase replays a burst.
     */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE id IN (:messageIds)")
    List<MessageEntity> getMessagesByIds(List<String> messageIds);

    /**
     * POLISH: Reply scroll — count messages newer than a given timestamp in this chat.
     * Used by navigateToOriginal() to calculate approximate adapter position.
     */
    @WorkerThread
    @Query("SELECT COUNT(*) FROM messages WHERE chatId = :chatId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') AND timestamp > :timestamp")
    int countMessagesAfterTimestamp(String chatId, long timestamp);

    /** v18 IMPROVEMENT 5: Failed media uploads — SyncWorker retry karega. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE mediaLocalPath IS NOT NULL AND (mediaUrl IS NULL OR mediaUrl = '') AND status = 'pending' ORDER BY timestamp ASC")
    List<MessageEntity> getFailedMediaUploads();

    /** v18: Saare pending messages across all chats — SyncWorker + NotificationActionReceiver retry ke liye. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE status = 'pending' ORDER BY timestamp ASC")
    List<MessageEntity> getAllPendingMessages();

    /** Read receipts: messages from partnerUid in chatId that are not yet 'read'. */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND senderId = :partnerUid AND (status IS NULL OR status != 'read') ORDER BY timestamp ASC")
    List<MessageEntity> getUnreadMessages(String chatId, String partnerUid);

    /**
     * TICK FIX v2 (per-message ack, WhatsApp style): ids of OUR OWN outgoing
     * messages in this chat that haven't reached 'read' yet — i.e. exactly
     * the set of messages whose delivered/read ticks could still change.
     * Used to attach one targeted node listener per pending message instead
     * of a blanket limitToLast(N) window that re-downloads N messages' full
     * data on every listener attach. Deliberately excludes 'pending' (not
     * even sent to Firebase yet — nothing to listen to there).
     */
    @WorkerThread
    @Query("SELECT id FROM messages WHERE chatId = :chatId AND senderId = :myUid AND status IN ('sent','delivered') ORDER BY timestamp ASC")
    List<String> getPendingOutgoingMessageIds(String chatId, String myUid);

    /**
     * Telegram-style chat-wide media gallery (MediaViewerActivity swipe
     * left/right through every photo/video in the chat): lean projection
     * — only the columns {@link com.callx.app.db.ChatMediaRow} actually
     * needs, not the full MessageEntity/decrypt/mapper pipeline — ordered
     * chronologically. Rides the chat/type/timestamp index, so this stays a
     * fast indexed
     * range scan even on a chat with thousands of messages; no new index
     * needed. Called from a background thread right when the viewer is
     * about to open — see ChatMediaGalleryBuilder — never on the chat
     * screen's own scroll/bind path, so normal chat scrolling performance
     * is completely unaffected by this feature.
     */
    @WorkerThread
    @Query("SELECT id, timestamp, type, mediaUrl, text, thumbnailUrl, mediaLocalPath, mediaItemsJson, " +
           "senderId, mediaKeyEnc, fileSize " +
           "FROM messages WHERE chatId = :chatId " +
           "AND (type = 'image' OR type = 'video' OR type = 'multi_media') " +
           "AND (deleted IS NULL OR deleted = 0) " +
           "ORDER BY timestamp ASC")
    List<com.callx.app.db.ChatMediaRow> getChatMediaRows(String chatId);

    /**
     * Group Info / "Shared Media" grid — lean, reactive (LiveData) projection.
     * Excludes delete-for-everyone tombstones, delete-for-me rows (both have
     * deleted = 1) and view-once media, so deleted media can never show in the
     * grid. Rides the (chatId, type, timestamp) index; LIMIT keeps it O(limit).
     * Photos tab: image + multi_media (album) rows; videos: video (+ multi_media);
     * files: file/document/pdf. Album rows are expanded in Java.
     */
    @Query("SELECT id, timestamp, type, mediaUrl, thumbnailUrl, mediaItemsJson, fileName " +
           "FROM messages WHERE chatId = :chatId " +
           "AND type IN (:types) " +
           "AND (deleted IS NULL OR deleted = 0) " +
           "AND (viewOnce IS NULL OR viewOnce = 0) " +
           "ORDER BY timestamp DESC LIMIT :limit")
    LiveData<List<com.callx.app.db.SharedMediaRow>> observeSharedMedia(String chatId, List<String> types, int limit);

    /** Ids already deleted locally (for-everyone tombstone or delete-for-me) — used to
     *  stop a stale Firebase reply from resurrecting them in the shared-media grid. */
    @WorkerThread
    @Query("SELECT id FROM messages WHERE chatId = :chatId AND deleted = 1 " +
           "AND type IN ('image','video','multi_media','file','document','pdf')")
    List<String> getDeletedMediaIds(String chatId);

    /**
     * Media/links/docs screen: restrict the full-row fetch in SQLite before
     * the UI's URL regex runs. The previous caller loaded every message in the
     * chat (including text-only rows with no URL) and filtered in Java.
     */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId " +
           "AND (deleted IS NULL OR deleted != 1) AND " +
           "(type IN ('image', 'video', 'file', 'audio') " +
           "OR (type = 'text' AND text LIKE '%http%')) " +
           "ORDER BY timestamp ASC")
    List<MessageEntity> getMediaLinksDocs(String chatId);

    /**
     * Cheap freshness probe for the gallery LruCache (see
     * ChatMediaGalleryBuilder) — same indexed WHERE as getChatMediaRows()
     * above but a COUNT+MAX aggregate instead of reading every row, so a
     * cache-hit open only costs this tiny query instead of the full
     * row fetch + flatten.
     */
    @WorkerThread
    @Query("SELECT COUNT(*) as cnt, MAX(timestamp) as maxTs FROM messages WHERE chatId = :chatId " +
           "AND (type = 'image' OR type = 'video' OR type = 'multi_media') AND (deleted IS NULL OR deleted = 0)")
    com.callx.app.db.ChatMediaFreshness getChatMediaFreshness(String chatId);

    /**
     * WorkManager background status sync (ChatStatusSyncWorker): ticks-only
     * partial update — never touches text/media/caption columns, so it's
     * safe to call without going through the E2EE decrypt/plaintext-restore
     * path the live in-Activity listeners use.
     */
    @Query("UPDATE messages SET status = :status, deliveredAt = :deliveredAt, readAt = :readAt WHERE id = :messageId")
    void updateStatusTicks(String messageId, String status, Long deliveredAt, Long readAt);

    /**
     * v1133 group receipt-only fast path: a member's ack changes ONLY deliveredBy/readBy (+ the aggregate
     * status/deliveredAt/readAt). Touches just those 5 columns instead of REPLACE-ing the whole row.
     * Same rules as MessageMergePolicy.merge: status never regresses (rank guard, ties take incoming),
     * and tombstoned / hidden-for-me rows are left alone. Returns rows changed; 0 means the row is
     * missing or tombstoned so the caller falls back to the full merge path. No schema change.
     */
    @WorkerThread
    @Query("UPDATE messages SET groupDeliveredByJson = :deliveredJson, groupReadByJson = :readJson, status = CASE WHEN (CASE :status WHEN 'read' THEN 4 WHEN 'delivered' THEN 3 WHEN 'sent' THEN 2 WHEN 'failed' THEN 1 ELSE 0 END) >= (CASE status WHEN 'read' THEN 4 WHEN 'delivered' THEN 3 WHEN 'sent' THEN 2 WHEN 'failed' THEN 1 ELSE 0 END) THEN :status ELSE status END, deliveredAt = CASE WHEN (CASE :status WHEN 'read' THEN 4 WHEN 'delivered' THEN 3 WHEN 'sent' THEN 2 WHEN 'failed' THEN 1 ELSE 0 END) >= (CASE status WHEN 'read' THEN 4 WHEN 'delivered' THEN 3 WHEN 'sent' THEN 2 WHEN 'failed' THEN 1 ELSE 0 END) THEN :deliveredAt ELSE deliveredAt END, readAt = CASE WHEN (CASE :status WHEN 'read' THEN 4 WHEN 'delivered' THEN 3 WHEN 'sent' THEN 2 WHEN 'failed' THEN 1 ELSE 0 END) >= (CASE status WHEN 'read' THEN 4 WHEN 'delivered' THEN 3 WHEN 'sent' THEN 2 WHEN 'failed' THEN 1 ELSE 0 END) THEN :readAt ELSE readAt END WHERE id = :messageId AND (deleted IS NULL OR deleted = 0) AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me')")
    int updateGroupReceipts(String messageId, String status, Long deliveredAt, Long readAt,
                            String deliveredJson, String readJson);

    @WorkerThread

    /**
     * v985: persists reel-share fields resolved from Firebase at bind time. Only fills columns that are
     * still empty, so it never overwrites sender-embedded data. No-op if the row doesn't exist.
     */
    @Query("UPDATE messages SET "
            + "reelShareThumb = CASE WHEN reelShareThumb IS NULL OR reelShareThumb = '' THEN :thumb ELSE reelShareThumb END, "
            + "reelShareOwnerPhoto = CASE WHEN reelShareOwnerPhoto IS NULL OR reelShareOwnerPhoto = '' THEN :ownerPhoto ELSE reelShareOwnerPhoto END, "
            + "reelShareUsername = CASE WHEN reelShareUsername IS NULL OR reelShareUsername = '' THEN :username ELSE reelShareUsername END, "
            + "reelShareCaption = CASE WHEN reelShareCaption IS NULL OR reelShareCaption = '' THEN :caption ELSE reelShareCaption END "
            + "WHERE id = :messageId")
    void updateReelShareResolved(String messageId, String thumb, String ownerPhoto, String username, String caption);

    // ── Feature 13: View Once ─────────────────────────────────────────────

    /** Update view-once state for a single message (e.g., "opened", "deleted"). */
    @Query("UPDATE messages SET viewOnceState = :state WHERE id = :messageId")
    void updateViewOnceState(String messageId, String state);

    /** Update openedAt timestamp (called after receiver opens). */
    @Query("UPDATE messages SET openedAt = :openedAt WHERE id = :messageId")
    void updateOpenedAt(String messageId, long openedAt);

    /** View-once tombstones (opened/expired/revoked => deleted=1) older than cutoff —
     *  used by ChatViewOnceController to purge them from Firebase after the TTL. */
    @WorkerThread
    @Query("SELECT id FROM messages WHERE chatId = :chatId AND viewOnce = 1 AND deleted = 1 " +
           "AND timestamp < :cutoff ORDER BY timestamp ASC LIMIT :limit")
    List<String> getViewOnceTombstoneIdsOlderThan(String chatId, long cutoff, int limit);

    @WorkerThread
    @Query("SELECT * FROM messages WHERE ((text IS NOT NULL AND text != '') OR mediaUrl IS NOT NULL OR voiceUrl IS NOT NULL OR mediaItemsJson IS NOT NULL) " +
            "AND (deleted IS NULL OR deleted = 0) AND (viewOnce IS NULL OR viewOnce = 0) " +
            "AND (expiresAt IS NULL OR expiresAt = 0) " +
            "AND (status IS NULL OR status NOT IN ('pending','uploading','failed')) " +
            "AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me') AND id > :afterId ORDER BY id LIMIT :limit")
    List<MessageEntity> getTextMessagesForBackup(String afterId, int limit);

    @WorkerThread
    @Query("SELECT COUNT(*) FROM messages WHERE ((text IS NOT NULL AND text != '') OR mediaUrl IS NOT NULL OR voiceUrl IS NOT NULL OR mediaItemsJson IS NOT NULL) " +
            "AND (deleted IS NULL OR deleted = 0) AND (viewOnce IS NULL OR viewOnce = 0) " +
            "AND (expiresAt IS NULL OR expiresAt = 0) " +
            "AND (status IS NULL OR status NOT IN ('pending','uploading','failed')) " +
            "AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me')")
    int countMessagesForBackup();

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertMessages(List<MessageEntity> messages);

    /**
     * Merge server data without allowing a stale Firebase replay to resurrect
     * a locally deleted row, roll back a newer edit, or move a read/delivered
     * tick backwards. This is the conflict boundary used by every buffered
     * realtime write and by delta sync.
     *
     * The conflict resolution still happens per row, but the final writes are
     * sent to Room as one bulk insert. That keeps the merge semantics intact
     * while avoiding one generated INSERT statement per Firebase callback.
     */
    @WorkerThread
    @Transaction
    default void mergeIncomingMessages(List<MessageEntity> messages) {
        if (messages == null) return;
        java.util.ArrayList<MessageEntity> resolved = new java.util.ArrayList<>(messages.size());
        java.util.HashSet<String> incomingIds = new java.util.HashSet<>(messages.size());
        for (MessageEntity incoming : messages) {
            if (incoming != null && incoming.id != null) {
                incomingIds.add(incoming.id);
            }
        }
        java.util.HashMap<String, MessageEntity> localById =
                new java.util.HashMap<>(Math.max(4, incomingIds.size() * 2));
        if (!incomingIds.isEmpty()) {
            for (MessageEntity local : getMessagesByIds(
                    new java.util.ArrayList<>(incomingIds))) {
                if (local != null && local.id != null) {
                    localById.put(local.id, local);
                }
            }
        }
        for (MessageEntity incoming : messages) {
            if (incoming == null || incoming.id == null) continue;
            MessageEntity merged = MessageMergePolicy.merge(localById.get(incoming.id), incoming);
            if (merged == null) continue;   // e.g. local delete-for-me tombstone wins
            resolved.add(merged);
        }
        if (!resolved.isEmpty()) {
            insertMessages(resolved);
        }
    }

    static int statusRank(String status) {
        return MessageMergePolicy.statusRank(status);
    }

    @WorkerThread
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertMessage(MessageEntity message);

    @WorkerThread
    @Update
    void updateMessage(MessageEntity message);

    @WorkerThread
    @Query("UPDATE messages SET deleted = 1, text = '', mediaUrl = NULL, thumbnailUrl = NULL, fileName = NULL, caption = NULL, thumbInlineData = NULL, blurHash = NULL, mediaItemsJson = NULL, reactionsJson = NULL, editHistoryJson = NULL, voiceUrl = NULL, voiceKeyEnc = NULL, mediaKeyEnc = NULL, replyToText = NULL, replyToMediaUrl = NULL, replyToThumbBase64 = NULL, viewOnceState = 'deleted' WHERE id = :messageId AND (deleted IS NULL OR deleted = 0)")
    void softDelete(String messageId);

    /** View-once expiry/revoke: same wipe but keeps the real state ('expired'/'revoked') so the
     *  card label stays right. No-op (and no Room invalidation) if already deleted. */
    @WorkerThread
    @Query("UPDATE messages SET deleted = 1, text = '', mediaUrl = NULL, thumbnailUrl = NULL, fileName = NULL, caption = NULL, thumbInlineData = NULL, blurHash = NULL, mediaItemsJson = NULL, reactionsJson = NULL, editHistoryJson = NULL, voiceUrl = NULL, voiceKeyEnc = NULL, mediaKeyEnc = NULL, replyToText = NULL, replyToMediaUrl = NULL, replyToThumbBase64 = NULL, viewOnceState = :state WHERE id = :messageId AND (deleted IS NULL OR deleted = 0)")
    void softDeleteViewOnce(String messageId, String state);

    /**
     * PERF FIX (chat-open jump/flicker): bulk soft-delete for messages
     * removed from Firebase while they were buffered in a write-coalescing
     * window — see ChatActivity/GroupChatActivity#flushPendingRoomWrites().
     * One UPDATE for N ids = one PagingSource invalidation, not N.
     */
    @WorkerThread
    @Query("UPDATE messages SET deleted = 1, text = '', mediaUrl = NULL, thumbnailUrl = NULL, fileName = NULL, caption = NULL, thumbInlineData = NULL, blurHash = NULL, mediaItemsJson = NULL, reactionsJson = NULL, editHistoryJson = NULL, voiceUrl = NULL, voiceKeyEnc = NULL, mediaKeyEnc = NULL, replyToText = NULL, replyToMediaUrl = NULL, replyToThumbBase64 = NULL, viewOnceState = 'deleted' WHERE id IN (:ids) AND (deleted IS NULL OR deleted = 0)")
    void softDeleteAll(List<String> ids);

    /**
     * v977 DELETE FOR ME. The message must simply DISAPPEAR from this user's chat (no "You deleted this message"
     * tombstone - that look is delete-for-EVERYONE only). The row is kept as a hidden marker
     * (viewOnceState = 'hidden_me', deleted = 1, content wiped) so a Firebase replay / delta sync can never
     * resurrect it (MessageMergePolicy ignores replays for hidden rows), while every message-list query above
     * excludes it - it is never loaded, mapped, bound or drawn. Also applies to a row that is already a
     * delete-for-everyone tombstone (user removes the "This message was deleted" bubble from their view).
     */
    @WorkerThread
    @Query("UPDATE messages SET deleted = 1, text = '', mediaUrl = NULL, thumbnailUrl = NULL, fileName = NULL, caption = NULL, thumbInlineData = NULL, blurHash = NULL, mediaItemsJson = NULL, reactionsJson = NULL, editHistoryJson = NULL, voiceUrl = NULL, voiceKeyEnc = NULL, mediaKeyEnc = NULL, replyToText = NULL, replyToMediaUrl = NULL, replyToThumbBase64 = NULL, starred = 0, pinned = 0, viewOnceState = 'hidden_me' WHERE id = :messageId AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me')")
    void hideForMe(String messageId);

    /** Bulk delete-for-me: ONE UPDATE = ONE Paging invalidation. */
    @WorkerThread
    @Query("UPDATE messages SET deleted = 1, text = '', mediaUrl = NULL, thumbnailUrl = NULL, fileName = NULL, caption = NULL, thumbInlineData = NULL, blurHash = NULL, mediaItemsJson = NULL, reactionsJson = NULL, editHistoryJson = NULL, voiceUrl = NULL, voiceKeyEnc = NULL, mediaKeyEnc = NULL, replyToText = NULL, replyToMediaUrl = NULL, replyToThumbBase64 = NULL, starred = 0, pinned = 0, viewOnceState = 'hidden_me' WHERE id IN (:ids) AND (viewOnceState IS NULL OR viewOnceState != 'hidden_me')")
    void hideForMeAll(List<String> ids);

    /** Ids this user deleted-for-me in a chat (primes LastMessagesCache's resurrection guard). */
    @WorkerThread
    @Query("SELECT id FROM messages WHERE chatId = :chatId AND viewOnceState = 'hidden_me'")
    List<String> getHiddenMessageIds(String chatId);

    @WorkerThread
    @Query("UPDATE messages SET status = :status WHERE id = :messageId")
    void updateStatus(String messageId, String status);

    /**
     * PERF FIX (chat-open jump/flicker): bulk "mark read" for messages
     * buffered during the write-coalescing window, instead of one
     * UPDATE per message (which was triggering one PagingSource
     * invalidation — and therefore one extra RecyclerView re-render —
     * per historical message on every chat open).
     */
    @WorkerThread
    @Query("UPDATE messages SET status = 'read' WHERE id IN (:ids) AND (status IS NULL OR status != 'read')")
    void markReadBulk(List<String> ids);

    /**
     * PERF FIX (chat-open jump/flicker): applies a whole burst of buffered
     * Firebase events — new/changed messages, removed messages, and
     * read-receipt updates — inside a SINGLE Room transaction.
     *
     * Why this matters: previously every individual Firebase onChildAdded()
     * fired its own insertMessage() + updateStatus() call. When a chat was
     * opened, Firebase replays the last N messages as N separate
     * onChildAdded() events in a tight burst; each one was its own Room
     * write, each write fired its own PagingSource invalidation, and each
     * invalidation drove its own submitData() → diff → layout pass. The
     * user saw this as the chat screen "jumping" up/down repeatedly while
     * messages popped in one at a time, plus a multi-second delay before
     * the list settled.
     *
     * Fix: ChatActivity/GroupChatActivity now buffer incoming Firebase
     * events for a short debounce window and call this method ONCE with
     * everything that arrived in that window. One transaction → Room's
     * InvalidationTracker fires once → Paging3 re-queries once →
     * PagingDataAdapter does exactly one diff + one single-pass render.
     */
    @WorkerThread
    @Transaction
    default void applyBufferedChanges(List<MessageEntity> upserts, List<String> removedIds, List<String> readIds) {
        if (upserts != null && !upserts.isEmpty()) mergeIncomingMessages(upserts);
        if (removedIds != null && !removedIds.isEmpty()) softDeleteAll(removedIds);
        if (readIds != null && !readIds.isEmpty()) markReadBulk(readIds);
    }

    @WorkerThread
    @Query("UPDATE messages SET starred = :starred WHERE id = :messageId")
    void updateStarred(String messageId, boolean starred);

    /** Edit message text — marks as edited with a timestamp. */
    @WorkerThread
    @Query("UPDATE messages SET text = :newText, edited = 1, editedAt = :editedAt WHERE id = :messageId")
    void updateText(String messageId, String newText, long editedAt);

    /**
     * WHATSAPP-LEVEL SELF-HEAL: finds messages from a specific sender in a
     * specific chat whose text is still stuck on a decrypt-failure marker —
     * either 1:1's {@code E2EEncryptionManager.DECRYPT_FAILED_MARKER} or
     * group's {@code GroupE2EManager.WAITING_FOR_KEY_MARKER} — so they can be
     * re-fetched and retried the moment that sender's session/key heals,
     * instead of the marker staying stuck on them forever.
     */
    @WorkerThread
    @Query("SELECT id FROM messages WHERE chatId = :chatId AND senderId = :senderId AND text = :marker ORDER BY timestamp ASC")
    List<String> getStuckMessageIdsFrom(String chatId, String senderId, String marker);

    /** Latest 50 stuck rows, oldest first (1:1 retry: only recent ones can still open). */
    @WorkerThread
    @Query("SELECT id FROM (SELECT id, timestamp FROM messages WHERE chatId = :chatId AND senderId = :senderId "
            + "AND text = :marker ORDER BY timestamp DESC LIMIT 50) ORDER BY timestamp ASC")
    List<String> getRecentStuckMessageIdsFrom(String chatId, String senderId, String marker);

    @WorkerThread
    @Query("SELECT DISTINCT senderId FROM messages WHERE chatId = :chatId AND text = :marker AND senderId IS NOT NULL")
    List<String> getStuckSenderIds(String chatId, String marker);

    @WorkerThread
    @Query("SELECT chatId FROM messages WHERE isGroup = 1 AND chatId IS NOT NULL GROUP BY chatId ORDER BY MAX(timestamp) DESC LIMIT :limit")
    List<String> getRecentGroupIds(int limit);

    /**
     * Same as {@link #updateText} but does NOT touch edited/editedAt — used
     * by the decrypt self-heal path. Re-decrypting a message that was always
     * this text underneath is not a user edit, so it shouldn't grow an
     * "edited" label.
     */
    @WorkerThread
    @Query("UPDATE messages SET text = :newText WHERE id = :messageId")
    void updateTextSilently(String messageId, String newText);

    /** v1683: placeholder rows from before we joined a group; they can never be decrypted. */
    @WorkerThread
    @Query("SELECT id FROM messages WHERE chatId = :chatId AND timestamp < :before AND text IN (:markers)")
    List<String> getMarkerIdsBefore(String chatId, long before, List<String> markers);

    @WorkerThread
    @Query("DELETE FROM messages WHERE id IN (:ids)")
    void deleteByIdList(List<String> ids);

    /** Edit message text AND append the pre-edit version to the history
     *  JSON blob in one write — used by MessageEditHistoryController so a
     *  message edited more than once keeps every prior version.
     *  <p>
     *  Conditional on purpose: the row is only touched when it does not already
     *  carry this edit (or a newer one). If the Firebase echo's upsert landed
     *  first, this UPDATE matches 0 rows, so SQLite fires no trigger and Room
     *  issues NO second table invalidation / Paging re-query / diff. It also
     *  keeps a stale local write from overwriting a newer edit. */
    @WorkerThread
    @Query("UPDATE messages SET text = :newText, edited = 1, editedAt = :editedAt, editHistoryJson = :editHistoryJson WHERE id = :messageId AND (editedAt IS NULL OR editedAt < :editedAt)")
    void updateTextWithHistory(String messageId, String newText, long editedAt, String editHistoryJson);

    /** Fetch just the history JSON blob — used to append the next version
     *  without needing the whole MessageEntity. */
    @WorkerThread
    @Query("SELECT editHistoryJson FROM messages WHERE id = :messageId")
    String getEditHistoryJson(String messageId);

    /** Poll: update the votes JSON blob for a poll message. */
    @WorkerThread
    @Query("UPDATE messages SET pollVotesJson = :votesJson WHERE id = :messageId")
    void updatePollVotes(String messageId, String votesJson);

    /** Poll: mark a poll as closed (no further votes accepted). */
    @WorkerThread
    @Query("UPDATE messages SET pollClosed = :closed WHERE id = :messageId")
    void updatePollClosed(String messageId, boolean closed);

    /** Reactions: overwrite the reactions JSON blob for a message — see
     *  ReactionJsonUtil / ChatReactionController. */
    @WorkerThread
    @Query("UPDATE messages SET reactionsJson = :reactionsJson WHERE id = :messageId")
    void updateReactions(String messageId, String reactionsJson);

    /** Fetch just the reactions JSON blob — used to read-modify-write a
     *  single uid's reaction without needing the whole MessageEntity. */
    @WorkerThread
    @Query("SELECT reactionsJson FROM messages WHERE id = :messageId")
    String getReactionsJson(String messageId);

    // ─────────────────────────────────────────────────────────────
    // PRUNING / CLEANUP
    // ─────────────────────────────────────────────────────────────

    /** Disappearing messages — delete all messages whose expiresAt has passed. */
    @WorkerThread
    @Query("DELETE FROM messages WHERE expiresAt IS NOT NULL AND expiresAt > 0 AND expiresAt <= :nowMs")
    int deleteExpiredMessages(long nowMs);

    /** Prune old messages — keep last N per chat. Storage management. */
    @WorkerThread
    @Query("DELETE FROM messages WHERE chatId = :chatId AND timestamp < " +
           "(SELECT timestamp FROM messages WHERE chatId = :chatId " +
           "ORDER BY timestamp DESC LIMIT 1 OFFSET :keepCount) " +
           // never prune what the user would lose for good: starred messages and anything not yet delivered
           "AND (starred IS NULL OR starred != 1) " +
           "AND (status IS NULL OR status NOT IN ('pending','uploading','failed'))")
    void pruneOldMessages(String chatId, int keepCount);

    /** Oldest message still held locally for a chat (null when empty) — recorded as the prune boundary. */
    @WorkerThread
    @Query("SELECT MIN(timestamp) FROM messages WHERE chatId = :chatId")
    Long getOldestTimestamp(String chatId);

    /** Auto-delete: delete all messages older than cutoffTimestamp (across all chats). */
    @WorkerThread
    @Query("DELETE FROM messages WHERE timestamp < :cutoffTimestamp AND deleted != 1")
    int deleteMessagesOlderThan(long cutoffTimestamp);

    @WorkerThread
    @Query("DELETE FROM messages WHERE chatId = :chatId")
    void deleteAllForChat(String chatId);

    // ─────────────────────────────────────────────────────────────
    // STATS (used by CacheStatsActivity)
    // ─────────────────────────────────────────────────────────────

    @WorkerThread
    @Query("SELECT COUNT(*) FROM messages WHERE chatId = :chatId")
    int getMessageCount(String chatId);

    @WorkerThread
    @Query("SELECT COUNT(*) FROM messages")
    long getTotalMessageCount();

    @WorkerThread
    @Query("DELETE FROM messages")
    void deleteAll();

    // ── Upload-state helpers ──────────────────────────────────────────────

    /**
     * Feature 7 (failed-state persistence): returns all messages in this
     * chat that are still marked "uploading" — i.e. an upload was in
     * progress when the app was killed. Call on chat open/resume and flip
     * them to "failed" so the user can see the tap-to-retry affordance.
     */
    @WorkerThread
    @Query("SELECT * FROM messages WHERE chatId = :chatId AND status = 'uploading'")
    List<MessageEntity> getUploadingMessages(String chatId);

    /**
     * Feature 4 (video thumbnail): set thumbnailUrl on an already-inserted
     * local-pending row after the first-frame extraction completes in the
     * background. Lets the video bubble show a real preview frame immediately
     * without waiting for the full upload to finish.
     */
    @WorkerThread
    @Query("UPDATE messages SET blurHash = :hash WHERE id = :messageId")
    void updateBlurHash(String messageId, String hash);

    @WorkerThread
    @Query("UPDATE messages SET thumbnailUrl = :url WHERE id = :messageId")
    void updateThumbnailUrl(String messageId, String url);

    /** v874: set real media dimensions (+ precomputed ratio) on an already-inserted pending row,
     *  e.g. a retried video whose bubble was inserted before dimensions were known. */
    @WorkerThread
    @Query("UPDATE messages SET mediaWidth = :w, mediaHeight = :h, mediaAspectRatio = :ratio WHERE id = :messageId")
    void updateMediaDimensions(String messageId, int w, int h, float ratio);

    /**
     * Feature 8 (group bubble): atomic in-place update of the mediaItemsJson
     * column so a live multi_media bubble reflects newly-uploaded URLs without
     * a full row replace (which would re-trigger the pager's diff unnecessarily
     * for fields that didn't change).
     */
    @WorkerThread
    @Query("UPDATE messages SET mediaItemsJson = :json WHERE id = :messageId")
    void updateMediaItemsJson(String messageId, String json);
}
