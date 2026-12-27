package com.callx.app.conversation;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.provider.CalendarContract;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.Toast;

import java.util.Calendar;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Smart actions, emoji rain and chat streak. Everything runs on the phone: no server or API cost. */
public final class ChatExtras {
    private ChatExtras() {}

    // ── Smart actions (checked only when the message menu opens) ────────────


    /** Loaded, and the patterns compiled, only when first used: never during chat open. */
    private static final class Rx {
        // Devanagari words need their own edges: a vowel sign is part of the word.
        private static final String START = "(?<![\\p{L}\\p{M}])", END = "(?![\\p{L}\\p{M}])";
        static final Pattern DATE = Pattern.compile("\\b(\\d{1,2})[/-](\\d{1,2})(?:[/-](\\d{2,4}))?\\b");
        static final Pattern TIME = Pattern.compile(
                "\\b(\\d{1,2})(?::(\\d{2}))?\\s?(am|pm|baje|बजे)" + END, Pattern.CASE_INSENSITIVE);
        static final Pattern DAY = Pattern.compile(
                START + "(tomorrow|kal|कल)" + END, Pattern.CASE_INSENSITIVE);
        static final Pattern ADDRESS = Pattern.compile(
                "\\b(road|street|nagar|colony|gali|sector|chowk|market|village|gaon|near)\\b|\\b[1-9]\\d{5}\\b"
                        + "|" + START + "(रोड|सड़क|नगर|कॉलोनी|गली|सेक्टर|चौक|बाज़ार|बाजार|गांव|गाँव)" + END,
                Pattern.CASE_INSENSITIVE);
        /** "kal" next to these words means yesterday. */
        static final Pattern PAST = Pattern.compile(
                START + "(tha|thi|the|gaya|gayi|gaye|hua|hui|hue|aaya|aayi|yesterday"
                        + "|था|थी|थे|गया|गयी|गई|गए|हुआ|हुई|हुए|आया|आयी|आई|आए)" + END, Pattern.CASE_INSENSITIVE);
        static final Pattern SECRET = Pattern.compile(
                "\\b(otp|code|password|pin)\\b|ओटीपी|पासवर्ड", Pattern.CASE_INSENSITIVE);
    }

    private static boolean hasValidDate(String t) {
        final Matcher d = Rx.DATE.matcher(t);
        if (!d.find()) return false;
        final int day = Integer.parseInt(d.group(1)), month = Integer.parseInt(d.group(2));
        return day >= 1 && day <= 31 && month >= 1 && month <= 12;
    }

    private static boolean isTomorrow(String t) {
        final Matcher m = Rx.DAY.matcher(t);
        return m.find() && (m.group(1).equalsIgnoreCase("tomorrow") || !Rx.PAST.matcher(t).find());
    }

    static boolean hasDate(String t) {
        return t != null && (hasValidDate(t) || Rx.TIME.matcher(t).find() || isTomorrow(t));
    }

    static boolean hasAddress(String t) {
        // "pin code 457001" is an address; an OTP or password message is not.
        return t != null && Rx.ADDRESS.matcher(t).find()
                && (!Rx.SECRET.matcher(t).find() || t.toLowerCase(java.util.Locale.US).contains("pin code"));
    }

    /** Opens the calendar's new-event screen; the person checks the time and saves it there. */
    static void addToCalendar(Context ctx, String text) {
        Calendar c = Calendar.getInstance();
        Matcher d = Rx.DATE.matcher(text);
        if (hasValidDate(text) && d.find()) {
            int day = Integer.parseInt(d.group(1)), month = Integer.parseInt(d.group(2)) - 1;
            int year = d.group(3) == null ? c.get(Calendar.YEAR) : Integer.parseInt(d.group(3));
            c.set(year < 100 ? 2000 + year : year, month, day);
        } else if (isTomorrow(text)) {
            c.add(Calendar.DAY_OF_MONTH, 1);
        }
        Matcher t = Rx.TIME.matcher(text);
        if (t.find()) {
            int hour = Integer.parseInt(t.group(1));
            final String half = t.group(3).toLowerCase(java.util.Locale.US);
            if (half.equals("pm") && hour < 12) hour += 12;
            if (half.equals("am") && hour == 12) hour = 0;
            c.set(Calendar.HOUR_OF_DAY, hour);
            c.set(Calendar.MINUTE, t.group(2) == null ? 0 : Integer.parseInt(t.group(2)));
        }
        open(ctx, new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, text)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, c.getTimeInMillis()));
    }

    static void openMap(Context ctx, String text) {
        open(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(text))));
    }

    private static void open(Context ctx, Intent intent) {
        try {
            ctx.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(ctx, "No app can open this", Toast.LENGTH_SHORT).show();
        }
    }

    // ── Full-screen emoji rain ──────────────────────────────────────────────
    private static final String[] RAIN = {"\u2744", "\uD83C\uDF89", "\uD83C\uDF8A", "\u2764", "\uD83C\uDF82"};
    private static long lastRainAt;

    private static boolean rainOn(Context c) {
        return c.getSharedPreferences("chat_extras", Context.MODE_PRIVATE).getBoolean("rain", true);
    }

    static boolean isRainText(String text) {
        if (text == null || text.length() > 12) return false;
        for (int i = 0; i < text.length(); i++)
            if (Character.isLetterOrDigit(text.charAt(i))) return false;   // emoji-only, both directions
        for (String e : RAIN) if (text.contains(e)) return true;
        return false;
    }

    static String rainMenuLabel(Context c) {
        return rainOn(c) ? "Turn emoji rain off" : "Turn emoji rain on";
    }

    static void toggleRain(Context c) {
        c.getSharedPreferences("chat_extras", Context.MODE_PRIVATE).edit().putBoolean("rain", !rainOn(c)).apply();
    }

    static void rain(Activity activity, String text) {
        if (activity == null || !isRainText(text) || !rainOn(activity)) return;
        // Respect the phone's "remove animations" setting.
        if (android.provider.Settings.Global.getFloat(activity.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f) return;
        String emoji = null;
        for (String e : RAIN) if (text.contains(e)) { emoji = e; break; }
        final long now = android.os.SystemClock.uptimeMillis();
        if (emoji == null || now - lastRainAt < 4000L) return;
        lastRainAt = now;
        final ViewGroup root = (ViewGroup) activity.getWindow().getDecorView();
        final RainView view = new RainView(activity, emoji.equals("\u2744") ? "\u2744\uFE0F"
                : emoji.equals("\u2764") ? "\u2764\uFE0F" : emoji);
        root.addView(view, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f).setDuration(2600);
        a.setInterpolator(new LinearInterpolator());
        a.addUpdateListener(v -> { view.progress = (float) v.getAnimatedValue(); view.invalidate(); });
        a.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) { root.removeView(view); }
        });
        a.start();
    }

    private static final class RainView extends View {
        private static final int COUNT = 36;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] x = new float[COUNT], delay = new float[COUNT], speed = new float[COUNT];
        private final String emoji;
        float progress;

        RainView(Context c, String emoji) {
            super(c);
            this.emoji = emoji;
            paint.setTextSize(26 * c.getResources().getDisplayMetrics().density);
            Random r = new Random();
            for (int i = 0; i < COUNT; i++) {
                x[i] = r.nextFloat();
                delay[i] = r.nextFloat() * 0.45f;
                speed[i] = 1.8f + r.nextFloat() * 0.6f;
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            for (int i = 0; i < COUNT; i++) {
                final float p = (progress - delay[i]) * speed[i];
                if (p > 0f && p < 1.1f) canvas.drawText(emoji, x[i] * getWidth(), p * getHeight(), paint);
            }
        }
    }

    // ── Streak: consecutive days on which both people sent a message ────────
    /** @param days yyyy-MM-dd values, newest first. An unfinished today does not break the streak. */
    static String today() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .format(Calendar.getInstance().getTime());
    }

    /** {day number, streak, 1 if today already counts} per chat, so reopening costs nothing. */
    static final java.util.Map<String, long[]> STREAKS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Local day number without allocating a calendar or formatter. */
    static long dayNumber(long now) {
        return (now + java.util.TimeZone.getDefault().getOffset(now)) / 86_400_000L;
    }

    static long startOfDay(long now) {
        return now - (now + java.util.TimeZone.getDefault().getOffset(now)) % 86_400_000L;
    }

    static int streak(List<String> days) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
        Calendar c = Calendar.getInstance();
        if (!days.contains(f.format(c.getTime()))) c.add(Calendar.DAY_OF_MONTH, -1);
        int n = 0;
        while (days.contains(f.format(c.getTime()))) {
            n++;
            c.add(Calendar.DAY_OF_MONTH, -1);
        }
        return n;
    }
}
