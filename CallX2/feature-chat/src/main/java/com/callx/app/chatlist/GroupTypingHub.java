package com.callx.app.chatlist;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * v1004: ref-counted, lingering group-typing listeners for the chat list.
 *
 * Before: every bound group row attached its OWN Firebase listener and removed it on recycle, so a fling
 * (rows recycling constantly) sent a listen/unlisten pair to the server per row, and the same group bound in two
 * VHs doubled the listeners. Now one listener per group is shared by all rows showing it, and when the last row
 * lets go the listener stays alive for {@link #LINGER_MS} (bounded) so scrolling back and forth costs nothing,
 * and a re-attached row gets the last known typing state immediately.
 *
 * Main thread only (bind / recycle / Firebase callbacks are all main-thread).
 */
final class GroupTypingHub {

    interface Sink { void onTyping(@NonNull DataSnapshot snap); }
    private interface RefFactory { DatabaseReference of(String groupId); }   // java.util.function needs API 24; minSdk is 23

    private static final long LINGER_MS = 20_000L;
    /** Max listeners kept alive with no row attached; beyond this a released listener is removed immediately. */
    private static final int MAX_LINGERING = 16;

    private static final GroupTypingHub INSTANCE = new GroupTypingHub();
    static GroupTypingHub get() { return INSTANCE; }
    /** Same sharing / linger rules for the recording + reaction node. */
    private static final GroupTypingHub ACTIVITY = new GroupTypingHub(ListActivity::groupRef);
    static GroupTypingHub activity() { return ACTIVITY; }

    private final RefFactory refs;

    private static final class Entry {
        final DatabaseReference ref;
        ValueEventListener listener;
        DataSnapshot last;
        final ArrayList<Sink> sinks = new ArrayList<>(2);
        Runnable removeTask;
        Entry(DatabaseReference ref) { this.ref = ref; }
    }

    private final HashMap<String, Entry> entries = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private int lingering;

    private GroupTypingHub() { this(FirebaseUtils::getGroupTypingRef); }
    private GroupTypingHub(RefFactory refs) { this.refs = refs; }

    void subscribe(@NonNull String groupId, @NonNull Sink sink) {
        Entry e = entries.get(groupId);
        if (e == null) {
            e = new Entry(refs.of(groupId));
            entries.put(groupId, e);
            attach(e);
        } else if (e.removeTask != null) {          // revived while lingering: keep the live listener
            main.removeCallbacks(e.removeTask);
            e.removeTask = null;
            lingering--;
        }
        if (!e.sinks.contains(sink)) e.sinks.add(sink);
        if (e.last != null) sink.onTyping(e.last);  // current state right away, no wait for the next event
    }

    void unsubscribe(@NonNull String groupId, @NonNull Sink sink) {
        final Entry e = entries.get(groupId);
        if (e == null) return;
        e.sinks.remove(sink);
        if (!e.sinks.isEmpty() || e.removeTask != null) return;
        if (lingering >= MAX_LINGERING) { remove(groupId, e); return; }
        lingering++;
        e.removeTask = () -> {
            e.removeTask = null;
            lingering--;
            if (e.sinks.isEmpty()) remove(groupId, e);
        };
        main.postDelayed(e.removeTask, LINGER_MS);
    }

    private void attach(final Entry e) {
        e.listener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                e.last = snap;
                if (e.sinks.isEmpty()) return;
                for (Sink s : new ArrayList<>(e.sinks)) s.onTyping(snap);
            }
            @Override public void onCancelled(@NonNull DatabaseError error) { }
        };
        e.ref.addValueEventListener(e.listener);
    }

    private void remove(String groupId, Entry e) {
        if (e.listener != null) e.ref.removeEventListener(e.listener);
        e.listener = null;
        if (entries.get(groupId) == e) entries.remove(groupId);
    }
}
