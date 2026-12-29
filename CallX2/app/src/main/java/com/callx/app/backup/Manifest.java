package com.callx.app.backup;

import android.content.Context;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/** What Drive already holds: the full backup, how many change files follow it, and a hash per message. */
final class Manifest {
    String baseId, identity, extras;
    int seq;
    final Map<String, String> rows = new HashMap<>();

    private static File file(Context c) { return new File(c.getFilesDir(), "backup_manifest"); }

    static void clear(Context c) { file(c).delete(); }

    /** null when there is none or it cannot be read: the next backup is then a full one. */
    static Manifest load(Context c) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(file(c)), "UTF-8"))) {
            JSONObject head = new JSONObject(in.readLine());
            Manifest m = new Manifest();
            m.baseId = head.getString("base");
            m.identity = head.getString("identity");
            m.extras = head.getString("extras");
            m.seq = head.getInt("seq");
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                int tab = line.lastIndexOf('\t');
                m.rows.put(line.substring(0, tab), line.substring(tab + 1));
            }
            return m.rows.size() == head.getInt("count") ? m : null;
        } catch (Exception e) {
            return null;
        }
    }

    void save(Context c) throws Exception {
        File temp = new File(c.getFilesDir(), "backup_manifest.tmp");
        try (Writer w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(temp), "UTF-8"))) {
            w.write(new JSONObject().put("base", baseId).put("identity", identity).put("extras", extras)
                    .put("seq", seq).put("count", rows.size()).toString());
            w.write('\n');
            for (Map.Entry<String, String> r : rows.entrySet()) w.write(r.getKey() + '\t' + r.getValue() + '\n');
        }
        if (!temp.renameTo(file(c))) throw new IOException("Backup record save nahi hua");
    }
}
