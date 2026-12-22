package com.callx.app.feed;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.format.DateUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.callx.app.interactions.StatusDeleteConfirmBottomSheet;
import com.callx.app.interactions.StatusSeenByBottomSheet;
import com.callx.app.models.StatusItem;
import com.callx.app.status.R;
import com.callx.app.utils.AlertDialogStyler;
import com.callx.app.utils.FastTime;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.ServerClock;
import com.callx.app.utils.StatusHighlightManager;
import com.callx.app.utils.StatusSeenTracker;
import com.callx.app.viewer.StatusViewerActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * v1510 "My status" manager screen — opened from the My-status tile ONLY when there is more than one live status
 * (a single status still opens the viewer directly).
 *
 * Zero extra cost by design:
 *  - NO Firebase read / listener: it reads the Status tab's own already-live list (same object, handed over by reference);
 *    the tab's listeners keep that list current, so onResume only compares a cheap signature and rebuilds rows when it changed.
 *  - ONE RecyclerView, flat 4-view rows, every listener wired once in onCreateViewHolder, strings/times precomputed per rebuild,
 *    thumbnail request skipped when the holder already shows that URL.
 *  - Every icon / background is an existing app drawable.
 */
public class MyStatusActivity extends AppCompatActivity {

    /** The Status tab's live "my statuses" list (not copied, not mutated here). Cleared in onDestroy. */
    private static List<StatusItem> sLive;

    /** Opens the screen. Call only for {@code liveCount > 1}. */
    public static void open(Context ctx, List<StatusItem> live) {
        sLive = live;
        // Warm the first thumbnails (same URL + size + transform as the rows) so they are in memory when the screen appears.
        try {
            final int px = Math.round(56f * ctx.getResources().getDisplayMetrics().density);
            final long now = ServerClock.now();
            int n = 0;
            for (int i = live.size() - 1; i >= 0 && n < 6; i--) {
                final StatusItem s = live.get(i);
                if (!StatusItem.isLive(s, now)) continue;
                final String u = thumbUrl(ctx, s);
                if (u == null) continue;
                n++;
                Glide.with(ctx).load(u).override(px, px).dontAnimate().circleCrop().preload();
            }
        } catch (Exception ignored) { }
        ctx.startActivity(new Intent(ctx, MyStatusActivity.class));
    }

    /** Card-size derivative of the status thumbnail (null for text / thumbless statuses). */
    private static String thumbUrl(Context ctx, StatusItem s) {
        final String t = StatusListAdapter.cardThumb(s);
        if (t == null) return null;
        final String u = com.callx.app.utils.AvatarUrlBuilder.buildCard(ctx, t, 56, 56);
        return (u == null || u.isEmpty()) ? t : u;
    }

    private static final long DAY_MS = 24L * 60L * 60L * 1000L;

    /** One precomputed row. */
    private static final class Row {
        StatusItem item;
        String id, thumb, viewsText, timeText;
        int views, solid;        // solid != 0 -> text / thumbless status shown as a coloured circle
        GradientDrawable solidBg; // built once per rebuild, never in onBind
    }

    private final List<Row> rows = new ArrayList<>();
    private RowAdapter adapter;
    private String myUid;
    private long lastSig = Long.MIN_VALUE;
    private int thumbPx;
    private boolean skipNextResume = true;   // onCreate already built the rows; the first onResume would only repeat it

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try { myUid = FirebaseUtils.getCurrentUid(); } catch (Exception e) { myUid = null; }
        if (sLive == null || myUid == null) { finish(); return; }   // process restarted: the tab is not alive, nothing to show
        setContentView(R.layout.activity_my_status);
        thumbPx = Math.round(56f * getResources().getDisplayMetrics().density);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        final View.OnClickListener compose = v -> startActivity(
                new Intent(this, com.callx.app.compose.NewStatusActivity.class));
        findViewById(R.id.card_add).setOnClickListener(compose);
        findViewById(R.id.iv_add_camera).setOnClickListener(compose);
        findViewById(R.id.fab_edit).setOnClickListener(compose);
        findViewById(R.id.fab_camera).setOnClickListener(compose);

        // Banner text built once.
        final SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(getString(R.string.my_status_banner_1));
        final int s = sb.length();
        sb.append(getString(R.string.my_status_banner_2));
        sb.setSpan(new ForegroundColorSpan(getColor(com.callx.app.core.R.color.brand_accent)), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append('\n').append(getString(R.string.my_status_banner_3));
        ((TextView) findViewById(R.id.tv_banner)).setText(sb);

        final RecyclerView rv = findViewById(R.id.rv_my_status);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setHasFixedSize(true);
        rv.setItemAnimator(null);
        rv.setItemViewCacheSize(4);
        adapter = new RowAdapter();
        adapter.setHasStableIds(true);
        rv.setAdapter(adapter);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (skipNextResume) { skipNextResume = false; return; }
        if (adapter != null) refresh();   // coming back from the viewer / composer: picks up deletes and new view counts
    }

    @Override
    protected void onDestroy() {
        if (isFinishing()) sLive = null;
        super.onDestroy();
    }

    /** Rebuilds rows only when the live list really changed (size, last time, total views, clock-format epoch). */
    private void refresh() {
        final List<StatusItem> live = StatusListAdapter.liveOnly(new ArrayList<>(sLive));
        if (live.isEmpty()) { finish(); return; }
        long sig = live.size() * 1_000_003L + FastTime.epoch();
        for (StatusItem s : live) {
            sig = sig * 31 + (s.id == null ? 0 : s.id.hashCode());
            sig = sig * 31 + s.getViewCount();
            sig = sig * 31 + (s.timestamp == null ? 0 : s.timestamp);
        }
        if (sig == lastSig) return;
        lastSig = sig;

        Collections.sort(live, (a, b) -> Long.compare(ts(b), ts(a)));    // newest first
        final long now = ServerClock.now();
        final List<Row> old = new ArrayList<>(rows);
        rows.clear();
        for (StatusItem s : live) {
            final Row r = new Row();
            r.item = s; r.id = s.id;
            r.views = s.getViewCount();
            r.viewsText = getResources().getQuantityString(R.plurals.my_status_views, r.views, r.views);
            r.timeText = timeText(ts(s), now);
            r.thumb = StatusListAdapter.cardThumb(s);
            if (r.thumb == null) {
                r.solid = solidColor(s);
                r.solidBg = new GradientDrawable();
                r.solidBg.setShape(GradientDrawable.OVAL);
                r.solidBg.setColor(r.solid);
            } else {
                r.thumb = thumbUrl(this, s);   // same card-size URL as the preload in open()
            }
            rows.add(r);
        }
        dispatch(old);
    }

    /** Same ids in the same order -> only the rows whose text / thumbnail changed are rebound; otherwise a full refresh. */
    private void dispatch(List<Row> old) {
        final int n = rows.size();
        boolean same = old.size() == n;
        for (int i = 0; same && i < n; i++) {
            final String a = old.get(i).id, b = rows.get(i).id;
            same = a == null ? b == null : a.equals(b);
        }
        if (!same) { adapter.notifyDataSetChanged(); return; }
        for (int i = 0; i < n; i++) {
            final Row o = old.get(i), r = rows.get(i);
            if (!o.viewsText.equals(r.viewsText) || !o.timeText.equals(r.timeText)
                    || !java.util.Objects.equals(o.thumb, r.thumb) || o.solid != r.solid) adapter.notifyItemChanged(i);
        }
    }

    private static long ts(StatusItem s) { return s.timestamp != null ? s.timestamp : 0L; }

    private String timeText(long t, long now) {
        if (t > 0 && Math.abs(now - t) < 60_000L) return getString(R.string.my_status_just_now);
        if (DateUtils.isToday(t))           return getString(R.string.my_status_today, FastTime.time(t));
        if (DateUtils.isToday(t + DAY_MS))  return getString(R.string.my_status_yesterday, FastTime.time(t));
        return FastTime.dateTime(t);
    }

    private static int solidColor(StatusItem s) {
        try { if (s.bgColor != null && !s.bgColor.isEmpty()) return Color.parseColor(s.bgColor) | 0xFF000000; }
        catch (IllegalArgumentException ignored) { }
        return 0xFF334155;
    }

    // ── actions ──────────────────────────────────────────────────────────────

    private void openViewer(Row r) {
        final Intent i = new Intent(this, StatusViewerActivity.class);
        i.putExtra(StatusViewerActivity.EXTRA_OWNER_UID, myUid);
        i.putExtra(StatusViewerActivity.EXTRA_OWNER_NAME, "My Status");
        i.putExtra(StatusViewerActivity.EXTRA_TARGET_STATUS_ID, r.id);   // starts here, then continues through the rest
        if (r.item.ownerPhoto != null && !r.item.ownerPhoto.isEmpty())
            i.putExtra(StatusViewerActivity.EXTRA_OWNER_PHOTO, r.item.ownerPhoto);
        startActivity(i);
    }

    private void showMenu(final Row r) {
        final String[] opts = { getString(R.string.viewer_menu_who_viewed),
                getString(R.string.viewer_menu_analytics),
                getString(R.string.viewer_menu_delete_status) };
        AlertDialogStyler.showRounded(new AlertDialog.Builder(this).setItems(opts, (d, w) -> {
            if (w == 0) {
                final List<StatusItem> all = new ArrayList<>(rows.size());
                for (Row x : rows) all.add(x.item);
                StatusSeenByBottomSheet.show(this, r.item, all, null);
            } else if (w == 1) {
                com.callx.app.analytics.StatusAnalyticsBottomSheet.show(this, r.item, null);
            } else {
                confirmDelete(r);
            }
        }).create());
    }

    private void confirmDelete(final Row r) {
        final StatusItem cur = r.item;
        if (cur.id == null) return;
        final boolean inHighlights = cur.isHighlighted
                || (cur.highlightAlbumIds != null && !cur.highlightAlbumIds.isEmpty());
        StatusDeleteConfirmBottomSheet.show(this, cur.type, cur.thumbnailUrl != null ? cur.thumbnailUrl : cur.mediaUrl,
                inHighlights, alsoRemoveFromHighlights -> {
                    if (alsoRemoveFromHighlights) StatusHighlightManager.removeStatusFromAllHighlights(myUid, cur);
                    StatusSeenTracker.deleteStatus(myUid, cur.id);
                    final int pos = rows.indexOf(r);
                    if (pos >= 0) { rows.remove(pos); adapter.notifyItemRemoved(pos); }
                    lastSig = Long.MIN_VALUE;                       // next refresh re-reads the tab's list
                    if (rows.isEmpty()) finish();
                });
    }

    // ── adapter ──────────────────────────────────────────────────────────────

    private final class RowAdapter extends RecyclerView.Adapter<RowAdapter.VH> {
        final class VH extends RecyclerView.ViewHolder {
            final ImageView ivThumb; final TextView tvViews, tvTime; String thumbKey;
            VH(View v) {
                super(v);
                ivThumb = v.findViewById(R.id.iv_thumb);
                tvViews = v.findViewById(R.id.tv_views);
                tvTime  = v.findViewById(R.id.tv_time);
            }
        }

        @NonNull @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            final VH h = new VH(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_my_status_row, parent, false));
            h.itemView.setOnClickListener(v -> { final int p = h.getBindingAdapterPosition(); if (p >= 0 && p < rows.size()) openViewer(rows.get(p)); });
            h.itemView.findViewById(R.id.btn_more).setOnClickListener(v -> { final int p = h.getBindingAdapterPosition(); if (p >= 0 && p < rows.size()) showMenu(rows.get(p)); });
            return h;
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            final Row r = rows.get(pos);
            if (!r.viewsText.contentEquals(h.tvViews.getText())) h.tvViews.setText(r.viewsText);
            if (!r.timeText.contentEquals(h.tvTime.getText()))  h.tvTime.setText(r.timeText);
            if (r.thumb != null) {
                h.ivThumb.setBackground(null);
                if (!r.thumb.equals(h.thumbKey)) {
                    h.thumbKey = r.thumb;
                    Glide.with(h.ivThumb).load(r.thumb).override(thumbPx, thumbPx).dontAnimate().circleCrop().into(h.ivThumb);
                }
            } else {
                h.thumbKey = null;
                Glide.with(h.ivThumb).clear(h.ivThumb);
                h.ivThumb.setImageDrawable(null);
                h.ivThumb.setBackground(r.solidBg);
            }
        }

        @Override public int getItemCount() { return rows.size(); }
        @Override public long getItemId(int pos) { final String id = rows.get(pos).id; return id == null ? pos : id.hashCode(); }
    }
}
