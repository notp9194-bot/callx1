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
    private static long lastPickAt;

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

    /** One background thread for the cached-file lookups, so scrolling does not wait on the disk. */
    private static final java.util.concurrent.ExecutorService FILE_IO =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final int PRELOAD_AHEAD = 3;

    /** Downloaded or local file of a photo item. Safe off the main thread (touches no adapter maps). */
    private static java.io.File findFile(Context app, Map<String, Object> item) {
        final java.io.File cached = com.callx.app.utils.MediaCache.getCached(app, str(item, "url"));
        if (cached != null) return cached;
        String path = str(item, "localPath");
        if (path.startsWith("file://")) path = path.substring(7);
        if (path.isEmpty() || path.charAt(0) != '/') return null;
        final java.io.File f = new java.io.File(path);
        return f.isFile() && f.length() > 0 ? f : null;
    }

    /** What a row shows. A background answer is used when there is one, else the old direct lookup. */
    private static Object sourceFor(Context ctx, Map<String, Object> item, java.io.File found, int width) {
        final String url = str(item, "url"), thumb = str(item, "thumbUrl");
        final boolean video = "video".equals(str(item, "mediaType"));
        if (!video) {
            final java.io.File file = found != null && found.length() > 0 ? found
                    : MessagePagingAdapter.sentCellFile(ctx, item, url);
            if (file != null) return file;
        }
        if (!thumb.isEmpty()) return thumb;
        return video ? null : com.callx.app.utils.CloudinaryUploader.deriveLimitThumbUrl(url, width, "webp");
    }

    private static int rowHeight(Map<String, Object> item, int width) {
        return Math.round(width / Math.max(0.56f, Math.min(2f, MediaGroupLayout.aspectOf(item))));
    }

    /** Long-press and drag changes brightness in the list too. */
    private static View withHoldDrag(Context ctx, Dialog dialog, View content) {
        final com.callx.app.utils.HoldDragAdjuster adjuster = new com.callx.app.utils.HoldDragAdjuster(
                dialog.getWindow(), new com.callx.app.utils.HoldDragAdjuster.Host() {
            @Override public boolean enabled() { return true; }
            @Override public boolean isVideo() { return false; }
            @Override public void onPlainLongPress() {}
        });
        FrameLayout frame = new FrameLayout(ctx) {
            @Override public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
                return adjuster.dispatch(ev, e -> super.dispatchTouchEvent(e));
            }
        };
        frame.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        return frame;
    }

    private static void dismiss() {
        final Dialog d = current;
        current = null;
        if (d != null) try { d.dismiss(); } catch (Exception ignored) { }
    }

    /**
     * v1533 FIX: in full screen mode a normal dialog window brought the system bars back, so on close they hid
     * again and the chat's header / input bar / list re-laid out. Give the dialog the chat's full screen state,
     * and keep it non-focusable until that is applied so the bars never flash.
     */
    @SuppressWarnings("deprecation")
    private static void showLikeHost(Context ctx, Dialog dialog) {
        final android.view.Window window = dialog.getWindow();
        final android.view.Window host = ctx instanceof android.app.Activity
                ? ((android.app.Activity) ctx).getWindow() : null;
        final int flags = host != null ? host.getDecorView().getSystemUiVisibility() : 0;
        if (window == null || (flags & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {   // normal mode: unchanged
            dialog.show();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            final WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.layoutInDisplayCutoutMode = host.getAttributes().layoutInDisplayCutoutMode;
            window.setAttributes(attrs);
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.getDecorView().setSystemUiVisibility(flags);
        dialog.show();
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            final android.view.WindowInsetsController c = window.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(android.view.WindowInsets.Type.systemBars());
            }
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
    }

    /** @return false when a list makes no sense (fewer than two photos / videos) - open the viewer directly. */
    public static boolean show(Context ctx, MessagePagingAdapter adapter, Message m, boolean own, int tappedIndex,
                               OnPick onPick) {
        final List<Integer> rows = new ArrayList<>();
        for (int i = 0; i < m.mediaItems.size(); i++) if (isVisual(m.mediaItems.get(i))) rows.add(i);
        if (rows.size() < 2) return false;
        if (current != null && current.isShowing()) return true;

        final List<Map<String, Object>> items = m.mediaItems;
        final float dp = ctx.getResources().getDisplayMetrics().density;
        final int width = ctx.getResources().getDisplayMetrics().widthPixels;
        // Follow the app's current light / dark mode.
        final boolean dark = (ctx.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        final int pageColor = dark ? Color.BLACK : Color.WHITE;
        final int textColor = dark ? Color.WHITE : 0xFF111111;
        final Dialog dialog = new Dialog(ctx, dark ? android.R.style.Theme_Black_NoTitleBar
                : android.R.style.Theme_Light_NoTitleBar);

        final LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pageColor);

        final TextView title = new TextView(ctx);
        final String who = own ? "You" : (m.senderName != null ? m.senderName : "");
        final CharSequence when = m.timestamp != null
                ? android.text.format.DateUtils.formatDateTime(ctx, m.timestamp,
                        android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_TIME)
                : "";
        title.setText("\u2190  " + (who.isEmpty() ? "" : who + "  \u00b7  ") + rows.size() + " media\n" + when);
        title.setTextColor(textColor);
        title.setTextSize(16f);
        title.setPadding((int) (16 * dp), (int) (12 * dp), (int) (16 * dp), (int) (12 * dp));
        title.setOnClickListener(v -> dismiss());
        root.addView(title);

        final RecyclerView list = new com.callx.app.chat.performance.FastFlingRecyclerView(ctx);   // v1532: same glide as the chat list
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
        // Look every photo's file up once, off the main thread, starting at the tapped row.
        final java.util.concurrent.ConcurrentHashMap<Integer, java.io.File> files =
                new java.util.concurrent.ConcurrentHashMap<>();
        final int start = Math.max(0, rows.indexOf(tappedIndex));
        final List<Map<String, Object>> visual = new ArrayList<>();
        for (int row : rows) visual.add(items.get(row));
        final Context app = ctx.getApplicationContext();
        FILE_IO.execute(() -> {
            for (int n = 0; n < visual.size(); n++) {
                final int p = (start + n) % visual.size();
                if ("video".equals(str(visual.get(p), "mediaType"))) continue;
                final java.io.File f = findFile(app, visual.get(p));
                if (f != null) files.put(p, f);
            }
        });
        // Load the next few rows (in the scroll direction) into Glide's cache before they appear.
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            private int lastEdge = -1;
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (dy == 0) return;
                final int step = dy > 0 ? 1 : -1;
                final int edge = dy > 0 ? lm.findLastVisibleItemPosition() : lm.findFirstVisibleItemPosition();
                if (edge == RecyclerView.NO_POSITION || edge == lastEdge) return;
                lastEdge = edge;
                for (int n = 1; n <= PRELOAD_AHEAD; n++) {
                    final int p = edge + step * n;
                    if (p < 0 || p >= visual.size()) break;
                    final Map<String, Object> item = visual.get(p);
                    final Object source = sourceFor(rv.getContext(), item, files.get(p), width);
                    if (source == null) continue;
                    final int height = rowHeight(item, width);
                    // Same size and transform as the row, so the bind hits the memory cache.
                    Glide.with(rv).load(source).override(width, height).centerCrop()
                            .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC).preload(width, height);
                }
            }
        });
        list.setAdapter(new RecyclerView.Adapter<Holder>() {
            @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
                final Holder h = new Holder(parent.getContext(), dp, dark, textColor);
                h.frame.setOnClickListener(v -> {
                    final int p = h.getBindingAdapterPosition();
                    final long now = android.os.SystemClock.uptimeMillis();
                    if (p == RecyclerView.NO_POSITION || now - lastPickAt < 700L) return;   // v1530: no double open
                    lastPickAt = now;
                    onPick.onPick(rows.get(p));
                });
                return h;
            }

            @Override public void onBindViewHolder(@NonNull Holder h, int position) {
                final Map<String, Object> item = items.get(rows.get(position));
                // Height is known before the image arrives, so the list never jumps.
                final int height = rowHeight(item, width);
                h.frame.getLayoutParams().height = height;
                final String thumb = str(item, "thumbUrl");
                final boolean video = "video".equals(str(item, "mediaType"));
                final Object source = sourceFor(h.image.getContext(), item, files.get(position), width);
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

        // v1530: at the top swipe down to close, at the bottom swipe up to close
        dialog.setContentView(withHoldDrag(ctx, dialog, new SwipeToClose(ctx, root, list, MediaAlbumDialog::dismiss)));
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        }
        // v1530: the message was deleted while the list is open -> close it
        final String id = m.messageId != null ? m.messageId : m.id;
        final kotlin.jvm.functions.Function0<kotlin.Unit> watchDelete = () -> {
            for (Message x : adapter.snapshot().getItems()) {
                if (x != null && id != null && id.equals(x.messageId != null ? x.messageId : x.id)) {
                    if (Boolean.TRUE.equals(x.deleted)) dismiss();
                    break;
                }
            }
            return kotlin.Unit.INSTANCE;
        };
        adapter.addOnPagesUpdatedListener(watchDelete);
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
            adapter.removeOnPagesUpdatedListener(watchDelete);
            list.setAdapter(null);
            if (ctx instanceof ComponentActivity) ((ComponentActivity) ctx).getLifecycle().removeObserver(closeWithHost);
            if (current == dialog) current = null;
        });
        final android.view.Window w = dialog.getWindow();
        if (w != null) {
            // System bars in the page colour; dark icons on the light page where Android supports it.
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(pageColor);
            int ui = w.getDecorView().getSystemUiVisibility();
            if (!dark && android.os.Build.VERSION.SDK_INT >= 23) ui |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                w.setNavigationBarColor(pageColor);
                if (!dark) ui |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            w.getDecorView().setSystemUiVisibility(ui);
        }
        current = dialog;
        showLikeHost(ctx, dialog);
        return true;
    }

    /** Drags the whole screen away only when the gesture STARTS with the list already at that edge. */
    private static final class SwipeToClose extends FrameLayout {
        private final View content;
        private final RecyclerView list;
        private final Runnable close;
        private final int slop;
        private float downX, downY;
        private boolean atTop, atBottom;
        private int direction;   // +1 dragging down, -1 dragging up, 0 not dragging
        private android.view.VelocityTracker velocity;   // v1531: flick to close

        SwipeToClose(Context ctx, View content, RecyclerView list, Runnable close) {
            super(ctx);
            this.content = content;
            this.list = list;
            this.close = close;
            slop = android.view.ViewConfiguration.get(ctx).getScaledTouchSlop();
            addView(content, new LayoutParams(-1, -1));
        }

        @Override public boolean onInterceptTouchEvent(android.view.MotionEvent e) {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    direction = 0;
                    releaseVelocity();
                    velocity = android.view.VelocityTracker.obtain();
                    velocity.addMovement(e);
                    atTop = !list.canScrollVertically(-1);
                    atBottom = !list.canScrollVertically(1);
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (velocity != null) velocity.addMovement(e);
                    final float dy = e.getY() - downY;
                    if (e.getPointerCount() == 1 && Math.abs(dy) > slop && Math.abs(dy) > Math.abs(e.getX() - downX)
                            && ((dy > 0 && atTop) || (dy < 0 && atBottom))) {
                        direction = dy > 0 ? 1 : -1;
                        content.setLayerType(View.LAYER_TYPE_HARDWARE, null);   // v1531: fade without per-frame redraw
                        return true;
                    }
                    break;
                default:
                    break;
            }
            return false;
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            if (direction == 0) return false;
            final float moved = direction * Math.max(0f, direction * (e.getY() - downY));
            if (velocity != null) velocity.addMovement(e);
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_MOVE:
                    content.setTranslationY(moved);
                    content.setAlpha(1f - Math.min(0.6f, Math.abs(moved) / getHeight()));
                    break;
                case android.view.MotionEvent.ACTION_UP:
                    final float density = getResources().getDisplayMetrics().density;
                    float speed = 0f;   // px/s along the drag direction
                    if (velocity != null) {
                        velocity.computeCurrentVelocity(1000);
                        speed = direction * velocity.getYVelocity();
                    }
                    final boolean flick = speed > 900f * density && Math.abs(moved) > 24f * density;
                    if (flick || (Math.abs(moved) > 110f * density && speed > -300f * density)) {
                        content.animate().translationY(direction * getHeight()).alpha(0f).setDuration(160L)
                                .withEndAction(close).start();
                    } else {
                        settleBack();
                    }
                    direction = 0;
                    releaseVelocity();
                    break;
                case android.view.MotionEvent.ACTION_CANCEL:
                    settleBack();
                    direction = 0;
                    releaseVelocity();
                    break;
                default:
                    break;
            }
            return true;
        }

        private void releaseVelocity() {
            if (velocity != null) velocity.recycle();
            velocity = null;
        }

        @Override protected void onDetachedFromWindow() {
            releaseVelocity();
            super.onDetachedFromWindow();
        }

        private void settleBack() {
            content.animate().translationY(0f).alpha(1f).setDuration(180L)
                    .withEndAction(() -> content.setLayerType(View.LAYER_TYPE_NONE, null)).start();
        }
    }

    private static final class Holder extends RecyclerView.ViewHolder {
        final FrameLayout frame;
        final ImageView image;
        final TextView badge, caption;

        Holder(Context ctx, float dp, boolean dark, int textColor) {
            super(new LinearLayout(ctx));
            final LinearLayout row = (LinearLayout) itemView;
            row.setOrientation(LinearLayout.VERTICAL);
            row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setPadding(0, 0, 0, (int) (20 * dp));   // gap between two media
            frame = new FrameLayout(ctx);
            image = new ImageView(ctx);
            image.setBackgroundColor(dark ? 0xFF222222 : 0xFFE9EDEF);
            frame.addView(image, new FrameLayout.LayoutParams(-1, -1));
            badge = new TextView(ctx);
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(14f);
            badge.setBackgroundColor(0x99000000);
            badge.setPadding((int) (10 * dp), (int) (6 * dp), (int) (10 * dp), (int) (6 * dp));
            frame.addView(badge, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
            row.addView(frame, new LinearLayout.LayoutParams(-1, 0));
            caption = new TextView(ctx);
            caption.setTextColor(textColor);
            caption.setTextSize(15f);
            caption.setPadding((int) (12 * dp), (int) (8 * dp), (int) (12 * dp), (int) (6 * dp));
            row.addView(caption, new LinearLayout.LayoutParams(-1, -2));
        }
    }
}
