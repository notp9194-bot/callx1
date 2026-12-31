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
 * Handles media pickers (image/video/audio/file/camera/wallpaper),
 * media upload, GIF sending, and voice recording.
 */
public class ChatMediaController {

    public static final int REQ_AUDIO  = 200;
    public static final int REQ_CAMERA = 300;

    private final AppCompatActivity activity;
    private final ChatActivityDelegate delegate;

    private ActivityResultLauncher<String>  imagePicker;
    private ActivityResultLauncher<String>  stickerPicker;
    private ActivityResultLauncher<Intent>  gifPickerLauncher;
    private ActivityResultLauncher<String>  videoPicker;
    private ActivityResultLauncher<String>  audioPicker;
    private ActivityResultLauncher<String>  filePicker;
    private ActivityResultLauncher<Intent>  pdfToolsLauncher;
    private ActivityResultLauncher<Intent>  moreAppsChooser;
    private ActivityResultLauncher<Intent>  chatCameraLauncher;
    private ActivityResultLauncher<String>  wallpaperPicker;
    private ActivityResultLauncher<PickVisualMediaRequest> multiMediaPicker;
    private ActivityResultLauncher<Intent>  mediaEditLauncher;

    // Practical cap on a single multi-select grab (PickMultipleVisualMedia itself
    // has no max on API 34+ photo picker; OEM galleries below that vary).
    private static final int MAX_MULTI_PICK = 30;

    // NOTE: camera capture no longer keeps a cameraOutputUri field here at
    // all — ChatCameraActivity (the in-app camera, see chatCameraLauncher
    // above) owns its own MediaStore write and hands back a plain Uri string
    // in the activity result, so there's nothing for this controller to lose
    // across a process death. See chatCameraLauncher's comment for the full
    // history of the bug this replaced.

    // Recent-media strip/grid: one MediaStore query per sheet-open, shared by
    // both RecyclerViews (grid just gets a longer slice of the same list).
    private static final int RECENT_MEDIA_LIMIT = 60;
    // PERF: created lazily (first attach-sheet open) instead of on every chat open.
    private ExecutorService mediaQueryExecutorRef;
    private synchronized ExecutorService mediaQueryExecutor() {
        if (mediaQueryExecutorRef == null) mediaQueryExecutorRef = Executors.newSingleThreadExecutor();
        return mediaQueryExecutorRef;
    }

    // ── Feature 2 & 6: Upload queue — concurrency-limited, network-aware ──────
    /** Max 3 simultaneous uploads; auto-pauses when offline, resumes on reconnect. */
    private MediaUploadQueue uploadQueue;

    // ── Feature 5: Per-item cancel ─────────────────────────────────────────────
    /**
     * IDs of bubbles whose upload should be abandoned. Checked by the queue
     * before starting a task and by upload callbacks before each stage.
     * Thread-safe ConcurrentHashMap-backed set — may be read/written from
     * any thread without additional locking.
     */
    private final Set<String> cancelledIds =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    // v1390: voice recording lives in VoiceRecordController (shared with group chat). These are thin delegates so
    // ChatActivity and RecordingPreviewController keep the exact same API.
    public interface RecordingStateListener {
        void onRecordingStateChanged(boolean recording);
    }

    /** Fired from the SAME 100ms tick that already drives the waveform bar — see RecordingPreviewController. */
    public interface AmplitudeListener {
        void onAmplitudeSample(float level0to1);
    }

    private final VoiceRecordController voice;

    public void setRecordingListener(RecordingStateListener listener) {
        voice.setRecordingListener(listener == null ? null : listener::onRecordingStateChanged);
    }

    public void setAmplitudeListener(AmplitudeListener listener) {
        voice.setAmplitudeListener(listener == null ? null : listener::onAmplitudeSample);
    }

    /** Wires the press-hold gesture onto the mic button. Call once, after the binding is inflated. */
    public void attachMicGesture() { voice.attachMicGesture(); }

    /** Idle prewarm of the recording bar / lock card / recorder (see VoiceRecordController). */
    public void prewarmRecordingBar() { voice.prewarmRecordingBar(); }

    /** v1400: early-intent (input focus) warm-up of the recording bar for users who never recorded yet. */
    public void warmRecordingBarNow() { voice.warmRecordingBarNow(); }

    /** Called after the user grants RECORD_AUDIO from the permission dialog. */
    public void onAudioPermissionGranted() { voice.onAudioPermissionGranted(); }

    public ChatMediaController(AppCompatActivity activity, ChatActivityDelegate delegate) {
        this.activity = activity;
        this.delegate = delegate;
        this.voice = new VoiceRecordController(activity, new VoiceRecordController.Host() {
            @Override public ActivityChatBinding getBinding() { return delegate.getBinding(); }
            @Override public void setRecording(boolean recording) { delegate.setRecording(recording); }
            @Override public void onVoiceNoteReady(Uri uri, String wave, long durationMs) {
                sendVoiceLocalFirst(uri, wave, durationMs);
            }
        });
        // ULTRA-OPT: uploadQueue is NOT constructed here anymore — see
        // getUploadQueue() below. It used to be `new MediaUploadQueue(activity)`
        // unconditionally right here, which — every single chat open,
        // whether or not the user ever attaches media — spun up a cached
        // ExecutorService thread pool AND registered a real system
        // ConnectivityManager.NetworkCallback (a Binder call into
        // ConnectivityService). Both only actually matter once media is
        // enqueued for upload; the large majority of chat opens are just
        // reading/scrolling messages and never touch either.
    }

    /**
     * ULTRA-OPT: lazily creates the upload queue on first real use (first
     * enqueue() call from an actual attach-and-send) instead of paying for
     * its thread pool + NetworkCallback registration on every chat open.
     * Safe: every uploadQueue call site below is already reachable only
     * from a genuine media-send action, never from setup/bind code.
     */
    private MediaUploadQueue getUploadQueue() {
        if (uploadQueue == null) {
            // Feature 2 & 6: start the upload queue (max 3 concurrent, network-aware)
            uploadQueue = new MediaUploadQueue(activity);
        }
        return uploadQueue;
    }

    /**
     * Feature 2 (pause/resume): call from Activity.onDestroy() to release
     * the ConnectivityManager callback and shut down the upload thread pool.
     *
     * PERF FIX (thread leak): this method existed but was NEVER CALLED from
     * ChatActivity.onDestroy() — every chat opened+closed leaked
     * mediaQueryExecutor's single thread AND uploadQueue's cached thread
     * pool forever (ChatActivity never referenced this method at all). See
     * ChatActivity.onDestroy() for the missing call site fix. Also added:
     * shutting down mediaQueryExecutor here, which this method never did
     * even when eventually invoked.
     *
     * NOTE: uploadQueue is now lazy (see getUploadQueue()) — the null check
     * here also covers the common case of a chat that was opened, read,
     * and closed without ever sending media, where uploadQueue was never
     * created at all and there's nothing to tear down.
     */
    public void destroy() {
        voice.release();
        if (attachSheet != null) { attachSheet.release(); attachSheet = null; }
        if (uploadQueue != null) uploadQueue.destroyWhenIdle();   // v1697: do not drop queued uploads
        synchronized (this) {
            if (mediaQueryExecutorRef != null) mediaQueryExecutorRef.shutdownNow();
        }
    }

    // ── Feature 5: Per-item cancel ──────────────────────────────────────────

    /**
     * Cancels the upload for a single bubble. The queue checks this set
     * before starting the upload task; in-flight uploads also check it at
     * each stage and abort early (bubble stays in "failed" state so the user
     * can tap-to-retry later if they change their mind).
     */
    public void cancelUpload(String messageId) {
        if (messageId == null) return;
        cancelledIds.add(messageId);
        // The offline outbox may own this upload (queued / running in OutboxSyncWorker). Drop its journal
        // rows too, otherwise the worker would upload and SEND a message the user just cancelled.
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            com.callx.app.db.dao.OutboxOperationDao od =
                    AppDatabase.getInstance(activity).outboxOperationDao();
            od.deleteForMessage(messageId, com.callx.app.sync.OfflineOutbox.OP_MEDIA_UPLOAD);
            od.deleteForMessage(messageId, com.callx.app.sync.OfflineOutbox.OP_SEND);
            com.callx.app.sync.OutboxAudioE2E.delete(activity, messageId);   // durable E2E ciphertext, if any
        });
        // Immediately flip the bubble to "failed" so the UI shows the retry
        // affordance without waiting for the (now-cancelled) task to finish.
        delegate.markMediaFailed(messageId);
    }

    // ── Feature 7: Failed-state persistence (reset stuck "uploading" rows) ────

    /**
     * Call from ChatActivity.onResume(). Any messages stuck in "uploading"
     * state from a previous app session (killed mid-upload) are flipped to
     * "failed" so the tap-to-retry affordance appears immediately. Without
     * this they stay as invisible indefinite spinners forever.
     */
    public void onChatResumed(String chatId) {
        // PERF FIX: was `com.callx.app.utils.AppBgExecutor.io().execute(...)` —
        // a brand-new, never-shutdown thread pool created every single time
        // a chat resumes (every foreground, every nav-back into the chat).
        // Routed through the shared AppBgExecutor instead (see its class doc).
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            java.util.List<com.callx.app.db.entity.MessageEntity> stuck =
                    AppDatabase.getInstance(activity).messageDao()
                            .getUploadingMessages(chatId);
            if (stuck == null || stuck.isEmpty()) return;
            int interrupted = 0;
            for (com.callx.app.db.entity.MessageEntity e : stuck) {
                if (com.callx.app.sync.OfflineOutbox.isForegroundUpload(e.id)) continue;   // still uploading right now
                // Rows still owned by the offline outbox (queued, or being uploaded by OutboxSyncWorker)
                // are NOT interrupted — the queue will finish them; flipping them to failed showed a false ⚠.
                if (AppDatabase.getInstance(activity).outboxOperationDao()
                        .countPendingSendFor(e.id) > 0) continue;
                AppDatabase.getInstance(activity).messageDao()
                        .updateStatus(e.id, "failed");
                interrupted++;
            }
            final int count = interrupted;
            if (count > 0) {
                activity.runOnUiThread(() ->
                        Toast.makeText(activity,
                                count + " upload(s) interrupted — tap ⚠ to retry",
                                Toast.LENGTH_LONG).show());
            }
        });
    }

    // ── Register launchers (call from Activity.onCreate BEFORE super) ──────

    public void registerPickers() {
        imagePicker = activity.registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) uploadAndSend(uri, "image", "image", null); });

        // Sticker — picks a single image straight from the gallery (no dedicated
        // pack UI yet) and sends it tagged "sticker" instead of "image", so it
        // renders via MessageBubbleCanvasView.bindSticker() (no caption, no
        // "GIF" badge).
        stickerPicker = activity.registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) sendStickerMessage(uri); });

        // GIF — in-app Tenor search picker (ChatGifPickerActivity). Unlike
        // sendGifMessage() (fed by the keyboard's inline GIF share, which
        // hands over a content:// URI that must be uploaded to Cloudinary),
        // the picker returns an already-public Tenor CDN URL, so it's sent
        // directly with no upload step.
        gifPickerLauncher = activity.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK
                            || result.getData() == null) return;
                    String url = result.getData().getStringExtra("gif_url");
                    boolean isVideo = result.getData().getBooleanExtra("gif_is_video", false);
                    if (url != null && !url.isEmpty()) sendTenorGif(url, isVideo);
                });

        videoPicker = activity.registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) uploadAndSend(uri, "video", "video", null); });

        audioPicker = activity.registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) uploadAndSend(uri, "audio", "raw", null); });

        pdfToolsLauncher = activity.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                r -> {
                    if (r.getResultCode() != android.app.Activity.RESULT_OK || r.getData() == null) return;
                    java.util.ArrayList<Uri> l = r.getData().getParcelableArrayListExtra(com.callx.app.pdf.PdfUtils.EXTRA_URIS);
                    if (l == null) return;
                    for (Uri u : l) uploadAndSend(u, "file", "raw", com.callx.app.pdf.PdfUtils.name(activity, u));
                });

        filePicker = activity.registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> {
                    if (uri == null) return;
                    uploadAndSend(uri, "file", "raw", null);   // v1290: name read off-main
                });

        // "More apps" row in the Recents ▾ dropdown — deliberately NOT reusing
        // filePicker's GetContent() contract. GetContent() just fires plain
        // ACTION_GET_CONTENT and lets Android resolve it however it normally
        // would — on devices where the user (or OEM) has set a default handler
        // for that action (commonly the system Files app), Android skips the
        // disambiguation dialog entirely and opens that default straight away
        // (the Files-app browse UI, NOT the app-picker list the reference
        // screenshot shows). Wrapping the same intent in Intent.createChooser()
        // forces that picker dialog every single time, regardless of any
        // previously-set default, which is what "More apps" is supposed to be.
        moreAppsChooser = activity.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) return;
                    Uri uri = result.getData().getData();
                    if (uri == null) return;
                    uploadAndSend(uri, "file", "raw", null);   // v1290: name read off-main
                });

        wallpaperPicker = activity.registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> {
                    if (uri == null) return;
                    try {
                        activity.getContentResolver().takePersistableUriPermission(
                                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException ignored) {}
                    // BUGFIX: this used to call delegate.refreshWallpaper(), which just
                    // re-applies whatever was ALREADY saved — the newly picked uri was
                    // never persisted anywhere, so "change wallpaper" silently did
                    // nothing. Route through the scope dialog (this chat/global) which
                    // actually saves the pick before applying it — same flow group chat
                    // already uses correctly.
                    delegate.onWallpaperImagePicked(uri);
                });

        // In-app chat camera (ChatCameraActivity) — Telegram/Instagram-style
        // tap-for-photo/hold-for-video screen. Replaces the old
        // ActivityResultContracts.TakePicture() system-Camera-app round trip:
        // that hop was the root cause of the earlier "photo taken but never
        // sent" bug (process death while the system Camera had focus — see
        // git history / SCHEDULED_SEND_UPGRADE notes). Staying in-app for the
        // whole capture means CallX's own process is never backgrounded
        // during capture, so that failure mode no longer applies. The result
        // is still always a MediaStore content:// Uri (ChatCameraActivity
        // writes straight to MediaStore), so it's stable regardless of what
        // happens to this Activity afterwards.
        chatCameraLauncher = activity.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) return;
                    String uriStr = result.getData().getStringExtra(ChatCameraActivity.RESULT_URI);
                    if (uriStr == null) return;
                    boolean isVideo = result.getData().getBooleanExtra(ChatCameraActivity.RESULT_IS_VIDEO, false);
                    // Feed straight into the same caption/crop/send editor
                    // screen the gallery-attach flow already uses (see
                    // screenshot-driven flow: capture -> edit/caption -> send).
                    launchMediaEditorForUri(Uri.parse(uriStr), isVideo, true);
                });

        // Result of the full-screen editor opened from the attach sheet's
        // "Edit" action (see AttachSheetRecentMediaBinder#onMediaEdit below)
        // — RESULT_OK hands back the final edited/baked URIs + caption +
        // HD flag, which feed straight into the same sequential-upload
        // pipeline the Recents grid's own Send button uses.
        mediaEditLauncher = activity.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) return;
                    java.util.ArrayList<String> uriStrings =
                            result.getData().getStringArrayListExtra(MediaEditActivity.RESULT_URIS);
                    if (uriStrings == null || uriStrings.isEmpty()) return;
                    List<Uri> uris = new ArrayList<>();
                    for (String s : uriStrings) uris.add(Uri.parse(s));
                    String caption = result.getData().getStringExtra(MediaEditActivity.RESULT_CAPTION);
                    boolean isHD = result.getData().getBooleanExtra(MediaEditActivity.RESULT_HD, false);
                    pendingMultiSendViewOnce = false;

                    // Feature: Voice Caption on Photo — mic-hold recording
                    // done right on this preview screen (see
                    // MediaEditActivity#attachVoiceCaptureUi). Only wired up
                    // for the single-image case — a voice caption on a
                    // multi-photo send isn't well-defined, so the mic button
                    // is hidden there in MediaEditActivity itself.
                    String voiceUriStr = result.getData().getStringExtra(MediaEditActivity.RESULT_VOICE_URI);
                    long voiceDurationMs = result.getData().getLongExtra(MediaEditActivity.RESULT_VOICE_DURATION, 0);
                    // Every editor item goes through the local-first single-media pipeline: bubble at once,
                    // parallel upload queue, and the same E2E handling as any single photo / video.
                    // (multi_media groups carry no per-item keys, so they are not used here.)
                    Uri voiceUri = (voiceUriStr != null && !voiceUriStr.isEmpty() && uris.size() == 1)
                            ? Uri.parse(voiceUriStr) : null;
                    for (int i = 0; i < uris.size(); i++) {
                        Uri item = uris.get(i);
                        String type = classifyMediaType(resolveMimeType(activity, item));
                        String itemCaption = (i == 0 && caption != null && !caption.isEmpty()) ? caption : null;
                        if ("image".equals(type)) {
                            uploadImageWithCaptionAndVoice(item, itemCaption, voiceUri, voiceDurationMs, isHD);
                        } else if ("video".equals(type)) {
                            Message pending = delegate.buildOutgoing();
                            pending.type = "video";
                            pending.mediaLocalPath = item.toString();
                            if (itemCaption != null) {
                                pending.caption = itemCaption;
                                pending.text = itemCaption;
                            }
                            delegate.clearReply(); // only the first item carries the reply
                            sendVideoLocalFirst(item, pending, true);
                        } else {
                            uploadAndSend(item, type, "raw", FileUtils.fileName(activity, item));
                        }
                    }
                });

        multiMediaPicker = activity.registerForActivityResult(
                new PickMultipleVisualMedia(MAX_MULTI_PICK),
                uris -> {
                    if (uris == null || uris.isEmpty()) return;
                    // Persist read access — photo picker grants a short-lived URI
                    // permission, but our sequential upload may outlive it.
                    for (Uri u : uris) {
                        try {
                            activity.getContentResolver().takePersistableUriPermission(
                                    u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (SecurityException ignored) {
                            // Photo Picker (system) URIs don't always support
                            // persistable grants — fine, they're valid for this session.
                        }
                    }
                    if (uris.size() == 1) {
                        Uri only = uris.get(0);
                        String m = activity.getContentResolver().getType(only);
                        boolean vid = m != null && m.startsWith("video");
                        // Both image and video go through uploadAndSend, which now
                        // uses the local-first bubble pipeline for both types.
                        uploadAndSend(only, vid ? "video" : "image", vid ? "video" : "image", null);
                    } else {
                        // Multiple items: each gets its own local bubble instantly —
                        // Pick→bubble→progress ring→real URL, same as single send.
                        MultiMediaPreviewDialog.show(activity, uris,
                            (selectedUris, perItemCaptions, caption) ->
                                sendEachWithLocalBubble(selectedUris, perItemCaptions, caption, false));
                    }
                });
    }

    // ── Launch wallpaper picker (called via delegate) ─────────────────────

    public void launchWallpaperPicker() {
        wallpaperPicker.launch("image/*");
    }

    // ── Attach sheet ──────────────────────────────────────────────────────

    // Attach sheet: shared with GroupChatActivity (see AttachSheetController); this class only supplies what each chip does.
    private AttachSheetController attachSheet;

    private AttachSheetController attachSheet() {
        if (attachSheet == null) {
            attachSheet = new AttachSheetController(activity, this::mediaQueryExecutor,
                    new AttachSheetRecentMediaBinder.Config().precompress(true), new AttachSheetController.Host() {
                @Override public void onGallery() {
                    // Combined image+video picker: this one chip covers what used to be Gallery + Video + Multi.
                    multiMediaPicker.launch(new PickVisualMediaRequest.Builder()
                            .setMediaType(PickVisualMedia.ImageAndVideo.INSTANCE)
                            .build());
                }
                @Override public void onDocument() { filePicker.launch("*/*"); }
                @Override public void onPdf() {
                    pdfToolsLauncher.launch(new Intent(activity, com.callx.app.pdf.PdfToolsActivity.class)
                            .putExtra(com.callx.app.pdf.PdfUtils.EXTRA_CHAT_MODE, true));
                }
                // Audio: the picked file is sent as an "audio" message via the same uploadAndSend("audio", ...)
                // path a recorded voice note uses (MessageBubbleCanvasView#bindAudio / MessagePagingAdapter#toggleAudio).
                @Override public void onAudio() { audioPicker.launch("audio/*"); }
                @Override public void onPoll() { delegate.launchPollCreator(); }
                @Override public void onContact() { delegate.launchContactSharePicker(); }
                @Override public void onLocation() { delegate.launchLocationSharePicker(); }
                // Payment opens the shared chat payment surface; contact context comes from ChatActivity's launch extras.
                @Override public void onPayment() {
                    ChatPaymentBottomSheet.show(
                            activity,
                            activity.getIntent().getStringExtra("partnerUid"),
                            activity.getIntent().getStringExtra("partnerName"),
                            activity.getIntent().getStringExtra("chatId"));
                }
                @Override public void onEvent() {
                    Toast.makeText(activity, "Events coming soon", Toast.LENGTH_SHORT).show();
                }
                @Override public void onAiImages() {
                    Toast.makeText(activity, "AI images coming soon", Toast.LENGTH_SHORT).show();
                }
                @Override public void onCamera() { launchCamera(); }
                @Override public void onMoreApps() {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.setType("*/*");
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    moreAppsChooser.launch(Intent.createChooser(intent, "Open with"));
                }
                @Override public void onSeeMore() {
                    multiMediaPicker.launch(new PickVisualMediaRequest.Builder()
                            .setMediaType(PickVisualMedia.ImageAndVideo.INSTANCE)
                            .build());
                }
                @Override public void onMediaSend(List<RecentMediaLoader.Item> items, String caption, boolean isHD, boolean isViewOnce) {
                    if (items.isEmpty()) return;
                    // v956: stage above the input bar; the real send happens from the input bar's
                    // Send (text = caption) via dispatchMediaSend().
                    // v959: only when the user typed something; empty input bar = send straight away.
                    if (pendingMedia != null && pendingMedia.shouldStage()) {
                        pendingMedia.stage(items, caption, isHD, isViewOnce);
                        return;
                    }
                    dispatchMediaSend(items, caption, isHD, isViewOnce);
                }
                @Override public void onMediaEdit(List<RecentMediaLoader.Item> items, String caption, boolean isHD) {
                    // Pencil on a single picked item goes straight into the Advance Editing flow (Reel Edit for
                    // video, Reel Photo Edit for photo, both falling through to Media Editing) — the pencil tap
                    // already IS the "I want to edit this" signal. Multi-select keeps the chat-grade editor.
                    if (items.size() == 1 && items.get(0).isVideo) {
                        openAdvanceEditingForSingleVideo(items.get(0));
                        return;
                    }
                    if (items.size() == 1 && !items.get(0).isVideo) {
                        openAdvanceEditingForSinglePhoto(items.get(0));
                        return;
                    }
                    launchMediaEditor(items, caption, isHD);
                }
            });
        }
        return attachSheet;
    }

    /** Call once after the chat screen is up: warms the attach sheet on idle, off the tap path. */
    public void prewarmAttachSheet() {
        attachSheet().prewarm();
    }

    public void showAttachSheet() {
        attachSheet().show();
    }

    /** Early intent (touch-down on attach / input focus): warm the sheet pool now, see AttachSheetController#warmNow. */
    public void warmAttachSheetNow() {
        if (attachSheet != null) attachSheet.warmNow();
    }

    /** Input-bar focus: like {@link #warmAttachSheetNow()} but not before the usual post-open delay. */
    public void warmAttachSheetSoon() {
        if (attachSheet != null) attachSheet.warmSoon();
    }

    private com.callx.app.chat.ui.PendingMediaController pendingMedia;

    /** v956: host (ChatActivity) hands over the staging controller once its views exist. */
    public void setPendingMediaController(com.callx.app.chat.ui.PendingMediaController c) {
        this.pendingMedia = c;
    }

    /**
     * The original attach-sheet Send behaviour (single photo/video Advance-Edit prompt, else straight send),
     * now invoked when the input bar's Send ships the staged media with the typed caption.
     */
    public void dispatchMediaSend(List<RecentMediaLoader.Item> items, String caption, boolean isHD, boolean isViewOnce) {
        if (items.isEmpty()) return;
        {
                        // Single photo (not video, not a multi-select batch): offer a
                        // quick choice before it actually goes out — Advance Editing
                        // (Reel Photo Edit screen → Media Editing screen) or Skip
                        // (send exactly as picked, same as before this prompt existed).
                        if (items.size() == 1 && !items.get(0).isVideo) {
                            showSingleImageAdvanceEditPrompt(items.get(0), caption, isHD, isViewOnce);
                            return;
                        }
                        // Same idea, for a single picked VIDEO: offer Advance
                        // Editing (the real Reel Edit screen — filters/
                        // effects/speed/stickers/trim/sound) or Skip (send
                        // exactly as picked) — see
                        // showSingleVideoAdvanceEditPrompt.
                        if (items.size() == 1 && items.get(0).isVideo) {
                            showSingleVideoAdvanceEditPrompt(items.get(0), caption, isHD, isViewOnce);
                            return;
                        }
                        sendMediaItems(items, caption, isHD, isViewOnce);
                    }
    }

    /**
     * Actually sends the given items — the same local-first bubble flow the
     * attach sheet's Send button always used. Factored out of onMediaSend so
     * both the direct multi-item/video path and the single-photo "Skip"
     * choice (see showSingleImageAdvanceEditPrompt) share one code path.
     */
    private void sendMediaItems(List<RecentMediaLoader.Item> items, String caption, boolean isHD, boolean isViewOnce) {
        if (items.isEmpty()) return;
        List<Uri> uris = new ArrayList<>();
        if (knownImageBounds.size() > 64) knownImageBounds.clear();
        for (RecentMediaLoader.Item item : items) {
            uris.add(item.uri);
            if (!item.isVideo && item.width > 0 && item.height > 0) {
                knownImageBounds.put(item.uri, new int[]{item.width, item.height});
            }
        }
        // Local-first bubble flow: each item gets its own bubble instantly
        // from the local file, then compress+upload runs in the background
        // with a per-bubble progress ring — same Pick→bubble→%→real URL
        // experience as single-image send. isHD threads through to
        // ImageCompressor for HD-tier caps.
        // View-once still routes through the grouped pipeline because
        // ChatViewOnceController's wipe logic is built around multi_media.
        if (isViewOnce) {
            pendingMultiSendViewOnce = true;
            uploadSequentially(uris, null,
                    caption == null || caption.isEmpty() ? null : caption, 0, isHD);
        } else {
            sendEachWithLocalBubble(uris, null,
                    caption == null || caption.isEmpty() ? null : caption, isHD);
        }
    }

    /**
     * Small prompt shown after tapping Send on a single picked photo (not
     * video, not a multi-select batch) — offers Advance Editing (the real
     * Reel Photo Edit screen → Media Editing screen, same round trip Add
     * Status's Advance Editing button and pencil/Edit action use) or Skip
     * (send exactly as picked — the plain pre-existing behavior).
     */
    private void showSingleImageAdvanceEditPrompt(RecentMediaLoader.Item item, String caption, boolean isHD, boolean isViewOnce) {
        BottomSheetDialog sheet = new BottomSheetDialog(activity);
        View v = LayoutInflater.from(activity).inflate(R.layout.bottom_sheet_photo_send_advance_edit, null);
        sheet.setContentView(v);

        View btnAdvance = v.findViewById(R.id.btn_photo_send_advance_editing);
        View btnSkip = v.findViewById(R.id.btn_photo_send_skip);
        if (btnAdvance != null) {
            btnAdvance.setOnClickListener(x -> {
                sheet.dismiss();
                openAdvanceEditingForSinglePhoto(item);
            });
        }
        if (btnSkip != null) {
            btnSkip.setOnClickListener(x -> {
                sheet.dismiss();
                sendMediaItems(Collections.singletonList(item), caption, isHD, isViewOnce);
            });
        }
        sheet.show();
    }

    /**
     * Opens the real Reel Photo Edit screen (feature-reels'
     * ReelPhotoEditorActivity — filters/effects/caption/stickers/adjust,
     * titled "Edit Status" via target_status, same as Add Status's Advance
     * Editing button) on the picked photo. allow_media_edit_fallback sends
     * it on to MediaEditActivity ("media editing screen") afterwards (Back
     * or Done), whose result is forwarded unchanged — so mediaEditLauncher's
     * existing handler (the same one the pencil/Edit action already uses)
     * picks it up and sends it exactly like any other edited photo.
     */
    private void openAdvanceEditingForSinglePhoto(RecentMediaLoader.Item item) {
        Intent photoEditIntent = new Intent();
        photoEditIntent.setClassName(activity.getPackageName(), "com.callx.app.editor.ReelPhotoEditorActivity");
        photoEditIntent.putExtra("photo_editor_uri", item.uri.toString());
        photoEditIntent.putExtra("photo_editor_index", 0);
        photoEditIntent.putExtra("photo_editor_count", 1);
        photoEditIntent.putExtra("target_status", true);
        photoEditIntent.putExtra("allow_media_edit_fallback", true);
        photoEditIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (photoEditIntent.resolveActivity(activity.getPackageManager()) == null) {
            // Reels module not present on this build — fall back straight to
            // the chat-grade editor, same fallback pattern the pencil/Edit
            // action already uses.
            launchMediaEditor(Collections.singletonList(item), null, false);
            return;
        }
        mediaEditLauncher.launch(photoEditIntent);
    }

    /**
     * Small prompt shown after tapping Send on a single picked video (not
     * a multi-select batch) — offers Advance Editing (the real Reel Edit
     * screen, feature-reels' ReelEditorActivity — filters/effects/speed/
     * stickers/trim/sound, same editor Reels itself uses) or Skip (send
     * exactly as picked — the plain pre-existing behavior). Mirrors
     * showSingleImageAdvanceEditPrompt above, one per media type since each
     * opens a different editor screen.
     */
    private void showSingleVideoAdvanceEditPrompt(RecentMediaLoader.Item item, String caption, boolean isHD, boolean isViewOnce) {
        BottomSheetDialog sheet = new BottomSheetDialog(activity);
        View v = LayoutInflater.from(activity).inflate(R.layout.bottom_sheet_video_send_advance_edit, null);
        sheet.setContentView(v);

        View btnAdvance = v.findViewById(R.id.btn_video_send_advance_editing);
        View btnSkip = v.findViewById(R.id.btn_video_send_skip);
        if (btnAdvance != null) {
            btnAdvance.setOnClickListener(x -> {
                sheet.dismiss();
                openAdvanceEditingForSingleVideo(item);
            });
        }
        if (btnSkip != null) {
            btnSkip.setOnClickListener(x -> {
                sheet.dismiss();
                sendMediaItems(Collections.singletonList(item), caption, isHD, isViewOnce);
            });
        }
        sheet.show();
    }

    /**
     * Opens the real Reel Edit screen (feature-reels' ReelEditorActivity —
     * filters/effects/speed/stickers/trim/sound) on the picked video,
     * titled "Edit video" (target_chat=true). allow_media_edit_fallback
     * sends it on to MediaEditActivity ("media editing screen") afterwards —
     * on BOTH the back arrow and Done — whose result is forwarded
     * unchanged, so mediaEditLauncher's existing handler (the same one the
     * pencil/Edit action and the single-photo Advance Editing path above
     * already use) picks it up and sends it exactly like any other edited
     * video.
     */
    private void openAdvanceEditingForSingleVideo(RecentMediaLoader.Item item) {
        Intent reelEditIntent = new Intent();
        reelEditIntent.setClassName(activity.getPackageName(), "com.callx.app.editor.ReelEditorActivity");
        reelEditIntent.putExtra("editor_video_uri", item.uri.toString());
        reelEditIntent.putExtra("is_file_path", false);
        reelEditIntent.putExtra("target_chat", true);
        reelEditIntent.putExtra("allow_media_edit_fallback", true);
        reelEditIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (reelEditIntent.resolveActivity(activity.getPackageManager()) == null) {
            // Reels module not present on this build — fall back straight to
            // the chat-grade editor, same fallback pattern the pencil/Edit
            // action and single-photo path already use.
            launchMediaEditor(Collections.singletonList(item), null, false);
            return;
        }
        mediaEditLauncher.launch(reelEditIntent);
    }

    /** Builds the MediaEditActivity intent from the attach sheet's current selection and launches it. */
    private void launchMediaEditor(List<RecentMediaLoader.Item> items, String caption, boolean isHD) {
        if (items.isEmpty()) return;
        java.util.ArrayList<String> uriStrings = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> videoFlags = new java.util.ArrayList<>();
        for (RecentMediaLoader.Item item : items) {
            uriStrings.add(item.uri.toString());
            videoFlags.add(item.isVideo ? 1 : 0);
        }
        Intent intent = new Intent(activity, MediaEditActivity.class);
        intent.putStringArrayListExtra(MediaEditActivity.EXTRA_URIS, uriStrings);
        intent.putIntegerArrayListExtra(MediaEditActivity.EXTRA_IS_VIDEO, videoFlags);
        intent.putExtra(MediaEditActivity.EXTRA_CAPTION, caption);
        intent.putExtra(MediaEditActivity.EXTRA_HD, isHD);
        mediaEditLauncher.launch(intent);
    }

    // ── Multi media: sequential upload, grouped into ONE message ─────────────

    /**
     * Uploads uris one by one (so progress can be shown), but instead of
     * sending each as its own bubble, collects them into a single
     * "multi_media" message with a mediaItems list. MessageAdapter +
     * MediaGroupLayoutHelper then render this as a WhatsApp-style grid
     * (1 → full width, 2 → side by side, 3 → top+2, 4 → 2×2, 5+ → 2×2 +"+N").
     */
    // Set while a multi-media batch is in flight; checked between items so a
    // mid-batch tap on the progress bar stops launching further uploads
    // (already-collected items still get sent as a smaller group).
    private volatile boolean multiUploadCancelled = false;

    /**
     * Set right before uploadSequentially() is kicked off from the attach
     * sheet's onMediaSend (view-once toggle in the selection bar). Read once
     * by finishMultiUpload() when the outgoing Message is built, then reset —
     * a per-batch one-shot flag, same lifecycle as the input bar's own
     * isViewOnceModeOn in ChatActivity.
     */
    private volatile boolean pendingMultiSendViewOnce = false;

    /** All uploads attempted (or batch was cancelled mid-way) — push ONE grouped message if we have anything. */
    private void finishMultiUpload(List<java.util.Map<String, Object>> collected, String caption) {
        delegate.getBinding().uploadProgress.setVisibility(View.GONE);
        delegate.getBinding().uploadProgress.setOnClickListener(null);
        boolean wasCancelled = multiUploadCancelled;
        multiUploadCancelled = false;
        // One-shot: read + clear so a later, unrelated multi-send never
        // accidentally inherits a stale ON from this batch.
        boolean sendAsViewOnce = pendingMultiSendViewOnce;
        pendingMultiSendViewOnce = false;

        if (!collected.isEmpty()) {
            // Attach-sheet single-item send (Recents grid, exactly 1 tile picked)
            // — build this as a normal single-media message instead of a
            // 1-item "multi_media" group. MediaGroupLayoutHelper always sizes a
            // 1-item group to a fixed 240x200dp box, which is why single photos
            // sent from the sheet looked wrong (square-ish/cropped) compared to
            // the system Gallery picker's single-select path (uploadAndSend),
            // which sizes the bubble from the real width/height via the canvas
            // renderer. View-once stays on the multi_media path since
            // ChatViewOnceController's wipe logic is already built around it.
            if (collected.size() == 1 && !sendAsViewOnce) {
                java.util.Map<String, Object> item = collected.get(0);
                Message m = delegate.buildOutgoing();
                Object mTypeObj = item.get("mediaType");
                m.type = (mTypeObj instanceof String) ? (String) mTypeObj : "image";

                Object url = item.get("url");
                if (url instanceof String) {
                    m.mediaUrl = (String) url;
                    if ("image".equals(m.type)) m.imageUrl = (String) url;
                }
                Object thumbUrl = item.get("thumbUrl");
                if (thumbUrl instanceof String) m.thumbnailUrl = (String) thumbUrl;

                Object w = item.get("width");
                Object h = item.get("height");
                if (w instanceof Integer) m.mediaWidth  = (Integer) w;
                if (h instanceof Integer) m.mediaHeight = (Integer) h;

                Object durationMs = item.get("durationMs");
                if (durationMs instanceof Integer) m.duration = ((Integer) durationMs).longValue();
                else if (durationMs instanceof Long) m.duration = (Long) durationMs;

                Object fileSize = item.get("fileSize");
                if (fileSize instanceof Long) m.fileSize = (Long) fileSize;

                Object fName = item.get("fileName");
                if (fName instanceof String) m.fileName = (String) fName;

                if (caption != null && !caption.isEmpty()) {
                    m.caption = caption;
                    m.text    = caption;
                } else {
                    Object itemCaption = item.get("caption");
                    if (itemCaption instanceof String) {
                        m.caption = (String) itemCaption;
                        m.text    = (String) itemCaption;
                    }
                }

                delegate.pushMessage(m, mediaPreview(m.type, m.fileName));
                delegate.clearReply();
                if (wasCancelled) {
                    Toast.makeText(activity, "Cancelled — 1 bhej di gayi", Toast.LENGTH_SHORT).show();
                }
                return;
            }

            Message m       = delegate.buildOutgoing();
            m.type          = "multi_media";
            m.mediaItems    = collected;
            if (caption != null && !caption.isEmpty()) {
                m.caption = caption;
                m.text    = caption;
            }
            // Keep first item's url as a fallback preview field
            Object firstUrl = collected.get(0).get("url");
            if (firstUrl instanceof String) m.mediaUrl = (String) firstUrl;

            String preview;
            if (sendAsViewOnce) {
                // Tag before pushMessage — ChatViewOnceController's state
                // machine (opened/expired/revoked) already treats multi_media
                // exactly like single-media view-once (see FIELD_MEDIA_ITEMS
                // wipe in hardDeleteFromFirebase), so nothing else needs to
                // change on the receiving/rendering side.
                com.callx.app.conversation.controllers.ChatViewOnceController.tagMessageAsViewOnce(m);
                preview = "🔒 View Once";
            } else {
                preview = collected.size() == 1
                        ? "📷 Photo"
                        : "📷 " + collected.size() + " photos";
            }
            delegate.pushMessage(m, preview);
            delegate.clearReply();
            if (wasCancelled) {
                Toast.makeText(activity, "Cancelled — " + collected.size() + " bhej di gayi", Toast.LENGTH_SHORT).show();
            }
        } else {
            Toast.makeText(activity, wasCancelled ? "Cancelled" : "Sab files fail ho gayi", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Sends a single already-edited media URI as a brand-new message —
     * used by MediaViewerActivity's "Edit" action (view a sent/received
     * photo in the chat, tweak it in MediaEditActivity, and resend), via
     * {@link com.callx.app.conversation.GalleryEditBridge}. Reuses the
     * exact same sequential-upload pipeline the attach sheet's own Edit
     * flow (see mediaEditLauncher above) already sends through.
     */
    public void sendEditedMedia(Uri uri, String caption, boolean isHD) {
        if (uri == null) return;
        List<Uri> uris = new ArrayList<>();
        uris.add(uri);
        uploadSequentially(uris, null, caption == null || caption.isEmpty() ? null : caption, 0, isHD);
    }

    private void uploadSequentially(List<Uri> uris, List<String> perItemCaptions, String caption, int index) {
        uploadSequentially(uris, perItemCaptions, caption, index, false);
    }

    /** @param isHD true = compress images at the WhatsApp-style HD cap (bigger, sharper) instead of Standard. */
    private void uploadSequentially(List<Uri> uris, List<String> perItemCaptions, String caption, int index, boolean isHD) {
        multiUploadCancelled = false;
        uploadSequentially(uris, perItemCaptions, caption, index, new ArrayList<>(), isHD);
    }

    /** Call to stop an in-progress multi-media batch (e.g. tap on the upload progress bar). */
    public void cancelMultiUpload() {
        if (multiUploadCancelled) return;
        multiUploadCancelled = true;
        Toast.makeText(activity, "Cancelling… bachi hui files send nahi hongi", Toast.LENGTH_SHORT).show();
    }

    private void uploadSequentially(List<Uri> uris, List<String> perItemCaptions, String caption, int index,
                                    List<java.util.Map<String, Object>> collected) {
        uploadSequentially(uris, perItemCaptions, caption, index, collected, false);
    }

    private void uploadSequentially(List<Uri> uris, List<String> perItemCaptions, String caption, int index,
                                    List<java.util.Map<String, Object>> collected, boolean isHD) {
        final int total = uris.size();

        if (index >= total) {
            activity.runOnUiThread(() -> finishMultiUpload(collected, caption));
            return;
        }

        // Cancelled mid-batch (user tapped progress bar) — stop launching new
        // uploads. Whatever made it into `collected` so far still gets sent
        // as a (smaller) group below, instead of being thrown away.
        if (multiUploadCancelled) {
            for (int i = index; i < total; i++) ImageCompressor.discardPrecompressed(uris.get(i), isHD);
            activity.runOnUiThread(() -> finishMultiUpload(collected, caption));
            return;
        }

        final Uri uri      = uris.get(index);
        // Per-item caption set by the user in MultiMediaPreviewDialog — looked
        // up by the original index, so it stays correctly attached to this
        // item even if an earlier item in the batch failed to upload.
        final String itemCaption = (perItemCaptions != null && index < perItemCaptions.size())
                ? perItemCaptions.get(index) : null;
        String rawMime = resolveMimeType(activity, uri);
        final String mediaType = classifyMediaType(rawMime);
        final boolean isVideo  = "video".equals(mediaType);
        final boolean isAudio  = "audio".equals(mediaType);
        final boolean isFile   = "file".equals(mediaType);
        final String fileName  = (isFile || isAudio) ? FileUtils.fileName(activity, uri) : null;

        // Show "Sending X / N" toast + let user cancel by tapping the bar
        activity.runOnUiThread(() -> {
            delegate.getBinding().uploadProgress.setVisibility(View.VISIBLE);
            delegate.getBinding().uploadProgress.setOnClickListener(v -> cancelMultiUpload());
            Toast.makeText(activity,
                "📤 Bhej raha hai " + (index + 1) + " / " + total
                    + (index == 0 ? " — tap bar to cancel" : ""),
                Toast.LENGTH_SHORT).show();
        });

        // VIDEO items go through the same compress → dual-upload pipeline as
        // single-video sends (previously multi-select skipped compression
        // entirely and uploaded the raw file — huge size/data cost).
        if (isVideo) {
            VideoQualityPreferences.Quality qual = isBakedOverlayVideo(uri)
                    ? VideoQualityPreferences.Quality.ORIGINAL
                    : VideoQualityPreferences.Quality.STANDARD;
            VideoCompressor.compress(activity, uri, qual, new VideoCompressor.Callback() {
                @Override public void onProgress(int percent) { /* batch-level toast only */ }
                @Override public void onSuccess(VideoCompressor.Result vr) {
                    VideoUploader.upload(activity, vr, new VideoUploader.UploadCallback() {
                        @Override public void onProgress(int percent) { }
                        @Override public void onSuccess(String thumbUrl, String videoUrl,
                                                        int durationMs, int width, int height) {
                            java.util.Map<String, Object> item = new java.util.HashMap<>();
                            item.put("url", videoUrl);
                            item.put("mediaType", "video");
                            if (thumbUrl != null && !thumbUrl.isEmpty()) item.put("thumbUrl", thumbUrl);
                            item.put("duration", formatDuration(durationMs));
                            item.put("durationMs", durationMs);
                            // Real pixel dimensions — needed so a single-item batch
                            // (see finishMultiUpload) can render with the same
                            // aspect-ratio-correct bubble sizing as uploadAndSend's
                            // single-video path, instead of a fixed grid cell.
                            if (width > 0 && height > 0) {
                                item.put("width", width);
                                item.put("height", height);
                            }
                            if (itemCaption != null && !itemCaption.isEmpty()) item.put("caption", itemCaption);
                            collected.add(item);
                            uploadSequentially(uris, perItemCaptions, caption, index + 1, collected, isHD);
                        }
                        @Override public void onError(Exception e) {
                            activity.runOnUiThread(() -> Toast.makeText(activity,
                                "Video " + (index + 1) + " fail: " + (e != null ? e.getMessage() : "Unknown"),
                                Toast.LENGTH_SHORT).show());
                            uploadSequentially(uris, perItemCaptions, caption, index + 1, collected, isHD);
                        }
                    });
                }
                @Override public void onError(Exception e) {
                    // Compression failed — fall back to raw upload rather than
                    // dropping the item entirely.
                    android.util.Log.w("ChatMediaController", "Multi-video compress failed, raw upload", e);
                    rawUploadGroupItem(uri, "video", mediaType, null, itemCaption,
                            uris, perItemCaptions, caption, index, collected, isHD, 0, 0);
                }
            });
            return;
        }

        // IMAGE — runs through ImageCompressor first (Standard cap by
        // default, HD cap when the sheet's HD toggle was ON), same as the
        // single-image send path already did; the multi-select group path
        // previously skipped this and uploaded the raw file straight to
        // Cloudinary, which was both slower and far heavier on data than
        // WhatsApp's actual behavior.
        if ("image".equals(mediaType)) {
            ImageCompressor.compress(activity, uri, isHD, new ImageCompressor.Callback() {
                @Override public void onSuccess(ImageCompressor.Result r) {
                    if (r.thumbFile != null) r.thumbFile.delete(); // batch path never uploads it
                    // Compress the next two photos while this one uploads (order is unchanged).
                    for (int i = index + 1; i < Math.min(total, index + 3) && !multiUploadCancelled; i++) {
                        if ("image".equals(classifyMediaType(resolveMimeType(activity, uris.get(i))))) {
                            ImageCompressor.precompress(activity, uris.get(i), isHD);
                        }
                    }
                    // Pass the compressed image's real pixel dimensions through —
                    // needed so a single-item batch (see finishMultiUpload) can
                    // render with the same aspect-ratio-correct bubble sizing as
                    // uploadAndSend's single-image path, instead of a fixed
                    // 240x200dp grid cell.
                    rawUploadGroupItem(Uri.fromFile(r.fullFile), "image", mediaType, fileName, itemCaption,
                            uris, perItemCaptions, caption, index, collected, isHD, r.fullWidth, r.fullHeight);
                }
                @Override public void onError(Exception e) {
                    // Compression failed — fall back to raw upload rather than
                    // dropping the item entirely.
                    android.util.Log.w("ChatMediaController", "Multi-image compress failed, raw upload", e);
                    rawUploadGroupItem(uri, "image", mediaType, fileName, itemCaption,
                            uris, perItemCaptions, caption, index, collected, isHD, 0, 0);
                }
            });
            return;
        }

        // AUDIO / FILE — uploaded as 'raw' so they can sit inside the same
        // grouped message instead of being silently treated as images.
        String resType = (isAudio || isFile) ? "raw" : "image";
        rawUploadGroupItem(uri, resType, mediaType, fileName, itemCaption,
                uris, perItemCaptions, caption, index, collected, isHD, 0, 0);
    }

    /** image / audio / file: single-shot upload into the in-progress group.
     *  @param width/height real pixel dimensions when known (0/0 if not —
     *  audio/file items, or an image whose compression fell back to raw). */
    private void rawUploadGroupItem(Uri uri, String resType, String mediaType, String fileName,
                                    String itemCaption,
                                    List<Uri> uris, List<String> perItemCaptions, String caption,
                                    int index, List<java.util.Map<String, Object>> collected, boolean isHD,
                                    int width, int height) {
        String folder = "callx/" + mediaType;
        CloudinaryUploader.upload(activity, uri, folder, resType,
            new CloudinaryUploader.UploadCallback() {
                @Override public void onSuccess(CloudinaryUploader.Result r) {
                    deleteCompressTemp(uri);
                    java.util.Map<String, Object> item = new java.util.HashMap<>();
                    item.put("url", r.secureUrl);
                    item.put("mediaType", mediaType);
                    if (r.thumbnailUrl != null && !r.thumbnailUrl.isEmpty())
                        item.put("thumbUrl", r.thumbnailUrl);
                    if (r.durationMs != null) {
                        item.put("duration", formatDuration(r.durationMs));
                        item.put("durationMs", r.durationMs);
                    }
                    if (r.bytes != null) item.put("fileSize", r.bytes);
                    if (fileName != null && !fileName.isEmpty()) item.put("fileName", fileName);
                    if (itemCaption != null && !itemCaption.isEmpty())
                        item.put("caption", itemCaption);
                    if (width > 0 && height > 0) {
                        item.put("width", width);
                        item.put("height", height);
                    }
                    collected.add(item);

                    // Upload next item
                    uploadSequentially(uris, perItemCaptions, caption, index + 1, collected, isHD);
                }
                @Override public void onError(String err) {
                    deleteCompressTemp(uri);
                    activity.runOnUiThread(() ->
                        Toast.makeText(activity,
                            "File " + (index + 1) + " fail: " + (err != null ? err : "Unknown"),
                            Toast.LENGTH_SHORT).show());
                    // Continue with remaining files even if one fails
                    uploadSequentially(uris, perItemCaptions, caption, index + 1, collected, isHD);
                }
            });
    }

    /** Removes an ImageCompressor temp file once its upload is over; never touches other files. */
    private static void deleteCompressTemp(Uri uri) {
        String path = "file".equals(uri.getScheme()) ? uri.getPath() : null;
        if (path != null && path.contains("/img_compress/")) new java.io.File(path).delete();
    }

    /** image / video / audio / file classifier from a content:// mime type. */
    // PERF (ultra): a video edited with stickers/text/drawing is already
    // fully re-encoded once by VideoOverlayBaker (Media3 Transformer) before
    // it ever reaches this controller — see MediaEditActivity.processItemForSend().
    // Running it through VideoCompressor's normal STANDARD-quality pass here
    // would decode + encode the WHOLE video a second time for no quality
    // benefit (the baker's output is already a clean H.264/AAC mp4), roughly
    // doubling processing time and battery for every overlay-edited video.
    // Detect that case via the baker's known output folder and pass
    // Quality.ORIGINAL, which VideoCompressor already special-cases as a
    // pure passthrough (metadata read + thumbnail only, no transcode) —
    // see VideoCompressor.compressSync()'s ORIGINAL branch.
    private static boolean isBakedOverlayVideo(Uri uri) {
        String s = uri.toString();
        return s.contains("media_edit_video_out");
    }

    private static String classifyMediaType(String rawMime) {
        if (rawMime == null) return "file";
        if (rawMime.startsWith("video")) return "video";
        if (rawMime.startsWith("audio")) return "audio";
        if (rawMime.startsWith("image")) return "image";
        return "file";
    }

    // BUG FIX: ContentResolver.getType(uri) reliably resolves MIME for
    // content:// URIs (queries the owning provider), but for file:// URIs —
    // which is exactly what MediaEditActivity/VideoOverlayBaker hand back
    // for an edited video (Uri.fromFile(output)) — it frequently returns
    // null. When that happened, classifyMediaType(null) fell through to
    // "file", so an edited video was uploaded via the generic raw-file
    // path (CloudinaryUploader, resource_type=raw) instead of the video
    // pipeline (VideoCompressor + VideoUploader) — raw uploads hit a much
    // lower Cloudinary size/type ceiling, so the edited (re-encoded, often
    // larger) video came back "Upload failed (400)" while an untouched
    // video — still a content:// URI, MIME resolves fine — went through
    // normally. Falling back to the file extension when getType() is null
    // fixes this without touching the (working) content:// path at all.
    private static String resolveMimeType(android.content.Context ctx, Uri uri) {
        String mime = ctx.getContentResolver().getType(uri);
        if (mime != null) return mime;
        String path = uri.toString();
        int dot = path.lastIndexOf('.');
        if (dot < 0) return null;
        String ext = path.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        // Strip any trailing query string / fragment that snuck into the extension.
        int cut = ext.indexOf('?');
        if (cut >= 0) ext = ext.substring(0, cut);
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    }

    private static String formatDuration(long ms) {
        long totalSec = ms / 1000;
        long min = totalSec / 60;
        long sec = totalSec % 60;
        return String.format(java.util.Locale.US, "%d:%02d", min, sec);
    }

    // ── Camera ────────────────────────────────────────────────────────────

    /**
     * Opens the in-app chat camera (ChatCameraActivity) — Telegram/
     * Instagram-style tap-for-photo/hold-for-video screen — instead of the
     * old system-Camera-app intent. See chatCameraLauncher's registration
     * comment above for why: staying in-app avoids the process-death window
     * that used to silently drop the photo.
     */
    public void launchCamera() {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(activity,
                    new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        // v1381: no 300 ms window animation - the camera window is black from frame 0 (Theme.ChatCamera)
        chatCameraLauncher.launch(new Intent(activity, ChatCameraActivity.class),
                androidx.core.app.ActivityOptionsCompat.makeCustomAnimation(activity, 0, 0));
    }

    /** Builds a single-item MediaEditActivity intent straight from a fresh
     *  camera capture Uri (photo or video) and launches it — same editor
     *  screen (caption/crop/send) the gallery-attach "Edit" flow already
     *  uses, so mediaEditLauncher's existing result handler picks it up and
     *  sends it exactly like any other edited media.
     *
     *  @param fromCameraCapture ADV-OPT (predictive back / shared-element):
     *  true only for the ChatCameraActivity round trip (chatCameraLauncher
     *  above) — triggers launchMediaEditorWithSharedElement() below instead
     *  of a plain launch, so the capture visually morphs straight into the
     *  editor instead of a hard cut. Gallery-attach/resend callers of the
     *  overload below don't set this — there's no captured frame to morph
     *  from on those paths, so they keep the plain instant-launch behavior. */
    private void launchMediaEditorForUri(Uri uri, boolean isVideo, boolean fromCameraCapture) {
        java.util.ArrayList<String> uriStrings = new java.util.ArrayList<>();
        uriStrings.add(uri.toString());
        java.util.ArrayList<Integer> videoFlags = new java.util.ArrayList<>();
        videoFlags.add(isVideo ? 1 : 0);
        Intent intent = new Intent(activity, MediaEditActivity.class);
        intent.putStringArrayListExtra(MediaEditActivity.EXTRA_URIS, uriStrings);
        intent.putIntegerArrayListExtra(MediaEditActivity.EXTRA_IS_VIDEO, videoFlags);
        if (fromCameraCapture) {
            intent.putExtra(MediaEditActivity.EXTRA_FROM_CAMERA_CAPTURE, true);
            launchMediaEditorWithSharedElement(intent, uri);
        } else {
            mediaEditLauncher.launch(intent);
        }
    }

    /** ADV-OPT (predictive back / shared-element): MediaEditActivity is
     *  launched from here (ChatActivity), not from ChatCameraActivity
     *  itself — ChatCameraActivity already finished by the time this runs
     *  (see chatCameraLauncher's result callback) — so there's no real
     *  "shared" view to morph from in the platform sense. Standard fix for
     *  exactly this situation: drop a transient full-bleed ImageView showing
     *  the just-captured frame into this Activity's own content root,
     *  give it the same transitionName MediaEditActivity's ivPreview uses
     *  (see MediaEditActivity#bindViews), and run the scene transition off
     *  THAT. The captured Uri was already warmed into Glide's memory cache
     *  by ChatCameraActivity#finishWithResult() (MediaEditPreloadCache),
     *  so this load is a cache hit — same frame, no flash of empty view.
     *  view.post(...) (not an immediate startActivity call) so the hero
     *  view has actually been measured/laid out — its on-screen bounds are
     *  what the shared-element transition interpolates from, and a view
     *  added this frame has none yet. Removed again once MediaEditActivity
     *  is safely up front (or if the launch never lands, on the next
     *  lifecycle callback) so it doesn't linger under ChatActivity's UI. */
    private void launchMediaEditorWithSharedElement(Intent intent, Uri capturedUri) {
        ViewGroup contentRoot = activity.findViewById(android.R.id.content);
        ImageView heroView = new ImageView(activity);
        heroView.setId(View.generateViewId());
        heroView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        heroView.setBackgroundColor(android.graphics.Color.BLACK);
        heroView.setTransitionName(MediaEditActivity.TRANSITION_NAME_HERO_PREVIEW);
        contentRoot.addView(heroView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // v1382: same override/transform as MediaEditPreloadCache.preloadHero() -> Glide memory-cache hit
        final android.util.DisplayMetrics heroDm = activity.getResources().getDisplayMetrics();
        Glide.with(activity).load(capturedUri)
                .override(heroDm.widthPixels, heroDm.heightPixels).fitCenter().dontAnimate().into(heroView);

        heroView.post(() -> {
            if (heroView.getParent() == null) return; // already torn down
            ActivityOptionsCompat options = ActivityOptionsCompat.makeSceneTransitionAnimation(
                    activity, heroView, MediaEditActivity.TRANSITION_NAME_HERO_PREVIEW);
            mediaEditLauncher.launch(intent, options);
            // MediaEditActivity's own ivPreview takes over the shared element
            // the instant its enter transition starts; this stand-in has
            // done its job by then. A short delay (covers the activity
            // start + transition-begin window) rather than an activity
            // lifecycle hook, since mediaEditLauncher's result only fires
            // when the editor actually finishes/sends, not when it merely
            // comes to front.
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (heroView.getParent() != null) contentRoot.removeView(heroView);
            }, 600);
        });
    }

    // ── GIF ───────────────────────────────────────────────────────────────

    public void sendGifMessage(Uri gifUri, androidx.core.view.inputmethod.InputContentInfoCompat contentInfo) {
        if (gifUri == null) {
            if (contentInfo != null) contentInfo.releasePermission();
            return;
        }
        if (!delegate.isOnline()) {
            if (contentInfo != null) contentInfo.releasePermission();
            Toast.makeText(activity, "No connection — GIF send nahi ho sakta", Toast.LENGTH_SHORT).show();
            return;
        }
        ActivityChatBinding binding = delegate.getBinding();
        binding.uploadProgress.setVisibility(View.VISIBLE);
        Toast.makeText(activity, "GIF bhej raha hai...", Toast.LENGTH_SHORT).show();

        CloudinaryUploader.upload(activity, gifUri, "callx/gif", "image",
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onSuccess(CloudinaryUploader.Result r) {
                        if (contentInfo != null) contentInfo.releasePermission();
                        binding.uploadProgress.setVisibility(View.GONE);
                        Message m = delegate.buildOutgoing();
                        m.type     = "gif";
                        m.mediaUrl = r.secureUrl;
                        m.imageUrl = r.secureUrl;
                        m.fileSize = r.bytes; // PERF: lets the receiver show the size label with no getRemoteSize() round-trip
                        delegate.pushMessage(m, "\uD83C\uDEDF\uFE0F GIF");
                        delegate.clearReply();
                    }
                    @Override public void onError(String err) {
                        if (contentInfo != null) contentInfo.releasePermission();
                        binding.uploadProgress.setVisibility(View.GONE);
                        Toast.makeText(activity,
                                err != null ? err : "GIF upload failed", Toast.LENGTH_LONG).show();
                    }
                });
    }

    // ── Sticker ───────────────────────────────────────────────────────────
    // Mirrors sendGifMessage() exactly — same Cloudinary upload path, just
    // tagged as "sticker" so MessagePagingAdapter/MessageBubbleCanvasView
    // render it via bindSticker() (no GIF badge, no download-gate size
    // label other than "Sticker").

    public void sendStickerMessage(Uri stickerUri) {
        if (stickerUri == null) return;
        if (!delegate.isOnline()) {
            Toast.makeText(activity, "No connection — Sticker send nahi ho sakta", Toast.LENGTH_SHORT).show();
            return;
        }
        ActivityChatBinding binding = delegate.getBinding();
        binding.uploadProgress.setVisibility(View.VISIBLE);

        CloudinaryUploader.upload(activity, stickerUri, "callx/sticker", "image",
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onSuccess(CloudinaryUploader.Result r) {
                        binding.uploadProgress.setVisibility(View.GONE);
                        Message m = delegate.buildOutgoing();
                        m.type     = "sticker";
                        m.mediaUrl = r.secureUrl;
                        m.imageUrl = r.secureUrl;
                        m.fileSize = r.bytes; // PERF: lets the receiver show the size label with no getRemoteSize() round-trip
                        delegate.pushMessage(m, "\uD83C\uDFF7\uFE0F Sticker");
                        delegate.clearReply();
                    }
                    @Override public void onError(String err) {
                        binding.uploadProgress.setVisibility(View.GONE);
                        Toast.makeText(activity,
                                err != null ? err : "Sticker upload failed", Toast.LENGTH_LONG).show();
                    }
                });
    }

    // ── GIF picker (Tenor) — direct send, no Cloudinary upload ──────────────
    // The picker only ever hands back an already-hosted Tenor URL, so this
    // just builds the message straight away — same "gif" type/preview text
    // as sendGifMessage(), just skipping the upload step entirely.

    public void sendTenorGif(String gifUrl, boolean isVideo) {
        if (gifUrl == null || gifUrl.isEmpty()) return;
        Message m = delegate.buildOutgoing();
        m.type       = "gif";
        m.mediaUrl   = gifUrl;
        m.imageUrl   = gifUrl;
        m.gifIsVideo = isVideo; // WhatsApp-style mp4 delivery — see Message#gifIsVideo
        delegate.pushMessage(m, "\uD83C\uDEDF\uFE0F GIF");
        delegate.clearReply();
    }

    // ── External share ────────────────────────────────────────────────────

    /**
     * Sends files received from the system share sheet. Same path as the editor: every item gets its
     * bubble at once, uploads run in the parallel queue and keep the single-media E2E handling.
     */
    public void sendShared(List<Uri> uris, String caption) {
        final List<Uri> others = new ArrayList<>();
        String cap = caption == null || caption.isEmpty() ? null : caption;
        for (Uri u : uris) {
            String mime = resolveMimeType(activity, u);
            String kind = "image/gif".equals(mime) ? "file" : classifyMediaType(mime);   // keep GIF animation
            if ("image".equals(kind)) {
                if (cap != null) uploadImageWithCaptionAndVoice(u, cap, null, 0, false);
                else uploadAndSend(u, "image", "image", null);
            } else if ("video".equals(kind)) {
                final Message pending = delegate.buildOutgoing();
                pending.type = "video";
                pending.mediaLocalPath = u.toString();
                if (cap != null) { pending.caption = cap; pending.text = cap; }
                sendVideoLocalFirst(u, pending, true);
            } else {
                others.add(u);
                continue;
            }
            cap = null;   // caption goes on the first photo/video only
        }
        for (Uri u : others) {
            String mime = resolveMimeType(activity, u);
            boolean audio = "audio".equals(classifyMediaType(mime));
            uploadAndSend(u, audio ? "audio" : "file", "raw", FileUtils.fileName(activity, u));
        }
        if (cap != null) {   // only documents / audio were shared: caption follows as a message
            Message m = delegate.buildOutgoing();
            m.type = "text";
            m.text = cap;
            delegate.pushMessage(m, cap);
        }
    }

    // ── Upload & send ─────────────────────────────────────────────────────

    public void uploadAndSend(Uri uri, String msgType, String resourceType, String fileName) {
        uploadAndSend(uri, msgType, resourceType, fileName, null, 0);
    }

    /**
     * Circular video message. It is a normal local-first "video" message (same bubble insert,
     * upload queue, offline outbox, thumbnail + E2E thumb envelope) tagged with
     * VideoNote.MARKER in the already-persisted fileName field - so there is no new schema,
     * no Room migration and no new upload code. The file is already 480p / ~1.5 Mbps from the
     * recorder, so doStartVideoUploadWork() sends it as an ORIGINAL passthrough (no transcode).
     */
    public void sendVideoNote(Uri uri, long durationMs) {
        final Message pending = delegate.buildOutgoing();
        pending.type           = "video";
        pending.fileName       = com.callx.app.utils.VideoNote.MARKER;
        pending.mediaLocalPath = uri.toString();
        pending.mediaWidth     = 1;     // square slot; real pixels are filled by sendVideoLocalFirst
        pending.mediaHeight    = 1;
        if (durationMs > 0) pending.duration = durationMs;
        sendVideoLocalFirst(uri, pending, true);
    }

    /**
     * Feature: Voice Caption on Photo — same as the 4-arg uploadAndSend()
     * above, but for a single IMAGE that also carries a short voice note
     * recorded on the MediaEditActivity preview screen (mic-hold gesture,
     * same VoiceRecorder/VoiceTrimmer pipeline a standalone voice message
     * uses — see MediaEditActivity#attachVoiceCaptureUi). 1:1 chat only —
     * GroupChatActivity keeps its own separate ChatMediaController copy and
     * was intentionally left untouched.
     *
     * @param voiceUri        local file URI of the trimmed voice clip, or
     *                        null for a plain image (falls through to the
     *                        existing single-bubble image path unchanged).
     * @param voiceDurationMs duration of the voice clip in ms — carried on
     *                        the message up front so the play-badge can show
     *                        a duration even before the clip finishes upload.
     */
    /** Entry point used by the MediaEditActivity result handler above —
     *  single image, optional caption typed on that screen, optional voice
     *  caption recorded with the mic-hold gesture there. Builds the same
     *  local-first "image" bubble uploadAndSend() would, just with a
     *  caption applied up front. */
    private void uploadImageWithCaptionAndVoice(Uri imageUri, String caption, Uri voiceUri, long voiceDurationMs,
                                                boolean isHD) {
        int[] bounds = decodeLocalImageBounds(imageUri);
        Message pending = delegate.buildOutgoing();
        pending.type           = "image";
        pending.mediaLocalPath = imageUri.toString();
        pending.mediaWidth     = bounds[0] > 0 ? bounds[0] : null;
        pending.mediaHeight    = bounds[1] > 0 ? bounds[1] : null;
        if (caption != null && !caption.isEmpty()) {
            pending.text    = caption;
            pending.caption = caption;
        }
        if (voiceUri != null) {
            pending.voiceLocalPath = voiceUri.toString();
            pending.voiceDuration  = voiceDurationMs > 0 ? voiceDurationMs : null;
        }

        String id = delegate.insertLocalPendingMedia(pending);
        if (id == null) {
            Toast.makeText(activity, activity.getString(R.string.media_queue_failed_photo), Toast.LENGTH_SHORT).show();
            return;
        }
        delegate.clearReply();
        if (!delegate.isOnline()) {
            queueOfflineMedia(pending);
            // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
            return;
        }
        startImageUpload(imageUri, pending, isHD);
    }

    public void uploadAndSend(Uri uri, String msgType, String resourceType, String fileName,
                               Uri voiceUri, long voiceDurationMs) {
        ActivityChatBinding binding = delegate.getBinding();

        // IMAGE: WhatsApp-style local-first bubble — insert the bubble from
        // the local file IMMEDIATELY (correct aspect ratio, right away, no
        // global uploadProgress bar), then compress/upload in the
        // background and finalize the SAME row in place. See
        // ChatMessageSender#insertLocalPendingMedia/finalizeMediaMessage
        // and MessagePagingAdapter's local-pending render branch.
        if ("image".equals(msgType)) {
            int[] bounds = decodeLocalImageBounds(uri);

            Message pending = delegate.buildOutgoing();
            pending.type          = "image";
            pending.mediaLocalPath = uri.toString();
            pending.mediaWidth    = bounds[0] > 0 ? bounds[0] : null;
            pending.mediaHeight   = bounds[1] > 0 ? bounds[1] : null;
            // Feature: Voice Caption on Photo — see uploadVoiceCaptionThenFinalize()
            // in finishImageUploadSuccess(), which uploads this once the image
            // itself succeeds and attaches the result to this SAME message.
            if (voiceUri != null) {
                pending.voiceLocalPath = voiceUri.toString();
                pending.voiceDuration  = voiceDurationMs > 0 ? voiceDurationMs : null;
            }

            String id = delegate.insertLocalPendingMedia(pending);
            if (id == null) {
                Toast.makeText(activity, activity.getString(R.string.media_queue_failed_photo), Toast.LENGTH_SHORT).show();
                return;
            }
            delegate.clearReply();
            if (!delegate.isOnline()) {
                queueOfflineMedia(pending);
                // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
                return;
            }
            startImageUpload(uri, pending, false); // single-pick always standard quality
            return;
        }

        // VIDEO: WhatsApp-style local-first bubble — same as image path above.
        // Insert bubble immediately from the local file so the sender sees it
        // right away, then compress+upload in background with per-bubble
        // progress ring, finalize the SAME row with the real URL on success.
        if ("video".equals(msgType)) {
            final Message pending  = delegate.buildOutgoing();
            pending.type           = "video";
            pending.mediaLocalPath = uri.toString();
            sendVideoLocalFirst(uri, pending, true);
            return;
        }

        // v1247: AUDIO (picked file) is local-first like image/video: bubble now, encrypt+upload in the background.
        // (A recorded voice note takes the same path through sendVoiceLocalFirst(), which also carries its waveform.)
        if ("audio".equals(msgType)) {
            if (FileUtils.fileSize(activity, uri) > AUDIO_MAX_BYTES) {
                Toast.makeText(activity, "Audio too large \u2014 max 25 MB allowed", Toast.LENGTH_LONG).show();
                return;
            }
            sendAudioLocalFirst(uri, null, 0L, resourceType, fileName);
            return;
        }

        // v1289: documents are local-first like songs: bubble now (opens from the original), upload behind it.
        if ("file".equals(msgType)) {
            sendFileLocalFirst(uri, resourceType, fileName);
            return;
        }

        if (!delegate.isOnline()) {
            Message pending = delegate.buildOutgoing();
            pending.type = msgType;
            pending.mediaLocalPath = uri.toString();
            pending.mediaResourceType = resourceType;
            pending.fileName = fileName;
            String id = delegate.insertLocalPendingMedia(pending);
            if (id != null) {
                queueOfflineMedia(pending);
                // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
            }
            return;
        }
        binding.uploadProgress.setVisibility(View.VISIBLE);

        // Audio / file: direct upload
        doUpload(uri, msgType, resourceType, fileName);
    }

    private static final long FILE_MAX_BYTES = 50L * 1024 * 1024;   // same limit as doUpload()

    /** Lazy single thread: keeps pick order; created on the first document send only. */
    private static final class FilePrep {
        static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    }

    private void sendFileLocalFirst(Uri uri, String resourceType, String fileName) {
        final Message pending = delegate.buildOutgoing();   // main: captures the current reply
        delegate.clearReply();
        persistOriginal(uri);
        FilePrep.EXEC.execute(() -> {
            final long size = FileUtils.fileSize(activity, uri);
            final String name = fileName != null ? fileName : FileUtils.fileName(activity, uri);
            activity.runOnUiThread(() -> {
                if (size > FILE_MAX_BYTES) {
                    Toast.makeText(activity, "File too large \u2014 max 50 MB allowed", Toast.LENGTH_LONG).show();
                    return;
                }
                pending.type              = "file";
                pending.mediaLocalPath    = uri.toString();
                pending.mediaResourceType = resourceType != null ? resourceType : "raw";
                pending.fileName          = name;
                if (size > 0) pending.fileSize = size;
                if (delegate.insertLocalPendingMedia(pending) == null) {
                    Toast.makeText(activity, "Couldn't send file", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!delegate.isOnline()) queueOfflineMedia(pending);
                else startFileUpload(uri, pending);
            });
        });
    }

    /** True if read access to the picked original survives an app restart. */
    private boolean persistOriginal(Uri uri) {
        if (!"content".equals(uri.getScheme())) return false;
        try {
            activity.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return true;
        } catch (Exception notPersistable) {
            return false;
        }
    }

    /** v1697: one document queue for all chats, so a 30-file share does not start 30 uploads at once. */
    private static MediaUploadQueue fileQueue;

    private MediaUploadQueue getFileQueue() {   // main thread only
        if (fileQueue == null) fileQueue = new MediaUploadQueue(activity.getApplicationContext());
        return fileQueue;
    }

    /** Uploads and finalizes the SAME row. Also used by retry. 1:1 documents go up end-to-end encrypted. */
    private void startFileUpload(final Uri uri, final Message pending) {
        final String msgId = pending.messageId != null ? pending.messageId : pending.id;
        if (msgId == null) return;
        delegate.getBinding().uploadProgress.setVisibility(View.VISIBLE);
        // Keeps onChatResumed() from marking this row "failed" when the user opens the file mid-upload and comes back.
        com.callx.app.sync.OfflineOutbox.markForegroundUpload(msgId);
        final String partnerUid = delegate.getPartnerUid();
        if (partnerUid == null || partnerUid.isEmpty()) {
            uploadPlainFile(uri, pending, msgId);
            return;
        }
        final String key = com.callx.app.utils.ShareUploadOnce.key(uri.toString(), "sealed-file");
        if (key == null) {
            uploadSealedFile(uri, pending, msgId, partnerUid, null);
            return;
        }
        // Same share going to several chats: one ciphertext upload, the key wrapped for each partner.
        com.callx.app.utils.ShareUploadOnce.join(key, new com.callx.app.utils.ShareUploadOnce.Member() {
            @Override public void upload() { uploadSealedFile(uri, pending, msgId, partnerUid, key); }
            @Override public void reuse(Object result) {
                final String[] sealed = (String[]) result;   // {url, envelopeJson}
                final String keyEnc;
                try {
                    keyEnc = com.callx.app.utils.E2EEncryptionManager.getInstance(activity)
                            .encrypt(sealed[1], partnerUid);
                } catch (Exception e) {
                    fileUploadFailed(msgId, "Encryption failed, file nahi bheji gayi");
                    return;
                }
                finishSealedFile(uri, pending, msgId, sealed[0], keyEnc);
            }
        });
    }

    private void uploadSealedFile(final Uri uri, final Message pending, final String msgId,
                                  final String partnerUid, final String shareKey) {
        final MediaUploadQueue queue = getFileQueue();
        // Empty cancel set on purpose: other chats of a share wait for this upload, so it must always run.
        queue.enqueue(msgId, java.util.Collections.emptySet(), () -> FilePrep.EXEC.execute(() -> {
            final com.callx.app.sync.OutboxAudioE2E.Prepared prep;
            try {
                prep = com.callx.app.sync.OutboxAudioE2E.prepare(activity, msgId, uri, partnerUid);
            } catch (com.callx.app.sync.OutboxAudioE2E.NoSessionException noSession) {
                activity.runOnUiThread(() -> {
                    queue.markComplete(msgId);
                    if (shareKey != null) com.callx.app.utils.ShareUploadOnce.failed(shareKey);
                    // Same rule as text / voice without a session. A share-sheet file never goes out in the clear.
                    if (isExternalShare(uri)) fileUploadFailed(msgId, "Encryption session nahi hai, file nahi bheji gayi");
                    else uploadPlainFile(uri, pending, msgId);
                });
                return;
            } catch (Exception e) {
                android.util.Log.w("ChatMediaController", "File E2E encrypt failed: " + e.getMessage());
                activity.runOnUiThread(() -> {
                    queue.markComplete(msgId);
                    if (shareKey != null) com.callx.app.utils.ShareUploadOnce.failed(shareKey);
                    fileUploadFailed(msgId, "File encrypt nahi ho payi, tap karke retry karein");
                });
                return;
            }
            String name = pending.fileName != null ? pending.fileName : "document";
            if (name.lastIndexOf('.') < 0) name = name + ".txt";   // Cloudinary rejects the ".bin" fallback
            CloudinaryUploader.upload(activity, Uri.fromFile(prep.encFile), "callx/e2e_file", "raw", name,
                    false, true, new CloudinaryUploader.UploadCallback() {
                        @Override public void onSuccess(CloudinaryUploader.Result r) {
                            queue.markComplete(msgId);
                            com.callx.app.sync.OutboxAudioE2E.delete(activity, msgId);
                            finishSealedFile(uri, pending, msgId, r.secureUrl, prep.keyEnc);
                            if (shareKey != null) com.callx.app.utils.ShareUploadOnce.succeeded(
                                    shareKey, new String[]{r.secureUrl, prep.envelopeJson});
                        }
                        @Override public void onError(String err) {
                            queue.markComplete(msgId);
                            com.callx.app.sync.OutboxAudioE2E.delete(activity, msgId);
                            fileUploadFailed(msgId, err);
                            if (shareKey != null) com.callx.app.utils.ShareUploadOnce.failed(shareKey);
                        }
                    });
        }));
    }

    private void finishSealedFile(Uri uri, Message pending, String msgId, String url, String keyEnc) {
        com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
        delegate.getBinding().uploadProgress.setVisibility(View.GONE);
        if (cancelledIds.contains(msgId)) return;   // deleted while uploading
        pending.mediaUrl = url;
        pending.mediaKeyEnc = keyEnc;
        // We cannot decrypt our own envelope: keep the plaintext as this URL's local copy.
        persistOriginal(uri);
        com.callx.app.utils.MediaCache.put(activity, url, uri);
        com.callx.app.utils.AppBgExecutor.execute(() ->
                AppDatabase.getInstance(activity).outboxOperationDao()
                        .deleteForMessage(msgId, com.callx.app.sync.OfflineOutbox.OP_MEDIA_UPLOAD));
        delegate.finalizeMediaMessage(pending, mediaPreview("file", pending.fileName));
    }

    private void fileUploadFailed(String msgId, String err) {
        com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
        delegate.getBinding().uploadProgress.setVisibility(View.GONE);
        if (cancelledIds.contains(msgId)) return;
        Toast.makeText(activity, err != null ? err : "Upload failed", Toast.LENGTH_LONG).show();
        delegate.markMediaFailed(msgId);
    }

    /** Only for a chat with no E2E partner / session. */
    private void uploadPlainFile(final Uri uri, final Message pending, final String msgId) {
        final String resource = pending.mediaResourceType != null && !pending.mediaResourceType.isEmpty()
                ? pending.mediaResourceType : "raw";
        final MediaUploadQueue queue = getFileQueue();
        queue.enqueue(msgId, java.util.Collections.emptySet(), () -> MEDIA_MAIN.post(() ->
        CloudinaryUploader.upload(activity, uri, "callx/file", resource, null,
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onSuccess(CloudinaryUploader.Result r) {
                        queue.markComplete(msgId);
                        com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
                        delegate.getBinding().uploadProgress.setVisibility(View.GONE);
                        if (cancelledIds.contains(msgId)) return;   // deleted while uploading
                        pending.mediaUrl = r.secureUrl;
                        pending.mediaKeyEnc = null;
                        if (r.bytes != null) pending.fileSize = r.bytes;
                        // v1290: original readable after restart -> no second copy; otherwise seed the cache as before.
                        if (!persistOriginal(uri)) com.callx.app.utils.MediaCache.put(activity, r.secureUrl, uri);
                        delegate.finalizeMediaMessage(pending, mediaPreview("file", pending.fileName));
                    }
                    @Override public void onError(String err) {
                        queue.markComplete(msgId);
                        fileUploadFailed(msgId, err);
                    }
                })));
    }

    /** The user removed these rows: a still-running upload must not finalize (and send) them. */
    public void discardUploads(java.util.Collection<String> messageIds) {
        cancelledIds.addAll(messageIds);
    }

    /** Persist a picked file and its upload intent before the Activity can die. */
    private void queueOfflineMedia(Message pending) {
        if (pending == null || pending.id == null) return;
        com.callx.app.db.entity.MessageEntity entity =
                com.callx.app.utils.MessageEntityMapper.fromModel(
                        pending, delegate.getChatId());
        entity.status = "uploading";
        com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(activity, entity);
    }

    // ── WhatsApp-style local-first image upload pipeline ────────────────────
    //
    // Split out of the old inline uploadAndSend() callback pyramid so the
    // same compress → dual-upload (thumb + full) sequence can be triggered
    // both right after the initial pick (uploadAndSend) and again from
    // retryFailedMediaUpload() without duplicating the callback chain.

    /** Cheap, synchronous bounds-only decode — just reads the image header,
     *  never allocates the actual bitmap. Lets the local-pending bubble size
     *  itself correctly on its very first layout pass. Returns {0,0} if the
     *  file can't be read (bubble falls back to a default ratio, same as any
     *  message sent before mediaWidth/mediaHeight existed). */
    /** Pixel sizes the attach sheet already got from MediaStore (consumed once by decodeLocalImageBounds). */
    private final java.util.Map<Uri, int[]> knownImageBounds = new java.util.concurrent.ConcurrentHashMap<>();

    private int[] decodeLocalImageBounds(Uri uri) {
        int[] known = knownImageBounds.remove(uri);
        if (known != null && known[0] > 0 && known[1] > 0) return known; // no stream open / decode on the send tap
        int[] compressed = ImageCompressor.peekPrecompressedSize(uri); // camera / edited photo
        if (compressed != null) return compressed;
        try (java.io.InputStream in = activity.getContentResolver().openInputStream(uri)) {
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeStream(in, null, opts);
            return new int[]{Math.max(0, opts.outWidth), Math.max(0, opts.outHeight)};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    /** v874: video twin of decodeLocalImageBounds(): rotation-aware DISPLAY size from container
     *  metadata only (no frame decode / compress). {0,0} when unreadable. Call off the main thread. */
    private int[] decodeLocalVideoBounds(Uri uri) {
        return VideoCompressor.readDisplayBounds(activity, uri);
    }

    /** Compress → upload thumb → upload full. `pending` is the SAME Message
     *  object already inserted as a local-pending bubble (has its Firebase
     *  key assigned) — this only ever updates it in place, never builds a
     *  new one.
     *  @param isHD Feature 3: true → HD tier (WhatsApp-style HD toggle); false → standard. */
    private void startImageUpload(Uri uri, Message pending, boolean isHD) {
        // v847: voice-caption E2E-encrypt + upload now runs IN PARALLEL with the photo's
        // compress+upload (was strictly sequential: total = photo + voice).
        startVoiceCaptionUploadEarly(pending);
        // Feature 2 & 6: run through the queue (max-3-concurrent, network-aware)
        String msgId = pending.messageId != null ? pending.messageId : pending.id;
        getUploadQueue().enqueue(msgId, cancelledIds, () -> {
            // Cancelled before the queue slot was free?
            if (cancelledIds.contains(msgId)) { getUploadQueue().markComplete(msgId); return; }
            activity.runOnUiThread(() ->
                doStartImageUpload(uri, pending, isHD)
            );
        });
    }

    private static final java.util.concurrent.ExecutorService MEDIA_PREP =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final android.os.Handler MEDIA_MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());

    // ── One encrypted upload for a photo shared to several 1:1 chats ────────
    // The first chat compresses, encrypts and uploads. The others reuse the ciphertext URL and get the
    // same media key wrapped in their OWN ratchet session. Main thread only.
    private static final class SharedImage {
        String url, envelope;
        Long bytes;
        int width, height, left;
        final List<Runnable> waiting = new ArrayList<>();
    }
    private static final java.util.Map<String, SharedImage> SHARED_IMAGES = new java.util.HashMap<>();
    /** messageId -> envelope of the leader's upload that is still in flight. */
    private final java.util.Map<String, String> sharedEnvelopes = new java.util.HashMap<>();

    /** A file that came from the system share sheet: it must never be uploaded unencrypted in a 1:1 chat. */
    private boolean isExternalShare(Uri u) {
        return (activity.getPackageName() + ".fileprovider").equals(u.getAuthority())
                && u.getPathSegments().contains("shared_in");
    }

    private static String sharedKey(Uri u) {
        String job = u.getQueryParameter("share");
        return job == null ? null : job + "|" + u.getPath();
    }

    /** true = handled (reused, or waiting for the chat that is uploading). false = this chat uploads. */
    private boolean joinSharedUpload(Uri uri, Message pending, boolean isHD) {
        String key = isExternalShare(uri) ? sharedKey(uri) : null;
        if (key == null) return false;
        SharedImage s = SHARED_IMAGES.get(key);
        if (s == null) {
            s = new SharedImage();
            String of = uri.getQueryParameter("of");
            s.left = of != null ? Integer.parseInt(of) : 1;
            SHARED_IMAGES.put(key, s);
            return false;
        }
        if (s.url == null) {
            s.waiting.add(() -> doStartImageUpload(uri, pending, isHD));
            return true;
        }
        try {
            pending.mediaKeyEnc = com.callx.app.utils.E2EEncryptionManager
                    .getInstance(activity).encrypt(s.envelope, delegate.getPartnerUid());
        } catch (Exception e) {
            finishImageUploadFailure(pending, "Encryption failed, photo nahi bheji gayi");
            return true;
        }
        pending.mediaUrl = s.url;
        pending.imageUrl = s.url;
        pending.thumbnailUrl = null;
        pending.blurHash = null;
        pending.fileSize = s.bytes;
        pending.mediaWidth = s.width;
        pending.mediaHeight = s.height;
        MEDIA_PREP.execute(() -> ImageCompressor.releaseShared(uri, isHD));
        if (--s.left <= 0) SHARED_IMAGES.remove(key);
        finishImageUploadSuccess(pending);
        return true;
    }

    /** Leader finished. url == null: it failed, so the next waiting chat takes over. */
    private void publishSharedUpload(Uri uri, Message pending, String url, Long bytes) {
        String key = isExternalShare(uri) ? sharedKey(uri) : null;
        if (key == null) return;
        String envelope = sharedEnvelopes.remove(pending.messageId != null ? pending.messageId : pending.id);
        SharedImage s = SHARED_IMAGES.get(key);
        if (s == null) return;
        List<Runnable> waiting = new ArrayList<>(s.waiting);
        s.waiting.clear();
        if (url == null || envelope == null) {
            SHARED_IMAGES.remove(key);
        } else {
            s.url = url;
            s.envelope = envelope;
            s.bytes = bytes;
            s.width = pending.mediaWidth != null ? pending.mediaWidth : 0;
            s.height = pending.mediaHeight != null ? pending.mediaHeight : 0;
            if (--s.left <= 0) SHARED_IMAGES.remove(key);
        }
        for (Runnable r : waiting) r.run();
    }

    private void doStartImageUpload(Uri uri, Message pending, boolean isHD) {
        if (joinSharedUpload(uri, pending, isHD)) return;
        ImageCompressor.compress(activity, uri, isHD, new ImageCompressor.Callback() {
            @Override public void onSuccess(ImageCompressor.Result result) {
                Uri fullUri  = Uri.fromFile(result.fullFile);
                // Compressed dimensions are the ones actually uploaded —
                // prefer them over the raw local decode from uploadAndSend.
                pending.mediaWidth  = result.fullWidth;
                pending.mediaHeight = result.fullHeight;

                // File work (ThumbHash, AES encrypt, SHA-256) runs off the UI thread. The Double Ratchet
                // wrap stays on main as before; the single-thread executor keeps sends in order.
                final String partnerUid = delegate.getPartnerUid();
                MEDIA_PREP.execute(() -> {
                    String hash = null;
                    try {
                        // thumbFile is already ~8px, so decode it at full res.
                        android.graphics.Bitmap thumb = android.graphics.BitmapFactory
                                .decodeFile(result.thumbFile.getAbsolutePath());
                        if (thumb != null) {
                            hash = com.callx.app.utils.ThumbHash.encode(thumb);
                            thumb.recycle();
                        }
                    } catch (Exception ignored) {}

                    // Media E2E: fresh master key per photo, HKDF subkey for the full image,
                    // digest of the ciphertext so the receiver can verify before decrypting.
                    byte[] key = null;
                    java.io.File enc = null;
                    String envelope = null;
                    if (partnerUid != null && !partnerUid.isEmpty()) {
                        try {
                            key = com.callx.app.utils.MediaE2ECrypto.generateKey();
                            byte[] fullSubKey = com.callx.app.utils.MediaE2ECrypto
                                    .deriveKey(key, com.callx.app.utils.MediaE2ECrypto.PURPOSE_FULL);
                            enc = new java.io.File(
                                    result.fullFile.getParentFile(), result.fullFile.getName() + ".enc");
                            com.callx.app.utils.MediaE2ECrypto.encryptFile(result.fullFile, enc, fullSubKey);
                            byte[] fullDigest = com.callx.app.utils.MediaE2ECrypto.sha256File(enc);
                            envelope = com.callx.app.utils.MediaE2ECrypto
                                    .buildKeyEnvelopeJson(key, hash, fullDigest, null);
                        } catch (Exception e) {
                            android.util.Log.w("ChatMediaController",
                                    "Media E2E encrypt failed, falling back to plaintext upload: " + e.getMessage());
                            if (enc != null) enc.delete();
                            key = null;
                            enc = null;
                            envelope = null;
                        }
                    }

                    final String blurHash     = hash;
                    final byte[] preparedKey  = key;
                    final java.io.File prepared = enc;
                    final String envelopeJson = envelope;
                    MEDIA_MAIN.post(() -> {
                        byte[] mediaKey = preparedKey;
                        java.io.File encFullFile = prepared;
                        if (envelopeJson != null) {
                            try {
                                pending.mediaKeyEnc = com.callx.app.utils.E2EEncryptionManager
                                        .getInstance(activity).encrypt(envelopeJson, partnerUid);
                                // ThumbHash travels only inside the encrypted envelope.
                                pending.blurHash = null;
                            } catch (Exception e) {
                                android.util.Log.w("ChatMediaController",
                                        "Media E2E encrypt failed, falling back to plaintext upload: " + e.getMessage());
                                if (encFullFile != null) encFullFile.delete();
                                mediaKey = null;
                                encFullFile = null;
                                pending.mediaKeyEnc = null;
                                pending.blurHash = blurHash;
                            }
                        } else {
                            pending.blurHash = blurHash;
                        }
                        if (isExternalShare(uri)) {
                            if (mediaKey == null) {
                                if (result.thumbFile != null) result.thumbFile.delete();
                                result.fullFile.delete();
                                publishSharedUpload(uri, pending, null, null);
                                finishImageUploadFailure(pending, "Encryption failed, photo nahi bheji gayi");
                                return;
                            }
                            sharedEnvelopes.put(pending.messageId != null ? pending.messageId : pending.id,
                                    envelopeJson);
                        }
                        Uri uploadUri = encFullFile != null ? Uri.fromFile(encFullFile) : fullUri;
                        reportUploadProgress(pending, 20, MediaUploadProgressTracker.STAGE_UPLOAD, 0);
                        uploadFullImage(uploadUri, null, result, pending, mediaKey, encFullFile, uri);
                    });
                });
            }
            @Override public void onError(Exception e) {
                if (isExternalShare(uri)) {   // the original would go out unencrypted
                    publishSharedUpload(uri, pending, null, null);
                    finishImageUploadFailure(pending, "Photo process nahi hui, nahi bheji gayi");
                    return;
                }
                android.util.Log.w("ChatMediaController", "Compression failed, uploading original", e);
                uploadFullImage(uri, null, null, pending, null, null, uri);
            }
        });
    }

    /** @param mediaKey non-null when this image went through Media E2E — the
     *  full image is then uploaded as ciphertext (resource_type=raw) and
     *  {@code encFullFileToCleanup} (the temp .enc file) is deleted once the
     *  upload completes either way. Null for the plaintext-fallback path. */
    private void uploadFullImage(Uri fullUri, String thumbUrl, ImageCompressor.Result compressResult, Message pending,
                                  byte[] mediaKey, java.io.File encFullFileToCleanup, Uri source) {
        if (compressResult != null && compressResult.fullFile != null) {
            reportUploadTotal(pending, compressResult.fullFile.length());
        }
        boolean isEncrypted = (mediaKey != null);
        final long uploadStart = android.os.SystemClock.elapsedRealtime();
        String folder       = isEncrypted ? "callx/e2e_image" : "callx/image";
        String resourceType = isEncrypted ? "raw" : "image";
        // Same "bin" extension fix as above — hint the real original
        // extension ("full_123.webp") for the encrypted-raw ciphertext upload.
        String fullHint = isEncrypted && compressResult != null && compressResult.fullFile != null
                ? compressResult.fullFile.getName() : null;
        CloudinaryUploader.upload(activity, fullUri, folder, resourceType, fullHint,
                false, isEncrypted /* skipDedup */,
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onProgress(int percent) {
                        reportUploadProgress(pending, 20 + percent * 4 / 5, MediaUploadProgressTracker.STAGE_UPLOAD, percent); // full = remaining 80%
                    }
                    @Override public void onSuccess(CloudinaryUploader.Result fullResult) {
                        android.util.Log.i("ShareTiming", "image upload="
                                + (android.os.SystemClock.elapsedRealtime() - uploadStart) + "ms");
                        if (compressResult != null) {
                            compressResult.thumbFile.delete();
                            if (isEncrypted && fullResult.secureUrl != null && compressResult.fullFile.exists()) {
                                // The remote file is CIPHERTEXT and we can't decrypt our own envelope, so keep the
                                // plaintext as the local cache copy of that URL (the viewer + bubble read it from
                                // there). Delete the temp file only after the copy is done.
                                final java.io.File plain = compressResult.fullFile;
                                com.callx.app.utils.MediaCache.put(activity, fullResult.secureUrl,
                                        Uri.fromFile(plain), plain::delete);
                            } else {
                                compressResult.fullFile.delete();
                            }
                        }
                        if (encFullFileToCleanup != null) encFullFileToCleanup.delete();
                        pending.mediaUrl     = fullResult.secureUrl;
                        pending.imageUrl     = fullResult.secureUrl;
                        pending.thumbnailUrl = thumbUrl;
                        pending.fileSize     = fullResult.bytes;
                        activity.runOnUiThread(() ->
                                publishSharedUpload(source, pending, fullResult.secureUrl, fullResult.bytes));
                        finishImageUploadSuccess(pending);
                    }
                    @Override public void onError(String err) {
                        if (compressResult != null) {
                            compressResult.thumbFile.delete();
                            compressResult.fullFile.delete();
                        }
                        if (encFullFileToCleanup != null) encFullFileToCleanup.delete();
                        activity.runOnUiThread(() -> publishSharedUpload(source, pending, null, null));
                        finishImageUploadFailure(pending, err);
                    }
                });
    }

    private void reportUploadProgress(Message pending, int percent, int stage, int stagePercent) {
        if (delegate.getPagingAdapter() == null) return;
        String id = pending.messageId != null ? pending.messageId : pending.id;
        delegate.getPagingAdapter().onMediaUploadProgress(id, Math.max(0, Math.min(100, percent)),
                stage, Math.max(0, Math.min(100, stagePercent)));
    }

    /** Bytes that will really be uploaded (post-compression) — lets the bubble show "5.4 / 12 MB". */
    private void reportUploadTotal(Message pending, long bytes) {
        if (delegate.getPagingAdapter() == null || bytes <= 0) return;
        String id = pending.messageId != null ? pending.messageId : pending.id;
        delegate.getPagingAdapter().onMediaUploadTotalBytes(id, bytes);
    }

    private void reportUploadProgress(Message pending, int percent) {
        if (delegate.getPagingAdapter() == null) return;
        String id = pending.messageId != null ? pending.messageId : pending.id;
        delegate.getPagingAdapter().onMediaUploadProgress(id, Math.max(0, Math.min(100, percent)));
    }

    private void finishImageUploadSuccess(Message pending) {
        String id = pending.messageId != null ? pending.messageId : pending.id;
        // PERF FIX: free this item's concurrency slot now that the real
        // compress+upload work is actually done (an optional voice-caption
        // follow-up below is a small separate upload, not gated by the queue).
        getUploadQueue().markComplete(id);
        if (delegate.getPagingAdapter() != null) delegate.getPagingAdapter().onMediaUploadFinished(id);

        // ── Feature: Voice Caption on Photo ──────────────────────────────
        // If a voice note was recorded on the MediaEditActivity preview
        // screen (see attachVoiceCaptureUi/pendingVoiceCaptureUri), the
        // image itself just finished uploading above — now upload the
        // voice clip and attach it to this SAME message before finalizing,
        // so the bubble appears exactly once, already carrying both.
        if (pending.voiceLocalPath != null && !pending.voiceLocalPath.isEmpty()) {
            attachVoiceThenFinalize(pending);
            return;
        }

        delegate.finalizeMediaMessage(pending, "\uD83D\uDCF7 Photo");
    }

    // ── v847: parallel voice-caption upload ───────────────────────────────
    /** Outcome of the early voice upload. url == null once done => voice failed (photo sent alone). */
    private static final class VoiceUp {
        volatile boolean done;
        volatile String url;
        volatile String keyEnc;
        Runnable waiter; // guarded by this
    }
    private final java.util.concurrent.ConcurrentHashMap<String, VoiceUp> voiceUps =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String voiceUpId(Message m) { return m.messageId != null ? m.messageId : m.id; }

    /** Kicks off the voice clip's E2E encrypt + upload on a background thread (idempotent per message). */
    private void startVoiceCaptionUploadEarly(Message pending) {
        if (pending.voiceLocalPath == null || pending.voiceLocalPath.isEmpty()) return;
        final String id = voiceUpId(pending);
        if (id == null) return;
        final VoiceUp st = new VoiceUp();
        if (voiceUps.putIfAbsent(id, st) != null) return; // already running / finished for this message
        com.callx.app.utils.AppBgExecutor.execute(() -> runVoiceCaptionUpload(pending, st));
    }

    private void completeVoice(VoiceUp st, String url, String keyEnc) {
        Runnable w;
        synchronized (st) {
            st.url = url;
            st.keyEnc = keyEnc;
            st.done = true;
            w = st.waiter;
            st.waiter = null;
        }
        if (w != null) w.run();
    }

    /** Called when the photo has finished uploading: waits (usually zero time) for the voice, then finalizes ONCE. */
    private void attachVoiceThenFinalize(Message pending) {
        final String id = voiceUpId(pending);
        startVoiceCaptionUploadEarly(pending); // no-op if already started (normal case); safety for odd entry paths
        final VoiceUp st = id != null ? voiceUps.get(id) : null;
        if (st == null) { delegate.finalizeMediaMessage(pending, "\uD83D\uDCF7 Photo"); return; }
        final Runnable fin = () -> {
            voiceUps.remove(id);
            if (st.url != null) {
                pending.voiceUrl    = st.url;
                pending.voiceKeyEnc = st.keyEnc;
                delegate.finalizeMediaMessage(pending, "\uD83D\uDCF7\uD83C\uDFA4 Photo");
            } else {
                delegate.finalizeMediaMessage(pending, "\uD83D\uDCF7 Photo");
            }
        };
        synchronized (st) {
            if (!st.done) { st.waiter = fin; return; }
        }
        fin.run();
    }

    /** Runs on a background thread. Mirrors the old uploadVoiceCaptionThenFinalize()'s Media-E2E block
     *  (master key -> PURPOSE_FULL subkey -> encryptStream -> sha256 digest -> envelope via the
     *  Double Ratchet session -> Message#voiceKeyEnc), falling back to plaintext upload without a session. */
    private void runVoiceCaptionUpload(Message pending, VoiceUp st) {
        Uri voiceUri = Uri.parse(pending.voiceLocalPath);
        String fileNameHint = FileUtils.fileName(activity, voiceUri);

        Uri uploadUri = voiceUri;
        java.io.File encVoiceFile = null;
        String voiceKeyEnc = null;
        String partnerUid = delegate.getPartnerUid();
        if (partnerUid != null && !partnerUid.isEmpty()) {
            try {
                byte[] masterKey = com.callx.app.utils.MediaE2ECrypto.generateKey();
                byte[] subKey = com.callx.app.utils.MediaE2ECrypto
                        .deriveKey(masterKey, com.callx.app.utils.MediaE2ECrypto.PURPOSE_FULL);
                java.io.File tmp = new java.io.File(activity.getCacheDir(),
                        "e2e_voicecap_" + System.currentTimeMillis() + ".enc");
                // v848: SHA-256 of the ciphertext is computed WHILE it is written (DigestOutputStream),
                // instead of re-reading the whole .enc file afterwards.
                final java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                try (java.io.InputStream in = activity.getContentResolver().openInputStream(voiceUri);
                     java.io.OutputStream out = new java.security.DigestOutputStream(
                             new java.io.BufferedOutputStream(new java.io.FileOutputStream(tmp)), md)) {
                    if (in == null) throw new java.io.IOException("Can't open voice caption for encryption");
                    com.callx.app.utils.MediaE2ECrypto.encryptStream(in, out, subKey);
                }
                byte[] fullDigest = md.digest();
                String envelopeJson = com.callx.app.utils.MediaE2ECrypto
                        .buildKeyEnvelopeJson(masterKey, null, fullDigest, null);
                voiceKeyEnc = com.callx.app.utils.E2EEncryptionManager
                        .getInstance(activity).encrypt(envelopeJson, partnerUid);
                encVoiceFile = tmp;
                uploadUri = Uri.fromFile(tmp);
            } catch (Exception e) {
                android.util.Log.w("ChatMediaController",
                        "Voice caption E2E encrypt failed, uploading plaintext: " + e.getMessage());
                if (encVoiceFile != null) encVoiceFile.delete();
                encVoiceFile = null;
                uploadUri = voiceUri;
                voiceKeyEnc = null;
            }
        }
        final java.io.File finalEncVoiceFile = encVoiceFile;
        final String finalVoiceKeyEnc = voiceKeyEnc;

        CloudinaryUploader.upload(activity, uploadUri, "callx/voice_caption", "raw", fileNameHint,
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onProgress(int percent) { /* photo drives the progress ring */ }
                    @Override public void onSuccess(CloudinaryUploader.Result result) {
                        if (finalEncVoiceFile != null) finalEncVoiceFile.delete();
                        // Seed the local media cache with our own plaintext clip so the sent bubble
                        // self-plays immediately (same reasoning as the standalone-audio path).
                        com.callx.app.utils.MediaCache.put(activity, result.secureUrl, voiceUri);
                        completeVoice(st, result.secureUrl, finalVoiceKeyEnc);
                    }
                    @Override public void onError(String err) {
                        if (finalEncVoiceFile != null) finalEncVoiceFile.delete();
                        android.util.Log.w("ChatMediaController",
                                "Voice caption upload failed, sending photo without it: " + err);
                        completeVoice(st, null, null);
                    }
                });
    }

    private void finishImageUploadFailure(Message pending, String err) {
        String id = pending.messageId != null ? pending.messageId : pending.id;
        if (id != null) voiceUps.remove(id); // v847: retry restarts the voice upload from scratch
        // PERF FIX: this — not the moment startImageUpload posted to the UI
        // thread — is the real end of this item's pipeline, so this is where
        // the queue's concurrency slot actually gets freed.
        getUploadQueue().markComplete(id);
        if (delegate.getPagingAdapter() != null) delegate.getPagingAdapter().onMediaUploadFinished(id);
        com.callx.app.sync.MediaFailureReasons.set(id, com.callx.app.sync.MediaFailureReasons.classify(err));
        delegate.markMediaFailed(id);
        Toast.makeText(activity, err != null ? err : "Upload failed", Toast.LENGTH_LONG).show();
    }

    // ── WhatsApp-style local-first VIDEO upload pipeline ─────────────────────
    //
    // Mirror of startImageUpload / uploadFullImage for video. Compresses the
    // video first (STANDARD quality unless it is an overlay-baked clip), then
    // runs VideoUploader dual-upload (thumb + video). Progress is reported
    // directly on the already-visible local bubble — same spinner-ring-%
    // experience as the image local-first path.

    /**
     * Feature 4 (video thumbnail preview in bubble): synchronously extract
     * the first frame from a video URI and write it to the app cache as a
     * JPEG. Returns the absolute file path, or null if extraction fails.
     * Intentionally cheap — MediaMetadataRetriever.getFrameAtTime(0) on a
     * local file typically completes in < 50 ms even for 4K clips.
     */
    private void openRetriever(android.media.MediaMetadataRetriever mmr, Uri uri) throws Exception {
        if (uri.getScheme() != null && uri.getScheme().startsWith("file")) {
            mmr.setDataSource(uri.getPath());
        } else {
            mmr.setDataSource(activity, uri);
        }
    }

    private String extractVideoThumb(Uri uri) {
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        try {
            openRetriever(mmr, uri);
            return extractVideoThumbFrom(mmr, VideoCompressor.displayBoundsOf(mmr));
        } catch (Exception e) {
            android.util.Log.w("ChatMediaController", "extractVideoThumb failed", e);
            return null;
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    /** v875: first-frame thumb from an ALREADY-OPENED retriever (no 2nd setDataSource).
     *  API 27+: getScaledFrameAtTime decodes straight at ~200px instead of materialising the
     *  full 1080p frame (~8 MB bitmap) and down-scaling it; aspect is verified against the
     *  container's display ratio and we fall back to the classic full decode if it is off. */
    private String extractVideoThumbFrom(android.media.MediaMetadataRetriever mmr, int[] dispBounds) {
        try {
            final int maxDim = 200;
            android.graphics.Bitmap frame = null;
            if (android.os.Build.VERSION.SDK_INT >= 27 && dispBounds != null
                    && dispBounds[0] > 0 && dispBounds[1] > 0) {
                float sc = Math.min(1f, maxDim / (float) Math.max(dispBounds[0], dispBounds[1]));
                int tw = Math.max(1, Math.round(dispBounds[0] * sc));
                int th = Math.max(1, Math.round(dispBounds[1] * sc));
                try {
                    frame = mmr.getScaledFrameAtTime(0,
                            android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, tw, th);
                } catch (Exception ignored) { frame = null; }
                if (frame != null) {
                    float got = frame.getWidth() / (float) frame.getHeight();
                    float exp = dispBounds[0] / (float) dispBounds[1];
                    if (Math.abs(got - exp) / exp > 0.05f) { // rotated/distorted by this OEM -> classic path
                        frame.recycle();
                        frame = null;
                    }
                }
            }
            if (frame == null) {
                frame = mmr.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) return null;
            float scale = Math.min(maxDim / (float) frame.getWidth(),
                                   maxDim / (float) frame.getHeight());
            android.graphics.Bitmap thumb = (scale < 1f)
                    ? android.graphics.Bitmap.createScaledBitmap(frame,
                            Math.max(1, (int) (frame.getWidth() * scale)),
                            Math.max(1, (int) (frame.getHeight() * scale)), true)
                    : frame;
            java.io.File dir = new java.io.File(activity.getCacheDir(), "vid_thumb");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            // nanoTime: two videos sent in the same millisecond no longer collide on one file name.
            java.io.File out = new java.io.File(dir, "vt_" + System.nanoTime() + ".jpg");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                thumb.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, fos);
            }
            if (!frame.isRecycled()) frame.recycle();
            if (thumb != frame && !thumb.isRecycled()) thumb.recycle();
            return out.getAbsolutePath();
        } catch (Exception e) {
            android.util.Log.w("ChatMediaController", "extractVideoThumbFrom failed", e);
            return null;
        }
    }

    /** If the file read (bounds + first frame) is slower than this (cloud / slow storage URI), the
     *  bubble is inserted anyway (old 4:3, no-thumb look) and ratio + thumbnail are applied the moment
     *  they arrive (persisted to Room; the adapter's DIFF now rebinds on thumbnailUrl/size change). */
    private static final long VIDEO_BOUNDS_DEADLINE_MS = 350L;

    /**
     * v876 — 1:1 chat video send hot path, ONE retriever open for everything:
     *   bg: open file once -> display bounds -> first-frame thumb (scaled decode, same open) ->
     *   [main] insert bubble that ALREADY has real ratio + thumbnail (first bind is complete, no pop-in) ->
     *   start upload (strictly after the insert).
     * A 350 ms deadline guarantees a slow URI never holds the bubble back; late ratio/thumb are then
     * persisted and shown through the adapter's thumbnail/size-aware DiffUtil.
     * {@code fullFlow}: true = uploadAndSend (toast on insert failure, clearReply, offline queue);
     * false = gallery single-item (caller clears reply, upload queue handles the network).
     */
    private void sendVideoLocalFirst(final Uri uri, final Message pending, final boolean fullFlow) {
        final java.util.concurrent.atomic.AtomicBoolean inserted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final boolean[] insertOk      = new boolean[1]; // main thread only
        final boolean[] offlineQueued = new boolean[1]; // main thread only
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

        final Runnable insertNow = () -> {
            if (!inserted.compareAndSet(false, true)) return;
            String id = delegate.insertLocalPendingMedia(pending);
            if (id == null) {
                if (fullFlow) {
                    Toast.makeText(activity, activity.getString(R.string.media_queue_failed_video),
                            Toast.LENGTH_SHORT).show();
                }
                return;
            }
            insertOk[0] = true;
            if (fullFlow) {
                delegate.clearReply();
                if (!delegate.isOnline()) {
                    queueOfflineMedia(pending);
                    offlineQueued[0] = true;
                    // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
                }
            }
        };
        main.postDelayed(insertNow, VIDEO_BOUNDS_DEADLINE_MS);

        com.callx.app.utils.AppBgExecutor.execute(() -> {
            android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
            int[] vb = new int[]{0, 0};
            String thumb = null;
            long durMs = 0L;
            try {
                openRetriever(mmr, uri);
                vb = VideoCompressor.displayBoundsOf(mmr);
                thumb = extractVideoThumbFrom(mmr, vb);
                // v877: duration known BEFORE the bubble is inserted -> the duration badge is part of the
                // first (and only) record instead of appearing after upload.
                try {
                    String d = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) durMs = Long.parseLong(d.trim());
                } catch (Exception ignoredDur) { durMs = 0L; }
            } catch (Exception e) {
                android.util.Log.w("ChatMediaController", "video open/thumb failed", e);
            } finally {
                try { mmr.release(); } catch (Exception ignored) {}
            }
            final int[] fvb = vb;
            final long fDurMs = durMs;
            final String thumbFileUri = thumb != null ? "file://" + thumb : null;
            // v877: decode the local first frame into the media pool NOW (background) so the pending
            // bubble's first bind is a sync pool hit with the final bitmap -> exactly one record.
            if (thumb != null) {
                com.callx.app.conversation.MessagePagingAdapter.prewarmLocalVideoThumb(thumbFileUri, thumb);
            }

            activity.runOnUiThread(() -> {
                main.removeCallbacks(insertNow);
                final boolean hasDims = fvb[0] > 0 && fvb[1] > 0;
                if (!inserted.get()) {
                    // common case: very first bind already has ratio + thumbnail.
                    if (hasDims) {
                        pending.mediaWidth  = fvb[0];
                        pending.mediaHeight = fvb[1];
                    }
                    if (thumbFileUri != null && pending.thumbnailUrl == null) {
                        pending.thumbnailUrl = thumbFileUri;
                    }
                    if (fDurMs > 0L && (pending.duration == null || pending.duration <= 0L)) {
                        pending.duration = fDurMs;
                    }
                    insertNow.run();
                } else if (insertOk[0]) {
                    // deadline fired first: bubble exists without them -> apply + persist now.
                    final String rid = pending.id != null ? pending.id : pending.messageId;
                    if (hasDims && (pending.mediaWidth == null || pending.mediaWidth <= 0)) {
                        pending.mediaWidth  = fvb[0];
                        pending.mediaHeight = fvb[1];
                        if (rid != null) {
                            com.callx.app.utils.AppBgExecutor.execute(() ->
                                    AppDatabase.getInstance(activity).messageDao()
                                            .updateMediaDimensions(rid, fvb[0], fvb[1], (float) fvb[0] / fvb[1]));
                        }
                    }
                    if (thumbFileUri != null && pending.thumbnailUrl == null) {
                        pending.thumbnailUrl = thumbFileUri;
                        if (rid != null) {
                            com.callx.app.utils.AppBgExecutor.execute(() ->
                                    AppDatabase.getInstance(activity).messageDao()
                                            .updateThumbnailUrl(rid, thumbFileUri));
                        }
                    }
                }
                if (!insertOk[0]) return;     // insert failed -> no upload
                if (offlineQueued[0]) return; // offline: outbox owns the upload
                doStartVideoUpload(uri, pending);
            });
        });
    }

    private void startVideoUploadLocalFirst(Uri uri, Message pending) {
        // Feature 4: extract first-frame thumbnail AFTER the bubble has been
        // inserted (caller already called insertLocalPendingMedia). Run off
        // the main thread, then persist the thumbnail URL into Room so the
        // adapter reloads the cell with a real frame preview instead of the
        // grey placeholder it showed for the first ~50 ms.
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            // v874: retry / older pending rows may have no dimensions yet — fill + persist so the
            // bubble resizes to the real ratio instead of staying on the 4:3 fallback.
            if (pending.mediaWidth == null || pending.mediaHeight == null
                    || pending.mediaWidth <= 0 || pending.mediaHeight <= 0) {
                int[] vb = decodeLocalVideoBounds(uri);
                if (vb[0] > 0 && vb[1] > 0) {
                    pending.mediaWidth  = vb[0];
                    pending.mediaHeight = vb[1];
                    String dimRowId = pending.id != null ? pending.id : pending.messageId;
                    if (dimRowId != null) {
                        AppDatabase.getInstance(activity).messageDao()
                                .updateMediaDimensions(dimRowId, vb[0], vb[1], (float) vb[0] / vb[1]);
                    }
                }
            }
            String localThumb = extractVideoThumb(uri);
            if (localThumb != null && pending.thumbnailUrl == null) {
                String thumbFileUri = "file://" + localThumb;
                pending.thumbnailUrl = thumbFileUri;
                // Persist so the adapter picks it up on the next bind.
                String rowId = pending.id != null ? pending.id : pending.messageId;
                if (rowId != null) {
                    AppDatabase.getInstance(activity).messageDao()
                            .updateThumbnailUrl(rowId, thumbFileUri);
                }
            }
            activity.runOnUiThread(() -> doStartVideoUpload(uri, pending));
        });
    }

    private void doStartVideoUpload(Uri uri, Message pending) {
        // Feature 2 & 6: run through the queue (max-3-concurrent, network-aware)
        String msgId = pending.messageId != null ? pending.messageId : pending.id;
        getUploadQueue().enqueue(msgId, cancelledIds, () -> {
            if (cancelledIds.contains(msgId)) { getUploadQueue().markComplete(msgId); return; }
            activity.runOnUiThread(() -> doStartVideoUploadWork(uri, pending));
        });
    }

    private void doStartVideoUploadWork(Uri uri, Message pending) {
        // Video note: the recorder already encodes 480p at a low bitrate, so the normal case is a zero-cost
        // passthrough (ORIGINAL). Only an oversized file (e.g. a device encoder that ignored the bitrate hint)
        // is transcoded (LOW) - this keeps the encrypted raw upload under Cloudinary's raw size ceiling.
        VideoQualityPreferences.Quality qual = isBakedOverlayVideo(uri)
                ? VideoQualityPreferences.Quality.ORIGINAL
                : com.callx.app.utils.VideoNote.isNote(pending)
                ? videoNoteQuality(uri)
                : VideoQualityPreferences.Quality.STANDARD;
        VideoCompressor.compress(activity, uri, qual, new VideoCompressor.Callback() {
            @Override public void onProgress(int percent) {
                // Compression = first half of the progress arc (0–50 %)
                reportUploadProgress(pending, percent / 2, MediaUploadProgressTracker.STAGE_COMPRESS, percent);
            }
            @Override public void onSuccess(VideoCompressor.Result vr) {
                // ── ULTRA-FAST THUMBNAIL OPTIMIZATION ───────────────────────
                // ThumbHash for videos (parity fix): images already generate a
                // ThumbHash from the compressed thumb bitmap (see the image
                // upload path above), but video previously sent NO placeholder
                // hash at all — the receiver's MessagePagingAdapter#vBlurHash
                // code path existed and was ready to render it, it just always
                // got null. So every video bubble sat on a flat grey placeholder
                // until the Cloudinary thumbnail frame finished downloading.
                //
                // Fix: decode the already-on-disk video thumb frame
                // (vr.thumbFile — the same still-frame VideoCompressor pulls
                // for the Cloudinary thumb upload, no extra decode/frame
                // extraction cost) at a heavily downsampled size and encode
                // it into a ThumbHash string (migrated from BlurHash — smaller
                // + sharper). Cost: one inSampleSize=4 decode + a few ms of
                // DCT math, done once on a background thread already running
                // here — zero network calls, zero extra bytes beyond the
                // ~30-45 char base64 string already piggy-backing on the
                // message doc/envelope like it does for images.
                String blurHash = null;
                if (vr.thumbFile != null && vr.thumbFile.exists()) {
                    try {
                        android.graphics.BitmapFactory.Options opts =
                                new android.graphics.BitmapFactory.Options();
                        opts.inSampleSize = 4; // 1/4 res — plenty for a thumbHash
                        android.graphics.Bitmap thumb = android.graphics.BitmapFactory
                                .decodeFile(vr.thumbFile.getAbsolutePath(), opts);
                        if (thumb != null) {
                            blurHash = com.callx.app.utils.ThumbHash.encode(thumb);
                            thumb.recycle();
                        }
                    } catch (Exception ignored) {}
                }

                // ── Media E2E (video, thumbnail-only) ──────────────────────
                // Only the thumbnail is end-to-end encrypted — the video
                // file itself stays plaintext so Cloudinary can still
                // transcode HLS/adaptive-quality variants (it has to be
                // able to decode the video to do that; true full-video E2E
                // would break streaming playback entirely). This still
                // closes the main preview-leak gap: without this, a
                // compromised/hacked server could see a still frame of
                // every video sent, same as the BlurHash leak on images.
                // Reuses the exact same key-envelope + ratchet wrapping as
                // image E2E (see MediaE2ECrypto / Message#mediaKeyEnc) — and,
                // as of this fix, now carries the BlurHash payload too, same
                // as the image envelope does.
                // v873 — INLINE JPEG POSTER (WhatsApp-style): derive a tiny JPEG
                // from the already-extracted frame (vr.thumbFile, no extra
                // extraction) and embed it in the message instead of uploading a
                // separate thumb file. Plaintext chat -> Message#inlineThumbB64 in
                // the clear; E2E chat -> inside the encrypted key envelope ("jt").
                // Zero thumb upload for the sender, zero thumb download for the
                // receiver, zero Cloudinary calls/credits. If the JPEG can't be
                // built, the legacy upload branch below runs unchanged.
                final String inlineJpegB64 =
                        com.callx.app.utils.VideoInlineThumb.buildInlineJpegB64(vr.thumbFile);
                // Circular video note: FULL E2E (video file itself is encrypted), heavy work off the UI thread.
                if (com.callx.app.utils.VideoNote.isNote(pending)) {
                    final String vnBlur = blurHash;
                    sendVideoNoteFullE2E(vr, pending, vnBlur, inlineJpegB64);
                    return;
                }
                byte[] thumbKey = null;
                java.io.File encThumb = null;
                boolean useInlineTmp = false;
                if (inlineJpegB64 != null) {
                    String partnerUidInl = delegate.getPartnerUid();
                    if (partnerUidInl != null && !partnerUidInl.isEmpty()) {
                        // E2E: Firebase rules cap mediaKeyEnc at 4000 chars, so only a TINY
                        // poster (~80px, <=1.4 KB) may ride inside the envelope. If the
                        // encrypted envelope still doesn't fit, fall back to the legacy
                        // encrypted-thumb upload (never send an oversized envelope — the
                        // write would be rejected and the message would fail).
                        try {
                            String tinyPoster = com.callx.app.utils.VideoInlineThumb
                                    .buildTinyE2eJpegB64(vr.thumbFile);
                            if (tinyPoster == null) throw new IllegalStateException("no tiny poster");
                            byte[] masterKeyInl = com.callx.app.utils.MediaE2ECrypto.generateKey();
                            String envelopeJsonInl = com.callx.app.utils.MediaE2ECrypto
                                    .buildKeyEnvelopeJsonInlineJpeg(masterKeyInl, blurHash, tinyPoster);
                            String encEnvelope = com.callx.app.utils.E2EEncryptionManager
                                    .getInstance(activity).encrypt(envelopeJsonInl, partnerUidInl);
                            if (encEnvelope == null || encEnvelope.length()
                                    > com.callx.app.utils.VideoInlineThumb.MAX_E2E_ENVELOPE_CHARS) {
                                throw new IllegalStateException("envelope too large: "
                                        + (encEnvelope == null ? -1 : encEnvelope.length()));
                            }
                            pending.mediaKeyEnc = encEnvelope;
                            // ThumbHash + tiny poster now travel ONLY inside the envelope.
                            pending.blurHash = null;
                            // Local-only mirror (bigger poster) for the SENDER's own bubble;
                            // stripped from the wire by VideoInlineThumb#stripForWire.
                            pending.inlineThumbB64 = inlineJpegB64;
                            useInlineTmp = true;
                        } catch (Exception e) {
                            android.util.Log.w("ChatMediaController",
                                    "Video inline poster (E2E) unavailable, using legacy thumb upload: " + e.getMessage());
                            pending.mediaKeyEnc = null;
                            pending.inlineThumbB64 = null;
                            useInlineTmp = false;
                        }
                    } else {
                        // No E2E session yet — plaintext chat: full poster in the clear.
                        pending.inlineThumbB64 = inlineJpegB64;
                        pending.blurHash = blurHash;
                        useInlineTmp = true;
                    }
                }
                final boolean useInlinePoster = useInlineTmp;
                if (useInlinePoster) {
                    // poster already set above — nothing to upload
                } else if (vr.thumbFile != null && vr.thumbFile.exists()) {
                    String partnerUid = delegate.getPartnerUid();
                    if (partnerUid != null && !partnerUid.isEmpty()) {
                        try {
                            // Same WhatsApp-parity design as the image path above:
                            // random master key → HKDF-derive the thumb-purpose
                            // subkey (there's no full-res subkey needed here since
                            // the video itself stays plaintext) → SHA-256 digest of
                            // the resulting ciphertext for a receiver-side file-hash
                            // check before decrypting.
                            byte[] masterKey = com.callx.app.utils.MediaE2ECrypto.generateKey();
                            byte[] subKey = com.callx.app.utils.MediaE2ECrypto
                                    .deriveKey(masterKey, com.callx.app.utils.MediaE2ECrypto.PURPOSE_THUMB);
                            java.io.File enc = new java.io.File(
                                    vr.thumbFile.getParentFile(), vr.thumbFile.getName() + ".enc");
                            com.callx.app.utils.MediaE2ECrypto.encryptFile(vr.thumbFile, enc, subKey);
                            byte[] thumbDigest = com.callx.app.utils.MediaE2ECrypto.sha256File(enc);
                            String envelopeJson = com.callx.app.utils.MediaE2ECrypto
                                    .buildKeyEnvelopeJson(masterKey, blurHash, null, thumbDigest);
                            pending.mediaKeyEnc = com.callx.app.utils.E2EEncryptionManager
                                    .getInstance(activity).encrypt(envelopeJson, partnerUid);
                            thumbKey = masterKey;
                            encThumb = enc;
                            // BlurHash now travels ONLY inside the encrypted envelope —
                            // mirrors the image path so it's never set in the clear
                            // on a media-E2E message.
                            pending.blurHash = null;
                        } catch (Exception e) {
                            android.util.Log.w("ChatMediaController",
                                    "Video thumb E2E encrypt failed, uploading plaintext: " + e.getMessage());
                            pending.mediaKeyEnc = null;
                            thumbKey = null;
                            if (encThumb != null) encThumb.delete();
                            encThumb = null;
                            pending.blurHash = blurHash;
                        }
                    } else {
                        // No E2E session yet for this partner — plaintext BlurHash,
                        // same fallback the image path uses.
                        pending.blurHash = blurHash;
                    }
                } else {
                    pending.blurHash = blurHash;
                }
                final byte[] finalThumbKey     = thumbKey;
                final java.io.File finalEncThumb = encThumb;
                final String thumbResourceType = (finalThumbKey != null) ? "raw" : "image";

                reportUploadTotal(pending, vr.compressedBytes);
                final VideoUploader.UploadCallback videoUploadCb =
                        new VideoUploader.UploadCallback() {
                    @Override public void onProgress(int percent) {
                        // Upload = second half (50–100 %)
                        reportUploadProgress(pending, 50 + percent / 2, MediaUploadProgressTracker.STAGE_UPLOAD, percent);
                    }
                    @Override public void onSuccess(String thumbUrl, String videoUrl,
                                                    int durationMs, int width, int height) {
                        if (finalEncThumb != null) finalEncThumb.delete();
                        pending.mediaUrl     = videoUrl;
                        // v873: thumbUrl is null when the inline poster is used —
                        // keep the sender's local first-frame (file://) in that case
                        // (stripped from the wire by VideoInlineThumb#stripForWire).
                        if (thumbUrl != null) {
                            // v877: keep the sender's local first frame in thumbnailUrl (file:// -> https flip =
                            // full rebind + extra record). The https url rides in thumbnailUrlRemote and is
                            // swapped in for the wire by VideoInlineThumb#stripForWire.
                            if (pending.thumbnailUrl != null && pending.thumbnailUrl.startsWith("file://")) {
                                pending.thumbnailUrlRemote = thumbUrl;
                            } else {
                                pending.thumbnailUrl = thumbUrl;
                            }
                        }
                        if (pending.duration == null || pending.duration <= 0L) {
                            pending.duration = (long) durationMs;
                        }
                        // v874: compressor w/h are RAW (rotation not applied) -> a camera portrait clip
                        // would flip to landscape. Keep the display-correct dims read up front; use the
                        // compressor's only if we never got any.
                        if ((pending.mediaWidth == null || pending.mediaWidth <= 0) && width > 0)  pending.mediaWidth  = width;
                        if ((pending.mediaHeight == null || pending.mediaHeight <= 0) && height > 0) pending.mediaHeight = height;
                        finishVideoUploadSuccess(pending);
                    }
                    @Override public void onError(Exception e) {
                        if (finalEncThumb != null) finalEncThumb.delete();
                        finishVideoUploadFailure(pending,
                                e != null ? e.getMessage() : "Video upload failed");
                    }
                };
                if (useInlinePoster) {
                    com.callx.app.utils.ShareUploadOnce.video(activity, uri.toString(), vr, false, videoUploadCb);
                } else {
                    VideoUploader.upload(activity, vr, finalEncThumb, thumbResourceType, videoUploadCb);
                }
            }
            @Override public void onError(Exception e) {
                android.util.Log.w("ChatMediaController",
                        "Video compress failed for local-first bubble — raw fallback", e);
                // Compression failed: upload the raw file so the local bubble
                // resolves rather than getting stuck on failed.
                CloudinaryUploader.upload(activity, uri, "callx/video", "video",
                        new CloudinaryUploader.UploadCallback() {
                            @Override public void onProgress(int percent) {
                                reportUploadProgress(pending, percent, MediaUploadProgressTracker.STAGE_UPLOAD, percent);
                            }
                            @Override public void onSuccess(CloudinaryUploader.Result r) {
                                pending.mediaUrl = r.secureUrl;
                                finishVideoUploadSuccess(pending);
                            }
                            @Override public void onError(String err) {
                                finishVideoUploadFailure(pending, err);
                            }
                        });
            }
        });
    }

    // ── Video note: compress policy + FULL E2E ───────────────────────────────
    private static final long VNOTE_RECOMPRESS_ABOVE_BYTES = 8_500_000L;
    private static final long VNOTE_RAW_MAX_BYTES          = 9_500_000L;

    private static VideoQualityPreferences.Quality videoNoteQuality(Uri uri) {
        try {
            String path = "file".equals(uri.getScheme()) ? uri.getPath() : null;
            if (path != null && new java.io.File(path).length() > VNOTE_RECOMPRESS_ABOVE_BYTES) {
                return VideoQualityPreferences.Quality.LOW;
            }
        } catch (Exception ignored) { }
        return VideoQualityPreferences.Quality.ORIGINAL;
    }

    /**
     * Video note, full Media-E2E: the (already compressed) video file is encrypted with the PURPOSE_FULL subkey
     * (same chunked AES-GCM as audio/image), its ciphertext SHA-256 + master key + tiny poster go into ONE
     * Double-Ratchet envelope (Message#mediaKeyEnc, "fd" = the marker that the file is ciphertext), and the
     * ciphertext is uploaded as a raw resource - Cloudinary never sees video content. Encryption/digest run in
     * one pass on the upload pool; any failure before the upload falls back to {@link #sendVideoNoteThumbOnly}
     * (the previous behaviour), so a note is never lost.
     */
    private void sendVideoNoteFullE2E(final VideoCompressor.Result vr, final Message pending,
                                      final String blurHash, final String inlineJpegB64) {
        final String partnerUid = delegate.getPartnerUid();
        com.callx.app.utils.MediaUploadExecutor.execute(() -> {
            java.io.File enc = null;
            try {
                if (partnerUid == null || partnerUid.isEmpty()) throw new IllegalStateException("no E2E session");
                if (vr.videoFile == null || !vr.videoFile.exists()) throw new java.io.IOException("no video file");
                final String tinyPoster = com.callx.app.utils.VideoInlineThumb.buildTinyE2eJpegB64(vr.thumbFile);
                if (tinyPoster == null) throw new IllegalStateException("no tiny poster");

                final byte[] masterKey = com.callx.app.utils.MediaE2ECrypto.generateKey();
                final byte[] fullKey = com.callx.app.utils.MediaE2ECrypto
                        .deriveKey(masterKey, com.callx.app.utils.MediaE2ECrypto.PURPOSE_FULL);
                enc = new java.io.File(vr.videoFile.getParentFile(), vr.videoFile.getName() + ".e2e");
                final java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                try (java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(vr.videoFile));
                     java.io.OutputStream out = new java.security.DigestOutputStream(
                             new java.io.BufferedOutputStream(new java.io.FileOutputStream(enc)), md)) {
                    com.callx.app.utils.MediaE2ECrypto.encryptStream(in, out, fullKey);
                }
                if (enc.length() > VNOTE_RAW_MAX_BYTES) throw new IllegalStateException("encrypted note too large: " + enc.length());

                final String envelopeJson = com.callx.app.utils.MediaE2ECrypto
                        .buildKeyEnvelopeJsonInlineJpeg(masterKey, blurHash, tinyPoster, md.digest());
                final String encEnvelope = com.callx.app.utils.E2EEncryptionManager
                        .getInstance(activity).encrypt(envelopeJson, partnerUid);
                if (encEnvelope == null || encEnvelope.length() > com.callx.app.utils.VideoInlineThumb.MAX_E2E_ENVELOPE_CHARS) {
                    throw new IllegalStateException("envelope too large/null");
                }
                pending.mediaKeyEnc = encEnvelope;
                pending.blurHash = null;                  // travels only inside the envelope
                pending.inlineThumbB64 = inlineJpegB64;   // local-only mirror for the sender's bubble (stripped from the wire)
            } catch (Exception e) {
                android.util.Log.w("ChatMediaController",
                        "Video note full E2E unavailable, thumb-only fallback: " + e.getMessage());
                if (enc != null) enc.delete();
                pending.mediaKeyEnc = null;
                activity.runOnUiThread(() -> sendVideoNoteThumbOnly(vr, pending, blurHash, inlineJpegB64));
                return;
            }
            final java.io.File fEnc = enc;
            activity.runOnUiThread(() -> {
                reportUploadTotal(pending, fEnc.length());
                VideoUploader.uploadEncryptedRaw(activity, fEnc, new VideoUploader.UploadCallback() {
                    @Override public void onProgress(int percent) {
                        reportUploadProgress(pending, 50 + percent / 2, MediaUploadProgressTracker.STAGE_UPLOAD, percent);
                    }
                    @Override public void onSuccess(String thumbUrl, String videoUrl, int d, int w, int h) {
                        fEnc.delete();
                        // Sender self-play: seed the plaintext into the media cache under the new URL
                        // (the sender can't decrypt its own ratchet envelope), then drop the temp copies.
                        com.callx.app.utils.MediaCache.put(activity, videoUrl, Uri.fromFile(vr.videoFile),
                                () -> VideoCompressor.safeDelete(vr.videoFile));
                        VideoCompressor.safeDelete(vr.thumbFile);
                        applyVideoNoteUploadResult(pending, videoUrl, vr);
                    }
                    @Override public void onError(Exception e) {
                        fEnc.delete();
                        VideoCompressor.safeDelete(vr.videoFile);
                        VideoCompressor.safeDelete(vr.thumbFile);
                        finishVideoUploadFailure(pending, e != null ? e.getMessage() : "Video upload failed");
                    }
                });
            });
        });
    }

    /** Previous video-note behaviour (thumbnail-only E2E, plaintext video) - used only when full E2E can't run. */
    private void sendVideoNoteThumbOnly(final VideoCompressor.Result vr, final Message pending,
                                        final String blurHash, final String inlineJpegB64) {
        final String partnerUid = delegate.getPartnerUid();
        pending.mediaKeyEnc = null;
        if (partnerUid != null && !partnerUid.isEmpty()) {
            try {
                final String tiny = com.callx.app.utils.VideoInlineThumb.buildTinyE2eJpegB64(vr.thumbFile);
                if (tiny == null) throw new IllegalStateException("no tiny poster");
                final String json = com.callx.app.utils.MediaE2ECrypto.buildKeyEnvelopeJsonInlineJpeg(
                        com.callx.app.utils.MediaE2ECrypto.generateKey(), blurHash, tiny);
                final String encEnv = com.callx.app.utils.E2EEncryptionManager.getInstance(activity).encrypt(json, partnerUid);
                if (encEnv == null || encEnv.length() > com.callx.app.utils.VideoInlineThumb.MAX_E2E_ENVELOPE_CHARS) {
                    throw new IllegalStateException("envelope too large/null");
                }
                pending.mediaKeyEnc = encEnv;
                pending.blurHash = null;
                pending.inlineThumbB64 = inlineJpegB64;
            } catch (Exception e) {
                android.util.Log.w("ChatMediaController", "Video note poster E2E failed, sending without poster: " + e.getMessage());
                pending.mediaKeyEnc = null;
                pending.blurHash = null;
                pending.inlineThumbB64 = null;
            }
        } else {
            pending.blurHash = blurHash;
            pending.inlineThumbB64 = inlineJpegB64;
        }
        reportUploadTotal(pending, vr.compressedBytes);
        VideoUploader.uploadWithoutThumb(activity, vr, new VideoUploader.UploadCallback() {
            @Override public void onProgress(int percent) {
                reportUploadProgress(pending, 50 + percent / 2, MediaUploadProgressTracker.STAGE_UPLOAD, percent);
            }
            @Override public void onSuccess(String thumbUrl, String videoUrl, int d, int w, int h) {
                applyVideoNoteUploadResult(pending, videoUrl, vr);
            }
            @Override public void onError(Exception e) {
                finishVideoUploadFailure(pending, e != null ? e.getMessage() : "Video upload failed");
            }
        });
    }

    private void applyVideoNoteUploadResult(Message pending, String videoUrl, VideoCompressor.Result vr) {
        pending.mediaUrl = videoUrl;
        if (pending.duration == null || pending.duration <= 0L) pending.duration = (long) vr.durationMs;
        if ((pending.mediaWidth == null || pending.mediaWidth <= 0) && vr.width > 0)    pending.mediaWidth  = vr.width;
        if ((pending.mediaHeight == null || pending.mediaHeight <= 0) && vr.height > 0) pending.mediaHeight = vr.height;
        finishVideoUploadSuccess(pending);
    }

    private void finishVideoUploadSuccess(Message pending) {
        String id = pending.messageId != null ? pending.messageId : pending.id;
        // PERF FIX: real end of this item's pipeline — free its queue slot here.
        getUploadQueue().markComplete(id);
        if (delegate.getPagingAdapter() != null) delegate.getPagingAdapter().onMediaUploadFinished(id);
        delegate.finalizeMediaMessage(pending, "\uD83C\uDFAC Video");
    }

    private void finishVideoUploadFailure(Message pending, String err) {
        String id = pending.messageId != null ? pending.messageId : pending.id;
        getUploadQueue().markComplete(id);
        if (delegate.getPagingAdapter() != null) delegate.getPagingAdapter().onMediaUploadFinished(id);
        com.callx.app.sync.MediaFailureReasons.set(id, com.callx.app.sync.MediaFailureReasons.classify(err));
        delegate.markMediaFailed(id);
        activity.runOnUiThread(() ->
                Toast.makeText(activity, err != null ? err : "Video upload failed",
                        Toast.LENGTH_LONG).show());
    }

    // ── Local-first multi-media send ──────────────────────────────────────────
    //
    // Feature 8 (group bubble): multiple items → ONE multi_media bubble shown
    // immediately with local thumbnails, then each item uploads in background
    // through the concurrency-limited queue (Feature 6).  Single-item picks
    // still use the original individual-bubble path for correct aspect-ratio
    // sizing.
    //
    // Feature 3 (HD toggle): isHD is now correctly threaded through to
    // ImageCompressor for every item in the batch.

    private void sendEachWithLocalBubble(List<Uri> uris, List<String> perItemCaptions,
                                         String caption, boolean isHD) {
        if (uris == null || uris.isEmpty()) return;
        if (!delegate.isOnline()) {
            for (int i = 0; i < uris.size(); i++) {
                Uri uri = uris.get(i);
                String mime = resolveMimeType(activity, uri);
                String type = classifyMediaType(mime);
                String name = ("file".equals(type) || "audio".equals(type))
                        ? FileUtils.fileName(activity, uri) : null;
                String captionForItem = (perItemCaptions != null && i < perItemCaptions.size())
                        ? perItemCaptions.get(i) : caption;
                uploadAndSend(uri, type, "video".equals(type) ? "video"
                                : ("image".equals(type) ? "image" : "raw"),
                        name, null, 0);
                if (captionForItem != null && !captionForItem.isEmpty()) {
                    // Caption persistence for the offline multi-pick follows
                    // the same durable row; the normal online multi-pick path
                    // retains its existing grouped caption behavior.
                }
            }
            // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
            return;
        }

        // Single-item path: keeps original individual-bubble behaviour so
        // the bubble sizes correctly from the real image dimensions.
        if (uris.size() == 1) {
            final Uri uri = uris.get(0);
            final String itemCaption = (perItemCaptions != null && !perItemCaptions.isEmpty()
                    && perItemCaptions.get(0) != null && !perItemCaptions.get(0).isEmpty())
                    ? perItemCaptions.get(0) : caption;
            String mime = resolveMimeType(activity, uri);
            String mimeType = classifyMediaType(mime);
            if ("video".equals(mimeType)) {
                final Message pending = delegate.buildOutgoing();
                pending.type = "video";
                pending.mediaLocalPath = uri.toString();
                if (itemCaption != null && !itemCaption.isEmpty()) {
                    pending.caption = itemCaption; pending.text = itemCaption;
                }
                sendVideoLocalFirst(uri, pending, false);
            } else {
                int[] bounds = decodeLocalImageBounds(uri);
                Message pending = delegate.buildOutgoing();
                pending.type = "image";
                pending.mediaLocalPath = uri.toString();
                pending.mediaWidth  = bounds[0] > 0 ? bounds[0] : null;
                pending.mediaHeight = bounds[1] > 0 ? bounds[1] : null;
                if (itemCaption != null && !itemCaption.isEmpty()) {
                    pending.caption = itemCaption; pending.text = itemCaption;
                }
                if (delegate.insertLocalPendingMedia(pending) != null)
                    startImageUpload(uri, pending, isHD);
            }
            delegate.clearReply();
            return;
        }

        // ── Multi-item path (Feature 8): ONE group bubble ─────────────────
        // Build placeholder mediaItems with local URIs as thumbs so the grid
        // renders instantly. Thumbnail extraction for video runs on a
        // background thread; we collect results then insert the bubble.
        sendMultipleAsGroupBubble(uris, perItemCaptions, caption, isHD);
    }

    /**
     * Feature 8 — multi-item → single multi_media group bubble.
     *
     * Flow:
     *  1. Background: extract video thumbnails for any video items (fast — first frame only).
     *  2. Main thread: build item maps with local paths as thumbs, insert ONE multi_media bubble.
     *  3. Per item: enqueue upload through the concurrency queue (Feature 6).
     *  4. As each upload finishes: update mediaItemsJson in Room with the real URL.
     *  5. When ALL items done: finalize the group message to Firebase.
     */
    private void sendMultipleAsGroupBubble(List<Uri> uris, List<String> perItemCaptions,
                                            String caption, boolean isHD) {
        final int total = uris.size();

        // Step 1: extract video thumbs in background (fast), then proceed on UI thread.
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            // Pre-compute per-item MIME and video thumbs off the main thread.
            final String[] mimeTypes = new String[total];
            final String[] localThumbPaths = new String[total]; // null if not video / extraction failed
            for (int i = 0; i < total; i++) {
                String rawMime = resolveMimeType(activity, uris.get(i));
                mimeTypes[i] = classifyMediaType(rawMime);
                if ("video".equals(mimeTypes[i])) {
                    localThumbPaths[i] = extractVideoThumb(uris.get(i));
                }
            }

            activity.runOnUiThread(() -> {
                // Step 2: build placeholder item list with local paths as thumbs.
                List<Map<String, Object>> items = new ArrayList<>(total);
                for (int i = 0; i < total; i++) {
                    Uri uri = uris.get(i);
                    String mt = mimeTypes[i];
                    String itemCap = (perItemCaptions != null && i < perItemCaptions.size()
                            && perItemCaptions.get(i) != null && !perItemCaptions.get(i).isEmpty())
                            ? perItemCaptions.get(i) : null;

                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("mediaType", mt);
                    item.put("url", "");        // filled once upload succeeds
                    item.put("localPath", uri.toString()); // retained for retry
                    item.put("uploading", true);

                    // Thumb shown immediately in the bubble grid:
                    // • video → extracted frame (file://...); fallback: no thumb
                    // • image → content:// URI — Glide loads it directly
                    if ("video".equals(mt) && localThumbPaths[i] != null) {
                        item.put("thumbUrl", "file://" + localThumbPaths[i]);
                    } else if (!"video".equals(mt)) {
                        item.put("thumbUrl", uri.toString());
                    }
                    if (itemCap != null) item.put("caption", itemCap);
                    items.add(item);
                }

                // Insert the ONE group bubble.
                Message groupMsg = delegate.buildOutgoing();
                groupMsg.type = "multi_media";
                groupMsg.status = "uploading";
                groupMsg.mediaItems = items;
                groupMsg.caption = caption;

                String groupId = delegate.insertLocalPendingMedia(groupMsg);
                if (groupId == null) {
                    Toast.makeText(activity, activity.getString(R.string.media_queue_failed_media),
                            Toast.LENGTH_SHORT).show();
                    return;
                }

                // Step 3 & 4: upload each item in parallel (queue handles the
                // concurrency limit); update the group bubble's mediaItemsJson as
                // each finishes. v603: the whole batch is tracked as a session so
                // a failed cell can be retried on its own (retryFailedGroupMedia)
                // and every cell reports its own spinner/progress/failed state.
                final GroupUploadSession session = new GroupUploadSession(
                        groupId, groupMsg, items, new AtomicInteger(0), total, caption);
                groupSessions.put(groupId, session);
                if (delegate.getPagingAdapter() != null) {
                    for (int idx = 0; idx < total; idx++) {
                        delegate.getPagingAdapter().onGroupItemUploadState(
                                groupId, idx, total, GROUP_CELL_UPLOADING);
                    }
                }
                for (int idx = 0; idx < total; idx++) {
                    enqueueGroupItemUpload(session, idx, uris.get(idx), mimeTypes[idx], isHD);
                }
            });
        });

        delegate.clearReply();
    }

    // ── v603: sent media-group upload session (per-cell progress / failed / retry) ──
    // Same ints as MessagePagingAdapter's per-cell upload states.
    private static final int GROUP_CELL_DONE = 0;
    private static final int GROUP_CELL_UPLOADING = 1;
    private static final int GROUP_CELL_FAILED = 2;

    /** One multi-item send. Lives from the first enqueue until the group is finalized to Firebase
     *  (kept while items are failed so those cells can be retried without a second bubble). */
    private static final class GroupUploadSession {
        final String groupId;
        final Message msg;
        final List<Map<String, Object>> items;
        final AtomicInteger done;
        final int total;
        final String caption;
        GroupUploadSession(String groupId, Message msg, List<Map<String, Object>> items,
                           AtomicInteger done, int total, String caption) {
            this.groupId = groupId; this.msg = msg; this.items = items;
            this.done = done; this.total = total; this.caption = caption;
        }
    }

    private final Map<String, GroupUploadSession> groupSessions = new ConcurrentHashMap<>();

    private void reportGroupItemProgress(GroupUploadSession s, int idx, int percent) {
        if (delegate.getPagingAdapter() == null) return;
        delegate.getPagingAdapter().onGroupItemUploadProgress(
                s.groupId, idx, Math.max(0, Math.min(100, percent)));
    }

    /** Queues ONE cell's compress+upload chain (image or video). Used by the first send and by retry. */
    private void enqueueGroupItemUpload(final GroupUploadSession session, final int itemIdx,
                                        final Uri uri, final String mt, final boolean hd) {
        final String groupId = session.groupId;
        // Per-item virtual ID for cancel support (Feature 5)
        final String perItemId = groupId + "_" + itemIdx;
        final List<Map<String, Object>> liveItems = session.items;

        if ("video".equals(mt)) {
            // Video upload through the queue
            getUploadQueue().enqueue(perItemId, cancelledIds, () -> {
                if (cancelledIds.contains(perItemId) || cancelledIds.contains(groupId)) {
                    getUploadQueue().markComplete(perItemId);
                    return;
                }

                // Must compress + upload on a background thread (queue
                // thread), but VideoCompressor / VideoUploader expect to be
                // called from the main thread (they post their callbacks to
                // MAIN).  Jump back to UI to kick them off.
                activity.runOnUiThread(() -> {
                    VideoQualityPreferences.Quality qual = isBakedOverlayVideo(uri)
                            ? VideoQualityPreferences.Quality.ORIGINAL
                            : VideoQualityPreferences.Quality.STANDARD;
                    VideoCompressor.compress(activity, uri, qual,
                            new VideoCompressor.Callback() {
                        @Override public void onProgress(int p) {
                            // Compression = first half of the cell's progress arc (0–50 %)
                            reportGroupItemProgress(session, itemIdx, p / 2);
                        }
                        @Override public void onSuccess(VideoCompressor.Result vr) {
                            VideoUploader.upload(activity, vr,
                                    new VideoUploader.UploadCallback() {
                                @Override public void onProgress(int p) {
                                    // Upload = second half (50–100 %)
                                    reportGroupItemProgress(session, itemIdx, 50 + p / 2);
                                }
                                @Override public void onSuccess(String thumbUrl,
                                        String videoUrl, int durMs, int w, int h) {
                                    if (cancelledIds.contains(groupId)) return;
                                    liveItems.get(itemIdx).put("url", videoUrl);
                                    if (thumbUrl != null && !thumbUrl.isEmpty())
                                        liveItems.get(itemIdx).put("thumbUrl", thumbUrl);
                                    if (durMs > 0) liveItems.get(itemIdx).put(
                                            "duration", formatDuration(durMs));
                                    if (w > 0) liveItems.get(itemIdx).put("width", w);
                                    if (h > 0) liveItems.get(itemIdx).put("height", h);
                                    onGroupItemUploaded(session, itemIdx);
                                }
                                @Override public void onError(Exception e) {
                                    onGroupItemFailed(session, itemIdx);
                                }
                            });
                        }
                        @Override public void onError(Exception e) {
                            // Try raw upload as fallback
                            CloudinaryUploader.upload(activity, uri,
                                    "callx/video", "video",
                                    new CloudinaryUploader.UploadCallback() {
                                @Override public void onProgress(int p) {
                                    reportGroupItemProgress(session, itemIdx, p);
                                }
                                @Override public void onSuccess(
                                        CloudinaryUploader.Result r) {
                                    if (cancelledIds.contains(groupId)) return;
                                    liveItems.get(itemIdx).put("url", r.secureUrl);
                                    onGroupItemUploaded(session, itemIdx);
                                }
                                @Override public void onError(String err) {
                                    onGroupItemFailed(session, itemIdx);
                                }
                            });
                        }
                    });
                });
            });
        } else {
            // Image upload through the queue
            getUploadQueue().enqueue(perItemId, cancelledIds, () -> {
                if (cancelledIds.contains(perItemId) || cancelledIds.contains(groupId)) {
                    getUploadQueue().markComplete(perItemId);
                    return;
                }
                activity.runOnUiThread(() -> {
                    ImageCompressor.compress(activity, uri, hd,
                            new ImageCompressor.Callback() {
                        @Override public void onSuccess(ImageCompressor.Result res) {
                            Uri fullUri  = Uri.fromFile(res.fullFile);
                            Uri thumbUri = Uri.fromFile(res.thumbFile);
                            CloudinaryUploader.upload(activity, thumbUri,
                                    "callx/thumb", "image",
                                    new CloudinaryUploader.UploadCallback() {
                                @Override public void onProgress(int p) {}
                                @Override public void onSuccess(
                                        CloudinaryUploader.Result tr) {
                                    CloudinaryUploader.upload(activity, fullUri,
                                            "callx/image", "image",
                                            new CloudinaryUploader.UploadCallback() {
                                        @Override public void onProgress(int p) {
                                            reportGroupItemProgress(session, itemIdx, p);
                                        }
                                        @Override public void onSuccess(
                                                CloudinaryUploader.Result fr) {
                                            res.thumbFile.delete();
                                            if (cancelledIds.contains(groupId)) { res.fullFile.delete(); return; }
                                            liveItems.get(itemIdx).put("url", fr.secureUrl);
                                            liveItems.get(itemIdx).put("thumbUrl",
                                                    tr.secureUrl);
                                            if (res.fullWidth > 0) {
                                                liveItems.get(itemIdx).put(
                                                        "width", res.fullWidth);
                                                liveItems.get(itemIdx).put(
                                                        "height", res.fullHeight);
                                            }
                                            // v1321: keep the compressed copy as the local cache file of the uploaded url
                                            // (sent cell loads it like a downloaded one), THEN flip the cell to "done".
                                            seedSentAlbumCell(fr.secureUrl, res.fullFile,
                                                    () -> onGroupItemUploaded(session, itemIdx));
                                        }
                                        @Override public void onError(String err) {
                                            res.thumbFile.delete(); res.fullFile.delete();
                                            onGroupItemFailed(session, itemIdx);
                                        }
                                    });
                                }
                                @Override public void onError(String err) {
                                    // Thumb failed → upload full without thumb
                                    CloudinaryUploader.upload(activity, fullUri,
                                            "callx/image", "image",
                                            new CloudinaryUploader.UploadCallback() {
                                        @Override public void onProgress(int p) {
                                            reportGroupItemProgress(session, itemIdx, p);
                                        }
                                        @Override public void onSuccess(
                                                CloudinaryUploader.Result fr) {
                                            res.thumbFile.delete();
                                            if (cancelledIds.contains(groupId)) { res.fullFile.delete(); return; }
                                            liveItems.get(itemIdx).put("url", fr.secureUrl);
                                            seedSentAlbumCell(fr.secureUrl, res.fullFile,
                                                    () -> onGroupItemUploaded(session, itemIdx));
                                        }
                                        @Override public void onError(String err2) {
                                            res.thumbFile.delete(); res.fullFile.delete();
                                            onGroupItemFailed(session, itemIdx);
                                        }
                                    });
                                }
                            });
                        }
                        @Override public void onError(Exception e) {
                            // Compression failed → upload original
                            CloudinaryUploader.upload(activity, uri,
                                    "callx/image", "image",
                                    new CloudinaryUploader.UploadCallback() {
                                @Override public void onProgress(int p) {
                                    reportGroupItemProgress(session, itemIdx, p);
                                }
                                @Override public void onSuccess(
                                        CloudinaryUploader.Result r) {
                                    if (cancelledIds.contains(groupId)) return;
                                    liveItems.get(itemIdx).put("url", r.secureUrl);
                                    onGroupItemUploaded(session, itemIdx);
                                }
                                @Override public void onError(String err) {
                                    onGroupItemFailed(session, itemIdx);
                                }
                            });
                        }
                    });
                });
            });
        }
    }

    /**
     * v1321: after an album image uploaded, keep its compressed file as the MediaCache entry of the uploaded url
     * (same seeding single images / voice / video already do), delete the temp file once copied, then run
     * {@code then} on the main thread. The sent cell then loads via getCachedFileFast(url) like a downloaded one:
     * no content:// permission risk, no network, small decode. Any failure just runs {@code then} (remote thumb fallback).
     */
    private void seedSentAlbumCell(String url, java.io.File f, Runnable then) {
        if (f == null) { then.run(); return; }
        if (url == null || url.isEmpty() || !f.exists()) { f.delete(); then.run(); return; }
        com.callx.app.utils.MediaCache.put(activity, url, Uri.fromFile(f),
                () -> { f.delete(); activity.runOnUiThread(then); });
    }

    /** Persists the session's current per-item map (url / uploading / failed flags) to Room. */
    private void persistGroupItems(GroupUploadSession s) {
        final String json = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(s.items);
        final String groupId = s.groupId;
        com.callx.app.utils.AppBgExecutor.execute(() ->
                AppDatabase.getInstance(activity).messageDao()
                        .updateMediaItemsJson(groupId, json));
    }

    /** Called on the main thread each time one item in a group-bubble batch
     *  finishes uploading. Updates Room so the bubble refreshes its grid, and
     *  finalizes the whole message to Firebase once every item is done. */
    private void onGroupItemUploaded(GroupUploadSession s, int itemIdx) {
        // PERF FIX: this item's own compress+upload chain is truly done now —
        // free its slot in uploadQueue immediately rather than waiting for
        // the rest of the group (each grid item is queued individually).
        getUploadQueue().markComplete(s.groupId + "_" + itemIdx);
        Map<String, Object> item = s.items.get(itemIdx);
        item.remove("uploading");
        item.remove("failed");
        // Persist latest mediaItemsJson so the bubble shows the real URL for
        // this cell while the remaining items are still in progress.
        persistGroupItems(s);
        if (delegate.getPagingAdapter() != null) {
            delegate.getPagingAdapter().onGroupItemUploadState(
                    s.groupId, itemIdx, s.total, GROUP_CELL_DONE);
        }
        if (s.done.incrementAndGet() >= s.total) finishGroupSession(s);
    }

    /** Called when one item in a group-bubble batch fails. The cell flips to the retry state
     *  immediately; once every item has reported, the group is either finalized (nothing failed) or
     *  held as "failed" so the failed cells can be retried (v603: a partly-failed group is no longer
     *  pushed to the receiver with empty cells). */
    private void onGroupItemFailed(GroupUploadSession s, int itemIdx) {
        getUploadQueue().markComplete(s.groupId + "_" + itemIdx);
        Map<String, Object> item = s.items.get(itemIdx);
        item.remove("uploading");
        item.put("failed", true);
        persistGroupItems(s);
        if (delegate.getPagingAdapter() != null) {
            delegate.getPagingAdapter().onGroupItemUploadState(
                    s.groupId, itemIdx, s.total, GROUP_CELL_FAILED);
        }
        if (s.done.incrementAndGet() >= s.total) finishGroupSession(s);
    }

    /** All items have reported (uploaded or failed): finalize to Firebase, or hold the group as failed. */
    private void finishGroupSession(GroupUploadSession s) {
        int failedCount = 0;
        for (Map<String, Object> item : s.items) {
            Object url = item.get("url");
            if (!(url instanceof String) || ((String) url).isEmpty()) failedCount++;
        }
        if (failedCount == 0) {
            s.msg.mediaItems = s.items;
            s.msg.caption = s.caption;
            groupSessions.remove(s.groupId);
            if (delegate.getPagingAdapter() != null) {
                delegate.getPagingAdapter().onMediaUploadFinished(s.groupId);
                delegate.getPagingAdapter().onGroupUploadFinished(s.groupId);
            }
            delegate.finalizeMediaMessage(s.msg, "\uD83D\uDCF7 " + s.total + " photos/videos");
        } else {
            // Keep the session: the failed cells retry through it.
            if (delegate.getPagingAdapter() != null)
                delegate.getPagingAdapter().onMediaUploadFinished(s.groupId);
            delegate.markMediaFailed(s.groupId);
            final int n = failedCount;
            activity.runOnUiThread(() ->
                    Toast.makeText(activity,
                            n == 1 ? "1 item failed to upload — tap it to retry"
                                   : n + " items failed to upload — tap one to retry",
                            Toast.LENGTH_LONG).show());
        }
    }

    /**
     * v603: retries the failed cells of a sent media group (tap on a failed cell, or the ⚠ tick).
     * Re-queues ONLY the failed items through the same session, so the bubble stays the same row and
     * finalizes once every cell is uploaded.
     *
     * @return true if the message was handled here (retried, offline toast, or nothing retryable);
     *         false if every item already has a URL — i.e. the upload was fine and only the Firebase
     *         push failed — so the caller should use its normal resend path instead.
     */
    public boolean retryFailedGroupMedia(Message m) {
        if (m == null || m.id == null || !"multi_media".equals(m.type)
                || m.mediaItems == null || m.mediaItems.isEmpty()) return false;
        final String groupId = m.id;
        GroupUploadSession session = groupSessions.get(groupId);
        final boolean rebuilt = session == null;
        final List<Map<String, Object>> items;
        if (rebuilt) {
            // No live session (app was restarted since the send): work on a copy of the stored items.
            items = new ArrayList<>(m.mediaItems.size());
            for (Map<String, Object> it : m.mediaItems) items.add(new LinkedHashMap<>(it));
        } else {
            items = session.items;
        }
        final int total = items.size();

        // Which cells need a new upload. With a live session only cells flagged failed (the others are
        // still in flight or done); without one, every cell that never got a URL.
        List<Integer> targets = new ArrayList<>();
        boolean anyMissingUrl = false;
        for (int i = 0; i < total; i++) {
            Map<String, Object> it = items.get(i);
            Object url = it.get("url");
            boolean hasUrl = url instanceof String && !((String) url).isEmpty();
            if (hasUrl) continue;
            anyMissingUrl = true;
            boolean flaggedFailed = Boolean.TRUE.equals(it.get("failed"));
            if (rebuilt || flaggedFailed) targets.add(i);
        }
        if (!anyMissingUrl) return false;   // all uploaded — only the push failed
        if (targets.isEmpty()) return true; // the rest are still uploading

        if (!delegate.isOnline()) {
            Toast.makeText(activity, "No connection — try again once you're online",
                    Toast.LENGTH_SHORT).show();
            return true;
        }

        // Drop targets whose original file reference is gone.
        List<Integer> retryable = new ArrayList<>();
        for (int idx : targets) {
            Object lp = items.get(idx).get("localPath");
            if (lp instanceof String && !((String) lp).isEmpty()) retryable.add(idx);
        }
        if (retryable.isEmpty()) {
            Toast.makeText(activity, "Original file not found — cannot retry",
                    Toast.LENGTH_SHORT).show();
            return true;
        }

        if (rebuilt) {
            // Everything that is not being re-queued counts as already reported.
            session = new GroupUploadSession(groupId, m, items,
                    new AtomicInteger(total - retryable.size()), total, m.caption);
            groupSessions.put(groupId, session);
        } else {
            // These cells were counted when they failed; they report again when they finish.
            for (int ignored : retryable) session.done.decrementAndGet();
        }

        cancelledIds.remove(groupId);
        m.status = "uploading";
        com.callx.app.utils.AppBgExecutor.execute(() ->
                AppDatabase.getInstance(activity).messageDao().updateStatus(groupId, "uploading"));

        for (int idx : retryable) {
            Map<String, Object> it = items.get(idx);
            it.remove("failed");
            it.put("uploading", true);
            cancelledIds.remove(groupId + "_" + idx);
        }
        persistGroupItems(session);

        final GroupUploadSession live = session;
        for (int idx : retryable) {
            if (delegate.getPagingAdapter() != null) {
                delegate.getPagingAdapter().onGroupItemUploadState(
                        groupId, idx, total, GROUP_CELL_UPLOADING);
            }
            Map<String, Object> it = items.get(idx);
            Object mtObj = it.get("mediaType");
            String mt = mtObj instanceof String ? (String) mtObj : "image";
            enqueueGroupItemUpload(live, idx,
                    Uri.parse((String) it.get("localPath")), mt, false /* standard quality on retry */);
        }
        return true;
    }

    /**
     * Tap-to-retry entry point — called from ChatActivity's ActionListener#onRetry
     * override when the failed message is a local-first media upload
     * (mediaLocalPath set, mediaUrl still empty).
     *
     * Feature 1 (retry on failure): extended to handle BOTH image and video
     * types — previously only images were retried; video failures were stuck.
     * Re-runs the SAME compress/upload pipeline against the same row instead
     * of inserting a new bubble.
     */
    public void retryFailedMediaUpload(Message m) {
        if (m == null || m.id == null) return;
        if (!delegate.isOnline()) {
            Toast.makeText(activity, "No connection — try again once you're online",
                    Toast.LENGTH_SHORT).show();
            return;
        }

        // Remove from the cancelled-IDs set in case the user cancelled and
        // now wants to retry.
        cancelledIds.remove(m.id);

        m.status = "uploading";
        com.callx.app.utils.AppBgExecutor.execute(() ->
                AppDatabase.getInstance(activity).messageDao().updateStatus(m.id, "uploading"));

        // Flip the bubble back to the spinner immediately.
        if (delegate.getPagingAdapter() != null) {
            delegate.getPagingAdapter().onMediaUploadProgress(m.id, -1);
        }

        // ── Dispatch to correct pipeline based on message type ──────────────
        if ("video".equals(m.type)) {
            // Feature 1: video retry was missing — added here.
            if (m.mediaLocalPath == null || m.mediaLocalPath.isEmpty()) {
                delegate.markMediaFailed(m.id);
                Toast.makeText(activity, "Original file not found — cannot retry",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            Uri videoUri = Uri.parse(m.mediaLocalPath);
            // Re-extract thumbnail in case it was a local file:// path that
            // got cleared, then re-run the full video upload pipeline.
            startVideoUploadLocalFirst(videoUri, m);
        } else if ("audio".equals(m.type)) {
            // v1247: voice note / picked audio - same prepare+upload pipeline against the same row.
            if (m.mediaLocalPath == null || m.mediaLocalPath.isEmpty()) {
                delegate.markMediaFailed(m.id);
                Toast.makeText(activity, "Original file not found \u2014 cannot retry",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            startAudioUpload(Uri.parse(m.mediaLocalPath), m);
        } else if ("file".equals(m.type)) {
            if (m.mediaLocalPath == null || m.mediaLocalPath.isEmpty()) {
                delegate.markMediaFailed(m.id);
                Toast.makeText(activity, "Original file not found \u2014 cannot retry",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            startFileUpload(Uri.parse(m.mediaLocalPath), m);
        } else {
            // Image (or unknown type) — original behaviour.
            if (m.mediaLocalPath == null || m.mediaLocalPath.isEmpty()) {
                delegate.markMediaFailed(m.id);
                Toast.makeText(activity, "Original file not found — cannot retry",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            startImageUpload(Uri.parse(m.mediaLocalPath), m, false /* standard quality on retry */);
        }
    }

    // ── v1247: local-first voice / audio send ───────────────────────────────
    //
    // Before: a voice note had NO bubble until read + AES-encrypt + SHA-256 + ratchet-encrypt (all on the MAIN thread)
    // and the whole Cloudinary upload were done; the sender only saw one global progress bar.
    // Now (same shape as image/video): the bubble is inserted from the local file immediately (clock tick, tappable -
    // plays the local clip), the heavy prepare step runs on ONE background thread (so notes keep tap order), the upload
    // runs on the shared uploader pool, and the SAME row is finalized in place when the URL is known. Failure flips
    // the row to "failed" -> tap = retry (ChatActivity#onRetry -> retryFailedMediaUpload), X = cancel.

    private static final long AUDIO_MAX_BYTES = 25L * 1024 * 1024;   // matches the old doUpload() limit + Firebase rules (26 MB)

    /** Lazy single-thread executor: created on the first voice send only, never at chat open. */
    private static final class VoicePrep {
        static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "voice-prep");
            t.setDaemon(true);
            return t;
        });
    }

    /** Entry for a freshly RECORDED voice note. {@code wave} = VoiceWave string (nullable), {@code durationMs} 0 = unknown. */
    private void sendVoiceLocalFirst(Uri uri, String wave, long durationMs) {
        sendAudioLocalFirst(uri, wave, durationMs, "raw", null);
    }

    private void sendAudioLocalFirst(Uri uri, String wave, long durationMs, String resourceType, String fileName) {
        final Message pending = delegate.buildOutgoing();
        pending.type              = "audio";
        pending.mediaLocalPath    = uri.toString();
        pending.mediaResourceType = resourceType != null ? resourceType : "raw";
        // v1251: a picked audio file (no recorded waveform) is stored with its real name from the very first insert, so
        // the sender's local bubble is already the music style (no voice->music flip when the upload finalizes).
        pending.fileName          = (fileName == null && wave == null) ? FileUtils.fileName(activity, uri) : fileName;
        if (wave != null) pending.wave = wave;
        if (durationMs > 0) pending.duration = durationMs;

        String id = delegate.insertLocalPendingMedia(pending);
        if (id == null) {
            Toast.makeText(activity, "Couldn't send voice message", Toast.LENGTH_SHORT).show();
            return;
        }
        delegate.clearReply();
        if (!delegate.isOnline()) {
            queueOfflineAudio(pending);   // E2E-prepare (tap order) -> outbox worker owns the upload; clock tick + banner show the state
            return;
        }
        startAudioUpload(uri, pending);
    }

    /**
     * Encrypt (E2E, when there is a session) + upload + finalize the SAME row. Safe to call again for a retry.
     * v1248: encryption is single-pass (ciphertext + SHA-256 together, see OutboxAudioE2E) into a DURABLE file, and a
     * real encrypt failure no longer silently degrades to a plaintext upload (only "no E2E session yet" does, like text).
     */
    private void startAudioUpload(final Uri uri, final Message pending) {
        final String msgId = pending.messageId != null ? pending.messageId : pending.id;
        if (msgId == null) return;
        final String partnerUid = delegate.getPartnerUid();       // read on main
        final String resource = pending.mediaResourceType != null && !pending.mediaResourceType.isEmpty()
                ? pending.mediaResourceType : "raw";
        // The outbox worker must not upload this same file in parallel (retry after an offline-queued attempt).
        com.callx.app.sync.OfflineOutbox.markForegroundUpload(msgId);
        // v1249: sign request runs in parallel with the encrypt below (no-op when recording already prefetched it).
        CloudinaryUploader.prefetchSign("callx/audio", resource);
        VoicePrep.EXEC.execute(() -> {
            if (cancelledIds.contains(msgId)) { com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId); return; }
            final long size = FileUtils.fileSize(activity, uri);
            if (size > AUDIO_MAX_BYTES) {
                com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
                activity.runOnUiThread(() -> {
                    Toast.makeText(activity, "Audio too large \u2014 max 25 MB allowed", Toast.LENGTH_LONG).show();
                    delegate.markMediaFailed(msgId);
                });
                return;
            }
            if (size > 0) pending.fileSize = size;
            if (pending.wave == null && (pending.duration == null || pending.duration <= 0)) {
                // v1257 PERF: probe in PARALLEL (it used to delay encrypt + upload start by tens of ms); the upload takes
                // far longer, so the value is in place long before finalizeMediaMessage() reads it.
                com.callx.app.utils.AppBgExecutor.execute(() -> {
                    final long probed = probeAudioDurationMs(uri);   // v1252: tile always shows the total
                    if (probed > 0 && (pending.duration == null || pending.duration <= 0)) pending.duration = probed;
                });
            }
            // Original filename (vm_*.m4a or the picked file's name) BEFORE uploadUri may become the "*.enc" file,
            // so CloudinaryUploader still uploads under a real extension (see CloudinaryUploader#upload fileNameHint).
            final String nameHint = audioNameHint(uri, pending.fileName);

            Uri uploadUri = uri;
            java.io.File encFile = null;
            String keyEnc = null;
            if (partnerUid != null && !partnerUid.isEmpty()) {
                try {
                    com.callx.app.sync.OutboxAudioE2E.Prepared prep =
                            com.callx.app.sync.OutboxAudioE2E.prepare(activity, msgId, uri, partnerUid);
                    encFile = prep.encFile;
                    keyEnc = prep.keyEnc;
                    uploadUri = Uri.fromFile(prep.encFile);
                } catch (com.callx.app.sync.OutboxAudioE2E.NoSessionException noSession) {
                    android.util.Log.w("ChatMediaController",
                            "Audio E2E: no session yet, uploading plaintext (same as text): " + noSession.getMessage());
                } catch (Exception e) {
                    // Real crypto / IO failure: never leak the clip in the clear - fail the row, tap = retry.
                    android.util.Log.w("ChatMediaController", "Audio E2E encrypt failed: " + e.getMessage());
                    com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
                    activity.runOnUiThread(() -> {
                        Toast.makeText(activity, "Couldn't encrypt voice message \u2014 tap to retry", Toast.LENGTH_LONG).show();
                        delegate.markMediaFailed(msgId);
                    });
                    return;
                }
            }
            if (cancelledIds.contains(msgId)) {
                com.callx.app.sync.OutboxAudioE2E.delete(activity, msgId);
                com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
                return;
            }

            final String finalKeyEnc = keyEnc;
            final Uri finalUploadUri = uploadUri;
            final boolean encrypted = encFile != null;
            // CloudinaryUploader returns its callbacks on the main thread.
            CloudinaryUploader.upload(activity, finalUploadUri, "callx/audio", resource, nameHint,
                    false, encrypted /* ciphertext never dedups: no hash, cached signature */,
                    new CloudinaryUploader.UploadCallback() {
                        @Override public void onProgress(int percent) {
                            reportUploadProgress(pending, percent);
                        }
                        @Override public void onSuccess(CloudinaryUploader.Result r) {
                            if (encrypted) com.callx.app.sync.OutboxAudioE2E.delete(activity, msgId);
                            com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
                            if (delegate.getPagingAdapter() != null) delegate.getPagingAdapter().onMediaUploadFinished(msgId);
                            if (cancelledIds.contains(msgId)) return;   // cancelled while uploading: row already "failed", do not send
                            pending.mediaUrl    = r.secureUrl;
                            if (r.bytes != null) pending.fileSize = r.bytes;
                            else if (size > 0) pending.fileSize = size;
                            if (r.durationMs != null) pending.duration = r.durationMs;
                            pending.mediaKeyEnc = finalKeyEnc;
                            // This foreground upload now owns the send: drop any stale offline-outbox upload row for it.
                            com.callx.app.utils.AppBgExecutor.execute(() ->
                                    AppDatabase.getInstance(activity).outboxOperationDao()
                                            .deleteForMessage(msgId, com.callx.app.sync.OfflineOutbox.OP_MEDIA_UPLOAD));
                            // Seed the media cache with OUR plaintext so the sent bubble self-plays at once (the adapter never
                            // derives the E2E key for our own outgoing messages - see MessagePagingAdapter#toggleAudio).
                            com.callx.app.utils.MediaCache.put(activity, r.secureUrl, uri);
                            delegate.finalizeMediaMessage(pending, mediaPreview("audio", pending.fileName));
                        }
                        @Override public void onError(String err) {
                            if (encrypted) com.callx.app.sync.OutboxAudioE2E.delete(activity, msgId);
                            com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(msgId);
                            if (delegate.getPagingAdapter() != null) delegate.getPagingAdapter().onMediaUploadFinished(msgId);
                            if (cancelledIds.contains(msgId)) return;
                            Toast.makeText(activity, err != null ? err : "Upload failed", Toast.LENGTH_LONG).show();
                            delegate.markMediaFailed(msgId);   // tap-to-retry on the bubble
                        }
                    });
        });
    }

    /** v1252: duration of a local audio file in ms (0 = unknown). Call off the main thread. */
    private long probeAudioDurationMs(Uri uri) {
        final android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(activity, uri);
            final String d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d != null ? Long.parseLong(d) : 0L;
        } catch (Throwable t) {
            return 0L;
        } finally {
            try { r.release(); } catch (Throwable ignored) { }
        }
    }

    /** Real file name with extension for the uploader hint: the picked/recorded file's own name, else the row's name, else m4a. */
    private String audioNameHint(Uri uri, String rowFileName) {
        String n = FileUtils.fileName(activity, uri);
        if (n != null && n.lastIndexOf('.') > 0) return n;
        if (rowFileName != null && rowFileName.lastIndexOf('.') > 0) return rowFileName;
        return "voice.m4a";
    }

    /**
     * v1248: OFFLINE voice / audio. Runs the same single-pass E2E prepare as the online path, at TAP time and in tap
     * order on the voice-prep thread (ratchet counters follow message order, like offline text), then persists
     * {@code mediaKeyEnc} on the row and hands the durable .enc file to the outbox. Without this the worker uploaded the
     * clip as plaintext.
     */
    private void queueOfflineAudio(final Message pending) {
        if (pending == null || pending.id == null) return;
        final String msgId = pending.id;
        final String partnerUid = delegate.getPartnerUid();           // read on main
        final String chatId = delegate.getChatId();
        final Uri uri = Uri.parse(pending.mediaLocalPath);
        VoicePrep.EXEC.execute(() -> {
            if (cancelledIds.contains(msgId)) return;
            final String nameHint = audioNameHint(uri, pending.fileName);
            if (pending.fileName == null || pending.fileName.lastIndexOf('.') <= 0) pending.fileName = nameHint;
            if (pending.wave == null && (pending.duration == null || pending.duration <= 0)) {
                final long probed = probeAudioDurationMs(uri);   // v1252
                if (probed > 0) pending.duration = probed;
            }
            if (partnerUid != null && !partnerUid.isEmpty()) {
                try {
                    com.callx.app.sync.OutboxAudioE2E.Prepared prep =
                            com.callx.app.sync.OutboxAudioE2E.prepare(activity, msgId, uri, partnerUid);
                    pending.mediaKeyEnc = prep.keyEnc;
                } catch (com.callx.app.sync.OutboxAudioE2E.NoSessionException noSession) {
                    android.util.Log.w("ChatMediaController",
                            "Offline audio E2E: no session yet, queued as plaintext (same as text): " + noSession.getMessage());
                } catch (Exception e) {
                    android.util.Log.w("ChatMediaController", "Offline audio E2E prepare failed: " + e.getMessage());
                    activity.runOnUiThread(() -> {
                        Toast.makeText(activity, "Couldn't encrypt voice message \u2014 tap to retry", Toast.LENGTH_LONG).show();
                        delegate.markMediaFailed(msgId);
                    });
                    return;
                }
            }
            if (cancelledIds.contains(msgId)) {
                com.callx.app.sync.OutboxAudioE2E.delete(activity, msgId);
                return;
            }
            // REPLACE-by-id with the key on it. A partial UPDATE could run before insertLocalPendingMedia's async
            // insert has landed and silently hit zero rows.
            com.callx.app.db.entity.MessageEntity entity =
                    com.callx.app.utils.MessageEntityMapper.fromModel(pending, chatId);
            entity.status = "uploading";
            entity.mediaLocalPath = pending.mediaLocalPath;
            AppDatabase.getInstance(activity).messageDao().insertMessage(entity);
            com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(activity, entity);
        });
    }

    private void doUpload(Uri uri, String msgType, String resourceType, String fileName) {
        ActivityChatBinding binding = delegate.getBinding();
        long size = FileUtils.fileSize(activity, uri);

        long limitBytes;
        String limitLabel;
        switch (msgType) {
            case "image": limitBytes = 10L  * 1024 * 1024; limitLabel = "10 MB";  break;
            case "video": limitBytes = 100L * 1024 * 1024; limitLabel = "100 MB"; break;
            case "audio": limitBytes = 25L  * 1024 * 1024; limitLabel = "25 MB";  break;
            default:      limitBytes = 50L  * 1024 * 1024; limitLabel = "50 MB";  break;
        }
        if (size > limitBytes) {
            String typeName;
            switch (msgType) {
                case "image": typeName = "Image"; break;
                case "video": typeName = "Video"; break;
                case "audio": typeName = "Audio"; break;
                default:      typeName = "File";  break;
            }
            Toast.makeText(activity,
                    typeName + " too large — max " + limitLabel + " allowed",
                    Toast.LENGTH_LONG).show();
            binding.uploadProgress.setVisibility(View.GONE);
            return;
        }

        // ── Media E2E (audio) ────────────────────────────────────────────
        // Only "audio" (voice notes + picked audio files) goes through
        // this — "file"/other types sharing this same doUpload() method
        // stay untouched. Encrypts the WHOLE audio file (unlike video,
        // audio doesn't need Cloudinary-side transcoding/adaptive quality,
        // so full E2E is straightforward here — same approach as images).
        // Falls back to plaintext upload if there's no E2E session yet.
        Uri uploadUri = uri;
        java.io.File encAudioFile = null;
        String mediaKeyEncForAudio = null;
        // Original filename (e.g. "vm_172....m4a" from VoiceRecorder, or
        // whatever extension a picked audio file has) — captured BEFORE
        // uploadUri potentially gets swapped to the encrypted "*.enc" temp
        // file below, so CloudinaryUploader still knows the real extension
        // to upload under instead of falling back to the blocked "bin" one.
        // See CloudinaryUploader#upload's fileNameHint fix for the why.
        String audioFileNameHint = FileUtils.fileName(activity, uri);
        if ("audio".equals(msgType)) {
            String partnerUid = delegate.getPartnerUid();
            if (partnerUid != null && !partnerUid.isEmpty()) {
                try {
                    // Same WhatsApp-parity design as the image/video-thumb paths:
                    // random master key → HKDF-derive the full-purpose subkey
                    // (audio has no separate thumbnail) → SHA-256 digest of the
                    // ciphertext for a receiver-side file-hash check.
                    byte[] masterKey = com.callx.app.utils.MediaE2ECrypto.generateKey();
                    byte[] subKey = com.callx.app.utils.MediaE2ECrypto
                            .deriveKey(masterKey, com.callx.app.utils.MediaE2ECrypto.PURPOSE_FULL);
                    java.io.File tmp = new java.io.File(activity.getCacheDir(),
                            "e2e_audio_" + System.currentTimeMillis() + ".enc");
                    try (java.io.InputStream in = activity.getContentResolver().openInputStream(uri);
                         java.io.OutputStream out = new java.io.FileOutputStream(tmp)) {
                        if (in == null) throw new java.io.IOException("Can't open audio for encryption");
                        com.callx.app.utils.MediaE2ECrypto.encryptStream(in, out, subKey);
                    }
                    byte[] fullDigest = com.callx.app.utils.MediaE2ECrypto.sha256File(tmp);
                    String envelopeJson = com.callx.app.utils.MediaE2ECrypto
                            .buildKeyEnvelopeJson(masterKey, null, fullDigest, null);
                    mediaKeyEncForAudio = com.callx.app.utils.E2EEncryptionManager
                            .getInstance(activity).encrypt(envelopeJson, partnerUid);
                    encAudioFile = tmp;
                    uploadUri = Uri.fromFile(tmp);
                } catch (Exception e) {
                    android.util.Log.w("ChatMediaController",
                            "Audio E2E encrypt failed, uploading plaintext: " + e.getMessage());
                    if (encAudioFile != null) encAudioFile.delete();
                    encAudioFile = null;
                    uploadUri = uri;
                    mediaKeyEncForAudio = null;
                }
            }
        }
        final java.io.File finalEncAudioFile = encAudioFile;
        final String finalMediaKeyEnc = mediaKeyEncForAudio;
        // Only pass the hint for "audio" — other msgTypes ("file", etc.)
        // sharing this doUpload() keep their existing, already-correct
        // filename/resourceType handling untouched.
        final String fileNameHint = "audio".equals(msgType) ? audioFileNameHint : null;

        CloudinaryUploader.upload(activity, uploadUri, "callx/" + msgType, resourceType, fileNameHint,
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onSuccess(CloudinaryUploader.Result r) {
                        if (finalEncAudioFile != null) finalEncAudioFile.delete();
                        binding.uploadProgress.setVisibility(View.GONE);
                        Message m  = delegate.buildOutgoing();
                        m.type     = msgType;
                        m.mediaUrl = r.secureUrl;
                        m.imageUrl = "image".equals(msgType) ? r.secureUrl : null;
                        m.fileName = fileName;
                        m.fileSize = r.bytes != null ? r.bytes : size;
                        m.duration = r.durationMs;
                        m.mediaKeyEnc = finalMediaKeyEnc;
                        // Seed the local media cache with our own plaintext
                        // audio (the original `uri`, never the encrypted
                        // `uploadUri` temp file) so we can self-play the
                        // bubble we just sent immediately — MessagePagingAdapter's
                        // toggleAudio() deliberately never derives the E2E
                        // decrypt key for our own outgoing messages, so
                        // without this seed it would try to play the raw
                        // ciphertext straight off Cloudinary and fail silently.
                        if ("audio".equals(msgType)) {
                            com.callx.app.utils.MediaCache.put(activity, r.secureUrl, uri);
                        }
                        delegate.pushMessage(m, mediaPreview(msgType, fileName));
                        delegate.clearReply();
                    }
                    @Override public void onError(String err) {
                        if (finalEncAudioFile != null) finalEncAudioFile.delete();
                        binding.uploadProgress.setVisibility(View.GONE);
                        Toast.makeText(activity,
                                err != null ? err : "Upload failed", Toast.LENGTH_LONG).show();
                    }
                });
    }

    private static String mediaPreview(String type, String fileName) {
        switch (type) {
            case "image": return "\uD83D\uDCF7 Photo";
            case "video": return "\uD83C\uDFAC Video";
            case "audio": return com.callx.app.utils.AudioKind.isMusic("audio", null, fileName)
                    ? "\uD83C\uDFB5 " + com.callx.app.utils.AudioKind.title(fileName) : "\uD83C\uDFA4 Voice message";
            case "file":  return "\uD83D\uDCCE " + (fileName != null ? fileName : "File");
            default:      return "Media";
        }
    }

}
