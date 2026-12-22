package com.callx.app.conversation;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.ComponentActivity;
import androidx.annotation.NonNull;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.callx.app.conversation.canvas.MediaGroupLayout;
import com.callx.app.models.Message;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * v1528: WhatsApp-style album list for a grouped-media bubble (top to bottom). A tap hands the item's ORIGINAL
 * index back to the chat, which opens the existing swipe viewer. Thumbnails only - no players, no full images.
 */
public final class MediaAlbumDialog {
    public interface OnPick { void onPick(int originalIndex); }

    private static Dialog current;

    private MediaAlbumDialog() {}

    private static boolean isVisual(Map<String, Object> item) {
        final Object t = item.get("mediaType"), u = item.get("url");
        return u instanceof String && !((String) u).isEmpty() && !"audio".equals(t) && !"file".equals(t);
    }

    private static String str(Map<String, Object> item, String key) {
        final Object v = item.get(key);
        return v instanceof String ? (String) v : "";
    }

    /** Called from the chat's onResume: the viewer asked for reply / forward / edit / delete, so leave the list. */
    public static void onHostResume() {
        if (current != null && (GalleryReplyBridge.hasPending() || GalleryForwardBridge.hasPending()
                || GalleryEditBridge.hasPending() || GalleryItemActionBridge.hasPending())) {
            dismiss();
        }
    }

    private static void dismiss() {
        final Dialog d = current;
        current = null;
        if (d != null) try { d.dismiss(); } catch (Exception ignored) { }
    }

    /** @return false when a list makes no sense (fewer than two photos / videos) - open the viewer directly. */
    public static boolean show(Context ctx, Message m, boolean own, int tappedIndex, OnPick onPick) {
        final List<Integer> rows = new ArrayList<>();
        for (int i = 0; i < m.mediaItems.size(); i++) if (isVisual(m.mediaItems.get(i))) rows.add(i);
        if (rows.size() < 2) return false;
        if (current != null && current.isShowing()) return true;

        final List<Map<String, Object>> items = m.mediaItems;
        final float dp = ctx.getResources().getDisplayMetrics().density;
        final int width = ctx.getResources().getDisplayMetrics().widthPixels;
        final Dialog dialog = new Dialog(ctx, android.R.style.Theme_Black_NoTitleBar);

        final LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        final TextView title = new TextView(ctx);
        final String who = own ? "You" : (m.senderName != null ? m.senderName : "");
        final CharSequence when = m.timestamp != null
                ? android.text.format.DateUtils.formatDateTime(ctx, m.timestamp,
                        android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_TIME)
                : "";
        title.setText("\u2190  " + (who.isEmpty() ? "" : who + "  \u00b7  ") + rows.size() + " media\n" + when);
        title.setTextColor(Color.WHITE);
        title.setTextSize(16f);
        title.setPadding((int) (16 * dp), (int) (12 * dp), (int) (16 * dp), (int) (12 * dp));
        title.setOnClickListener(v -> dismiss());
        root.addView(title);

        final RecyclerView list = new RecyclerView(ctx);
        // v1529: lay out half a screen ahead so the next thumbnails are ready before they scroll in
        final int ahead = ctx.getResources().getDisplayMetrics().heightPixels / 2;
        final LinearLayoutManager lm = new LinearLayoutManager(ctx) {
            @Override protected void calculateExtraLayoutSpace(@NonNull RecyclerView.State state, @NonNull int[] extra) {
                extra[0] = 0;
                extra[1] = ahead;
            }
        };
        list.setLayoutManager(lm);
        list.setHasFixedSize(true);
        list.setItemAnimator(null);
        list.setItemViewCacheSize(4);
        list.setAdapter(new RecyclerView.Adapter<Holder>() {
            @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
                final Holder h = new Holder(parent.getContext(), dp);
                h.frame.setOnClickListener(v -> {
                    final int p = h.getBindingAdapterPosition();
                    if (p != RecyclerView.NO_POSITION) onPick.onPick(rows.get(p));
                });
                return h;
            }

            @Override public void onBindViewHolder(@NonNull Holder h, int position) {
                final Map<String, Object> item = items.get(rows.get(position));
                // Height is known before the image arrives, so the list never jumps.
                final float aspect = Math.max(0.56f, Math.min(2f, MediaGroupLayout.aspectOf(item)));
                final int height = Math.round(width / aspect);
                h.frame.getLayoutParams().height = height;
                final String url = str(item, "url"), thumb = str(item, "thumbUrl");
                final boolean video = "video".equals(str(item, "mediaType"));
                Object source = video ? null : MessagePagingAdapter.sentCellFile(h.image.getContext(), item, url);
                if (source == null) {
                    if (!thumb.isEmpty()) source = thumb;
                    else if (!video) source = com.callx.app.utils.CloudinaryUploader.deriveLimitThumbUrl(url, width, "webp");
                }
                com.bumptech.glide.RequestBuilder<android.graphics.drawable.Drawable> request =
                        Glide.with(h.image).load(source).override(width, height).centerCrop()
                                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC);
                // v1529: while a big local file decodes, show the small thumb instead of a grey box
                if (source instanceof java.io.File && !thumb.isEmpty()) {
                    request = request.thumbnail(Glide.with(h.image).load(thumb)
                            .override(width / 6, height / 6).centerCrop());
                }
                request.into(h.image);
                final String duration = str(item, "duration");
                h.badge.setVisibility(video ? View.VISIBLE : View.GONE);
                if (video) h.badge.setText(duration.isEmpty() ? "\u25b6" : "\u25b6  " + duration);
                final String caption = str(item, "caption");
                h.caption.setVisibility(caption.isEmpty() ? View.GONE : View.VISIBLE);
                h.caption.setText(caption);
            }

            @Override public void onViewRecycled(@NonNull Holder h) {
                Glide.with(h.image).clear(h.image);
            }

            @Override public int getItemCount() { return rows.size(); }
        });
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        lm.scrollToPositionWithOffset(Math.max(0, rows.indexOf(tappedIndex)), 0);

        dialog.setContentView(root);
        if (ctx instanceof android.app.Activity && dialog.getWindow() != null) {
            // keep screenshot protection if the chat has it
            dialog.getWindow().addFlags(((android.app.Activity) ctx).getWindow().getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_SECURE);
        }
        final DefaultLifecycleObserver closeWithHost = new DefaultLifecycleObserver() {
            @Override public void onDestroy(@NonNull LifecycleOwner owner) { dismiss(); }
        };
        if (ctx instanceof ComponentActivity) ((ComponentActivity) ctx).getLifecycle().addObserver(closeWithHost);
        dialog.setOnDismissListener(d -> {
            list.setAdapter(null);
            if (ctx instanceof ComponentActivity) ((ComponentActivity) ctx).getLifecycle().removeObserver(closeWithHost);
            if (current == dialog) current = null;
        });
        current = dialog;
        dialog.show();
        return true;
    }

    private static final class Holder extends RecyclerView.ViewHolder {
        final FrameLayout frame;
        final ImageView image;
        final TextView badge, caption;

        Holder(Context ctx, float dp) {
            super(new LinearLayout(ctx));
            final LinearLayout row = (LinearLayout) itemView;
            row.setOrientation(LinearLayout.VERTICAL);
            row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setPadding(0, 0, 0, (int) (6 * dp));
            frame = new FrameLayout(ctx);
            image = new ImageView(ctx);
            image.setBackgroundColor(0xFF222222);
            frame.addView(image, new FrameLayout.LayoutParams(-1, -1));
            badge = new TextView(ctx);
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(14f);
            badge.setBackgroundColor(0x99000000);
            badge.setPadding((int) (10 * dp), (int) (6 * dp), (int) (10 * dp), (int) (6 * dp));
            frame.addView(badge, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
            row.addView(frame, new LinearLayout.LayoutParams(-1, 0));
            caption = new TextView(ctx);
            caption.setTextColor(Color.WHITE);
            caption.setTextSize(15f);
            caption.setPadding((int) (12 * dp), (int) (8 * dp), (int) (12 * dp), (int) (6 * dp));
            row.addView(caption, new LinearLayout.LayoutParams(-1, -2));
        }
    }
}
