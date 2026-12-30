package com.callx.app.chatlist;

import androidx.annotation.NonNull;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ServerValue;
import com.google.firebase.database.ValueEventListener;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;

/** Writes behind the Chats-list recording / reaction previews. */
public final class ListActivity {

    private ListActivity() { }

    /** groupListActivity/{gid}: recording/{uid} = name, reaction = {by, name, emoji, msgId, at}. */
    static DatabaseReference groupRef(String groupId) {
        return FirebaseUtils.db().getReference("groupListActivity").child(groupId);
    }

    public static void setGroupRecording(String groupId, String uid, String name, boolean recording) {
        if (groupId == null || uid == null) return;
        DatabaseReference ref = groupRef(groupId).child("recording").child(uid);
        if (recording) {
            ref.setValue(name == null || name.isEmpty() ? "Someone" : name);
            ref.onDisconnect().removeValue();
        } else {
            ref.removeValue();
            ref.onDisconnect().cancel();
        }
    }

    public static void setGroupReaction(String groupId, String uid, String name, String emoji,
                                        String msgId, boolean removing) {
        if (groupId == null || uid == null) return;
        if (removing) {
            clearGroupReaction(groupId, java.util.Collections.singletonList(msgId), uid);
            return;
        }
        Map<String, Object> r = new HashMap<>();
        r.put("by", uid);
        r.put("name", name == null || name.isEmpty() ? "Someone" : name);
        r.put("emoji", emoji);
        r.put("msgId", msgId);
        r.put("at", ServerValue.TIMESTAMP);
        groupRef(groupId).child("reaction").setValue(r);
    }

    /** Drops the group preview if it points at one of these messages (and, when given, was made by byUid). */
    public static void clearGroupReaction(String groupId, Collection<String> msgIds, String byUid) {
        if (groupId == null || msgIds == null) return;
        final List<String> ids = new ArrayList<>(msgIds);
        final DatabaseReference ref = groupRef(groupId).child("reaction");
        ref.addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot s) {
                Object id = s.child("msgId").getValue();
                if (id == null || !ids.contains(id.toString())) return;
                if (byUid != null && !byUid.equals(s.child("by").getValue())) return;
                ref.removeValue();
            }
            @Override public void onCancelled(@NonNull DatabaseError e) { }
        });
    }

    /** 1:1: clears the preview if it points at a deleted message. forBoth = delete for everyone. */
    public static void clearReaction(String myUid, String partnerUid, Collection<String> msgIds, boolean forBoth) {
        if (myUid == null || partnerUid == null || partnerUid.isEmpty() || msgIds == null) return;
        final List<String> ids = new ArrayList<>(msgIds);
        final String mine = "contacts/" + myUid + "/" + partnerUid + "/";
        final String theirs = "contacts/" + partnerUid + "/" + myUid + "/";
        FirebaseUtils.db().getReference(mine + "reactionMsgId")
                .addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot s) {
                Object id = s.getValue();
                if (id == null || !ids.contains(id.toString())) return;
                Map<String, Object> multi = new HashMap<>();
                for (String f : new String[]{"reactionPreview", "reactionAt", "reactionMsgId"}) {
                    multi.put(mine + f, null);
                    if (forBoth) multi.put(theirs + f, null);
                }
                FirebaseUtils.db().getReference().updateChildren(multi);
            }
            @Override public void onCancelled(@NonNull DatabaseError e) { }
        });
    }
}
