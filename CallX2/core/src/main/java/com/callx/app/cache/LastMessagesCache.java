package com.callx.app.cache;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.models.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory "last messages" cache — one small list (≤20) of the most recent
 * messages per chat, kept purely so a chat screen can render INSTANTLY on
 * reopen, before Room/Paging/Firebase have done anything.
 *
 * This is NOT a source of truth. Room DB + Firebase remain the only sources
 * of truth — this cache is read once on ChatActivity.onCreate() for the
 * very first frame, then the real Paging3 + Room + Firebase pipeline takes
 * over and this cache is only kept warm in the background for next time.
 *
 * Thread-safety: every method is synchronized. Lists handed out by get()
 * are defensive copies — callers can't mutate cache state by accident.
 *
 * Two-level LRU:
 *   - Outer: which CHATS stay in memory at all (MAX_CHATS, evicts oldest
 *     touched chat once exceeded — access-order LinkedHashMap).
 *   - Inner: how many MESSAGES per chat (MAX_PER_CHAT, oldest trimmed off
 *     the front since the list is kept oldest→newest, matching Room's
 *     ASC order / Paging3's order — see MessageDao).
 */
public final class LastMessagesCache {

    private static final int MAX_CHATS     = 25; // LRU ceiling across chats
    private static final int MAX_PER_CHAT  = 20; // messages kept per chat

    private static volatile LastMessagesCache sInstance;

    public static LastMessagesCache getInstance() {
        if (sInstance == null) {
            synchronized (LastMessagesCache.class) {
                if (sInstance == null) sInstance = new LastMessagesCache();
            }
        }
        return sInstance;
    }

    // accessOrder=true → LRU; removeEldestEntry evicts the least-recently-touched chat
    /** When each chat's warm list was last known to match the server/Room (epoch ms; absent/0 = unknown). */
    private final Map<String, Long> savedAtMs = new java.util.HashMap<>();

    private final LinkedHashMap<String, List<Message>> cache =
            new LinkedHashMap<String, List<Message>>(MAX_CHATS, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<Message>> eldest) {
                    boolean evict = size() > MAX_CHATS;
                    if (evict) savedAtMs.remove(eldest.getKey());
                    return evict;
                }
            };

    /**
     * v977: ids the user deleted-for-me, per chat. Firebase replays a hidden message on every chat open and the
     * flush path upserts every replay into this cache + the disk snapshot - without this guard the warm frame
     * would show it and the first Room generation (which excludes it) would then make it vanish. Tiny sets.
     */
    private final Map<String, java.util.HashSet<String>> hiddenIds = new java.util.HashMap<>();

    /** Hide for me: drop the slot now and refuse any later upsert of the same id. */
    public synchronized void markHidden(@Nullable String chatId, @Nullable java.util.Collection<String> ids) {
        if (chatId == null || ids == null || ids.isEmpty()) return;
        java.util.HashSet<String> set = hiddenIds.get(chatId);
        if (set == null) { set = new java.util.HashSet<>(); hiddenIds.put(chatId, set); }
        set.addAll(ids);
        List<Message> list = cache.get(chatId);
        if (list == null) return;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (set.contains(list.get(i).id)) list.remove(i);
        }
    }

    /** Replaces the chat's hidden-id set with what Room has (call from the same background task that seeds). */
    public synchronized void setHiddenIds(@Nullable String chatId, @Nullable java.util.Collection<String> ids) {
        if (chatId == null) return;
        if (ids == null || ids.isEmpty()) { hiddenIds.remove(chatId); return; }
        hiddenIds.put(chatId, new java.util.HashSet<>(ids));
        markHidden(chatId, ids);
    }

    public synchronized boolean isHidden(@Nullable String chatId, @Nullable String messageId) {
        if (chatId == null || messageId == null) return false;
        java.util.HashSet<String> set = hiddenIds.get(chatId);
        return set != null && set.contains(messageId);
    }

    private LastMessagesCache() {}

    /** True if we have any cached messages for this chat (used for the
     *  warm-render fast path in ChatActivity.onCreate). */
    public synchronized boolean has(@Nullable String chatId) {
        if (chatId == null) return false;
        List<Message> list = cache.get(chatId);
        if (list == null) return false;
        long now = System.currentTimeMillis();
        for (Message m : list) if (!isHiddenFromWarmFrame(m, now)) return true;
        return false;
    }

    /** Defensive-copy snapshot, oldest→newest (same order as Room/Paging). */
    @NonNull
    public synchronized List<Message> get(@Nullable String chatId) {
        if (chatId == null) return new ArrayList<>();
        List<Message> list = cache.get(chatId);
        if (list == null) return new ArrayList<>();
        // Firebase listeners populate this cache before the Room mapper runs.
        // Those objects have `id` filled from the snapshot key, but often do
        // not have Message.messageId populated. PagingData.from() is allowed
        // to render this list directly, and MessagePagingAdapter uses
        // messageId as its stable identity. Normalize here so the warm frame
        // and the first Room generation have exactly the same item identity.
        long now = System.currentTimeMillis();
        List<Message> out = new ArrayList<>(list.size());
        for (Message m : list) {
            if (isHiddenFromWarmFrame(m, now)) continue;   // v976: only expired disappearing msgs; deleted tombstones stay (Paging shows them too)
            normalizeIdentity(m);
            out.add(m);
        }
        return out;
    }

    /**
     * Replaces the whole cached list for a chat — used right after a real
     * Room load (initial page, or post-flush refresh) so the cache always
     * reflects what Room actually has, never a stale/partial picture.
     * Input is trimmed to the last MAX_PER_CHAT entries, kept oldest→newest.
     */
    /**
     * True for rows the chat list must never show in the warm first frame: disappearing messages whose timer
     * already ran out.
     *
     * v976 BUG FIX: this used to hide soft-deleted rows too, on the (wrong) belief that the Paging query excludes
     * them. It does NOT - getMessagesPagingSource() has no deleted filter and MessagePagingAdapter renders a
     * "You deleted this message" tombstone. So every chat open painted the warm frame WITHOUT the tombstone and
     * the first Room generation then INSERTED it mid-list (neighbours animating up/down). The warm frame must
     * contain exactly the rows Room will deliver.
     */
    public static boolean isHiddenFromWarmFrame(@Nullable Message m, long nowMs) {
        if (m == null) return true;
        return m.expiresAt != null && m.expiresAt > 0L && m.expiresAt <= nowMs;
    }

    /**
     * How old this chat's warm list is (ms since it was last confirmed against the server/Room), or
     * Long.MAX_VALUE when unknown (e.g. migrated from the legacy disk format). Lets callers decide how much
     * to trust the first frame (e.g. skip an aggressive "Updating…" state for a seconds-old list).
     */
    public synchronized long getAgeMs(@Nullable String chatId) {
        Long t = chatId == null ? null : savedAtMs.get(chatId);
        if (t == null || t <= 0L) return Long.MAX_VALUE;
        return Math.max(0L, System.currentTimeMillis() - t);
    }

    public synchronized void seed(@Nullable String chatId, @Nullable List<Message> latestAsc) {
        seed(chatId, latestAsc, System.currentTimeMillis());
    }

    /** @param savedAtMs when {@code latestAsc} was last confirmed (0 = unknown), e.g. the disk snapshot's stamp. */
    public synchronized void seed(@Nullable String chatId, @Nullable List<Message> latestAsc, long savedAtMs) {
        if (chatId == null || latestAsc == null) return;
        List<Message> trimmed = new ArrayList<>(latestAsc);
        for (Message m : trimmed) normalizeIdentity(m);
        if (trimmed.size() > MAX_PER_CHAT) {
            trimmed = new ArrayList<>(trimmed.subList(trimmed.size() - MAX_PER_CHAT, trimmed.size()));
        }
        cache.put(chatId, trimmed);
        this.savedAtMs.put(chatId, savedAtMs);
    }

    /**
     * Upserts a single message (new Firebase message, or an edit/status
     * change to an existing one) while keeping order + the size cap intact.
     * No duplicates: matched by Message.id.
     */
    public synchronized void upsert(@Nullable String chatId, @Nullable Message m) {
        if (chatId == null || m == null || m.id == null) return;
        if (isHidden(chatId, m.id)) return;   // v977: deleted-for-me - never re-enter the warm list
        normalizeIdentity(m);
        if (isHiddenFromWarmFrame(m, System.currentTimeMillis())) {
            removeMessage(chatId, m.id);   // expired: drop it instead of keeping a stale visible copy
            return;
        }
        savedAtMs.put(chatId, System.currentTimeMillis());
        List<Message> list = cache.get(chatId);
        if (list == null) {
            list = new ArrayList<>();
            cache.put(chatId, list);
        }
        long ts = m.timestamp != null ? m.timestamp : 0L;
        int existingIdx = -1;
        for (int i = 0; i < list.size(); i++) {
            if (m.id.equals(list.get(i).id)) { existingIdx = i; break; }
        }
        if (existingIdx >= 0) {
            // Edit/status update to a message already in cache — replace in place,
            // order doesn't change (its timestamp shouldn't either).
            list.set(existingIdx, m);
        } else {
            // New message — insert in timestamp order (almost always just append,
            // since new messages arrive newest-last; insertion-sort handles the
            // rare out-of-order delivery case too).
            int insertAt = list.size();
            for (int i = list.size() - 1; i >= 0; i--) {
                long otherTs = list.get(i).timestamp != null ? list.get(i).timestamp : 0L;
                if (otherTs <= ts) break;
                insertAt = i;
            }
            list.add(insertAt, m);
            while (list.size() > MAX_PER_CHAT) {
                list.remove(0); // drop oldest — only the last MAX_PER_CHAT are kept
            }
        }
    }

    /**
     * The Firebase model has two names for the same key for historical
     * reasons. Room's mapper fills both, but an early Firebase/cache path may
     * only fill id. Keep both populated at the cache boundary so a direct
     * cache render never produces null/duplicate Paging identities.
     */
    private static void normalizeIdentity(@Nullable Message m) {
        if (m == null) return;
        if (m.id == null || m.id.isEmpty()) {
            m.id = m.messageId;
        }
        if (m.messageId == null || m.messageId.isEmpty()) {
            m.messageId = m.id;
        }
    }

    /**
     * v976: delete (for me / for everyone) keeps the row's slot in the warm list as a minimal tombstone instead of
     * removing it, so the next chat open's warm frame already contains the "This message was deleted" bubble at the
     * same position Room will put it (no pop-in, no neighbour shift). Fresh object: never mutates a Message the
     * adapter may currently hold.
     */
    public synchronized void markDeleted(@Nullable String chatId, @Nullable String messageId) {
        if (chatId == null || messageId == null) return;
        List<Message> list = cache.get(chatId);
        if (list == null) return;
        for (int i = 0; i < list.size(); i++) {
            Message o = list.get(i);
            if (messageId.equals(o.id)) {
                Message t = new Message();
                t.id = o.id;
                t.messageId = (o.messageId != null && !o.messageId.isEmpty()) ? o.messageId : o.id;
                t.senderId = o.senderId;
                t.senderName = o.senderName;
                t.timestamp = o.timestamp;
                t.status = o.status;
                t.edited = o.edited;
                t.type = o.type;
                t.text = "";
                t.deleted = Boolean.TRUE;
                list.set(i, t);
                return;
            }
        }
    }

    /** Removes a single message (Firebase onChildRemoved / delete-for-everyone). */
    public synchronized void removeMessage(@Nullable String chatId, @Nullable String messageId) {
        if (chatId == null || messageId == null) return;
        List<Message> list = cache.get(chatId);
        if (list == null) return;
        for (int i = 0; i < list.size(); i++) {
            if (messageId.equals(list.get(i).id)) { list.remove(i); break; }
        }
    }

    /** Drops one chat's cached messages entirely (rarely needed — chats are
     *  naturally scoped by key, so normal chat-switching never bleeds data
     *  between chats; this exists for explicit cases like "chat deleted"). */
    public synchronized void evictChat(@Nullable String chatId) {
        if (chatId == null) return;
        cache.remove(chatId);
        savedAtMs.remove(chatId);
    }

    /** Full clear — used on logout and on critical low-memory signals. */
    public synchronized void clear() {
        cache.clear();
        savedAtMs.clear();
        hiddenIds.clear();
    }

    /**
     * Respond to Android's onTrimMemory signals. Moderate: just shrink each
     * chat's list down to a smaller hot-set. Critical: drop everything —
     * Room remains the source of truth so nothing is lost, only the instant-
     * render fast path is temporarily disabled until chats are reopened.
     */
    public synchronized void trimMemory(int level) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            cache.clear();
            savedAtMs.clear();
        } else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            for (List<Message> list : cache.values()) {
                while (list.size() > 5) list.remove(0); // keep just a tiny hot-set per chat
            }
        }
    }
}
