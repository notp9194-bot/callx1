package com.callx.app.utils;

import java.util.HashMap;
import java.util.Map;

/** Clock / failed state on MY 1:1 chat-list row for background sends. Never touches the partner's row. */
public final class ShareRowState {
    public static final String PENDING = "pending";
    public static final String FAILED = "failed";

    private ShareRowState() {}

    public static void pending(String me, String partner, String preview, String type, long at) {
        final Map<String, Object> row = new HashMap<>();
        row.put("lastMessage", preview);
        row.put("lastMessageAt", at);
        row.put("lastMessageType", type);
        row.put("lastMessageSenderUid", me);
        row.put("lastMessageStatus", PENDING);
        row.put("lastMessageId", "");
        FirebaseUtils.getContactsRef(me).child(partner).updateChildren(row);
    }

    public static void failed(String me, String partner) {
        final com.google.firebase.database.DatabaseReference status =
                FirebaseUtils.getContactsRef(me).child(partner).child("lastMessageStatus");
        status.get().addOnSuccessListener(s -> {
            if (PENDING.equals(s.getValue(String.class))) status.setValue(FAILED);
        });
    }
}
