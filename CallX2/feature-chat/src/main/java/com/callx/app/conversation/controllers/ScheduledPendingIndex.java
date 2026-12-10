package com.callx.app.conversation.controllers;

import com.callx.app.db.dao.ScheduledMessageDao;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v1370: process-wide, in-memory set of chat/group ids that have a pending scheduled send for the
 * signed-in user. Loaded with ONE tiny query the first time any chat opens in a process; after that,
 * opening a chat answers "anything scheduled here?" from memory — zero DB access on the open path
 * (the open path shares the SQLCipher DB with the first message page load).
 *
 * Kept current by the controllers (schedule / cancel) and ChatScheduledMessageWorker (fire).
 */
public final class ScheduledPendingIndex {

    private static final Set<String> CHATS = ConcurrentHashMap.newKeySet();
    private static volatile String loadedUid;

    private ScheduledPendingIndex() {}

    public static boolean isLoadedFor(String uid) {
        return uid != null && uid.equals(loadedUid);
    }

    public static String loadedUid() {
        return loadedUid;
    }

    public static boolean has(String chatId) {
        return chatId != null && CHATS.contains(chatId);
    }

    public static synchronized void put(String chatId, boolean pending) {
        if (chatId == null) return;
        if (pending) CHATS.add(chatId); else CHATS.remove(chatId);
    }

    /** IO thread. One DISTINCT query over a tiny table; replaces the set for this user. */
    public static synchronized void load(ScheduledMessageDao dao, String uid) {
        List<String> ids = dao.getPendingChatIds(uid);
        Set<String> fresh = new HashSet<>(ids);
        CHATS.retainAll(fresh);
        CHATS.addAll(fresh);
        loadedUid = uid;
    }
}
