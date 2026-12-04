package com.callx.app.videonote;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.net.Uri;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;

import com.callx.app.cache.UnifiedVideoCacheManager;
import com.callx.app.chat.R;
import com.callx.app.models.Message;
import com.callx.app.utils.ExoPlayerPool;
import com.callx.app.utils.VideoNote;

import java.io.File;
import java.util.WeakHashMap;

/**
 * In-place playback of a circular video note.
 *
 * Tap Play -> the circle grows ~1.3x around its own centre (so neighbouring
 * messages stay visible), plays inside the same circle, tap = pause/resume,
 * when playback ends the circle shrinks back; tapping again replays.
 *
 * PERF:
 *  - ONE overlay + ONE pooled ExoPlayer per activity, created on first play
 *    (the chat list never holds a player - bubbles stay static canvas thumbs).
 *  - The grow animation is a pure GPU transform (scaleX/scaleY/translation on
 *    a hardware layer): zero relayout of the RecyclerView or the bubble.
 *  - The bubble's already-decoded thumbnail bitmap is reused as the first
 *    frame (no extra decode), and is removed on the first rendered frame.
 *  - Remote notes stream through the shared CHAT SimpleCache; the sender's
 *    own local file is played straight from disk.
 *  - Progress ring updates through Choreographer only while playing.
 */
public final class VideoNotePlayerOverlay {

    private static final WeakHashMap<Activity, VideoNotePlayerOverlay> MAP = new WeakHashMap<>();

    /** @return true if the overlay took over the tap. */
    public static boolean play(@NonNull Context ctx, @NonNull Message m, @Nullable Rect srcOnScreen,
                               @Nullable Bitmap thumb) {
        if (srcOnScreen == null || srcOnScreen.width() <= 0) return false;
        Activity a = unwrap(ctx);
        if (a == null) return false;
        VideoNotePlayerOverlay o = MAP.get(a);
        if (o == null) { o = new VideoNotePlayerOverlay(a); MAP.put(a, o); }
        return o.start(m, srcOnScreen, thumb);
    }

    @Nullable
    private static Activity unwrap(Context c) {
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) return (Activity) c;
            c = ((ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    // ───────────────────────────────────────────────────────────────────
    private final Activity act;
    private final float d;
    private final ViewGroup content;

    private FrameLayout catcher, holder, clipCircle;
    private ImageView thumbView, glyph;
    private TextureView texture;
    private VideoNoteRingView ring;

    @Nullable private ExoPlayer player;
    @Nullable private Player.Listener listener;
    private boolean showing, closing;
    private long fallbackDurMs;
    private String currentId;

    private VideoNotePlayerOverlay(Activity a) {
        this.act = a;
        this.d = a.getResources().getDisplayMetrics().density;
        this.content = a.findViewById(android.R.id.content);
        if (a instanceof LifecycleOwner) {
            ((LifecycleOwner) a).getLifecycle().addObserver(new DefaultLifecycleObserver() {
                @Override public void onStop(@NonNull LifecycleOwner o) { removeNow(); }
                @Override public void onDestroy(@NonNull LifecycleOwner o) { removeNow(); MAP.remove(act); }
            });
        }
    }

    private int dp(float v) { return Math.round(v * d); }

    private void ensureBuilt() {
        if (catcher != null) return;
        catcher = new FrameLayout(act);
        catcher.setClickable(true);
        catcher.setOnClickListener(v -> close());

        holder = new FrameLayout(act);
        holder.setClickable(true);
        holder.setOnClickListener(v -> togglePause());

        clipCircle = new FrameLayout(act);
        clipCircle.setBackgroundColor(0xFF14101C);
        clipCircle.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setOval(0, 0, v.getWidth(), v.getHeight()); }
        });
        clipCircle.setClipToOutline(true);

        texture = new TextureView(act);
        clipCircle.addView(texture, new FrameLayout.LayoutParams(-1, -1));
        CircleVideoFit.keepCovered(texture, () -> player);   // cover-crop, not stretch, inside the circle

        thumbView = new ImageView(act);
        thumbView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        clipCircle.addView(thumbView, new FrameLayout.LayoutParams(-1, -1));

        glyph = new ImageView(act);
        glyph.setImageResource(R.drawable.ic_play);
        glyph.setColorFilter(Color.WHITE);
        glyph.setBackground(VideoNoteRingView.oval(0x66000000));
        int gp = dp(14);
        glyph.setPadding(gp, gp, gp, gp);
        glyph.setVisibility(View.GONE);
        clipCircle.addView(glyph, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));

        final int pad = dp(5);
        holder.addView(clipCircle, new FrameLayout.LayoutParams(-1, -1));
        ((FrameLayout.LayoutParams) clipCircle.getLayoutParams()).setMargins(pad, pad, pad, pad);
        ring = new VideoNoteRingView(act, 3f);
        ring.setTrackVisible(false);
        holder.addView(ring, new FrameLayout.LayoutParams(-1, -1));

        catcher.addView(holder, new FrameLayout.LayoutParams(10, 10));
    }

    private boolean start(@NonNull Message m, @NonNull Rect src, @Nullable Bitmap thumb) {
        if (showing && !closing) { close(); return true; }          // tap again while open -> shrink back
        if (closing) removeNow();
        ensureBuilt();

        final Object src0 = resolveSource(m);
        if (src0 == null) return false;

        showing = true;
        closing = false;
        currentId = m.messageId != null ? m.messageId : m.id;
        fallbackDurMs = m.duration != null ? m.duration : 0L;

        final int pad = dp(5);
        final int size = src.width() + pad * 2;
        int[] loc = new int[2];
        content.getLocationOnScreen(loc);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) holder.getLayoutParams();
        lp.width = size;
        lp.height = size;
        lp.leftMargin = src.left - pad - loc[0];
        lp.topMargin = src.top - pad - loc[1];
        holder.setLayoutParams(lp);
        holder.setScaleX(1f);
        holder.setScaleY(1f);
        holder.setTranslationX(0f);
        holder.setTranslationY(0f);
        ring.setProgress(0f);
        glyph.setVisibility(View.GONE);
        if (thumb != null && !thumb.isRecycled()) {
            thumbView.setImageBitmap(thumb);
            thumbView.setVisibility(View.VISIBLE);
        } else {
            thumbView.setImageDrawable(null);
            thumbView.setVisibility(View.GONE);
        }

        if (catcher.getParent() == null) {
            content.addView(catcher, new FrameLayout.LayoutParams(-1, -1));
        }

        // ── player ──
        player = ExoPlayerPool.acquire(act);
        player.setRepeatMode(Player.REPEAT_MODE_OFF);
        player.setVolume(1f);
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true);
        player.setVideoTextureView(texture);
        // E2E note on a remote URL: the file is ciphertext, so the source is attached only after the envelope
        // is decrypted and the file is downloaded+decrypted into the media cache (see resolveEncryptedSource).
        final boolean deferSource = (src0 instanceof String)
                && m.mediaKeyEnc != null && !m.mediaKeyEnc.isEmpty();
        if (!deferSource) setPlayerSource(src0);
        listener = new Player.Listener() {
            @Override public void onVideoSizeChanged(@NonNull androidx.media3.common.VideoSize size) {
                CircleVideoFit.cover(texture, player);
            }
            @Override public void onRenderedFirstFrame() { thumbView.setVisibility(View.GONE); }
            @Override public void onPlaybackStateChanged(int s) { if (s == Player.STATE_ENDED) close(); }
            @Override public void onIsPlayingChanged(boolean playing) {
                glyph.setVisibility(playing || closing ? View.GONE : View.VISIBLE);
                if (playing) Choreographer.getInstance().postFrameCallback(frame);
            }
            @Override public void onPlayerError(@NonNull PlaybackException e) {
                Toast.makeText(act, "Video play nahi ho paya", Toast.LENGTH_SHORT).show();
                removeNow();
            }
        };
        player.addListener(listener);
        if (deferSource) {
            resolveEncryptedSource(m, (String) src0);   // prepare()/play happen once the source is attached
        } else {
            player.prepare();
            player.setPlayWhenReady(true);
        }

        // ── grow in place (GPU transform only) ──
        final float scale = VideoNote.EXPAND_SCALE;
        final float extra = (size * scale - size) / 2f;
        final int margin = dp(8);
        final int topLimit = dp(72);
        float tx = 0f, ty = 0f;
        float left = lp.leftMargin - extra, right = lp.leftMargin + size + extra;
        if (left < margin) tx = margin - left;
        else if (right > content.getWidth() - margin) tx = (content.getWidth() - margin) - right;
        float top = lp.topMargin - extra, bottom = lp.topMargin + size + extra;
        if (top < topLimit) ty = topLimit - top;
        else if (bottom > content.getHeight() - margin) ty = (content.getHeight() - margin) - bottom;

        holder.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        holder.animate().scaleX(scale).scaleY(scale).translationX(tx).translationY(ty)
                .setDuration(230).setInterpolator(new DecelerateInterpolator(1.6f))
                .withEndAction(() -> holder.setLayerType(View.LAYER_TYPE_NONE, null)).start();
        return true;
    }

    private void setPlayerSource(Object src) {
        if (player == null) return;
        if (src instanceof Uri) {
            player.setMediaItem(MediaItem.fromUri((Uri) src));
        } else {
            player.setMediaSource(new ProgressiveMediaSource.Factory(
                    UnifiedVideoCacheManager.getFactory(UnifiedVideoCacheManager.Module.CHAT))
                    .createMediaSource(MediaItem.fromUri((String) src)));
        }
    }

    private boolean stillShowing(@Nullable String id) {
        return showing && !closing && player != null && id != null && id.equals(currentId);
    }

    /**
     * Full-E2E video note: decrypt the key envelope off the UI thread; if it carries a ciphertext digest
     * ("fd") download + decrypt the file via MediaCache (plaintext cached under the URL, so the 2nd play and
     * the sender's own copy are instant) and play that file. An envelope without a digest is a legacy
     * thumbnail-only note - the video is plaintext, so it just streams as before.
     */
    private void resolveEncryptedSource(@NonNull Message m, @NonNull String url) {
        final String id = currentId;
        final Context app = act.getApplicationContext();
        final String enc = m.mediaKeyEnc;
        final String sender = m.senderId;
        com.callx.app.utils.E2eeDecryptExecutor.execute(sender, () -> {
            com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env = null;
            try {
                env = com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(app, enc, sender, id);
            } catch (Throwable ignored) { }
            final com.callx.app.utils.MediaE2ECrypto.KeyEnvelope fenv = env;
            act.runOnUiThread(() -> {
                if (!stillShowing(id)) return;
                if (fenv != null && fenv.fullDigest != null) {
                    final byte[] key = fenv.fullKey();
                    if (key == null) { failPlay(); return; }
                    com.callx.app.utils.MediaCache.get(app, url, key, fenv.fullDigest,
                            new com.callx.app.utils.MediaCache.Callback() {
                        @Override public void onReady(File f) {
                            if (!stillShowing(id)) return;
                            setPlayerSource(Uri.fromFile(f));
                            player.prepare();
                            player.setPlayWhenReady(true);
                        }
                        @Override public void onError(String reason) {
                            if (stillShowing(id)) failPlay();
                        }
                    });
                } else {
                    setPlayerSource(url);   // legacy plaintext note
                    player.prepare();
                    player.setPlayWhenReady(true);
                }
            });
        });
    }

    private void failPlay() {
        Toast.makeText(act, "Video play nahi ho paya", Toast.LENGTH_SHORT).show();
        removeNow();
    }

    /** local file/uri if it exists on disk, otherwise the remote URL string, otherwise null. */
    @Nullable
    private Object resolveSource(Message m) {
        String lp = m.mediaLocalPath;
        if (lp != null && !lp.isEmpty()) {
            Uri u = Uri.parse(lp);
            String sch = u.getScheme();
            if (sch == null) {
                File f = new File(lp);
                if (f.exists() && f.length() > 0) return Uri.fromFile(f);
            } else if ("file".equals(sch)) {
                File f = new File(u.getPath() != null ? u.getPath() : "");
                if (f.exists() && f.length() > 0) return u;
            }
        }
        String url = m.mediaUrl != null && !m.mediaUrl.isEmpty() ? m.mediaUrl : null;
        if (url == null) return null;
        if (url.startsWith("file://") || url.startsWith("/")) {
            return Uri.parse(url);
        }
        // Already-decrypted copy in the media cache (sender's own seeded copy, or an earlier/prefetched play).
        try {
            File cached = com.callx.app.utils.MediaCache.getCached(act.getApplicationContext(), url);
            if (cached != null && cached.length() > 0) return Uri.fromFile(cached);
        } catch (Throwable ignored) { }
        return url;
    }

    private void togglePause() {
        if (player == null || closing) return;
        if (player.isPlaying()) player.setPlayWhenReady(false);
        else player.setPlayWhenReady(true);
    }

    /** Shrink back to the normal size, then tear down. */
    private void close() {
        if (!showing || closing) return;
        closing = true;
        if (player != null) player.setPlayWhenReady(false);
        glyph.setVisibility(View.GONE);
        holder.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        holder.animate().cancel();
        holder.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
                .setDuration(190).setInterpolator(new DecelerateInterpolator(1.4f))
                .withEndAction(this::removeNow).start();
    }

    private void removeNow() {
        if (catcher == null) return;
        holder.animate().cancel();
        holder.setLayerType(View.LAYER_TYPE_NONE, null);
        Choreographer.getInstance().removeFrameCallback(frame);
        if (player != null) {
            try {
                if (listener != null) player.removeListener(listener);
                player.clearVideoTextureView(texture);
            } catch (Exception ignored) {}
            ExoPlayerPool.release(player);
            player = null;
            listener = null;
        }
        thumbView.setImageDrawable(null);
        if (catcher.getParent() != null) ((ViewGroup) catcher.getParent()).removeView(catcher);
        showing = false;
        closing = false;
    }

    private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
        @Override public void doFrame(long t) {
            if (player == null || closing) return;
            long dur = player.getDuration();
            if (dur <= 0) dur = fallbackDurMs;
            if (dur > 0) ring.setProgress(player.getCurrentPosition() / (float) dur);
            if (player.isPlaying()) Choreographer.getInstance().postFrameCallback(this);
        }
    };
}
