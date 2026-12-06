package com.callx.app.utils;

import androidx.annotation.NonNull;

import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ValueEventListener;

/** Firebase server time (device clock + .info/serverTimeOffset). Lets receivers judge whether a ServerValue.TIMESTAMP event is fresh. */
public final class ServerClock {
    private ServerClock() {}
    private static volatile long offsetMs;
    private static volatile boolean ready;
    private static boolean started;

    public static synchronized void start() {
        if (started) return;
        started = true;
        try {
            FirebaseUtils.db().getReference(".info/serverTimeOffset").addValueEventListener(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot s) {
                    Long o = s.getValue(Long.class);
                    if (o != null) { offsetMs = o; ready = true; }
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {}
            });
        } catch (Exception e) { started = false; }
    }

    public static boolean isReady() { return ready; }
    public static long now() { return System.currentTimeMillis() + offsetMs; }
}
