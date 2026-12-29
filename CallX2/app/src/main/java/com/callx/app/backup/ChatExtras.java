package com.callx.app.backup;

import android.content.Context;
import android.content.SharedPreferences;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.dao.ChatFolderDao;
import com.callx.app.db.entity.ChatFolderEntity;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** What lives only on this phone besides messages: backup settings, pinned / archived chats and folders. */
final class ChatExtras {
    /** preference file, key: the string sets the chat list screens keep. */
    private static final String[][] SETS = {
            {"chat_list_settings", "pinned_chats"}, {"chat_list_settings", "archived_chats"},
            {"group_list_settings", "pinned"}, {"group_list_settings", "archived"}};

    static JSONObject collect(Context c) throws Exception {
        SharedPreferences s = BackupEngine.settings(c);
        JSONObject out = new JSONObject()
                .put("days", s.getInt("days", 1))
                .put("wifi", s.getBoolean("wifi", true))
                .put("media", s.getBoolean("media", false));
        for (String[] set : SETS) {
            List<String> ids = new ArrayList<>(c.getSharedPreferences(set[0], Context.MODE_PRIVATE)
                    .getStringSet(set[1], Collections.emptySet()));
            Collections.sort(ids);   // stable order, so "nothing changed" can be detected
            out.put(set[0] + "/" + set[1], new JSONArray(ids));
        }
        JSONArray folders = new JSONArray();
        for (ChatFolderEntity f : AppDatabase.getInstance(c).chatFolderDao().getAllFoldersSync()) {
            folders.put(new JSONObject().put("name", f.name).putOpt("emoji", f.emoji).put("sortOrder", f.sortOrder)
                    .putOpt("chatIds", f.chatIdsJson).put("contacts", f.includeContacts)
                    .put("groups", f.includeGroups).put("others", f.includeNonContacts)
                    .put("muted", f.includeMuted).put("unread", f.includeUnreadOnly).put("createdAt", f.createdAt));
        }
        return out.put("folders", folders);
    }

    /** Adds to what the phone already has. A folder with the same name is left as it is. */
    static void apply(Context c, JSONObject in) throws Exception {
        if (in == null) return;
        BackupEngine.settings(c).edit()
                .putInt("days", in.optInt("days", 1))
                .putBoolean("wifi", in.optBoolean("wifi", true))
                .putBoolean("media", in.optBoolean("media", false)).apply();
        for (String[] set : SETS) {
            JSONArray ids = in.optJSONArray(set[0] + "/" + set[1]);
            if (ids == null || ids.length() == 0) continue;
            SharedPreferences p = c.getSharedPreferences(set[0], Context.MODE_PRIVATE);
            Set<String> merged = new HashSet<>(p.getStringSet(set[1], Collections.emptySet()));
            for (int i = 0; i < ids.length(); i++) merged.add(ids.getString(i));
            p.edit().putStringSet(set[1], merged).apply();
        }
        ChatFolderDao dao = AppDatabase.getInstance(c).chatFolderDao();
        Set<String> names = new HashSet<>();
        for (ChatFolderEntity f : dao.getAllFoldersSync()) names.add(f.name);
        JSONArray folders = in.optJSONArray("folders");
        for (int i = 0; folders != null && i < folders.length(); i++) {
            JSONObject o = folders.getJSONObject(i);
            if (names.contains(o.optString("name"))) continue;
            ChatFolderEntity f = new ChatFolderEntity();
            f.name = o.optString("name");
            f.emoji = o.has("emoji") ? o.getString("emoji") : null;
            f.sortOrder = o.optInt("sortOrder");
            f.chatIdsJson = o.has("chatIds") ? o.getString("chatIds") : null;
            f.includeContacts = o.optBoolean("contacts");
            f.includeGroups = o.optBoolean("groups");
            f.includeNonContacts = o.optBoolean("others");
            f.includeMuted = o.optBoolean("muted");
            f.includeUnreadOnly = o.optBoolean("unread");
            f.createdAt = o.optLong("createdAt");
            dao.insertFolder(f);
        }
    }
}
