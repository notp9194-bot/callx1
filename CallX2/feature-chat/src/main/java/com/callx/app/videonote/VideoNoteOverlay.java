package com.callx.app.videonote;

import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.view.PreviewView;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import com.callx.app.chat.R;
import com.callx.app.utils.AppBgExecutor;
import com.callx.app.utils.ExoPlayerPool;
import com.callx.app.utils.VideoNote;
import com.callx.app.utils.VideoNoteTrimmer;
import com.callx.app.views.VideoTrimFilmstripView;

import java.io.File;

/**
 * Full-screen circular recorder + preview/trim UI, drawn ON the chat screen
 * (a view added to the activity content) - no Activity launch, no window
 * transition, so a swipe-up shows the camera as fast as the view tree can
 * attach. Built programmatically once (prewarm) and reused for every note.
 *
 * Screens (matches the design board): 2/3 recording (circle live preview,
 * timer, flash / pause / stop / flip), 4 preview (play + timer), 5 trim in
 * the circle (filmstrip), then send.
 */
public final class VideoNoteOverlay implements VideoNoteRecorder.Callback {

    public interface Listener {
        /** file is a finished (already trimmed) local mp4. Main thread. */
        void onSend(@NonNull File file, long durationMs);
    }

    private enum State { HIDDEN, RECORDING, PREVIEW }

    private static final int BG = 0xE60B0712;
    private static final int PURPLE = VideoNoteRingView.PURPLE;

    private final AppCompatActivity act;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final float d;

    private State state = State.HIDDEN;

    // views (built once)
    private FrameLayout root;
    private TextView timerPill, hintPill, durPill;
    private FrameLayout ringFrame, circleHost;
    private PreviewView previewView;
    private TextureView textureView;
    private ImageView playGlyph, btnClose, btnFlash, btnPause, btnFlip, btnDelete, btnSend;
    private View btnStop;
    private VideoNoteRingView ring;
    private LinearLayout recordControls;
    private LinearLayout previewControls;
    private VideoTrimFilmstripView trimStrip;

    // runtime
    @Nullable private VideoNoteRecorder recorder;
    @Nullable private OnBackPressedCallback backCb;
    @Nullable private ExoPlayer player;
    @Nullable private Player.Listener playerListener;
    @Nullable private File clip;
    private long clipMs;
    private long trimStart, trimEnd;
    private long lastShownSec = -1;
    private boolean autoStart;
    private boolean sendingOrClosed;

    public VideoNoteOverlay(@NonNull AppCompatActivity act, @NonNull Listener l) {
        this.act = act;
        this.listener = l;
        this.d = act.getResources().getDisplayMetrics().density;
    }

    public boolean isShowing() { return state != State.HIDDEN; }

    private int dp(float v) { return Math.round(v * d); }

    // ── build ───────────────────────────────────────────────────────────
    public void prewarm() {
        ensureBuilt();
        VideoNoteRecorder.prewarmKit();   // Preview/Recorder/VideoCapture built before the first swipe
    }

    private void ensureBuilt() {
        if (root != null) return;

        final int screenW = act.getResources().getDisplayMetrics().widthPixels;
        final int circle = Math.min(Math.round(screenW * 0.78f), dp(310));
        final int pad = dp(8);
        final int frame = circle + pad * 2;

        root = new FrameLayout(act);
        root.setBackgroundColor(BG);
        root.setClickable(true);
        root.setFocusable(true);

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // top pills (timer in record state, "drag to trim" hint in preview)
        FrameLayout pills = new FrameLayout(act);
        timerPill = pill("00:00:00");
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(0xFFFF3B30);
        dot.setSize(dp(8), dp(8));
        timerPill.setCompoundDrawablesWithIntrinsicBounds(dot, null, null, null);
        timerPill.setCompoundDrawablePadding(dp(8));
        hintPill = pill("\u2702  Drag to trim video");
        hintPill.setVisibility(View.GONE);
        pills.addView(timerPill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        pills.addView(hintPill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(frame, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.bottomMargin = dp(14);
        col.addView(pills, plp);

        // circle + ring + close
        ringFrame = new FrameLayout(act);
        circleHost = new FrameLayout(act);
        circleHost.setBackground(VideoNoteRingView.oval(0xFF14101C));
        circleHost.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setOval(0, 0, v.getWidth(), v.getHeight()); }
        });
        circleHost.setClipToOutline(true);

        previewView = new PreviewView(act);
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        circleHost.addView(previewView, new FrameLayout.LayoutParams(-1, -1));

        textureView = new TextureView(act);
        textureView.setVisibility(View.GONE);
        circleHost.addView(textureView, new FrameLayout.LayoutParams(-1, -1));
        CircleVideoFit.keepCovered(textureView, () -> player);   // cover-crop, not stretch, inside the circle

        playGlyph = new ImageView(act);
        playGlyph.setImageResource(R.drawable.ic_play);
        playGlyph.setColorFilter(Color.WHITE);
        playGlyph.setBackground(VideoNoteRingView.oval(0x66000000));
        int gp = dp(18);
        playGlyph.setPadding(gp, gp, gp, gp);
        playGlyph.setVisibility(View.GONE);
        circleHost.addView(playGlyph, new FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER));
        circleHost.setOnClickListener(v -> { if (state == State.PREVIEW) togglePlay(); });

        ringFrame.addView(circleHost, new FrameLayout.LayoutParams(circle, circle, Gravity.CENTER));
        ring = new VideoNoteRingView(act, 3.5f);
        ringFrame.addView(ring, new FrameLayout.LayoutParams(-1, -1));

        btnClose = roundBtn(R.drawable.ic_close, 0x66000000, 36, 9);
        btnClose.setOnClickListener(v -> onCloseTapped());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP | Gravity.END);
        clp.topMargin = dp(2);
        clp.rightMargin = dp(2);
        ringFrame.addView(btnClose, clp);
        col.addView(ringFrame, new LinearLayout.LayoutParams(frame, frame));

        // record controls
        recordControls = new LinearLayout(act);
        recordControls.setOrientation(LinearLayout.HORIZONTAL);
        recordControls.setGravity(Gravity.CENTER);
        btnFlash = roundBtn(R.drawable.ic_camera_flash_off, 0x55FFFFFF, 48, 12);
        btnPause = roundBtn(R.drawable.ic_pause, 0x55FFFFFF, 48, 12);
        btnFlip = roundBtn(R.drawable.ic_flip_camera, 0x55FFFFFF, 48, 12);
        FrameLayout stopWrap = new FrameLayout(act);
        GradientDrawable stopBg = new GradientDrawable();
        stopBg.setShape(GradientDrawable.OVAL);
        stopBg.setColor(0xFF1B1030);
        stopBg.setStroke(dp(3), PURPLE);
        stopWrap.setBackground(stopBg);
        View stopSq = new View(act);
        GradientDrawable sq = new GradientDrawable();
        sq.setShape(GradientDrawable.RECTANGLE);
        sq.setCornerRadius(dp(6));
        sq.setColor(0xFFFF3B30);
        stopSq.setBackground(sq);
        stopWrap.addView(stopSq, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        btnStop = stopWrap;
        pressScale(btnStop);
        btnFlash.setOnClickListener(v -> onFlash());
        btnPause.setOnClickListener(v -> onPause());
        btnStop.setOnClickListener(v -> { if (recorder != null && recorder.isRecording()) recorder.stop(); });
        btnFlip.setOnClickListener(v -> onFlip());
        addCtl(recordControls, btnFlash, 48, 14);
        addCtl(recordControls, btnPause, 48, 14);
        addCtl(recordControls, btnStop, 72, 14);
        addCtl(recordControls, btnFlip, 48, 0);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(frame, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(22);
        col.addView(recordControls, rlp);

        // preview controls: trim strip + delete / duration / send
        previewControls = new LinearLayout(act);
        previewControls.setOrientation(LinearLayout.VERTICAL);
        previewControls.setVisibility(View.GONE);
        trimStrip = new VideoTrimFilmstripView(act);
        previewControls.addView(trimStrip, new LinearLayout.LayoutParams(-1, dp(56)));
        FrameLayout actions = new FrameLayout(act);
        btnDelete = roundBtn(R.drawable.ic_delete, 0x55FFFFFF, 48, 12);
        btnDelete.setOnClickListener(v -> onCloseTapped());
        durPill = pill("00:00 / 00:00");
        btnSend = roundBtn(R.drawable.ic_send, PURPLE, 56, 15);
        btnSend.setOnClickListener(v -> onSendTapped());
        actions.addView(btnDelete, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START | Gravity.CENTER_VERTICAL));
        actions.addView(durPill, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        actions.addView(btnSend, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.END | Gravity.CENTER_VERTICAL));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, -2);
        alp.topMargin = dp(18);
        previewControls.addView(actions, alp);
        LinearLayout.LayoutParams plc = new LinearLayout.LayoutParams(frame, ViewGroup.LayoutParams.WRAP_CONTENT);
        plc.topMargin = dp(18);
        col.addView(previewControls, plc);

        trimStrip.setOnTrimChangeListener(new VideoTrimFilmstripView.OnTrimChangeListener() {
            @Override public void onTrimChanged(long s, long e, boolean fromUser) {
                boolean startMoved = s != trimStart;
                trimStart = s; trimEnd = e;
                if (fromUser && player != null) {
                    player.setPlayWhenReady(false);
                    player.seekTo(startMoved ? s : Math.max(s, e - 400));
                    playGlyph.setVisibility(View.VISIBLE);
                }
                updateDurPill(0);
            }
            @Override public void onTrimTouchEnd(long s, long e) {
                if (player != null) player.seekTo(s);
            }
        });
    }

    private TextView pill(String text) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(13f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(7), dp(14), dp(7));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(20));
        g.setColor(0x80000000);
        t.setBackground(g);
        return t;
    }

    private ImageView roundBtn(int icon, int bg, int sizeDp, int padDp) {
        ImageView v = new ImageView(act);
        v.setImageResource(icon);
        v.setColorFilter(Color.WHITE);
        v.setBackground(VideoNoteRingView.oval(bg));
        int p = dp(padDp);
        v.setPadding(p, p, p, p);
        v.setClickable(true);
        pressScale(v);
        return v;
    }

    private void addCtl(LinearLayout row, View v, int sizeDp, int marginEndDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp));
        lp.rightMargin = dp(marginEndDp);
        row.addView(v, lp);
    }

    private void pressScale(final View v) {
        v.setOnTouchListener((view, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start();
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL)
                view.animate().scaleX(1f).scaleY(1f).setDuration(110).start();
            return false;
        });
    }

    // ── show / dismiss ──────────────────────────────────────────────────
    /** Attach, bind camera and start recording as soon as the camera is ready. */
    public void show() {
        if (state != State.HIDDEN) return;
        ensureBuilt();
        cleanOldClips();
        sendingOrClosed = false;
        state = State.RECORDING;
        lastShownSec = -1;
        autoStart = true;
        clip = null;

        ViewGroup content = act.findViewById(android.R.id.content);
        if (root.getParent() != null) ((ViewGroup) root.getParent()).removeView(root);
        root.animate().cancel();
        content.addView(root, new FrameLayout.LayoutParams(-1, -1));

        setRecordUi();
        root.setAlpha(0f);
        ringFrame.setScaleX(0.75f);
        ringFrame.setScaleY(0.75f);
        root.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        root.animate().alpha(1f).setDuration(140).setInterpolator(new DecelerateInterpolator()).start();
        ringFrame.animate().scaleX(1f).scaleY(1f).setDuration(190).setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> root.setLayerType(View.LAYER_TYPE_NONE, null)).start();

        backCb = new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { onCloseTapped(); }
        };
        act.getOnBackPressedDispatcher().addCallback(act, backCb);

        recorder = new VideoNoteRecorder(act, act, this);
        recorder.bind(previewView);
    }

    private void setRecordUi() {
        previewView.setVisibility(View.VISIBLE);
        textureView.setVisibility(View.GONE);
        playGlyph.setVisibility(View.GONE);
        recordControls.setVisibility(View.VISIBLE);
        previewControls.setVisibility(View.GONE);
        hintPill.setVisibility(View.GONE);
        timerPill.setVisibility(View.VISIBLE);
        timerPill.setText("00:00:00");
        btnPause.setImageResource(R.drawable.ic_pause);
        btnFlash.setImageResource(R.drawable.ic_camera_flash_off);
        ring.setProgress(0f);
        ring.setTrackVisible(true);
    }

    /** Throws the clip away and hides the overlay. */
    public void dismiss() {
        if (state == State.HIDDEN) return;
        final State was = state;
        state = State.HIDDEN;
        Choreographer.getInstance().removeFrameCallback(tick);
        releasePlayer();
        if (recorder != null) {
            if (was == State.RECORDING) recorder.cancelRecording();
            recorder.release();
            recorder = null;
        }
        if (clip != null && !sendingOrClosed) {
            //noinspection ResultOfMethodCallIgnored
            clip.delete();
        }
        clip = null;
        if (backCb != null) { backCb.remove(); backCb = null; }
        root.animate().cancel();
        root.animate().alpha(0f).setDuration(120).withEndAction(() -> {
            if (state == State.HIDDEN && root.getParent() != null) {
                ((ViewGroup) root.getParent()).removeView(root);
            }
        }).start();
    }

    public void onActivityStop() { if (state != State.HIDDEN) dismiss(); }

    private void onCloseTapped() { dismiss(); }

    // ── recorder callbacks ──────────────────────────────────────────────
    @Override public void onCameraReady(boolean hasFlash) {
        if (state != State.RECORDING) return;
        btnFlash.setAlpha(hasFlash ? 1f : 0.35f);
        btnFlash.setImageResource(R.drawable.ic_camera_flash_off);
        if (autoStart && recorder != null && !recorder.isRecording()) recorder.start();
    }

    @Override public void onRecordingStarted() {
        if (state != State.RECORDING) return;
        root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        lastShownSec = -1;
        btnPause.setImageResource(R.drawable.ic_pause);
    }

    @Override public void onDuration(long ms) {
        if (state != State.RECORDING) return;
        ring.setProgress(ms / (float) VideoNote.MAX_DURATION_MS);
        long sec = ms / 1000L;
        if (sec != lastShownSec) {
            lastShownSec = sec;
            timerPill.setText(hms(sec));
        }
    }

    @Override public void onFinished(@NonNull File file, long durationMs) {
        if (state != State.RECORDING) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            return;
        }
        enterPreview(file, durationMs);
    }

    @Override public void onError(@NonNull String msg) {
        Toast.makeText(act, msg, Toast.LENGTH_SHORT).show();
        if (state == State.RECORDING && (recorder == null || !recorder.isRecording())) dismiss();
    }

    // ── control actions ─────────────────────────────────────────────────
    private void onFlash() {
        if (recorder == null) return;
        recorder.toggleTorch();
        btnFlash.setImageResource(recorder.isTorchOn() ? R.drawable.ic_camera_flash_on : R.drawable.ic_camera_flash_off);
    }

    private void onPause() {
        if (recorder == null || !recorder.isRecording()) return;
        if (recorder.isPaused()) {
            recorder.resume();
            btnPause.setImageResource(R.drawable.ic_pause);
        } else {
            recorder.pause();
            btnPause.setImageResource(R.drawable.ic_play);
        }
    }

    private void onFlip() {
        if (recorder == null) return;
        final boolean wasRec = recorder.isRecording();
        recorder.flip();
        btnFlash.setImageResource(R.drawable.ic_camera_flash_off);
        btnPause.setImageResource(R.drawable.ic_pause);
        if (wasRec) {          // CameraX can't swap lens mid-clip -> clip restarts
            lastShownSec = -1;
            timerPill.setText("00:00:00");
            ring.setProgress(0f);
        }
    }

    // ── preview + trim ──────────────────────────────────────────────────
    private void enterPreview(@NonNull File file, long durationMs) {
        state = State.PREVIEW;
        clip = file;
        clipMs = durationMs;
        trimStart = 0;
        trimEnd = durationMs;
        if (recorder != null) { recorder.release(); recorder = null; }

        previewView.setVisibility(View.GONE);
        textureView.setVisibility(View.VISIBLE);
        recordControls.setVisibility(View.GONE);
        previewControls.setVisibility(View.VISIBLE);
        timerPill.setVisibility(View.GONE);
        hintPill.setVisibility(View.VISIBLE);
        playGlyph.setImageResource(R.drawable.ic_play);
        playGlyph.setVisibility(View.VISIBLE);
        ring.setProgress(0f);
        ring.setTrackVisible(true);

        trimStrip.setDuration(durationMs);
        trimStrip.setTrimRange(0, durationMs);
        trimStrip.loadThumbnails(act, file.getAbsolutePath(), true, durationMs, 6, true);   // 6 small frames: 480p note
        updateDurPill(0);

        player = ExoPlayerPool.acquire(act);
        player.setRepeatMode(Player.REPEAT_MODE_OFF);
        player.setVolume(1f);
        player.setVideoTextureView(textureView);
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)));
        playerListener = new Player.Listener() {
            @Override public void onVideoSizeChanged(@NonNull androidx.media3.common.VideoSize size) {
                CircleVideoFit.cover(textureView, player);
            }
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_ENDED && player != null) {
                    player.seekTo(trimStart);
                    player.setPlayWhenReady(true);
                }
            }
            @Override public void onIsPlayingChanged(boolean playing) {
                playGlyph.setVisibility(playing ? View.GONE : View.VISIBLE);
                Choreographer.getInstance().removeFrameCallback(tick);
                if (playing) Choreographer.getInstance().postFrameCallback(tick);
            }
        };
        player.addListener(playerListener);
        player.prepare();
        player.setPlayWhenReady(false);   // paused on first frame, play glyph visible (design step 4)
    }

    private void togglePlay() {
        if (player == null) return;
        if (player.isPlaying()) {
            player.setPlayWhenReady(false);
        } else {
            long pos = player.getCurrentPosition();
            if (pos < trimStart || pos >= trimEnd - 80) player.seekTo(trimStart);
            player.setPlayWhenReady(true);
        }
    }

    private final Choreographer.FrameCallback tick = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            if (player == null || state != State.PREVIEW) return;
            long pos = player.getCurrentPosition();
            if (pos >= trimEnd) {
                player.seekTo(trimStart);
                pos = trimStart;
            }
            long span = Math.max(1, trimEnd - trimStart);
            ring.setProgress((pos - trimStart) / (float) span);
            trimStrip.setPlayheadPosition(pos);
            updateDurPill(Math.max(0, pos - trimStart));
            if (player.isPlaying()) Choreographer.getInstance().postFrameCallback(this);
        }
    };

    private long lastPillSec = -1, lastPillTotal = -1;

    private void updateDurPill(long posMs) {
        long total = Math.max(0, trimEnd - trimStart) / 1000L;
        long cur = posMs / 1000L;
        if (cur == lastPillSec && total == lastPillTotal) return;
        lastPillSec = cur;
        lastPillTotal = total;
        durPill.setText(ms2(cur) + " / " + ms2(total));
    }

    private void onSendTapped() {
        if (state != State.PREVIEW || clip == null) return;
        final File src = clip;
        final long s = trimStrip.getTrimStartMs(), e = trimStrip.getTrimEndMs();
        final long total = clipMs;
        sendingOrClosed = true;      // dismiss() must not delete the clip now
        dismiss();
        AppBgExecutor.execute(() -> {
            File out = src;
            long dur = total;
            try {
                out = VideoNoteTrimmer.trim(act, src, s, e, total);
                if (out != src) {
                    dur = Math.max(VideoNote.MIN_DURATION_MS, e - s);
                    //noinspection ResultOfMethodCallIgnored
                    src.delete();
                }
            } catch (Exception ex) {
                out = src;          // trim failed -> send the full clip rather than lose it
                dur = total;
            }
            final File fo = out;
            final long fd = dur;
            main.post(() -> listener.onSend(fo, fd));
        });
    }

    private void releasePlayer() {
        if (player == null) return;
        try {
            if (playerListener != null) player.removeListener(playerListener);
            player.clearVideoTextureView(textureView);
        } catch (Exception ignored) {}
        ExoPlayerPool.release(player);
        player = null;
        playerListener = null;
    }

    /** Process-wide: stale-clip sweep runs once per app process, not on every swipe. */
    private static final java.util.concurrent.atomic.AtomicBoolean CLEANED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void cleanOldClips() {
        if (!CLEANED.compareAndSet(false, true)) return;
        final File dir = new File(act.getCacheDir(), "videonote");
        AppBgExecutor.execute(() -> {
            File[] fs = dir.listFiles();
            if (fs == null) return;
            long cutoff = System.currentTimeMillis() - 24L * 3600_000L;
            // Clips still queued in the offline outbox must survive: the worker uploads this very file.
            java.util.List<String> keep = null;
            try {
                keep = com.callx.app.db.AppDatabase.getInstance(act.getApplicationContext())
                        .outboxOperationDao().activeMediaLocalPaths();
            } catch (Exception ignored) {}
            for (File f : fs) {
                if (f.lastModified() >= cutoff) continue;
                boolean pinned = false;
                if (keep != null) for (String k : keep) {
                    if (k != null && k.endsWith(f.getName())) { pinned = true; break; }
                }
                if (!pinned) //noinspection ResultOfMethodCallIgnored
                    f.delete();
            }
        });
    }

    // ── formatting ──────────────────────────────────────────────────────
    private static String hms(long s) {
        long h = s / 3600, m = (s / 60) % 60, sec = s % 60;
        StringBuilder b = new StringBuilder(8);
        b.append(h < 10 ? "0" : "").append(h).append(':')
                .append(m < 10 ? "0" : "").append(m).append(':')
                .append(sec < 10 ? "0" : "").append(sec);
        return b.toString();
    }

    private static String ms2(long s) {
        long m = s / 60, sec = s % 60;
        return (m < 10 ? "0" : "") + m + ":" + (sec < 10 ? "0" : "") + sec;
    }
}
