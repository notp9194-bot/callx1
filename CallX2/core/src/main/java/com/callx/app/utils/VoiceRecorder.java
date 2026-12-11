package com.callx.app.utils;

import android.content.Context;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * VoiceRecorder — thin wrapper around MediaRecorder for voice messages.
 *
 * Usage:
 *   VoiceRecorder recorder = new VoiceRecorder();
 *   recorder.start(context);   // begin recording
 *   Uri uri = recorder.stop(context);  // finish & get file URI
 *   recorder.cancel();         // discard without saving
 *
 * ── Pause/resume implementation ─────────────────────────────────────────
 * Pause/resume is implemented as SEGMENTS rather than MediaRecorder's own
 * pause()/resume() calls. Reason: MediaRecorder#pause() leaves the output
 * file's MP4 header (the "moov" box) unwritten — that box is only finalized
 * on stop() — so a file that's merely paused is NOT a valid, playable
 * container yet. That's exactly why the paused-preview Play button used to
 * do nothing: VoicePreviewPlayer.prepare()/MediaPlayer#prepare() on that
 * half-written file failed silently.
 *
 * Instead, pause() here fully stops+releases the recorder (which DOES
 * finalize the current segment into a normal, playable .m4a) and resume()
 * starts a NEW MediaRecorder into a NEW segment file. Every finalized
 * segment is kept in {@link #segments}. getOutputFilePathForPreview()
 * returns the single segment directly (fast path — no merge) or, if the
 * user paused more than once, merges every finalized segment into one temp
 * file via {@link VoiceSegmentMerger} so Play always has a complete,
 * playable clip of everything recorded so far. stop() does the same merge
 * (if needed) to produce the final sent file.
 */
public class VoiceRecorder {

    private MediaRecorder mediaRecorder;
    private File          currentSegmentFile;
    private File          dir;
    private volatile long startedAt;
    /** Application context, kept only for resume()'s Context-aware
     *  MediaRecorder(Context) constructor on API 31+ — set in start(). */
    private Context appContext;

    /** ms accumulated across all completed record segments, i.e. everything
     *  BEFORE the current (possibly still running) segment. Rolled into
     *  getDuration() so the timer/waveform stay correct across pause/resume
     *  instead of resetting or double-counting the paused gap. */
    private volatile long elapsedBeforeSegment = 0L;
    private boolean paused = false;

    /** Every segment finalized so far (i.e. every completed pause), in
     *  recording order. Does NOT include the in-progress segment. */
    private final List<File> segments = new ArrayList<>();

    /** Cached merge of all finalized segments, so repeated preview-Play
     *  taps don't re-run the muxer every time. Invalidated whenever a new
     *  segment is finalized (pause()). */
    private File cachedPreviewFile;

    public VoiceRecorder() {}

    // ── v1033: async start (mic press no longer blocks the gesture) ─────────
    // MediaRecorder prepare()+start() (encoder init, file create, mic open) is 30-150 ms of blocking work.
    // startAsync() runs it on a dedicated single thread so the UI (bar, haptic, animations) reacts instantly.
    // All state-changing methods are synchronized, so stop/cancel/pause queue safely behind an in-flight start.
    private static final ExecutorService START_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voice-rec-start");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** Bumped by startAsync/cancel/stop so a start that is still queued after a quick release never starts. */
    private final AtomicInteger epoch = new AtomicInteger();
    private volatile boolean starting = false;

    public interface StartCallback { void onStarted(boolean ok); }

    public interface PauseCallback { void onPaused(boolean ok, String previewPath); }

    private static volatile boolean prewarmed = false;

    /** v1033b: idle-time warm-up (cache dir + native MediaRecorder JNI/class init). Does NOT open the mic. */
    public static void prewarm(Context ctx) {
        if (prewarmed) return;
        prewarmed = true;
        final Context app = ctx.getApplicationContext();
        START_EXEC.execute(() -> {
            try {
                File d = new File(app.getCacheDir(), "voice");
                if (!d.exists()) d.mkdirs();
                MediaRecorder mr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        ? new MediaRecorder(app) : new MediaRecorder();
                mr.release();
            } catch (Throwable ignored) {}
        });
    }

    /** Main-thread call. Finalizes the segment (stop+release), builds the preview file (merge when paused more than once)
     *  — all off the main thread. Callback on main with the preview path (null when nothing playable). */
    public void pauseAsync(PauseCallback cb) {
        final int my = epoch.get();
        START_EXEC.execute(() -> {
            boolean ok = false;
            String path = null;
            synchronized (VoiceRecorder.this) {
                if (epoch.get() == my) {
                    ok = pause();
                    if (ok) path = getOutputFilePathForPreview();
                }
            }
            final boolean r = ok;
            final String p = path;
            if (cb != null) MAIN.post(() -> cb.onPaused(r, p));
        });
    }

    /** Main-thread call. New segment recorder is created/started off the main thread. */
    public void resumeAsync(StartCallback cb) {
        final int my = epoch.get();
        starting = true;
        START_EXEC.execute(() -> {
            boolean ok = false;
            try {
                synchronized (VoiceRecorder.this) {
                    if (epoch.get() == my) ok = resume();
                }
            } finally {
                starting = false;
            }
            final boolean res = ok;
            if (cb != null) MAIN.post(() -> cb.onStarted(res));
        });
    }

    /** Main-thread call, never blocks: a queued start is skipped immediately, the file cleanup runs on the recorder thread. */
    public void cancelAsync() {
        epoch.incrementAndGet();
        START_EXEC.execute(this::cleanup);
    }

    public interface FileCallback { void onFile(File fileOrNull); }

    /** v1389: stop+merge on the recorder thread — serialized BEHIND any in-flight/queued start, pause or resume, so a
     *  quick send -> press-again can never stop the NEW recording. The epoch bump happens now (main thread) so a
     *  still-queued start is skipped. cb runs on the recorder thread: hop to another executor for heavy work
     *  (trim / upload) so the next recording start is never queued behind it. File is null when nothing was recorded. */
    public void stopToFileAsync(Context ctx, FileCallback cb) {
        final Context app = ctx.getApplicationContext();
        epoch.incrementAndGet();
        START_EXEC.execute(() -> {
            File f = null;
            try { f = stopToFile(app); } catch (Throwable ignored) {}
            if (cb != null) cb.onFile(f);
        });
    }

    /** True from startAsync() until the background start finished (or was skipped). */
    public boolean isStarting() { return starting; }

    /** Main-thread call. Callback is posted to the main thread; ok=false when failed OR cancelled before it ran. */
    public void startAsync(Context ctx, StartCallback cb) {
        final Context app = ctx.getApplicationContext();
        final int my = epoch.incrementAndGet();
        elapsedBeforeSegment = 0L;
        starting = true;
        START_EXEC.execute(() -> {
            boolean ok = false;
            try {
                synchronized (VoiceRecorder.this) {
                    if (epoch.get() == my) ok = start(app);
                }
            } finally {
                starting = false;
            }
            final boolean res = ok;
            if (cb != null) MAIN.post(() -> cb.onStarted(res));
        });
    }

    /** Pause/resume needs API 24 for MediaRecorder itself to be safely
     *  stop()-able and restart()-able mid-gesture on some OEM builds —
     *  callers below that should hide the pause control and keep the old
     *  hold-to-record-then-send/delete flow. */
    public static boolean isPauseResumeSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N;
    }

    public boolean isPaused() {
        return paused;
    }

    /** Pause the current recording segment. Finalizes it (stop+release) so
     *  it becomes an immediately-playable file for the preview player, then
     *  waits for resume()/stop() before continuing. No-op if not currently
     *  recording or already paused, or on APIs below 24. */
    public synchronized boolean pause() {
        if (mediaRecorder == null || paused || !isPauseResumeSupported()) return false;
        try {
            mediaRecorder.stop();
        } catch (Exception e) {
            // Segment too short / recorder in a bad state — discard it
            // rather than leaving a broken file in the segments list.
            try { mediaRecorder.release(); } catch (Exception ignored) {}
            mediaRecorder = null;
            if (currentSegmentFile != null && currentSegmentFile.exists()) currentSegmentFile.delete();
            currentSegmentFile = null;
            return false;
        }
        try { mediaRecorder.release(); } catch (Exception ignored) {}
        mediaRecorder = null;

        if (currentSegmentFile != null && currentSegmentFile.exists() && currentSegmentFile.length() > 0) {
            segments.add(currentSegmentFile);
        }
        currentSegmentFile = null;
        elapsedBeforeSegment += android.os.SystemClock.elapsedRealtime() - startedAt;
        paused = true;
        invalidatePreviewCache();
        return true;
    }

    /** Resume recording into a brand-new segment file. No-op if not paused. */
    public synchronized boolean resume() {
        if (!paused || dir == null || !isPauseResumeSupported()) return false;
        try {
            currentSegmentFile = new File(dir, "vm_" + System.currentTimeMillis() + ".m4a");
            MediaRecorder mr = createRecorder();
            mr.setAudioSource(MediaRecorder.AudioSource.MIC);
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            applyAudioParams(mr);
            mr.setOutputFile(currentSegmentFile.getAbsolutePath());
            mr.prepare();
            mr.start();
            mediaRecorder = mr;
            startedAt = android.os.SystemClock.elapsedRealtime();   // v1390: monotonic (wall-clock jumps no longer glitch the timer)
            paused = false;
            return true;
        } catch (IOException | RuntimeException e) {
            mediaRecorder = null;
            currentSegmentFile = null;
            return false;
        }
    }

    /**
     * Path to a file that can be handed straight to a MediaPlayer to
     * preview everything recorded so far, while still paused (not sent).
     * Fast path when there's only one finalized segment; merges all
     * finalized segments together (cached) otherwise. Null if nothing has
     * been finalized yet (e.g. paused before the minimum segment length).
     */
    public synchronized String getOutputFilePathForPreview() {
        if (segments.isEmpty()) return null;
        if (segments.size() == 1) return segments.get(0).getAbsolutePath();
        if (cachedPreviewFile != null && cachedPreviewFile.exists()) {
            return cachedPreviewFile.getAbsolutePath();
        }
        File out = new File(dir, "vm_preview_" + System.currentTimeMillis() + ".m4a");
        File merged = VoiceSegmentMerger.merge(segments, out);
        cachedPreviewFile = merged;
        return merged != null ? merged.getAbsolutePath() : null;
    }

    private void invalidatePreviewCache() {
        if (cachedPreviewFile != null && cachedPreviewFile.exists()) cachedPreviewFile.delete();
        cachedPreviewFile = null;
    }

    /**
     * Start recording to a temp .m4a file in the app cache.
     * @return true if recording started successfully, false on failure.
     */
    public synchronized boolean start(Context ctx) {
        try {
            appContext = ctx.getApplicationContext();
            dir = new File(ctx.getCacheDir(), "voice");
            if (!dir.exists()) dir.mkdirs();
            currentSegmentFile = new File(dir, "vm_" + System.currentTimeMillis() + ".m4a");
            segments.clear();
            cachedPreviewFile = null;

            mediaRecorder = createRecorder();
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            applyAudioParams(mediaRecorder);
            mediaRecorder.setOutputFile(currentSegmentFile.getAbsolutePath());
            mediaRecorder.prepare();
            mediaRecorder.start();
            startedAt = android.os.SystemClock.elapsedRealtime();   // v1390: monotonic (wall-clock jumps no longer glitch the timer)
            elapsedBeforeSegment = 0L;
            paused = false;
            return true;
        } catch (IOException | RuntimeException e) {
            cleanup();
            return false;
        }
    }

    // v848: compact profile for SHORT voice captions (voice-on-photo): AAC mono, 32 kbps, 22.05 kHz —
    // about half the bytes of the default 64 kbps / 44.1 kHz, so upload, download and decrypt are
    // ~2x faster; still clear for speech. Default (voice messages) is unchanged.
    private boolean compact = false;

    public VoiceRecorder setCompact(boolean compact) {
        this.compact = compact;
        return this;
    }

    private void applyAudioParams(MediaRecorder mr) {
        if (compact) {
            mr.setAudioChannels(1);
            mr.setAudioEncodingBitRate(32000);
            mr.setAudioSamplingRate(22050);
        } else {
            mr.setAudioEncodingBitRate(64000);
            mr.setAudioSamplingRate(44100);
        }
    }

    private MediaRecorder createRecorder() {
        if (mediaRecorder != null) {
            try { mediaRecorder.release(); } catch (Exception ignored) {}
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && appContext != null) {
            return new MediaRecorder(appContext);
        }
        //noinspection deprecation
        return new MediaRecorder();
    }

    /**
     * Stop recording and return a content URI for the recorded file — the
     * finalized current segment plus any earlier paused segments, merged
     * into one file if there was more than one. Returns null if nothing
     * was recorded or the file is empty.
     */
    public Uri stop(Context ctx) {
        File finalFile = stopToFile(ctx);
        if (finalFile == null) return null;
        return FileProvider.getUriForFile(
                ctx,
                ctx.getPackageName() + ".fileprovider",
                finalFile
        );
    }

    /**
     * Same as {@link #stop(Context)} but returns the plain {@link File}
     * instead of wrapping it in a content Uri — needed by callers that
     * want to post-process the file (e.g. {@link VoiceTrimmer} cutting it
     * down to the user's selected trim window) before it gets uploaded.
     * Returns null if nothing was recorded or the file is empty.
     */
    public synchronized File stopToFile(Context ctx) {
        epoch.incrementAndGet(); // a still-queued async start must not begin after a stop
        // Finalize whatever's still actively recording (if not already
        // paused) so it becomes part of the segment list.
        if (mediaRecorder != null) {
            try { mediaRecorder.stop(); } catch (Exception ignored) {}
            try { mediaRecorder.release(); } catch (Exception ignored) {}
            mediaRecorder = null;
            if (currentSegmentFile != null && currentSegmentFile.exists() && currentSegmentFile.length() > 0) {
                segments.add(currentSegmentFile);
            }
            currentSegmentFile = null;
        }
        paused = false;

        if (segments.isEmpty()) return null;

        File finalFile;
        if (segments.size() == 1) {
            finalFile = segments.get(0);
        } else {
            File out = new File(dir, "vm_final_" + System.currentTimeMillis() + ".m4a");
            finalFile = VoiceSegmentMerger.merge(segments, out);
            // Individual segments are no longer needed once merged.
            for (File seg : segments) {
                if (seg != null && seg.exists()) seg.delete();
            }
        }
        invalidatePreviewCache();
        segments.clear();

        if (finalFile == null || !finalFile.exists() || finalFile.length() == 0) return null;
        return finalFile;
    }

    /** Directory recordings are written into — needed by callers (e.g.
     *  ChatMediaController) that create a sibling temp file for
     *  VoiceTrimmer's output. */
    public File getWorkingDir() {
        return dir;
    }

    /** Total recorded duration in ms, correct across any number of
     *  pause()/resume() cycles — does NOT include time spent paused. */
    public long getDuration() {
        if (starting) return elapsedBeforeSegment; // async start/resume not finished yet — startedAt is not valid
        long current = paused ? 0L : (android.os.SystemClock.elapsedRealtime() - startedAt);
        return elapsedBeforeSegment + current;
    }

    /**
     * Current peak amplitude (0..32767) since the last call, straight from
     * MediaRecorder — used to drive the live waveform bars while recording.
     * Safe to call at any time; returns 0 if nothing is recording or the
     * platform call fails (some OEM MediaRecorder implementations throw
     * IllegalStateException in edge cases around start/stop).
     */
    public int getMaxAmplitudeSafe() {
        final MediaRecorder mr = mediaRecorder;
        if (starting || mr == null) { lastAmplitude = 0; return 0; }
        // getMaxAmplitude() is a call into the media server: run it off the UI thread
        // and hand back the previous sample (one tick, ~100ms, behind).
        if (!amplitudePending) {
            amplitudePending = true;
            AMP_EXEC.execute(() -> {
                try {
                    lastAmplitude = mr.getMaxAmplitude();
                } catch (RuntimeException e) {   // recorder paused/released meanwhile
                    lastAmplitude = 0;
                } finally {
                    amplitudePending = false;
                }
            });
        }
        return lastAmplitude;
    }

    private static final ExecutorService AMP_EXEC = Executors.newSingleThreadExecutor(r -> new Thread(r, "voice-amp"));
    private volatile int lastAmplitude;
    private volatile boolean amplitudePending;

    /** Cancel and discard the current recording (including any earlier
     *  paused segments) without saving. */
    public void cancel() {
        epoch.incrementAndGet(); // a still-queued async start must not begin after a cancel
        cleanup();
    }

    private synchronized void cleanup() {
        try { if (mediaRecorder != null) mediaRecorder.release(); } catch (Exception ignored) {}
        mediaRecorder = null;
        if (currentSegmentFile != null && currentSegmentFile.exists()) currentSegmentFile.delete();
        currentSegmentFile = null;
        for (File seg : segments) {
            if (seg != null && seg.exists()) seg.delete();
        }
        segments.clear();
        invalidatePreviewCache();
        paused = false;
        elapsedBeforeSegment = 0L;
    }
}
