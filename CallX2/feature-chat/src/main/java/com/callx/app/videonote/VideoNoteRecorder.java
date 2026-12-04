package com.callx.app.videonote;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;

import com.callx.app.cache.CameraProviderCache;
import com.callx.app.utils.AppBgExecutor;
import com.callx.app.utils.VideoNote;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;

/**
 * CameraX engine for circular video notes. PERF choices:
 *  - Preview + VideoCapture ONLY (no ImageCapture -> one less camera stream).
 *  - SD (480p) quality + 1.5 Mbps target: tiny file, light encoder load,
 *    and the upload can be a raw passthrough (VideoCompressor ORIGINAL).
 *  - Provider comes from CameraProviderCache (already warm from CallxApp).
 *  - Use-case objects are built off the main thread, bound on main.
 *  - Output is a plain cache File (no MediaStore insert / scan round trip).
 */
public final class VideoNoteRecorder {

    private static final String TAG = "VideoNoteRecorder";
    private static final int TARGET_BITRATE = 900_000;   // ~6.7 MB per 60 s: keeps the E2E raw upload < 10 MB without a transcode

    /**
     * Pre-built CameraX use cases. Building Preview/Recorder/VideoCapture is the
     * slow part of the first swipe, so the overlay builds ONE kit at prewarm and
     * bind() just takes it. A kit is single-use (taken, then replaced in the
     * background after release()), so no use case is ever shared between sessions.
     */
    private static final class Kit {
        final Preview preview;
        final Recorder recorder;
        final VideoCapture<Recorder> videoCapture;
        Kit(Preview p, Recorder r, VideoCapture<Recorder> vc) { preview = p; recorder = r; videoCapture = vc; }
    }

    private static final Object KIT_LOCK = new Object();
    private static Kit spareKit;
    private static boolean kitBuilding;

    private static Kit buildKit() {
        final Preview p = new Preview.Builder().build();
        final Recorder r = new Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.SD,
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
                .setTargetVideoEncodingBitRate(TARGET_BITRATE)
                .build();
        // Front lens: the preview is mirrored, so mirror the recorded video too (what you saw = what is sent).
        // ON_FRONT_ONLY follows the lens across camera flips.
        return new Kit(p, r, new VideoCapture.Builder<>(r)
                .setMirrorMode(androidx.camera.core.MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                .build());
    }

    /** Build the spare kit off the main thread (no-op if one is ready / being built). */
    public static void prewarmKit() {
        synchronized (KIT_LOCK) {
            if (spareKit != null || kitBuilding) return;
            kitBuilding = true;
        }
        AppBgExecutor.execute(() -> {
            Kit k = null;
            try { k = buildKit(); } catch (Throwable t) { Log.w(TAG, "kit prewarm failed", t); }
            synchronized (KIT_LOCK) { spareKit = k; kitBuilding = false; }
        });
    }

    private static Kit takeKit() {
        synchronized (KIT_LOCK) {
            Kit k = spareKit;
            spareKit = null;
            return k;
        }
    }

    public interface Callback {
        void onCameraReady(boolean hasFlash);
        void onRecordingStarted();
        /** recorded (pause-aware) duration, ~every 100-500ms */
        void onDuration(long ms);
        void onFinished(@NonNull File file, long durationMs);
        void onError(@NonNull String msg);
    }

    private final Context app;
    private final LifecycleOwner owner;
    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());

    private ProcessCameraProvider provider;
    private Preview preview;
    private VideoCapture<Recorder> videoCapture;
    private Recorder recorder;
    private Camera camera;
    private Recording active;
    private File outFile;
    private PreviewView previewView;

    private int lens = CameraSelector.LENS_FACING_FRONT;
    private boolean torch;
    private boolean recording;
    private boolean paused;
    private boolean discardOnFinalize;
    private boolean released;
    private int bindToken;

    public VideoNoteRecorder(@NonNull Context ctx, @NonNull LifecycleOwner owner, @NonNull Callback cb) {
        this.app = ctx.getApplicationContext();
        this.owner = owner;
        this.cb = cb;
    }

    public boolean isRecording() { return recording; }
    public boolean isPaused() { return paused; }
    public boolean isFront() { return lens == CameraSelector.LENS_FACING_FRONT; }
    public boolean isTorchOn() { return torch; }

    // ── camera bind ─────────────────────────────────────────────────────
    public void bind(@NonNull PreviewView pv) {
        this.previewView = pv;
        final int token = ++bindToken;
        final ListenableFuture<ProcessCameraProvider> f = CameraProviderCache.get(app);
        if (f == null) { cb.onError("Camera available nahi"); return; }
        f.addListener(() -> {
            if (released || token != bindToken) return;
            try { provider = f.get(); } catch (Exception e) { cb.onError("Camera start nahi hua"); return; }
            final Kit ready = takeKit();
            if (ready != null) {
                // FAST PATH: use cases were built at prewarm -> only bindToLifecycle is left.
                bindKit(ready, token);
                return;
            }
            // cold path (no spare kit yet / flip): build use cases off the UI thread, bind on main
            AppBgExecutor.execute(() -> {
                final Kit k = buildKit();
                main.post(() -> bindKit(k, token));
            });
        }, ContextCompat.getMainExecutor(app));
    }

    private void bindKit(@NonNull Kit k, int token) {
        if (released || token != bindToken) return;
        try {
            final CameraSelector sel = new CameraSelector.Builder().requireLensFacing(lens).build();
            provider.unbindAll();
            k.preview.setSurfaceProvider(previewView.getSurfaceProvider());
            camera = provider.bindToLifecycle(owner, sel, k.preview, k.videoCapture);
            preview = k.preview; recorder = k.recorder; videoCapture = k.videoCapture;
            torch = false;
            cb.onCameraReady(camera.getCameraInfo().hasFlashUnit());
        } catch (Exception e) {
            Log.e(TAG, "bind failed", e);
            cb.onError("Camera start nahi hua");
        }
    }

    // ── recording ───────────────────────────────────────────────────────
    @SuppressLint("MissingPermission")
    public void start() {
        if (recorder == null || recording || released) return;
        try {
            File dir = new File(app.getCacheDir(), "videonote");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            outFile = new File(dir, "vn_" + System.nanoTime() + ".mp4");
            PendingRecording pr = recorder.prepareRecording(app,
                    new FileOutputOptions.Builder(outFile).build());
            if (ContextCompat.checkSelfPermission(app, android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                pr = pr.withAudioEnabled();
            }
            discardOnFinalize = false;
            paused = false;
            recording = true;
            active = pr.start(ContextCompat.getMainExecutor(app), this::onEvent);
        } catch (Exception e) {
            recording = false;
            Log.e(TAG, "start failed", e);
            cb.onError("Recording shuru nahi hui");
        }
    }

    private void onEvent(VideoRecordEvent ev) {
        if (ev instanceof VideoRecordEvent.Start) {
            cb.onRecordingStarted();
        } else if (ev instanceof VideoRecordEvent.Status) {
            long ms = ev.getRecordingStats().getRecordedDurationNanos() / 1_000_000L;
            cb.onDuration(ms);
            if (ms >= VideoNote.MAX_DURATION_MS) stop();
        } else if (ev instanceof VideoRecordEvent.Finalize) {
            VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) ev;
            long ms = fin.getRecordingStats().getRecordedDurationNanos() / 1_000_000L;
            recording = false;
            paused = false;
            active = null;
            final File f = outFile;
            if (discardOnFinalize || released) {
                if (f != null) //noinspection ResultOfMethodCallIgnored
                    f.delete();
                return;
            }
            if (fin.hasError() && (f == null || !f.exists() || f.length() < 1024)) {
                cb.onError("Video record nahi ho paya");
                return;
            }
            if (ms < VideoNote.MIN_DURATION_MS) {
                if (f != null) //noinspection ResultOfMethodCallIgnored
                    f.delete();
                cb.onError("Video bahut chhota hai");
                return;
            }
            if (f != null) cb.onFinished(f, ms);
        }
    }

    public void pause() {
        if (active != null && recording && !paused) { active.pause(); paused = true; }
    }

    public void resume() {
        if (active != null && recording && paused) { active.resume(); paused = false; }
    }

    /** Stop and deliver the file via Callback#onFinished. */
    public void stop() {
        if (active != null) active.stop();
    }

    /** Stop and throw the clip away (no callback). */
    public void cancelRecording() {
        discardOnFinalize = true;
        if (active != null) active.stop();
        else if (outFile != null) //noinspection ResultOfMethodCallIgnored
            outFile.delete();
    }

    // ── controls ────────────────────────────────────────────────────────
    public void toggleTorch() {
        if (camera == null || !camera.getCameraInfo().hasFlashUnit()) return;
        torch = !torch;
        camera.getCameraControl().enableTorch(torch);
    }

    /** Rebinds the other lens. If a recording is running it is restarted (CameraX can't switch lens live). */
    public void flip() {
        if (previewView == null) return;
        final boolean wasRecording = recording;
        if (wasRecording) cancelRecording();
        lens = isFront() ? CameraSelector.LENS_FACING_BACK : CameraSelector.LENS_FACING_FRONT;
        bind(previewView);
        if (wasRecording) {
            // start again as soon as the new camera is bound
            main.postDelayed(new Runnable() {
                int tries;
                @Override public void run() {
                    if (released) return;
                    if (recorder != null && !recording && active == null) { start(); return; }
                    if (++tries < 20) main.postDelayed(this, 60);
                }
            }, 120);
        }
    }

    public void release() {
        released = true;
        bindToken++;
        main.removeCallbacksAndMessages(null);
        discardOnFinalize = true;
        try { if (active != null) active.close(); } catch (Exception ignored) {}
        active = null;
        try {
            if (camera != null && torch) camera.getCameraControl().enableTorch(false);
        } catch (Exception ignored) {}
        try {
            if (provider != null) {
                if (preview != null) provider.unbind(preview);
                if (videoCapture != null) provider.unbind(videoCapture);
            }
        } catch (Exception ignored) {}
        preview = null; videoCapture = null; recorder = null; camera = null;
        prewarmKit();   // next swipe gets a fresh pre-built kit too
    }

    @Nullable
    public File getOutFile() { return outFile; }
}
