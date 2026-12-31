package com.callx.app.activities;

import android.content.Context;
import android.content.Intent;

import com.callx.app.db.entity.MessageEntity;
import com.callx.app.models.Group;
import com.callx.app.models.Message;
import com.callx.app.models.User;
import com.callx.app.sync.OfflineOutbox;
import com.callx.app.utils.ChatPrivacyManager;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.ForwardMeta;
import com.callx.app.utils.InviteShare;
import com.callx.app.utils.MessageEntityMapper;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.database.DataSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * v1711: contact / channel / group cards forwarded to 2+ chats are queued from the picker, no chat screen is
 * opened. Cards are not E2E (same as the chat screen), so no session is needed. All rows go in one Room
 * transaction; OutboxSyncWorker writes, updates the chat rows and pushes.
 */
final class HeadlessCardForward {
    private HeadlessCardForward() {}

    private static final long TTL_MS = 60_000;
    private static final Map<String, Blocks> CHECKS = new ConcurrentHashMap<>();

    private static final class Blocks {
        final long at = android.os.SystemClock.elapsedRealtime();
        final List<Task<DataSnapshot>> reads = new ArrayList<>(2);
    }

    /** Targets this path could not send to. {@code retryInChat*} go through the chat screens as before. */
    static final class Result {
        final List<User> retryInChatUsers = new ArrayList<>();
        final List<Group> retryInChatGroups = new ArrayList<>();
        int sent, refused;
    }

    /** Block reads for one contact, started on selection and reused on Send. */
    static Blocks prefetch(String uid) {
        final String me = FirebaseUtils.getCurrentUid();
        final String key = me + "|" + uid;
        Blocks b = CHECKS.get(key);
        if (b != null && android.os.SystemClock.elapsedRealtime() - b.at < TTL_MS) return b;
        b = new Blocks();
        b.reads.add(FirebaseUtils.getBlocksRef(me).child(uid).get());
        b.reads.add(FirebaseUtils.db().getReference("permaBlocked").child(me).child(uid).get());
        CHECKS.put(key, b);
        return b;
    }

    /** Blocking; background thread. {@code src} is the forward intent the picker was opened with. */
    static Result send(Context app, Intent src, List<User> users, List<Group> groups) {
        final Result out = new Result();
        final String me = FirebaseUtils.getCurrentUid();
        final long now = System.currentTimeMillis();
        for (User u : users) prefetch(u.uid);                       // every read in flight before the first wait
        for (Group g : groups) HeadlessShare.prefetchGroup(g.id);

        final List<MessageEntity> rows = new ArrayList<>();
        final long deadline = android.os.SystemClock.elapsedRealtime() + 4000;
        for (User u : users) {
            final Boolean blocked = blocked(u.uid, deadline);
            if (blocked == null) out.retryInChatUsers.add(u);
            else if (blocked) out.refused++;
            else if (add(app, src, rows, me, FirebaseUtils.getChatId(me, u.uid), u.name, false, now)) out.sent++;
            else out.retryInChatUsers.add(u);
        }
        for (Group g : groups) {
            final Boolean may = HeadlessShare.mayPost(app, g.id, now,
                    Math.max(1, deadline - android.os.SystemClock.elapsedRealtime()));   // one budget for all
            if (may != null && !may) out.refused++;
            else if (may != null && add(app, src, rows, me, g.id, g.name, true, now)) out.sent++;
            else out.retryInChatGroups.add(g);
        }
        if (!rows.isEmpty()) OfflineOutbox.enqueueSharedSends(app, rows);
        return out;
    }

    private static Boolean blocked(String uid, long deadline) {
        final Blocks b = prefetch(uid);
        try {
            Tasks.await(Tasks.whenAll(b.reads),
                    Math.max(1, deadline - android.os.SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
            for (Task<DataSnapshot> t : b.reads) {
                if (Boolean.TRUE.equals(t.getResult().getValue(Boolean.class))) return true;
            }
            return false;
        } catch (Exception e) {
            CHECKS.remove(FirebaseUtils.getCurrentUid() + "|" + uid);
            return null;
        }
    }

    /** One row per card for one chat; false = nothing added. */
    private static boolean add(Context app, Intent src, List<MessageEntity> rows, String me, String chatId,
                               String chatName, boolean group, long now) {
        final ArrayList<String> texts = src.getStringArrayListExtra("forwardTexts");
        final ArrayList<String> types = src.getStringArrayListExtra("forwardTypes");
        final ArrayList<String> metas = src.getStringArrayListExtra("forwardItemMetaList");
        final boolean multi = texts != null && !texts.isEmpty();
        final long disappear = new ChatPrivacyManager(app, chatId, group).getDisappearingMs();
        final List<MessageEntity> mine = new ArrayList<>();
        for (int i = 0, n = multi ? texts.size() : 1; i < n; i++) {
            final String id = group ? FirebaseUtils.getGroupMessagesRef(chatId).push().getKey()
                    : FirebaseUtils.getMessagesRef(chatId).push().getKey();
            if (id == null) return false;
            final Message m = new Message();
            m.id = id;
            m.messageId = id;
            m.senderId = me;
            m.senderName = FirebaseUtils.getCurrentName();
            m.timestamp = now + i;
            m.status = "pending";
            if (multi) {
                m.forwardedFrom = chatName;   // same label the chat-screen path writes
                ForwardMeta.applyCard(m, types.get(i), texts.get(i),
                        metas != null && i < metas.size() ? metas.get(i) : "");
            } else {
                InviteShare.apply(m, src);
            }
            if (disappear > 0) m.expiresAt = m.timestamp + disappear;
            final MessageEntity e = MessageEntityMapper.fromModel(m, chatId);
            e.status = "pending";
            e.isGroup = group;
            mine.add(e);
        }
        rows.addAll(mine);
        return true;
    }
}
