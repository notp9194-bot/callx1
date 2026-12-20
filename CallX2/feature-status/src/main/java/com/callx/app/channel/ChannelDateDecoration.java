package com.callx.app.channel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.conversation.canvas.DateSeparatorCanvasView;
import com.callx.app.models.ChannelPost;

import java.text.SimpleDateFormat;
import java.util.HashMap;
import java.util.Locale;
import java.util.TimeZone;

/**
 * v1463: "Today / Yesterday / 12 Mar" separators between channel posts, drawn with the SAME
 * {@link DateSeparatorCanvasView} the 1:1 chat uses. An ItemDecoration, so the adapter's positions, prewarm and
 * pagination stay untouched (no extra rows). The adapter list is newest-first (and shown with reverseLayout), so a post
 * gets a header when the NEXT (older) item is from another day.
 */
final class ChannelDateDecoration extends RecyclerView.ItemDecoration {

    private static final long DAY_MS = 86_400_000L;

    private final ChannelPostAdapter adapter;
    private final DateSeparatorCanvasView view;
    private final TimeZone tz = TimeZone.getDefault();
    private final SimpleDateFormat fmtShort = new SimpleDateFormat("d MMM", Locale.getDefault());
    private final SimpleDateFormat fmtLong  = new SimpleDateFormat("d MMM yyyy", Locale.getDefault());
    private final HashMap<Long, String> labels = new HashMap<>();
    private int headerH, measuredForWidth;
    private final int gapPx;   // v1469: same breathing room above/below every post (4dp + 4dp = 8dp between posts)

    ChannelDateDecoration(Context ctx, ChannelPostAdapter adapter) {
        this.adapter = adapter;
        this.view = new DateSeparatorCanvasView(ctx);
        this.gapPx = Math.round(4f * ctx.getResources().getDisplayMetrics().density);
    }

    private long dayKey(long ts) { return (ts + tz.getOffset(ts)) / DAY_MS; }

    private boolean hasHeader(int pos) {
        ChannelPost p = adapter.getPostAt(pos);
        if (p == null || p.timestamp <= 0) return false;
        ChannelPost older = adapter.getPostAt(pos + 1);
        return older == null || older.timestamp <= 0 || dayKey(older.timestamp) != dayKey(p.timestamp);
    }

    private String labelFor(long ts) {
        final long key = dayKey(ts), today = dayKey(System.currentTimeMillis());
        if (key == today)     return "Today";
        if (key == today - 1) return "Yesterday";
        String s = labels.get(key);
        if (s == null) {
            fmtShort.setTimeZone(tz);
            fmtLong.setTimeZone(tz);
            boolean sameYear = dayKey(System.currentTimeMillis()) - key < 300;
            s = (sameYear ? fmtShort : fmtLong).format(new java.util.Date(ts));
            if (labels.size() > 200) labels.clear();
            labels.put(key, s);
        }
        return s;
    }

    private void ensureMeasured(int width) {
        if (width <= 0) width = view.getResources().getDisplayMetrics().widthPixels;
        if (headerH > 0 && measuredForWidth == width) return;
        view.setLabel("Today");
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        headerH = view.getMeasuredHeight();
        measuredForWidth = width;
    }

    @Override
    public void getItemOffsets(@NonNull Rect out, @NonNull View child, @NonNull RecyclerView parent,
                               @NonNull RecyclerView.State state) {
        int pos = parent.getChildAdapterPosition(child);
        if (pos == RecyclerView.NO_POSITION) return;
        out.top = gapPx;
        out.bottom = gapPx;
        if (!hasHeader(pos)) return;
        ensureMeasured(parent.getWidth());
        out.top = headerH + gapPx;
    }

    @Override
    public void onDraw(@NonNull Canvas c, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
        RecyclerView.LayoutManager lm = parent.getLayoutManager();
        if (lm == null) return;
        final int w = parent.getWidth();
        ensureMeasured(w);
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            int pos = parent.getChildAdapterPosition(child);
            if (pos == RecyclerView.NO_POSITION || !hasHeader(pos)) continue;
            ChannelPost p = adapter.getPostAt(pos);
            if (p == null) continue;
            view.setLabel(labelFor(p.timestamp));
            view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(headerH, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, w, headerH);
            c.save();
            c.translate(0, lm.getDecoratedTop(child) + child.getTranslationY());
            view.draw(c);
            c.restore();
        }
    }
}
