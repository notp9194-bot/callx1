package com.callx.app.db;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.callx.app.db.dao.MessageDao;
import com.callx.app.models.Message;
import com.callx.app.utils.AppBgExecutor;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v1680: re-reads contact / invite cards whose Room row has no details. The delta sync starts at the
 * newest stored timestamp, so such a row is otherwise never fetched again.
 * v1682: one Room transaction per batch, and each card is requested once per process.
 */
public final class CardRepair {
    /** A slow or missing reply must not hold back the cards that already arrived. */
    private static final long MAX_WAIT_MS = 1500;

    private static final Set<String> REQUESTED =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private CardRepair() {}

    public static void run(Context context, String chatId, DatabaseReference messagesRef) {
        if (chatId == null || messagesRef == null) return;
        final Context app = context.getApplicationContext();
        AppBgExecutor.execute(() -> {
            AppDatabase db = AppDatabase.getInstance(app);
            List<String> ids = new ArrayList<>();
            for (String id : db.messageDao().getIncompleteCardIds(chatId)) {
                if (REQUESTED.add(chatId + '/' + id)) ids.add(id);
            }
            if (ids.isEmpty()) return;
            Batch batch = new Batch(db, ids.size());
            for (String id : ids) {
                messagesRef.child(id).addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(@NonNull DataSnapshot snapshot) {
                        batch.add(id, snapshot.getValue(Message.class));
                    }
                    @Override public void onCancelled(@NonNull DatabaseError error) {
                        REQUESTED.remove(chatId + '/' + id); // failed read: allow a retry
                        batch.add(id, null);
                    }
                });
            }
        });
    }

    /** Collects replies; all state is touched on the main thread only. */
    private static final class Batch implements Runnable {
        private final AppDatabase db;
        private final Handler main = new Handler(Looper.getMainLooper());
        private List<Object[]> rows = new ArrayList<>();
        private int remaining;

        Batch(AppDatabase db, int count) {
            this.db = db;
            this.remaining = count;
        }

        void add(String id, Message m) {
            main.post(() -> {
                remaining--;
                if (m != null && m.contactName != null && !m.contactName.isEmpty()) {
                    rows.add(new Object[]{id, m});
                    if (rows.size() == 1 && remaining > 0) main.postDelayed(this, MAX_WAIT_MS);
                }
                if (remaining == 0) {
                    main.removeCallbacks(this);
                    run();
                }
            });
        }

        @Override public void run() {
            if (rows.isEmpty()) return;
            final List<Object[]> out = rows;
            rows = new ArrayList<>();
            AppBgExecutor.execute(() -> db.runInTransaction(() -> {
                MessageDao dao = db.messageDao();
                for (Object[] row : out) {
                    Message m = (Message) row[1];
                    dao.fillCardFields((String) row[0], m.contactName, m.contactPhone,
                            m.contactPhone2, m.contactPhotoUrl);
                }
            }));
        }
    }
}
