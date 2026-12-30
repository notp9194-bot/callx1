package com.callx.app.notifications;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.callx.app.models.YouTubeNotification;
import com.callx.app.youtube.R;
import de.hdodenhof.circleimageview.CircleImageView;
import java.util.ArrayList;
import java.util.List;

public class YouTubeNotificationAdapter
    extends RecyclerView.Adapter<YouTubeNotificationAdapter.VH> {

    public interface OnNotifClickListener { void onClick(YouTubeNotification notif); }

    private final Context ctx;
    private List<YouTubeNotification> data;
    private final OnNotifClickListener listener;

    public YouTubeNotificationAdapter(Context ctx, List<YouTubeNotification> data,
                                      OnNotifClickListener listener) {
        this.ctx      = ctx;
        this.data     = data;
        this.listener = listener;
    }

    public void setData(List<YouTubeNotification> data) {
        final List<YouTubeNotification> oldList = this.data != null ? this.data : new ArrayList<>();
        final List<YouTubeNotification> newList = data != null ? new ArrayList<>(data) : new ArrayList<>();
        DiffUtil.DiffResult result = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return oldList.size(); }
            @Override public int getNewListSize() { return newList.size(); }
            @Override public boolean areItemsTheSame(int o, int n) {
                return java.util.Objects.equals(oldList.get(o).notifId, newList.get(n).notifId);
            }
            @Override public boolean areContentsTheSame(int o, int n) {
                YouTubeNotification a = oldList.get(o), b = newList.get(n);
                return java.util.Objects.equals(a.notifId, b.notifId) && java.util.Objects.equals(a.toUid, b.toUid) && java.util.Objects.equals(a.fromUid, b.fromUid) && java.util.Objects.equals(a.fromName, b.fromName) && java.util.Objects.equals(a.fromPhotoUrl, b.fromPhotoUrl) && java.util.Objects.equals(a.type, b.type) && java.util.Objects.equals(a.videoId, b.videoId) && java.util.Objects.equals(a.videoTitle, b.videoTitle) && java.util.Objects.equals(a.thumbnailUrl, b.thumbnailUrl) && java.util.Objects.equals(a.commentText, b.commentText) && java.util.Objects.equals(a.timestamp, b.timestamp) && java.util.Objects.equals(a.read, b.read) && java.util.Objects.equals(a.notified, b.notified);
            }
        });
        this.data = newList;
        // Keep the scroll position where it was (same behaviour as a full refresh).
        RecyclerView.LayoutManager lm = attached != null ? attached.getLayoutManager() : null;
        android.os.Parcelable scroll = lm != null ? lm.onSaveInstanceState() : null;
        result.dispatchUpdatesTo(this);
        if (scroll != null) lm.onRestoreInstanceState(scroll);
    }

    private RecyclerView attached;

    @Override public void onAttachedToRecyclerView(@NonNull RecyclerView rv) { attached = rv; }
    @Override public void onDetachedFromRecyclerView(@NonNull RecyclerView rv) { attached = null; }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(ctx).inflate(
            R.layout.item_youtube_notification, parent, false);
        return new VH(v);
    }

    @Override public void onBindViewHolder(@NonNull VH h, int pos) {
        YouTubeNotification n = data.get(pos);
        h.tvText.setText(buildText(n));
        h.tvTime.setText(formatAge(n.timestamp));
        h.itemView.setAlpha(n.read ? 0.6f : 1.0f);
        Glide.with(ctx).load(n.fromPhotoUrl).circleCrop()
            .override(96, 96)
            .placeholder(R.drawable.ic_person).into(h.ivAvatar);
        if (n.thumbnailUrl != null)
            Glide.with(ctx).load(n.thumbnailUrl).centerCrop().override(720, 720).into(h.ivThumb);
        h.itemView.setOnClickListener(v -> { if (listener != null) listener.onClick(n); });
    }

    @Override public int getItemCount() { return data == null ? 0 : data.size(); }

    private String buildText(YouTubeNotification n) {
        String name = n.fromName != null ? n.fromName : "Someone";
        switch (n.type != null ? n.type : "") {
            case "new_video":  return name + " uploaded: " + n.videoTitle;
            case "comment":    return name + " commented on your video";
            case "reply":      return name + " replied to your comment";
            case "subscribe":  return name + " subscribed to your channel";
            case "like":       return name + " liked your video";
            case "live":       return name + " is live now!";
            default:           return name + " interacted with your content";
        }
    }

    private String formatAge(long ts) {
        long diff = System.currentTimeMillis() - ts;
        long mins = diff / 60000;
        if (mins < 60)   return mins + "m ago";
        long hrs  = mins / 60;
        if (hrs  < 24)   return hrs  + "h ago";
        long days = hrs  / 24;
        if (days < 30)   return days + "d ago";
        return (days / 30) + "mo ago";
    }

    static class VH extends RecyclerView.ViewHolder {
        CircleImageView ivAvatar;
        android.widget.ImageView ivThumb;
        TextView tvText, tvTime;
        VH(@NonNull View v) {
            super(v);
            ivAvatar = v.findViewById(R.id.iv_yt_notif_avatar);
            ivThumb  = v.findViewById(R.id.iv_yt_notif_thumb);
            tvText   = v.findViewById(R.id.tv_yt_notif_text);
            tvTime   = v.findViewById(R.id.tv_yt_notif_time);
        }
    }
}
