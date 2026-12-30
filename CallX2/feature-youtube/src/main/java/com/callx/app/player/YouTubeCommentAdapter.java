package com.callx.app.player;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.callx.app.models.YouTubeComment;
import com.callx.app.player.YouTubeCommentOptionsSheet;
import com.callx.app.youtube.R;
// PERF (deep avatar pipeline parity — see YouTubeAvatarBinder)
import com.callx.app.cache.YouTubeAvatarBinder;
import de.hdodenhof.circleimageview.CircleImageView;
import java.util.ArrayList;
import java.util.List;

public class YouTubeCommentAdapter
    extends RecyclerView.Adapter<YouTubeCommentAdapter.VH> {

    public interface OnReplyClickListener {
        void onReply(YouTubeComment comment);
    }

    private final Context ctx;
    private List<YouTubeComment> data;
    private OnReplyClickListener replyListener;

    public YouTubeCommentAdapter(Context ctx, List<YouTubeComment> data) {
        this.ctx  = ctx;
        this.data = data != null ? new ArrayList<>(data) : new ArrayList<>();
    }

    public void setData(List<YouTubeComment> data) {
        final List<YouTubeComment> oldList = this.data != null ? this.data : new ArrayList<>();
        final List<YouTubeComment> newList = data != null ? new ArrayList<>(data) : new ArrayList<>();
        DiffUtil.DiffResult result = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return oldList.size(); }
            @Override public int getNewListSize() { return newList.size(); }
            @Override public boolean areItemsTheSame(int o, int n) {
                return java.util.Objects.equals(oldList.get(o).commentId, newList.get(n).commentId);
            }
            @Override public boolean areContentsTheSame(int o, int n) {
                YouTubeComment a = oldList.get(o), b = newList.get(n);
                return java.util.Objects.equals(a.commentId, b.commentId) && java.util.Objects.equals(a.videoId, b.videoId) && java.util.Objects.equals(a.authorUid, b.authorUid) && java.util.Objects.equals(a.authorName, b.authorName) && java.util.Objects.equals(a.authorPhotoUrl, b.authorPhotoUrl) && java.util.Objects.equals(a.text, b.text) && java.util.Objects.equals(a.likeCount, b.likeCount) && java.util.Objects.equals(a.replyCount, b.replyCount) && java.util.Objects.equals(a.timestamp, b.timestamp) && java.util.Objects.equals(a.parentCommentId, b.parentCommentId) && java.util.Objects.equals(a.isPinned, b.isPinned) && java.util.Objects.equals(a.isHearted, b.isHearted);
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

    public void setOnReplyClickListener(OnReplyClickListener listener) {
        this.replyListener = listener;
    }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(ctx).inflate(R.layout.item_youtube_comment, parent, false);
        return new VH(v);
    }

    @Override public void onBindViewHolder(@NonNull VH h, int pos) {
        YouTubeComment c = data.get(pos);
        h.tvName.setText(c.authorName);
        h.tvText.setText(c.text);
        h.tvTime.setText(formatAge(c.timestamp));
        h.tvLikes.setText(c.likeCount > 0 ? String.valueOf(c.likeCount) : "");
        h.tvPinned.setVisibility(c.isPinned ? View.VISIBLE : View.GONE);

        // PERF (deep avatar pipeline parity — see YouTubeAvatarBinder)
        YouTubeAvatarBinder.bind(ctx, h.ivAvatar, c.authorPhotoUrl, 0,
            YouTubeAvatarBinder.LIST_TIER, R.drawable.ic_person);

        // 3-dot comment options
        if (h.btnMore != null) {
            h.btnMore.setOnClickListener(v -> showCommentOptions(c, pos));
        }

        // Reply button
        if (h.btnReply != null) {
            // Show reply count if available
            if (c.replyCount > 0) {
                h.btnReply.setText(c.replyCount + " replies");
            } else {
                h.btnReply.setText("Reply");
            }
            h.btnReply.setOnClickListener(v -> {
                if (replyListener != null) replyListener.onReply(c);
            });
        }
    }

    @Override public int getItemCount() { return data == null ? 0 : data.size(); }

    /**
     * FIX (lifecycle-aware cancel): stops a row's in-flight avatar request
     * the moment it's recycled off screen.
     */
    @Override public void onViewRecycled(@NonNull VH h) {
        super.onViewRecycled(h);
        if (h.ivAvatar != null) {
            YouTubeAvatarBinder.cancel(h.ivAvatar.getContext(), h.ivAvatar);
        }
    }

    /** Read-only view over `data` for {@link YouTubeAvatarBinder#prefetch}. */
    private YouTubeAvatarBinder.AvatarSource avatarSource() {
        return new YouTubeAvatarBinder.AvatarSource() {
            @Override public String photo(int index) { return data.get(index).authorPhotoUrl; }
            @Override public long avatarVersion(int index) { return 0; } // no version field today
            @Override public int size() { return data.size(); }
        };
    }

    /**
     * FIX (velocity-based prefetch): call from YouTubeCommentsActivity's
     * RecyclerView scroll listener with the first visible row index and the
     * current fling velocity (px/ms).
     */
    public void prefetchAvatars(Context ctx, int fromIndex, float velocityPxPerMs) {
        YouTubeAvatarBinder.prefetch(ctx, avatarSource(), fromIndex, velocityPxPerMs);
    }

    private void showCommentOptions(YouTubeComment comment, int position) {
        if (!(ctx instanceof FragmentActivity)) return;
        FragmentActivity activity = (FragmentActivity) ctx;

        YouTubeCommentOptionsSheet sheet = YouTubeCommentOptionsSheet.newInstance(
            comment.videoId != null ? comment.videoId : "",
            comment.commentId,
            comment.authorUid != null ? comment.authorUid : ""
        );

        sheet.setCallback(commentId -> {
            // Remove from list when deleted
            for (int i = 0; i < data.size(); i++) {
                if (commentId.equals(data.get(i).commentId)) {
                    data.remove(i);
                    notifyItemRemoved(i);
                    break;
                }
            }
        });

        sheet.show(activity.getSupportFragmentManager(), "yt_comment_options");
    }

    static class VH extends RecyclerView.ViewHolder {
        CircleImageView ivAvatar;
        TextView tvName, tvText, tvTime, tvLikes, tvPinned, btnReply;
        ImageButton btnMore;

        VH(@NonNull View v) {
            super(v);
            ivAvatar = v.findViewById(R.id.iv_yt_comment_avatar);
            tvName   = v.findViewById(R.id.tv_yt_comment_name);
            tvText   = v.findViewById(R.id.tv_yt_comment_text);
            tvTime   = v.findViewById(R.id.tv_yt_comment_time);
            tvLikes  = v.findViewById(R.id.tv_yt_comment_likes);
            tvPinned = v.findViewById(R.id.tv_yt_comment_pinned);
            btnMore  = v.findViewById(R.id.btn_yt_comment_more);
            btnReply = v.findViewById(R.id.btn_yt_comment_reply);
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
}
