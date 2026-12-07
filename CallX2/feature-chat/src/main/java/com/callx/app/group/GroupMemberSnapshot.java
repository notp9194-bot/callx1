package com.callx.app.group;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * v1127: last-known member list (uid -> name, role) of a group, persisted per group so the next open starts with
 * a full memberNames/memberRoles instead of empty maps.
 *
 * Why: with empty maps the first groups/{id}/members callback (~600ms after open) saw EVERY role as "changed"
 * and called onMemberRolesChanged(all) -> notifyItemChanged(PAYLOAD_GROUP_SENDER) on every visible name-run
 * head, i.e. the visible bubbles were re-bound/re-recorded on every single open. It also left the Info sheet /
 * mention list with no members for those first ~600ms. Restored maps make that first callback a no-op diff.
 *
 * One tiny file per group (not SharedPreferences: that would load every group's list into memory on first
 * access). Read is synchronous (a few KB), write is off the main thread, atomic (tmp + rename).
 */
final class GroupMemberSnapshot {

    private static final char SEP_FIELD = '\u0001';
    private static final char SEP_LINE  = '\n';
    /** Upper bound kept on disk; huge groups still restore the first chunk. */
    private static final int MAX_MEMBERS = 1024;

    static final class Data {
        final Map<String, String> names = new HashMap<>();
        final Map<String, String> roles = new HashMap<>();
    }

    private GroupMemberSnapshot() {}

    private static File fileFor(Context app, String groupId) {
        final File dir = new File(app.getFilesDir(), "group_member_snap");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, Integer.toHexString(groupId.hashCode()) + "_" + groupId.length() + ".txt");
    }

    /** Main thread, before the message list binds. Returns null when nothing is stored (or on any error). */
    @Nullable
    static Data restore(@NonNull Context ctx, @Nullable String groupId) {
        if (groupId == null || groupId.isEmpty()) return null;
        final File f = fileFor(ctx.getApplicationContext(), groupId);
        if (!f.isFile() || f.length() == 0 || f.length() > 512 * 1024) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            final byte[] buf = new byte[(int) f.length()];
            int off = 0, r;
            while (off < buf.length && (r = in.read(buf, off, buf.length - off)) > 0) off += r;
            final String s = new String(buf, 0, off, StandardCharsets.UTF_8);
            // first line = groupId (guards against a hash collision of the file name)
            int nl = s.indexOf(SEP_LINE);
            if (nl < 0 || !groupId.equals(s.substring(0, nl))) return null;
            final Data d = new Data();
            int start = nl + 1;
            while (start < s.length()) {
                int end = s.indexOf(SEP_LINE, start);
                if (end < 0) end = s.length();
                final int a = s.indexOf(SEP_FIELD, start);
                final int b = a < 0 ? -1 : s.indexOf(SEP_FIELD, a + 1);
                if (a > start && b > a && b < end) {
                    final String uid = s.substring(start, a);
                    d.names.put(uid, s.substring(a + 1, b));
                    d.roles.put(uid, s.substring(b + 1, end));
                }
                start = end + 1;
            }
            return d.names.isEmpty() ? null : d;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Main thread: snapshots the maps (cheap copy), writes on the background executor. */
    static void persist(@NonNull Context ctx, @Nullable String groupId,
                        @NonNull Map<String, String> names, @NonNull Map<String, String> roles) {
        if (groupId == null || groupId.isEmpty() || names.isEmpty()) return;
        final Context app = ctx.getApplicationContext();
        final List<String[]> rows = new ArrayList<>(Math.min(names.size(), MAX_MEMBERS));
        for (Map.Entry<String, String> e : names.entrySet()) {
            if (rows.size() >= MAX_MEMBERS) break;
            final String uid = e.getKey();
            if (uid == null || uid.isEmpty()) continue;
            final String role = roles.get(uid);
            rows.add(new String[]{uid, e.getValue() != null ? e.getValue() : "", role != null ? role : "member"});
        }
        com.callx.app.utils.AppBgExecutor.execute(() -> write(app, groupId, rows));
    }

    private static void write(Context app, String groupId, List<String[]> rows) {
        final StringBuilder sb = new StringBuilder(rows.size() * 48 + groupId.length() + 2);
        sb.append(groupId).append(SEP_LINE);
        for (String[] r : rows) {
            sb.append(clean(r[0])).append(SEP_FIELD).append(clean(r[1])).append(SEP_FIELD)
              .append(clean(r[2])).append(SEP_LINE);
        }
        final File f = fileFor(app, groupId);
        final File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);
    }

    private static String clean(String s) {
        if (s == null) return "";
        if (s.indexOf(SEP_FIELD) < 0 && s.indexOf(SEP_LINE) < 0 && s.indexOf('\r') < 0) return s;
        return s.replace(SEP_FIELD, ' ').replace(SEP_LINE, ' ').replace('\r', ' ');
    }
}
