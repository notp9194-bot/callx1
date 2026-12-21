package com.callx.app.conversation.controllers;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import androidx.activity.result.ActivityResultCaller;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia;
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.ActivityOptionsCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import com.bumptech.glide.Glide;
import com.callx.app.chat.R;
import com.callx.app.chat.ui.AsyncStubInflater;
import com.callx.app.chat.ui.VoiceUsePrefs;
import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.chat.databinding.LayoutRecordingBarBinding;
import com.callx.app.db.AppDatabase;
import com.callx.app.models.Message;
import com.callx.app.utils.CloudinaryUploader;
import com.callx.app.utils.FileUtils;
import com.callx.app.utils.ImageCompressor;
import com.callx.app.utils.VideoCompressor;
import com.callx.app.utils.VideoQualityPreferences;
import com.callx.app.utils.VideoUploader;
import com.callx.app.utils.VoiceRecorder;
import com.callx.app.utils.VoiceTrimmer;
import android.graphics.PorterDuff;
import com.callx.app.conversation.MediaUploadProgressTracker;
import com.callx.app.conversation.MultiMediaPreviewDialog;
import com.callx.app.payments.ui.ChatPaymentBottomSheet;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * v1390: the ONE voice-recording controller shared by 1:1 chat (ChatMediaController) and group chat
 * (GroupChatActivity). Before, the whole press-hold / lock / pause / preview / send flow lived inside the 4.6k-line
 * ChatMediaController and a hand-copied (and slowly diverging) version lived in GroupChatActivity, so every perf fix
 * had to be made twice. Behaviour is the v1389 1:1 implementation, unchanged: async recorder start, async idle
 * prewarm, hardware layers, one reusable tick, async pause/resume/cancel/send.
 */
public final class VoiceRecordController {

    /** What the screen hosting the controller has to provide. All calls are on the main thread. */
    public interface Host {
        ActivityChatBinding getBinding();
        /** Recording started / ended (drives the host's own "is recording" flag). */
        void setRecording(boolean recording);
        /** A finished voice note, already trimmed: hand it to the normal local-first upload path. */
        void onVoiceNoteReady(Uri uri, String wave, long durationMs);
    }

    public static final int REQ_AUDIO = 200;

    private final AppCompatActivity activity;
    private final Host host;

    public VoiceRecordController(AppCompatActivity activity, Host host) {
        this.activity = activity;
        this.host = host;
    }

    private final VoiceRecorder recorder = new VoiceRecorder();

    // PERF: ll_recording_bar is behind a ViewStub in activity_chat.xml now
    // (see layout_recording_bar.xml) — only inflated the first time a mic
    // press actually starts a recording, instead of on every chat screen
    // open. Cached here once inflated; use recordingBar(binding) to get it,
    // never reference the field directly (it's null until first recording).
    private LayoutRecordingBarBinding recordingBarBinding;

    /** Lazily inflates the recording-bar ViewStub on first use. Safe to call
     *  repeatedly — only actually inflates once per activity lifetime. */
    private LayoutRecordingBarBinding recordingBar(ActivityChatBinding binding) {
        if (recordingBarBinding == null) {
            binding.stubRecordingBar.inflate(); // triggers the OnInflateListener set in attachMicGesture()
        }
        return recordingBarBinding;
    }

    // v1388: slide-to-lock card is a ViewStub (stub_record_lock) now. Fields are filled by the async prewarm (voice
    // users) or on the first mic press; every later use is a plain field read (no findViewById per drag event).
    private com.google.android.material.card.MaterialCardView lockCardView;
    private android.widget.ImageView lockIconView;

    private void bindLock(View v) {
        lockCardView = (com.google.android.material.card.MaterialCardView) v;
        lockIconView = v.findViewById(R.id.iv_record_lock_icon);
    }

    private com.google.android.material.card.MaterialCardView lockCard(ActivityChatBinding b) {
        if (lockCardView == null) {
            final View v = b.stubRecordLock.getParent() != null
                    ? b.stubRecordLock.inflate()
                    : b.getRoot().findViewById(R.id.cv_record_lock);
            bindLock(v);
        }
        return lockCardView;
    }

    // ── Voice recording gesture state (WhatsApp-style press/hold) ──────────
    public interface RecordingStateListener {
        void onRecordingStateChanged(boolean recording);
    }
    private RecordingStateListener recordingListener;

    /** Fired from the SAME 100ms tick that already drives our own
     *  waveformRecording bar — zero extra polling cost, just forwards the
     *  amplitude sample that was computed anyway. See RecordingPreviewController. */
    public interface AmplitudeListener {
        void onAmplitudeSample(float level0to1);
    }
    private AmplitudeListener amplitudeListener;

    public void setAmplitudeListener(AmplitudeListener listener) {
        this.amplitudeListener = listener;
    }

    private static final long  AMPLITUDE_POLL_MS  = 100L;
    /** Below this hold duration, a release is treated as an accidental tap
     *  (finger never really settled into "recording" mode) — same as
     *  WhatsApp: it discards the clip and hints to hold instead of sending
     *  a near-zero-length voice note. */
    private static final long  MIN_RECORD_DURATION_MS = 1000L;
    private static final float CANCEL_THRESHOLD_DP = 110f;
    private static final float LOCK_THRESHOLD_DP   = 90f;
    private static final float MAX_CANCEL_DRAG_DP  = 140f;
    private static final float MAX_LOCK_DRAG_DP    = 96f;
    private static final float AXIS_DEADZONE_DP    = 12f;

    private final Handler recordHandler = new Handler(Looper.getMainLooper());
    private ObjectAnimator dotBlinkAnim;

    /** Gesture lifecycle for the mic button. IDLE = finger not down /
     *  nothing recording. DRAGGING = finger down, recording, still free to
     *  slide left (cancel) or up (lock). LOCKED_RECORDING = hands-free,
     *  finger released, actively recording; Delete/Pause/Send drive it
     *  from here. LOCKED_PAUSED = recording paused, showing the frozen
     *  scrubbable preview waveform with Play/Resume/Send (Feature:
     *  pause/resume/play/adjust/send). */
    private enum RecordState { IDLE, DRAGGING, LOCKED_RECORDING, LOCKED_PAUSED }
    private RecordState recordState = RecordState.IDLE;

    /** Full amplitude history of the CURRENT recording (every sample since
     *  the last start(), across any number of pause/resume cycles) — used
     *  to build the frozen, whole-clip waveform in the paused preview.
     *  Separate from RecordingWaveformView's own ring buffer, which only
     *  ever keeps the last few seconds for the live scrolling effect. */
    // v1033: primitive growable buffer instead of List<Float> (no boxing per 100 ms tick).
    private float[] ampBuf = new float[600];
    private int ampCount = 0;
    private void addAmp(float v) {
        if (ampCount == ampBuf.length) ampBuf = java.util.Arrays.copyOf(ampBuf, ampCount * 2);
        ampBuf[ampCount++] = v;
    }

    // v1033: timer text is rewritten only when the displayed second changes (was String.format + setText 10x/sec).
    private int lastTimerSec = -1;
    private void updateTimer(android.widget.TextView tv, long ms) {
        int sec = (int) (ms / 1000);
        if (sec == lastTimerSec) return;
        lastTimerSec = sec;
        tv.setText(formatTimer(ms));
    }

    // v1033: reusable objects (no per-press allocation)
    private static final OvershootInterpolator OVERSHOOT = new OvershootInterpolator();
    private static final android.util.Property<com.callx.app.chat.ui.ChatIconBarView, Float> MIC_SCALE =
            new android.util.Property<com.callx.app.chat.ui.ChatIconBarView, Float>(Float.class, "micIconScale") {
                @Override public Float get(com.callx.app.chat.ui.ChatIconBarView v) { return v.getMicIconScale(); }
                @Override public void set(com.callx.app.chat.ui.ChatIconBarView v, Float f) { v.setMicIconScale(f); }
            };
    private ObjectAnimator micScaleAnim;
    private android.graphics.drawable.Drawable lockOpenDrawable, lockClosedDrawable;
    private final int[] exBarLoc = new int[2], exRootLoc = new int[2];
    private final android.graphics.Rect exRect = new android.graphics.Rect();
    private final List<android.graphics.Rect> exList = Collections.singletonList(exRect);
    private int startToken = 0;
    private boolean micPermGranted = false;
    private int pauseToken = 0;

    private android.graphics.drawable.Drawable lockOpen() {
        if (lockOpenDrawable == null) lockOpenDrawable = ContextCompat.getDrawable(activity, R.drawable.ic_record_lock_open);
        return lockOpenDrawable;
    }
    private android.graphics.drawable.Drawable lockClosed() {
        if (lockClosedDrawable == null) lockClosedDrawable = ContextCompat.getDrawable(activity, R.drawable.ic_record_lock_closed);
        return lockClosedDrawable;
    }

    /** Plays back the paused-but-unsent clip so the user can preview it
     *  before Resume/Send (Feature: pause/resume/play/adjust/send). */
    private final VoicePreviewPlayer previewPlayer = new VoicePreviewPlayer();
    /** Snapshot of recorder.getDuration() taken the moment preview mode
     *  starts (pauseRecording()) — stays fixed while paused, so trim-drag
     *  math (selection fraction × total) doesn't need to keep re-querying
     *  the recorder. Used to show the SELECTED clip's length in
     *  tv_preview_timer as the handles move, e.g. "0:08" for an 8s
     *  selection out of a longer recording. */
    private long previewTotalDurationMs = 0L;

    /** Once the drag clears a small deadzone it commits to ONE axis
     *  (horizontal = cancel, vertical = lock) for the rest of the gesture,
     *  same as WhatsApp — stops a slightly-diagonal swipe from fighting
     *  between both animations at once. Null = not yet decided. */
    private enum DragAxis { HORIZONTAL, VERTICAL }
    private DragAxis dragAxis;

    private float micDownX, micDownY;
    private float cancelThresholdPx, lockThresholdPx, maxCancelDragPx, maxLockDragPx, axisDeadzonePx;

    /**
     * Call once after the chat screen is up: inflates the recording-bar ViewStub on the first main-thread idle, so the
     * first mic press no longer pays the inflate (~8 views + 2 custom waveform views) inside the press gesture.
     * Inflated GONE — ChatInputBarContainer ignores a GONE recording child, and beginRecording() makes it visible
     * exactly as before. Skipped if the screen is gone or a recording already started.
     */
    public void prewarmRecordingBar() {
        final ActivityChatBinding b = host.getBinding();
        if (b == null || recordingBarBinding != null) return;
        // v1400: only people who already record voice pay for the ahead-of-time inflate at open. Everyone else
        // (the large majority of opens) allocates/inflates NOTHING here — the bar is warmed on early intent
        // instead (input focus, see warmRecordingBarNow()) and otherwise falls back to the normal stub inflate.
        if (!VoiceUsePrefs.usesVoice(activity)) return;
        android.os.Looper.myQueue().addIdleHandler(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()
                    && recordingBarBinding == null && recordState == RecordState.IDLE) {
                warmRecordingBarNow();
            }
            return false; // one-shot
        });
    }

    private boolean recordingBarWarmStarted;

    /**
     * Early-intent warm-up (input focus / idle for voice users): background inflate of the recording bar + lock
     * card, then the recorder's native init. Idempotent per activity; main thread.
     */
    public void warmRecordingBarNow() {
        if (recordingBarWarmStarted || recordingBarBinding != null || recordState != RecordState.IDLE) return;
        final ActivityChatBinding b = host.getBinding();
        if (b == null || activity.isFinishing() || activity.isDestroyed()) return;
        recordingBarWarmStarted = true;
        AsyncStubInflater.inflateInto(activity, b.stubRecordingBar, v -> onRecordingBarInflated(v));
        AsyncStubInflater.inflateInto(activity, b.stubRecordLock, v -> bindLock(v));
        lockOpen(); lockClosed();   // v1033: resolve the two lock drawables off the press path
        VoiceRecorder.prewarm(activity);   // v1033b: cache dir + MediaRecorder native init off the press path
    }


    /** Drives ChatIconBarView's micIconScale bean property, replacing the
     *  old direct btnMic.animate().scaleX/scaleY() calls now that the mic
     *  icon is drawn inside the combined canvas view instead of being its
     *  own ImageButton. */
    private void animateMicScale(ActivityChatBinding binding, float target, android.view.animation.Interpolator interpolator) {
        if (micScaleAnim == null) {
            micScaleAnim = ObjectAnimator.ofFloat(binding.chatIconBar, MIC_SCALE, target);
            micScaleAnim.setDuration(150);
            micScaleAnim.setInterpolator(OVERSHOOT);
        } else {
            micScaleAnim.cancel();
            micScaleAnim.setFloatValues(binding.chatIconBar.getMicIconScale(), target);
        }
        micScaleAnim.start();
    }


    // ── Voice recording — press & hold, WhatsApp style ──────────────────────
    //
    // ACTION_DOWN on the mic starts recording immediately (permission
    // permitting). While the finger is down, the first ~12dp of movement is
    // a deadzone; past that the drag commits to ONE axis for the rest of
    // the gesture:
    //   • LEFT (horizontal) past CANCEL_THRESHOLD_DP discards the recording
    //     mid-drag, no need to release.
    //   • UP (vertical) past LOCK_THRESHOLD_DP locks it hands-free; the mic
    //     can be released and Delete/Send buttons take over.
    // Releasing with neither triggered sends the recording.

    public void setRecordingListener(RecordingStateListener listener) {
        this.recordingListener = listener;
    }

    /** Wires the press-hold gesture onto the mic button. Call once, after
     *  the activity's binding is inflated (registerPickers() time is fine). */
    public void attachMicGesture() {
        ActivityChatBinding binding = host.getBinding();
        float density = activity.getResources().getDisplayMetrics().density;
        cancelThresholdPx = CANCEL_THRESHOLD_DP * density;
        lockThresholdPx   = LOCK_THRESHOLD_DP   * density;
        maxCancelDragPx   = MAX_CANCEL_DRAG_DP  * density;
        maxLockDragPx     = MAX_LOCK_DRAG_DP    * density;
        axisDeadzonePx    = AXIS_DEADZONE_DP    * density;

        binding.chatIconBar.setMicTouchListener(this::onMicTouch);
        // PERF: don't touch binding.stubRecordingBar.inflate() here — that
        // would defeat the point of the stub by inflating it on every chat
        // open. Instead wire the delete/send clicks once, the first time it
        // actually inflates (first mic-press), via the stub's own listener.
        binding.stubRecordingBar.setOnInflateListener((stub, inflated) -> onRecordingBarInflated(inflated));
    }

    /** Binds the recording bar once it exists - from the ViewStub listener (sync path) or the async prewarm swap. */
    private void onRecordingBarInflated(View inflated) {
            LayoutRecordingBarBinding rb = LayoutRecordingBarBinding.bind(inflated);
            recordingBarBinding = rb;
            rb.btnRecordDelete.setOnClickListener(v -> finishCancel());
            rb.btnRecordSend.setOnClickListener(v -> finishAndSend());
            rb.btnPauseResume.setOnClickListener(v -> onPauseResumeClicked());
            rb.btnPreviewResetTrim.setOnClickListener(v -> onResetTrimClicked());
            rb.btnPreviewLoop.setOnClickListener(v -> onToggleLoopClicked());
            rb.btnPreviewPlaypause.setOnClickListener(v -> onPreviewPlayPauseClicked());
            rb.waveformPreview.setOnSeekListener((progress, released) -> {
                if (released) seekPreviewTo(progress);
                else rb.waveformPreview.setProgress(progress); // live-follow the finger only
            });
            // "Adjust" — drag the left/right edge handles in to trim dead
            // air off the start/end before send (Feature: preview trim
            // handles, Telegram-style). The actual cut only happens once,
            // in finishAndSend(); dragging just narrows the preview window.
            rb.waveformPreview.setOnTrimChangeListener((trimStart, trimEnd, released) -> {
                previewPlayer.setTrimRange(trimStart, trimEnd);
                // Live duration readout — "0:08" for whatever's currently
                // between the handles, updating on every drag sample, not
                // just on release.
                long selectedMs = Math.round((trimEnd - trimStart) * previewTotalDurationMs);
                rb.tvPreviewTimer.setText(formatTimer(selectedMs));
                if (released) {
                    // Keep the playhead inside the (possibly narrower) new
                    // window instead of leaving it stranded on cut audio.
                    float clamped = Math.max(trimStart, Math.min(trimEnd, rb.waveformPreview.getProgress()));
                    rb.waveformPreview.setProgress(clamped);
                    if (previewPlayer.isPrepared()) previewPlayer.seekTo(clamped);
                }
            });
            previewPlayer.setListener(new VoicePreviewPlayer.Listener() {
                @Override public void onProgress(float progress0to1) {
                    rb.waveformPreview.setProgress(progress0to1);
                }
                @Override public void onPlaybackFinished() {
                    rb.btnPreviewPlaypause.setImageResource(R.drawable.ic_play_preview);
                    rb.waveformPreview.setProgress(0f);
                    previewPlayer.seekTo(0f);
                }
            });
    }

    /** Host onDestroy: drops every callback that points at the Activity, discards an unfinished recording and
     *  releases the preview player (before v1390 a recording left running when the screen died was never cleaned up). */
    public void release() {
        recordHandler.removeCallbacksAndMessages(null);
        stopDotBlink();
        tickRb = null;
        previewPlayer.release();
        if (recordState != RecordState.IDLE) {
            recordState = RecordState.IDLE;
            recorder.cancelAsync();
        }
        if (micScaleAnim != null) micScaleAnim.cancel();
    }

    /** Called after the user grants RECORD_AUDIO from the permission dialog
     *  — the original press gesture is gone by then, so start straight away
     *  as the closest equivalent (tap mic again for the full hold gesture). */
    public void onAudioPermissionGranted() {
        beginRecording();
    }

    private boolean onMicTouch(View v, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return onMicDown(v, event);
            case MotionEvent.ACTION_MOVE:
                if (recordState != RecordState.DRAGGING) return true;
                onMicDrag(event.getRawX() - micDownX, event.getRawY() - micDownY);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (recordState != RecordState.DRAGGING) return true;
                releaseDragParent(v);
                if (recorder.getDuration() < MIN_RECORD_DURATION_MS) {
                    finishTooShort();
                } else {
                    finishAndSend();
                }
                return true;
            default:
                return false;
        }
    }

    private boolean onMicDown(View v, MotionEvent event) {
        if (!micPermGranted) {   // v1389: cached once granted (a revoke kills the process) — no binder call per press
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(activity,
                        new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
                return true;
            }
            micPermGranted = true;
        }
        // Guard against a stray second DOWN arriving while a gesture from a
        // previous pointer is still winding down (e.g. quick re-tap).
        if (recordState != RecordState.IDLE) return true;

        micDownX = event.getRawX();
        micDownY = event.getRawY();
        dragAxis = null;

        // Stop any scrolling ancestor (or a nested gesture-detecting
        // container) from intercepting the drag partway through — without
        // this, a slightly-vertical finger movement can get stolen before
        // it ever reaches CANCEL/LOCK threshold.
        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);

        beginRecording();
        return true;
    }

    private void releaseDragParent(View v) {
        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
    }

    private void beginRecording() {
        ActivityChatBinding binding = host.getBinding();
        // v1033: MediaRecorder prepare()+start() runs on a background thread — the UI below reacts in the same frame.
        final int token = ++startToken;
        VoiceUsePrefs.markUsed(activity);   // v1388: static-cached, SharedPreferences only on the very first record
        // v1249: while the user is still talking, warm the voice-upload signature (and wake a cold server).
        CloudinaryUploader.prefetchSign("callx/audio", "raw");
        recorder.startAsync(activity, ok -> {
            if (ok || token != startToken || recordState == RecordState.IDLE) return;
            abortFailedStart();
        });
        recordState = RecordState.DRAGGING;
        dragAxis = null;
        host.setRecording(true);

        LayoutRecordingBarBinding rb = recordingBar(binding);

        binding.cvInputCapsule.setInputContentVisible(false);
        rb.getRoot().setAlpha(0f);
        rb.getRoot().setVisibility(View.VISIBLE);
        rb.getRoot().animate().alpha(1f).setDuration(120).withLayer().start();

        rb.llSlideCancel.setLayerType(View.LAYER_TYPE_HARDWARE, null);   // PERF: drag = GPU composite only
        lastCancelDx = Float.NaN;
        rb.llSlideCancel.setVisibility(View.VISIBLE);
        rb.llSlideCancel.setTranslationX(0f);
        rb.llSlideCancel.setAlpha(1f);
        rb.llRecordActions.setVisibility(View.GONE);
        rb.llRecordTopPreview.setVisibility(View.GONE);
        rb.llRecordTopLive.setVisibility(View.VISIBLE);
        rb.tvRecordTimer.setText("00:00");
        lastTimerSec = 0;
        rb.waveformRecording.reset();
        rb.waveformPreview.reset();
        ampCount = 0;
        startDotBlink(rb.ivRecordDot);

        final com.google.android.material.card.MaterialCardView lock = lockCard(binding);
        lock.setTranslationY(0f);
        lock.setAlpha(0f);
        lock.setVisibility(View.VISIBLE);
        // withLayer(): the card has elevation + overlapping content, so alpha would otherwise saveLayer every frame.
        lock.animate().alpha(1f).setDuration(120).withLayer().start();
        lockIconView.setImageDrawable(lockOpen());

        animateMicScale(binding, 1.15f, OVERSHOOT);
        binding.chatIconBar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);

        // v1390b: 2x getLocationInWindow + exclusion-rect set moved OUT of the press frame — only needed once the
        // finger starts moving, so it runs right after this frame's input handling instead of inside it.
        binding.getRoot().post(() -> {
            if (recordState != RecordState.IDLE) excludeDragZoneFromSystemGestures(host.getBinding());
        });

        if (recordingListener != null) recordingListener.onRecordingStateChanged(true);

        startTick(rb);
    }

    /** One shared 100 ms tick (timer text only when the second changes, no boxing). Used by begin + resume. */
    private void startTick(final LayoutRecordingBarBinding rb) {
        tickRb = rb;
        recordHandler.removeCallbacks(recordTickRunnable);
        recordHandler.postDelayed(recordTickRunnable, AMPLITUDE_POLL_MS);
    }
    private LayoutRecordingBarBinding tickRb;
    /** v1389: ONE reusable tick Runnable (was a fresh capturing Runnable per begin/resume). */
    private final Runnable recordTickRunnable = new Runnable() {
        @Override public void run() {
            final LayoutRecordingBarBinding rb = tickRb;
            if (rb == null) return;
            if (recordState != RecordState.DRAGGING && recordState != RecordState.LOCKED_RECORDING) return;
            if (!recorder.isStarting()) {   // wait for the async recorder start (no fake samples)
                updateTimer(rb.tvRecordTimer, recorder.getDuration());
                float level = normalizeAmplitude(recorder.getMaxAmplitudeSafe());
                rb.waveformRecording.pushLevel(level);
                addAmp(level);
                // Same sample, forwarded to the partner-facing preview — no second poll.
                if (amplitudeListener != null) amplitudeListener.onAmplitudeSample(level);
            }
            recordHandler.postDelayed(this, AMPLITUDE_POLL_MS);
        }
    };


    /** Async recorder start failed after the UI already entered recording mode — roll the UI back. */
    private void abortFailedStart() {
        ActivityChatBinding binding = host.getBinding();
        recordState = RecordState.IDLE;
        host.setRecording(false);
        stopDotBlink();
        recordHandler.removeCallbacksAndMessages(null);
        resetRecordingUi(binding);
        Toast.makeText(activity, "Couldn't start recording", Toast.LENGTH_SHORT).show();
        if (recordingListener != null) recordingListener.onRecordingStateChanged(false);
    }

    /** Handles one ACTION_MOVE sample. dx/dy are raw-screen deltas from the
     *  original ACTION_DOWN point (dx negative = left, dy negative = up). */
    private void onMicDrag(float dx, float dy) {
        if (dragAxis == null) {
            if (Math.max(Math.abs(dx), Math.abs(dy)) < axisDeadzonePx) return; // still inside deadzone
            dragAxis = (-dy > Math.abs(dx)) ? DragAxis.VERTICAL : DragAxis.HORIZONTAL;
        }

        if (dragAxis == DragAxis.VERTICAL) {
            updateLockDrag(dy);
        } else {
            updateCancelDrag(dx);
        }
    }

    private void updateLockDrag(float dy) {
        ActivityChatBinding binding = host.getBinding();
        float clampedDy = clamp(dy, -maxLockDragPx, 0f);
        if (lockCardView != null) lockCardView.setTranslationY(clampedDy);
        if (-dy >= lockThresholdPx) lockRecording();
    }

    /** Last applied cancel-drag offset; skips redundant per-MOVE property writes. */
    private float lastCancelDx = Float.NaN;

    private void updateCancelDrag(float dx) {
        ActivityChatBinding binding = host.getBinding();
        LayoutRecordingBarBinding rb = recordingBar(binding);
        float clampedDx = clamp(dx, -maxCancelDragPx, 0f);
        if (clampedDx == lastCancelDx) return;   // PERF: identical MOVE sample -> no property writes / invalidates
        lastCancelDx = clampedDx;
        rb.llSlideCancel.setTranslationX(clampedDx * 0.6f);
        float cancelProgress = Math.min(1f, -clampedDx / cancelThresholdPx);
        rb.llSlideCancel.setAlpha(1f - cancelProgress * 0.85f);
        float micShrink = 1.15f - cancelProgress * 0.15f;
        binding.chatIconBar.setMicIconScale(micShrink);

        if (-dx >= cancelThresholdPx) {
            binding.chatIconBar.performHapticFeedback(HapticFeedbackConstants.REJECT);
            finishCancel();
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private void lockRecording() {
        if (recordState == RecordState.LOCKED_RECORDING) return;
        recordState = RecordState.LOCKED_RECORDING;
        ActivityChatBinding binding = host.getBinding();
        LayoutRecordingBarBinding rb = recordingBar(binding);
        binding.chatIconBar.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
        if (lockIconView != null) lockIconView.setImageDrawable(lockClosed());
        binding.cvInputCapsule.releaseRecordingMic();

        final com.google.android.material.card.MaterialCardView lockClosing = lockCardView;
        if (lockClosing != null) lockClosing.animate()
                .alpha(0f)
                .translationY(-maxLockDragPx - (24f * activity.getResources().getDisplayMetrics().density))
                .setDuration(180)
                .withLayer()
                .withEndAction(() -> lockClosing.setVisibility(View.GONE))
                .start();

        animateMicScale(binding, 1f, OVERSHOOT);

        rb.llSlideCancel.animate().alpha(0f).setDuration(150)
                .withEndAction(() -> rb.llSlideCancel.setVisibility(View.INVISIBLE)).start();

        // Delete | Pause⇄Resume | Send row — hidden until now, replaces the
        // hold-gesture-only flow (Feature: pause/resume/play/adjust/send).
        setPauseResumeUi(rb, true /* showPause */);
        rb.btnPauseResume.setVisibility(
                VoiceRecorder.isPauseResumeSupported() ? View.VISIBLE : View.GONE);

        rb.llRecordActions.setAlpha(0f);
        rb.llRecordActions.setVisibility(View.VISIBLE);
        rb.llRecordActions.animate().alpha(1f).setDuration(150).start();
    }

    /** Toggles the pill's icon/label between Pause (mid-recording) and
     *  Resume (paused-preview) states. */
    private void setPauseResumeUi(LayoutRecordingBarBinding rb, boolean showPause) {
        rb.ivPauseResumeIcon.setImageResource(showPause ? R.drawable.ic_pause : R.drawable.ic_mic);
        rb.tvPauseResumeLabel.setText(showPause ? R.string.record_pause : R.string.record_resume);
    }

    private void onPauseResumeClicked() {
        if (recordState == RecordState.LOCKED_RECORDING) {
            pauseRecording();
        } else if (recordState == RecordState.LOCKED_PAUSED) {
            resumeRecording();
        }
    }

    /** Pauses the in-progress recording and switches the top row over to
     *  the frozen, scrubbable whole-clip preview (Feature: pause/resume/
     *  play/adjust/send). No-op (silently) below API 24, where the Pause
     *  button is hidden entirely — see lockRecording(). */
    private void pauseRecording() {
        if (!VoiceRecorder.isPauseResumeSupported()) return;
        final ActivityChatBinding binding = host.getBinding();
        final LayoutRecordingBarBinding rb = recordingBar(binding);
        final int token = ++pauseToken;
        // v1033b: UI switches in the same frame; stop+release, preview merge and MediaPlayer prepare run off the main thread.
        final long snapMs = recorder.getDuration();
        recordState = RecordState.LOCKED_PAUSED;
        recordHandler.removeCallbacksAndMessages(null);
        stopDotBlink();

        rb.waveformPreview.setSamples(java.util.Arrays.copyOf(ampBuf, ampCount));
        rb.waveformPreview.setTrimRange(0f, 1f);
        rb.waveformPreview.setProgress(0f);
        previewTotalDurationMs = snapMs;
        rb.tvPreviewTimer.setText(formatTimer(snapMs));
        rb.waveformPreview.setTotalDurationMs((int) snapMs);
        rb.waveformPreview.setDraggable(false);   // enabled once the preview player is prepared
        rb.btnPreviewPlaypause.setImageResource(R.drawable.ic_play_preview);
        previewPlayer.setLoopEnabled(false);
        setLoopButtonUi(rb, false);
        rb.llRecordTopLive.setVisibility(View.GONE);
        rb.llRecordTopPreview.setVisibility(View.VISIBLE);
        setPauseResumeUi(rb, false /* showResume */);

        recorder.pauseAsync((ok, path) -> {
            if (token != pauseToken || recordState != RecordState.LOCKED_PAUSED) return;
            if (!ok) {   // pause failed — back to live recording UI
                recordState = RecordState.LOCKED_RECORDING;
                rb.llRecordTopPreview.setVisibility(View.GONE);
                rb.llRecordTopLive.setVisibility(View.VISIBLE);
                setPauseResumeUi(rb, true);
                startDotBlink(rb.ivRecordDot);
                startTick(rb);
                return;
            }
            final long total = recorder.getDuration();
            previewTotalDurationMs = total;
            rb.tvPreviewTimer.setText(formatTimer(total));
            rb.waveformPreview.setTotalDurationMs((int) total);
            if (path == null) return;
            previewPlayer.prepareAsync(path, prepared -> {
                if (token != pauseToken || recordState != RecordState.LOCKED_PAUSED) return;
                rb.waveformPreview.setDraggable(prepared);
            });
        });
    }

    /** Resumes recording into the SAME output file (MediaRecorder#resume
     *  appends in place — no merge step) and switches back to the live
     *  waveform, with a gap marker dropped in to mark where the pause was. */
    private void resumeRecording() {
        final ActivityChatBinding binding = host.getBinding();
        final LayoutRecordingBarBinding rb = recordingBar(binding);
        final int token = ++pauseToken;

        previewPlayer.release();
        recordState = RecordState.LOCKED_RECORDING;   // v1033b: UI first, recorder segment starts off the main thread
        rb.llRecordTopPreview.setVisibility(View.GONE);
        rb.llRecordTopLive.setVisibility(View.VISIBLE);
        setPauseResumeUi(rb, true /* showPause */);
        startDotBlink(rb.ivRecordDot);
        rb.waveformRecording.pushGapMarker();
        startTick(rb);

        recorder.resumeAsync(ok -> {
            if (ok || token != pauseToken || recordState != RecordState.LOCKED_RECORDING) return;
            // resume failed — back to the paused preview UI
            recordState = RecordState.LOCKED_PAUSED;
            recordHandler.removeCallbacksAndMessages(null);
            stopDotBlink();
            rb.llRecordTopLive.setVisibility(View.GONE);
            rb.llRecordTopPreview.setVisibility(View.VISIBLE);
            setPauseResumeUi(rb, false);
            rb.waveformPreview.setDraggable(false);
            Toast.makeText(activity, "Couldn't resume recording", Toast.LENGTH_SHORT).show();
        });
    }

    /** Play/pause the paused-preview playback (does NOT affect the
     *  recording itself — Resume is the only thing that continues it). */
    private void onPreviewPlayPauseClicked() {
        ActivityChatBinding binding = host.getBinding();
        LayoutRecordingBarBinding rb = recordingBar(binding);
        if (!previewPlayer.isPrepared()) return;
        if (previewPlayer.isPlaying()) {
            previewPlayer.pause();
            rb.btnPreviewPlaypause.setImageResource(R.drawable.ic_play_preview);
        } else {
            // Restart from the beginning once playback has run to the end.
            if (rb.waveformPreview.getProgress() >= 0.999f) previewPlayer.seekTo(0f);
            previewPlayer.play();
            rb.btnPreviewPlaypause.setImageResource(R.drawable.ic_pause);
        }
    }

    /** UNDO TRIM — reset button next to the preview timer. Snaps both
     *  handles back to [0,1]; the view's own OnTrimChangeListener (wired
     *  in attachMicGesture()) picks up the callback and re-syncs
     *  previewPlayer's range, the duration readout, and the playhead —
     *  same code path a manual drag-back-out would take. */
    private void onResetTrimClicked() {
        ActivityChatBinding binding = host.getBinding();
        LayoutRecordingBarBinding rb = recordingBar(binding);
        rb.waveformPreview.resetTrim();
    }

    /** TRIM PREVIEW LOOP TOGGLE — flips whether preview playback repeats
     *  the selected [trimStart, trimEnd] window instead of stopping at the
     *  end of it. */
    private void onToggleLoopClicked() {
        ActivityChatBinding binding = host.getBinding();
        LayoutRecordingBarBinding rb = recordingBar(binding);
        boolean nowEnabled = !previewPlayer.isLoopEnabled();
        previewPlayer.setLoopEnabled(nowEnabled);
        setLoopButtonUi(rb, nowEnabled);
    }

    private void setLoopButtonUi(LayoutRecordingBarBinding rb, boolean enabled) {
        int color = ContextCompat.getColor(activity,
                enabled ? R.color.brand_primary : R.color.text_muted);
        rb.btnPreviewLoop.setColorFilter(color, PorterDuff.Mode.SRC_IN);
    }

    /** "Adjust" — user dragged the preview waveform to a new position. */
    private void seekPreviewTo(float progress0to1) {
        ActivityChatBinding binding = host.getBinding();
        LayoutRecordingBarBinding rb = recordingBar(binding);
        rb.waveformPreview.setProgress(progress0to1);
        if (previewPlayer.isPrepared()) previewPlayer.seekTo(progress0to1);
    }

    /** Below this margin from either edge, the trim handles are treated as
     *  "still at the default full range" — skips the extra file-copy for a
     *  drag that didn't meaningfully move anything. */
    private static final float TRIM_NOOP_EPSILON = 0.01f;

    /** PERF FIX (ultra-advanced pass): this used to do
     *  recorder.stopToFile() + VoiceTrimmer.trim() INLINE, on the main
     *  thread, right here. Both are real I/O-and-codec work —
     *  MediaRecorder#stop() finalizes the MP4 header (documented to
     *  potentially block for a while, worse on some OEM encoders), and
     *  VoiceTrimmer.trim() does a full MediaExtractor→MediaMuxer
     *  stream-copy of the recorded clip. On a long voice note (or a
     *  device mid-GC), that was a visible freeze at the exact moment the
     *  user tapped Send — the mic bar, the whole chat screen, everything
     *  hitched until the copy finished.
     *
     *  Fix: reset the recording UI immediately (nothing below this point
     *  needs the View tree), then push stop+merge+trim onto
     *  AppBgExecutor — the same shared background pool this file already
     *  uses for every other non-UI media step — and hop back to the main
     *  thread only once we have the final Uri, purely to call
     *  uploadAndSend(). Net effect: Send now feels instant regardless of
     *  clip length, and the upload kicks off the moment finalize+trim
     *  actually complete instead of after an artificial main-thread stall. */
    private void finishAndSend() {
        ActivityChatBinding binding = host.getBinding();
        LayoutRecordingBarBinding rb = recordingBar(binding);
        recordState = RecordState.IDLE;
        host.setRecording(false);
        stopDotBlink();
        recordHandler.removeCallbacksAndMessages(null);

        // Capture the trim selection (Feature: preview adjust — trim
        // start/end drag handles) before resetRecordingUi() wipes it.
        final float trimStart = rb.waveformPreview.getTrimStart();
        final float trimEnd = rb.waveformPreview.getTrimEnd();
        // v1247: amplitude history -> real waveform for the bubble. Snapshot NOW (resetRecordingUi() below clears ampCount);
        // the 28-bar reduction itself runs on the background thread.
        final float[] ampSnap = java.util.Arrays.copyOf(ampBuf, ampCount);
        // v1392: recorder's own duration (0 while an async start is still pending) — replaces the
        // MediaMetadataRetriever file-open on the release -> bubble critical path.
        final long recMs = recorder.getDuration();

        // Must release the preview MediaPlayer before recorder.stop() —
        // both would otherwise hold the same file at once (only matters if
        // Send is tapped straight from the paused-preview state). Cheap
        // (async internal release), stays on the main thread.
        previewPlayer.release();

        // Snap the input bar back to idle right away — this is pure View
        // work and has zero dependency on the recorder finalizing, so it
        // no longer waits behind stop()/trim() like it used to.
        resetRecordingUi(binding);

        // v1389: stop+merge is queued on the recorder thread (behind any in-flight start/pause), so a quick
        // send -> press-again can never stop the NEW recording; trim + wave + duration stay on AppBgExecutor.
        recorder.stopToFileAsync(activity, finalFile -> com.callx.app.utils.AppBgExecutor.execute(() -> {
            if (finalFile == null) {
                activity.runOnUiThread(() -> {
                    Toast.makeText(activity, "Recording was empty", Toast.LENGTH_SHORT).show();
                    if (recordingListener != null) recordingListener.onRecordingStateChanged(false);
                });
                return;
            }

            File toSend = finalFile;
            boolean trimmed = trimStart > TRIM_NOOP_EPSILON || trimEnd < 1f - TRIM_NOOP_EPSILON;
            if (trimmed) {
                File workDir = recorder.getWorkingDir();
                File out = new File(workDir != null ? workDir : finalFile.getParentFile(),
                        "vm_trim_" + System.currentTimeMillis() + ".m4a");
                File result = VoiceTrimmer.trim(finalFile, out, trimStart, trimEnd);
                if (result != null) {
                    finalFile.delete();
                    toSend = result;
                }
                // If VoiceTrimmer failed, silently fall back to sending the
                // untrimmed clip — a failed trim should never block a send.
            }

            final Uri uri = FileProvider.getUriForFile(
                    activity, activity.getPackageName() + ".fileprovider", toSend);

            // v1247: real waveform + exact duration, both off the main thread (a few ms for a normal note).
            final String wave = com.callx.app.utils.VoiceWave.encode(
                    ampSnap, ampSnap.length, trimmed ? trimStart : 0f, trimmed ? trimEnd : 1f);
            long durMs = 0L;
            if (recMs > 0) {
                durMs = trimmed ? Math.round((trimEnd - trimStart) * (double) recMs) : recMs;
            } else {
                // rare: recorder duration unknown -> fall back to probing the file
                try {
                    android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(toSend.getAbsolutePath());
                        String d = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (d != null) durMs = Long.parseLong(d);
                    } finally { mmr.release(); }
                } catch (Exception ignored) { /* duration is optional: Cloudinary's value fills it in after upload */ }
            }
            final long durationMs = durMs;

            activity.runOnUiThread(() -> {
                host.onVoiceNoteReady(uri, wave, durationMs);
                if (recordingListener != null) recordingListener.onRecordingStateChanged(false);
            });
        }));
    }

    /** Release happened before MIN_RECORD_DURATION_MS — treat like a
     *  cancel (discard the clip) but with a distinct hint, since the user
     *  likely tapped instead of holding rather than deliberately cancelling. */
    private void finishTooShort() {
        ActivityChatBinding binding = host.getBinding();
        recordState = RecordState.IDLE;
        host.setRecording(false);
        stopDotBlink();
        recordHandler.removeCallbacksAndMessages(null);
        previewPlayer.release();
        recorder.cancelAsync();   // v1033b: never blocks the release gesture on an in-flight start
        resetRecordingUi(binding);
        binding.chatIconBar.performHapticFeedback(HapticFeedbackConstants.REJECT);
        Toast.makeText(activity, "Hold the mic to record a voice message", Toast.LENGTH_SHORT).show();
        if (recordingListener != null) recordingListener.onRecordingStateChanged(false);
    }

    private void finishCancel() {
        ActivityChatBinding binding = host.getBinding();
        recordState = RecordState.IDLE;
        host.setRecording(false);
        stopDotBlink();
        recordHandler.removeCallbacksAndMessages(null);
        previewPlayer.release();
        recorder.cancelAsync();   // v1033b: never blocks the release gesture on an in-flight start
        resetRecordingUi(binding);
        Toast.makeText(activity, "Recording cancelled", Toast.LENGTH_SHORT).show();
        if (recordingListener != null) recordingListener.onRecordingStateChanged(false);
    }

    private void resetRecordingUi(ActivityChatBinding binding) {
        dragAxis = null;
        LayoutRecordingBarBinding rb = recordingBar(binding);

        animateMicScale(binding, 1f, OVERSHOOT);

        // PERF/flicker: hide the bar and restore the input capsule in the SAME frame (one relayout, no fade, no
        // in-between frame). The bar's inner rows are reset only AFTER it is GONE, so the locked UI can never
        // morph into the slide-to-cancel row while it is still on screen.
        rb.getRoot().animate().cancel();
        rb.getRoot().setVisibility(View.GONE);
        rb.getRoot().setAlpha(1f);
        binding.cvInputCapsule.setInputContentVisible(true);

        if (lockCardView != null) {
            lockCardView.animate().cancel();
            lockCardView.setVisibility(View.GONE);
            lockCardView.setTranslationY(0f);
            lockCardView.setAlpha(0f);
        }

        rb.llSlideCancel.setLayerType(View.LAYER_TYPE_NONE, null);
        rb.llSlideCancel.animate().cancel();   // a pending lock-time fade-out must not re-hide it later
        rb.llSlideCancel.setVisibility(View.VISIBLE);
        rb.llSlideCancel.setTranslationX(0f);
        rb.llSlideCancel.setAlpha(1f);

        rb.llRecordActions.animate().cancel();
        rb.llRecordActions.setAlpha(1f);
        rb.llRecordActions.setVisibility(View.GONE);
        rb.llRecordTopPreview.setVisibility(View.GONE);
        rb.llRecordTopLive.setVisibility(View.VISIBLE);
        setPauseResumeUi(rb, true /* showPause */);

        rb.waveformRecording.reset();
        rb.waveformPreview.reset();
        ampCount = 0;

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            binding.getRoot().setSystemGestureExclusionRects(java.util.Collections.emptyList());
        }
    }

    /** Reserves the mic's drag path (up for lock, left for cancel) so
     *  Android's edge/back gesture-nav can't intercept the swipe out from
     *  under the app — the lock gesture in particular is an upward swipe
     *  that starts very close to the bottom edge, right where system
     *  gesture nav also listens. No-op before API 29 (no such API). */
    private void excludeDragZoneFromSystemGestures(ActivityChatBinding binding) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return;
        View root = binding.getRoot();
        View iconBar = binding.chatIconBar;
        android.graphics.Rect micLocal = binding.chatIconBar.getMicBoundsInView();
        if (iconBar.getWidth() == 0 || root.getWidth() == 0) return;

        final int[] barLoc = exBarLoc, rootLoc = exRootLoc;
        iconBar.getLocationInWindow(barLoc);
        root.getLocationInWindow(rootLoc);
        int micX = barLoc[0] + micLocal.left;
        int micY = barLoc[1] + micLocal.top;

        int pad = (int) (16f * activity.getResources().getDisplayMetrics().density);
        exRect.set(Math.max(0, micX - rootLoc[0] - (int) maxCancelDragPx - pad),
                Math.max(0, micY - rootLoc[1] - (int) maxLockDragPx - pad),
                micX - rootLoc[0] + micLocal.width() + pad,
                micY - rootLoc[1] + micLocal.height() + pad);
        root.setSystemGestureExclusionRects(exList);
    }

    // PERF ADV: this alpha blink runs INFINITE-repeat for the entire
    // recording session, at the same time the waveform view is already
    // repainting on every amplitude tick — without a hardware layer, every
    // single blink frame re-runs a full software invalidate+draw of the dot
    // ImageView (measure/draw dispatch down from its parent), competing with
    // the waveform for the same frame budget. Same trick the send-in spring
    // (playSendInAnimation) and the RecyclerView fling switch already use
    // elsewhere in this app: cache the (tiny, 10dp) dot as a GPU texture for
    // the animation's lifetime — once built, every alpha-only frame after
    // that is a cheap composited blend of the cached texture, not a redraw —
    // and release it back to LAYER_TYPE_NONE the instant the blink stops so
    // an idle dot never keeps a GPU texture pinned for no reason.
    private void startDotBlink(View dot) {
        stopDotBlink();
        dot.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        dotBlinkAnim = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f);
        dotBlinkAnim.setDuration(600);
        dotBlinkAnim.setRepeatMode(ObjectAnimator.REVERSE);
        dotBlinkAnim.setRepeatCount(ObjectAnimator.INFINITE);
        dotBlinkAnim.start();
    }

    private void stopDotBlink() {
        if (dotBlinkAnim != null) {
            View dot = (View) dotBlinkAnim.getTarget();
            dotBlinkAnim.cancel();
            dotBlinkAnim = null;
            if (dot != null && dot.getLayerType() != View.LAYER_TYPE_NONE) {
                dot.setLayerType(View.LAYER_TYPE_NONE, null);
            }
        }
    }

    private static String formatTimer(long ms) {
        long s = ms / 1000, m = s / 60;
        s %= 60;
        StringBuilder sb = new StringBuilder(5);
        if (m < 10) sb.append('0');
        sb.append(m).append(':');
        if (s < 10) sb.append('0');
        sb.append(s);
        return sb.toString();
    }

    /** MediaRecorder.getMaxAmplitude() is linear 0..32767 — a log curve
     *  reads much closer to how loudness actually looks on a waveform. */
    private static float normalizeAmplitude(int amp) {
        if (amp <= 0) return 0.06f;
        double norm = Math.log10(1 + amp) / Math.log10(32767);
        return (float) Math.max(0.06, Math.min(1.0, norm));
    }

}
