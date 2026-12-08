package com.callx.app.history;

import android.content.Context;
import android.content.Intent;
import android.view.*;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.calls.R;
import com.callx.app.call.CallActivity;
import com.callx.app.models.CallLog;
import com.callx.app.utils.FileUtils;

import java.util.*;

/**
 * Adapter for the "Call History" section inside the contact bottom sheet.
 * Shows only calls with that specific contact — with type, time, duration,
 * and a quick call-back icon per row.
 */
public class ContactCallHistoryAdapter extends RecyclerView.Adapter<ContactCallHistoryAdapter.VH> {

    // v1209: constants — no Color.parseColor() / String building per bind
    private static final int C_MISSED   = 0xFFEF4444;
    private static final int C_INCOMING = 0xFF22C55E;
    private static final int C_OUTGOING = 0xFF5B5BF6;
    private static final int[] COLOR = {C_MISSED, C_INCOMING, C_OUTGOING};
    private static final String[] LABEL_VOICE = {"Missed Voice", "Incoming Voice", "Outgoing Voice"};
    private static final String[] LABEL_VIDEO = {"Missed Video", "Incoming Video", "Outgoing Video"};

    private final List<CallLog> logs;

    public ContactCallHistoryAdapter(List<CallLog> logs) {
        this.logs = logs;
    }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
            .inflate(R.layout.item_call_history_sheet, parent, false);
        return new VH(v);
    }

    /** 0 = missed, 1 = incoming, 2 = outgoing — same rules as before, without toLowerCase() allocation. */
    private static int kindOf(String dir) {
        if (dir == null) return 2;
        if (containsIgnoreCase(dir, "missed")) return 0;
        if (containsIgnoreCase(dir, "incoming") || containsIgnoreCase(dir, "in")) return 1;
        return 2;
    }

    private static boolean containsIgnoreCase(String s, String sub) {
        final int n = s.length() - sub.length();
        for (int i = 0; i <= n; i++) if (s.regionMatches(true, i, sub, 0, sub.length())) return true;
        return false;
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int pos) {
        CallLog l = logs.get(pos);
        final boolean isVideo = "video".equals(l.mediaType);
        final int kind = kindOf(l.direction);
        final int style = kind * 2 + (isVideo ? 1 : 0);

        // Label + icon: only touched when the row's style actually changes
        if (style != h.style) {
            h.style = style;
            final int color = COLOR[kind];
            h.tvLabel.setText(isVideo ? LABEL_VIDEO[kind] : LABEL_VOICE[kind]);
            h.tvLabel.setTextColor(color);
            h.ivIcon.setImageDrawable(com.callx.app.ui.DefaultDrawables.res(h.ivIcon.getContext(), isVideo ? R.drawable.ic_video_call : R.drawable.ic_phone));
            h.ivIcon.setColorFilter(color);
        }

        // Time
        final Long ts = l.timestamp;
        if (ts == null || !ts.equals(h.ts)) {
            h.ts = ts;
            h.tvTime.setText(ts != null ? CallTimeFormat.format(ts) : "—");
        }

        // Duration
        final long dur = (l.duration != null) ? l.duration : 0L;
        if (dur != h.dur) {
            h.dur = dur;
            if (dur > 0) {
                h.tvDuration.setText(FileUtils.formatDuration(dur));
                h.tvDuration.setVisibility(View.VISIBLE);
            } else {
                h.tvDuration.setVisibility(View.GONE);
            }
        }

        // Quick call back icon — color filter is set once in the VH, only swap the icon when media type changes
        if (isVideo != h.quickVideo) {
            h.quickVideo = isVideo;
            h.ivQuickCall.setImageDrawable(com.callx.app.ui.DefaultDrawables.res(h.ivQuickCall.getContext(), isVideo ? R.drawable.ic_video_call : R.drawable.ic_phone));
        }
    }

    @Override public int getItemCount() { return logs.size(); }

    class VH extends RecyclerView.ViewHolder {
        final ImageView ivIcon, ivQuickCall;
        final TextView  tvLabel, tvTime, tvDuration;
        int style = -1;
        Long ts;
        long dur = -1;
        boolean quickVideo;   // layout default src is ic_phone (voice)

        VH(View v) {
            super(v);
            ivIcon      = v.findViewById(R.id.iv_call_type_icon);
            tvLabel     = v.findViewById(R.id.tv_call_type_label);
            tvTime      = v.findViewById(R.id.tv_call_time);
            tvDuration  = v.findViewById(R.id.tv_call_duration);
            ivQuickCall = v.findViewById(R.id.iv_quick_call);
            ivQuickCall.setColorFilter(C_OUTGOING);   // once per holder (was parseColor + setColorFilter every bind)

            // Listener created ONCE per holder; resolves the row at click time
            ivQuickCall.setOnClickListener(x -> {
                final int p = getAdapterPosition();
                if (p == RecyclerView.NO_POSITION || p >= logs.size()) return;
                final CallLog l = logs.get(p);
                if (l.partnerUid == null) return;
                final Context ctx = x.getContext();
                Intent i = new Intent(ctx, CallActivity.class);
                i.putExtra("partnerUid",  l.partnerUid);
                i.putExtra("partnerName", l.partnerName != null ? l.partnerName : "");
                i.putExtra("isCaller", true);
                i.putExtra("video", "video".equals(l.mediaType));
                ctx.startActivity(i);
            });
        }
    }
}
