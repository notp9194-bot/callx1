package com.callx.app.videonote;

import android.Manifest;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Looper;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.io.File;
import java.util.Map;

/**
 * Glue for the circular video-note feature on the chat screen:
 *   camera-icon swipe-up  ->  permissions  ->  recorder overlay  ->  send.
 *
 * Construct in ChatActivity#onCreate (registers an ActivityResultLauncher,
 * so it must exist before the activity is STARTED).
 */
public final class VideoNoteController implements DefaultLifecycleObserver {

    public interface Sender {
        /** file is a local mp4 (already trimmed), durationMs its length. */
        void sendVideoNote(@NonNull Uri file, long durationMs);
    }

    private final AppCompatActivity act;
    private final VideoNoteOverlay overlay;
    private final ActivityResultLauncher<String[]> permLauncher;

    public VideoNoteController(@NonNull AppCompatActivity act, @NonNull Sender sender) {
        this.act = act;
        this.overlay = new VideoNoteOverlay(act, (File f, long ms) -> sender.sendVideoNote(Uri.fromFile(f), ms));
        this.permLauncher = act.registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                (Map<String, Boolean> res) -> {
                    if (hasCamera()) {
                        if (!hasMic()) {
                            Toast.makeText(act, "Mic permission nahi — video bina awaaz ke record hoga",
                                    Toast.LENGTH_SHORT).show();
                        }
                        overlay.show();
                    } else if (!com.callx.app.utils.PermissionSettingsDialog.showIfBlocked(
                            act, Manifest.permission.CAMERA, "Camera")) {
                        Toast.makeText(act, "Camera permission chahiye", Toast.LENGTH_SHORT).show();
                    }
                });
        act.getLifecycle().addObserver(this);
    }

    private boolean warmed;

    /**
     * v1400: early intent (finger down on the camera icon — the swipe-up starts there). Builds the overlay views and the
     * CameraX kit right after the touch is dispatched, so the swipe is still instant, but a chat open that never
     * touches the camera icon (almost every open) builds NOTHING. Idempotent; main thread.
     */
    public void warmNow() {
        if (warmed) return;
        warmed = true;
        act.getWindow().getDecorView().post(overlay::prewarm);
    }

    /** Camera icon swiped up. */
    public void startFromSwipe() {
        if (overlay.isShowing()) return;
        if (hasCamera() && hasMic()) {
            overlay.show();
        } else {
            permLauncher.launch(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO});
        }
    }

    private boolean hasCamera() {
        return ContextCompat.checkSelfPermission(act, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasMic() {
        return ContextCompat.checkSelfPermission(act, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onStop(@NonNull LifecycleOwner owner) { overlay.onActivityStop(); }

    @Override public void onDestroy(@NonNull LifecycleOwner owner) { overlay.dismiss(); }
}
