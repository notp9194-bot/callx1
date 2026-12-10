package com.callx.app.conversation.controllers;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * v1369: shared "when should this send?" picker for 1:1 and group scheduled send.
 *
 * One tap for the common cases (in 1 hour / tonight / tomorrow morning) — no
 * DatePickerDialog + TimePickerDialog construction at all for them. Only
 * "Pick date & time…" falls back to the classic two-dialog chain (milliseconds
 * zeroed so sendAt lands on a clean minute).
 */
public final class SchedulePickerHelper {

    public interface OnPicked { void onPicked(long sendAtMs); }

    private SchedulePickerHelper() {}

    public static void show(Activity activity, OnPicked cb) {
        if (activity == null || activity.isFinishing()) return;

        final long now = System.currentTimeMillis();
        final List<String> labels = new ArrayList<>(4);
        final List<Long> times = new ArrayList<>(4);

        labels.add("In 1 hour");
        times.add((now / 60_000L + 60L) * 60_000L);

        Calendar tonight = Calendar.getInstance();
        tonight.set(Calendar.HOUR_OF_DAY, 20);
        tonight.set(Calendar.MINUTE, 0);
        tonight.set(Calendar.SECOND, 0);
        tonight.set(Calendar.MILLISECOND, 0);
        if (tonight.getTimeInMillis() > now + 15 * 60_000L) {
            labels.add("Tonight, 8:00 PM");
            times.add(tonight.getTimeInMillis());
        }

        Calendar tomorrow = Calendar.getInstance();
        tomorrow.add(Calendar.DAY_OF_YEAR, 1);
        tomorrow.set(Calendar.HOUR_OF_DAY, 9);
        tomorrow.set(Calendar.MINUTE, 0);
        tomorrow.set(Calendar.SECOND, 0);
        tomorrow.set(Calendar.MILLISECOND, 0);
        labels.add("Tomorrow, 9:00 AM");
        times.add(tomorrow.getTimeInMillis());

        labels.add("Pick date & time…");
        final int customIndex = labels.size() - 1;

        new AlertDialog.Builder(activity)
                .setTitle("Send later")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    if (which == customIndex) showCustom(activity, cb);
                    else cb.onPicked(times.get(which));
                })
                .show();
    }

    private static void showCustom(Activity activity, OnPicked cb) {
        if (activity.isFinishing()) return;
        final Calendar cal = Calendar.getInstance();
        new DatePickerDialog(activity, (d, y, mo, day) -> {
            if (activity.isFinishing()) return;
            new TimePickerDialog(activity, (t, h, min) -> {
                cal.set(y, mo, day, h, min, 0);
                cal.set(Calendar.MILLISECOND, 0);
                long sendAt = cal.getTimeInMillis();
                if (sendAt <= System.currentTimeMillis()) {
                    Toast.makeText(activity, "Pick a time in the future", Toast.LENGTH_SHORT).show();
                    return;
                }
                cb.onPicked(sendAt);
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show();
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show();
    }
}
