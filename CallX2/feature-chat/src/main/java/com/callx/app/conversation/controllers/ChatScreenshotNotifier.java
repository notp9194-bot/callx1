package com.callx.app.conversation.controllers;

import android.app.Activity;
import android.database.ContentObserver;
import android.os.Build;
import android.os.HandlerThread;
import android.text.TextUtils;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.View;

import androidx.annotation.NonNull;

import com.callx.app.chat.R;
import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ServerValue;
import com.google.firebase.database.ValueEventListener;

/**
 * Snapchat-style screenshot notification for 1:1 chats.
 *
 * OUTGOING: Android 14+ uses Activity.ScreenCaptureCallback (exact, no polling). Older versions use a strict
 * MediaStore observer (single row, id URI only, DATE_ADDED within 3 s, "screenshot" in path/name). Both are registered
 * only while the chat is resumed. We write chatScreenshot/{chatId}/{ourUid} = ServerValue.TIMESTAMP.
 *
 * INCOMING: the node is an EVENT, not state. The banner shows only if the timestamp is fresh (server clock, <= 8 s)
 * and newer than the last one shown. The receiver never deletes the partner's node (rules only let the owner write it):
 * stale values from an earlier session are simply ignored, so the banner can no longer replay on every chat open.
 */
public class ChatScreenshotNotifier {

    private static final long SELF_CLEAR_MS      = 5_000;   // owner clears own node
    private static final long BANNER_HOLD_MS     = 3_000;
    private static final long DETECT_DEBOUNCE_MS = 2_000;
    private static final long FRESH_MS           = 8_000;   // event older than this is stale -> ignored
    private static final long MAX_AGE_SEC        = 3;       // legacy observer: image must be this new

    private final ChatActivityDelegate delegate;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean screenActive = false;
    private boolean initialized = false;
    private volatile long lastDetectedAt = 0L;
    private long lastShownTs = 0L;

    private Object captureCallback;                 // Activity.ScreenCaptureCallback (API 34+)
    private ContentObserver screenshotObserver;     // legacy (< API 34)
    private HandlerThread observerThread;
    private boolean detectorRegistered = false;

    private ValueEventListener partnerScreenshotListener;
    private Runnable bannerHideRunnable;

    public ChatScreenshotNotifier(ChatActivityDelegate delegate) {
        this.delegate = delegate;
    }

    public void init() {
        initialized = true;
        com.callx.app.utils.ServerClock.start();
        watchPartnerScreenshot();
        syncDetector();
    }

    public void release() {
        initialized = false;
        unregisterDetector();
        removePartnerListener();
        cancelBannerHide();
        if (observerThread != null) { observerThread.quitSafely(); observerThread = null; }
    }

    public void onScreenResumed() { screenActive = true;  syncDetector(); }
    public void onScreenPaused()  { screenActive = false; syncDetector(); }

    // ── Outgoing detection (registered only while resumed) ────────────────

    private void syncDetector() {
        if (initialized && screenActive) registerDetector(); else unregisterDetector();
    }

    private void registerDetector() {
        final Activity a = delegate.getActivity();
        if (detectorRegistered || a == null) return;
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                final Activity.ScreenCaptureCallback cb = this::onScreenshotDetected;
                a.registerScreenCaptureCallback(a.getMainExecutor(), cb);
                captureCallback = cb;
                detectorRegistered = true;
                return;
            } catch (Exception ignored) { /* permission missing -> legacy observer */ }
        }
        registerLegacyObserver(a);
        detectorRegistered = true;
    }

    private void unregisterDetector() {
        if (!detectorRegistered) return;
        detectorRegistered = false;
        final Activity a = delegate.getActivity();
        if (a == null) { captureCallback = null; screenshotObserver = null; return; }
        if (captureCallback != null && Build.VERSION.SDK_INT >= 34) {
            try { a.unregisterScreenCaptureCallback((Activity.ScreenCaptureCallback) captureCallback); }
            catch (Exception ignored) {}
            captureCallback = null;
        }
        if (screenshotObserver != null) {
            try { a.getContentResolver().unregisterContentObserver(screenshotObserver); } catch (Exception ignored) {}
            screenshotObserver = null;
        }
    }

    private void registerLegacyObserver(final Activity a) {
        if (observerThread == null) {
            observerThread = new HandlerThread("shot-observer");
            observerThread.start();
        }
        screenshotObserver = new ContentObserver(new Handler(observerThread.getLooper())) {
            @Override public void onChange(boolean selfChange, Uri uri) {
                if (!screenActive || uri == null) return;
                final String id = uri.getLastPathSegment();
                if (id == null || !TextUtils.isDigitsOnly(id)) return;      // collection-level change: not a new image
                String[] proj = Build.VERSION.SDK_INT >= 29
                        ? new String[]{MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_ADDED}
                        : new String[]{MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DATE_ADDED};
                try (android.database.Cursor c = a.getContentResolver().query(uri, proj, null, null, null)) {
                    if (c == null || !c.moveToFirst()) return;               // unknown row -> never guess "yes"
                    final long added = c.getLong(2);
                    if (added <= 0 || (System.currentTimeMillis() / 1000L) - added > MAX_AGE_SEC) return;   // old image
                    final String hay = ((c.getString(0) == null ? "" : c.getString(0)) + "|"
                            + (c.getString(1) == null ? "" : c.getString(1))).toLowerCase();
                    if (!(hay.contains("screenshot") || hay.contains("screen_shot") || hay.contains("screencap"))) return;
                } catch (Exception e) { return; }
                onScreenshotDetected();
            }
        };
        a.getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, screenshotObserver);
    }

    private void onScreenshotDetected() {
        if (!screenActive) return;
        final long now = System.currentTimeMillis();
        if (now - lastDetectedAt < DETECT_DEBOUNCE_MS) return;
        lastDetectedAt = now;
        publishOurScreenshot();
    }

    private void publishOurScreenshot() {
        final String chatId = delegate.getChatId();
        final String uid    = delegate.getCurrentUid();
        if (chatId == null || uid == null) return;
        final com.google.firebase.database.DatabaseReference ref = FirebaseUtils.getChatScreenshotRef(chatId).child(uid);
        try { ref.onDisconnect().removeValue(); } catch (Exception ignored) {}   // never leave a node behind if we die
        ref.setValue(ServerValue.TIMESTAMP);
        mainHandler.postDelayed(ref::removeValue, SELF_CLEAR_MS);
    }

    // ── Incoming: watch partner's screenshot event ────────────────────────

    private void watchPartnerScreenshot() {
        final String chatId     = delegate.getChatId();
        final String partnerUid = delegate.getPartnerUid();
        if (partnerScreenshotListener != null) return;
        if (chatId == null || partnerUid == null || partnerUid.isEmpty()) return;

        partnerScreenshotListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot s) {
                final Long ts = s.getValue(Long.class);
                if (ts == null || ts <= lastShownTs) return;                    // cleared / already shown
                if (!com.callx.app.utils.ServerClock.isReady()) return;          // cannot judge freshness yet
                final long age = com.callx.app.utils.ServerClock.now() - ts;
                if (age > FRESH_MS || age < -3_000) return;                      // stale value from an old session
                lastShownTs = ts;
                showScreenshotBanner();
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        FirebaseUtils.getChatScreenshotRef(chatId).child(partnerUid).addValueEventListener(partnerScreenshotListener);
    }

    private void removePartnerListener() {
        final String chatId     = delegate.getChatId();
        final String partnerUid = delegate.getPartnerUid();
        if (partnerScreenshotListener != null && chatId != null && partnerUid != null) {
            FirebaseUtils.getChatScreenshotRef(chatId).child(partnerUid).removeEventListener(partnerScreenshotListener);
        }
        partnerScreenshotListener = null;
    }

    // ── Banner UI ─────────────────────────────────────────────────────────

    // PERF: cached after first inflate — see ensureScreenshotBanner().
    private View screenshotBannerRoot;

    /** Lazily inflates the screenshot-banner ViewStub on first use. Safe to
     *  call repeatedly — only actually inflates once per activity lifetime. */
    private View ensureScreenshotBanner(ActivityChatBinding binding) {
        if (screenshotBannerRoot == null && binding.stubScreenshotBanner != null) {
            screenshotBannerRoot = binding.stubScreenshotBanner.inflate();
        }
        return screenshotBannerRoot;
    }

    private void showScreenshotBanner() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding == null) return;

        View banner = ensureScreenshotBanner(binding);
        if (banner == null) return;

        // Populate name + avatar
        android.widget.TextView tvMsg = banner.findViewById(R.id.tv_screenshot_msg);
        if (tvMsg != null) {
            String name = delegate.getPartnerName();
            tvMsg.setText((name != null ? name : "Partner") + " ne screenshot liya \uD83D\uDCF8");
        }

        de.hdodenhof.circleimageview.CircleImageView ivAvatar = banner
                .findViewById(R.id.iv_screenshot_avatar);
        if (ivAvatar != null && delegate.getActivity() != null) {
            String photo = delegate.getPartnerPhoto();
            if (photo != null && !photo.isEmpty()) {
                // FIX (avatar optimization — reuse core pipeline): was a
                // flat, hardcoded-720px Glide load with no tier/L2/L3
                // reuse — same partner as the chat list row / header /
                // watching banner, now shares those cache entries via
                // ChatAvatarBinder.bind().
                com.callx.app.cache.ChatAvatarBinder.bind(delegate.getActivity(),
                        ivAvatar, photo, 0L, R.drawable.ic_person);
            }
        }

        // Cancel any pending hide from a previous banner cycle.
        cancelBannerHide();

        // Instant show — no animation for performance.
        banner.setTranslationY(0f);
        banner.setAlpha(1f);
        banner.setVisibility(View.VISIBLE);

        // Schedule auto-hide after BANNER_HOLD_MS.
        bannerHideRunnable = () -> hideScreenshotBanner(banner);
        mainHandler.postDelayed(bannerHideRunnable, BANNER_HOLD_MS);
    }

    private void hideScreenshotBanner(View banner) {
        cancelBannerHide();
        if (banner == null || banner.getVisibility() != View.VISIBLE) return;
        // Instant hide — no animation for performance.
        banner.setVisibility(View.GONE);
        banner.setTranslationY(0f);
        banner.setAlpha(1f);
    }

    private void cancelBannerHide() {
        if (bannerHideRunnable != null) {
            mainHandler.removeCallbacks(bannerHideRunnable);
            bannerHideRunnable = null;
        }
    }
}
