package com.callx.app.backup;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Times each backup or restore step, for Logcat (BackupTime) and the "Copy log" button. */
final class StepTimer {
    private static final int KEEP = 20000;   // newest characters kept

    private final Context context;
    private final String run;
    private final long start = SystemClock.elapsedRealtime();
    private long last = start;

    StepTimer(Context c, String run) {
        context = c.getApplicationContext();
        this.run = run;
        note(context, run + " | START " + new SimpleDateFormat("dd-MM HH:mm:ss", Locale.ROOT).format(new Date()));
    }

    /** Time since the previous step. Only counts and sizes go in the detail, never message data. */
    void step(String name, String detail) {
        long now = SystemClock.elapsedRealtime();
        note(context, run + " | " + name + ": " + (now - last) + " ms"
                + (detail.isEmpty() ? "" : " (" + detail + ")"));
        last = now;
    }

    void total() {
        note(context, run + " | TOTAL: " + (SystemClock.elapsedRealtime() - start) + " ms");
    }

    private static File file(Context c) { return new File(c.getFilesDir(), "backup_report.txt"); }

    static synchronized void note(Context c, String line) {
        Log.i("BackupTime", line);
        String all = read(c) + line + "\n";
        if (all.length() > KEEP) all = all.substring(all.indexOf('\n', all.length() - KEEP) + 1);
        try (FileOutputStream out = new FileOutputStream(file(c))) {
            out.write(all.getBytes("UTF-8"));
        } catch (IOException ignored) {}   // a report must never stop a backup
    }

    /** Everything recorded so far; empty when there is nothing. */
    static synchronized String read(Context c) {
        File f = file(c);
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int filled = 0;
            for (int n; filled < data.length && (n = in.read(data, filled, data.length - filled)) > 0; ) filled += n;
            return new String(data, 0, filled, "UTF-8");
        } catch (IOException e) {
            return "";
        }
    }
}
