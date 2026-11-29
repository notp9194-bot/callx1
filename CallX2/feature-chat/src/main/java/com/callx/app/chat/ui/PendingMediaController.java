package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewStub;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.resource.bitmap.CenterCrop;
import com.bumptech.glide.load.resource.bitmap.RoundedCorners;
import com.callx.app.chat.R;
import com.callx.app.conversation.controllers.RecentMediaLoader;

import java.util.ArrayList;
import java.util.List;

/**
 * v956: media picked in the attach sheet is STAGED above the input capsule instead of being sent
 * straight away. The user keeps typing (the text becomes the caption), can add more media via the
 * attach button, remove items with the small X, and one Send ships everything.
 *
 * <p>PERF: the strip is a ViewStub (nothing inflated until first use); thumbnails are plain
 * ImageViews (&lt;= {@link #MAX_STAGED}) decoded by Glide at thumbnail size; the strip lives outside
 * the capsule so typing never re-measures it; the capsule/icon-bar only learn "has media" through one
 * boolean ({@link ChatIconBarView#setPendingMedia}).</p>
 */
public final class PendingMediaController {

    /** Hands the staged batch to the host's existing media-send pipeline. */
    public interface Sender {
        void send(List<RecentMediaLoader.Item> items, String caption, boolean isHD, boolean isViewOnce);
    }

    static final int MAX_STAGED = 30;

    private final ViewStub stub;
    private final ChatIconBarView iconBar;
    private final EditText input;

    private View strip;                 // HorizontalScrollView, inflated lazily
    private LinearLayout row;
    private final List<RecentMediaLoader.Item> items = new ArrayList<>();
    private boolean isHD;
    private boolean isViewOnce;
    private CharSequence originalHint;

    public PendingMediaController(@NonNull ViewStub stub, @NonNull ChatIconBarView iconBar,
                                  @NonNull EditText input) {
        this.stub = stub;
        this.iconBar = iconBar;
        this.input = input;
    }

    public boolean hasPending() { return !items.isEmpty(); }

    /**
     * v959: media from the attach sheet is staged above the input bar ONLY when the user has typed something
     * (before or while picking) or media is already staged (adding more). With an empty input bar the sheet's
     * own Send sends straight away, exactly like before.
     */
    public boolean shouldStage() {
        return !items.isEmpty() || android.text.TextUtils.getTrimmedLength(input.getText()) > 0;
    }

    /** Adds the sheet's picked items to the strip (de-duplicated by uri, capped). */
    public void stage(@NonNull List<RecentMediaLoader.Item> picked, @Nullable String sheetCaption,
                      boolean hd, boolean viewOnce) {
        if (picked.isEmpty()) return;
        for (RecentMediaLoader.Item it : picked) {
            if (items.size() >= MAX_STAGED) break;
            if (!containsUri(it)) items.add(it);
        }
        isHD = hd;
        isViewOnce = viewOnce;

        // Caption typed inside the sheet is not lost: it seeds the input if the user hasn't typed any.
        if (sheetCaption != null && !sheetCaption.isEmpty() && input.length() == 0) {
            input.setText(sheetCaption);
            input.setSelection(input.length());
        }
        if (originalHint == null) {
            originalHint = input.getHint();
            input.setHint("Add a caption…");
        }
        ensureStrip();
        rebuild();
        strip.setVisibility(View.VISIBLE);
        iconBar.setPendingMedia(true);
    }

    /**
     * If media is staged: clears the strip and sends it with {@code caption}.
     * @return true when the click was consumed (caller must NOT also send the text).
     */
    public boolean sendIfPending(@NonNull String caption, @NonNull Sender sender) {
        if (items.isEmpty()) return false;
        final List<RecentMediaLoader.Item> copy = new ArrayList<>(items);
        final boolean hd = isHD;
        final boolean vo = isViewOnce;
        clear();
        sender.send(copy, caption, hd, vo);
        return true;
    }

    /** Drops everything staged and restores the normal input state. */
    public void clear() {
        items.clear();
        if (row != null) row.removeAllViews();
        if (strip != null) strip.setVisibility(View.GONE);
        if (originalHint != null) {
            input.setHint(originalHint);
            originalHint = null;
        }
        iconBar.setPendingMedia(false);
    }

    private boolean containsUri(RecentMediaLoader.Item it) {
        for (RecentMediaLoader.Item x : items) if (x.uri.equals(it.uri)) return true;
        return false;
    }

    private void ensureStrip() {
        if (strip != null) return;
        strip = stub.inflate();
        row = strip.findViewById(R.id.pending_media_row);
    }

    private void rebuild() {
        row.removeAllViews();
        final Context ctx = row.getContext();
        final float d = ctx.getResources().getDisplayMetrics().density;
        final int size = Math.round(76 * d);
        final int gap = Math.round(6 * d);
        final int radius = Math.round(12 * d);
        final int badge = Math.round(22 * d);

        for (int i = 0; i < items.size(); i++) {
            final RecentMediaLoader.Item item = items.get(i);
            FrameLayout cell = new FrameLayout(ctx);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.setMarginEnd(gap);
            cell.setLayoutParams(lp);

            ImageView thumb = new ImageView(ctx);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cell.addView(thumb, new FrameLayout.LayoutParams(size, size));
            Glide.with(ctx).load(item.uri).override(size, size)
                    .transform(new CenterCrop(), new RoundedCorners(radius))
                    .into(thumb);

            if (item.isVideo) {
                ImageView play = new ImageView(ctx);
                play.setImageResource(R.drawable.ic_pending_video);
                play.setBackgroundResource(R.drawable.bg_pending_media_remove);
                int p = Math.round(4 * d);
                play.setPadding(p, p, p, p);
                FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(badge, badge, Gravity.BOTTOM | Gravity.START);
                plp.setMargins(Math.round(5 * d), 0, 0, Math.round(5 * d));
                cell.addView(play, plp);
            }

            ImageView remove = new ImageView(ctx);
            remove.setImageResource(R.drawable.ic_pending_remove);
            remove.setBackgroundResource(R.drawable.bg_pending_media_remove);
            int rp = Math.round(4 * d);
            remove.setPadding(rp, rp, rp, rp);
            remove.setContentDescription("Remove");
            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(badge, badge, Gravity.TOP | Gravity.END);
            rlp.setMargins(0, Math.round(4 * d), Math.round(4 * d), 0);
            remove.setOnClickListener(v -> removeItem(item));
            cell.addView(remove, rlp);

            row.addView(cell);
        }
    }

    private void removeItem(RecentMediaLoader.Item item) {
        items.remove(item);
        if (items.isEmpty()) clear(); else rebuild();
    }
}
