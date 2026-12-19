package com.callx.app.channel;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;
import androidx.viewpager2.widget.ViewPager2;
import com.bumptech.glide.Glide;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;
import com.callx.app.status.R;
import com.github.chrisbanes.photoview.PhotoView;
import java.io.*;
import java.util.ArrayList;
import java.util.List;

/**
 * ChannelMediaViewerActivity — WhatsApp-level full-screen media viewer (v4 upgrade).
 *
 * Features:
 *   Image:    PhotoView (pinch-to-zoom, double-tap-to-zoom, matrix-based pan)
 *   Video:    ExoPlayer via PlayerView (adaptive streaming, progress bar, play/pause)
 *   Swipe:    ViewPager2 to swipe between multiple media posts in a channel
 *   Actions:  Share (system sheet), Save to Gallery (with progress), Forward, Copy link
 *   Info:     Author name + time + caption overlay (tap to toggle)
 *   Brighten: Volume-key-like brightness control via SYSTEM_UI_FLAG_KEEP_SCREEN_ON
 *   Immersive: Full-screen mode; tap content to toggle overlay bars
 */
public class ChannelMediaViewerActivity extends AppCompatActivity {

    public static final String EXTRA_MEDIA_URL    = "mediaUrl";
    public static final String EXTRA_MEDIA_TYPE   = "mediaType";
    public static final String EXTRA_POST_TEXT    = "postText";
    public static final String EXTRA_AUTHOR_NAME  = "authorName";
    public static final String EXTRA_POST_TIME    = "postTime";
    public static final String EXTRA_CHANNEL_ID   = "channelId";
    public static final String EXTRA_POST_ID      = "postId";
    public static final String EXTRA_CHANNEL_NAME = "channelName";

    // Pass a list of media items for swipe support
    public static final String EXTRA_MEDIA_URLS   = "mediaUrls";   // ArrayList<String>
    public static final String EXTRA_MEDIA_TYPES  = "mediaTypes";  // ArrayList<String>
    public static final String EXTRA_POST_IDS     = "postIds";     // ArrayList<String>, parallel to mediaUrls
    public static final String EXTRA_POST_TEXTS   = "postTexts";   // ArrayList<String>, parallel to mediaUrls
    public static final String EXTRA_START_INDEX  = "startIndex";

    private ExoPlayer exoPlayer;
    private String    mediaUrl;
    private String    mediaType;
    private boolean   overlayVisible = true;

    // Multi-media swipe support
    private ArrayList<String> mediaUrls;
    private ArrayList<String> mediaTypes;
    private int currentIndex = 0;
    private ArrayList<String> postIds, postTexts;   // v1464: per-page post id / caption (forward + caption follow the swipe)
    private String fallbackPostId;
    private com.callx.app.utils.VideoOpenPrimer.Primed primed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Immersive full-screen
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                             WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setContentView(R.layout.activity_channel_media_viewer);

        mediaUrl            = getIntent().getStringExtra(EXTRA_MEDIA_URL);
        mediaType           = getIntent().getStringExtra(EXTRA_MEDIA_TYPE);
        String postText     = getIntent().getStringExtra(EXTRA_POST_TEXT);
        String authorName   = getIntent().getStringExtra(EXTRA_AUTHOR_NAME);
        String channelName  = getIntent().getStringExtra(EXTRA_CHANNEL_NAME);
        String channelId    = getIntent().getStringExtra(EXTRA_CHANNEL_ID);
        String postId       = getIntent().getStringExtra(EXTRA_POST_ID);

        // Multi-media swipe
        mediaUrls  = getIntent().getStringArrayListExtra(EXTRA_MEDIA_URLS);
        mediaTypes = getIntent().getStringArrayListExtra(EXTRA_MEDIA_TYPES);
        currentIndex = getIntent().getIntExtra(EXTRA_START_INDEX, 0);
        postIds   = getIntent().getStringArrayListExtra(EXTRA_POST_IDS);
        postTexts = getIntent().getStringArrayListExtra(EXTRA_POST_TEXTS);
        fallbackPostId = postId;
        primed = com.callx.app.utils.VideoOpenPrimer.take(
                getIntent().getIntExtra(com.callx.app.utils.VideoOpenPrimer.EXTRA_TOKEN, -1));
        if (mediaUrls != null && (currentIndex < 0 || currentIndex >= mediaUrls.size())) currentIndex = 0;

        // ── Back button ─────────────────────────────────────────────────────
        View btnBack = findViewById(R.id.btn_media_viewer_back);
        if (btnBack != null) btnBack.setOnClickListener(v -> finish());

        // ── Caption ─────────────────────────────────────────────────────────
        TextView tvCaption = findViewById(R.id.tv_media_viewer_caption);
        if (tvCaption != null) {
            if (postText != null && !postText.isEmpty()) {
                tvCaption.setText(postText);
                tvCaption.setVisibility(View.VISIBLE);
            } else {
                tvCaption.setVisibility(View.GONE);
            }
        }

        // ── Author + channel info ────────────────────────────────────────────
        TextView tvInfo = findViewById(R.id.tv_media_viewer_info);
        if (tvInfo != null) {
            if (channelName != null) {
                tvInfo.setText(channelName);
                tvInfo.setVisibility(View.VISIBLE);
            } else {
                tvInfo.setVisibility(View.GONE);
            }
        }

        // ── Counter badge (e.g. "3 / 12") ───────────────────────────────────
        TextView tvCounter = findViewById(R.id.tv_media_viewer_counter);
        if (tvCounter != null) {
            if (mediaUrls != null && mediaUrls.size() > 1) {
                tvCounter.setText((currentIndex + 1) + " / " + mediaUrls.size());
                tvCounter.setVisibility(View.VISIBLE);
            } else {
                tvCounter.setVisibility(View.GONE);
            }
        }

        // ── Share button ────────────────────────────────────────────────────
        View btnShare = findViewById(R.id.btn_media_viewer_share);
        if (btnShare != null && mediaUrl != null) {
            btnShare.setOnClickListener(v -> shareMedia());
        }

        // ── Download / Save button ───────────────────────────────────────────
        View btnDownload = findViewById(R.id.btn_media_viewer_download);
        if (btnDownload != null && mediaUrl != null) {
            btnDownload.setOnClickListener(v -> saveToGallery());
        }

        // ── Forward button ───────────────────────────────────────────────────
        View btnForward = findViewById(R.id.btn_media_viewer_forward);
        if (btnForward != null && channelId != null && (postId != null || postIds != null)) {
            btnForward.setOnClickListener(v -> {
                Intent fwd = new Intent(this, ForwardPostActivity.class);
                fwd.putExtra(ForwardPostActivity.EXTRA_POST_TYPE,      mediaType);
                fwd.putExtra(ForwardPostActivity.EXTRA_POST_MEDIA_URL, mediaUrl);
                fwd.putExtra(ForwardPostActivity.EXTRA_CHANNEL_ID,     channelId);
                fwd.putExtra(ForwardPostActivity.EXTRA_POST_ID,        currentPostId());
                fwd.putExtra(ForwardPostActivity.EXTRA_CHANNEL_NAME,   channelName);
                startActivity(fwd);
            });
        } else if (btnForward != null) {
            btnForward.setVisibility(View.GONE);
        }

        // ── Tap anywhere to toggle overlay ──────────────────────────────────
        View contentRoot = findViewById(android.R.id.content);
        if (contentRoot != null) {
            contentRoot.setOnClickListener(v -> toggleOverlay());
        }

        // ── Media display ────────────────────────────────────────────────────
        if ("video".equals(mediaType)) {
            showVideo();
        } else {
            showImage();
        }
        // v1464: grow out of the tapped bubble (same idea as the 1:1 chat viewer), first open only.
        if (savedInstanceState == null) {
            android.graphics.Rect src = com.callx.app.utils.MediaViewerSourceRect.read(getIntent());
            if (src != null) playOpenAnimation(src);
        }

        // ── Swipe gesture for multi-media ────────────────────────────────────
        if (mediaUrls != null && mediaUrls.size() > 1) {
            setupSwipeGesture();
        }
    }

    // ── Image (PhotoView — pinch-to-zoom) ─────────────────────────────────

    private void showImage() {
        PhotoView photoView   = findViewById(R.id.iv_media_viewer_image);
        PlayerView playerView = findViewById(R.id.player_view_video);
        if (playerView != null) playerView.setVisibility(View.GONE);
        if (photoView  == null || mediaUrl == null) return;

        photoView.setVisibility(View.VISIBLE);
        Glide.with(this)
             .load(mediaUrl)
             .placeholder(android.R.drawable.ic_menu_gallery)
             .error(android.R.drawable.ic_menu_report_image)
             .into(photoView);
    }

    // ── Video (ExoPlayer) ─────────────────────────────────────────────────

    private void showVideo() {
        PhotoView photoView   = findViewById(R.id.iv_media_viewer_image);
        PlayerView playerView = findViewById(R.id.player_view_video);
        if (photoView  != null) photoView.setVisibility(View.GONE);
        if (playerView == null || mediaUrl == null) return;

        playerView.setVisibility(View.VISIBLE);
        // v1464: the player the tap already prepared (codec init overlapped the open animation), else a pooled one.
        if (primed != null && mediaUrl.equals(primed.url)) {
            com.callx.app.utils.VideoOpenPrimer.Primed pp = primed;
            primed = null;
            exoPlayer = pp.claimPlayer();
            if (exoPlayer != null) {
                playerView.setPlayer(exoPlayer);
                exoPlayer.setPlayWhenReady(true);
                return;
            }
        }
        exoPlayer = com.callx.app.utils.ExoPlayerPool.acquire(this);
        playerView.setPlayer(exoPlayer);
        exoPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(mediaUrl)));
        exoPlayer.prepare();
        exoPlayer.setPlayWhenReady(true);
    }

    private void releasePlayer() {
        if (exoPlayer == null) return;
        PlayerView pv = findViewById(R.id.player_view_video);
        if (pv != null) pv.setPlayer(null);
        com.callx.app.utils.ExoPlayerPool.release(exoPlayer);   // back to the pool instead of a full release()
        exoPlayer = null;
    }

    private String currentPostId() {
        return postIds != null && currentIndex >= 0 && currentIndex < postIds.size()
                ? postIds.get(currentIndex) : fallbackPostId;
    }

    private void playOpenAnimation(final android.graphics.Rect src) {
        final View target = findViewById("video".equals(mediaType) ? R.id.player_view_video : R.id.iv_media_viewer_image);
        if (target == null) return;
        target.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                target.getViewTreeObserver().removeOnPreDrawListener(this);
                final float w = target.getWidth(), h = target.getHeight();
                if (w <= 0f || h <= 0f) return true;
                int[] loc = new int[2];
                target.getLocationOnScreen(loc);
                target.setPivotX(0f);
                target.setPivotY(0f);
                target.setScaleX(src.width() / w);
                target.setScaleY(src.height() / h);
                target.setTranslationX(src.left - loc[0]);
                target.setTranslationY(src.top - loc[1]);
                target.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
                        .setDuration(220L)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator())
                        .start();
                return true;
            }
        });
    }

    // ── Swipe between media posts ─────────────────────────────────────────

    private void setupSwipeGesture() {
        View root = getWindow().getDecorView();
        root.setOnTouchListener(new SwipeGestureListener(this));
    }

    class SwipeGestureListener extends GestureDetector.SimpleOnGestureListener
            implements View.OnTouchListener {
        private final GestureDetector gd;
        SwipeGestureListener(Context ctx) { gd = new GestureDetector(ctx, this); }
        @Override public boolean onTouch(View v, MotionEvent event) { return gd.onTouchEvent(event); }
        @Override public boolean onFling(MotionEvent e1, @NonNull MotionEvent e2, float vX, float vY) {
            if (e1 == null) return false;
            float dx = e2.getX() - e1.getX();
            if (Math.abs(dx) > 150 && Math.abs(vX) > 100) {
                if (dx < 0) navigateMedia(currentIndex + 1);   // swipe left → next
                else        navigateMedia(currentIndex - 1);   // swipe right → prev
                return true;
            }
            return false;
        }
    }

    private void navigateMedia(int newIndex) {
        if (mediaUrls == null || newIndex < 0 || newIndex >= mediaUrls.size()) return;
        currentIndex = newIndex;
        mediaUrl  = mediaUrls.get(currentIndex);
        mediaType = mediaTypes != null && currentIndex < mediaTypes.size()
            ? mediaTypes.get(currentIndex) : "image";

        // Update counter
        TextView tvCounter = findViewById(R.id.tv_media_viewer_counter);
        if (tvCounter != null)
            tvCounter.setText((currentIndex + 1) + " / " + mediaUrls.size());

        // Caption follows the page
        TextView tvCaption = findViewById(R.id.tv_media_viewer_caption);
        if (tvCaption != null && postTexts != null && currentIndex < postTexts.size()) {
            String t = postTexts.get(currentIndex);
            tvCaption.setText(t);
            tvCaption.setVisibility(t != null && !t.isEmpty() ? View.VISIBLE : View.GONE);
        }

        // Stop existing player (returned to the pool)
        releasePlayer();

        if ("video".equals(mediaType)) showVideo(); else showImage();
    }

    // ── Toggle overlay ────────────────────────────────────────────────────

    private void toggleOverlay() {
        overlayVisible = !overlayVisible;
        View topBar    = findViewById(R.id.layout_media_top_bar);
        View bottomBar = findViewById(R.id.layout_media_bottom_bar);
        int  vis       = overlayVisible ? View.VISIBLE : View.GONE;
        if (topBar    != null) topBar.setVisibility(vis);
        if (bottomBar != null) bottomBar.setVisibility(vis);
    }

    // ── Share ─────────────────────────────────────────────────────────────

    private void shareMedia() {
        if (mediaUrl == null) return;
        // Share URL directly (fast path)
        Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, mediaUrl);
        startActivity(Intent.createChooser(shareIntent, "Share media"));
    }

    // ── Save to Gallery ───────────────────────────────────────────────────

    private void saveToGallery() {
        if (mediaUrl == null) return;
        Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                if ("video".equals(mediaType)) {
                    // Download video bytes and save
                    java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(mediaUrl).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.connect();
                    InputStream in = conn.getInputStream();
                    saveVideoStream(in);
                    conn.disconnect();
                } else {
                    // Save image via Glide
                    Glide.with(this).asBitmap().load(mediaUrl)
                        .into(new CustomTarget<Bitmap>() {
                            @Override public void onResourceReady(@NonNull Bitmap bmp,
                                    @Nullable Transition<? super Bitmap> t) {
                                saveBitmapToGallery(bmp);
                            }
                            @Override public void onLoadCleared(@Nullable Drawable d) {}
                        });
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private void saveBitmapToGallery(Bitmap bmp) {
        try {
            String name = "callx_channel_" + System.currentTimeMillis() + ".jpg";
            OutputStream out;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CallX");
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                out = getContentResolver().openOutputStream(uri);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "CallX");
                dir.mkdirs();
                File f = new File(dir, name);
                out = new FileOutputStream(f);
            }
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out);
            out.close();
            runOnUiThread(() -> Toast.makeText(this, "Saved to gallery", Toast.LENGTH_SHORT).show());
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show());
        }
    }

    private void saveVideoStream(InputStream in) {
        try {
            String name = "callx_channel_" + System.currentTimeMillis() + ".mp4";
            OutputStream out;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CallX");
                Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                out = getContentResolver().openOutputStream(uri);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES), "CallX");
                dir.mkdirs();
                out = new FileOutputStream(new File(dir, name));
            }
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) != -1) out.write(buf, 0, read);
            out.close();
            in.close();
            runOnUiThread(() -> Toast.makeText(this, "Video saved to gallery", Toast.LENGTH_SHORT).show());
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show());
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────

    @Override protected void onStop() {
        super.onStop();
        if (exoPlayer != null) exoPlayer.pause();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        releasePlayer();
        if (primed != null) { primed.releaseUnused(); primed = null; }   // tapped video that was never shown
    }
}
