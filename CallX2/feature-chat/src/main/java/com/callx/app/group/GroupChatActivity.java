package com.callx.app.group;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.view.animation.OvershootInterpolator;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MediatorLiveData;
import androidx.paging.LoadState;
import androidx.paging.Pager;
import androidx.paging.PagingConfig;
import androidx.paging.PagingData;
import androidx.paging.PagingDataTransforms;
import androidx.paging.PagingLiveData;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;
import com.callx.app.conversation.MessagePagingAdapter;
import com.callx.app.cache.CacheManager;
import com.callx.app.cache.LastMessagesCache;
import com.callx.app.cache.LastMessagesDiskCache;
import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.chat.databinding.LayoutRecordingBarBinding;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.GroupEntity;
import com.callx.app.utils.AppBgExecutor;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.db.paging.MessageCursor;
import com.callx.app.models.Message;
import com.callx.app.repository.ChatRepository;
import com.callx.app.utils.VoiceRecorder;
import com.callx.app.conversation.controllers.VoiceRecordController;
import com.callx.app.utils.VoiceTrimmer;
import com.callx.app.utils.CloudinaryUploader;
import com.callx.app.utils.FileUtils;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.AdaptiveChatScrollPolicy;
import com.callx.app.utils.PushNotify;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.callx.app.bots.BotManager;
import com.callx.app.bots.BotCommandSuggestionsAdapter;
import com.callx.app.models.BotCommand;
import com.callx.app.group.GroupChatExportController;
import com.callx.app.group.ChatBackupActivity;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.io.File;
import java.util.*;
import java.util.concurrent.Executor;

import com.callx.app.conversation.controllers.VoicePreviewPlayer;
import com.callx.app.conversation.ChatActivity;
import com.callx.app.conversation.controllers.ChatContactShareController;
import com.callx.app.conversation.controllers.ChatLocationShareController;
import com.callx.app.chat.ui.GifAwareEditText;
import androidx.core.view.inputmethod.InputContentInfoCompat;
import com.callx.app.chat.ui.MessageHighlightAnimator;
import com.callx.app.payments.ui.ChatPaymentBottomSheet;

/**
 * GroupChatActivity — Production-grade group chat screen.
 *
 * FIX #7 (HIGH): Replaced MessageAdapter + full List<Message> load
 *   with MessagePagingAdapter + Paging 3.
 *   Old: Firebase ValueEventListener loaded ALL group messages into a List
 *   → For large groups (1000+ messages) this caused:
 *     a) OOM crash on low-RAM devices
 *     b) Firebase reads charging for all historical data on every open
 *     c) UI freeze while binding all items at once
 *   Fix: Same architecture as ChatActivity — Room-backed compound-keyset
 *   PagingSource + Firebase ChildEventListener inserts into Room →
 *   auto-invalidates the pager without an OFFSET walk.
 *
 * All original features preserved:
 *   - Feature 2:  Reply to message
 *   - Feature 8:  Pinned message banner
 *   - Feature 9:  Group Admin Controls (member list, kick, promote/demote, rename)
 *   - Feature 10: Group Invite Link
 *   + Typing indicator, online member count, voice/media messages
 */
public class GroupChatActivity extends AppCompatActivity
        implements com.callx.app.chat.ui.ChatDisplayModeBottomSheet.OnModeSelectedListener,
        GroupWatchingController.Delegate, GroupStarredController.Delegate,
        com.callx.app.conversation.info.MessageInfoBottomSheet.HostRecyclerPauseListener,
        com.callx.app.conversation.info.MessageInfoBottomSheet.SheetPoolHost {

    private static final String TAG           = "GroupChatActivity";
    // PERF FIX: these had drifted out of sync with 1:1 ChatActivity's later
    // tuning pass (PAGE_SIZE 20→15, PREFETCH_DIST 10→30, INITIAL_LOAD 30→20)
    // — the comment below still claimed "30 matches 1:1 chat" after 1:1 had
    // since moved to 20. Re-synced to the same values: smaller PAGE_SIZE
    // means less DiffUtil work per scroll, PREFETCH_DIST=2x PAGE_SIZE, and
    // INITIAL_LOAD=20 matches the persisted last-message snapshot.
    private static final int    PAGE_SIZE     = 15;
    private static final int    INITIAL_LOAD  = 20; // matches the disk snapshot
    // PERF: bounded paging window so a very long scroll-back doesn't keep growing pages/layouts.
    // Must stay >= PAGE_SIZE + 2*PREFETCH_DIST (=75) and above the keyset source's 400-row
    // anchored-refresh window (MAX_PRESERVED_BEFORE_CONTEXT) so a refresh never trims itself.
    private static final int    MAX_PAGED_ITEMS = 600;
    private static final int    PREFETCH_DIST = 30;
    private static final int    REQ_AUDIO     = 200;

    // ── View binding ───────────────────────────────────────────────────────
    private ActivityChatBinding binding;

    // ── Identifiers ────────────────────────────────────────────────────────
    private String groupId, groupName, groupPhoto, currentUid, currentName;

    // WHATSAPP-LEVEL SELF-HEAL: fires when GroupE2EManager imports a
    // genuinely new/replaced Sender Key for some member of this group, so
    // any of THEIR messages already stuck on WAITING_FOR_KEY_MARKER in Room
    // get re-fetched and retried instead of staying stuck forever.
    // Registered in onCreate(), removed in onDestroy().
    private com.callx.app.utils.GroupE2EManager.SenderKeyHealedListener senderKeyHealedListener;
    private Runnable stopSenderKeyListener;
    private com.callx.app.utils.GroupPerfProbe probe; // v1687 temporary timing
    // v1683: when we joined this group (0 = unknown / original member) and the live membership watcher.
    private volatile long myJoinedAt;
    private com.google.firebase.database.ChildEventListener membersKeyListener;
    /** Message time is the sender's clock, joinedAt is the server's: leave room for skew. */
    private static final long JOIN_CLOCK_SKEW_MS = 60_000L;

    // ── Paging 3 (FIX #7) ─────────────────────────────────────────────────
    private MessagePagingAdapter pagingAdapter;
    private com.callx.app.conversation.StickyDateChip stickyDateChip;   // v1524
    private AdaptiveChatScrollPolicy messageScrollPolicy;
    private int lastAdaptivePrefetchCount = -1;
    private int lastAdaptiveCacheSize = -1;
    // BUG FIX (WhatsApp-level theme switch) — see ChatActivity's
    // lastUiNightMode/handlePossibleNightModeChange javadoc for full
    // rationale; same fix mirrored here for group chats.
    private int lastUiNightMode;
    private AppDatabase          db;
    // PERF FIX (thread leak): was declared as the bare `Executor` interface,
    // which has no shutdown() method — so even though this Activity has an
    // onDestroy(), there was no way to call shutdown on this field without a
    // cast, and nobody added one. Every GroupChatActivity opened+closed
    // WHATSAPP-STYLE FIX: was its own per-Activity `newFixedThreadPool(2)`,
    // created fresh and shut down in onDestroy() every time this screen
    // opened/closed. Now backed by ChatIoExecutor — the same shared,
    // app-lifetime pool ChatActivity uses (see that class's field comment
    // for the full RejectedExecutionException crash this fixes). Never shut
    // down by this Activity anymore.
    private final Executor ioExecutor = com.callx.app.utils.ChatIoExecutor.get();

    // ── Local-first media send perf (same building blocks the 1:1 ChatMediaController uses) ──────────────
    /** Max-3-concurrent, network-aware upload queue. Lazy: no thread pool / NetworkCallback until media is sent. */
    private com.callx.app.conversation.controllers.MediaUploadQueue groupUploadQueue;
    private final java.util.Set<String> groupCancelledUploadIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Keys enqueued but whose task has not started yet (handed to the outbox worker if the screen closes first). */
    private final java.util.Set<String> groupQueuedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Pixel sizes the attach sheet already got from MediaStore - consumed once so Send needs no stream open. */
    private final java.util.Map<Uri, int[]> groupKnownImageBounds = new java.util.concurrent.ConcurrentHashMap<>();

    private com.callx.app.conversation.controllers.MediaUploadQueue getGroupUploadQueue() {
        if (groupUploadQueue == null) {
            groupUploadQueue = new com.callx.app.conversation.controllers.MediaUploadQueue(this);
        }
        return groupUploadQueue;
    }

    /** Frees the queue slot of a foreground upload that reached a terminal state (success OR failure). */
    private void groupUploadSlotDone(String key) {
        progressGateClear(key);
        final com.callx.app.conversation.controllers.MediaUploadQueue q = groupUploadQueue;
        if (q != null && key != null) q.markComplete(key);
    }

    private void releaseGroupUploadQueue() {
        final com.callx.app.conversation.controllers.MediaUploadQueue q = groupUploadQueue;
        if (q == null) return;
        groupUploadQueue = null;
        // Queued-but-never-started uploads would otherwise stay "uploading" forever (the foreground mark is
        // process-wide) - hand them to the outbox worker, which retries them.
        for (String k : new java.util.ArrayList<>(groupQueuedKeys)) {
            if (!groupQueuedKeys.remove(k)) continue;
            com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(k);
            final String id = k;
            final android.content.Context appCtx = getApplicationContext();
            ioExecutor.execute(() -> {
                MessageEntity e = db.messageDao().getMessageById(id);
                if (e != null) com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(appCtx, e);
            });
        }
        q.destroy();
    }

    // v1344 PERF: progress throttle. Compressor / Cloudinary can report many times a second; every report used to be a
    // runOnUiThread post (3 parallel uploads = a queue of messages on main). Now a report is posted only when the
    // percent changed AND >=100 ms passed since the last posted one; stage switches and the first / final (0 / 100)
    // report of a stage always pass.
    private static final long PROGRESS_MIN_GAP_MS = 100L;
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> progressGate =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** true = post this progress value to the UI; gateKey = message key (or key#slot for an album cell). */
    private boolean progressGatePass(String gateKey, int percent, int stage) {
        final long now = android.os.SystemClock.uptimeMillis();
        long[] g = progressGate.get(gateKey);
        if (g == null) {
            final long[] fresh = new long[]{percent, now, stage};
            g = progressGate.putIfAbsent(gateKey, fresh);
            if (g == null) return true;
        }
        synchronized (g) {
            final boolean sameStage = g[2] == stage;
            if (sameStage && g[0] == percent) return false;
            if (sameStage && percent > 0 && percent < 100 && now - g[1] < PROGRESS_MIN_GAP_MS) return false;
            g[0] = percent; g[1] = now; g[2] = stage;
            return true;
        }
    }

    private void progressGateClear(String key) {
        if (key == null) return;
        progressGate.remove(key);
        final String prefix = key + "#";
        for (String k : progressGate.keySet()) if (k.startsWith(prefix)) progressGate.remove(k);
    }

    /** Stage-aware progress straight to the adapter (compress / upload label + ring); safe from any thread. */
    private void reportGroupUploadProgress(String key, int percent, int stage, int stagePercent) {
        if (key == null) return;
        final int p = Math.max(0, Math.min(100, percent));
        final int sp = stagePercent < 0 ? -1 : Math.min(100, stagePercent);
        if (!progressGatePass(key, p, stage)) return;
        runOnUiThread(() -> {
            if (pagingAdapter != null) pagingAdapter.onMediaUploadProgress(key, p, stage, sp);
        });
    }

    private void reportGroupUploadTotalBytes(String key, long bytes) {
        if (key == null || bytes <= 0) return;
        runOnUiThread(() -> { if (pagingAdapter != null) pagingAdapter.onMediaUploadTotalBytes(key, bytes); });
    }

    /** Local-pending media bubble size, known BEFORE the row is inserted so the first layout pass is already right. */
    private int[] groupLocalMediaBounds(Uri uri, boolean video) {
        if (video) return com.callx.app.utils.VideoCompressor.readDisplayBounds(this, uri);
        final int[] known = groupKnownImageBounds.remove(uri);
        if (known != null && known[0] > 0 && known[1] > 0) return known;
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeStream(in, null, o);
            return new int[]{Math.max(0, o.outWidth), Math.max(0, o.outHeight)};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    // ── Firebase refs ──────────────────────────────────────────────────────
    private DatabaseReference  groupMessagesRef;
    // PERF ADV (#1): keep active Firebase disk sync bounded to the latest
    // message window instead of maintaining the entire group history.
    private Query              messagesSyncQuery;
    private Query              messageQuery;
    private ChildEventListener messageListener;
    // GAP FIX (stale edit/delete on old messages): messageQuery is
    // cursor-bound (startAt(cursor.timestamp)), so it structurally can't
    // report onChildChanged/onChildRemoved for a message older than the
    // last delta-sync cursor — that message was never inside this query's
    // filtered result set. historyQuery is a second, bounded
    // (HISTORY_WATCH_WINDOW) listener over the same node, independent of
    // the cursor, whose only job is to catch changes/removals on that
    // older slice. See ChatActivity#attachHistoryWatcher() for the 1:1-chat
    // twin of this fix and the full reasoning.
    private Query              historyQuery;
    private ChildEventListener historyListener;
    private static final int   HISTORY_WATCH_WINDOW = 200;

    // ── PERF FIX: write-coalescing buffer for Firebase → Room sync ─────────
    // Same root cause as ChatActivity (1:1 chat): Firebase replays the last
    // N group messages as N separate onChildAdded() events fired back to
    // back when the screen opens. Writing each one to Room immediately
    // meant N separate PagingSource invalidations → N separate
    // submitData()/diff/layout passes, seen as the list jumping up/down
    // while it loaded. Buffer everything that arrives within a short
    // window and flush it as ONE Room transaction instead.
    private static final long WRITE_FLUSH_DEBOUNCE_MS = 80;
    private final Map<String, Message> pendingUpserts = new LinkedHashMap<>();
    private final LinkedHashSet<String> pendingRemovals = new LinkedHashSet<>();
    // v1133: receipt-only acks (deliveredBy/readBy/status) are buffered apart from full upserts and written with
    // the light MessageDao#updateGroupReceipts query (no full entity build / merge / sync-cursor advance).
    private final Map<String, Message> pendingReceipts = new LinkedHashMap<>();
    // v1133: the encrypted last-messages disk snapshot (GSON + encrypt + fsync) is trailing-debounced instead of
    // running on every 80ms Room flush; the in-memory LastMessagesCache is still updated immediately.
    private static final long DISK_SNAPSHOT_DEBOUNCE_MS = 1500;
    private final java.util.concurrent.atomic.AtomicBoolean diskSnapshotScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final Runnable diskSnapshotRunnable = () -> {
        diskSnapshotScheduled.set(false);
        saveDiskSnapshotOffMain();
    };
    private boolean pendingStructuralPagingRefresh = false;
    private final android.os.Handler writeFlushHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean writeFlushScheduled = false;
    private final Runnable writeFlushRunnable = this::flushPendingRoomWrites;
    private final com.callx.app.utils.ChatUiEventBatcher chatUiEventBatcher =
            new com.callx.app.utils.ChatUiEventBatcher();

    // ── PERF FIX: don't fight stackFromEnd on the very first render ────────
    // See the matching field/comment in ChatActivity for the full reasoning.
    // firstPageRendered: fires on very first PagingData insert (including empty snapshots).
    // initialScrollDone: fires only once real items are present and we've run
    //                    restoreScrollOrGoToUnread(). Keeps the two guards from
    //                    colliding when paging loads from cache (which can deliver
    //                    two onItemRangeInserted calls before any real Firebase data).
    private boolean firstPageRendered = false;
    private boolean initialScrollDone = false;

    // ── WhatsApp-style intelligent scroll state ───────────────────────────
    private static final String SCROLL_PREFS = "group_scroll_prefs_v2";
    // Starts FALSE — restoreScrollOrGoToUnread() sets it true only when we
    // actually land at the bottom. Starting true caused Paging burst inserts
    // (fired before the post()-delayed restore runs) to scrollToPosition(end)
    // and produce a visible top→bottom scroll on every chat open.
    private boolean isUserAtBottom            = false;
    /** v1447: keyboard shift (px) currently applied by the fast IME path (0 outside a keyboard animation). */
    private int imeShiftPx = 0;
    private final com.callx.app.utils.ImmersiveModeUtils.ImeShiftHost imeShiftHost =
            new com.callx.app.utils.ImmersiveModeUtils.ImeShiftHost() {
                @Override public boolean canShift() {
                    if (binding == null || isFinishing() || isDestroyed()) return false;
                    if (binding.rvMessages.getVisibility() != android.view.View.VISIBLE) return false;
                    if (binding.shimmerContainer != null
                            && binding.shimmerContainer.getVisibility() == android.view.View.VISIBLE) return false;
                    final android.view.View wall = binding.ivChatWallpaper;
                    return wall == null || wall.getVisibility() != android.view.View.VISIBLE
                            || com.callx.app.utils.ImmersiveModeUtils.wallpaperPinnedForShift(binding.getRoot(), wall);
                }
                @Override public void onShift(int shiftPx) { applyImeShift(shiftPx); }
            };

    /** Lift of the FAB / new-messages chip above the input stack (translationY only, no relayout). */
    private float fabLiftPx = 0f;

    private void anchorScrollIndicatorsToInputStack() {
        final android.view.View stack = binding.llFloatingBottomStack;
        if (stack == null) return;
        stack.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((b - t) != (ob - ot)) applyFabLift(b - t);
        });
        stack.post(() -> applyFabLift(stack.getHeight()));
    }

    private void applyFabLift(int stackHeight) {
        if (binding == null || stackHeight <= 0) return;
        fabLiftPx = stackHeight + dp(12);
        final float y = -fabLiftPx - imeShiftPx;
        if (binding.fabBackToLatest != null) binding.fabBackToLatest.setTranslationY(y);
        if (binding.tvNewMessagesIndicator != null) binding.tvNewMessagesIndicator.setTranslationY(y);
    }

    // Scroll-to-latest button: same thresholds as 1:1 chat.
    private static final float FAB_SHOW_MIN_DISTANCE_VIEWPORT_FRACTION = 0.5f;
    private static final int   FAB_SHOW_MIN_ITEMS_FROM_TAIL = 10;
    private static final long  FAB_CHECK_INTERVAL_MS = 60L;
    private long lastFabCheckUptimeMs = 0L;
    /** False while the loaded Paging window does not contain the newest message. */
    private boolean tailLoaded = true;
    private boolean scrollToEndPending;
    private long newestSeenTs = 0L;
    private final long screenOpenedAtMs = System.currentTimeMillis();

    /** Our own send while the window has dropped the newest rows: go back to the latest page. */
    private void showLatestForOwnSend() {
        runOnUiThread(() -> { if (!tailLoaded) jumpToLatest(); });
    }

    /** Live incoming message that is newer than anything seen but outside the loaded window. */
    private void noteMessageBeyondWindow(com.callx.app.models.Message m) {
        if (tailLoaded || m.senderId == null || m.senderId.equals(currentUid) || m.timestamp == null
                || m.timestamp <= Math.max(newestSeenTs, screenOpenedAtMs)) return;
        newestSeenTs = m.timestamp;
        pendingNewMsgCount++;
        updateNewMessagesIndicator(pendingNewMsgCount);
    }

    private void jumpToLatest() {
        pendingNewMsgCount = 0;
        hideNewMessagesIndicator();
        MessageHighlightAnimator.hideIndicator(binding.fabBackToLatest);
        if (!tailLoaded) {
            // Newest rows were dropped from the window: load a fresh latest page instead of
            // scrolling to the end of a stale window.
            isUserAtBottom = true;
            scrollToEndPending = true;
            tailLoaded = true;            // one reload per send/tap
            openWindowPending = false;
            currentKeysetSource = null;   // do not seed the new source with the history anchor
            attachPagerWithKey(null);
            return;
        }
        final int last = pagingAdapter.getItemCount() - 1;
        if (last < 0) return;
        RecyclerView.LayoutManager lm = binding.rvMessages.getLayoutManager();
        if (lm instanceof LinearLayoutManager) {
            ((LinearLayoutManager) lm).scrollToPositionWithOffset(last, 0);
        } else {
            binding.rvMessages.scrollToPosition(last);
        }
    }

    private void maybeShowFab(@NonNull RecyclerView rv, int lastVis, int total) {
        if (MessageHighlightAnimator.isShowing(binding.fabBackToLatest)) return;
        final long now = android.os.SystemClock.uptimeMillis();
        if (now - lastFabCheckUptimeMs < FAB_CHECK_INTERVAL_MS) return;
        lastFabCheckUptimeMs = now;
        boolean far = !tailLoaded || (total - 1 - lastVis) >= FAB_SHOW_MIN_ITEMS_FROM_TAIL;
        if (!far) {
            final int distance = rv.computeVerticalScrollRange()
                    - rv.computeVerticalScrollOffset() - rv.computeVerticalScrollExtent();
            far = distance >= (int) (rv.getHeight() * FAB_SHOW_MIN_DISTANCE_VIEWPORT_FRACTION);
        }
        if (far) MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
    }

    /** v1447: RenderNode-only move of everything anchored to the bottom (no measure / layout / re-record). */
    private void applyImeShift(int shiftPx) {
        if (binding == null) return;
        imeShiftPx = shiftPx;
        final float s = -shiftPx;
        binding.rvMessages.setTranslationY(s);
        if (binding.llFloatingBottomStack != null) binding.llFloatingBottomStack.setTranslationY(s);
        if (binding.fabBackToLatest != null) binding.fabBackToLatest.setTranslationY(-fabLiftPx + s);
        if (binding.tvNewMessagesIndicator != null) binding.tvNewMessagesIndicator.setTranslationY(-fabLiftPx + s);
        if (binding.llTypingStrip != null) binding.llTypingStrip.setTranslationY(s);
        if (binding.llLiveTypingPreview != null) binding.llLiveTypingPreview.setTranslationY(s);
    }
    // v1444 PERF (ported from ChatActivity): finger-down + boosted-fling flags gate Glide pause and the fling HW layer.
    private boolean isUserTouchOnMessages     = false;
    private boolean isBoostedUserFlingActive  = false;
    private int     pendingNewMsgCount        = 0;
    private DatabaseReference  typingRef;
    private ValueEventListener typingListener;
    private DatabaseReference  typingReplyRef;
    private ValueEventListener typingReplyListener;
    private DatabaseReference  membersRef;
    private ChildEventListener membersListener;   // v1129: per-child (was ValueEventListener: whole members node per change)
    /** v1129: uids whose name and/or role changed since the last flushMemberChanges() (drives the bubble name rows). */
    private final Set<String> pendingMemberLabelUids = new HashSet<>();
    private boolean pendingMemberNamesChanged;
    private boolean pendingMemberPruned;
    private boolean membersFlushQueued;
    /** v1130: members came from GroupMemberSnapshot -> only then can stale (left-while-closed) uids exist. */
    private boolean membersRestoredFromSnap;
    // PERF FIX: replaced the per-member Firebase presence fan-out (one
    // ValueEventListener per group member, subscribed on group open — see
    // mirrorUserPresence() Cloud Function doc in functions/index.js for the
    // full story) with a single listener on the server-mirrored
    // groups/{groupId}/memberPresence node. presenceListeners/subscribePresence
    // are gone; memberPresenceRef/memberPresenceListener replace them.
    private DatabaseReference  memberPresenceRef;
    private ChildEventListener memberPresenceListener;   // v1127: per-child (was ValueEventListener: whole group per tick)

    // ── State ──────────────────────────────────────────────────────────────
    private boolean isAdmin    = false;
    private boolean editInfoAllMembers = false; // groupSettings/editPermission == "all"
    private boolean adminStatusResolved = false; // avoids lock-bar flash for admins
    private boolean isRecording = false;
    private final Map<String, String> memberNames = new HashMap<>();
    private final Map<String, String> memberRoles = new HashMap<>();
    private final Map<String, Long>   memberLastSeen = new HashMap<>();
    private final Map<String, String> memberPhotos   = new HashMap<>();
    /** v1120: the avatar CDN connection was already opened for this screen (AvatarHttpCache.warmConnection). */
    private boolean cdnWarmed;
    // WHATSAPP-LEVEL FIX: memberPhotos used to be fed ONLY from
    // groups/{id}/memberPresence, which mirrorUserPresence() (functions/
    // index.js) only populates once that member's presence has actually
    // synced at least once. A freshly-added member (or one who simply
    // hasn't opened the app since joining) has no memberPresence entry
    // yet, so their avatar stayed blank in Message Info / mentions /
    // typing strip indefinitely. This set tracks which uids we've already
    // fetched a real profile photo for directly from users/{uid}, so each
    // member is resolved once from the authoritative source regardless of
    // presence state; memberPresence can still refresh it later.
    private final Set<String> photoResolvedUids = new HashSet<>();
    // ── v1127: member open-path state ──────────────────────────────────────
    /** uids whose users/{uid} profile was checked once on this screen (members callback no longer re-checks all). */
    private final Set<String> profileCheckedUids = new HashSet<>();
    /** Reused by membersListener instead of a new HashSet per callback. */
    private final Set<String> membersLatestScratch = new HashSet<>();
    /** names/roles changed since the last GroupMemberSnapshot.persist (or nothing restored yet). */
    private boolean memberSnapDirty = true;
    /** member photo urls changed since the last persistInlineAvatars (or nothing restored yet). */
    private boolean memberPhotosPersistDirty = true;
    private final Map<String, String> typingNames    = new HashMap<>();
    private final Map<String, String> typingScratch  = new HashMap<>(); // v1132
    private int   totalMembers = 0;
    private boolean amTyping   = false;

    // ── Slow Mode ──────────────────────────────────────────────────────────
    private int  slowModeSecs    = 0;                // 0 = off
    private long lastSentMs      = 0L;               // epoch ms of last message sent by this user

    // ── Anonymous Posting ──────────────────────────────────────────────────
    private boolean anonymousPostingEnabled = false;
    private boolean postAnonymously         = false;  // current toggle state

    // ── Send Permission ("Admins Only" toggle, GroupSettingsActivity) ───────
    // WHATSAPP-LEVEL FIX: groupSettings/sendPermission was being saved from
    // GroupSettingsActivity but never read back here — any member could
    // still send messages into an "Admins Only" group. Now enforced both in
    // the input-bar UI (locked() below) and as a server-write safety net in
    // pushMessage(), so a stale/bypassed client still can't push a message.
    private boolean sendPermissionAdminsOnly = false;

    // ── "Watching banner" — overlapping avatars for members who currently
    //    have this group's chat screen open & foregrounded ────────────────
    private GroupWatchingController watchingController;
    private GroupStarredController  starredController;
    private com.callx.app.conversation.controllers.ChatSearchController searchController;
    private com.callx.app.group.GroupMentionController groupMentionController;

    // ── Handlers ───────────────────────────────────────────────────────────
    private final android.os.Handler typingHandler  = new android.os.Handler(android.os.Looper.getMainLooper());
    // Draft: shared engine with 1:1 / topic chat (ChatDraftController).
    private com.callx.app.chat.ui.ChatDraftController draftController;
    // ── Disappearing messages expiry cleanup ──────────────────────────────
    private final android.os.Handler expiryHandler  = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable expiryRunnable;
    private final Runnable           stopTyping     = () -> setMyTyping(false);
    private final android.os.Handler subtitleHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    // PERF FIX: shared handler for non-critical, deferred group-open inits
    // (members/presence, admin status, pinned message, bot support, export,
    // admin settings, watching controller, recent-chat preload) — mirrors
    // ChatActivity's 300ms/600ms deferredTaskHandler pattern for 1:1. These
    // used to run synchronously in onCreate(), competing with the message
    // list's Firebase/Room load for network+IO at the exact moment the user
    // is watching the chat open.
    private final android.os.Handler deferredTaskHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable subtitleTick = new Runnable() {
        @Override public void run() {
            refreshSubtitle();
            subtitleHandler.postDelayed(this, 30_000L);
        }
    };

    // ── Read-by observer ──────────────────────────────────────────────────
    private GroupMessageReadObserver activeReadByObserver;
    // WHATSAPP-LEVEL MESSAGE INFO FIX: reference to whichever Message Info
    // sheet is currently showing (group, outgoing message only) so a fresh
    // Firebase read or a live receipt update can push corrected rows into it
    // instead of only updating the message list underneath, silently, while
    // the open sheet keeps showing its stale opening-snapshot forever. See
    // showGroupMessageInfoDialog()'s doc for the full explanation.
    private com.callx.app.conversation.info.MessageInfoBottomSheet activeInfoSheet;
    /** v1126: Message-info / Seen-by sheet rows, owned by this screen and pre-inflated at idle (see onCreate). */
    private androidx.recyclerview.widget.RecyclerView.RecycledViewPool infoSheetPool;

    /** v1128: pre-built Info sheet dialog + content (see MessageInfoBottomSheet#prewarmShell). One-shot. */
    private com.callx.app.conversation.info.MessageInfoBottomSheet.Shell infoSheetShell;
    private boolean infoShellPending;

    @androidx.annotation.Nullable @Override
    public com.callx.app.conversation.info.MessageInfoBottomSheet.Shell takePrebuiltInfoShell() {
        final com.callx.app.conversation.info.MessageInfoBottomSheet.Shell s = infoSheetShell;
        infoSheetShell = null;
        return s;
    }

    /** Idle-time build of the next Info sheet shell; no-op while one is ready / being built. */
    private void prewarmInfoShell() {
        if (infoSheetShell != null || infoShellPending || isFinishing() || isDestroyed()) return;
        infoShellPending = true;
        com.callx.app.conversation.info.MessageInfoBottomSheet.prewarmShell(this, shell -> {
            infoShellPending = false;
            if (isFinishing() || isDestroyed()) return;
            infoSheetShell = shell;
        });
    }

    @NonNull @Override
    public androidx.recyclerview.widget.RecyclerView.RecycledViewPool getMessageInfoViewPool() {
        if (infoSheetPool == null) {
            infoSheetPool = com.callx.app.conversation.info.MessageInfoBottomSheet.newSheetPool();
        }
        return infoSheetPool;
    }

    // ── Bot Commands ──────────────────────────────────────────────────────
    private BotManager botManager;
    private BotCommandSuggestionsAdapter botSuggestionsAdapter;
    private androidx.recyclerview.widget.RecyclerView rvBotSuggestions;

    // ── Export / Backup ────────────────────────────────────────────────────
    private GroupChatExportController exportController;

    // ── Reply ──────────────────────────────────────────────────────────────
    private Message replyingTo = null;
    // Embeddable quote thumbnail for the active reply (lazy, see ReplyThumbLoader / showReply / buildOutgoing).
    private com.callx.app.chat.reply.ReplyThumbLoader replyThumbLoader;
    private com.callx.app.chat.reply.ReplyThumbLoader replyThumbLoader() {
        if (replyThumbLoader == null) replyThumbLoader = new com.callx.app.chat.reply.ReplyThumbLoader(this);
        return replyThumbLoader;
    }
    // v819: savedInstanceState handed from onCreate to the reply wiring (setupPagingRecyclerView).
    private Bundle stateToRestoreReplyFrom;

    // ── Pinned ─────────────────────────────────────────────────────────────
    private String pinnedMsgId = null;

    // ── Media pickers ──────────────────────────────────────────────────────
    private ActivityResultLauncher<String> imagePicker, videoPicker, audioPicker, filePicker, stickerPicker;
    private ActivityResultLauncher<Intent> pdfToolsLauncher;
    private ActivityResultLauncher<Intent> moreAppsChooser;
    // Attach sheet's recent-media strip/grid — one background thread, reused across sheet opens.
    private final java.util.concurrent.ExecutorService attachMediaExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private ActivityResultLauncher<Intent> gifPickerLauncher;
    private ActivityResultLauncher<String> wallpaperPicker;
    private androidx.activity.result.ActivityResultLauncher<androidx.activity.result.PickVisualMediaRequest> multiMediaPicker;
    private ActivityResultLauncher<Intent> mediaEditLauncher;
    private static final int MAX_MULTI_PICK = 30;
    // v1390: voice recording = the shared VoiceRecordController (same code as 1:1 chat).
    private final VoiceRecordController voice = new VoiceRecordController(this, new VoiceRecordController.Host() {
        @Override public ActivityChatBinding getBinding() { return binding; }
        @Override public void setRecording(boolean recording) {
            isRecording = recording;
            com.callx.app.chatlist.ListActivity.setGroupRecording(groupId, currentUid, currentName, recording);
        }
        @Override public void onVoiceNoteReady(Uri uri, String wave, long durationMs) {
            if (isFinishing() || isDestroyed()) return;
            nextAudioWave = wave;
            nextAudioDurationMs = durationMs;   // v1392: bubble shows the duration from the first frame
            uploadAndSend(uri, "audio", "raw", null);
        }
    });
    /** v1247: waveform of the voice note being sent right now; consumed (and cleared) by uploadAndSend(). */
    private String nextAudioWave;
    private long nextAudioDurationMs;

    // GROUP TICK FIX v61: fires ackRead() a beat after ackDelivered(), so the
    // grey (delivered) and blue (read) ticks are two separate Firebase writes
    // instead of landing in the same call — see markRead() below.
    private final android.os.Handler readAckHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final long READ_ACK_DELAY_MS = 900L;

    // ── Contact / Location share ───────────────────────────────────────────
    private ChatContactShareController  contactShareController;
    private ChatLocationShareController locationShareController;

    // ── Message Edit History ───────────────────────────────────────────────
    private com.callx.app.conversation.controllers.MessageEditHistoryController editHistoryController;

    // ── Group Scheduled Send ───────────────────────────────────────────────
    private GroupScheduledSendController groupScheduledController;

    /** v1369: lazily builds the group scheduled-send controller (most groups never schedule). */
    private GroupScheduledSendController getGroupScheduledController() {
        if (groupScheduledController == null) {
            groupScheduledController = new GroupScheduledSendController(
                    new GroupScheduledSendController.Delegate() {
                        @Override public android.app.Activity getActivity() { return GroupChatActivity.this; }
                        @Override public String getGroupId() { return groupId; }
                        @Override public String getCurrentUid() { return currentUid; }
                        @Override public String getCurrentName() { return currentName; }
                        @Override public com.callx.app.db.AppDatabase getDb() { return db; }
                        @Override public java.util.concurrent.Executor getIoExecutor() { return ioExecutor; }
                        @Override public com.callx.app.chat.databinding.ActivityChatBinding getBinding() { return binding; }
                        @Override public void showToast(String msg) { runOnUiThread(() -> android.widget.Toast.makeText(GroupChatActivity.this, msg, android.widget.Toast.LENGTH_SHORT).show()); }
                        @Override public void onMessageScheduled() { runOnUiThread(() -> { binding.etMessage.setText(""); clearReply(); }); }
                        @Override public com.callx.app.models.Message getReplyingTo() { return replyingTo; }
                    });
        }
        return groupScheduledController;
    }

    // ── Edge-swipe-to-back (left/right screen edge se swipe karke back) ────
    private com.callx.app.utils.EdgeSwipeBackHelper edgeSwipeBackHelper;

    // ── Network monitoring (Task 5) ────────────────────────────────────────
    private ConnectivityManager          connMgr;
    private ConnectivityManager.NetworkCallback netCallback;

    // ─────────────────────────────────────────────────────────────────────
    // LIFECYCLE
    // ─────────────────────────────────────────────────────────────────────

    private boolean forwardAlreadyDone;   // v1534

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        forwardAlreadyDone = savedInstanceState != null;
        super.onCreate(savedInstanceState);
        prewarmAttachSheet();
        // v1126: idle-time, 2 rows per idle pass — the first Info / Seen-by tap binds instead of inflating.
        com.callx.app.conversation.info.MessageInfoBottomSheet.prewarmPool(this, getMessageInfoViewPool());
        prewarmInfoShell();   // v1128: dialog window + sheet layout, built at idle too

        // PERF FIX (disk-persisted link preview cache): see ChatActivity's
        // onCreate for the same call — no-ops after the first call per
        // process, background prune, safe unconditionally.
        com.callx.app.utils.LinkPreviewFetcher.init(this);
        // v961: warm the drafts SharedPreferences file on IO while the layout inflates (restoreGroupDraft reads it sync).
        {
            com.callx.app.chat.ui.ChatDraftController.warm(this);   // once per process
        }
        binding = ActivityChatBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        // v817: capsule grows upward (reply row / extra lines) with the same reveal as 1:1 chat.
        com.callx.app.chat.ui.CapsuleRevealAnimator.attach(binding.cvInputCapsule);
        // v1485: list bottom padding follows the input stack height (reply bar / multi-line / media strip) and rises
        // with the capsule reveal - group never had this, so the bar slid over the newest bubbles.
        if (binding.llFloatingBottomStack != null) {
            com.callx.app.chat.ui.InputStackListSync.attach(binding.llFloatingBottomStack, binding.rvMessages,
                    () -> isUserAtBottom && !isUserTouchOnMessages);
        }
        anchorScrollIndicatorsToInputStack();
        stateToRestoreReplyFrom = savedInstanceState;   // v819: consumed once swipe/reply wiring exists
        // PERF: same overdraw fix as 1:1 ChatActivity — this screen reuses
        // activity_chat.xml, whose root already has an opaque background,
        // so the theme's windowBackground underneath is dead weight drawn
        // every frame for nothing.
        getWindow().setBackgroundDrawable(null);

        // Left/right screen-edge se swipe karke back jaane ke liye
        // (RecyclerView ke andar "swipe to reply" se clash nahi karta —
        // sirf edge se shuru hone wala swipe hi back trigger karta hai).
        edgeSwipeBackHelper = new com.callx.app.utils.EdgeSwipeBackHelper(this, binding.getRoot());

        // Reels-tab jaisa full-screen look: status bar transparent (behind
        // content) + nav bar hidden the moment group chat khulti hai —
        // unless the user has chosen "Normal" display mode (see
        // ChatDisplayModePrefs / applyChatDisplayMode below).
        applyChatDisplayMode();
        com.callx.app.utils.ImmersiveModeUtils.applyTopInsetPadding(binding.toolbar);
        // v1447 PERF (parity with 1:1): keyboard open/close moves the bottom-anchored content with translationY only,
        // instead of changing the root padding (-> full RecyclerView relayout) on EVERY animation frame.
        com.callx.app.utils.ImmersiveModeUtils.applyImeBottomPaddingAnimated(binding.getRoot(), imeShiftHost);
        com.callx.app.utils.ImmersiveModeUtils.keepWallpaperPinned(binding.getRoot(), binding.ivChatWallpaper);

        // First time the user EVER opens a chat (1:1 or group): ask which
        // display mode they want, same UX as the Reels-tab first-visit
        // chooser. Not cancelable. Shared pref with 1:1 ChatActivity, so
        // this only fires once across the whole app.
        if (!com.callx.app.utils.ChatDisplayModePrefs.hasBeenAsked(this)) {
            binding.getRoot().post(this::showChatDisplayModeFirstVisitChooser);
        }

        applyScreenTheme();
        com.callx.app.utils.BubbleColorStore.syncUiMode(getResources().getConfiguration().uiMode);   // v930
        com.callx.app.conversation.canvas.MessageBubbleCanvasView.prewarmBubblePool(this);   // v932
        lastUiNightMode = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;

        groupId     = getIntent().getStringExtra("groupId");
        groupName   = getIntent().getStringExtra("groupName");
        groupPhoto  = getIntent().getStringExtra("groupPhoto");
        // v1116: some launchers (group message / mention / member-joined notifications) pass the
        // Constants.EXTRA_GROUP_* keys ("extra_group_id") instead of "groupId" → groupId was null →
        // the screen closed instantly and onDestroy crashed. Accept both key styles.
        if (groupId == null)   groupId   = getIntent().getStringExtra(com.callx.app.utils.Constants.EXTRA_GROUP_ID);
        if (groupName == null) groupName = getIntent().getStringExtra(com.callx.app.utils.Constants.EXTRA_GROUP_NAME);
        com.callx.app.chat.ui.WallpaperApplier.preloadFor(getApplicationContext(), groupId);   // v1073
        if (groupId == null || FirebaseAuth.getInstance().getCurrentUser() == null) {
            finish(); return;
        }
        // v1120: restore last session's member photo urls + their decoded 24dp avatars BEFORE anything binds, so the
        // first frame's sender avatars are synchronous L2/hot hits instead of waiting for Firebase presence + CDN.
        // The presence/profile listeners still diff over it (putMemberPhoto) and swap any photo that changed.
        GroupMemberProfiles.init(getApplicationContext());   // v1125: persisted member profiles -> no users/{uid} read per member per open
        GroupOpenPrefetch.Result openPrefetch = null;
        try {
            // v1128: normally already restored on a background thread since the row tap (GroupOpenPrefetch);
            // null = launched without a tap (notification / deep link) or the pool was slow -> sync, as in v1127.
            openPrefetch = GroupOpenPrefetch.take(groupId, 24L);
            final Map<String, String> savedPhotos = openPrefetch != null ? openPrefetch.photos
                    : com.callx.app.cache.ChatAvatarBinder.restoreInlineAvatars(getApplicationContext(), groupId);
            String sampleUrl = null;
            for (Map.Entry<String, String> savedEntry : savedPhotos.entrySet()) {
                memberPhotos.put(savedEntry.getKey(), savedEntry.getValue());
                if (sampleUrl == null) sampleUrl = savedEntry.getValue();
            }
            if (sampleUrl != null) {
                cdnWarmed = true;
                com.callx.app.cache.AvatarHttpCache.warmConnection(getApplicationContext(), sampleUrl);
            }
            // v1127: nothing to re-persist unless a url actually changes this session.
            memberPhotosPersistDirty = savedPhotos.isEmpty();
            // Warm every member's avatar (LOW, skips L2 hits) so scrolling never shows the gray placeholder swap.
            if (!savedPhotos.isEmpty()) {
                com.callx.app.cache.ChatAvatarBinder.prefetchBatch(getApplicationContext(), new java.util.ArrayList<>(savedPhotos.values()));
            }
        } catch (Throwable ignored) { }
        // v1127: last-known names + roles, so the first members callback is a no-op diff (no role "change" for
        // every member -> no PAYLOAD_GROUP_SENDER rebind of the visible bubbles) and Info / mentions have members
        // from the first frame instead of after ~600ms.
        try {
            final GroupMemberSnapshot.Data snap = openPrefetch != null ? openPrefetch.snap
                    : GroupMemberSnapshot.restore(getApplicationContext(), groupId);
            openPrefetch = null;
            if (snap != null) {
                memberNames.putAll(snap.names);
                invalidateMembersSnapshot();
                memberRoles.putAll(snap.roles);
                totalMembers = snap.names.size();
                memberSnapDirty = false;
                membersRestoredFromSnap = true;
                // v1129: warm the bubble name-row width cache off-thread -> first bind of every run-head = 0 measureText.
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.precomputeGroupSenderNames(snap.names.values());
            }
        } catch (Throwable ignored) { }

        // Chat Lock — same gate as 1:1 ChatActivity, keyed by groupId.
        com.callx.app.lock.ChatLockGate.attachIfLocked(this, binding.getRoot(),
                groupId, groupName, new com.callx.app.lock.ChatLockGate.UnlockCallback() {
                    @Override public void onUnlocked() { /* overlay removed itself */ }
                    @Override public void onCancelled() { finish(); }
                });

        currentUid  = FirebaseUtils.getCurrentUid();
        currentName = FirebaseUtils.getCurrentName();
        groupMessagesRef = FirebaseUtils.getGroupMessagesRef(groupId);
        // PERF ADV (#1): sync only the latest small window. Keeping the bare
        // group reference synced maintains the complete group history in the
        // background, including old media-heavy message metadata.
        messagesSyncQuery = groupMessagesRef.orderByChild("timestamp").limitToLast(INITIAL_LOAD);
        try { messagesSyncQuery.keepSynced(true); } catch (Exception ignored) {}
        // Restore the last known group window synchronously after process
        // death. Room/Firebase still reconcile it silently in the background.
        LastMessagesDiskCache.loadIntoMemory(this, currentUid, groupId);
        com.callx.app.cache.ChatAvatarBinder.warmSnapshotCards(this, groupId);

        probe = new com.callx.app.utils.GroupPerfProbe(this, "Group open");
        binding.getRoot().post(() -> probe.mark("First frame"));

        // GROUP E2EE (Sender Keys): safe/cheap to call every time the group
        // opens — detects membership changes since we last checked (rotates
        // our Sender Key if anyone left/was removed), makes sure we have a
        // Sender Key, distributes it to any member we haven't sent it to yet
        // (covers newly-added members too), and imports any Sender Keys
        // other members have sent us. See GroupE2EManager for the full
        // protocol writeup.
        com.callx.app.utils.GroupE2EManager.getInstance(this)
                .ensureGroupCrypto(groupId, currentUid, null);
        watchMembersForKeys();

        // WHATSAPP-LEVEL SELF-HEAL: when a member's Sender Key heals (new/
        // replaced key just imported), retry every one of their messages in
        // THIS group still stuck on WAITING_FOR_KEY_MARKER.
        final String healGroupId = groupId;
        senderKeyHealedListener = (healedGroupId, fromUid) -> {
            if (healedGroupId != null && healedGroupId.equals(healGroupId)) {
                redecryptStuckGroupMessagesFrom(fromUid);
            }
        };
        com.callx.app.utils.GroupE2EManager.getInstance(this)
                .addSenderKeyHealedListener(senderKeyHealedListener);
        stopSenderKeyListener = com.callx.app.utils.GroupE2EManager.getInstance(this)
                .listenForIncomingSenderKeys(groupId, currentUid);

        // PERF FIX v8: DB ko background mein init karo, UI turant shuru karo.
        // db is null initially; Firebase events buffer hote hain pendingUpserts mein.
        // onGroupDbReady() mein Room Paging shuru hoga + buffer flush hoga.

        setupToolbar();
        setupPickers();
        contactShareController  = new ChatContactShareController(
                this, this::buildOutgoing, this::pushMessage);
        locationShareController = new ChatLocationShareController(
                this, this::buildOutgoing, this::pushMessage);
        setupPagingRecyclerView();   // RecyclerView + adapter ready (Room query baad mein)
        setupInputBar();
        // v956: media picked in the attach sheet is staged above the input bar, sent with the typed caption.
        pendingMedia = new com.callx.app.chat.ui.PendingMediaController(
                binding.stubPendingMedia, binding.chatIconBar, binding.etMessage);
        restoreGroupDraft();
        setupNetworkMonitor();
        // PERF FIX: typing-only header wiring stays immediate (cheap, and
        // gives the "X is typing" feel right away); the heavy member-list +
        // per-member presence subscription part of the old setupRealtimeHeader()
        // is split out into setupGroupMembersAndPresence() below and deferred.
        setupTypingHeader();

        // Warm disk/memory snapshot is already real content, so never cover it
        // with a loader. Genuine cold opens retain the existing shimmer.
        seedInstantRenderFromCache();
        if (binding.shimmerContainer != null) {
            boolean warm = LastMessagesCache.getInstance().has(groupId);
            if (warm) {
                binding.shimmerContainer.stopShimmer();
                binding.shimmerContainer.setVisibility(android.view.View.GONE);
                binding.rvMessages.setVisibility(android.view.View.VISIBLE);
            } else {
                binding.shimmerContainer.startShimmer();
                binding.shimmerContainer.setVisibility(android.view.View.VISIBLE);
            }
        }

        // Firebase listener immediately — events buffer honge jab tak DB ready nahi
        startRealtimeListener();

        // DB background mein
        // PERF FIX: was a brand-new, never-shutdown single-thread executor
        // created on every GroupChatActivity open — routed through the
        // shared AppBgExecutor instead (see its class doc).
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            db = AppDatabase.getInstance(this);
            runOnUiThread(this::onGroupDbReady);
        });

        // Disappearing messages — expired messages cleanup
        scheduleExpiryCleanup();

        // Analytics is cheap (local record write) — stays immediate.
        CacheManager.getInstance(this).getAnalytics().recordChatOpen(groupId);

        // PERF FIX: everything below this point is non-critical to the
        // first frame — none of it is needed for the message list to
        // paint. Previously all ran synchronously in onCreate(), each
        // firing its own Firebase read/listener at the exact moment the
        // message Pager + Room + Firebase delta-sync are also competing
        // for network/IO — the same class of bug already fixed in 1:1
        // ChatActivity's onDbReady() 300ms/600ms deferred blocks.
        //
        // 300ms tier: things a user might plausibly want within the first
        // second of looking at the screen (pinned banner, who's-watching).
        deferredTaskHandler.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            watchPinnedMessage();
            setupGroupWatching();
        }, 300);

        // 600ms tier: lower-priority — admin badge, member list + presence
        // fan-out (this used to subscribe a presence listener PER MEMBER
        // the instant the group opened — the single biggest avoidable
        // Firebase read burst on group open, now pushed well past first
        // paint), bot suggestions, export controller, admin settings, and
        // the cross-chat preload (which by definition isn't about this
        // screen at all).
        deferredTaskHandler.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            checkAdminStatus();
            setupGroupMembersAndPresence();
            loadGroupAdminSettings();   // slow mode + anonymous posting settings
            initBotSupport();
            initExportController();
            ChatRepository.getInstance(this).preloadRecentChats(groupId);
        }, 600);

        // Fix 10: Group unread counter reset karo jab chat khulo
        // Server pe increment hota tha lekin reset call missing tha — badge badhta rehta tha
        // v1142: the chat-list row already knows the counter (live listener). Opened from a row with unread == 0 ->
        // nothing to reset, so no write + rules evaluation + server round trip per open. Notification / deep-link
        // opens carry no hint (-1) and still reset like before.
        if (currentUid != null && !currentUid.isEmpty()
                && getIntent().getLongExtra("unreadHint", -1L) != 0L) {
            FirebaseUtils.resetGroupUnread(groupId, currentUid);   // v1143: legacy counter + userGroupMeta mirror, one update
        }

        handleIncomingForward(getIntent());
    }

    /**
     * Forward payload handling — mirrors ChatActivity's forward intent
     * handling so forwarding INTO a group works the same way it does for
     * 1:1 chats. Previously this was completely missing here, so forwarding
     * a multi_media (grouped) message into a group silently dropped the
     * mediaItems / never sent — the "group media jaisa nahi dikhta" bug.
     */
    private void handleIncomingForward(Intent i) {
        if (i == null) return;
        com.callx.app.utils.ForwardHandoff.merge(i);   // v1378: heavy extras parked by ContactsActivity

        String fwdText  = i.getStringExtra("forwardText");
        String fwdType  = i.getStringExtra("forwardType");
        String fwdMedia = i.getStringExtra("forwardMedia");
        String fwdFileName = i.getStringExtra("forwardFileName");
        // ── Voice Caption on Photo — forward extras (see forwardMessage() above) ──
        String fwdVoiceUrl      = i.getStringExtra("forwardVoiceUrl");
        long   fwdVoiceDuration = i.getLongExtra("forwardVoiceDuration", 0L);
        java.util.ArrayList<String> fwdTexts     = i.getStringArrayListExtra("forwardTexts");
        java.util.ArrayList<String> fwdTypes     = i.getStringArrayListExtra("forwardTypes");
        java.util.ArrayList<String> fwdMedias    = i.getStringArrayListExtra("forwardMedias");
        java.util.ArrayList<String> fwdFileNames = i.getStringArrayListExtra("forwardFileNames");
        java.util.ArrayList<String> fwdMediaItemsJsonList = i.getStringArrayListExtra("forwardMediaItemsJsonList");
        java.util.ArrayList<String> fwdCaptionsList       = i.getStringArrayListExtra("forwardCaptionsList");
        java.util.ArrayList<String> fwdPollJsonList       = i.getStringArrayListExtra("forwardPollJsonList");
        String fwdMediaItemsJson = i.getStringExtra("forwardMediaItemsJson");
        String fwdCaption        = i.getStringExtra("forwardCaption");

        final String shareDraft = i.getStringExtra(com.callx.app.utils.ShareDispatch.EXTRA_DRAFT);
        if (shareDraft != null) {
            i.removeExtra(com.callx.app.utils.ShareDispatch.EXTRA_DRAFT);   // only once
            // Posted: runs after the saved chat draft is restored.
            binding.getRoot().post(() -> binding.etMessage.setText(shareDraft));
        }
        if (forwardAlreadyDone) {
            android.util.Log.i("FwdAlbum", "recreated screen: forward already handled");
        } else if (com.callx.app.utils.ShareDispatch.isShare(i)) {
            binding.getRoot().post(() -> dispatchExternalShare(i));
        } else if (com.callx.app.utils.InviteShare.TYPE.equals(fwdType) || "contact".equals(fwdType)) {
            binding.getRoot().post(() -> {
                Message m = buildOutgoing();
                com.callx.app.utils.InviteShare.apply(m, i);
                pushMessage(m, "contact".equals(m.type) ? "📇 " + m.contactName
                        : com.callx.app.utils.InviteShare.preview(m.text));
            });
        } else if (fwdTexts != null && !fwdTexts.isEmpty()) {
            // Multi-message forward (several separate messages forwarded at once)
            binding.getRoot().post(() -> {
                // PERF (v1044): dispatched in ONE pass (was postDelayed(idx * 150 ms) = pure dead time); order is
                // kept by a strictly increasing timestamp per message.
                final long baseTs = System.currentTimeMillis();
                final java.util.ArrayList<String> fwdItemMetaList = i.getStringArrayListExtra("forwardItemMetaList");
                for (int idx = 0; idx < fwdTexts.size(); idx++) {
                    final int fi = idx;
                    final long ts = baseTs + idx;
                    {
                        String t  = fwdTexts.get(fi);
                        String tp = fwdTypes != null && fi < fwdTypes.size() ? fwdTypes.get(fi) : "text";
                        String mu = fwdMedias != null && fi < fwdMedias.size() ? fwdMedias.get(fi) : null;
                        // #2 fix — rebuild the full gallery for a multi_media
                        // message inside a multi-select forward instead of
                        // falling through to the single-media branch (which
                        // only had the first item's URL, no mediaItems).
                        String groupJson = fwdMediaItemsJsonList != null && fi < fwdMediaItemsJsonList.size()
                                ? fwdMediaItemsJsonList.get(fi) : "";
                        Message m2 = buildOutgoing();
                        m2.timestamp = ts;
                        m2.forwardedFrom = groupName;
                        if ("multi_media".equals(tp) && com.callx.app.utils.MediaItemsJsonUtil.mediaItemsFromJson(groupJson).isEmpty()) {
                            android.util.Log.w("FwdAlbum", "receive(multi): empty list, not sent");
                            android.widget.Toast.makeText(this, "Album forward nahi hua, dobara forward karein", android.widget.Toast.LENGTH_LONG).show();
                            continue;
                        }
                        if ("multi_media".equals(tp) && groupJson != null && !groupJson.isEmpty()) {
                            m2.type = "multi_media";
                            m2.mediaItems = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsFromJson(groupJson);
                            String cap = fwdCaptionsList != null && fi < fwdCaptionsList.size()
                                    ? fwdCaptionsList.get(fi) : null;
                            m2.caption = (cap != null && !cap.isEmpty()) ? cap : null;
                            if (m2.caption != null) m2.text = m2.caption;
                            Object firstUrl = !m2.mediaItems.isEmpty() ? m2.mediaItems.get(0).get("url") : null;
                            if (firstUrl instanceof String) m2.mediaUrl = (String) firstUrl;
                            pushMessage(m2, "\uD83D\uDCF7 Photos (forwarded)");
                        } else if ("poll".equals(tp)) {
                            // Reconstruct forwarded poll from serialized JSON
                            String pollJson = fwdPollJsonList != null && fi < fwdPollJsonList.size()
                                    ? fwdPollJsonList.get(fi) : "";
                            if (pollJson != null && !pollJson.isEmpty()) {
                                try {
                                    org.json.JSONObject pj = new org.json.JSONObject(pollJson);
                                    m2.type = "poll";
                                    m2.pollQuestion = pj.optString("question", "");
                                    m2.pollAnonymous = pj.optBoolean("anonymous", false);
                                    m2.pollMultiChoice = pj.optBoolean("multiChoice", false);
                                    org.json.JSONArray opts = pj.optJSONArray("options");
                                    if (opts != null) {
                                        java.util.List<String> optList = new java.util.ArrayList<>();
                                        for (int oi = 0; oi < opts.length(); oi++) optList.add(opts.getString(oi));
                                        m2.pollOptions = optList;
                                    }
                                    m2.text = "📊 " + m2.pollQuestion + " (forwarded)";
                                    pushMessage(m2, "📊 " + m2.pollQuestion + " (forwarded)");
                                } catch (Exception ex) { /* skip malformed poll data */ }
                            }
                        } else if (com.callx.app.utils.ForwardMeta.isCard(tp)) {
                            pushMessage(m2, com.callx.app.utils.ForwardMeta.applyCard(m2, tp, t,
                                    fwdItemMetaList != null && fi < fwdItemMetaList.size() ? fwdItemMetaList.get(fi) : ""));
                        } else if ("text".equals(tp) || tp == null) {
                            m2.type = "text"; m2.text = t;
                            pushMessage(m2, t != null ? t : "");
                        } else if (mu != null && !mu.isEmpty()
                                && (!metaOf(fwdItemMetaList, fi).optString("ke").isEmpty()
                                    || !metaOf(fwdItemMetaList, fi).optString("vk").isEmpty())) {
                            org.json.JSONObject o = metaOf(fwdItemMetaList, fi);
                            m2.type = tp;
                            m2.mediaUrl = mu;
                            m2.fileName = fwdFileNames != null && fi < fwdFileNames.size() ? fwdFileNames.get(fi) : null;
                            com.callx.app.utils.ForwardMeta.applyFromJson(m2, fwdItemMetaList.get(fi));
                            SealedForward f = new SealedForward();
                            f.keyEnc = o.optString("ke", null);
                            f.sentByMe = o.optBoolean("me", false);
                            f.localPath = o.optString("lp", null);
                            f.origPartner = i.getStringExtra("forwardOriginalChatPartner");
                            f.origMsgId = o.optString("mid", null);
                            f.voiceUrl = o.optString("vu", null);
                            f.voiceKeyEnc = o.optString("vk", null);
                            f.voiceLocalPath = o.optString("vl", null);
                            if (o.optLong("vd", 0L) > 0) m2.voiceDuration = o.optLong("vd");
                            forwardSealed(m2, f);
                        } else if (mu != null && !mu.isEmpty()) {
                            m2.type = tp; m2.mediaUrl = mu;
                            m2.imageUrl = "image".equals(tp) ? mu : null;
                            m2.fileName = fwdFileNames != null && fi < fwdFileNames.size() ? fwdFileNames.get(fi) : null;
                            if (fwdItemMetaList != null && fi < fwdItemMetaList.size()) {
                                com.callx.app.utils.ForwardMeta.applyFromJson(m2, fwdItemMetaList.get(fi));
                            }
                            String preview = "image".equals(tp) ? "\uD83D\uDCF7 Photo (forwarded)"
                                           : "video".equals(tp) ? "\uD83C\uDFAC Video (forwarded)"
                                           : "audio".equals(tp) ? "\uD83C\uDFA4 Voice (forwarded)"
                                           : "\uD83D\uDCCE File (forwarded)";
                            pushMessage(m2, preview);
                        }
                    }
                }
            });
        } else if (fwdText != null && !fwdText.isEmpty() && "text".equals(fwdType)) {
            if (binding != null && binding.etMessage != null) {
                binding.etMessage.post(() -> {
                    binding.etMessage.setText(fwdText);
                    binding.etMessage.setSelection(fwdText.length());
                });
            }
        } else if ("multi_media".equals(fwdType)
                && fwdMediaItemsJson != null && !fwdMediaItemsJson.isEmpty()) {
            // #1 fix — must be checked BEFORE the generic fwdMedia branch
            // below: a multi_media message also carries m.mediaUrl as a
            // fallback (first item's url), so if this check ran after the
            // generic branch it would always win first and silently
            // downgrade the forward into a single image with no
            // mediaItems — exactly the "doesn't look like grouped media"
            // bug reported for group chats.
            binding.getRoot().post(() -> {
                Message m = buildOutgoing();
                m.type = "multi_media";
                m.mediaItems = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsFromJson(fwdMediaItemsJson);
                m.caption = fwdCaption;
                if (fwdCaption != null && !fwdCaption.isEmpty()) m.text = fwdCaption;
                android.util.Log.i("FwdAlbum", "receive: items=" + m.mediaItems.size());
                if (m.mediaItems.isEmpty()) {
                    android.widget.Toast.makeText(getApplicationContext(), "Album forward nahi hua, dobara forward karein", android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                Object firstUrl = !m.mediaItems.isEmpty() ? m.mediaItems.get(0).get("url") : null;
                if (firstUrl instanceof String) m.mediaUrl = (String) firstUrl;
                m.forwardedFrom = groupName;
                pushMessage(m, "\uD83D\uDCF7 Photos (forwarded)");
            });
        } else if ("multi_media".equals(fwdType)) {
            android.util.Log.w("FwdAlbum", "receive: list missing, not sent");
            android.widget.Toast.makeText(this, "Album forward nahi hua, dobara forward karein", android.widget.Toast.LENGTH_LONG).show();
        } else if (fwdMedia != null && !fwdMedia.isEmpty()
                && (notBlank(i.getStringExtra("forwardMediaKeyEnc"))
                    || notBlank(i.getStringExtra("forwardVoiceKeyEnc")))) {
            binding.getRoot().post(() -> {
                Message m = buildOutgoing();
                m.type = fwdType != null ? fwdType : "image";
                m.mediaUrl = fwdMedia;
                m.fileName = fwdFileName;
                m.forwardedFrom = groupName;
                com.callx.app.utils.ForwardMeta.applyFromIntent(m, i);
                SealedForward f = new SealedForward();
                f.keyEnc = i.getStringExtra("forwardMediaKeyEnc");
                f.sentByMe = i.getBooleanExtra("forwardWasSentByMe", false);
                f.localPath = i.getStringExtra("forwardMediaLocalPath");
                f.origPartner = i.getStringExtra("forwardOriginalChatPartner");
                f.origMsgId = i.getStringExtra("forwardOriginalMessageId");
                f.voiceUrl = i.getStringExtra("forwardVoiceUrl");
                f.voiceKeyEnc = i.getStringExtra("forwardVoiceKeyEnc");
                f.voiceLocalPath = i.getStringExtra("forwardVoiceLocalPath");
                long voiceMs = i.getLongExtra("forwardVoiceDuration", 0L);
                if (voiceMs > 0) m.voiceDuration = voiceMs;
                forwardSealed(m, f);
            });
        } else if (fwdMedia != null && !fwdMedia.isEmpty()) {
            binding.getRoot().post(() -> {
                Message m  = buildOutgoing();
                m.type     = fwdType != null ? fwdType : "image";
                m.mediaUrl = fwdMedia;
                m.imageUrl = "image".equals(m.type) ? fwdMedia : null;
                m.fileName = fwdFileName;
                m.forwardedFrom = groupName;
                com.callx.app.utils.ForwardMeta.applyFromIntent(m, i);   // size / placeholder / duration from frame 1
                if ("image".equals(m.type) && fwdVoiceUrl != null && !fwdVoiceUrl.isEmpty()) {
                    m.voiceUrl = fwdVoiceUrl;
                    m.voiceDuration = fwdVoiceDuration > 0 ? fwdVoiceDuration : null;
                }
                String preview = "image".equals(m.type)
                               ? (m.voiceUrl != null ? "\uD83D\uDCF7\uD83C\uDFA4 Photo (forwarded)" : "\uD83D\uDCF7 Photo (forwarded)")
                               : "video".equals(m.type) ? "\uD83C\uDFAC Video (forwarded)"
                               : "audio".equals(m.type) ? "\uD83C\uDFA4 Voice (forwarded)"
                               : "\uD83D\uDCCE File (forwarded)";
                pushMessage(m, preview);
            });
        }
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        // Left/right edge se swipe -> back. EdgeSwipeBackHelper sirf edge-zone
        // se shuru hone wale horizontal swipe ko hi consume karta hai, isliye
        // normal taps / RecyclerView scroll / swipe-to-reply untouched rehte hain.
        if (edgeSwipeBackHelper != null && edgeSwipeBackHelper.onDispatchTouchEvent(ev)) {
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyChatDisplayMode();
        }
    }

    @Override
    protected void onSaveInstanceState(@androidx.annotation.NonNull Bundle outState) {
        // v819: keep the active reply across rotation / process death (tiny snapshot only).
        com.callx.app.chat.reply.ReplySnapshot.save(outState, replyingTo);
        super.onSaveInstanceState(outState);
    }

    // v927: bubble colour feature — repaint only visible rows when the user applied new colours.
    private int bubbleColorVersionApplied = com.callx.app.utils.BubbleColorStore.sVersion;
    private void applyBubbleColorChangeIfAny() {
        final int v = com.callx.app.utils.BubbleColorStore.sVersion;
        if (v == bubbleColorVersionApplied) return;
        bubbleColorVersionApplied = v;
        binding.chatIconBar.setAccentColor(com.callx.app.chat.ui.ChatIconBarView.accentFor(this));   // mic/send circle follows the sent-bubble colour
        if (pagingAdapter != null) pagingAdapter.notifyBubbleColorChanged();
    }

    @Override
    protected void onResume() {
        super.onResume();
        com.callx.app.conversation.MediaAlbumDialog.onHostResume();
        if (stickyDateChip != null) stickyDateChip.refreshIfDayChanged();
        com.callx.app.utils.BubbleColorStore.syncUiMode(getResources().getConfiguration().uiMode);   // v930
        applyBubbleColorChangeIfAny();
        applyWallpaper();   // v1072: returning from the wallpaper preview screen (tag compare: free when unchanged)
        // Re-assert chosen display mode (system can restore bars after
        // returning from a picker / dialog / app-switch).
        final boolean fromViewer = pauseWorkDeferred;   // media viewer closed: its pause half was skipped, skip the mirror
        pauseWorkDeferred = false;
        // v1080: bars are unchanged after the viewer (shared bar state) and onWindowFocusChanged(true) re-asserts anyway
        if (!fromViewer) applyChatDisplayMode();
        if (!fromViewer) {
            if (watchingController != null) watchingController.setOurInChatScreen(true);
            onTypingStripScreenResumed();
        }

        // Grouped-media gallery (MediaViewerActivity) swipe-up-to-reply
        // handoff — see GalleryReplyBridge for why this can't be a direct
        // call from the viewer.
        if (groupId != null && pagingAdapter != null) {
            int itemIdx = com.callx.app.conversation.GalleryReplyBridge.peekItemIndex(groupId);
            String replyMsgId = com.callx.app.conversation.GalleryReplyBridge.consumeIfMatches(groupId);
            if (replyMsgId != null) {
                Message rm = pagingAdapter.findMessageById(replyMsgId);
                if (rm != null) startReply(rm, itemIdx);
            }
        }

        // #1 fix — gallery "Forward" (whole group or selected items) handoff.
        if (groupId != null && pagingAdapter != null) {
            String[] fwdMsgIdHolder = new String[1];
            java.util.List<Integer> fwdIndices =
                    com.callx.app.conversation.GalleryForwardBridge.consumeIfMatches(groupId, fwdMsgIdHolder);
            if (fwdIndices != null && fwdMsgIdHolder[0] != null) {
                Message gm = pagingAdapter.findMessageById(fwdMsgIdHolder[0]);
                if (gm != null) forwardGalleryMessage(gm, fwdIndices);
            }
        }

        // #4/#2 fix — gallery per-item delete/star/caption-edit handoff.
        if (groupId != null && pagingAdapter != null) {
            com.callx.app.conversation.GalleryItemActionBridge.PendingAction pa =
                    com.callx.app.conversation.GalleryItemActionBridge.consumeIfMatches(groupId);
            if (pa != null && pa.messageId != null) {
                Message gm = pagingAdapter.findMessageById(pa.messageId);
                if (gm != null) applyGalleryItemAction(gm, pa);
            }
        }

        // MediaViewerActivity "Edit" action handoff — view a sent/received
        // photo, tweak it in MediaEditActivity, and resend as a new
        // message (see GalleryEditBridge, and ChatActivity's matching
        // 1-1 chat handoff).
        if (groupId != null) {
            com.callx.app.conversation.GalleryEditBridge.Pending editPending =
                    com.callx.app.conversation.GalleryEditBridge.consumeIfMatches(groupId);
            if (editPending != null) {
                java.util.List<Uri> uris = new java.util.ArrayList<>();
                uris.add(Uri.parse(editPending.uri));
                uploadSequentially(uris, null,
                        editPending.caption == null || editPending.caption.isEmpty() ? null : editPending.caption,
                        0, new java.util.ArrayList<>(), editPending.isHD);
            }
        }
    }

    @Override
    protected void onDestroy() {
        // v1347: hand a playing / paused song to the app-wide player and drop every listener that points at this Activity
        if (pagingAdapter != null) pagingAdapter.onChatScreenDestroyed();
        voice.release();   // v1390
        releaseGroupUploadQueue();
        if (memberSheet != null) { memberSheet.dismiss(); memberSheet = null; }
        if (groupMoreMenu != null) groupMoreMenu.dismiss();   // v942: never leak the popup window
        chatUiEventBatcher.cancel();
        profileFlushHandler.removeCallbacks(profileFlushRunnable);   // v1125
        profileFlushHandler.removeCallbacks(presenceFlushRunnable);  // v1127
        flushGroupDraftSave();
        if (draftController != null) draftController.release();
        // PERF FIX: matching leak-safety half of switching to the shared
        // static Canvas ViewHolder pool above — same trim ChatActivity does.
        com.callx.app.conversation.MessagePagingAdapter.trimSharedCanvasPool();
        if (jankMonitor != null) { jankMonitor.detach(); jankMonitor = null; }
        // Pair with the bounded keepSynced(true) Query set on group open.
        if (messagesSyncQuery != null) {
            try { messagesSyncQuery.keepSynced(false); } catch (Exception ignored) {}
        }
        // FIX (avatar pipeline parity): stop the toolbar group-icon request
        // from GroupAvatarBinder.bind() if it's still in flight.
        com.callx.app.cache.GroupAvatarBinder.cancel(this, binding.ivPartnerAvatar);
        if (groupIconListener != null && groupId != null) {
            try { FirebaseUtils.getGroupsRef().child(groupId).child("iconUrl").removeEventListener(groupIconListener); } catch (Exception ignored) {}
            groupIconListener = null;
        }
        if (activeReadByObserver != null) { activeReadByObserver.detach(); activeReadByObserver = null; }
        infoSheetShell = null;   // v1128: never keep a never-shown Dialog (holds this Activity) past its screen
        subtitleHandler.removeCallbacks(subtitleTick);
        deferredTaskHandler.removeCallbacksAndMessages(null);
        typingHandler.removeCallbacks(stopTyping);
        if (expiryRunnable != null) expiryHandler.removeCallbacks(expiryRunnable);
        // GROUP TICK FIX v61: cancel any pending delayed read-acks so a
        // postDelayed callback never fires against a destroyed activity.
        readAckHandler.removeCallbacksAndMessages(null);
        pendingDeliveredAcks.clear(); pendingReadAcks.clear();
        deliveredAckFlushQueued = false; readAckFlushQueued = false;
        setMyTyping(false);
        if (messageQuery != null && messageListener != null)
            messageQuery.removeEventListener(messageListener);
        // GAP FIX (stale edit/delete): historyQuery is a distinct Query
        // instance (different filter params) from messageQuery — same
        // per-Query removeEventListener requirement, same leak risk if
        // skipped.
        if (historyQuery != null && historyListener != null)
            historyQuery.removeEventListener(historyListener);
        if (stopSenderKeyListener != null) stopSenderKeyListener.run();
        if (membersKeyListener != null) {
            FirebaseUtils.getGroupMembersRef(groupId).removeEventListener(membersKeyListener);
        }
        if (senderKeyHealedListener != null) {
            com.callx.app.utils.GroupE2EManager.getInstance(this)
                    .removeSenderKeyHealedListener(senderKeyHealedListener);
        }
        // PERF FIX: flush any buffered Firebase→Room writes immediately
        // instead of losing them if the debounce window hadn't fired yet.
        writeFlushHandler.removeCallbacks(writeFlushRunnable);
        if (pendingPagingRefreshRunnable != null && binding != null) {
            binding.rvMessages.removeCallbacks(pendingPagingRefreshRunnable);
            pendingPagingRefreshRunnable = null;
        }
        flushPendingRoomWrites();
        flushDiskSnapshotNow(); // v1133
        if (typingRef  != null && typingListener  != null)
            typingRef.removeEventListener(typingListener);
        if (typingReplyRef != null && typingReplyListener != null)
            typingReplyRef.removeEventListener(typingReplyListener);
        if (membersRef != null && membersListener != null)
            membersRef.removeEventListener(membersListener);
        profileFlushHandler.removeCallbacks(membersFlushRunnable);
        if (memberPresenceRef != null && memberPresenceListener != null)
            memberPresenceRef.removeEventListener(memberPresenceListener);
        if (pinnedRef != null && pinnedListener != null)
            pinnedRef.removeEventListener(pinnedListener);   // v1136
        if (watchingController != null) watchingController.release();
        if (binding.llTypingStrip != null) binding.llTypingStrip.stopDots();
        if (connMgr != null && netCallback != null) {
            try { connMgr.unregisterNetworkCallback(netCallback); } catch (Exception ignored) {}
        }
        // Feature: clean up search highlights + mention watcher
        if (searchController       != null) searchController.onDestroy();
        if (groupMentionController != null) groupMentionController.onDestroy();
        if (groupScheduledController != null) groupScheduledController.release();
        editHistoryController = null;

        // PERF FIX (thread leak): attachMediaExecutor (1 thread, scoped to
        // this Activity's attach-media flow) still gets shut down here — it
        // isn't shared, and shutdownNow() is safe for it since it's only
        // ever used synchronously during an active attach-sheet interaction,
        // not for delayed background posts.
        //
        // WHATSAPP-STYLE FIX: ioExecutor.shutdown() removed. ioExecutor is
        // now ChatIoExecutor's shared, app-lifetime pool (see field comment)
        // — the same one ChatActivity uses — and this Activity must not shut
        // it down; doing so used to race delayed posts (see the 10s
        // pruneOldMessages post in onDbReady()) and could crash with
        // RejectedExecutionException.
        if (attachSheet != null) { attachSheet.release(); attachSheet = null; }
        attachMediaExecutor.shutdownNow();

        if (groupSettingsRef != null && groupSettingsListener != null)
            groupSettingsRef.removeEventListener(groupSettingsListener);
        super.onDestroy();
    }

    /**
     * WhatsApp-level dark/light switch for group chats — mirrors
     * ChatActivity#handlePossibleNightModeChange. Manifest now declares
     * "uiMode" in configChanges for this Activity too, so a system theme
     * toggle lands here instead of destroying/recreating the screen.
     */
    @Override
    public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        com.callx.app.utils.BubbleColorStore.syncUiMode(newConfig.uiMode);   // v930: before any adapter notify
        int newNightMode = newConfig.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        if (newNightMode == lastUiNightMode) return;
        lastUiNightMode = newNightMode;
        // v1128: pre-inflated Info shell / rows carry the OLD day/night resources — drop and rebuild at idle.
        infoSheetShell = null;
        infoSheetPool = null;
        com.callx.app.conversation.info.MessageInfoBottomSheet.prewarmPool(this, getMessageInfoViewPool());
        prewarmInfoShell();
        // applyMode() is idempotent now (skips when the bars are already in that state) — day/night recolours the
        // bars, so force the re-apply here.
        com.callx.app.utils.ImmersiveModeUtils.applyMode(this,
                com.callx.app.utils.ChatDisplayModePrefs.isImmersiveMode(this), true);
        boolean isNight = newNightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES;

        applyScreenTheme();

        // v33: header + input bar keep their inflate-time colours (no recreate on uiMode), so
        // re-resolve them in place — same refresher as 1:1 ChatActivity (same ActivityChatBinding).
        if (binding != null) com.callx.app.chat.ui.ChatNightModeRefresher.refresh(this, binding);

        androidx.core.view.WindowInsetsControllerCompat insetsController =
                androidx.core.view.WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (insetsController != null) {
            insetsController.setAppearanceLightStatusBars(!isNight);
            insetsController.setAppearanceLightNavigationBars(!isNight);
        }

        // PERF: was notifyDataSetChanged() — forces a full rebind of the
        // entire message list on every theme toggle. notifyThemeChanged()
        // (added to MessagePagingAdapter alongside the same fix in
        // ChatActivity) reuses the visible-range-only payload path already
        // used for multi-select, so only on-screen bubbles (+ small
        // prefetch buffer) get re-bound.
        if (pagingAdapter != null) pagingAdapter.notifyThemeChanged();
    }

    // Media viewer is a translucent overlay: the user is still in this group. Skip the presence/typing/snapshot
    // pause work for a viewer launch (and its resume mirror); if the app is backgrounded from the viewer the
    // deferred work runs in onStop. Same scheme as ChatActivity.
    private long viewerLaunchUptimeMs;
    private boolean pauseWorkDeferred;

    @Override
    public void startActivity(Intent intent, @androidx.annotation.Nullable Bundle options) {
        if (intent != null && intent.getComponent() != null
                && intent.getComponent().getClassName().endsWith(".MediaViewerActivity")) {
            viewerLaunchUptimeMs = android.os.SystemClock.uptimeMillis();
        }
        super.startActivity(intent, options);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (pauseWorkDeferred) {
            pauseWorkDeferred = false;
            runPauseWork();
        }
        // Chat Lock: leaving a locked group re-locks it, same as 1:1 ChatActivity.
        if (groupId != null && !groupId.isEmpty()) {
            com.callx.app.lock.ChatLockGate.onHostStopped(groupId);
        }
    }

    @Override
    protected void onPause() {
        if (isRecording) com.callx.app.chatlist.ListActivity.setGroupRecording(groupId, currentUid, currentName, false);
        if (unreadDirty && groupId != null) {
            unreadDirty = false;
            FirebaseUtils.resetGroupUnread(groupId, currentUid);
        }
        final boolean toViewer = viewerLaunchUptimeMs != 0L
                && android.os.SystemClock.uptimeMillis() - viewerLaunchUptimeMs < 3000L;
        viewerLaunchUptimeMs = 0L;
        if (toViewer && !isFinishing()) {
            pauseWorkDeferred = true;
            saveScrollState();
        } else {
            runPauseWork();
        }
        super.onPause();
    }

    private void runPauseWork() {
        // v1120: remember which members' 24dp avatars are decoded, for the next cold open of this group.
        // v1127: only when a url changed (was: map copy + bitmap file writes on EVERY pause).
        if (groupId != null && memberPhotosPersistDirty && !memberPhotos.isEmpty()) {
            memberPhotosPersistDirty = false;
            com.callx.app.cache.ChatAvatarBinder.persistInlineAvatars(
                    getApplicationContext(), groupId, new HashMap<>(memberPhotos));
        }
        if (groupId != null && memberSnapDirty && !memberNames.isEmpty()) {
            memberSnapDirty = false;
            GroupMemberSnapshot.persist(getApplicationContext(), groupId, memberNames, memberRoles);
        }
        flushDiskSnapshotNow(); // v1133: debounced snapshot must hit disk before the process can die
        persistLastMessagesSnapshotFromRoom();
        // BUG FIX: same reel-share mini-preview leak as 1:1 ChatActivity —
        // the long-press peek popup's ExoPlayer is never told to stop when
        // this screen pauses (screen off / Home / app-switch / opening
        // another chat), so it kept playing audio invisibly. See
        // ReelSharePeekBridge.dismiss()'s javadoc for the full root cause.
        com.callx.app.conversation.ReelSharePeekBridge.dismiss(this);
        saveScrollState();
        typingHandler.removeCallbacks(stopTyping);
        setMyTyping(false);
        if (watchingController != null) {
            watchingController.setOurInChatScreen(false);
            watchingController.clearViewingMessage();
        }
        onTypingStripScreenPaused();
        flushGroupDraftSave();
    }

    /** Persist the latest local Room window before the process can be killed. */
    private void persistLastMessagesSnapshotFromRoom() {
        if (db == null || groupId == null || currentUid == null
                || currentUid.isEmpty()) return;
        ioExecutor.execute(() -> {
            try {
                List<MessageEntity> entities =
                        db.messageDao().getLastMessagesAsc(groupId, 20);
                List<Message> models = new ArrayList<>(entities.size());
                for (MessageEntity e : entities) models.add(entityToModel(e));
                if (!models.isEmpty()) {
                    LastMessagesCache.getInstance().seed(groupId, models);
                    LastMessagesDiskCache.saveAsync(
                            getApplicationContext(), currentUid, groupId, models);
                }
            } catch (Exception e) {
                android.util.Log.w(TAG, "group snapshot on pause failed", e);
            }
        });
    }

    // ── Draft persistence (DraftStore via the shared ChatDraftController) ──
    private String draftKey() {
        return groupId != null ? "group_" + groupId : null;
    }

    private com.callx.app.chat.ui.ChatDraftController draftController() {
        if (draftController == null && groupId != null && binding != null && binding.etMessage != null) {
            draftController = new com.callx.app.chat.ui.ChatDraftController(this, draftKey(), binding.etMessage);
        }
        return draftController;
    }

    private void scheduleGroupDraftSave() {
        final com.callx.app.chat.ui.ChatDraftController dc = draftController;
        if (dc != null) dc.onTextChanged();
    }

    /** Flushes the latest group draft immediately when the screen pauses (no-op when unchanged). */
    private void flushGroupDraftSave() {
        final com.callx.app.chat.ui.ChatDraftController dc = draftController;
        if (dc != null) dc.flush();
    }

    private void restoreGroupDraft() {
        final com.callx.app.chat.ui.ChatDraftController dc = draftController();
        if (dc == null) return;
        dc.restore(binding.chatIconBar, binding.cvInputCapsule, groupDraftRestoreCallback);
    }

    private final com.callx.app.chat.ui.ChatDraftController.RestoreCallback groupDraftRestoreCallback =
            new com.callx.app.chat.ui.ChatDraftController.RestoreCallback() {
        @Override public void onHasText() { /* group icon bar state is guarded inside setHasText */ }
        @Override public void onRestoredSilently(@NonNull String draft) {
            // Always silent: no "typing…" to the group, no watcher pass — even for long / URL drafts.
            if (draft.length() > MAX_MESSAGE_LENGTH - 200) updateGroupCharCount(binding.etMessage.getText());
            if (urlSignalIndexOf(binding.etMessage.getText()) >= 0) {
                android.os.Looper.myQueue().addIdleHandler(() -> { refreshLinkPreviewForField(); return false; });
            }
        }
    };

    // ─────────────────────────────────────────────────────────────────────
    // NETWORK MONITORING (Task 5)
    // ─────────────────────────────────────────────────────────────────────

    // ── Disappearing Messages — Expiry Cleanup ────────────────────────────
    private void scheduleExpiryCleanup() {
        expiryRunnable = new Runnable() {
            @Override public void run() {
                if (db == null) return;
                ioExecutor.execute(() -> {
                    int deleted = db.messageDao().deleteExpiredMessages(System.currentTimeMillis());
                    if (deleted > 0) deleteExpiredFromFirebase();
                });
                expiryHandler.postDelayed(this, 30_000L);
            }
        };
        expiryHandler.post(expiryRunnable);
    }

    private void deleteExpiredFromFirebase() {
        if (groupMessagesRef == null) return;
        long nowMs = System.currentTimeMillis();
        groupMessagesRef.orderByChild("expiresAt").endAt(nowMs)
                .addListenerForSingleValueEvent(new com.google.firebase.database.ValueEventListener() {
                    @Override public void onDataChange(@androidx.annotation.NonNull com.google.firebase.database.DataSnapshot snap) {
                        for (com.google.firebase.database.DataSnapshot child : snap.getChildren()) {
                            Object raw = child.child("expiresAt").getValue();
                            if (raw instanceof Long && (Long) raw > 0 && (Long) raw <= nowMs) {
                                child.getRef().removeValue();
                            }
                        }
                    }
                    @Override public void onCancelled(@androidx.annotation.NonNull com.google.firebase.database.DatabaseError e) {}
                });
    }

    private com.callx.app.conversation.OutboxBannerController outboxBanner;

    private void setupNetworkMonitor() {
        outboxBanner = new com.callx.app.conversation.OutboxBannerController(binding.getRoot(), this, groupId);
        com.callx.app.conversation.OutboxProgressBinder.bind(this, () -> pagingAdapter);
        resumeOrphanedUploads();   // v1135
        connMgr = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (connMgr == null) return;

        boolean online = isOnline();
        updateOfflineBanner(!online);
        updateSendButtonState(online);   // v17

        // v1527: default network + real changes only
        netCallback = com.callx.app.conversation.ChatNetworkWatcher.register(connMgr, online, nowOnline -> {
            if (isDestroyed() || binding == null) return;
            updateOfflineBanner(!nowOnline);
            updateSendButtonState(nowOnline);   // v17
            if (pagingAdapter != null) pagingAdapter.refreshUploadGates();
            if (nowOnline) retryPendingMessages();   // v17
        });
        if (online) binding.getRoot().post(() -> { if (!isDestroyed()) retryPendingMessages(); });
    }

    private boolean isOnline() {
        if (connMgr == null) return true;
        Network active = connMgr.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities caps = connMgr.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    // PERF: tv_offline_banner is behind a ViewStub in activity_chat.xml
    // (see layout_offline_banner.xml) — only inflated the first time the
    // device actually goes offline, instead of on every chat screen open.
    private void updateOfflineBanner(boolean offline) {
        if (binding == null || outboxBanner == null) return;
        outboxBanner.setOffline(offline);
    }

    // ─────────────────────────────────────────────────────────────────────
    // TOOLBAR
    // ─────────────────────────────────────────────────────────────────────

    // ── Header group photo (resolved from the group itself when the launching intent did not carry it) ──
    private ValueEventListener groupIconListener;
    private String boundHeaderPhoto;

    private void applyHeaderPhoto(@Nullable String url) {
        if (url == null) url = "";
        if (url.equals(boundHeaderPhoto == null ? "" : boundHeaderPhoto)) return;   // nothing new: no rebind
        boundHeaderPhoto = url;
        groupPhoto = url.isEmpty() ? null : url;                                      // group-call intent reuses it
        if (url.isEmpty()) {
            com.callx.app.cache.GroupAvatarBinder.cancel(this, binding.ivPartnerAvatar);
            binding.ivPartnerAvatar.setImageResource(com.callx.app.core.R.drawable.ic_group);
        } else {
            com.callx.app.cache.GroupAvatarBinder.bind(this, binding.ivPartnerAvatar, url,
                    com.callx.app.cache.GroupAvatarBinder.TIER_TOOLBAR, com.callx.app.core.R.drawable.ic_group);
        }
    }

    /** Room first: instant and works offline (GroupInfoActivity / the live listener below keep it fresh). */
    private void loadGroupHeaderPhoto() {
        final String gid = groupId;
        AppBgExecutor.execute(() -> {
            try {
                final GroupEntity e = AppDatabase.getInstance(getApplicationContext()).groupDao().getGroup(gid);
                if (e != null && e.iconUrl != null && !e.iconUrl.isEmpty()) {
                    runOnUiThread(() -> { if (!isDestroyed() && boundHeaderPhoto == null) applyHeaderPhoto(e.iconUrl); });
                }
            } catch (Throwable ignored) { /* Firebase listener still resolves it */ }
        });
    }

    /** One tiny listener on groups/{id}/iconUrl (a single string): first value fills the header, later ones update it. */
    private void watchGroupHeaderPhoto() {
        if (groupId == null || groupIconListener != null) return;
        groupIconListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot s) {
                if (isDestroyed()) return;
                final String url = s.getValue(String.class);
                applyHeaderPhoto(url);
                final String gid = groupId;
                if (url != null && !url.isEmpty()) {
                    AppBgExecutor.execute(() -> {          // keep Room warm so the next open is instant even offline
                        try {
                            final AppDatabase db = AppDatabase.getInstance(getApplicationContext());
                            GroupEntity e = db.groupDao().getGroup(gid);
                            if (e == null) { e = new GroupEntity(); e.id = gid; e.name = groupName; }
                            if (url.equals(e.iconUrl)) return;
                            e.iconUrl = url;
                            e.syncedAt = System.currentTimeMillis();
                            db.groupDao().insertGroup(e);
                        } catch (Throwable ignored) { }
                    });
                }
            }
            @Override public void onCancelled(@NonNull DatabaseError e) { }
        };
        FirebaseUtils.getGroupsRef().child(groupId).child("iconUrl").addValueEventListener(groupIconListener);
    }

    private void setupToolbar() {
        // Custom WhatsApp-style header
        binding.btnBack.setOnClickListener(v -> {
            if (pagingAdapter != null && pagingAdapter.isInMultiSelectMode()) {
                pagingAdapter.exitMultiSelectMode();
                hideMultiSelectBar();
            } else {
                finish();
            }
        });
        if (groupName != null) {
            binding.chatHeaderText.setName(groupName);
        }
        binding.ivPartnerAvatar.setOnClickListener(v -> {
            Intent i = new Intent(this, GroupInfoActivity.class);
            i.putExtra("groupId", groupId);
            startActivity(i);
        });
        if (groupPhoto != null && !groupPhoto.isEmpty()) {
            // FIX (avatar pipeline parity): was a flat .override(720, 720) —
            // a 720x720 decode for a 32dp toolbar circle. Now routes through
            // GroupAvatarBinder: tier-bucketed responsive CDN URL + L2/L3
            // reuse (see GroupAvatarBinder class doc).
            com.callx.app.cache.GroupAvatarBinder.bind(this, binding.ivPartnerAvatar, groupPhoto,
                    com.callx.app.cache.GroupAvatarBinder.TIER_TOOLBAR, com.callx.app.core.R.drawable.ic_group);
            boundHeaderPhoto = groupPhoto;   // the live listener's first value must not rebind the same image
        } else {
            // v1064: layout no longer has a default android:src (saves a vector->Bitmap build on every open when a photo exists)
            binding.ivPartnerAvatar.setImageResource(com.callx.app.core.R.drawable.ic_group);
            // Most entry points (new group, notification, deep link, search) pass no "groupPhoto" extra, so the
            // header had no picture. Resolve it ourselves: Room cache (instant / offline), then live from Firebase.
            loadGroupHeaderPhoto();
        }
        watchGroupHeaderPhoto();   // also follows later icon changes while the chat is open

        // v1061: group header = back circle + name pill + menu circle (same floating header as 1:1, minus the
        // two call circles). Group voice/video call moved into the ⋮ menu so the feature is not lost.
        binding.headerActions.setCallsVisible(false);   // v1062: only the ⋮ circle remains (voice/video live in the menu)

        // v942: prebuilt + pre-measured popup (was: new PopupMenu + 12 m.add(...) on EVERY tap).
        // v1062 PERF: menu is built lazily on the first ACTION_DOWN on ⋮ (≈100 ms before the tap completes) instead
        // of at idle on every group open. Role-dependent rows are applied there too, so any re-measure happens on
        // DOWN and the tap only calls show().
        binding.headerActions.setOnActionDownListener(action -> prepareGroupMoreMenu());
        binding.headerActions.setOnActionClickListener(action -> prepareGroupMoreMenu().show());
        // v33: draw the other day/night mode's icons off the UI thread, once per process,
        // so the first theme flip does not have to do it on the main thread.
        if (!com.callx.app.chat.ui.ChatNightModeRefresher.isWarmed()) {
            final android.content.Context appCtx = getApplicationContext();
            final com.callx.app.chat.ui.ChatIconBarView iconBar = binding.chatIconBar;
            final int viewOnceSize = Math.round(22f * getResources().getDisplayMetrics().density);
            final Executor io = ioExecutor;
            android.os.Looper.myQueue().addIdleHandler(() -> {
                io.execute(() -> com.callx.app.chat.ui.ChatNightModeRefresher
                        .prewarmOppositeTheme(appCtx, iconBar, viewOnceSize));
                return false;
            });
        }
        // Idle work is now only the OFF-main-thread warm-up — no view building.
        android.os.Looper.myQueue().addIdleHandler(() -> {
            if (!isFinishing() && !isDestroyed()) {
                com.callx.app.chat.ui.ChatMoreMenu.warm(this, groupId);
            }
            return false;   // one-shot
        });
    }

    /** Builds the menu if needed and syncs role-dependent rows (setVisible only re-measures if something flipped). */
    private com.callx.app.chat.ui.ChatMoreMenu prepareGroupMoreMenu() {
        final com.callx.app.chat.ui.ChatMoreMenu m = ensureGroupMoreMenu();
        m.setVisible(R.id.menu_rename, canEditGroupInfo());
        m.setVisible(R.id.menu_admin_panel, isAdmin);
        m.setVisible(R.id.menu_bot_settings, isAdmin);
        m.setVisible(R.id.action_edit_wallpaper,
                com.callx.app.utils.ChatWallpaperManager.get(this).getEffectiveWallpaper(groupId) != null);
        return m;
    }

    private com.callx.app.chat.ui.ChatMoreMenu groupMoreMenu;

    private com.callx.app.chat.ui.ChatMoreMenu ensureGroupMoreMenu() {
        if (groupMoreMenu != null) return groupMoreMenu;
        // same order the old PopupMenu produced (by its `order` argument)
        final int[] ids = {
                R.id.menu_group_voice_call, R.id.menu_group_video_call,
                R.id.menu_group_info, R.id.menu_group_settings, R.id.menu_invite, R.id.menu_starred,
                R.id.action_chat_customization, R.id.action_edit_wallpaper, R.id.action_chat_privacy, R.id.menu_admin_panel,
                R.id.menu_rename, R.id.menu_bot_settings, R.id.action_export_chat, R.id.action_chat_backup,
                R.id.action_display_mode };
        final String[] titles = {
                "Voice Call", "Video Call",
                "Group Info", "Group Settings", "Invite Link",
                "Starred Messages", "Chat Customization", "Edit Wallpaper", "Chat Privacy",
                "Admin Panel", "Rename Group", "Bot Commands",
                "Export Chat", "Backup Chat", "Display Mode" };
        groupMoreMenu = new com.callx.app.chat.ui.ChatMoreMenu(this, binding.headerActions, ids, titles,
                id -> handleGroupMenuAction(id));
        groupMoreMenu.arrange(new Object[]{
                R.id.menu_group_info, R.id.menu_group_settings, R.id.menu_invite, R.id.menu_starred,
                new Object[]{"Calls", R.id.menu_group_voice_call, R.id.menu_group_video_call},
                new Object[]{"Customize", R.id.action_chat_customization, R.id.action_edit_wallpaper,
                        R.id.action_display_mode},
                new Object[]{"Manage group", R.id.menu_admin_panel, R.id.menu_rename, R.id.menu_bot_settings},
                new Object[]{"More", R.id.action_chat_privacy, R.id.action_export_chat, R.id.action_chat_backup}});
        groupMoreMenu.style(new Object[]{
                R.id.menu_group_voice_call, com.callx.app.chat.R.drawable.ic_phone,
                R.id.menu_group_video_call, com.callx.app.chat.R.drawable.ic_video_call,
                R.id.menu_group_info, com.callx.app.chat.R.drawable.ic_info,
                R.id.menu_group_settings, com.callx.app.chat.R.drawable.ic_media_edit_adjust,
                R.id.menu_invite, com.callx.app.chat.R.drawable.ic_group_add,
                R.id.menu_starred, com.callx.app.chat.R.drawable.ic_star_outline,
                R.id.action_chat_customization, com.callx.app.chat.R.drawable.ic_wp_palette,
                R.id.action_edit_wallpaper, com.callx.app.chat.R.drawable.ic_wp_gallery,
                R.id.action_display_mode, com.callx.app.chat.R.drawable.ic_input_expand,
                R.id.action_chat_privacy, com.callx.app.chat.R.drawable.ic_shield,
                R.id.menu_admin_panel, com.callx.app.chat.R.drawable.ic_admin_panel,
                R.id.menu_rename, com.callx.app.chat.R.drawable.ic_edit,
                R.id.menu_bot_settings, com.callx.app.chat.R.drawable.ic_bot,
                R.id.action_export_chat, com.callx.app.chat.R.drawable.ic_share_reel,
                R.id.action_chat_backup, com.callx.app.chat.R.drawable.ic_media_edit_download,
                "Calls", com.callx.app.chat.R.drawable.ic_phone,
                "Customize", com.callx.app.chat.R.drawable.ic_wp_palette,
                "Manage group", com.callx.app.chat.R.drawable.ic_admin_panel,
                "More", com.callx.app.chat.R.drawable.ic_more_vert});
        return groupMoreMenu;
    }

    private void startGroupCall(boolean isVideo) {
        String callId = "gcall_" + groupId + "_" + System.currentTimeMillis();
        Intent i = new Intent().setClassName(this, "com.callx.app.group.GroupCallActivity");
        i.putExtra("gcall_group_id",   groupId);
        i.putExtra("gcall_group_name", groupName);
        i.putExtra("gcall_group_icon", groupPhoto != null ? groupPhoto : "");
        i.putExtra("gcall_call_id",    callId);
        i.putExtra("gcall_is_video",   isVideo);
        i.putExtra("gcall_is_caller",  true);
        startActivity(i);
    }

    // ─────────────────────────────────────────────────────────────────────
    // FIX #7 — PAGING 3: RecyclerView + Adapter
    // ─────────────────────────────────────────────────────────────────────

    private com.callx.app.chat.performance.ChatJankMonitor jankMonitor;

    private AdaptiveChatScrollPolicy messageScrollPolicy() {
        if (messageScrollPolicy == null) {
            messageScrollPolicy = new AdaptiveChatScrollPolicy(this);
        }
        return messageScrollPolicy;
    }

    private void applyAdaptiveMessageRecyclerBudget(int scrollState, int flingVelocity) {
        if (binding == null || binding.rvMessages == null) return;
        // v612: debug-only JankStats; null in release builds.
        if (jankMonitor != null) jankMonitor.onScrollState(scrollState);
        RecyclerView.LayoutManager raw = binding.rvMessages.getLayoutManager();
        if (raw instanceof LinearLayoutManager) {
            int prefetch = messageScrollPolicy().initialPrefetchCount(
                    scrollState, flingVelocity);
            if (prefetch != lastAdaptivePrefetchCount) {
                ((LinearLayoutManager) raw).setInitialPrefetchItemCount(prefetch);
                lastAdaptivePrefetchCount = prefetch;
            }
        }
        int cacheSize = messageScrollPolicy().itemViewCacheSize(scrollState);
        if (cacheSize != lastAdaptiveCacheSize) {
            binding.rvMessages.setItemViewCacheSize(cacheSize);
            lastAdaptiveCacheSize = cacheSize;
        }
    }

    private void setupPagingRecyclerView() {
        pagingAdapter = new MessagePagingAdapter(currentUid, true /* isGroup */);
        pagingAdapter.setVoiceGroupId(groupId);   // v1489: mini-player strip -> back to this group
        // WhatsApp-style group-sender avatar (see MessageBubbleCanvasView's
        // GROUP_AVATAR_* fields): wire the SAME live memberPhotos map
        // setupGroupMembersAndPresence()'s listeners already keep updated —
        // reference passed once here, no extra network/DB call and no
        // re-wiring needed on every presence update since the adapter reads
        // through this same map instance at bind time.
        pagingAdapter.setGroupMemberPhotos(memberPhotos);
        // Pre-build the member sheet when the UI thread is idle so even the first name/avatar tap is instant.
        // Delayed so it never competes with the first message load / first frames.
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() ->
                android.os.Looper.myQueue().addIdleHandler(() -> {
                    if (!isFinishing() && !isDestroyed() && memberSheet == null) {
                        try { buildMemberSheet(); } catch (Throwable ignored) {}
                    }
                    return false;
                }), 600L);
        // v1129: live names too — the bubble name row shows the member's current name (rename = live update).
        pagingAdapter.setGroupMemberNames(memberNames);

        // Batch prefetch on open: the moment the FIRST non-empty page lands,
        // warm every visible member's avatar in one go (see
        // MessagePagingAdapter#prefetchSenderAvatars) so the first
        // bind/scroll is a cache hit, not one network round-trip per row.
        // One-shot — later photo arrivals trigger the same warm themselves
        // (onMemberPhotosChanged), and if the member photos haven't synced
        // yet at this point that path picks it up when they do.
        final kotlin.jvm.functions.Function0<kotlin.Unit>[] avatarWarmHolder =
                new kotlin.jvm.functions.Function0[1];
        avatarWarmHolder[0] = () -> {
            if (pagingAdapter != null && pagingAdapter.getItemCount() > 0) {
                pagingAdapter.removeOnPagesUpdatedListener(avatarWarmHolder[0]);
                pagingAdapter.prefetchSenderAvatars();
            }
            return kotlin.Unit.INSTANCE;
        };
        pagingAdapter.addOnPagesUpdatedListener(avatarWarmHolder[0]);

        pagingAdapter.setActionListener(new MessagePagingAdapter.ActionListener() {
            @Override public void onReply(Message m)               { startReply(m); }
            @Override public void onDelete(Message m)              { confirmDelete(m); }
            @Override public void onRetry(Message m)               { retryGroupMessage(m); }
            @Override public void onReact(Message m, String emoji) { sendReaction(m, emoji); }
            @Override public void onReactionTap(Message m)         { showGroupReactedUsers(m); }
            @Override public void onStar(Message m)                { starredController.toggleStar(m); }
            @Override public void onCopy(Message m)                { copyText(m); }
            @Override public void onTranslate(Message m)           { translateMessage(m); }
            @Override public void onForward(Message m)             { forwardMessage(m); }
            @Override public void onPollVote(Message m, int idx)   { getPollController().castVote(m, idx); }
            @Override public void onPollToggleClose(Message m)    { getPollController().toggleClosed(m); }
            @Override public void onEdit(Message m) {
                if (editHistoryController != null) editHistoryController.editMessage(m);
            }
            @Override public void onShowEditHistory(Message m) {
                if (editHistoryController != null) editHistoryController.showHistory(m);
            }
            @Override public void onNavigateToOriginal(String messageId) {
                scrollToMessageId(messageId);
            }
            @Override public void onGroupSenderAvatarClick(Message m) {
                if (m.senderId == null || m.senderId.isEmpty()) return;
                // Tap now opens a small member sheet (View photo / Messages
                // from … / Mention) instead of going straight to the photo
                // viewer — "View photo" is the first row and opens the same
                // DialogFullscreenHelper viewer as before.
                showMemberActionSheet(m);
            }
            @Override public void onGroupSenderNameClick(Message m) {
                if (m.senderId == null || m.senderId.isEmpty()) return;
                showMemberActionSheet(m);
            }
            @Override public void onPollVotersTap(Message m) {
                getPollController().showVoters(m);
            }
            @Override public void onGroupSenderAvatarLongClick(Message m) {
                if (m.senderId == null || m.senderId.isEmpty() || groupMentionController == null) return;
                String name = memberNames != null ? memberNames.get(m.senderId) : null;
                if (name == null || name.isEmpty()) name = m.senderName;
                if (name == null || name.isEmpty()) return;
                groupMentionController.insertMention(name);
            }
        });

        // Multi-select: selection bar show/hide
        pagingAdapter.setMultiSelectListener(count -> {
            if (count > 0) {
                showMultiSelectBar(count);
                if (count == 1) prepareInfoForSelection(); else cancelInfoPrep();
            } else {
                hideMultiSelectBar();
                cancelInfoPrep();
            }
        });

        // PERF: Custom LinearLayoutManager — overrides calculateExtraLayoutSpace()
        // to pre-layout 1.5× a full screen worth of items beyond each edge.
        //
        // Why 1.5× instead of 1× (like 1:1 ChatActivity)?
        //   Group chats have more varied bubble heights (sender name label, group
        //   avatars, system messages) so the average item is taller and fewer items
        //   fit on screen. A fast fling therefore races through the pre-laid area
        //   faster than in 1:1 chat. 1.5× gives the prefetch thread enough runway
        //   to inflate the next batch before the viewport reaches it.
        //
        // Why calculateExtraLayoutSpace() instead of the deprecated setExtraLayoutSpace()?
        //   setExtraLayoutSpace() was deprecated in RecyclerView 1.2.0 and calls through
        //   to calculateExtraLayoutSpace() internally anyway. The override is the correct
        //   modern API and avoids the compile-time deprecation warning.
        //
        // [0] = extra space BEFORE the first visible item (for reverse-scroll buffer).
        // [1] = extra space AFTER  the last  visible item (primary scroll-forward buffer).
        LinearLayoutManager llm = new LinearLayoutManager(this) {
            @Override
            protected void calculateExtraLayoutSpace(@NonNull RecyclerView.State state,
                                                     @NonNull int[] extraLayoutSpace) {
                int screenHeight = getResources().getDisplayMetrics().heightPixels;
                // Use the same adaptive RAM/network/velocity budget as 1:1
                // chat. Group rows are taller, so only an actual fast fling
                // earns the larger runway.
                int flingVelocity = 0;
                if (binding.rvMessages instanceof com.callx.app.chat.performance.FastFlingRecyclerView) {
                    flingVelocity = Math.abs(((com.callx.app.chat.performance.FastFlingRecyclerView)
                            binding.rvMessages).getLastFlingVelocityY());
                }
                float extraMultiplier = messageScrollPolicy().layoutMultiplier(
                        binding.rvMessages.getScrollState(), flingVelocity);
                int extra = (int) (screenHeight * extraMultiplier);
                extraLayoutSpace[0] = extra;
                extraLayoutSpace[1] = extra;
            }
        };
        llm.setStackFromEnd(true);
        llm.setInitialPrefetchItemCount(
                messageScrollPolicy().initialPrefetchCount(
                        RecyclerView.SCROLL_STATE_IDLE, 0));
        binding.rvMessages.setLayoutManager(llm);
        // PERF: build the 4 bubble-drawable combos now, before the first
        // layout pass — see ChatThemeManager.preWarm() for why.
        com.callx.app.utils.ChatThemeManager.get(this).preWarm(this);
        // PERF: same touch-slop fix as 1:1 ChatActivity — RV defaults to
        // TOUCH_SLOP_PAGING (ViewPager-tuned, larger tolerance before a touch
        // is recognized as a scroll). TOUCH_SLOP_DEFAULT matches ListView/ScrollView
        // and makes group-chat scroll start responding a few ms earlier per swipe.
        binding.rvMessages.setScrollingTouchSlop(RecyclerView.TOUCH_SLOP_DEFAULT);
        binding.rvMessages.setAdapter(pagingAdapter);
        // v813: swipe-to-reply in group chat too — same engine as 1:1 (reply fires on finger
        // RELEASE past the trigger; swiping back to the resting spot before lifting = no reply).
        final java.util.AbstractList<Message> swipeMessages = new java.util.AbstractList<Message>() {
            @Override public Message get(int index) { return pagingAdapter.peek(index); }
            @Override public int size() { return pagingAdapter.getItemCount(); }
        };
        final com.callx.app.chat.gesture.SwipeReplyHandler swipeHandler = new com.callx.app.chat.gesture.SwipeReplyHandler(this,
                        swipeMessages,
                        currentUid,
                        (message, adapterPosition) -> {
                            // v1446 PERF: swipe analytics removed (WorkManager enqueue + Firebase batch write per swipe)
                            startReply(message);
                        }).setGate(this::canSwipeReplyNow);
        swipeHandler.attachTo(binding.rvMessages);

        // PERF (v905): inflate the lazy reply-bar stub while the app is idle, so the first
        // swipe-to-reply doesn't pay for the inflate in the release frame. It stays GONE.
        binding.rvMessages.postDelayed(() -> android.os.Looper.myQueue().addIdleHandler(() -> {
            if (!isFinishing() && !isDestroyed() && binding != null) {
                ensureReplyBarViews();
                swipeHandler.prewarm(binding.rvMessages); // v1412: no addView + layout on the first touch (parity with 1:1)
            }
            return false;
        }), 1200L);
        // v819: TalkBack / switch-access "Reply" action on every replyable row (same rules as swipe).
        com.callx.app.chat.gesture.ReplyAccessibility.attach(binding.rvMessages,
                new com.callx.app.chat.gesture.ReplyAccessibility.Host() {
                    @Override public Message messageAt(int pos) {
                        return pos < 0 || pos >= pagingAdapter.getItemCount()
                                ? null : pagingAdapter.peek(pos);
                    }
                    @Override public boolean canReply() { return canSwipeReplyNow(); }
                    @Override public void reply(Message m) { startReply(m); }
                });
        // v819: re-show the reply that was active before the activity was recreated.
        {
            Message rm = com.callx.app.chat.reply.ReplySnapshot.restore(stateToRestoreReplyFrom);
            stateToRestoreReplyFrom = null;
            if (rm != null) showReply(rm, -1, false);
        }
        // PERF: fixed-size RV, large view cache, shared RecycledViewPool
        binding.rvMessages.setHasFixedSize(true);
        jankMonitor = com.callx.app.chat.performance.ChatJankMonitor.attachIfEnabled(this, "group");
        applyAdaptiveMessageRecyclerBudget(RecyclerView.SCROLL_STATE_IDLE, 0);
        // PERF FIX: was `new RecyclerView.RecycledViewPool()` — a fresh pool
        // local to this activity, so a second chat (1:1 or another group)
        // opened in the same process could never reuse already-warm Canvas
        // ViewHolders from this one. Switched to the shared/static pool —
        // same one ChatActivity uses — so Canvas ViewHolders are reused
        // across every open chat screen instead of being paid for again.
        // See trimSharedCanvasPool() call added to onDestroy() below for the
        // matching leak-safety half of this change.
        RecyclerView.RecycledViewPool groupPool = MessagePagingAdapter.getSharedCanvasPool();
        // v612: same shared table as 1:1 chat (raise-only). Group used to write 10 over
        // 1:1's 18 on this shared pool, trimming warm holders — see configureSharedPool().
        MessagePagingAdapter.configureSharedPool(this, groupPool);
        binding.rvMessages.setRecycledViewPool(groupPool);
        // PERF FIX: 1:1 ChatActivity warms the pool with a few
        // TYPE_CANVAS_SENT/RECEIVED holders before the user's first scroll
        // (see warmUpRecycledViewPool() doc) — group chat never called this,
        // so its first fling always paid onCreateViewHolder() cost mid-gesture.
        // Posted (not inline) so it runs after the current cold-open frame.
        final RecyclerView.RecycledViewPool warmPool = groupPool;
        binding.rvMessages.post(() ->
                pagingAdapter.warmUpRecycledViewPool(binding.rvMessages, warmPool, 6));
        // PERF: scroll-ahead image preloading — same helper/size as 1:1
        // ChatActivity, keeps cache-key size consistent with bind().
        // v3 ULTRA-ADVANCED: window bumped 8 -> 14, same reasoning as
        // ChatActivity — see that call site's comment. Group chat's rows
        // are taller on average, so the faster boosted glide races through
        // this window even quicker than in 1:1 chat.
        com.callx.app.utils.ChatMediaPreloader.attach(this, binding.rvMessages, 200, 200, 14,
                position -> {
                    Message m = pagingAdapter.peek(position);
                    if (m == null || m.type == null) return null;
                    switch (m.type) {
                        case "image":
                        case "gif":
                        case "sticker":
                        case "video":
                            return (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty())
                                    ? m.thumbnailUrl
                                    : m.mediaUrl;
                        default:
                            return null;
                    }
                }, position -> pagingAdapter.preloadAlbumAt(this, position)); // v1057: album cells at their real decode size
        com.callx.app.chat.performance.SwipeOptimizer.disableChangeAnimations(binding.rvMessages);
        binding.rvMessages.setItemAnimator(null);
        binding.rvMessages.setNestedScrollingEnabled(false);
        // PERF OPT: same three micro-opts as 1:1 ChatActivity
        // Rubber-band overscroll: native GPU stretch on Android 12+, lightweight
        // manual translateY bounce on older APIs (see RubberBandEdgeEffectFactory).
        binding.rvMessages.setOverScrollMode(android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        binding.rvMessages.setEdgeEffectFactory(new com.callx.app.chat.performance.RubberBandEdgeEffectFactory());
        binding.rvMessages.setLayerType(android.view.View.LAYER_TYPE_NONE, null);
        binding.rvMessages.setSaveEnabled(false);
        // v1444 PERF: same touch/fling tracking as ChatActivity. A genuine finger-driven drag/fling earns the
        // hardware layer and pauses Glide; the short programmatic new-message reveal settle never does.
        binding.rvMessages.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull android.view.MotionEvent e) {
                int action = e.getActionMasked();
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    isUserTouchOnMessages = true;
                } else if (action == android.view.MotionEvent.ACTION_UP
                        || action == android.view.MotionEvent.ACTION_CANCEL) {
                    isUserTouchOnMessages = false;
                }
                return false; // observe only
            }
        });
        if (binding.rvMessages instanceof com.callx.app.chat.performance.FastFlingRecyclerView) {
            ((com.callx.app.chat.performance.FastFlingRecyclerView) binding.rvMessages)
                    .setOnUserFlingListener(boostedVelocityY -> isBoostedUserFlingActive = true);
            ((com.callx.app.chat.performance.FastFlingRecyclerView) binding.rvMessages)
                    .setOnFlingSlowedListener(() -> { // slow tail of the glide: load images now
                        if (isFinishing() || isDestroyed()) return;
                        com.bumptech.glide.Glide.with(GroupChatActivity.this).resumeRequestsRecursive();
                        com.callx.app.utils.LinkPreviewFetcher.setScrolling(false);
                    });
        }

        if (binding.tvStickyDateHeader != null) {
            stickyDateChip = new com.callx.app.conversation.StickyDateChip(
                    binding.rvMessages, binding.tvStickyDateHeader, pagingAdapter);
        }
        binding.rvMessages.addOnScrollListener(new RecyclerView.OnScrollListener() {
            // PERF ADV #4: velocity tracking for MessagePagingAdapter's
            // link-preview thumbnail prefetch — mirrors ChatActivity's own
            // wiring of the same adapter method.
            private long lastLinkPreviewPrefetchTimeMs = 0L;

            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (stickyDateChip != null) stickyDateChip.onScrolled(dy);
                LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
                if (lm == null) return;
                int lastVis = lm.findLastVisibleItemPosition();
                int total   = pagingAdapter.getItemCount();
                boolean atBottom = tailLoaded && lastVis >= total - 3;
                isUserAtBottom = atBottom;
                if (currentKeysetSource != null) {
                    currentKeysetSource.setRefreshAtLatest(atBottom);
                }
                if (atBottom) {
                    if (pendingNewMsgCount != 0
                            || MessageHighlightAnimator.isShowing(binding.fabBackToLatest)
                            || MessageHighlightAnimator.isShowing(binding.tvNewMessagesIndicator)) {
                        pendingNewMsgCount = 0;
                        hideNewMessagesIndicator();
                        MessageHighlightAnimator.hideIndicator(binding.fabBackToLatest);
                    }
                } else if (dy < 0) {
                    maybeShowFab(rv, lastVis, total);
                }
                if (lastVis >= 0) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    long dt = lastLinkPreviewPrefetchTimeMs == 0L ? 0L : (now - lastLinkPreviewPrefetchTimeMs);
                    float velocity = (dt > 0) ? Math.abs(dy) / (float) dt : 0f;
                    lastLinkPreviewPrefetchTimeMs = now;
                    pagingAdapter.prefetchLinkPreviews(GroupChatActivity.this, lastVis + 1, velocity);
                }
            }

            @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                if (stickyDateChip != null) stickyDateChip.onScrollStateChanged(newState);
                int flingVelocity = 0;
                if (rv instanceof com.callx.app.chat.performance.FastFlingRecyclerView) {
                    flingVelocity = Math.abs(
                            ((com.callx.app.chat.performance.FastFlingRecyclerView) rv)
                                    .getLastFlingVelocityY());
                }
                applyAdaptiveMessageRecyclerBudget(newState, flingVelocity);
                // v1444 PERF (ported from ChatActivity): pause Glide only for a real finger-driven drag/fling (incl. the
                // boosted coast after finger-up), resume ONLY on IDLE. The old code resumed on DRAGGING (decodes while
                // the list was still moving) and paused on every SETTLING (froze image bubbles on the programmatic
                // new-message auto-scroll -> flicker).
                if (isFinishing() || isDestroyed()) return;
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    isBoostedUserFlingActive = false;   // v1596: no HARDWARE layer while scrolling (as in ChatActivity)
                }
                if ((isUserTouchOnMessages || isBoostedUserFlingActive)
                        && (newState == RecyclerView.SCROLL_STATE_SETTLING
                        || newState == RecyclerView.SCROLL_STATE_DRAGGING)) {
                    com.bumptech.glide.Glide.with(GroupChatActivity.this).pauseRequestsRecursive();
                    com.callx.app.utils.LinkPreviewFetcher.setScrolling(true);
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    com.bumptech.glide.Glide.with(GroupChatActivity.this).resumeRequestsRecursive();
                    com.callx.app.utils.LinkPreviewFetcher.setScrolling(false);
                }
                if (pagingAdapter != null) pagingAdapter.setRecyclerViewScrollState(newState);
                if (newState != RecyclerView.SCROLL_STATE_IDLE) return;
                if (watchingController == null) return;
                LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
                if (lm == null) return;
                int pos = lm.findLastCompletelyVisibleItemPosition();
                if (pos < 0) pos = lm.findLastVisibleItemPosition();
                if (pos < 0 || pos >= pagingAdapter.getItemCount()) return;
                com.callx.app.models.Message m = pagingAdapter.peek(pos);
                if (m != null && "date_separator".equals(m.type) && pos > 0) m = pagingAdapter.peek(pos - 1);
                if (m == null || "date_separator".equals(m.type)) return;
                String mid = m.messageId != null ? m.messageId : m.id;
                watchingController.publishViewingMessage(mid);
            }
        });

        // "Back to latest" FAB + "New Messages" indicator setup
        if (binding.fabBackToLatest != null) {
            binding.fabBackToLatest.setOnClickListener(v -> jumpToLatest());
        }
        if (binding.tvNewMessagesIndicator != null) {
            binding.tvNewMessagesIndicator.setOnClickListener(v -> jumpToLatest());
        }
        pagingAdapter.addLoadStateListener(states -> {
            if (currentKeysetSource != null   // static warm-cache pages say nothing about the tail
                    && !(states.getSource().getRefresh() instanceof LoadState.Loading)) {
                tailLoaded = states.getSource().getAppend().getEndOfPaginationReached();
            }
            return null;
        });
        pagingAdapter.addOnPagesUpdatedListener(() -> {
            final int n = pagingAdapter.getItemCount();
            if (tailLoaded && n > 0) {
                final com.callx.app.models.Message last = pagingAdapter.peek(n - 1);
                if (last != null && last.timestamp != null) newestSeenTs = Math.max(newestSeenTs, last.timestamp);
            }
            if (scrollToEndPending && currentKeysetSource != null && currentKeysetSource.isAtTail()
                    && pagingAdapter.getItemCount() > 0) {
                scrollToEndPending = false;
                tailLoaded = true;
                binding.rvMessages.scrollToPosition(pagingAdapter.getItemCount() - 1);
            }
            return kotlin.Unit.INSTANCE;
        });

        // Auto-scroll when new message arrives at tail
        pagingAdapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            @Override public void onItemRangeInserted(int positionStart, int itemCount) {
                super.onItemRangeInserted(positionStart, itemCount);
                if (!firstPageRendered) {
                    firstPageRendered = true;
                }
                int total2 = pagingAdapter.getItemCount();
                if (!initialScrollDone && total2 > 0) {
                    initialScrollDone = true;
                    for (int i = 0; i < total2; i++) {
                        com.callx.app.models.Message m = pagingAdapter.peek(i);
                        if (m != null && m.timestamp != null) newestSeenTs = Math.max(newestSeenTs, m.timestamp);
                    }
                    binding.rvMessages.post(() -> restoreScrollOrGoToUnread());
                    // BUG FIX (cold-open big-bubble race): see asyncTextEnabled's
                    // javadoc in MessagePagingAdapter — keep text-precompute
                    // synchronous until the first page has actually settled.
                    binding.rvMessages.postDelayed(
                            () -> pagingAdapter.asyncTextEnabled = true, 400L);
                    return;
                }
                if (!initialScrollDone) return;
                int total = pagingAdapter.getItemCount();
                // AUTO-SCROLL DISABLED — see ChatActivity's onItemRangeInserted
                // comment. New inserts never force-scroll, regardless of
                // bottom state; user taps the "↓ N new messages" indicator/FAB.
                int othersCount = 0;
                for (int i = positionStart; i < Math.min(positionStart + itemCount, total); i++) {
                    com.callx.app.models.Message m = pagingAdapter.peek(i);
                    if (m != null && m.senderId != null && !m.senderId.equals(currentUid)
                            && m.timestamp != null && m.timestamp > newestSeenTs) {
                        othersCount++;
                    }
                }
                for (int i = positionStart; i < Math.min(positionStart + itemCount, total); i++) {
                    com.callx.app.models.Message m = pagingAdapter.peek(i);
                    if (m != null && m.timestamp != null) newestSeenTs = Math.max(newestSeenTs, m.timestamp);
                }
                if (othersCount > 0 && !isUserAtBottom) {
                    pendingNewMsgCount += othersCount;
                    updateNewMessagesIndicator(pendingNewMsgCount);
                }
            }
        });

        // Shimmer: hide on first load, show on loading
        pagingAdapter.addLoadStateListener(states -> {
            LoadState refresh = states.getRefresh();
            if (refresh instanceof LoadState.Loading) {
                if (binding.rvMessages.getVisibility() == View.GONE) {
                    binding.shimmerContainer.startShimmer();
                    binding.shimmerContainer.setVisibility(View.VISIBLE);
                }
            } else {
                binding.shimmerContainer.stopShimmer();
                binding.shimmerContainer.setVisibility(View.GONE);
                binding.rvMessages.setVisibility(View.VISIBLE);
            }
            return null;
        });
    }

    // ─────────────────────────────────────────────────────────────────────
    // FIX #7 — PAGING 3: Pager → LiveData → Adapter
    // Room PagingSource auto-invalidates on insert → no manual invalidate needed
    // ─────────────────────────────────────────────────────────────────────

    /** DB ready hone ke baad Room Paging start karo + buffered events flush karo. */
    // v1489: "jump_msg_id" (mini-player strip tap) -> open the group AT that bubble (same path as a reply-quote tap).
    private String pendingJumpMsgId;
    private long pendingJumpTs;   // v1490: > 0 -> the first pager attach is centred on this message

    private void takeJumpExtra(Intent it) {
        if (it == null) return;
        final String id = it.getStringExtra("jump_msg_id");
        if (id == null || id.isEmpty()) return;
        pendingJumpTs = it.getLongExtra("jump_ts", 0L);
        it.removeExtra("jump_msg_id");
        it.removeExtra("jump_ts");
        pendingJumpMsgId = id;
    }

    private void scheduleJumpWhenLoaded() {
        if (pendingJumpMsgId == null || pagingAdapter == null || binding == null) return;
        if (pagingAdapter.getItemCount() > 0) { runPendingJump(); return; }
        final kotlin.jvm.functions.Function0<kotlin.Unit>[] h = new kotlin.jvm.functions.Function0[1];
        h[0] = () -> {
            if (pagingAdapter.getItemCount() > 0) {
                pagingAdapter.removeOnPagesUpdatedListener(h[0]);
                if (binding != null) runPendingJump();   // v1491: synchronous, same pass as the diff
            }
            return kotlin.Unit.INSTANCE;
        };
        pagingAdapter.addOnPagesUpdatedListener(h[0]);
    }

    private void runPendingJump() {
        final String id = pendingJumpMsgId;
        if (id == null || isFinishing() || isDestroyed() || binding == null || pagingAdapter == null) return;
        pendingJumpMsgId = null;
        pendingJumpTs = 0L;
        isUserAtBottom = false;
        final int pos = pagingAdapter.positionOfMessage(id);   // v1491: indexed, no peek() scan / 200-600ms retries
        if (pos >= 0) {
            com.callx.app.chat.ui.MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
            com.callx.app.chat.ui.MessageHighlightAnimator.scrollCentered(binding.rvMessages, pos);
            com.callx.app.chat.ui.MessageHighlightAnimator.flashWhenLaidOut(binding.rvMessages, pos);
        } else {
            scrollToMessageId(id);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        final String gid = intent.getStringExtra("groupId");
        if (gid == null || gid.equals(groupId)) { takeJumpExtra(intent); scheduleJumpWhenLoaded(); }
    }

    private void onGroupDbReady() {
        if (isFinishing() || isDestroyed()) return;
        retryAllStuckGroupMessages();   // the key may have arrived while this group was closed
        takeJumpExtra(getIntent());
        scheduleJumpWhenLoaded();

        // Keep both the in-memory and process-death snapshots current even
        // when this open receives no Firebase replay (pure offline reopen).
        ioExecutor.execute(() -> {
            if (db == null) return;
            List<MessageEntity> entities =
                    db.messageDao().getLastMessagesAsc(groupId, 20);
            List<Message> models = new ArrayList<>(entities.size());
            for (MessageEntity e : entities) models.add(entityToModel(e));
            if (!models.isEmpty()) {
                LastMessagesCache.getInstance().seed(groupId, models);
                LastMessagesDiskCache.saveAsync(
                        getApplicationContext(), currentUid, groupId, models);
            }
        });

        // ── Edit History Controller ────────────────────────────────────────
        editHistoryController = new com.callx.app.conversation.controllers.MessageEditHistoryController(
                new com.callx.app.conversation.controllers.ChatActivityDelegate() {
                    @Override public android.app.Activity getActivity() { return GroupChatActivity.this; }
                    @Override public String getCurrentUid() { return currentUid; }
                    @Override public com.callx.app.db.AppDatabase getDb() { return db; }
                    @Override public java.util.concurrent.Executor getIoExecutor() { return ioExecutor; }
                    @Override public com.google.firebase.database.DatabaseReference getMessagesRef() { return groupMessagesRef; }
                    @Override public void showToast(String msg) { runOnUiThread(() -> android.widget.Toast.makeText(GroupChatActivity.this, msg, android.widget.Toast.LENGTH_SHORT).show()); }
                    @Override public String getChatId() { return groupId; }
                    @Override public String getPartnerUid() { return null; }
                    @Override public String getCurrentName() { return currentName; }
                    // getBinding() returns null — MessageEditHistoryController does not call it
                    @Override public com.callx.app.chat.databinding.ActivityChatBinding getBinding() { return null; }
                    @Override public boolean isBlocked() { return false; }
                    @Override public boolean isOnline() { return GroupChatActivity.this.isOnline(); }
                    @Override public void pushMessage(com.callx.app.models.Message m, String preview) { GroupChatActivity.this.pushMessage(m, preview); }
                    @Override public com.callx.app.models.Message buildOutgoing() { return GroupChatActivity.this.buildOutgoing(); }
                    @Override public void launchPollCreator() {}
                    // SearchDelegate extras — not used by MessageEditHistoryController
                    @Override public void runOnMain(Runnable r) { runOnUiThread(r); }
                    @Override public com.callx.app.conversation.MessagePagingAdapter getPagingAdapter() { return pagingAdapter; }
                    @Override public boolean queueLocalEditWrite(com.callx.app.models.Message m) {
                        if (m == null || m.id == null) return false;
                        GroupChatActivity.this.queueRoomWrite(m, false); // coalesced Room txn, no structural refresh
                        return true;
                    }
                    @Override public void navigateToMessage(String messageId) { scrollToMessageId(messageId); }
                    @Override public boolean severPagingIfAtBottom() {
                        return GroupChatActivity.this.severPagingIfAtBottom();
                    }
                    @Override public void reanchorPagingToBottom() {
                        GroupChatActivity.this.reanchorPagingToBottom();
                    }
                    @Override public void queueMarkRead(String messageId) { /* group: handled by GroupChatActivity */ }
                    // ── Remaining ChatActivityDelegate stubs (unused by MessageEditHistoryController) ──
                    @Override public String getPartnerName() { return ""; }
                    @Override public String getPartnerPhoto() { return ""; }
                    @Override public String getPartnerThumb() { return ""; }
                    @Override public boolean isMuted() { return false; }
                    @Override public void setMuted(boolean m) {}
                    @Override public void setBlocked(boolean b) {}
                    @Override public boolean isPartnerPermaBlockedMe() { return false; }
                    @Override public void setPartnerPermaBlockedMe(boolean v) {}
                    @Override public boolean isIPermaBlockedPartner() { return false; }
                    @Override public void setIPermaBlockedPartner(boolean v) {}
                    @Override public boolean isRecording() { return false; }
                    @Override public void setRecording(boolean r) {}
                    @Override public void invalidateMenu() {}
                    @Override public void clearReply() {}
                    @Override public void startReply(com.callx.app.models.Message m) {}
                    @Override public void activateReplyDirect(com.callx.app.models.Message m) {}
                    @Override public void navigateToOriginal(String messageId) {}
                    @Override public String getCurrentReplyTargetId() { return null; }
                    @Override public androidx.fragment.app.FragmentManager getSupportFragmentManager() { return GroupChatActivity.this.getSupportFragmentManager(); }
                    @Override public void refreshScreenTheme() {}
                    @Override public void refreshWallpaper() {}
                    @Override public void launchWallpaperPicker() {}
                    @Override public void onWallpaperImagePicked(android.net.Uri uri) {}
                    @Override public void launchContactSharePicker() {}
                    @Override public void launchLocationSharePicker() {}
                    @Override public void firebasePushMessage(com.callx.app.models.Message m, String key, String preview) {}
                    // Local-first media send — backed by the group's own pipeline (see uploadAndSend()).
                    @Override public String insertLocalPendingMedia(com.callx.app.models.Message m) { return insertLocalPendingMediaGroup(m); }
                    @Override public void finalizeMediaMessage(com.callx.app.models.Message m, String preview) {
                        if (m != null && m.id != null) finishForegroundMediaUpload(m, preview);
                    }
                    @Override public void markMediaFailed(String messageId) { markGroupMediaFailed(messageId); }
                });

        // ── Group Scheduled Send Controller (v1369: lazy, Room-driven) ─────
        // No Firebase listener and no controller allocation on open: one local COUNT on IO,
        // and the controller is only built if this group has a pending scheduled row.
        {
            final String schedGroupId = groupId, schedUid = currentUid;
            if (schedGroupId != null && schedUid != null) {
                if (com.callx.app.conversation.controllers.ScheduledPendingIndex.isLoadedFor(schedUid)) {
                    if (com.callx.app.conversation.controllers.ScheduledPendingIndex.has(schedGroupId)) {
                        getGroupScheduledController().init();
                    }
                } else {
                    ioExecutor.execute(() -> {
                        com.callx.app.conversation.controllers.ScheduledPendingIndex
                                .load(db.scheduledMessageDao(), schedUid);
                        if (com.callx.app.conversation.controllers.ScheduledPendingIndex.has(schedGroupId)) {
                            runOnUiThread(() -> {
                                if (!isFinishing() && !isDestroyed()) getGroupScheduledController().init();
                            });
                        }
                    });
                }
            }
        }
        // The shared composer exposes its clock action right away; the controller is created on first use.
        binding.chatIconBar.setScheduleAvailable(true);

        observePagedMessages();
        // Pending Firebase events (jo pehle se aa chuke hain) ek transaction mein flush karo
        writeFlushHandler.removeCallbacks(writeFlushRunnable);
        flushPendingRoomWrites();
        // Background cleanup — DB guaranteed non-null yahan.
        // BUG FIX (same as ChatActivity): yeh DELETE query immediately chalti
        // thi har group chat open pe, jo messages table invalidate kar deti
        // thi aur Paging3 ko force-reload karaati thi — har baar visible
        // "reload" dikhta tha chahe data already cached ho. Ab 10s baad.
        // GAP FIX (#3 — offline history loss): and no longer unconditional —
        // see ChatActivity's twin comment. Only prunes under real storage
        // pressure, and down to a much more generous floor when it does.
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            com.callx.app.repository.ChatRepository repo =
                    com.callx.app.repository.ChatRepository.getInstance(getApplicationContext());
            repo.pruneOldMessagesIfLowStorage(getApplicationContext(), groupId, 2000);
            // ULTRA-OPT — same unconditional-but-generous hard cap as
            // ChatActivity's twin call; see pruneOldMessagesIfOverHardCap's doc.
            repo.pruneOldMessagesIfOverHardCap(groupId,
                    com.callx.app.repository.ChatRepository.LOCAL_MESSAGE_HARD_CAP);
        }, 10_000L
        );
    }

    private MediatorLiveData<PagingData<Message>> pagingMediator;
    private LiveData<PagingData<Message>> currentPagingLiveSource;
    // Compound (timestamp,id) keyset source currently owned by the live Pager.
    // Room invalidates it after a transaction; keeping the reference also
    // lets an explicit message jump carry its viewport anchor forward.
    private volatile com.callx.app.db.paging.MessageKeysetPagingSource currentKeysetSource;
    private Runnable pendingPagingRefreshRunnable;
    private static final long PAGING_REFRESH_DEBOUNCE_MS = 180L;

    private void observePagedMessages() {
        // The old group path counted rows and passed (count - 1) into Room's
        // Integer/OFFSET PagingSource. On a large group that made SQLite walk
        // past the whole history just to open at the latest messages.
        // MessageKeysetPagingSource's null refresh key already means "latest
        // page", so no count query or pager re-attachment is needed.
        pagingMediator = new MediatorLiveData<>();
        pagingMediator.observe(this, pagingData -> pagingAdapter.submitData(getLifecycle(), pagingData));
        attachFreshBottomAnchoredPager();
    }

    /**
     * Paints the process-local/disk snapshot before the Room Pager exists.
     * Date separators are added here too, so the cached list is structurally identical
     * to the first Room generation.
     */
    private void seedInstantRenderFromCache() {
        takeJumpExtra(getIntent());
        if (pendingJumpMsgId != null && pendingJumpTs > 0L) return;   // v1490: seeding would flash the bottom, then jump
        if (groupId == null || pagingAdapter == null
                || !LastMessagesCache.getInstance().has(groupId)) return;
        List<Message> cached = LastMessagesCache.getInstance().get(groupId);
        if (!cached.isEmpty()) {
            pagingAdapter.submitData(getLifecycle(),
                    PagingData.from(com.callx.app.conversation.DaySeparators.insert(cached)));
        }
    }

    private void attachFreshBottomAnchoredPager() {
        takeJumpExtra(getIntent());
        if (pendingJumpMsgId != null && pendingJumpTs > 0L) {
            // v1490: opened from the mini-player strip -> first generation is centred on the playing bubble (no 2nd load)
            isUserAtBottom = false;
            openWindowPending = true;   // v1491: small window around the bubble (same as 1:1)
            attachPagerWithKey(new MessageCursor(pendingJumpTs, pendingJumpMsgId));
            return;
        }
        attachPagerWithKey(null);
    }

    /** Creates a keyset Pager, optionally centered on an exact message cursor. */
    private boolean openWindowPending;   // v1491: first generation of a strip jump
    private static final int JUMP_WINDOW_BEFORE = 15, JUMP_WINDOW_AFTER = 30;

    private void attachPagerWithKey(@Nullable MessageCursor initialKey) {
        if (isFinishing() || isDestroyed() || binding == null || pagingMediator == null) return;
        if (currentPagingLiveSource != null) pagingMediator.removeSource(currentPagingLiveSource);
        Pager<MessageCursor, MessageEntity> pager = new Pager<>(
                new PagingConfig(PAGE_SIZE, PREFETCH_DIST, false,
                        openWindowPending ? JUMP_WINDOW_BEFORE + JUMP_WINDOW_AFTER : INITIAL_LOAD, MAX_PAGED_ITEMS),
                initialKey,
                () -> {
                    com.callx.app.db.paging.MessageKeysetPagingSource source =
                            new com.callx.app.db.paging.MessageKeysetPagingSource(
                                    db.messageDao(), groupId, PAGE_SIZE);
                    com.callx.app.db.paging.MessageKeysetPagingSource previous =
                            currentKeysetSource;
                    if (previous != null) {
                        source.seedLastKnownAnchor(previous.getLastKnownAnchor());
                        source.seedLastKnownBeforeCount(previous.getLastKnownBeforeCount());
                    }
                    source.setRefreshAtLatest(isUserAtBottom);
                    if (openWindowPending) {   // v1491: must follow the seeding above
                        openWindowPending = false;
                        source.setOpenWindow(JUMP_WINDOW_BEFORE, JUMP_WINDOW_AFTER);
                    }
                    currentKeysetSource = source;
                    return source;
                }
        );
        currentPagingLiveSource = androidx.lifecycle.Transformations.map(
                PagingLiveData.getLiveData(pager),
                pagingData -> com.callx.app.conversation.DaySeparators.insert(
                        PagingDataTransforms.map(pagingData, ioExecutor, GroupChatActivity::entityToModel))
        );
        pagingMediator.addSource(currentPagingLiveSource, pagingMediator::setValue);
    }

    private boolean severPagingIfAtBottom() {
        return currentKeysetSource != null;
    }

    /**
     * Refresh only after a structural Room write (new/deleted row). Status,
     * reaction, edit and receipt callbacks patch the loaded row directly in
     * MessagePagingAdapter and never invalidate the whole keyset window.
     */
    private void reanchorPagingToBottom() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread(this::reanchorPagingToBottom);
            return;
        }
        if (binding == null || isFinishing() || isDestroyed()) return;
        if (pendingPagingRefreshRunnable == null) {
            pendingPagingRefreshRunnable = () -> {
                pendingPagingRefreshRunnable = null;
                if (isFinishing() || isDestroyed()) return;
                com.callx.app.db.paging.MessageKeysetPagingSource source =
                        currentKeysetSource;
                if (source != null) {
                    source.setRefreshAtLatest(isUserAtBottom);
                    source.invalidate();
                }
            };
        }
        binding.rvMessages.removeCallbacks(pendingPagingRefreshRunnable);
        binding.rvMessages.postDelayed(
                pendingPagingRefreshRunnable, PAGING_REFRESH_DEBOUNCE_MS);
    }

    // ─────────────────────────────────────────────────────────────────────
    // FIX #7 — FIREBASE REAL-TIME LISTENER (delta-sync into Room)
    // ─────────────────────────────────────────────────────────────────────

    private void startRealtimeListener() {
        // DB query MUST run on a background thread — Room forbids main-thread access.
        ioExecutor.execute(() -> {
            MessageCursor cursor = CacheManager.getInstance(this).getLastSyncCursor(groupId);
            runOnUiThread(() -> attachFirebaseListener(cursor));
        });
    }

    /**
     * v1683: reads members/{me}/joinedAt BEFORE any message is processed, so history from before the join is
     * recognised. The value is cached, so later opens (and offline opens) do not wait.
     */
    private void attachFirebaseListener(MessageCursor cursor) {
        final android.content.SharedPreferences prefs = getSharedPreferences("group_joined_at", MODE_PRIVATE);
        final String prefKey = currentUid + "_" + groupId;
        final long cached = prefs.getLong(prefKey, -1L);
        if (cached >= 0) {
            myJoinedAt = cached;
            attachMessageListeners(cursor);
        }
        FirebaseUtils.getGroupMembersRef(groupId).child(currentUid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot s) {
                        Object v = s.child("joinedAt").getValue();
                        if (v == null) v = s.child("addedAt").getValue(); // members added by older builds
                        myJoinedAt = v instanceof Number ? ((Number) v).longValue() : 0L;
                        prefs.edit().putLong(prefKey, myJoinedAt).apply();
                        if (isFinishing() || isDestroyed()) return;
                        if (cached < 0) attachMessageListeners(cursor);
                        purgePreJoinPlaceholders();
                    }
                    @Override public void onCancelled(DatabaseError e) {
                        if (cached < 0 && !isFinishing() && !isDestroyed()) attachMessageListeners(cursor);
                    }
                });
    }

    /** True for a message sent before we joined that we cannot open: WhatsApp does not show these either. */
    private boolean isUnreadablePreJoin(Message m) {
        if (myJoinedAt <= 0 || m.timestamp == null
                || m.timestamp >= myJoinedAt - JOIN_CLOCK_SKEW_MS) return false;
        return com.callx.app.utils.GroupE2EManager.WAITING_FOR_KEY_MARKER.equals(m.text)
                || com.callx.app.utils.GroupE2EManager.DECRYPT_FAILED_MARKER.equals(m.text);
    }

    /** Removes placeholders already saved by earlier builds. Readable history is never touched. */
    private void purgePreJoinPlaceholders() {
        if (db == null || myJoinedAt <= 0) return;
        final long before = myJoinedAt - JOIN_CLOCK_SKEW_MS;
        ioExecutor.execute(() -> {
            try {
                java.util.List<String> ids = db.messageDao().getMarkerIdsBefore(groupId, before,
                        java.util.Arrays.asList(
                                com.callx.app.utils.GroupE2EManager.WAITING_FOR_KEY_MARKER,
                                com.callx.app.utils.GroupE2EManager.DECRYPT_FAILED_MARKER));
                if (ids.isEmpty()) return;
                if (ids.size() > 500) ids = ids.subList(0, 500); // SQLite bind limit; rest go next open
                db.messageDao().deleteByIdList(ids);
                LastMessagesCache warm = LastMessagesCache.getInstance();
                for (String id : ids) warm.removeMessage(groupId, id);
                scheduleDiskSnapshot();
            } catch (Exception e) {
                android.util.Log.w(TAG, "purgePreJoinPlaceholders failed", e);
            }
        });
    }

    /**
     * v1683: keeps Sender Keys in step with membership while the chat is open. Before this, someone who joined
     * while we had the group open got our key only when we reopened it.
     */
    private void watchMembersForKeys() {
        if (membersKeyListener != null) return;
        final com.callx.app.utils.GroupE2EManager keys =
                com.callx.app.utils.GroupE2EManager.getInstance(this);
        final String gid = groupId;
        // v1685: Firebase replays every member on attach. Collect the burst and do ONE sync, not one per member.
        final java.util.Set<String> joined = new java.util.HashSet<>(); // main thread only
        final boolean[] left = { false };
        final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable sync = () -> {
            final java.util.List<String> batch = new ArrayList<>(joined);
            final boolean someoneLeft = left[0];
            joined.clear();
            left[0] = false;
            ioExecutor.execute(() -> {
                boolean added = keys.noteMembersAdded(gid, batch);
                if (added || someoneLeft) keys.ensureGroupCrypto(gid, currentUid, null);
            });
        };
        membersKeyListener = new com.google.firebase.database.ChildEventListener() {
            private void schedule() {
                handler.removeCallbacks(sync);
                handler.postDelayed(sync, 300);
            }
            @Override public void onChildAdded(DataSnapshot s, String prev) {
                final String uid = s.getKey();
                if (uid == null || uid.equals(currentUid)) return;
                joined.add(uid);
                schedule();
            }
            @Override public void onChildRemoved(DataSnapshot s) {
                left[0] = true; // rotates our key
                schedule();
            }
            @Override public void onChildChanged(DataSnapshot s, String p) {}
            @Override public void onChildMoved(DataSnapshot s, String p) {}
            @Override public void onCancelled(DatabaseError e) {}
        };
        FirebaseUtils.getGroupMembersRef(gid).addChildEventListener(membersKeyListener);
    }

    private void attachMessageListeners(MessageCursor cursor) {
        if (probe != null) probe.mark("Listener attached");
        com.callx.app.db.CardRepair.run(this, groupId, groupMessagesRef);
        if (messageQuery != null && messageListener != null) {
            messageQuery.removeEventListener(messageListener);
        }
        // GAP FIX (#1 — true server cursor): see ChatActivity#attachFirebaseListener
        // for the full reasoning; same seq-preferred/timestamp-fallback logic.
        Query query;
        // LIVE-DELIVERY FIX: live listener never depends on server seq (see
        // ChatActivity#attachFirebaseListener). seq only filters in isAfterSyncCursor.
        if (cursor != null) {
            query = groupMessagesRef.orderByChild("timestamp").startAt((double) cursor.timestamp);
        } else {
            query = groupMessagesRef.orderByChild("timestamp").limitToLast(INITIAL_LOAD);
        }
        messageQuery = query;

        messageListener = new ChildEventListener() {
            @Override public void onChildAdded(DataSnapshot s, String prev) {
                // v1132: the CustomClassMapper conversion (reflection) no longer runs on the main thread — it used to
                // run once per message of the open burst right here. DataSnapshot is immutable, so it is handed to the
                // sender-sharded decrypt executor as-is; per-sender FIFO (Sender Key ratchet) is preserved because the
                // shard key is the same senderId string, and parse+decrypt happen in submission order on that shard.
                final String key = s.getKey();
                if (key == null) return;
                final Object sid = s.child("senderId").getValue();
                com.callx.app.utils.E2eeDecryptExecutor.execute(sid instanceof String ? (String) sid : null, () -> {
                    final Message m = s.getValue(Message.class);
                    if (m == null) return;
                    m.id = key;
                    if (cursor != null && !isAfterSyncCursor(m, cursor)) return;
                    // PERF FIX (v_jank3): decryptIncomingGroupTextIfNeeded() does real crypto (Sender Key decrypt);
                    // runs here, off the UI thread. Also prewarms the Linkify cache so bindMessage() never has to run
                    // link-regex on the UI thread.
                    final long t0 = System.nanoTime();
                    decryptIncomingGroupTextIfNeeded(m);
                    if (probe != null) { probe.decrypted(t0); probe.mark("First server message"); }
                    if (isUnreadablePreJoin(m)) return; // v1683: sent before we joined
                    com.callx.app.conversation.MessagePagingAdapter.prewarmLinkifyCache(m);
                    // New rows must keep their structural-refresh semantics;
                    // only subsequent updates for the same ID are keyed.
                    chatUiEventBatcher.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        boolean visible = pagingAdapter != null
                                && pagingAdapter.applyRealtimeUpdate(m);
                        queueRoomWrite(m, !visible);
                        if (!visible) noteMessageBeyondWindow(m);
                        markRead(m);
                    });
                });
            }
            @Override public void onChildChanged(DataSnapshot s, String prev) {
                final String key = s.getKey();
                if (key == null) return;
                // PERF (edit path): echo of OUR OWN edit is recognised on the main thread before any decrypt hop.
                // v1132: only a message with a local edit mark can be such an echo, so only then is the snapshot
                // parsed here (rare); every other change is parsed off-main like onChildAdded.
                if (pagingAdapter != null && pagingAdapter.hasLocalEditMark(key)) {
                    final Message m = s.getValue(Message.class);
                    if (m == null) return;
                    m.id = key;
                    if (pagingAdapter.isRedundantEditEcho(m)) {
                        chatUiEventBatcher.postForMessage(m.id, () -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (pagingAdapter != null) pagingAdapter.applyRealtimeUpdate(m);
                        });
                        return;
                    }
                    com.callx.app.utils.E2eeDecryptExecutor.execute(m.senderId, () -> processChangedMessage(m));
                    return;
                }
                final Object sid = s.child("senderId").getValue();
                com.callx.app.utils.E2eeDecryptExecutor.execute(sid instanceof String ? (String) sid : null, () -> {
                    final Message m = s.getValue(Message.class);
                    if (m == null) return;
                    m.id = key;
                    processChangedMessage(m);
                });
            }
            @Override public void onChildRemoved(DataSnapshot s) {
                String key = s.getKey();
                if (key == null) return;
                // PERF FIX: buffer the removal so it coalesces with the rest
                // of the burst into one Room transaction.
                pendingUpserts.remove(key);
                pendingRemovals.add(key);
                pendingStructuralPagingRefresh = true;
                scheduleWriteFlush();
            }
            @Override public void onChildMoved(DataSnapshot s, String p) {}
            @Override public void onCancelled(DatabaseError e) {}
        };
        query.addChildEventListener(messageListener);
        attachHistoryWatcher();
    }

    /**
     * GAP FIX (stale edit/delete): see historyQuery field doc above. Bounded
     * to the last HISTORY_WATCH_WINDOW messages so a long-running group
     * doesn't hold an unbounded live socket open. onChildAdded is
     * intentionally a no-op — messageQuery and the cold delta/backfill paths
     * already own inserts; this listener exists only to catch edits/removals
     * Firebase wouldn't otherwise report to a cursor-bound query.
     */
    private void attachHistoryWatcher() {
        if (historyQuery != null && historyListener != null) {
            historyQuery.removeEventListener(historyListener);
        }
        historyQuery = groupMessagesRef.orderByChild("timestamp").limitToLast(HISTORY_WATCH_WINDOW);
        Query hQuery = historyQuery;

        historyListener = new ChildEventListener() {
            @Override public void onChildAdded(DataSnapshot s, String prev) {
                // No-op by design — see method doc.
            }
            @Override public void onChildChanged(DataSnapshot s, String prev) {
                // v1136: was s.getValue(Message.class) (reflection) ON THE MAIN THREAD for every change of the last
                // 200 messages — and every member's delivered/read tick is a change — followed by a full Room upsert
                // with no receipt-only shortcut. Now identical to messageListener.onChildChanged: parse on the
                // sender's decrypt shard, then processChangedMessage() (redundant-echo + receipt-only shortcuts,
                // coalesced Room write).
                final String key = s.getKey();
                if (key == null) return;
                final Object sid = s.child("senderId").getValue();
                com.callx.app.utils.E2eeDecryptExecutor.execute(sid instanceof String ? (String) sid : null, () -> {
                    final Message m = s.getValue(Message.class);
                    if (m == null) return;
                    m.id = key;
                    processChangedMessage(m);
                });
            }
            @Override public void onChildRemoved(DataSnapshot s) {
                String key = s.getKey();
                if (key == null) return;
                pendingUpserts.remove(key);
                pendingRemovals.add(key);
                pendingStructuralPagingRefresh = true;
                scheduleWriteFlush();
            }
            @Override public void onChildMoved(DataSnapshot s, String p) {}
            @Override public void onCancelled(DatabaseError e) {}
        };
        hQuery.addChildEventListener(historyListener);
    }

    /**
     * GROUP E2EE: decrypts m.text in place if it's one of our Sender Key
     * envelopes. Called right after a Message comes off the group Firebase
     * listener, before it ever reaches Room or the adapter — so bubble
     * rendering, forwarding, export, etc. only ever see plaintext, exactly
     * like the 1:1 ChatActivity#decryptIncomingIfNeeded() equivalent.
     * No-op for non-text messages and for plaintext (unencrypted) text.
     */
    private void decryptIncomingGroupTextIfNeeded(Message m) {
        if (m == null) return;
        decryptIncomingGroupText(m);
        decryptIncomingGroupReplyThumb(m);   // after the text: sender encrypts text first, thumbnail second
        com.callx.app.conversation.MessagePagingAdapter.prewarmReplyThumb(m.replyToThumbBase64); // v923 (no-op if null/encrypted-failed)
    }

    /** Swaps the Sender-Key-encrypted reply-quote thumbnail back to plain base64 (own echo -> cached plaintext). */
    private void decryptIncomingGroupReplyThumb(Message m) {
        final String t = m.replyToThumbBase64;
        if (t == null || m.id == null || !com.callx.app.utils.GroupE2EManager.isEncrypted(t)) return;
        final com.callx.app.utils.GroupE2EManager gm = com.callx.app.utils.GroupE2EManager.getInstance(this);
        final String key = m.id + ":rt";
        if (m.senderId != null && m.senderId.equals(currentUid)) {
            m.replyToThumbBase64 = gm.takeOwnPlaintext(key);   // null if evicted -> no thumb
            return;
        }
        String pt = gm.decryptGroupMessage(t, groupId, m.senderId, key);
        boolean bad = pt == null
                || com.callx.app.utils.GroupE2EManager.DECRYPT_FAILED_MARKER.equals(pt)
                || com.callx.app.utils.GroupE2EManager.WAITING_FOR_KEY_MARKER.equals(pt);
        m.replyToThumbBase64 = bad ? null : pt;
    }

    private void decryptIncomingGroupText(Message m) {
        if (m.text == null || !"text".equals(m.type)) return;
        if (!com.callx.app.utils.GroupE2EManager.isEncrypted(m.text)) return;

        com.callx.app.utils.GroupE2EManager groupE2E =
                com.callx.app.utils.GroupE2EManager.getInstance(this);

        // Our own message inevitably echoes back down this same listener
        // (resync, reconnect, reopening the chat) as ciphertext — restore
        // the plaintext we cached at send time instead of trying to run our
        // own send-only chain backwards (see sendText()).
        if (m.senderId != null && m.senderId.equals(currentUid)) {
            String cached = groupE2E.takeOwnPlaintext(m.id);
            m.text = (cached != null) ? cached : "🔒 Sent message";
            return;
        }

        m.text = groupE2E.decryptGroupMessage(m.text, groupId, m.senderId, m.id);
    }

    /**
     * PERF FIX: buffers a Firebase add/change event instead of writing it to
     * Room straight away. Everything queued within WRITE_FLUSH_DEBOUNCE_MS
     * gets applied in a single Room transaction (MessageDao#applyBufferedChanges)
     * — this is what stops opening a group chat from rendering one message
     * at a time with a visible jump.
     */
    private void saveToRoom(Message m) {
        queueRoomWrite(m, true);
    }

    /** v1132: body of the old onChildChanged decrypt hop. Runs on the sender's decrypt shard (off main). */
    private void processChangedMessage(Message m) {
        decryptIncomingGroupTextIfNeeded(m);
        // v1683: a tick/reaction change on a pre-join message must not bring its placeholder back
        if (isUnreadablePreJoin(m)) return;
        com.callx.app.conversation.MessagePagingAdapter.prewarmLinkifyCache(m);
        // PERF (edit path): warm canvas text layout/spans off the UI thread.
        if ("text".equals(m.type)) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeTextLayoutIfPossible(m.text, Boolean.TRUE.equals(m.deleted), m.senderId, true);
        }
        chatUiEventBatcher.postForMessage(m.id, () -> {
            if (isFinishing() || isDestroyed()) return;
            // Echo of OUR OWN edit (already in Room) -> skip the second Room write + Paging invalidation.
            // Evaluate BEFORE apply.
            final boolean redundantEditEcho = pagingAdapter != null
                    && pagingAdapter.isRedundantEditEcho(m);
            // v1133: receipt-only diff vs the adapter's current copy — also BEFORE apply.
            final boolean receiptOnly = !redundantEditEcho && pagingAdapter != null
                    && pagingAdapter.isReceiptOnlyChange(m);
            boolean visibleNow = pagingAdapter != null
                    && pagingAdapter.applyRealtimeUpdate(m);
            if (receiptOnly) {
                queueReceiptWrite(m);
            } else if (!redundantEditEcho) {
                queueRoomWrite(m, !visibleNow && isBeyondLoadedTail(m));
            }
        });
    }

    private void queueRoomWrite(Message m, boolean structuralRefresh) {
        if (m == null || m.id == null) return;
        pendingUpserts.put(m.id, m);
        pendingReceipts.remove(m.id); // the full upsert carries the newest receipts too
        pendingRemovals.remove(m.id); // a fresh upsert always wins over a stale pending removal
        pendingStructuralPagingRefresh |= structuralRefresh;
        scheduleWriteFlush();
    }

    /**
     * v1133: receipt-only change. If a full upsert for this id is already pending, the newer snapshot simply
     * replaces it (content is identical to what the adapter showed, receipts are newer); otherwise it goes to the
     * light receipts buffer.
     */
    private void queueReceiptWrite(Message m) {
        if (m == null || m.id == null) return;
        if (pendingUpserts.containsKey(m.id)) {
            pendingUpserts.put(m.id, m);
        } else {
            pendingReceipts.put(m.id, m);
        }
        scheduleWriteFlush();
    }

    /** v1133: coalesced disk snapshot (see DISK_SNAPSHOT_DEBOUNCE_MS). Thread-safe; callable from any thread. */
    private void scheduleDiskSnapshot() {
        if (diskSnapshotScheduled.compareAndSet(false, true)) {
            writeFlushHandler.postDelayed(diskSnapshotRunnable, DISK_SNAPSHOT_DEBOUNCE_MS);
        }
    }

    /** v1133: pause/stop/destroy -> write the pending snapshot now so a process kill can't lose it. */
    private void flushDiskSnapshotNow() {
        if (diskSnapshotScheduled.compareAndSet(true, false)) {
            writeFlushHandler.removeCallbacks(diskSnapshotRunnable);
            saveDiskSnapshotOffMain();
        }
    }

    /** The window copy + GSON + encrypt + fsync all run off the main thread. */
    private void saveDiskSnapshotOffMain() {
        final String gid = groupId;
        final String uid = currentUid;
        if (gid == null || uid == null || uid.isEmpty()) return;
        final android.content.Context app = getApplicationContext();
        ioExecutor.execute(() -> LastMessagesDiskCache.saveAsync(
                app, uid, gid, LastMessagesCache.getInstance().get(gid)));
    }

    private void pagingAdapterApplyRealtime(Message m) {
        if (pagingAdapter != null) pagingAdapter.applyRealtimeUpdate(m);
    }

    /**
     * WHATSAPP-LEVEL SELF-HEAL (group side): called once {@code fromUid}'s
     * Sender Key heals (see senderKeyHealedListener above). Old messages
     * from that sender already saved to Room with
     * {@code GroupE2EManager.WAITING_FOR_KEY_MARKER} can't be re-decrypted
     * from the marker text alone, so this re-fetches each stuck message's
     * raw envelope from Firebase, retries the (now-possible) sender-key
     * decrypt, and silently updates Room on success — Room's PagingSource
     * auto-invalidates so the open group updates itself.
     */
    private void redecryptStuckGroupMessagesFrom(String fromUid) {
        if (db == null || fromUid == null || groupId == null) return;
        ioExecutor.execute(() -> {
            java.util.List<String> stuck;
            try {
                stuck = db.messageDao().getStuckMessageIdsFrom(
                        groupId, fromUid, com.callx.app.utils.GroupE2EManager.WAITING_FOR_KEY_MARKER);
            } catch (Exception e) {
                android.util.Log.w(TAG, "redecryptStuckGroupMessagesFrom: query failed", e);
                return;
            }
            if (stuck.isEmpty()) return;

            for (String staleId : stuck) {
                final String messageId = staleId;
                if (messageId == null) continue;
                final com.callx.app.utils.GroupE2EManager keys =
                        com.callx.app.utils.GroupE2EManager.getInstance(GroupChatActivity.this);
                if (keys.isStillBlocked(messageId, groupId, fromUid)) {
                    keys.requestKeyAgain(groupId, fromUid); // v1686: the first request may have been lost
                    continue;
                }
                FirebaseUtils.getGroupMessagesRef(groupId).child(messageId)
                        .addListenerForSingleValueEvent(new ValueEventListener() {
                            @Override public void onDataChange(DataSnapshot snap) {
                                Message raw = snap.getValue(Message.class);
                                if (raw == null || raw.text == null) return;
                                if (!com.callx.app.utils.GroupE2EManager.isEncrypted(raw.text)) return;

                                // decrypt off the main thread, in order, on this sender's decrypt queue
                                com.callx.app.utils.E2eeDecryptExecutor.execute(fromUid, () -> {
                                    String plaintext = keys.decryptGroupMessage(raw.text, groupId, fromUid, messageId);
                                    if (plaintext == null) return;
                                    if (com.callx.app.utils.GroupE2EManager.WAITING_FOR_KEY_MARKER.equals(plaintext)) {
                                        keys.noteBlocked(messageId, raw.text);
                                        return;
                                    }
                                    // a "cannot decrypt" result is final: saving it stops further retries
                                    ioExecutor.execute(() -> {
                                        try {
                                            db.messageDao().updateTextSilently(messageId, plaintext);
                                        } catch (Exception e) {
                                            android.util.Log.w(TAG, "redecryptStuckGroupMessagesFrom: Room update failed", e);
                                        }
                                    });
                                });
                            }
                            @Override public void onCancelled(DatabaseError error) {}
                        });
            }
        });
    }

    private void retryAllStuckGroupMessages() {
        if (db == null || groupId == null) return;
        ioExecutor.execute(() -> {
            try {
                for (String uid : db.messageDao().getStuckSenderIds(
                        groupId, com.callx.app.utils.GroupE2EManager.WAITING_FOR_KEY_MARKER)) {
                    redecryptStuckGroupMessagesFrom(uid);
                }
            } catch (Exception e) {
                android.util.Log.w(TAG, "retryAllStuckGroupMessages failed", e);
            }
        });
    }

    private void scheduleWriteFlush() {
        if (writeFlushScheduled) return;
        writeFlushScheduled = true;
        writeFlushHandler.postDelayed(writeFlushRunnable, WRITE_FLUSH_DEBOUNCE_MS);
    }

    /** Applies every buffered Firebase event since the last flush in ONE Room transaction. */
    private void flushPendingRoomWrites() {
        writeFlushScheduled = false;
        if (pendingUpserts.isEmpty() && pendingRemovals.isEmpty() && pendingReceipts.isEmpty()) return;

        List<Message> upsertsSnapshot = new ArrayList<>(pendingUpserts.values());
        List<String> removalsSnapshot = new ArrayList<>(pendingRemovals);
        List<Message> receiptsSnapshot = new ArrayList<>(pendingReceipts.size());
        for (Message r : pendingReceipts.values()) {
            if (r != null && r.id != null && !pendingRemovals.contains(r.id)) receiptsSnapshot.add(r);
        }
        pendingUpserts.clear();
        pendingRemovals.clear();
        pendingReceipts.clear();

        if (db == null) return;

        // Keep the warm window aligned with every Firebase batch (in-memory, cheap). The encrypted disk
        // snapshot is coalesced (v1133) and force-flushed on pause/stop/destroy, so a process kill right
        // after a message arrives is still covered without paying GSON+encrypt+fsync on every ack.
        LastMessagesCache warm = LastMessagesCache.getInstance();
        for (Message m : upsertsSnapshot) warm.upsert(groupId, m);
        for (Message m : receiptsSnapshot) warm.upsert(groupId, m);
        for (String removedId : removalsSnapshot) warm.removeMessage(groupId, removedId);
        scheduleDiskSnapshot();

        boolean willRefresh = pendingStructuralPagingRefresh && severPagingIfAtBottom();
        pendingStructuralPagingRefresh = false;

        ioExecutor.execute(() -> {
            List<MessageEntity> entities = new ArrayList<>(upsertsSnapshot.size());
            for (Message m : upsertsSnapshot) entities.add(modelToEntity(m));
            // v1133: receipt-only rows -> light 5-column UPDATE. 0 rows changed (row missing / tombstoned)
            // falls back to the full merge so nothing is ever dropped. No cursor advance: the message was
            // already advanced when it first arrived.
            if (!receiptsSnapshot.isEmpty()) {
                List<MessageEntity> fallback = null;
                for (Message m : receiptsSnapshot) {
                    int changed;
                    try {
                        changed = db.messageDao().updateGroupReceipts(
                                m.id, m.status, m.deliveredAt, m.readAt,
                                com.callx.app.utils.GroupReceiptJsonUtil.receiptsToJson(m.deliveredBy),
                                com.callx.app.utils.GroupReceiptJsonUtil.receiptsToJson(m.readBy));
                    } catch (Exception e) {
                        changed = 0;
                    }
                    if (changed == 0) {
                        if (fallback == null) fallback = new ArrayList<>();
                        fallback.add(modelToEntity(m));
                    }
                }
                if (fallback != null) entities.addAll(fallback);
            }
            db.messageDao().applyBufferedChanges(entities, removalsSnapshot, null);
            for (Message m : upsertsSnapshot) {
                if (m != null && m.id != null && m.timestamp != null) {
                    CacheManager.getInstance(getApplicationContext())
                            .advanceSyncCursor(groupId, m.timestamp, m.id, m.seq);
                }
            }
            if (willRefresh) reanchorPagingToBottom();
        });
    }

    /** True when m is not older than the newest row currently loaded in the adapter. */
    private boolean isBeyondLoadedTail(Message m) {
        if (pagingAdapter == null || m == null || m.timestamp == null) return true;
        int n = pagingAdapter.getItemCount();
        if (n == 0) return true;
        Message last = pagingAdapter.peek(n - 1);
        if (last == null || last.timestamp == null) return true;
        return m.timestamp >= last.timestamp;
    }

    private static boolean isAfterSyncCursor(Message message, MessageCursor cursor) {
        if (message == null || message.id == null || message.timestamp == null || cursor == null) {
            return false;
        }
        // seq is a gap-check only. Message has a seq and cursor has one: trust seq.
        if (message.seq != null && cursor.hasSeq()) {
            return message.seq > cursor.seq;
        }
        // No seq yet (server hasn't assigned it) -> never drop; fall back to
        // timestamp. Room upsert is id-idempotent, so a replay is harmless.
        return message.timestamp > cursor.timestamp
                || (message.timestamp == cursor.timestamp
                && !message.id.equals(cursor.id));
    }

    // ─────────────────────────────────────────────────────────────────────
    // ENTITY ↔ MODEL CONVERSION
    // ─────────────────────────────────────────────────────────────────────

    static Message entityToModel(MessageEntity e) {
        // PERF (item 3): skip the full field-copy + JSON re-parse + Canvas
        // precompute below entirely when this exact message hasn't actually
        // changed since it was last mapped — shared cache, same reasoning
        // as 1:1 ChatActivity — see MessageModelCache's class doc.
        return com.callx.app.utils.MessageModelCache.getOrMap(e, GroupChatActivity::buildModelUncached);
    }

    private static Message buildModelUncached(MessageEntity e) {
        Message m           = new Message();
        m.id                = e.id;
        m.messageId         = e.id;
        m.senderId          = e.senderId;
        m.senderName        = e.senderName;
        m.senderPhoto       = e.senderPhoto;
        m.text              = e.text;
        m.type              = e.type;
        m.eventUid          = e.eventUid;
        m.eventPhoto        = e.eventPhoto;
        m.mediaUrl          = e.mediaUrl;
        m.imageUrl          = "image".equals(e.type) ? e.mediaUrl : null;
        m.thumbnailUrl      = e.thumbnailUrl;
        m.fileName          = e.fileName;
        m.fileSize          = e.fileSize;
        m.duration          = e.duration;
        m.timestamp         = e.timestamp;
        m.status            = e.status;
        m.deliveredAt       = e.deliveredAt;
        m.readAt            = e.readAt;
        m.deliveredBy       = com.callx.app.utils.GroupReceiptJsonUtil.receiptsFromJson(e.groupDeliveredByJson);
        m.readBy            = com.callx.app.utils.GroupReceiptJsonUtil.receiptsFromJson(e.groupReadByJson);
        m.replyToId         = e.replyToId;
        m.replyToText       = e.replyToText;
        m.replyToSenderName = e.replyToSenderName;
        m.replyToType       = e.replyToType;
        m.replyToMediaUrl   = e.replyToMediaUrl;
        m.replyToThumbBase64 = e.replyToThumbBase64;
        m.edited            = e.edited;
        m.editedAt          = e.editedAt;
        m.editHistory       = com.callx.app.utils.EditHistoryJsonUtil.historyFromJson(e.editHistoryJson);
        m.deleted           = e.deleted;
        m.isAnonymous       = Boolean.TRUE.equals(e.isAnonymous);
        m.broadcast         = e.broadcast;
        m.forwardedFrom     = e.forwardedFrom;
        m.starred           = e.starred;
        m.pinned            = e.pinned;
        m.reactions         = com.callx.app.utils.ReactionJsonUtil.reactionsFromJson(e.reactionsJson);
        m.isGroup           = true;
        m.fontStyle         = e.fontStyle;  // FIX: typing style — Room se load hone par preserve karo
        m.expiresAt         = e.expiresAt;  // Disappearing messages
        m.pollQuestion      = e.pollQuestion;
        m.pollOptions       = com.callx.app.utils.PollJsonUtil.optionsFromJson(e.pollOptionsJson);
        m.pollVotes         = com.callx.app.utils.PollJsonUtil.votesFromJson(e.pollVotesJson);
        m.pollAnonymous     = e.pollAnonymous;
        m.pollClosed        = e.pollClosed;
        m.pollMultiChoice   = e.pollMultiChoice;
        m.reelShareUrl        = e.reelShareUrl;
        m.reelShareThumb      = e.reelShareThumb;
        m.reelShareThumbBase64 = e.reelShareThumbBase64;
        m.reelShareCaption    = e.reelShareCaption;
        m.reelShareUsername   = e.reelShareUsername;
        m.reelShareOwnerPhoto = e.reelShareOwnerPhoto;
        m.mediaItems          = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsFromJson(e.mediaItemsJson);
        m.caption              = e.caption;
        m.contactName = e.contactName; m.contactPhone = e.contactPhone;
        m.contactPhone2 = e.contactPhone2; m.contactPhotoUrl = e.contactPhotoUrl;
        m.locationLat = e.locationLat; m.locationLng = e.locationLng; m.locationAddress = e.locationAddress;
        // BUG FIX: mediaLocalPath must be copied from entity → model so the
        // adapter's localPendingMedia check works for group-chat uploads too.
        // See MessageEntityMapper.toModel() for the full explanation.
        m.mediaLocalPath = e.mediaLocalPath;
        m.mediaResourceType = e.mediaResourceType;
        m.viewOnce = e.viewOnce;
        m.viewOnceState = e.viewOnceState;
        m.openedAt = e.openedAt;
        m.viewOnceExpiresAt = e.viewOnceExpiresAt;
        m.mediaKeyEnc = e.mediaKeyEnc;
        m.voiceUrl = e.voiceUrl;
        m.voiceDuration = e.voiceDuration;
        m.wave = e.wave;   // v1247
        m.mediaWidth = e.mediaWidth;
        m.mediaHeight = e.mediaHeight;
        m.blurHash = e.blurHash;
        m.inlineThumbB64 = e.thumbInlineData; // v873 inline video poster
        // v877: warm poster/ThumbHash off the bind path -> group video bubble records once on first bind
        if ("video".equals(e.type)) com.callx.app.utils.VideoPosterPrewarm.warm(e.thumbInlineData, e.blurHash);
        m.topicId = e.topicId;
        m.topicName = e.topicName;
        // PERF: same background StaticLayout precompute as 1:1 ChatActivity
        // — see MessageBubbleCanvasView's cache javadoc. Safe no-op for
        // anything not a plain, non-deleted text message.
        if ("text".equals(m.type)) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeTextLayoutIfPossible(m.text, Boolean.TRUE.equals(m.deleted), m.senderId, true);
        }
        // PERF: same shared cache reuse as 1:1 ChatActivity — single-image/
        // video and media-group captions measure at the same maxTextWidth
        // a text bubble uses, so precompute feeds the same cache.
        if (m.caption != null && !m.caption.isEmpty()
                && ("image".equals(m.type) || "video".equals(m.type) || "multi_media".equals(m.type))) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeTextLayoutIfPossible(m.caption, false, m.senderId, true);
        }
        if ("poll".equals(m.type) && m.pollOptions != null) {
            for (String opt : m.pollOptions) {
                com.callx.app.conversation.canvas.MessageBubbleCanvasView
                        .precomputePollOptionLayoutIfPossible(opt);
            }
        }
        // PERF: same poll-question/reel-caption/location-address precompute
        // as 1:1 ChatActivity.
        if ("poll".equals(m.type) && m.pollQuestion != null) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputePollQuestionLayoutIfPossible(m.pollQuestion);
        }
        if ("reel_share".equals(m.type) && m.reelShareCaption != null) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeReelCaptionLayoutIfPossible(m.reelShareCaption);
        }
        if ("location".equals(m.type) && m.locationAddress != null) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeLocationAddressLayoutIfPossible(m.locationAddress);
        }
        // PERF ADV: same reply-preview precompute as 1:1 ChatActivity.
        if (m.replyToText != null && !m.replyToText.isEmpty()) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeReplyLayoutForGroupIfPossible(   // v1412: avatar-gutter aware
                            m.replyToSenderName,
                            m.replyToText,
                            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                    .replyHasThumbSrc(m.replyToMediaUrl, m.replyToThumbBase64));   // v1411: same rule as the adapter
        }
        // PERF: off-thread waveform-mask precompute — same idea/safety
        // contract as 1:1 ChatActivity's entityToModel(). Group chat uses
        // the same MessagePagingAdapter + "audio" type + bindAudio() path,
        // so this feeds the exact same shared sAudioWaveformMaskCache. The
        // mask is colorless, so no sent/received side needs to be worked
        // out here.
        if ("audio".equals(m.type)) {
            if (com.callx.app.utils.AudioKind.isMusic(m.type, m.wave, m.fileName)) {
                // v1268: voice-note waveform mask is baked in MessagePagingAdapter.warmMediaBindCaches (called right below) - single source
                // v1266 (#8): song title measure + ellipsize warmed off-main
                com.callx.app.conversation.canvas.MessageBubbleCanvasView
                        .precomputeMusicTitleIfPossible(com.callx.app.utils.AudioKind.title(m.fileName));
            }
        }
        // PERF (v611): same off-main media bind warm-up as 1:1 ChatActivity.
        MessagePagingAdapter.warmMediaBindCaches(m);
        return m;
    }

    private MessageEntity modelToEntity(Message m) {
        MessageEntity e         = new MessageEntity();
        e.id                    = m.id != null ? m.id : "";
        e.chatId                = groupId;
        e.senderId              = m.senderId;
        e.senderName            = m.senderName;
        e.senderPhoto           = m.senderPhoto;
        e.text                  = m.text;
        e.type                  = m.type != null ? m.type : "text";
        e.eventUid              = m.eventUid;
        e.eventPhoto            = m.eventPhoto;
        e.mediaUrl              = m.mediaUrl != null ? m.mediaUrl : m.imageUrl;
        e.thumbnailUrl          = m.thumbnailUrl;
        e.fileName              = m.fileName;
        e.fileSize              = m.fileSize;
        e.duration              = m.duration;
        e.timestamp             = m.timestamp;
        e.status                = m.status;
        e.wireText              = m.e2eWireText;
        e.deliveredAt           = m.deliveredAt;
        e.readAt                = m.readAt;
        e.groupDeliveredByJson   = com.callx.app.utils.GroupReceiptJsonUtil.receiptsToJson(m.deliveredBy);
        e.groupReadByJson        = com.callx.app.utils.GroupReceiptJsonUtil.receiptsToJson(m.readBy);
        e.replyToId             = m.replyToId;
        e.replyToText           = m.replyToText;
        e.replyToSenderName     = m.replyToSenderName;
        e.replyToType           = m.replyToType;
        e.replyToMediaUrl       = m.replyToMediaUrl;
        e.replyToThumbBase64    = m.replyToThumbBase64;
        e.edited                = m.edited;
        e.editedAt              = m.editedAt;
        e.editHistoryJson       = com.callx.app.utils.EditHistoryJsonUtil.historyToJson(m.editHistory);
        e.deleted               = m.deleted;
        e.isAnonymous           = m.isAnonymous;
        e.broadcast             = m.broadcast;
        e.forwardedFrom         = m.forwardedFrom;
        e.starred               = Boolean.TRUE.equals(m.starred);
        e.pinned                = Boolean.TRUE.equals(m.pinned);
        e.reactionsJson         = com.callx.app.utils.ReactionJsonUtil.reactionsToJson(m.reactions);
        e.isGroup               = true;
        e.syncedAt              = System.currentTimeMillis();
        e.fontStyle             = m.fontStyle;
        e.expiresAt             = m.expiresAt;  // Disappearing messages
        e.viewOnce               = m.viewOnce;
        e.viewOnceState          = m.viewOnceState;
        e.openedAt               = m.openedAt;
        e.viewOnceExpiresAt      = m.viewOnceExpiresAt;
        e.mediaKeyEnc            = m.mediaKeyEnc;
        e.mediaLocalPath         = m.mediaLocalPath;
        e.mediaResourceType      = m.mediaResourceType;
        e.voiceUrl               = m.voiceUrl;
        e.voiceLocalPath         = m.voiceLocalPath;
        e.voiceDuration          = m.voiceDuration;
        e.wave                   = m.wave;   // v1247
        e.mediaWidth             = m.mediaWidth;
        e.mediaHeight            = m.mediaHeight;
        // BUG FIX (v44): blurHash — see AppDatabase.MIGRATION_43_44.
        e.blurHash              = m.blurHash;
        e.thumbInlineData       = m.inlineThumbB64; // v873 inline video poster
        e.pollQuestion          = m.pollQuestion;
        e.pollOptionsJson       = com.callx.app.utils.PollJsonUtil.optionsToJson(m.pollOptions);
        e.pollVotesJson         = com.callx.app.utils.PollJsonUtil.votesToJson(m.pollVotes);
        e.pollAnonymous         = m.pollAnonymous;
        e.pollClosed            = m.pollClosed;
        e.pollMultiChoice       = m.pollMultiChoice;
        e.reelShareUrl        = m.reelShareUrl;
        e.reelShareThumb      = m.reelShareThumb;
        e.reelShareThumbBase64 = m.reelShareThumbBase64;
        e.reelShareCaption    = m.reelShareCaption;
        e.reelShareUsername   = m.reelShareUsername;
        e.reelShareOwnerPhoto = m.reelShareOwnerPhoto;
        e.mediaItemsJson      = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(m.mediaItems);
        e.caption              = m.caption;
        e.contactName = m.contactName; e.contactPhone = m.contactPhone;
        e.contactPhone2 = m.contactPhone2; e.contactPhotoUrl = m.contactPhotoUrl;
        e.locationLat = m.locationLat; e.locationLng = m.locationLng; e.locationAddress = m.locationAddress;
        e.topicId = m.topicId; e.topicName = m.topicName;
        return e;
    }

    // ─────────────────────────────────────────────────────────────────────
    // INPUT BAR
    // ─────────────────────────────────────────────────────────────────────

    private com.callx.app.chat.ui.ComposeLinkPreviewController composeLinkPreview;
    private View replyBarView;
    private TextView replyBarNameView;
    private TextView replyBarTextView;
    private View linkPreviewBarView;
    private ImageView linkPreviewThumbView;
    private TextView linkPreviewDomainView;
    private TextView linkPreviewTitleView;
    private ImageButton linkPreviewCancelView;

    private boolean ensureReplyBarViews() {
        if (replyBarView != null) return true;
        View root = binding.getRoot();
        replyBarView = com.callx.app.chat.ui.ChatLazyViewUtils.ensureInflated(
                root, R.id.stub_reply_bar, R.id.ll_reply_bar);
        if (replyBarView == null) return false;

        replyBarNameView = root.findViewById(R.id.tv_reply_bar_name);
        replyBarTextView = root.findViewById(R.id.tv_reply_bar_text);
        ImageButton cancel = root.findViewById(R.id.btn_cancel_reply);
        if (cancel != null) cancel.setOnClickListener(v -> clearReply());

        // v819: WhatsApp — tapping the reply card above the input jumps to the original message.
        replyBarView.setOnClickListener(v -> {
            Message target = replyingTo;
            if (target == null) return;
            String id = target.messageId != null ? target.messageId : target.id;
            if (id != null && !id.isEmpty()) scrollToMessageId(id);
        });
        androidx.core.view.ViewCompat.replaceAccessibilityAction(replyBarView,
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                        .AccessibilityActionCompat.ACTION_CLICK,
                getString(R.string.chat_reply_bar_jump), null);

        int primary = com.callx.app.utils.ChatThemeManager.get(this).getPrimaryColor();
        com.callx.app.chat.ui.ReplyPreviewBinder.setAccent(
                root.findViewById(R.id.view_reply_accent), replyBarNameView, primary);
        return true;
    }

    /** v819: one rule-set for swipe AND the TalkBack "Reply" action. */
    private boolean canSwipeReplyNow() {
        boolean lockedForMe = sendPermissionAdminsOnly && !isAdmin;
        return !lockedForMe && !isRecording
                && (pagingAdapter == null || !pagingAdapter.isInMultiSelectMode());
    }

    private void ensureComposeLinkPreviewController() {
        if (composeLinkPreview != null) return;
        View root = binding.getRoot();
        linkPreviewBarView = com.callx.app.chat.ui.ChatLazyViewUtils.ensureInflated(
                root, R.id.stub_link_preview_bar, R.id.ll_link_preview_bar);
        if (linkPreviewBarView == null) return;

        linkPreviewThumbView = root.findViewById(R.id.iv_link_preview_thumb);
        linkPreviewDomainView = root.findViewById(R.id.tv_link_preview_domain);
        linkPreviewTitleView = root.findViewById(R.id.tv_link_preview_title);
        linkPreviewCancelView = root.findViewById(R.id.btn_cancel_link_preview);
        if (linkPreviewThumbView == null || linkPreviewDomainView == null
                || linkPreviewTitleView == null || linkPreviewCancelView == null) {
            return;
        }
        composeLinkPreview = new com.callx.app.chat.ui.ComposeLinkPreviewController(
                binding.etMessage,
                linkPreviewBarView,
                linkPreviewThumbView,
                linkPreviewDomainView,
                linkPreviewTitleView,
                linkPreviewCancelView);
    }

    // Cached char-counter state (same idea as ChatActivity): no per-keystroke setText / getColor / setError.
    private String lastCharCountText;
    private Integer lastCharCountColor;
    private long lastTypingRearmMs = 0L;
    private int cachedCountUiMode = Integer.MIN_VALUE;
    private int cachedCountErrorColor, cachedCountMutedColor;

    private String replyTargetIdNow() {
        return replyingTo == null ? null
                : (replyingTo.messageId != null ? replyingTo.messageId : replyingTo.id);
    }

    /** Earliest "http" in the composer text (-1 = none); incremental on the GifAwareEditText. */
    private int urlSignalIndexOf(CharSequence text) {
        if (text == null) return -1;
        if (binding.etMessage instanceof com.callx.app.chat.ui.GifAwareEditText && text == binding.etMessage.getText()) {
            return ((com.callx.app.chat.ui.GifAwareEditText) binding.etMessage).urlSignalIndex();
        }
        return com.callx.app.chat.ui.ComposeLinkPreviewController.indexOfUrlSignal(text, 0, text.length());
    }

    private void refreshLinkPreviewForField() {
        if (binding == null || isFinishing() || isDestroyed()) return;
        final CharSequence t = binding.etMessage.getText();
        final int urlSignal = urlSignalIndexOf(t);
        if (urlSignal < 0) return;
        ensureComposeLinkPreviewController();
        if (composeLinkPreview != null) composeLinkPreview.onTextChanged(t, urlSignal);
    }

    /** Char counter (shown when < 200 chars are left). Shared by typing and the silent draft restore. */
    private void updateGroupCharCount(CharSequence s) {
        // Character counter: shown when < 200 chars are left; the red colour marks the limit (no EditText.setError popup).
        final int length = s.length();
        final int remaining = MAX_MESSAGE_LENGTH - length;
        if (binding.tvCharCount != null) {
            final boolean show = remaining <= 200;
            if ((binding.tvCharCount.getVisibility() == View.VISIBLE) != show) {
                binding.tvCharCount.setVisibility(show ? View.VISIBLE : View.GONE);
            }
            if (show) {
                final String countText = length + "/" + MAX_MESSAGE_LENGTH;
                if (!countText.equals(lastCharCountText)) {
                    binding.tvCharCount.setText(countText);
                    lastCharCountText = countText;
                }
                // Resolve the two colours once per uiMode (was a resource lookup every frame while shown).
                final int uiMode = getResources().getConfiguration().uiMode;
                if (uiMode != cachedCountUiMode) {
                    cachedCountUiMode = uiMode;
                    cachedCountErrorColor = androidx.core.content.ContextCompat.getColor(GroupChatActivity.this, R.color.error_red);
                    cachedCountMutedColor = androidx.core.content.ContextCompat.getColor(GroupChatActivity.this, R.color.chat_char_count);
                }
                final int color = remaining < 0 ? cachedCountErrorColor : cachedCountMutedColor;
                if (lastCharCountColor == null || lastCharCountColor != color) {
                    binding.tvCharCount.setTextColor(color);
                    lastCharCountColor = color;
                }
            }
        }
    }

    /**
     * Input-bar work for one text change. Driven by GifAwareEditText's frame-coalesced dispatcher (one pass per
     * frame, like 1:1 chat) instead of a synchronous TextWatcher callback per keystroke.
     */
    private void handleGroupTextChanged(CharSequence s) {
        final boolean has = android.text.TextUtils.getTrimmedLength(s) > 0;   // no String copy per keystroke
        binding.chatIconBar.setHasText(has);   // no-op (guarded) unless the empty <-> non-empty state flipped
        // Composer field: incremental scan of only the edited window (long drafts stay O(edit) per frame).
        final int urlSignal = urlSignalIndexOf(s);
        if (composeLinkPreview == null && urlSignal >= 0) ensureComposeLinkPreviewController();
        if (composeLinkPreview != null) composeLinkPreview.onTextChanged(s, urlSignal);   // copies only the URL

        updateGroupCharCount(s);

        if (has) {
            // Publish only on the false->true flip or when the reply target changed (setMyTyping would otherwise
            // build Firebase refs on every frame of typing); re-arm the idle stop at most every 400 ms.
            final String target = replyTargetIdNow();
            if (!amTyping || !java.util.Objects.equals(target, lastWrittenReplyTargetId)) setMyTyping(true);
            final long now = android.os.SystemClock.uptimeMillis();
            if (now - lastTypingRearmMs >= 400L) {
                lastTypingRearmMs = now;
                typingHandler.removeCallbacks(stopTyping);
                typingHandler.postDelayed(stopTyping, 4_000L);
            }
        } else {
            lastTypingRearmMs = 0L;
            typingHandler.removeCallbacks(stopTyping);
            setMyTyping(false);
        }
        scheduleGroupDraftSave();
    }

    private void setupInputBar() {
        if (binding.etMessage instanceof com.callx.app.chat.ui.GifAwareEditText) {
            ((com.callx.app.chat.ui.GifAwareEditText) binding.etMessage)
                    .setTextChangeListener((s, st, before, count) -> handleGroupTextChanged(s));
        } else {
            binding.etMessage.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) { handleGroupTextChanged(s); }
            });
        }
        binding.chatIconBar.setOnAttachClickListener(() -> showAttachSheet());
        binding.chatIconBar.setOnAttachTouchDownListener(this::warmAttachSheetNow);
        binding.etMessage.setOnFocusChangeListener((v, hasFocus) -> { if (hasFocus) { warmAttachSheetSoon(); voice.warmRecordingBarNow(); } });
        binding.chatIconBar.setOnCameraClickListener(() -> imagePicker.launch("image/*"));
        binding.chatIconBar.setOnSendClickListener(this::sendText);
        // v1369: method refs (no per-open lambda allocs); ChatIconBarView already fires the long-press haptic.
        binding.chatIconBar.setOnScheduleClickListener(this::scheduleGroupCurrentText);
        binding.chatIconBar.setOnSendLongClickListener(this::scheduleGroupCurrentText);
        voice.attachMicGesture();
        voice.prewarmRecordingBar();   // idle: first mic press no longer inflates the recording bar

        // ── @Mention suggest (group) ───────────────────────────────────────
        // Wire "Seen by" strip → Message info sheet.
        // v1126: was a full GroupReadByActivity (new Window + theme + toolbar inflate + setSupportActionBar,
        // a cold RecyclerView with no shared pool, its own groups/{id}/members read and its own receipt
        // listener) on EVERY tap. It now opens the same MessageInfoBottomSheet as "Info": same pre-inflated
        // pool, same flat rows, same single live GroupMessageReadObserver, and members/photos straight from
        // this screen's live maps — no extra Firebase read for members at all.
        if (pagingAdapter != null) {
            pagingAdapter.setOnSeenByClickListener(m -> {
                // Tapped from the reader-avatar strip under a sent bubble
                // (MessageBubbleCanvasView#onSeenByClick). Paged rows can
                // carry the Firebase key in either field.
                if (m == null || (m.id == null && m.messageId == null)) return;
                // Double tap guard: one sheet, one observer.
                if (getSupportFragmentManager().findFragmentByTag(
                        com.callx.app.conversation.info.MessageInfoBottomSheet.TAG) != null) return;
                if (getSupportFragmentManager().isStateSaved()) return;
                showGroupMessageInfoDialog(m);
            });
        }

        groupMentionController = new com.callx.app.group.GroupMentionController(
                this, binding, groupId, currentUid, currentName,
                memberNames, memberPhotos);
        // Keep pagingAdapter in sync so avatar circles in "Seen by" strip stay fresh
        if (pagingAdapter != null && memberPhotos != null)
            pagingAdapter.setMemberPhotos(memberPhotos);
        groupMentionController.attach();
        setupGroupBackPressHandler();

        // GIF support: Google Keyboard se GIF aane par handle karo
        if (binding.etMessage instanceof GifAwareEditText) {
            ((GifAwareEditText) binding.etMessage).setGifReceivedListener(contentInfo -> {
                contentInfo.requestPermission();
                Uri gifUri = contentInfo.getContentUri();
                sendGifMessage(gifUri, contentInfo);
            });
        }
    }

    private static final int MAX_MESSAGE_LENGTH = 4000;

    // ── Bot Support ───────────────────────────────────────────────────────────

    private void initBotSupport() {
        botManager = BotManager.get(this, groupId);
        // Find or create the suggestions RecyclerView above the input bar
        rvBotSuggestions = findViewById(R.id.rv_bot_suggestions);
        if (rvBotSuggestions == null) return;  // layout does not have it yet — safe no-op
        botSuggestionsAdapter = new BotCommandSuggestionsAdapter(this::onBotCommandSelected);
        rvBotSuggestions.setLayoutManager(
                new androidx.recyclerview.widget.LinearLayoutManager(this,
                        androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false));
        rvBotSuggestions.setAdapter(botSuggestionsAdapter);
        rvBotSuggestions.setVisibility(android.view.View.GONE);

        // Attach "/" detection to the existing TextWatcher
        binding.etMessage.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int cnt) {
                String text = s.toString();
                if (text.startsWith("/")) {
                    String partial = text.length() > 1 ? text.substring(1) : "";
                    java.util.List<BotCommand> suggestions = botManager.getSuggestions(partial);
                    if (!suggestions.isEmpty()) {
                        botSuggestionsAdapter.update(suggestions);
                        rvBotSuggestions.setVisibility(android.view.View.VISIBLE);
                        return;
                    }
                }
                rvBotSuggestions.setVisibility(android.view.View.GONE);
            }
        });
    }

    private void onBotCommandSelected(BotCommand cmd) {
        binding.etMessage.setText("/" + cmd.command + " ");
        binding.etMessage.setSelection(binding.etMessage.getText().length());
        if (rvBotSuggestions != null) rvBotSuggestions.setVisibility(android.view.View.GONE);
    }

    private void initExportController() {
        GroupChatActivity self = this;
        exportController = new GroupChatExportController(new GroupChatExportController.Host() {
            @Override public com.callx.app.db.AppDatabase getDb()        { return db; }
            @Override public java.util.concurrent.Executor getIoExecutor() { return ioExecutor; }
            @Override public void runOnUiThread(Runnable r)               { self.runOnUiThread(r); }
            @Override public android.app.Activity getActivity()           { return self; }
            @Override public androidx.fragment.app.FragmentManager getSupportFragmentManager() { return self.getSupportFragmentManager(); }
            @Override public String getGroupId()                          { return groupId; }
            @Override public String getGroupName()                        { return groupName; }
            @Override public String getCurrentUid()                       { return currentUid; }
            @Override public String getCurrentName()                      { return currentName; }
        });
    }

    /**
     * Load group-level admin settings (slow mode, anonymous posting) once on open.
     * Called from onCreate after groupId is confirmed.
     */
    private com.google.firebase.database.DatabaseReference groupSettingsRef;
    private com.google.firebase.database.ValueEventListener groupSettingsListener;

    private void loadGroupAdminSettings() {
        groupSettingsRef = FirebaseUtils.getGroupsRef().child(groupId).child("groupSettings");
        groupSettingsListener = new com.google.firebase.database.ValueEventListener() {
                    @Override
                    public void onDataChange(com.google.firebase.database.DataSnapshot snap) {
                        // Slow mode
                        Long sm = snap.child("slowModeSecs").getValue(Long.class);
                        slowModeSecs = sm != null ? sm.intValue() : 0;

                        // Anonymous posting
                        Boolean anon = snap.child("anonymousPostingEnabled").getValue(Boolean.class);
                        anonymousPostingEnabled = Boolean.TRUE.equals(anon);
                        updateAnonButtonVisibility();

                        // Send permission ("Admins Only" vs "All Members") —
                        // see sendPermissionAdminsOnly field doc above.
                        String sendPerm = snap.child("sendPermission").getValue(String.class);
                        sendPermissionAdminsOnly = "admins".equals(sendPerm);
                        editInfoAllMembers = "all".equals(snap.child("editPermission").getValue(String.class));
                        invalidateOptionsMenu();
                        updateInputLockState();
                    }
                    @Override public void onCancelled(com.google.firebase.database.DatabaseError e) {}
        };
        groupSettingsRef.addValueEventListener(groupSettingsListener);
    }

    /**
     * WHATSAPP-LEVEL FIX: locks the input bar (EditText + send/attach/mic/
     * gif buttons) and shows a "Only admins can send messages" banner when
     * sendPermission == "admins" and the current user isn't an admin —
     * matching WhatsApp's own "Admins Only" group behavior. Safe to call
     * repeatedly; loadGroupAdminSettings() and checkAdminStatus() resolve
     * independently/async, so both call this to converge on the right state.
     */
    private void updateInputLockState() {
        if (binding == null) return;
        boolean locked = adminStatusResolved && sendPermissionAdminsOnly && !isAdmin;
        if (pagingAdapter != null) pagingAdapter.setReplyEnabled(!locked);
        if (locked) { replyingTo = null; if (replyBarView != null) replyBarView.setVisibility(View.GONE); }
        // The real input bar on this screen is the capsule in activity_chat.xml.
        binding.cvInputCapsule.setVisibility(locked ? View.GONE : View.VISIBLE);

        View lockBanner = findViewById(R.id.layout_send_locked_banner);
        if (lockBanner != null) lockBanner.setVisibility(locked ? View.VISIBLE : View.GONE);

        if (locked) {
            // Drop keyboard/focus and any pending reply/mention UI tied to the input.
            try {
                binding.etMessage.clearFocus();
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(binding.etMessage.getWindowToken(), 0);
            } catch (Exception ignored) {}
            View anonBtn = findViewById(R.id.btn_post_anonymous);
            if (anonBtn != null) anonBtn.setVisibility(View.GONE);
        } else {
            updateAnonButtonVisibility();
        }
    }

    private void updateAnonButtonVisibility() {
        // Try to find the anon toggle button in the toolbar or input area
        // (optional icon in input bar — only show when group has anon posting enabled)
        View anonBtn = findViewById(R.id.btn_post_anonymous);
        if (anonBtn != null) {
            anonBtn.setVisibility(anonymousPostingEnabled ? android.view.View.VISIBLE : android.view.View.GONE);
            anonBtn.setAlpha(postAnonymously ? 1.0f : 0.4f);
            anonBtn.setOnClickListener(v -> {
                postAnonymously = !postAnonymously;
                anonBtn.setAlpha(postAnonymously ? 1.0f : 0.4f);
                Toast.makeText(GroupChatActivity.this,
                        postAnonymously ? "Posting anonymously 🎭" : "Posting as yourself",
                        Toast.LENGTH_SHORT).show();
            });
        }
    }

    private com.callx.app.chat.ui.PendingMediaController pendingMedia;

    /** The original attach-sheet Send behaviour for groups (sheet Send used to call this directly). */
    private void dispatchGroupMediaSend(
            java.util.List<com.callx.app.conversation.controllers.RecentMediaLoader.Item> items,
            String caption, boolean isHD) {
        if (items.isEmpty()) return;
        final String cap = caption == null || caption.isEmpty() ? null : caption;
        if (items.size() == 1) {
            // Single photo/video: same fast local-first bubble as 1:1 (instant bubble with correct size, queue,
            // stage-wise progress, works offline) instead of a one-cell album.
            final com.callx.app.conversation.controllers.RecentMediaLoader.Item it = items.get(0);
            if (!it.isVideo && it.width > 0 && it.height > 0) {
                if (groupKnownImageBounds.size() > 64) groupKnownImageBounds.clear();
                groupKnownImageBounds.put(it.uri, new int[]{it.width, it.height});
            }
            final String t = it.isVideo ? "video" : "image";
            uploadAndSend(it.uri, t, t, null, isHD, cap);
            return;
        }
        java.util.List<Uri> uris = new java.util.ArrayList<>();
        if (groupKnownImageBounds.size() > 64) groupKnownImageBounds.clear();
        for (com.callx.app.conversation.controllers.RecentMediaLoader.Item item : items) {
            uris.add(item.uri);
            if (!item.isVideo && item.width > 0 && item.height > 0)
                groupKnownImageBounds.put(item.uri, new int[]{item.width, item.height});
        }
        uploadSequentially(uris, null, cap, 0, new java.util.ArrayList<>(), isHD);
    }

    /** Content picked in the system share sheet; see ShareReceiverActivity. */
    private void dispatchExternalShare(Intent i) {
        java.util.ArrayList<String> raw = i.getStringArrayListExtra(com.callx.app.utils.ShareDispatch.EXTRA_URIS);
        String cap = i.getStringExtra(com.callx.app.utils.ShareDispatch.EXTRA_CAPTION);
        if (cap != null && cap.isEmpty()) cap = null;
        if (raw == null) {
            cap = i.getStringExtra(com.callx.app.utils.ShareDispatch.EXTRA_TEXT);
        } else {
            java.util.List<Uri> visuals = new java.util.ArrayList<>();
            java.util.List<Uri> others = new java.util.ArrayList<>();
            for (String s : raw) {
                Uri u = Uri.parse(s);
                String mime = getContentResolver().getType(u);
                if (mime != null && !"image/gif".equals(mime)
                        && (mime.startsWith("image/") || mime.startsWith("video/"))) visuals.add(u);
                else others.add(u);
            }
            if (visuals.size() > 1) {
                uploadSequentially(visuals, null, cap, 0, new java.util.ArrayList<>(), false);
                cap = null;
            } else if (visuals.size() == 1) {
                Uri u = visuals.get(0);
                String t = getContentResolver().getType(u).startsWith("video/") ? "video" : "image";
                uploadAndSend(u, t, t, null, false, cap);
                cap = null;
            }
            for (Uri u : others) {
                String mime = getContentResolver().getType(u);
                String t = mime != null && mime.startsWith("audio/") ? "audio" : "file";
                uploadAndSend(u, t, "raw", FileUtils.fileName(this, u), false, cap);
                cap = null;
            }
        }
        if (cap != null && !cap.isEmpty()) {
            Message m = buildOutgoing();
            m.type = "text";
            m.text = cap;
            pushMessage(m, cap);
        }
        binding.getRoot().postDelayed(() -> com.callx.app.utils.ShareDispatch.next(this), 150);
    }

    private void sendText() {
        String text = binding.etMessage.getText().toString().trim();
        // v956: staged media (strip above the input bar) goes out now, the typed text is its caption.
        if (pendingMedia != null && pendingMedia.hasPending()) {
            if (sendPermissionAdminsOnly && !isAdmin) {
                Toast.makeText(this, "Only admins can send messages in this group", Toast.LENGTH_SHORT).show();
                return;
            }
            if (text.length() > MAX_MESSAGE_LENGTH) {
                binding.etMessage.setError("Caption too long! Max " + MAX_MESSAGE_LENGTH + " characters allowed.");
                return;
            }
            if (groupMentionController != null) groupMentionController.dismissSuggestions();
            binding.etMessage.setText("");
            typingHandler.removeCallbacks(stopTyping);
            setMyTyping(false);
            pendingMedia.sendIfPending(text, (items, caption, hd, vo) -> dispatchGroupMediaSend(items, caption, hd));
            return;
        }
        if (text.isEmpty()) return;

        // ── Bot command intercept ──────────────────────────────────────────────
        if (text.startsWith("/") && botManager != null) {
            boolean consumed = botManager.parseAndExecute(text, botText -> {
                // Bot posts a message attributed to the bot, not the user
                Message botMsg  = new Message();
                botMsg.senderId   = "bot";
                botMsg.senderName = "🤖 CallX Bot";
                botMsg.text       = botText;
                botMsg.type       = "text";
                botMsg.timestamp  = System.currentTimeMillis();
                botMsg.status     = "sent";
                pushMessage(botMsg, botText);
            }, isAdmin);
            if (consumed) {
                binding.etMessage.setText("");
                if (rvBotSuggestions != null) rvBotSuggestions.setVisibility(android.view.View.GONE);
                return;
            }
        }

        // ── Send Permission enforcement ("Admins Only") ─────────────────────
        if (sendPermissionAdminsOnly && !isAdmin) {
            Toast.makeText(this, "Only admins can send messages in this group", Toast.LENGTH_SHORT).show();
            return;
        }

        // ── Slow Mode enforcement ───────────────────────────────────────────
        if (slowModeSecs > 0 && !isAdmin) {
            long nowMs  = System.currentTimeMillis();
            long elapsed = (nowMs - lastSentMs) / 1000L;
            if (lastSentMs > 0 && elapsed < slowModeSecs) {
                long wait = slowModeSecs - elapsed;
                Toast.makeText(this, "Slow mode: please wait " + wait + "s", Toast.LENGTH_SHORT).show();
                return;
            }
        }

        if (text.length() > MAX_MESSAGE_LENGTH) {
            binding.etMessage.setError("Message too long! Max " + MAX_MESSAGE_LENGTH + " characters allowed.");
            Toast.makeText(this, "Message too long! Max " + MAX_MESSAGE_LENGTH + " characters.", Toast.LENGTH_SHORT).show();
            return;
        }
        // Dismiss @mention suggestions before clearing the field
        if (groupMentionController != null) groupMentionController.dismissSuggestions();
        binding.etMessage.setText("");
        // setText ke baad post() se style re-apply karo — setText typeface disturb karta hai
        typingHandler.removeCallbacks(stopTyping);
        setMyTyping(false);
        Message m = buildOutgoing();
        m.type = "text";
        m.fontStyle = 0;
        m.text = text; // plaintext — used for our own bubble + local Room storage
        // Anonymous posting: replace name+photo before push
        if (postAnonymously && anonymousPostingEnabled) {
            m.senderName  = "Anonymous";
            m.senderPhoto = null;
            m.isAnonymous = true;
        }

        // GROUP E2EE: encrypt a WIRE-ONLY copy with our Sender Key (see
        // E2EEncryptionManager's 1:1 doSendTextMessage() for the identical
        // pattern). m.text stays plaintext for our own bubble/Room; only
        // firebasePushGroup() swaps m.text -> m.e2eWireText for the instant
        // it writes to Firebase, then restores it. If encryption fails (no
        // Sender Key yet — e.g. ensureGroupCrypto hasn't finished) the
        // message falls back to plaintext rather than being silently
        // dropped.
        // v1134: the encrypt (chain step + saveOwnState prefs write + AES-GCM) no longer runs on the UI thread.
        // Only the id is minted here; encrypt -> own-plaintext cache -> entity/insert/outbox -> RTDB write chain
        // continues on sendSerialExecutor (FIFO, so encrypt order == tap order).
        if (sendPermissionAdminsOnly && !isAdmin) return;   // same hard gate pushMessage() applies
        final String key = groupMessagesRef.push().getKey();
        if (key == null) return;
        showLatestForOwnSend();
        m.id = key;
        m.messageId = key;
        final boolean online = isOnline();
        final Message fm = m;
        final String plain = text;
        sendSerialExecutor.execute(() -> {
            try {
                fm.e2eWireText = com.callx.app.utils.GroupE2EManager.getInstance(getApplicationContext())
                        .encryptGroupMessage(plain, groupId);
            } catch (Exception e) {
                // v1686: never fall back to plaintext. Give the text back and show why.
                final String reason = String.valueOf(e);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (binding.etMessage.length() == 0) binding.etMessage.setText(plain);
                    new androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle("Message not sent: encryption failed")
                            .setMessage(reason + "\n\n" + plain)
                            .setPositiveButton("OK", null).show();
                });
                return;
            }
            // Our own message will echo back down the group message listener as
            // ciphertext (chat resync, reconnect, reopening later) — cache the
            // plaintext now, keyed by the id, and restore it instead of trying to
            // decrypt our own send-only chain in reverse (see
            // decryptIncomingGroupTextIfNeeded()). Done BEFORE the RTDB write so an
            // instant echo always finds it.
            if (fm.e2eWireText != null) {
                com.callx.app.utils.GroupE2EManager.getInstance(getApplicationContext())
                        .cacheOwnPlaintext(key, plain);
            }
            String preview = (fm.e2eWireText != null) ? "🔒 Message" : plain;
            persistAndDispatchOnWorker(fm, key, preview, online);
        });

        lastSentMs = System.currentTimeMillis();
        clearReply();
        if (composeLinkPreview != null) composeLinkPreview.reset();
        final com.callx.app.chat.ui.ChatDraftController dc = draftController();
        if (dc != null) dc.clear();
    }

    private Message buildOutgoing() {
        Message m    = new Message();
        m.senderId   = currentUid;
        m.senderName = currentName;
        m.timestamp  = System.currentTimeMillis();
        m.status     = "sent";
        if (replyingTo != null) {
            // Was: id/text/sender only — replyToType + replyToMediaUrl were never set, so a reply to a
            // photo/video never had a thumbnail in the quote. Shared 1:1 mapper fills type + media url.
            com.callx.app.chat.reply.ReplyDataMapper.applyReplyFields(m, replyingTo, currentUid);
            m.replyToSenderName = replyingTo.senderName;   // group keeps the real name (not "You")
            final String rb = replyThumbLoader != null ? replyThumbLoader.get(m.replyToId) : null;
            if (rb != null) m.replyToThumbBase64 = rb;
        }
        return m;
    }

    // ─────────────────────────────────────────────────────────────────────
    // POLLS
    // ─────────────────────────────────────────────────────────────────────

    /** Poll create/vote/close live in the shared ChatPollController (same code as 1:1 chat). */
    private com.callx.app.conversation.controllers.ChatPollController pollController;
    private com.callx.app.conversation.controllers.ChatPollController getPollController() {
        if (pollController == null) {
            pollController = new com.callx.app.conversation.controllers.ChatPollController(
                new com.callx.app.conversation.controllers.ChatPollController.Host() {
                    @Override public String getCurrentUid() { return currentUid; }
                    @Override public com.callx.app.db.AppDatabase getDb() { return db; }
                    @Override public java.util.concurrent.Executor getIoExecutor() { return ioExecutor; }
                    @Override public com.google.firebase.database.DatabaseReference getMessagesRef() { return groupMessagesRef; }
                    @Override public boolean isOnline() { return GroupChatActivity.this.isOnline(); }
                    @Override public boolean isBlocked() { return false; } // group send gate lives in pushMessage()
                    @Override public void showToast(String msg) { Toast.makeText(GroupChatActivity.this, msg, Toast.LENGTH_SHORT).show(); }
                    @Override public Message buildOutgoing() { return GroupChatActivity.this.buildOutgoing(); }
                    @Override public void pushMessage(Message m, String preview) { GroupChatActivity.this.pushMessage(m, preview); }
                    @Override public com.callx.app.conversation.MessagePagingAdapter getPagingAdapter() { return pagingAdapter; }
                    @Override public android.app.Activity getActivity() { return GroupChatActivity.this; }
                    @Override public void onPollSent() { clearReply(); }
                    @Override public String voterName(String uid) { return memberNames.get(uid); }
                    @Override public android.view.View voterRow(String uid, String name) { return buildMemberAvatarRow(uid, name, null); }
                });
        }
        return pollController;
    }

    private void showCreatePollDialog() { getPollController().showCreatePollDialog(); }

    // v17: Local-first push — pehle Room (pending), phir Firebase
    private void pushMessage(Message m, String preview) {
        // WHATSAPP-LEVEL FIX: hard gate, not just a hidden input bar — every
        // outgoing message type (text, image, video, gif, sticker, poll,
        // forward, voice note, event) funnels through here before it's
        // written to Firebase, so this is the single safety net that can't
        // be bypassed by a stale UI state. Bot replies (senderId == "bot")
        // are exempt — those are the group's own automation, not a member
        // sending a message.
        if (sendPermissionAdminsOnly && !isAdmin && !"bot".equals(m.senderId)) {
            Toast.makeText(this, "Only admins can send messages in this group", Toast.LENGTH_SHORT).show();
            return;
        }
        String key = groupMessagesRef.push().getKey();
        if (key == null) return;
        if (!"bot".equals(m.senderId)) showLatestForOwnSend();
        m.id = key;
        m.messageId = key;
        com.callx.app.conversation.LinkThumbInline.attach(m); // encrypted with the reply-thumb path
        final boolean online = isOnline();
        if (online) IN_FLIGHT.add(key);   // v1710: before the pending row exists, so a retry never re-sends it
        sendSerialExecutor.execute(() -> persistAndDispatchOnWorker(m, key, preview, online));
    }

    /**
     * v1134: single-thread FIFO for the send pipeline (Sender Key encrypt, entity build, pending Room insert,
     * outbox enqueue). Keeps all of that off the UI thread AND keeps per-group encrypt order == send order.
     */
    private static final Executor sendSerialExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "group-send-serial");
        t.setPriority(Thread.NORM_PRIORITY + 1);
        return t;
    });

    /**
     * v1134: worker-thread half of pushMessage(). Was main-thread: ChatPrivacyManager prefs read, the 5-JSON
     * modelToEntity, warm cache, Room insert hand-off. The RTDB write (which swaps m.text/m.replyToThumbBase64 for
     * an instant) is posted back to main AFTER the entity is built, so it can never race the entity build.
     */
    private void persistAndDispatchOnWorker(Message m, String key, String preview, boolean online) {
        try {
            // Disappearing messages — ChatPrivacyManager se disappear timer check karo
            long disappearMs = new com.callx.app.utils.ChatPrivacyManager(
                    getApplicationContext(), groupId, true).getDisappearingMs();
            if (disappearMs > 0) {
                m.expiresAt = m.timestamp + disappearMs;
            }

            // Step 1: Room mein turant save karo status=pending
            MessageEntity pending = modelToEntity(m);
            pending.status = "pending";
            updateWarmCache(m);
            db.messageDao().insertMessage(pending);

            if (online) com.callx.app.sync.OfflineOutbox.enqueueSendBackup(getApplicationContext(), pending);
            else com.callx.app.sync.OfflineOutbox.enqueueSend(getApplicationContext(), pending);
        } catch (Exception e) {
            android.util.Log.w(TAG, "group send persist failed", e);
            IN_FLIGHT.remove(key);
            return;
        }
        if (online) {
            runOnUiThread(() -> firebasePushGroup(m, key, preview));
        } else {
            // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
        }
    }

    private void firebasePushGroup(Message m, String key, String preview) {
        // v1133: the reply-quote thumbnail's Sender Key encrypt (real crypto over a base64 blob) now runs on
        // ioExecutor; only the RTDB write + local bookkeeping are posted back to main. GroupE2EManager
        // serialises encrypts per group (lockFor(groupId)), and receivers keep skipped keys, so the
        // text/thumb encrypts of back-to-back sends stay decryptable even if their order shifts.
        final String replyThumbPlain = m.replyToThumbBase64;
        final boolean needsThumbEncrypt = replyThumbPlain != null && !replyThumbPlain.isEmpty()
                && !com.callx.app.utils.GroupE2EManager.isEncrypted(replyThumbPlain);
        if (!needsThumbEncrypt) {
            dispatchGroupPush(m, key, preview, replyThumbPlain, false);
            return;
        }
        sendSerialExecutor.execute(() -> {
            String wireThumb = null;
            try {
                com.callx.app.utils.GroupE2EManager gm = com.callx.app.utils.GroupE2EManager.getInstance(this);
                wireThumb = gm.encryptGroupMessage(replyThumbPlain, groupId);
                if (wireThumb != null) gm.cacheOwnPlaintext(key + ":rt", replyThumbPlain);
            } catch (Exception e) {
                wireThumb = null;   // dropped, never leaked in clear
            }
            final String finalWire = wireThumb;
            runOnUiThread(() -> dispatchGroupPush(m, key, preview, finalWire, true));
        });
    }

    /** Main thread: swap in wire text / wire thumb, snapshot via setValue (sync), restore, then metadata + push. */
    private void dispatchGroupPush(Message m, String key, String preview,
                                   String wireThumbOrPlain, boolean thumbWasEncrypted) {
        // GROUP E2EE: if sendText() attached an encrypted wire copy, send
        // THAT to Firebase instead of the plaintext — only for the instant
        // of this write. m.text is restored right after so nothing
        // downstream (Room, our own bubble re-render on a later listener
        // callback) ever sees ciphertext. setValue() snapshots m's fields
        // synchronously at call time, so it's safe to restore immediately.
        String plainTextBackup = m.text;
        boolean sentEncrypted = m.e2eWireText != null;
        if (sentEncrypted) m.text = m.e2eWireText;

        // Reply-quote thumbnail: its own Sender Key envelope on the wire (never clear-text). Own plaintext is
        // cached for the echo. If it can't be encrypted it is dropped, not leaked.
        final String replyThumbPlain = m.replyToThumbBase64;
        if (thumbWasEncrypted) m.replyToThumbBase64 = wireThumbOrPlain;

        IN_FLIGHT.add(key);
        groupMessagesRef.child(key).setValue(m)
            .addOnSuccessListener(unused ->
                ioExecutor.execute(() -> {
                    db.messageDao().updateStatus(key, "sent");
                    db.outboxOperationDao().delete("send:" + groupId + ":" + key);
                    IN_FLIGHT.remove(key);
                    m.status = "sent";
                    updateWarmCache(m);
                }))
            .addOnFailureListener(e -> {
                ioExecutor.execute(() -> {
                    db.messageDao().updateStatus(key, "failed");
                    IN_FLIGHT.remove(key);
                    com.callx.app.sync.OfflineOutbox.enqueueSend(
                            this, db.messageDao().getMessageById(key));
                    m.status = "failed";
                    updateWarmCache(m);
                });
            });

        if (sentEncrypted) m.text = plainTextBackup;
        m.replyToThumbBase64 = replyThumbPlain;   // local copy stays plain

        Map<String, Object> upd = new HashMap<>();
        upd.put("lastMessage", preview);
        upd.put("lastMessageAt", m.timestamp);
        // v24: group-list ticks + media label — same fields ChatMessageSender
        // writes for 1:1 chats (see User.lastMessageType/Status/SenderUid/Id
        // and GroupAdapter). "sent" is the starting rank; GroupMessageStatusSync's
        // checkAggregate() advances it to "delivered"/"read" once every other
        // member has acked, guarded by this same lastMessageId.
        upd.put("lastMessageType", m.type != null ? m.type : "text");
        upd.put("lastMessageSenderUid", currentUid);
        upd.put("lastMessageStatus", "sent");
        upd.put("lastMessageId", key);
        FirebaseUtils.getGroupsRef().child(groupId).updateChildren(upd);

        if (com.callx.app.sync.OfflineOutbox.claimPush(key))
        PushNotify.notifyGroupRich(groupId, currentUid, currentName, "", key,
                m.type != null ? m.type : "text", preview, "",
                PushNotify.cardFields(m, sentEncrypted));
    }

    /**
     * Keep local sends visible in the same warm snapshot as Firebase-driven
     * messages. The Room insert is asynchronous, so relying only on
     * persistLastMessagesSnapshotFromRoom() leaves a short process-death
     * window where the just-sent bubble disappears on the next open.
     */
    private void updateWarmCache(Message m) {
        if (m == null || m.id == null) return;
        LastMessagesCache cache = LastMessagesCache.getInstance();
        cache.upsert(groupId, m);
        scheduleDiskSnapshot(); // v1133: coalesced; flushed on pause/stop/destroy
    }

    // Text messages are local-first and queued offline; keep Send available.
    private void updateSendButtonState(boolean online) {
        if (binding == null) return;
        binding.chatIconBar.setSendEnabled(true);
        binding.chatIconBar.setMicEnabled(online);
    }

    /** v1710: ids whose write is queued or awaiting its acknowledgement in this process. */
    private static final java.util.Set<String> IN_FLIGHT =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    // v17: Online hone par pending messages retry
    private void retryPendingMessages() {
        ioExecutor.execute(() -> {
            List<MessageEntity> pending = db.messageDao().getPendingMessages(groupId);
            if (pending == null || pending.isEmpty()) return;
            for (MessageEntity pe : pending) {
                if (IN_FLIGHT.contains(pe.id)) continue;   // v1710
                if (pe.mediaLocalPath != null && !pe.mediaLocalPath.isEmpty()
                        && (pe.mediaUrl == null || pe.mediaUrl.isEmpty())) {
                    com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(this, pe);   // never write a URL-less node
                    continue;
                }
                com.callx.app.sync.OfflineOutbox.enqueueSend(this, pe);
                // v1710: toModel() carries the wire envelope; entityToModel() (UI model) does not, so a retried
                // encrypted text went out as plaintext.
                Message m = com.callx.app.utils.MessageEntityMapper.toModel(pe);
                m.isGroup = true;
                m.status = "sent";
                final boolean enc = pe.wireText != null && !pe.wireText.isEmpty();
                String preview = enc ? "🔒 Message"
                        : com.callx.app.utils.InviteShare.TYPE.equals(pe.type)
                        ? com.callx.app.utils.InviteShare.preview(pe.text)
                        : pe.text != null ? pe.text : "[" + pe.type + "]";
                runOnUiThread(() -> firebasePushGroup(m, pe.id, preview));
            }
        });
    }

    // GROUP TICK FIX v61: stamps this member's own delivered receipt right
    // away, then stamps the read receipt separately after READ_ACK_DELAY_MS.
    //
    // Previously this called ackDeliveredAndRead() once, which wrote
    // deliveredBy and readBy in the same call — the instant the chat screen
    // was open, both aggregate checks would pass back-to-back and the
    // sender's tick jumped straight to blue, skipping the grey
    // "everyone received it, not everyone's read it yet" state that
    // WhatsApp always shows first. Splitting the two writes apart (even by
    // a short beat) means the sender's tick genuinely passes through
    // grey-double-tick before going blue, matching the real WhatsApp tick
    // sequence, same as 1:1 chats already do via MessageStatusSync.
    //
    // Once every other member has acked each stage, the message's shared
    // `status` field advances — which is all MessageBubbleCanvasView#drawTick
    // / the "delivered"/"read".equals(m.status) checks in MessagePagingAdapter
    // need to draw the grey/blue double-tick, same as 1:1.
    /** v1458: something arrived while this screen was open, so the counter must be cleared on leaving. */
    private boolean unreadDirty;

    private void markRead(Message m) {
        if (m == null || m.id == null || m.senderId == null || currentUid == null
                || currentUid.equals(m.senderId)) return;
        // v1132: the snapshot already says whether MY receipt exists and whether the shared status has reached the
        // stage. Re-opening a group re-fires onChildAdded for the last INITIAL_LOAD messages — those used to run a
        // transaction + members read + receipt read each (x2 for read) even when everything was long acked.
        //   stamp          = my receipt is missing (transaction needed)
        //   checkAggregate = shared status has not reached the stage yet (receipt read needed; also self-heals a
        //                    stuck aggregate whose receipts all exist)
        final boolean haveDelivered = m.deliveredBy != null && m.deliveredBy.containsKey(currentUid);
        final boolean haveRead      = m.readBy != null && m.readBy.containsKey(currentUid);
        if (!haveRead) unreadDirty = true; // v1458: new for me, so the server counted it
        final String st = m.status;
        final boolean aggRead      = "read".equals(st);
        final boolean aggDelivered = aggRead || "delivered".equals(st);

        if (!haveDelivered || !aggDelivered) {
            pendingDeliveredAcks.add(new com.callx.app.utils.GroupMessageStatusSync.Ack(
                    m.id, m.senderId, !haveDelivered, !aggDelivered,
                    m.deliveredBy != null ? new HashSet<>(m.deliveredBy.keySet()) : null));
            if (!deliveredAckFlushQueued) {
                deliveredAckFlushQueued = true;
                readAckHandler.postDelayed(deliveredAckFlush, DELIVERED_ACK_COALESCE_MS);
            }
        }
        if (!haveRead || !aggRead) {
            pendingReadAcks.add(new PendingReadAck(new com.callx.app.utils.GroupMessageStatusSync.Ack(
                    m.id, m.senderId, !haveRead, !aggRead,
                    m.readBy != null ? new HashSet<>(m.readBy.keySet()) : null),
                    android.os.SystemClock.uptimeMillis() + READ_ACK_DELAY_MS));
            scheduleReadAckFlush();
        }
    }

    // v1132: acks are batched. Delivered acks of one burst go out together (<= 48ms later); read acks keep their own
    // 900ms gap per message (grey tick before blue) via a due-time queue + ONE timer instead of one postDelayed each.
    // Every flush shares ONE member-uid snapshot (no per-message HashSet(N) copy) and ONE live-members read.
    private static final long DELIVERED_ACK_COALESCE_MS = 48L;
    private static final class PendingReadAck {
        final com.callx.app.utils.GroupMessageStatusSync.Ack ack;
        final long dueAt;
        PendingReadAck(com.callx.app.utils.GroupMessageStatusSync.Ack ack, long dueAt) { this.ack = ack; this.dueAt = dueAt; }
    }
    private final ArrayList<com.callx.app.utils.GroupMessageStatusSync.Ack> pendingDeliveredAcks = new ArrayList<>();
    private final java.util.ArrayDeque<PendingReadAck> pendingReadAcks = new java.util.ArrayDeque<>();
    private boolean deliveredAckFlushQueued, readAckFlushQueued;
    private final Runnable deliveredAckFlush = this::flushDeliveredAcks;
    private final Runnable readAckFlush = this::flushReadAcks;

    /** Shared uid snapshot (replaced, never mutated). Invalidated wherever memberNames' key set changes. */
    @Nullable private Set<String> allMembersSnap;
    private Set<String> allMembersSnapshot() {
        Set<String> snap = allMembersSnap;
        if (snap == null || snap.size() != memberNames.size()) {
            snap = java.util.Collections.unmodifiableSet(new HashSet<>(memberNames.keySet()));
            allMembersSnap = snap;
        }
        return snap;
    }
    private void invalidateMembersSnapshot() { allMembersSnap = null; }

    private void flushDeliveredAcks() {
        deliveredAckFlushQueued = false;
        if (pendingDeliveredAcks.isEmpty()) return;
        if (isFinishing() || isDestroyed() || currentUid == null || groupId == null) { pendingDeliveredAcks.clear(); return; }
        final ArrayList<com.callx.app.utils.GroupMessageStatusSync.Ack> batch = new ArrayList<>(pendingDeliveredAcks);
        pendingDeliveredAcks.clear();
        com.callx.app.utils.GroupMessageStatusSync.ackDeliveredBatch(
                groupMessagesRef, batch, currentUid, allMembersSnapshot(), groupId);
    }

    private void scheduleReadAckFlush() {
        if (readAckFlushQueued) return;
        final PendingReadAck head = pendingReadAcks.peekFirst();
        if (head == null) return;
        readAckFlushQueued = true;
        readAckHandler.postDelayed(readAckFlush,
                Math.max(0L, head.dueAt - android.os.SystemClock.uptimeMillis()));
    }

    private void flushReadAcks() {
        readAckFlushQueued = false;
        if (isFinishing() || isDestroyed() || currentUid == null || groupId == null) { pendingReadAcks.clear(); return; }
        final long now = android.os.SystemClock.uptimeMillis();
        ArrayList<com.callx.app.utils.GroupMessageStatusSync.Ack> due = null;
        PendingReadAck p;
        while ((p = pendingReadAcks.peekFirst()) != null && p.dueAt <= now) {
            pendingReadAcks.pollFirst();
            if (due == null) due = new ArrayList<>();
            due.add(p.ack);
        }
        if (due != null) {
            com.callx.app.utils.GroupMessageStatusSync.ackReadBatch(
                    groupMessagesRef, due, currentUid, allMembersSnapshot(), groupId);
        }
        scheduleReadAckFlush();
    }

    // ─────────────────────────────────────────────────────────────────────
    // REPLY (Feature 2)
    // ─────────────────────────────────────────────────────────────────────

    private void startReply(Message m) { startReply(m, -1); }

    /** @param galleryItemIndex item that was on-screen in the grouped-media gallery, or -1. */
    private void startReply(Message m, int galleryItemIndex) {
        if (sendPermissionAdminsOnly && !isAdmin) return;
        showReply(m, galleryItemIndex, true);
    }

    /** @param userTriggered false = silent restore after recreate (no keyboard, no analytics). */
    private void showReply(Message m, int galleryItemIndex, boolean userTriggered) {
        replyingTo = m;
        if (!ensureReplyBarViews()) return;
        // v814: same WhatsApp-style preview as 1:1 (type icon + label, thumb, 3 lines).
        // v819: gallery-item quote shared with 1:1 via ReplyPreviewBinder.describe(ctx, m, idx).
        final boolean replyToMine = currentUid != null && currentUid.equals(m.senderId);
        String who = replyToMine ? getString(R.string.chat_reply_you)
                : (m.senderName != null ? m.senderName : "");
        com.callx.app.chat.ui.ReplyPreviewBinder.Preview pv =
                com.callx.app.chat.ui.ReplyPreviewBinder.describe(this, m, galleryItemIndex);
        com.callx.app.chat.ui.ReplyPreviewBinder.bind(this, replyBarView, who,
                pv, pv.thumbUrl,
                replyToMine ? com.callx.app.utils.ChatThemeManager.get(this).getPrimaryColor()
                        : com.callx.app.chat.ui.ReplyPreviewBinder.colorFor(
                                m.senderId != null ? m.senderId : who));
        if (replyBarView instanceof com.callx.app.chat.ui.ReplyBarLayout) {
            ((com.callx.app.chat.ui.ReplyBarLayout) replyBarView).showForReply();   // v1485: retarget while shown = no-op
        } else {
            replyBarView.setVisibility(View.VISIBLE);
        }
        // v1484: received E2E image/video with nothing decodable yet -> decrypt the envelope's ThumbHash OFF the
        // main thread and re-bind (same as 1:1; group used to leave a grey tile). Only if this reply is still active.
        if (galleryItemIndex < 0 && com.callx.app.chat.ui.ReplyPreviewBinder.needsE2eBlurFallback(m, pv)) {
            final Message eSrc = m;
            final String eName = who;
            final int eAccent = replyToMine ? com.callx.app.utils.ChatThemeManager.get(this).getPrimaryColor()
                    : com.callx.app.chat.ui.ReplyPreviewBinder.colorFor(m.senderId != null ? m.senderId : who);
            final android.content.Context eCtx = getApplicationContext();
            com.callx.app.utils.E2eeDecryptExecutor.execute(m.senderId, () -> {
                if (com.callx.app.chat.ui.ReplyPreviewBinder.fillE2eBlurThumb(eCtx, eSrc, pv)) {
                    runOnUiThread(() -> {
                        if (replyingTo != eSrc || isFinishing() || isDestroyed() || replyBarView == null) return;
                        com.callx.app.chat.ui.ReplyPreviewBinder.bind(this, replyBarView, eName, pv, pv.thumbUrl, eAccent);
                    });
                }
            });
        }
        // Embeddable quote thumbnail (image/video, whole message only): lazy, cancelled on retarget / cancel.
        if (galleryItemIndex < 0 && ("image".equals(m.type) || "video".equals(m.type))) replyThumbLoader().schedule(m);
        else if (replyThumbLoader != null) replyThumbLoader.cancel();
        if (!userTriggered) return;
        binding.etMessage.requestFocus();
        // WhatsApp-style: swipe-to-reply opens the keyboard right away (same as 1:1).
        // v905: held back two frames + skipped when already visible (see ReplyKeyboard).
        com.callx.app.chat.reply.ReplyKeyboard.showAfterReplyBar(binding.etMessage);
        // v1446 PERF: onSwipeTriggered analytics removed (WorkManager enqueue per reply)
    }

    private void clearReply() {
        replyingTo = null;
        if (replyThumbLoader != null) replyThumbLoader.cancel();
        if (replyBarView != null)
            replyBarView.setVisibility(View.GONE);
        // Don't wait for the next keystroke's setMyTyping() call — the
        // bubble highlight should disappear the instant the reply bar does.
        if (amTyping && typingReplyRef != null) {
            publishMyTypingReplyTarget(typingReplyRef.child(currentUid));
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // ACTION HANDLERS
    // ─────────────────────────────────────────────────────────────────────

    private void confirmDelete(Message m) {
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                "group_delete_message", com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Delete message?", null,
                "Delete", () -> {
                    // v973: ONE Firebase write (was two: deleted + text)
                    java.util.Map<String, Object> delUpd = new java.util.HashMap<>(4);
                    delUpd.put("deleted", true);
                    delUpd.put("text", "");
                    groupMessagesRef.child(m.id).updateChildren(delUpd);
                    com.callx.app.sync.OfflineOutbox.enqueueDeleteForEveryone(
                            GroupChatActivity.this, groupId, m.id, true);
                    ioExecutor.execute(() -> db.messageDao().softDelete(m.id));
                    com.callx.app.chatlist.ListActivity.clearGroupReaction(
                            groupId, java.util.Collections.singletonList(m.id), null);
                },
                null, null,
                "Cancel");
    }

    /** GROUP REACTION FLOW — previously this only ever called .setValue(emoji),
     *  which meant: (1) tapping the same emoji again didn't remove it like
     *  1:1 chat does, (2) there was no Room mirror write so the reaction
     *  vanished the moment the paging adapter re-read from the local DB
     *  (same class of bug ChatReactionController's javadoc documents fixing
     *  for 1:1 — it just never got ported here), and (3) there was no
     *  instant local UI update, so group reactions suffered the same
     *  non-instant round-trip that 1:1 chat had before. This brings group
     *  chat reactions up to full parity with 1:1. */
    private void sendReaction(Message m, String emoji) {
        if (m.id == null) return;
        String existing = m.reactions != null ? m.reactions.get(currentUid) : null;
        boolean removing = emoji.equals(existing);

        // Instant feedback — see MessagePagingAdapter#applyLocalReaction.
        if (pagingAdapter != null) {
            pagingAdapter.applyLocalReaction(m.id, currentUid, emoji, removing);
        }

        DatabaseReference reactionRef =
                groupMessagesRef.child(m.id).child("reactions").child(currentUid);
        if (removing) {
            reactionRef.removeValue();
        } else {
            reactionRef.setValue(emoji);
        }
        com.callx.app.chatlist.ListActivity.setGroupReaction(groupId, currentUid, currentName, emoji, m.id, removing);

        // Mirror into Room right away, same as 1:1 chat.
        ioExecutor.execute(() -> {
            String json = db.messageDao().getReactionsJson(m.id);
            Map<String, String> current =
                    com.callx.app.utils.ReactionJsonUtil.reactionsFromJson(json);
            if (removing) {
                current.remove(currentUid);
            } else {
                current.put(currentUid, emoji);
            }
            db.messageDao().updateReactions(m.id,
                    com.callx.app.utils.ReactionJsonUtil.reactionsToJson(current));
        });

        // ── Background/killed notification ──────────────────────────────
        // Only the message's original author gets pinged (not the whole
        // group), and only on ADD/CHANGE — un-reacting stays silent, same
        // as ChatReactionController's 1:1 behavior. Works even if the
        // author's app is backgrounded or fully killed (FCM data push →
        // CallxMessagingService.handleGroupMessageReaction()).
        android.util.Log.d("GroupReaction", "sendReaction: removing=" + removing
                + " msgSenderId=" + m.senderId + " myUid=" + currentUid + " emoji=" + emoji);
        if (!removing && m.senderId != null && !m.senderId.equals(currentUid)) {
            android.util.Log.d("GroupReaction", "Firing notifyGroupMessageReaction to " + m.senderId);
            PushNotify.notifyGroupMessageReaction(
                    m.senderId, currentUid, currentName,
                    groupId, groupName, m.id, emoji, m.text);
        } else {
            android.util.Log.d("GroupReaction", "Skipped notify (removing, own message, or null senderId)");
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // MEMBER SHEET (sender-avatar tap) + "MESSAGES FROM <MEMBER>" SEARCH
    // ─────────────────────────────────────────────────────────────────────

    /** Lazily builds the in-chat search controller (shared by the ⋮ menu's
     *  "Search Messages" and the member sheet's "Messages from …"). */
    private com.callx.app.conversation.controllers.ChatSearchController ensureSearchController() {
        if (searchController == null) {
            // GroupChatActivity does not implement ChatActivityDelegate, so we
            // supply a minimal SearchDelegate wrapper inline.
            com.callx.app.conversation.controllers.ChatSearchController.SearchDelegate sd =
                new com.callx.app.conversation.controllers.ChatSearchController.SearchDelegate() {
                    @Override public com.callx.app.chat.databinding.ActivityChatBinding getBinding() { return binding; }
                    @Override public android.app.Activity getActivity() { return GroupChatActivity.this; }
                    @Override public com.callx.app.db.AppDatabase getDb() { return db; }
                    @Override public java.util.concurrent.Executor getIoExecutor() { return ioExecutor; }
                    @Override public String getChatId() { return groupId; }
                    @Override public void runOnMain(Runnable r) { runOnUiThread(r); }
                    @Override public com.callx.app.conversation.MessagePagingAdapter getPagingAdapter() { return pagingAdapter; }
                    // Reuse the same loaded-window-first / Room-fallback
                    // jump logic already used for reply-tap and
                    // "jump to where they're reading" navigation —
                    // see scrollToMessageId's own doc comment.
                    @Override public void navigateToMessage(String messageId) { scrollToMessageId(messageId); }
                };
            searchController = new com.callx.app.conversation.controllers.ChatSearchController(sd);
        }
        return searchController;
    }

    /** Opens the search bar filtered to one member's messages (newest first). */
    private void openMemberMessageSearch(String uid, String name, int accentColor) {
        if (uid == null || uid.isEmpty()) return;
        // PERF (Feature 7 ↔ core avatar pipeline): the filter is about to jump
        // to this member's messages, likely well outside the adapter's normal
        // prefetch window — warm their avatar now via the same TIER_INLINE
        // ChatAvatarBinder pipeline the message list itself binds from, so the
        // jumped-to row's run-tail avatar paints instantly instead of cold-decoding.
        if (pagingAdapter != null) pagingAdapter.prefetchMemberFilterAvatar(uid);
        ensureSearchController().openSearchForSender(uid, name, accentColor);
    }

    // ── Member action sheet: built ONCE, then only re-bound per tap (no dialog / view-tree rebuild). ──
    private BottomSheetDialog memberSheet;
    private de.hdodenhof.circleimageview.CircleImageView msAvatar;
    private android.widget.TextView msName, msRole, msSearchLabel, msMentionLabel;
    private View msProfileRow, msMentionRow;
    private String msUid, msName_, msPhoto;
    private int msAccent;
    private int msSelectableBg = -1;
    private final java.util.HashSet<String> msPrefetched = new java.util.HashSet<>();

    /**
     * Sender-avatar / sender-name tap: compact bottom sheet — member header (avatar, name in
     * their bubble color, Creator/Admin text) + View photo / View profile / Messages from … /
     * Mention. Long-press on the avatar still inserts the @mention directly.
     */
    private void showMemberActionSheet(Message m) {
        if (memberSheet != null && memberSheet.isShowing()) return; // double-tap guard
        final String uid = m.senderId;
        String n = memberNames != null ? memberNames.get(uid) : null;
        if (n == null || n.isEmpty()) n = m.senderName;
        if (n == null || n.isEmpty()) n = "Member";
        final String photoUrl = memberPhotos.get(uid);
        final String role = memberRoles.get(uid);
        if (memberSheet == null) buildMemberSheet();

        msUid = uid; msName_ = n; msPhoto = photoUrl;
        msAccent = com.callx.app.conversation.canvas.MessageBubbleCanvasView.groupSenderColorForUid(uid);

        msName.setText(n);
        msName.setTextColor(msAccent);
        if ("creator".equals(role) || "admin".equals(role)) {
            msRole.setText("creator".equals(role) ? "Group creator" : "Group admin");
            msRole.setVisibility(View.VISIBLE);
        } else {
            msRole.setVisibility(View.GONE);
        }
        msSearchLabel.setText("Messages from " + n);
        msProfileRow.setVisibility(uid.equals(currentUid) ? View.GONE : View.VISIBLE);
        if (groupMentionController != null) {
            msMentionLabel.setText("Mention " + n);
            msMentionRow.setVisibility(View.VISIBLE);
        } else {
            msMentionRow.setVisibility(View.GONE);
        }
        if (photoUrl != null && !photoUrl.isEmpty()) {
            com.callx.app.cache.ChatAvatarBinder.bind(this, msAvatar, photoUrl, 0L, R.drawable.ic_person);
            // Warm the raw full-res bytes once per url (not on every open) so "View photo" hits Glide's disk cache.
            if (msPrefetched.add(photoUrl)) com.callx.app.cache.ChatAvatarBinder.prefetchFullPhoto(this, photoUrl);
        } else {
            msAvatar.setImageResource(R.drawable.ic_person);
        }
        memberSheet.show();
    }

    private void buildMemberSheet() {
        final int textPrimary = ContextCompat.getColor(this, R.color.text_primary);
        final int textMuted = ContextCompat.getColor(this, R.color.text_muted);
        final float d = getResources().getDisplayMetrics().density;

        final BottomSheetDialog sheet = new BottomSheetDialog(this);
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_bottom_sheet_round);
        root.setPadding((int) (20 * d), (int) (20 * d), (int) (20 * d), (int) (16 * d));

        final Runnable viewPhoto = () -> {
            sheet.dismiss();
            com.callx.app.utils.DialogFullscreenHelper.showAvatarZoom(
                    GroupChatActivity.this, msPhoto, msName_, R.drawable.ic_person, R.drawable.ic_close);
        };

        // ── header ──
        android.widget.LinearLayout header = new android.widget.LinearLayout(this);
        header.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        msAvatar = new de.hdodenhof.circleimageview.CircleImageView(this);
        android.widget.LinearLayout.LayoutParams ivLp =
                new android.widget.LinearLayout.LayoutParams((int) (52 * d), (int) (52 * d));
        ivLp.setMarginEnd((int) (14 * d));
        header.addView(msAvatar, ivLp);
        msAvatar.setOnClickListener(v -> viewPhoto.run());

        android.widget.LinearLayout names = new android.widget.LinearLayout(this);
        names.setOrientation(android.widget.LinearLayout.VERTICAL);
        msName = new android.widget.TextView(this);
        msName.setTextSize(17);
        msName.setTypeface(msName.getTypeface(), android.graphics.Typeface.BOLD);
        msName.setSingleLine(true);
        msName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        names.addView(msName);
        msRole = new android.widget.TextView(this);
        msRole.setTextSize(12);
        msRole.setTextColor(textMuted);
        names.addView(msRole);
        header.addView(names, new android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header);

        root.addView(new View(this), new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, (int) (12 * d)));

        // ── actions (labels that carry the name are re-set per tap) ──
        root.addView(buildMemberSheetRow("\uD83D\uDDBC\uFE0F", "View photo", textPrimary, viewPhoto));
        msProfileRow = buildMemberSheetRow("\uD83D\uDC64", "View profile", textPrimary, () -> {
            sheet.dismiss();
            openMemberProfile(msUid, msName_, msPhoto);
        });
        root.addView(msProfileRow);
        View searchRow = buildMemberSheetRow("\uD83D\uDD0D", "", textPrimary, () -> {
            sheet.dismiss();
            openMemberMessageSearch(msUid, msName_, msAccent);
        });
        msSearchLabel = (android.widget.TextView) ((android.view.ViewGroup) searchRow).getChildAt(1);
        root.addView(searchRow);
        msMentionRow = buildMemberSheetRow("@", "", textPrimary, () -> {
            sheet.dismiss();
            if (groupMentionController != null) groupMentionController.insertMention(msName_);
        });
        msMentionLabel = (android.widget.TextView) ((android.view.ViewGroup) msMentionRow).getChildAt(1);
        root.addView(msMentionRow);

        sheet.setContentView(root);
        // Open straight at full height: skips the collapsed -> expanded state transition.
        sheet.getBehavior().setSkipCollapsed(true);
        sheet.getBehavior().setState(com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
        memberSheet = sheet;
    }

    /** Opens the member's profile screen (same intent GroupInfoActivity uses). */
    private void openMemberProfile(String uid, String name, String photoUrl) {
        try {
            android.content.Intent i = new android.content.Intent()
                    .setClassName(this, "com.callx.app.activities.UserProfileActivity");
            i.putExtra("uid", uid);
            i.putExtra("name", name != null ? name : "");
            i.putExtra("photo", photoUrl != null ? photoUrl : "");
            startActivity(i);
        } catch (Exception e) {
            android.widget.Toast.makeText(this, "Profile unavailable", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private View buildMemberSheetRow(String icon, String label, int textColor, Runnable onClick) {
        final float d = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight((int) (52 * d));
        if (msSelectableBg == -1) { // resolved once, reused by every row
            android.util.TypedValue tv = new android.util.TypedValue();
            msSelectableBg = getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    ? tv.resourceId : 0;
        }
        if (msSelectableBg != 0) row.setBackgroundResource(msSelectableBg);
        android.widget.TextView tvIcon = new android.widget.TextView(this);
        tvIcon.setText(icon);
        tvIcon.setTextSize(20);
        tvIcon.setGravity(android.view.Gravity.CENTER);
        row.addView(tvIcon, new android.widget.LinearLayout.LayoutParams((int) (36 * d),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        android.widget.TextView tvLabel = new android.widget.TextView(this);
        tvLabel.setText(label);
        tvLabel.setTextSize(15);
        tvLabel.setTextColor(textColor);
        tvLabel.setSingleLine(true);
        tvLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        android.widget.LinearLayout.LayoutParams lblLp = new android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lblLp.setMarginStart((int) (8 * d));
        row.addView(tvLabel, lblLp);
        row.setOnClickListener(v -> onClick.run());
        return row;
    }

    /** "Who reacted" dialog for group chat — a group can have any number of
     *  reactors, unlike 1:1 chat's fixed self+partner pair, so this resolves
     *  every uid against the live memberNames map instead of assuming there
     *  are only two possible people. Previously this was never wired up at
     *  all in group chat — tapping the reaction badge under a group message
     *  did nothing. */
    private void showGroupReactedUsers(Message m) {
        if (m == null || m.reactions == null || m.reactions.isEmpty()) return;

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        android.widget.LinearLayout container = new android.widget.LinearLayout(this);
        container.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        container.setPadding(pad, (int) (8 * getResources().getDisplayMetrics().density),
                pad, (int) (8 * getResources().getDisplayMetrics().density));
        scroll.addView(container);

        for (Map.Entry<String, String> e : m.reactions.entrySet()) {
            String uid = e.getKey();
            String emoji = e.getValue();
            if (uid == null || emoji == null) continue;
            String name = currentUid.equals(uid) ? "You" : memberNames.getOrDefault(uid, "Member");
            container.addView(buildMemberAvatarRow(uid, name, emoji));
        }

        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Reactions")
                .setView(scroll)
                .setPositiveButton("Close", null)
        .create(), com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE);
    }

    /**
     * One dialog row: circular member avatar (same ChatAvatarBinder pipeline as the
     * Read-by / member lists, so it shares their L2/L3 entries) + name, with an
     * optional trailing emoji (reactions list). Photo comes from the live memberPhotos map.
     */
    private android.view.View buildMemberAvatarRow(String uid, String name, @Nullable String trailingEmoji) {
        final float d = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        int vPad = (int) (8 * d);
        row.setPadding(0, vPad, 0, vPad);

        de.hdodenhof.circleimageview.CircleImageView iv = new de.hdodenhof.circleimageview.CircleImageView(this);
        android.widget.LinearLayout.LayoutParams lp =
                new android.widget.LinearLayout.LayoutParams((int) (36 * d), (int) (36 * d));
        lp.setMarginEnd((int) (12 * d));
        row.addView(iv, lp);
        String photo = memberPhotos.get(uid);
        if (photo != null && !photo.isEmpty()) {
            com.callx.app.cache.ChatAvatarBinder.bind(this, iv, photo, 0L, R.drawable.ic_person);
        } else {
            iv.setImageResource(R.drawable.ic_person);
        }

        android.widget.TextView tvName = new android.widget.TextView(this);
        tvName.setText(name);
        tvName.setTextSize(15);
        row.addView(tvName, new android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (trailingEmoji != null) {
            android.widget.TextView tvEmoji = new android.widget.TextView(this);
            tvEmoji.setText(trailingEmoji);
            tvEmoji.setTextSize(22);
            row.addView(tvEmoji);
        }
        return row;
    }

    // toggleStar() moved to GroupStarredController#toggleStar — same
    // Firebase + Room write, just no longer inline on the Activity.

    private void copyText(Message m) {
        if (m.text == null || m.text.isEmpty()) return;
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("message", m.text));
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * "Translate" from the long-press action sheet. Target language is the
     * phone's current locale.
     */
    private void translateMessage(Message m) {
        if (m.text == null || m.text.trim().isEmpty()) return;
        String targetLang = java.util.Locale.getDefault().getLanguage();

        Toast.makeText(this, "Translating…", Toast.LENGTH_SHORT).show();
        com.callx.app.utils.MessageTranslator.translate(m.text, targetLang,
            new com.callx.app.utils.MessageTranslator.Callback() {
                @Override public void onSuccess(String translatedText, String detectedLang) {
                    showTranslationDialog(m.text, translatedText);
                }
                @Override public void onError(String message) {
                    Toast.makeText(GroupChatActivity.this, "Translate failed: " + message, Toast.LENGTH_SHORT).show();
                }
            });
    }

    private void showTranslationDialog(String original, String translated) {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);

        android.widget.TextView tvOriginalLabel = new android.widget.TextView(this);
        tvOriginalLabel.setText("Original");
        tvOriginalLabel.setTextColor(0xFF888888);
        tvOriginalLabel.setTextSize(12);
        box.addView(tvOriginalLabel);

        android.widget.TextView tvOriginal = new android.widget.TextView(this);
        tvOriginal.setText(original);
        tvOriginal.setTextSize(15);
        tvOriginal.setPadding(0, 4, 0, 20);
        box.addView(tvOriginal);

        android.widget.TextView tvTranslatedLabel = new android.widget.TextView(this);
        tvTranslatedLabel.setText("Translated");
        tvTranslatedLabel.setTextColor(0xFF888888);
        tvTranslatedLabel.setTextSize(12);
        box.addView(tvTranslatedLabel);

        android.widget.TextView tvTranslated = new android.widget.TextView(this);
        tvTranslated.setText(translated);
        tvTranslated.setTextSize(15);
        tvTranslated.setTypeface(null, android.graphics.Typeface.BOLD);
        tvTranslated.setPadding(0, 4, 0, 0);
        box.addView(tvTranslated);

        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
            .setView(box)
            .setPositiveButton("Copy translation", (d, w) -> {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("translation", translated));
                Toast.makeText(this, "Translation copied", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Close", null)
            .create();
        com.callx.app.utils.AlertDialogStyler.showRounded(dlg);
    }

    private void forwardMessage(Message m) {
        if ("multi_media".equals(m.type)) {
            final int count = m.mediaItems == null ? 0 : m.mediaItems.size();
            android.util.Log.i("FwdAlbum", "source: items=" + count);
            if (count == 0) {
                android.widget.Toast.makeText(this, "Album forward nahi hua, dobara forward karein", android.widget.Toast.LENGTH_LONG).show();
                return;
            }
        }
        Intent i = new Intent().setClassName(this, "com.callx.app.activities.ContactsActivity");
        i.putExtra("forwardText",     m.text);
        i.putExtra("forwardType",     m.type);
        com.callx.app.utils.InviteShare.putExtras(i, m);
        i.putExtra("forwardMedia",    m.mediaUrl);
        i.putExtra("forwardFileName", m.fileName);
        com.callx.app.utils.ForwardMeta.putSingle(i, m);
        // ── Voice Caption on Photo — group media is plaintext (no E2E), so
        // just carry the clip's URL/duration across as-is ──
        if (m.voiceUrl != null && !m.voiceUrl.isEmpty()) {
            i.putExtra("forwardVoiceUrl",      m.voiceUrl);
            i.putExtra("forwardVoiceDuration", m.voiceDuration != null ? m.voiceDuration : 0L);
        }
        if ("multi_media".equals(m.type) && m.mediaItems != null && !m.mediaItems.isEmpty()) {
            i.putExtra("forwardMediaItemsJson",
                    com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(m.mediaItems));
            i.putExtra("forwardCaption", m.caption);
        }
        startActivity(i);
    }

    /** #1 fix — forward a whole group or a gallery-selected subset of it. */
    private void forwardGalleryMessage(Message groupMessage, java.util.List<Integer> indices) {
        if (groupMessage.mediaItems == null || groupMessage.mediaItems.isEmpty()) return;
        if (indices == null || indices.isEmpty()) { forwardMessage(groupMessage); return; }
        java.util.List<java.util.Map<String, Object>> subset = new java.util.ArrayList<>();
        for (Integer idx : indices) {
            if (idx != null && idx >= 0 && idx < groupMessage.mediaItems.size()) {
                subset.add(groupMessage.mediaItems.get(idx));
            }
        }
        if (subset.isEmpty()) return;
        Message subsetMsg = new Message();
        subsetMsg.type = "multi_media";
        subsetMsg.mediaItems = subset;
        subsetMsg.caption = subset.size() == groupMessage.mediaItems.size() ? groupMessage.caption : null;
        forwardMessage(subsetMsg);
    }

    /** #4/#2 fix — apply a per-item delete/star/caption-edit requested from the gallery. */
    private void applyGalleryItemAction(Message groupMessage, com.callx.app.conversation.GalleryItemActionBridge.PendingAction action) {
        if (groupMessage.mediaItems == null || action.itemIndex < 0
                || action.itemIndex >= groupMessage.mediaItems.size()) return;
        String msgId = groupMessage.id != null && !groupMessage.id.isEmpty()
                ? groupMessage.id : groupMessage.messageId;
        if (msgId == null || groupMessagesRef == null) return;

        java.util.List<java.util.Map<String, Object>> updated =
                new java.util.ArrayList<>(groupMessage.mediaItems);

        switch (action.action) {
            case com.callx.app.conversation.GalleryItemActionBridge.ACTION_DELETE_ITEM: {
                updated.remove(action.itemIndex);
                if (updated.isEmpty()) {
                    groupMessagesRef.child(msgId).child("deleted").setValue(true);
                    groupMessagesRef.child(msgId).child("text").setValue("");
                    groupMessagesRef.child(msgId).child("mediaItems").setValue(null);
                    com.callx.app.chatlist.ListActivity.clearGroupReaction(
                            groupId, java.util.Collections.singletonList(msgId), null);
                    com.callx.app.sync.OfflineOutbox.enqueueDeleteForEveryone(
                            GroupChatActivity.this, groupId, msgId, true);
                } else {
                    groupMessagesRef.child(msgId).child("mediaItems").setValue(updated);
                }
                android.widget.Toast.makeText(this, "Photo removed", android.widget.Toast.LENGTH_SHORT).show();
                break;
            }
            case com.callx.app.conversation.GalleryItemActionBridge.ACTION_STAR_ITEM:
            case com.callx.app.conversation.GalleryItemActionBridge.ACTION_UNSTAR_ITEM: {
                java.util.Map<String, Object> item = new java.util.LinkedHashMap<>(updated.get(action.itemIndex));
                item.put("starred", com.callx.app.conversation.GalleryItemActionBridge.ACTION_STAR_ITEM.equals(action.action));
                updated.set(action.itemIndex, item);
                groupMessagesRef.child(msgId).child("mediaItems").setValue(updated);
                break;
            }
            case com.callx.app.conversation.GalleryItemActionBridge.ACTION_EDIT_CAPTION: {
                java.util.Map<String, Object> item = new java.util.LinkedHashMap<>(updated.get(action.itemIndex));
                if (action.caption == null || action.caption.isEmpty()) item.remove("caption");
                else item.put("caption", action.caption);
                updated.set(action.itemIndex, item);
                groupMessagesRef.child(msgId).child("mediaItems").setValue(updated);
                break;
            }
            default: break;
        }
    }

    private void forwardSelectedMessages() {
        java.util.List<com.callx.app.models.Message> selected = pagingAdapter.getSelectedMessages();
        if (selected.isEmpty()) {
            android.widget.Toast.makeText(this, "Koi message select nahi", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.ArrayList<String> texts     = new java.util.ArrayList<>();
        java.util.ArrayList<String> types     = new java.util.ArrayList<>();
        java.util.ArrayList<String> medias    = new java.util.ArrayList<>();
        java.util.ArrayList<String> fileNames = new java.util.ArrayList<>();
        // #2 fix — same as ChatActivity: don't drop mediaItems when a
        // multi_media (grouped) message is part of a multi-select forward.
        java.util.ArrayList<String> mediaItemsJsonList = new java.util.ArrayList<>();
        java.util.ArrayList<String> captions = new java.util.ArrayList<>();
        // Poll data serialized as JSON so polls can be forwarded with full structure
        java.util.ArrayList<String> pollJsonList = new java.util.ArrayList<>();
        java.util.ArrayList<String> itemMetas = new java.util.ArrayList<>();
        selected.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
        for (com.callx.app.models.Message m : selected) {
            texts.add(m.text != null ? m.text : "");
            types.add(m.type == null ? "text" : m.type);
            medias.add(m.mediaUrl != null ? m.mediaUrl : "");
            fileNames.add(m.fileName != null ? m.fileName : "");
            boolean isGroupMsg = "multi_media".equals(m.type) && m.mediaItems != null && !m.mediaItems.isEmpty();
            mediaItemsJsonList.add(isGroupMsg
                    ? com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(m.mediaItems) : "");
            captions.add(isGroupMsg && m.caption != null ? m.caption : "");
            // Serialize poll data for forwarding (preserves multiChoice, options, etc.)
            String pollJson = "";
            if ("poll".equals(m.type) && m.pollQuestion != null) {
                try {
                    org.json.JSONObject pj = new org.json.JSONObject();
                    pj.put("question", m.pollQuestion != null ? m.pollQuestion : "");
                    pj.put("anonymous", Boolean.TRUE.equals(m.pollAnonymous));
                    pj.put("multiChoice", Boolean.TRUE.equals(m.pollMultiChoice));
                    org.json.JSONArray opts = new org.json.JSONArray();
                    if (m.pollOptions != null) { for (String o : m.pollOptions) opts.put(o); }
                    pj.put("options", opts);
                    pollJson = pj.toString();
                } catch (Exception ignored) {}
            }
            pollJsonList.add(pollJson);
            itemMetas.add(com.callx.app.utils.ForwardMeta.isCard(m.type)
                    ? com.callx.app.utils.ForwardMeta.cardJson(m) : com.callx.app.utils.ForwardMeta.itemJson(m));
        }
        Intent i = new Intent().setClassName(this, "com.callx.app.activities.ContactsActivity");
        i.putStringArrayListExtra("forwardTexts",     texts);
        i.putStringArrayListExtra("forwardTypes",     types);
        i.putStringArrayListExtra("forwardMedias",    medias);
        i.putStringArrayListExtra("forwardFileNames", fileNames);
        i.putStringArrayListExtra("forwardMediaItemsJsonList", mediaItemsJsonList);
        i.putStringArrayListExtra("forwardCaptionsList", captions);
        i.putStringArrayListExtra("forwardPollJsonList", pollJsonList);
        i.putStringArrayListExtra("forwardItemMetaList", itemMetas);
        startActivity(i);
        pagingAdapter.exitMultiSelectMode();
    }

    private boolean selectionToolbarSetup = false;

    // PERF: ll_selection_toolbar is behind a ViewStub in activity_chat.xml
    // (see layout_selection_toolbar.xml) — only inflated the first time the
    // user actually enters multi-select, instead of on every chat open.
    private void setupSelectionToolbar() {
        if (selectionToolbarSetup) return;
        selectionToolbarSetup = true;

        android.view.View stub = binding.getRoot().findViewById(com.callx.app.chat.R.id.stub_selection_toolbar);
        if (stub instanceof android.view.ViewStub) ((android.view.ViewStub) stub).inflate();

        android.view.View btnClose = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.btn_selection_close);
        if (btnClose != null) btnClose.setOnClickListener(v -> {
            pagingAdapter.exitMultiSelectMode();
            hideMultiSelectBar();
        });

        android.view.View btnFwd = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.btn_selection_forward);
        if (btnFwd != null) btnFwd.setOnClickListener(v -> forwardSelectedMessages());

        android.view.View btnDel = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.btn_selection_delete);
        if (btnDel != null) btnDel.setOnClickListener(v -> {
            java.util.List<com.callx.app.models.Message> sel = pagingAdapter.getSelectedMessages();
            if (!sel.isEmpty()) {
                confirmDelete(sel.get(0));
                pagingAdapter.exitMultiSelectMode();
                hideMultiSelectBar();
            }
        });

        android.view.View btnStar = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.btn_selection_star);
        if (btnStar != null) btnStar.setOnClickListener(v -> {
            java.util.List<com.callx.app.models.Message> sel = pagingAdapter.getSelectedMessages();
            for (com.callx.app.models.Message m : sel) starredController.toggleStar(m);
            pagingAdapter.exitMultiSelectMode();
            hideMultiSelectBar();
        });

        android.view.View btnReply = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.btn_selection_reply);
        if (btnReply != null) btnReply.setOnClickListener(v -> {
            java.util.List<com.callx.app.models.Message> sel = pagingAdapter.getSelectedMessages();
            if (!sel.isEmpty()) startReply(sel.get(0));
            pagingAdapter.exitMultiSelectMode();
            hideMultiSelectBar();
        });

        android.view.View btnInfo = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.btn_selection_info);
        if (btnInfo != null) btnInfo.setOnClickListener(v -> {
            java.util.List<com.callx.app.models.Message> sel = pagingAdapter.getSelectedMessages();
            if (sel.size() == 1) showGroupMessageInfoDialog(sel.get(0));
            pagingAdapter.exitMultiSelectMode();
            hideMultiSelectBar();
        });
    }

    /**
     * Group analogue of ChatActivity#showMessageInfoDialog — for an outgoing
     * message this breaks delivery/read down PER MEMBER (WhatsApp group
     * Message Info style) instead of the single delivered/seen time 1:1
     * shows, since a group has many recipients, not one. Text messages only,
     * same scope as the tick system above.
     */
    private void showGroupMessageInfoDialog(Message mParam) {
        if (mParam == null) return;
        // BUG FIX: same root cause as ChatActivity#showMessageInfoDialog —
        // getSelectedMessages() can hand back a stale/near-empty Message
        // (Paging reload window right after a fast send) for the id the
        // user actually tapped Info on, which then renders as a *received*
        // message ("Sent" only — no Read By/Delivered To/Pending sections)
        // even for the sender's own outgoing group message. Re-resolve the
        // same id off the adapter's live snapshot right before building the
        // sheet's data.
        String infoId = mParam.messageId != null ? mParam.messageId : mParam.id;
        Message resolved = mParam;
        if (pagingAdapter != null && infoId != null) {
            Message fresh = pagingAdapter.findMessageById(infoId);
            if (fresh != null) resolved = fresh;
        }
        // Effectively-final reference for use inside the inner class/lambdas below
        // (the ValueEventListener and GroupMessageReadObserver callback mutate
        // m.readBy/m.deliveredBy, which requires m itself to never be reassigned).
        final Message m = resolved;
        if (m.id == null || m.id.isEmpty()) m.id = infoId;
        // BUG FIX (root cause of "group Message Info shows nothing"):
        // findMessageById() can return a fresh-but-still-partial snapshot
        // (Paging reload mid-flight) whose senderId hasn't been populated
        // yet, even though every other field is fine. That null senderId
        // made isOutgoing resolve to false for the sender's OWN message,
        // which sends it down the early-return "received" branch below —
        // rendering just a single "Sent" line and skipping the entire
        // Read By/Delivered To/Pending build (and the live Firebase
        // correction listener) permanently, since nothing re-evaluates
        // isOutgoing afterwards. Fall back to mParam's senderId (the value
        // actually bound on the bubble the user long-pressed) whenever the
        // resolved copy is missing it, so a real outgoing message can never
        // be misclassified as received.
        if ((m.senderId == null || m.senderId.isEmpty()) && mParam.senderId != null) {
            m.senderId = mParam.senderId;
        }
        boolean isOutgoing = m.senderId != null && currentUid.equals(m.senderId);

        com.callx.app.conversation.info.MessageInfoData data = new com.callx.app.conversation.info.MessageInfoData();
        data.isGroup = true;
        data.isOutgoing = isOutgoing;
        data.messageId = m.id;
        data.messageType = m.type != null ? m.type : "text";
        data.previewLabel = com.callx.app.conversation.info.MessageInfoPreviewUtil.buildPreview(m);
        data.sentAt = m.timestamp != null ? m.timestamp : 0L;

        if (!isOutgoing) {
            // Received message — mirrors 1:1's non-outgoing branch: no
            // per-member breakdown makes sense from a recipient's own view.
            data.incomingStatus = m.status != null ? m.status : "sent";
            com.callx.app.conversation.info.MessageInfoBridge.set(data);
            com.callx.app.conversation.info.MessageInfoBottomSheet.newInstance()
                    .show(getSupportFragmentManager(), com.callx.app.conversation.info.MessageInfoBottomSheet.TAG);
            return;
        }

        // Outgoing group message — every other current member, bucketed by
        // read / delivered-only / not-yet-delivered. Uses the live
        // memberNames/memberPhotos maps for display name + avatar.
        java.util.List<String> otherUids = new java.util.ArrayList<>(memberNames.keySet());
        otherUids.remove(m.senderId);
        data.totalOthers = otherUids.size();
        fillGroupReceiptBuckets(data, otherUids, m.readBy, m.deliveredBy);

        // v1124 PREFETCH FIX: the old loop fired Glide.preload() (DATA, LOW, no override) for EVERY member — 256
        // requests that only warmed raw bytes under a key the row bind never used, so each visible row decoded
        // again. Now: the same warmRow() the chat list uses (same row url, size, circle-crop and caches as the
        // sheet's RowAvatarTarget bind), only for the rows that fit the first screen of the sheet, in display
        // order (read -> delivered -> pending), first ones HIGH. Deduped by the pipeline (in-flight + L1/L2 peek);
        // rows further down load on bind (HIGH, deduped with anything still in flight).
        warmInfoSheetRows(data);

        com.callx.app.conversation.info.MessageInfoBridge.set(data);
        com.callx.app.conversation.info.MessageInfoBottomSheet sheet =
                com.callx.app.conversation.info.MessageInfoBottomSheet.newInstance();
        sheet.show(getSupportFragmentManager(), com.callx.app.conversation.info.MessageInfoBottomSheet.TAG);
        activeInfoSheet = sheet;

        // v1126: the separate addListenerForSingleValueEvent() "fresh read" is gone. The observer below is a
        // persistent ValueEventListener on the same groupMessages/{groupId}/{msgId} node: its FIRST callback is
        // that same fresh snapshot (then server-confirmed updates), so the old read was a second listener + a
        // second bucket rebuild + a full seen-by memo wipe (invalidateSeenByCache) for identical data.
        // Attach live observer so info sheet stays fresh as more people read
        // v1128: when the message was selected first, its observer is already attached and has delivered its
        // first (fresh) snapshot into m.readBy / the bubble — reuse it instead of detach + attach + wait again.
        if (!(infoObserverPreattached && activeReadByObserver != null && m.id.equals(infoObserverMsgId)
                && infoObserverUidCount == otherUids.size())) {
            attachInfoReadByObserver(m, otherUids);
        }
        infoObserverPreattached = false;
    }

    /** v1128: msg id + member count of the live receipt observer, and whether it was attached at selection time. */
    private String infoObserverMsgId;
    private int infoObserverUidCount;
    private boolean infoObserverPreattached;

    /** Attaches (replacing any previous) the single live receipt observer for the Info sheet of {@code m}. */
    private void attachInfoReadByObserver(final Message m, final java.util.List<String> otherUids) {
        if (activeReadByObserver != null) activeReadByObserver.detach();
        infoObserverMsgId = m.id;
        infoObserverUidCount = otherUids.size();
        final int[] infoRowHint = { -1 };
        activeReadByObserver = new GroupMessageReadObserver(groupId, m.id, (rb, db) -> {
            // Update the live message's readBy so the "Seen by" strip also refreshes
            if (rb != null) m.readBy = rb;
            if (db != null) m.deliveredBy = db;
            // Notify adapter to refresh the bubble (PAYLOAD_READ_BY)
            if (pagingAdapter != null) {
                // v1126: remembered row index checked first — ticks for the same message no longer re-scan
                // the whole paged list; falls back to the scan if the list shifted.
                int pos = -1;
                final int count = pagingAdapter.getItemCount();
                final int hint = infoRowHint[0];
                if (hint >= 0 && hint < count) {
                    com.callx.app.models.Message hm = pagingAdapter.peek(hint);
                    if (hm != null && m.id.equals(hm.id)) pos = hint;
                }
                for (int i = 0; pos < 0 && i < count; i++) {
                    com.callx.app.models.Message item = pagingAdapter.peek(i);
                    if (item != null && m.id.equals(item.id)) pos = i;
                }
                if (pos >= 0) {
                    infoRowHint[0] = pos;
                    com.callx.app.models.Message item = pagingAdapter.peek(pos);
                    // Skip the bubble rebind when this tick carries the receipts the row already has
                    // (the observer's first callback usually does).
                    final boolean same = item != null && java.util.Objects.equals(item.readBy, rb)
                            && java.util.Objects.equals(item.deliveredBy, db);
                    if (item != null && !same) {
                        item.readBy      = rb;
                        item.deliveredBy = db;
                        // Also refreshes the own row above (its reader-avatar
                        // strip depends on this row's readers). v1126: per-row memo invalidation.
                        pagingAdapter.notifyReadByChanged(pos);
                    }
                }
            }
            // WHATSAPP-LEVEL MESSAGE INFO FIX: also push into the open sheet
            // itself, not just the message list underneath it — previously
            // this observer updated `m` and the bubble tick but the sheet's
            // already-rendered rows never changed, so a sender watching
            // Message Info open would never see it flip from Pending to
            // Delivered/Read live the way WhatsApp does.
            pushGroupInfoUpdate(m.id, otherUids, rb, db);
        });
        activeReadByObserver.attach();
    }

    /** Reads a receipt child (readBy/deliveredBy) off a message snapshot into a uid→timestamp map. */
    private static java.util.Map<String, Long> readReceiptChild(
            com.google.firebase.database.DataSnapshot msgSnap, String childName) {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        com.google.firebase.database.DataSnapshot child = msgSnap.child(childName);
        for (com.google.firebase.database.DataSnapshot uidSnap : child.getChildren()) {
            Object raw = uidSnap.getValue();
            if (raw instanceof Number && uidSnap.getKey() != null) {
                long ts = ((Number) raw).longValue();
                if (ts > 0) out.put(uidSnap.getKey(), ts);
            }
        }
        return out;
    }

    /**
     * Rebuilds the read/delivered-only/pending buckets from fresh receipt
     * maps and pushes them into whichever Message Info sheet is currently
     * open, if it's still open and still showing this exact message.
     */
    private void pushGroupInfoUpdate(String msgId, java.util.List<String> otherUids,
                                      java.util.Map<String, Long> readByMap,
                                      java.util.Map<String, Long> deliveredByMap) {
        if (activeInfoSheet == null || !activeInfoSheet.isAdded()) return;
        com.callx.app.conversation.info.MessageInfoData fresh =
                new com.callx.app.conversation.info.MessageInfoData();
        fresh.messageId = msgId;
        fresh.isGroup = true;
        fresh.isOutgoing = true;
        fresh.totalOthers = otherUids != null ? otherUids.size() : 0;
        fillGroupReceiptBuckets(fresh, otherUids, readByMap, deliveredByMap);
        activeInfoSheet.updateGroupData(fresh);
    }

    // ── v1128: Info work starts when the message is SELECTED, not when Info is tapped ─────────────────────────────
    /** Msg id the selection-time prep ran for (so a repeated 1-selected callback is a no-op). */
    private String infoPrepMsgId;

    /**
     * One own group message selected -> the user may tap Info next (a second or two later). Use that time:
     * warm the avatars of the Info rows' first screen (same warmRow() the sheet binds with) and attach the live
     * receipt observer, so by the tap the bubble/readBy are already fresh and the sheet's rows decode from cache.
     * Received messages show a single status row (no receipts) -> nothing to prepare.
     */
    private void prepareInfoForSelection() {
        if (pagingAdapter == null || currentUid == null || groupId == null) return;
        final java.util.List<Message> sel = pagingAdapter.getSelectedMessages();
        if (sel.size() != 1) { cancelInfoPrep(); return; }
        final Message sp = sel.get(0);
        if (sp == null || sp.senderId == null || !currentUid.equals(sp.senderId)) { cancelInfoPrep(); return; }
        final String id = sp.messageId != null ? sp.messageId : sp.id;
        if (id == null || id.isEmpty()) return;
        if (id.equals(infoPrepMsgId) && activeReadByObserver != null) return;
        if (activeInfoSheet != null) return;   // a sheet is already live: it owns the observer
        Message resolved = pagingAdapter.findMessageById(id);
        if (resolved == null) resolved = sp;
        final Message m = resolved;
        if (m.id == null || m.id.isEmpty()) m.id = id;
        final java.util.List<String> otherUids = new java.util.ArrayList<>(memberNames.keySet());
        otherUids.remove(currentUid);
        if (otherUids.isEmpty()) return;
        final com.callx.app.conversation.info.MessageInfoData warm = new com.callx.app.conversation.info.MessageInfoData();
        fillGroupReceiptBuckets(warm, otherUids, m.readBy, m.deliveredBy);
        warmInfoSheetRows(warm);
        attachInfoReadByObserver(m, otherUids);
        infoObserverPreattached = true;
        infoPrepMsgId = id;
    }

    /** Selection ended / changed to something that cannot open Info: drop an observer nobody adopted. */
    private void cancelInfoPrep() {
        infoPrepMsgId = null;
        if (infoObserverPreattached && activeInfoSheet == null && activeReadByObserver != null) {
            activeReadByObserver.detach();
            activeReadByObserver = null;
        }
        infoObserverPreattached = false;
    }

    /** Rows warmed ahead of the Message-info sheet: roughly its first screen. */
    private static final int INFO_WARM_MAX = 12, INFO_WARM_HIGH = 6;

    private void warmInfoSheetRows(com.callx.app.conversation.info.MessageInfoData data) {
        final android.content.Context app = getApplicationContext();
        int n = 0;
        for (java.util.List<com.callx.app.conversation.info.MessageInfoData.MemberReceipt> l :
                java.util.Arrays.asList(data.readBy, data.deliveredOnly, data.pending)) {
            for (com.callx.app.conversation.info.MessageInfoData.MemberReceipt r : l) {
                if (n >= INFO_WARM_MAX) return;
                if (r.photoUrl == null || r.photoUrl.isEmpty()) continue;
                if (n < INFO_WARM_HIGH) com.callx.app.cache.ChatAvatarBinder.warmRowHigh(app, r.photoUrl, r.avatarVersion);
                else com.callx.app.cache.ChatAvatarBinder.warmRow(app, r.photoUrl, r.avatarVersion);
                n++;
            }
        }
    }

    /** Buckets each of otherUids into data.readBy / data.deliveredOnly / data.pending. */
    private void fillGroupReceiptBuckets(com.callx.app.conversation.info.MessageInfoData data,
                                          java.util.List<String> otherUids,
                                          java.util.Map<String, Long> readByMap,
                                          java.util.Map<String, Long> deliveredByMap) {
        data.readBy.clear();
        data.deliveredOnly.clear();
        data.pending.clear();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String uid : otherUids) {
            if (uid == null || uid.isEmpty() || !seen.add(uid)) continue;
            String name = memberNames.get(uid);
            if (name == null || name.isEmpty()) name = "Member";
            String photo = memberPhotos != null ? memberPhotos.get(uid) : null;
            final long avVer = GroupMemberProfiles.versionOf(uid);
            Long readTs = readByMap != null ? readByMap.get(uid) : null;
            Long delTs  = deliveredByMap != null ? deliveredByMap.get(uid) : null;
            if (readTs != null && readTs > 0) {
                data.readBy.add(new com.callx.app.conversation.info.MessageInfoData.MemberReceipt(uid, name, photo, readTs, avVer));
            } else if (delTs != null && delTs > 0) {
                data.deliveredOnly.add(new com.callx.app.conversation.info.MessageInfoData.MemberReceipt(uid, name, photo, delTs, avVer));
            } else {
                data.pending.add(new com.callx.app.conversation.info.MessageInfoData.MemberReceipt(uid, name, photo, null, avVer));
            }
        }
        java.util.Comparator<com.callx.app.conversation.info.MessageInfoData.MemberReceipt> newestFirst =
                (a, b) -> {
                    long at = a.timestamp == null ? 0 : a.timestamp;
                    long bt = b.timestamp == null ? 0 : b.timestamp;
                    if (at != bt) return Long.compare(bt, at);
                    return a.name.compareToIgnoreCase(b.name);
                };
        java.util.Collections.sort(data.readBy, newestFirst);
        java.util.Collections.sort(data.deliveredOnly, newestFirst);
        java.util.Collections.sort(data.pending,
                (a, b) -> a.name.compareToIgnoreCase(b.name));
        data.totalOthers = seen.size();
    }

    // ── MessageInfoBottomSheet.HostRecyclerPauseListener ────────────────────
    // Same reasoning as ChatActivity: the sheet fully covers rvMessages, so
    // freeze its layout/scroll compute for that interval rather than letting
    // both RecyclerViews lay out/animate in the same frame.
    @Override
    public void onMessageInfoOpened() {
        binding.rvMessages.suppressLayout(true);
    }

    @Override
    public void onMessageInfoClosed() {
        binding.rvMessages.suppressLayout(false);
        activeInfoSheet = null;
        if (activeReadByObserver != null) { activeReadByObserver.detach(); activeReadByObserver = null; }
        infoObserverPreattached = false;
        infoPrepMsgId = null;
        binding.getRoot().post(this::prewarmInfoShell);   // the shown Dialog is spent: build the next one at idle
    }

    private void showMultiSelectBar(int count) {
        setupSelectionToolbar();
        binding.toolbar.setVisibility(android.view.View.GONE);
        android.view.View selBar = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.ll_selection_toolbar);
        if (selBar != null) selBar.setVisibility(android.view.View.VISIBLE);
        android.widget.TextView tvCount = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.tv_selection_count);
        if (tvCount != null) tvCount.setText(String.valueOf(count));
        android.view.View btnInfo = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.btn_selection_info);
        if (btnInfo != null) btnInfo.setVisibility(count == 1 ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    private void hideMultiSelectBar() {
        binding.toolbar.setVisibility(android.view.View.VISIBLE);
        android.view.View selBar = binding.getRoot().findViewById(
                com.callx.app.chat.R.id.ll_selection_toolbar);
        if (selBar != null) selBar.setVisibility(android.view.View.GONE);
    }

    // ─────────────────────────────────────────────────────────────────────
    // PINNED MESSAGE (Feature 8)
    // ─────────────────────────────────────────────────────────────────────

    // PERF: ll_pinned_banner is behind a ViewStub in activity_chat.xml
    // (see layout_pinned_banner.xml) — only inflated the first time a
    // message is actually pinned in this group, instead of on every chat
    // screen open (most groups never pin anything). Cached here once
    // inflated; use pinnedBanner() to get it, never reference the field
    // directly.
    private com.callx.app.chat.databinding.LayoutPinnedBannerBinding pinnedBannerBinding;

    /** Lazily inflates the pinned-banner ViewStub on first use, wiring the
     *  static unpin click just once. Safe to call repeatedly. */
    private com.callx.app.chat.databinding.LayoutPinnedBannerBinding pinnedBanner() {
        if (pinnedBannerBinding == null) {
            View inflated = binding.stubPinnedBanner.inflate();
            pinnedBannerBinding = com.callx.app.chat.databinding.LayoutPinnedBannerBinding.bind(inflated);
            pinnedBannerBinding.btnUnpin.setOnClickListener(v -> {
                if (pinnedMsgId != null) unpinMessage(pinnedMsgId);
            });
        }
        return pinnedBannerBinding;
    }

    private com.google.firebase.database.DatabaseReference pinnedRef;
    private ValueEventListener pinnedListener;

    private void watchPinnedMessage() {
        pinnedRef = FirebaseUtils.getGroupsRef().child(groupId).child("pinnedMessageId");
        // v1136: handle kept so onDestroy can remove it (was an anonymous listener that was never detached).
        pinnedListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot s) {
                if (isFinishing() || isDestroyed()) return;
                pinnedMsgId = s.getValue(String.class);
                if (pinnedMsgId == null || pinnedMsgId.isEmpty()) {
                    hidePinnedBanner();
                } else {
                    fetchAndShowPinnedBanner(pinnedMsgId);
                }
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        pinnedRef.addValueEventListener(pinnedListener);
    }

    private void fetchAndShowPinnedBanner(String msgId) {
        // v1136: Room first (plaintext, already decrypted, no network round-trip, no CustomClassMapper on main);
        // Firebase is only the fallback for a pinned message that is not in the local DB yet.
        ioExecutor.execute(() -> {
            MessageEntity e = db != null ? db.messageDao().getMessageById(msgId) : null;
            if (e != null) {
                final String txt = e.text != null && !e.text.isEmpty() ? e.text
                        : "[" + (e.type != null ? e.type : "media") + "]";
                runOnUiThread(() -> showPinnedPreview(msgId, txt));
                return;
            }
            runOnUiThread(() -> groupMessagesRef.child(msgId).addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot s) {
                    if (isFinishing() || isDestroyed()) return;
                    if (!s.exists()) { hidePinnedBanner(); return; }
                    final Object t = s.child("text").getValue();
                    final Object ty = s.child("type").getValue();
                    final String txt = t instanceof String && !((String) t).isEmpty() ? (String) t
                            : "[" + (ty instanceof String ? (String) ty : "media") + "]";
                    showPinnedPreview(msgId, txt);
                }
                @Override public void onCancelled(@NonNull DatabaseError e2) {}
            }));
        });
    }

    private void showPinnedPreview(String msgId, String txt) {
        if (isFinishing() || isDestroyed() || binding == null) return;
        if (!msgId.equals(pinnedMsgId)) return;   // pin changed/removed while we were loading
        // PERF: only inflates the banner the first time this group actually has a pinned message.
        com.callx.app.chat.databinding.LayoutPinnedBannerBinding pb = pinnedBanner();
        pb.tvPinnedPreview.setText("📌  " + txt);
        pb.getRoot().setVisibility(View.VISIBLE);
    }

    private void hidePinnedBanner() {
        // Don't force-inflate just to hide it — if it was never shown yet,
        // it's already gone.
        if (pinnedBannerBinding != null) pinnedBannerBinding.getRoot().setVisibility(View.GONE);
        pinnedMsgId = null;
    }

    private void unpinMessage(String msgId) {
        groupMessagesRef.child(msgId).child("pinned").setValue(false);
        FirebaseUtils.getGroupsRef().child(groupId).child("pinnedMessageId").removeValue();
        hidePinnedBanner();
        Toast.makeText(this, "Unpinned", Toast.LENGTH_SHORT).show();
    }

    // ─────────────────────────────────────────────────────────────────────
    // REAL-TIME HEADER (typing + member count)
    // ─────────────────────────────────────────────────────────────────────

    private void setupTypingHeader() {
        typingRef  = FirebaseUtils.getGroupTypingRef(groupId);

        typingListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                // v1132: build into a reused scratch map and refresh only when who-is-typing really changed
                // (a repeated "still typing" tick / own echo used to re-run subtitle + strip every time).
                typingScratch.clear();
                for (DataSnapshot c : snap.getChildren()) {
                    String uid = c.getKey();
                    if (uid == null || uid.equals(currentUid)) continue;
                    Object val = c.getValue();
                    String name = val != null ? String.valueOf(val) : "";
                    if (name.isEmpty() || "true".equalsIgnoreCase(name))
                        name = memberNames.getOrDefault(uid, "Someone");
                    typingScratch.put(uid, name);
                }
                if (typingScratch.equals(typingNames)) return;
                typingNames.clear();
                typingNames.putAll(typingScratch);
                setReplyTargetWatchActive(!typingNames.isEmpty());   // v1413: glow listener only while someone types
                refreshSubtitle();
                refreshTypingStrip();
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        typingRef.addValueEventListener(typingListener);

        // Per-message "someone is replying to this" glow — aggregated across
        // every other member currently typing into the reply bar, mirrors
        // GroupWatchingController's per-message viewing-dot aggregation.
        typingReplyRef = FirebaseUtils.getChatTypingReplyRef(groupId);
        typingReplyListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                java.util.Set<String> ids = new HashSet<>();
                for (DataSnapshot c : snap.getChildren()) {
                    String uid = c.getKey();
                    if (uid == null || uid.equals(currentUid)) continue;
                    String mid = c.getValue(String.class);
                    if (mid != null) ids.add(mid);
                }
                if (pagingAdapter != null) pagingAdapter.setReplyTargetMessageIds(ids);
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        // v1413 PERF: NOT attached here any more — the node is only non-empty while somebody types into a reply bar,
        // so setReplyTargetWatchActive() attaches it from the typing listener above and drops it when typing stops.
        subtitleHandler.post(subtitleTick);
    }

    private boolean typingReplyAttached;

    /** v1413: attach/detach the per-message "being replied to" glow listener; detaching also clears the glow. */
    private void setReplyTargetWatchActive(boolean active) {
        if (typingReplyRef == null || typingReplyListener == null || active == typingReplyAttached) return;
        typingReplyAttached = active;
        if (active) {
            typingReplyRef.addValueEventListener(typingReplyListener);
        } else {
            typingReplyRef.removeEventListener(typingReplyListener);
            if (pagingAdapter != null) pagingAdapter.setReplyTargetMessageIds(java.util.Collections.emptySet());
        }
    }

    /** v1129: one members child -> diff name/role into the live maps. Untouched member = 2 map lookups. */
    private void applyMemberChild(@NonNull DataSnapshot c) {
        final String uid = c.getKey();
        if (uid == null) return;
        // v1130: raw getValue() + instanceof — skips the CustomClassMapper conversion path of getValue(Class).
        final Object nv = c.child("name").getValue();
        final Object rv = c.child("role").getValue();
        final String name = nv instanceof String ? (String) nv : null;
        final String role = rv instanceof String ? (String) rv : null;
        final boolean nameMissing = name == null || name.isEmpty();
        final String prevName = memberNames.get(uid);
        boolean changed = false;
        if (!nameMissing) {
            if (!name.equals(prevName)) {
                if (prevName == null) invalidateMembersSnapshot();
                memberNames.put(uid, name);
                pendingMemberNamesChanged = true;
                pendingMemberLabelUids.add(uid);   // bubble name row shows the live name
                changed = true;
            }
        } else if (prevName == null) {
            // Placeholder only for a uid we know nothing about — never overwrite a resolved/restored
            // name with "Member" (that flipped the name twice and rebuilt the mention list twice).
            memberNames.put(uid, "Member");
            invalidateMembersSnapshot();
            pendingMemberNamesChanged = true;
            changed = true;
        }
        final String newRole = role != null ? role : "member";
        final String prevRole = memberRoles.put(uid, newRole);
        if (role != null && uid.equals(currentUid)) applySelfRole(role);   // v1136: replaces the separate role listener
        // v1339: roles no longer show in bubbles -> a role change only marks the persisted snapshot dirty
        // (no name-row rebind, no flush scheduling).
        if (!newRole.equals(prevRole)) memberSnapDirty = true;
        // Profile (photo + missing name) checked once per uid per screen, not on every callback.
        if (profileCheckedUids.add(uid)) resolveMemberProfileIfNeeded(uid, nameMissing);
        if (changed) scheduleMembersFlush();
    }

    private final Runnable membersFlushRunnable = this::flushMemberChanges;

    private void scheduleMembersFlush() {
        if (membersFlushQueued) return;
        membersFlushQueued = true;
        profileFlushHandler.post(membersFlushRunnable);
    }

    /** v1129: everything the old per-snapshot callback did after its loop — once per burst. */
    private void flushMemberChanges() {
        membersFlushQueued = false;
        if (isDestroyed()) { pendingMemberLabelUids.clear(); return; }
        final boolean namesChanged = pendingMemberNamesChanged;
        final boolean pruned = pendingMemberPruned;
        pendingMemberNamesChanged = false;
        pendingMemberPruned = false;
        if (!pendingMemberLabelUids.isEmpty()) {
            final HashSet<String> changed = new HashSet<>(pendingMemberLabelUids);
            pendingMemberLabelUids.clear();
            if (namesChanged) {
                final ArrayList<String> names = new ArrayList<>(changed.size());
                for (String uid : changed) { final String n = memberNames.get(uid); if (n != null) names.add(n); }
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.precomputeGroupSenderNames(names);
            }
            if (pagingAdapter != null) pagingAdapter.onMemberLabelsChanged(changed);
            memberSnapDirty = true;
        }
        if (namesChanged || pruned) memberSnapDirty = true;
        final int newTotal = memberNames.size();
        if (newTotal != totalMembers) { totalMembers = newTotal; refreshSubtitle(); }
        // Keep @mention suggestion list in sync with live membership — only on a real change.
        if ((namesChanged || pruned) && groupMentionController != null)
            groupMentionController.updateMembers(memberNames, memberPhotos);
    }

    /**
     * PERF FIX: split out of the old setupRealtimeHeader() and deferred
     * (see onCreate()'s 600ms block). This is the expensive half — a
     * membersRef listener whose very first callback used to fan out into
     * an individual presence ValueEventListener PER GROUP MEMBER
     * (subscribePresence()), all fired synchronously during onCreate().
     * For a large group that's dozens of simultaneous Firebase reads
     * racing the message list's own load. Delaying this ~600ms costs
     * nothing the user notices (member list / online dots aren't visible
     * in the first moment anyway) and lets the message list win the race
     * for network+IO on open.
     */
    private void setupGroupMembersAndPresence() {
        // v1127: listeners now refresh the subtitle only on a real diff (restored member count, per-child
        // presence), so paint it once here from the restored state.
        subtitleDirty = true;
        refreshSubtitle();
        membersRef = FirebaseUtils.getGroupMembersRef(groupId);

        // v1129: ChildEventListener — a single member's change (rename / promote / join / leave) delivers ONLY that
        // child, instead of re-downloading + walking the whole members node. The initial burst (one onChildAdded
        // per member) and any later bursts are coalesced into ONE flushMemberChanges() on the next main-loop turn.
        membersListener = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot c, @Nullable String prev) { applyMemberChild(c); }
            @Override public void onChildChanged(@NonNull DataSnapshot c, @Nullable String prev) { applyMemberChild(c); }
            @Override public void onChildRemoved(@NonNull DataSnapshot c) {
                final String uid = c.getKey();
                if (uid == null) return;
                // GROUP TICK FIX v62: members who left are pruned (memberNames feeds markRead()'s `others` set,
                // mentions and Message Info).
                final boolean had = memberNames.remove(uid) != null;
                if (had) invalidateMembersSnapshot();
                memberRoles.remove(uid);
                profileCheckedUids.remove(uid);
                if (had) { pendingMemberPruned = true; pendingMemberLabelUids.add(uid); scheduleMembersFlush(); }
            }
            @Override public void onChildMoved(@NonNull DataSnapshot c, @Nullable String prev) {}
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        membersRef.addChildEventListener(membersListener);
        // Restored-snapshot members who left while this screen was closed never get an onChildRemoved. One
        // value read on the SAME ref is served from the listener's already-synced data (no second download) and
        // fires after the initial child events. v1130: only attached when a snapshot was restored (nothing else
        // can be stale), and the key walk is skipped when the counts match: every server child was already
        // added, so memberNames is a superset — equal size means equal sets.
        if (membersRestoredFromSnap) {
            membersRef.addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    if (isFinishing() || isDestroyed()) return;
                    if (!snap.exists() || snap.getChildrenCount() == memberNames.size()) return;
                    final Set<String> latest = membersLatestScratch;
                    latest.clear();
                    for (DataSnapshot c : snap.getChildren()) {
                        final String uid = c.getKey();
                        if (uid != null) latest.add(uid);
                    }
                    final int before = memberNames.size();
                    memberNames.keySet().retainAll(latest);
                    invalidateMembersSnapshot();
                    memberRoles.keySet().retainAll(latest);
                    profileCheckedUids.retainAll(latest);
                    if (memberNames.size() != before) { pendingMemberPruned = true; scheduleMembersFlush(); }
                    latest.clear();   // scratch must not keep uid strings alive
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {}
            });
        }

        // Single presence listener for the WHOLE group (see class field doc
        // + mirrorUserPresence() in functions/index.js). One snapshot here
        // contains every member's online/lastSeen/photoUrl — replaces what
        // used to be one live Firebase listener PER MEMBER.
        memberPresenceRef = FirebaseUtils.getGroupPresenceRef(groupId);   // v1143: groupPresence/{gid} (was groups/{gid}/memberPresence)
        // v1127: ChildEventListener — a member's lastSeen tick delivers ONLY that member (was: the whole
        // memberPresence snapshot, N children x getValue() + boxing, on every tick of any member). The initial
        // load arrives as N onChildAdded calls in one burst; flushPresence() coalesces them into one subtitle
        // refresh + one batched avatar update per frame.
        memberPresenceListener = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot c, @Nullable String prev) { onPresenceChild(c); }
            @Override public void onChildChanged(@NonNull DataSnapshot c, @Nullable String prev) { onPresenceChild(c); }
            @Override public void onChildRemoved(@NonNull DataSnapshot c) {
                final String uid = c.getKey();
                if (uid != null && memberLastSeen.remove(uid) != null) { subtitleDirty = true; schedulePresenceFlush(); }
            }
            @Override public void onChildMoved(@NonNull DataSnapshot c, @Nullable String prev) {}
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        memberPresenceRef.addChildEventListener(memberPresenceListener);
    }

    // ── v1127: per-child presence + one flush per frame ──────────────────
    private final java.util.LinkedHashSet<String> pendingPresencePhotoUids = new java.util.LinkedHashSet<>();
    private boolean presenceFlushQueued;
    private final Runnable presenceFlushRunnable = this::flushPresence;

    private void onPresenceChild(@NonNull DataSnapshot c) {
        final String uid = c.getKey();
        if (uid == null || uid.equals(currentUid)) return;
        final Object lsRaw = c.child("lastSeen").getValue();
        final long newLs = lsRaw instanceof Number ? ((Number) lsRaw).longValue() : 0L;
        final Long oldLs = memberLastSeen.get(uid);
        if (oldLs == null || oldLs != newLs) {
            memberLastSeen.put(uid, newLs);
            subtitleDirty = true;   // only a real lastSeen change invalidates the count
        }
        final String photo = c.child("photoUrl").getValue(String.class);
        if (!cdnWarmed && photo != null && !photo.isEmpty()) {   // v1120: open the CDN connection early
            cdnWarmed = true;
            com.callx.app.cache.AvatarHttpCache.warmConnection(getApplicationContext(), photo);
        }
        if (photo != null && putMemberPhoto(uid, photo)) pendingPresencePhotoUids.add(uid);
        if (subtitleDirty || !pendingPresencePhotoUids.isEmpty()) schedulePresenceFlush();
    }

    private void schedulePresenceFlush() {
        if (presenceFlushQueued) return;
        presenceFlushQueued = true;
        profileFlushHandler.post(presenceFlushRunnable);
    }

    private void flushPresence() {
        presenceFlushQueued = false;
        if (isDestroyed()) { pendingPresencePhotoUids.clear(); return; }
        if (subtitleDirty) refreshSubtitle();
        if (pendingPresencePhotoUids.isEmpty()) return;
        final java.util.ArrayList<String> changed = new java.util.ArrayList<>(pendingPresencePhotoUids);
        pendingPresencePhotoUids.clear();
        if (groupMentionController != null) groupMentionController.updateMembers(memberNames, memberPhotos);
        // Warm the changed members' avatars before the rows rebind (LOW; L2 hits skipped).
        final java.util.ArrayList<String> urls = new java.util.ArrayList<>(changed.size());
        for (String uid : changed) { final String u = memberPhotos.get(uid); if (u != null && !u.isEmpty()) urls.add(u); }
        if (!urls.isEmpty()) com.callx.app.cache.ChatAvatarBinder.prefetchBatch(getApplicationContext(), urls);
        if (pagingAdapter != null) pagingAdapter.onMemberPhotosChanged(changed);
    }

    /**
     * WHATSAPP-LEVEL FIX: resolves a member's avatar straight from
     * users/{uid}/photoUrl (falling back to thumbUrl) the first time we
     * see that uid, instead of waiting indefinitely for memberPresence to
     * populate it. Single-value read per uid (not a live listener) to
     * keep this cheap — memberPresenceListener above still refreshes the
     * value afterwards if/when that member's presence syncs.
     */
    /**
     * WHATSAPP-LEVEL FIX (follow-up): originally resolved photo only —
     * Kamala reported the real NAME is also missing in Message Info for
     * members whose groups/{id}/members/{uid} node predates the
     * NewGroupActivity fix (a plain `true` boolean, no name/role/addedAt —
     * see bug #1) or otherwise never got a name written. c.child("name")
     * on such a node returns null, so memberNames fell back to the literal
     * string "Member" and Message Info's readBy/deliveredOnly/pending rows
     * showed that instead of the person's actual name. Now resolves BOTH
     * name and photo straight from users/{uid} (the authoritative profile)
     * the first time we see a uid whose group-node name is missing —
     * independent of whatever shape that group's stored member data is in.
     */
    private void resolveMemberProfileIfNeeded(String uid, boolean nameMissing) {
        if (uid == null || uid.equals(currentUid)) return;
        // v1125: process-wide + persisted profile cache first. A fresh entry needs NO users/{uid} read at all (this used
        // to be one read per member on EVERY open — the per-instance set below only deduped within one screen). A stale
        // entry is applied right away and refreshed once in the background.
        final GroupMemberProfiles.P cached = GroupMemberProfiles.get(uid);
        if (cached != null) {
            applyResolvedProfile(uid, cached.photo != null && !cached.photo.isEmpty() ? cached.photo : cached.thumb,
                    cached.name, nameMissing);
            if (GroupMemberProfiles.isFresh(cached)) { photoResolvedUids.add(uid); return; }
        }
        if (!photoResolvedUids.add(uid)) return; // already fetched once on this screen
        final android.content.Context app = getApplicationContext();
        FirebaseUtils.getUserRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot userSnap) {
                if (isDestroyed()) return;
                final String photoUrl = userSnap.child("photoUrl").getValue(String.class);
                final String thumbUrl = userSnap.child("thumbUrl").getValue(String.class);
                final String name = userSnap.child("name").getValue(String.class);
                final Long ver = userSnap.child("avatarVersion").getValue(Long.class);
                if (userSnap.exists()) {
                    GroupMemberProfiles.put(app, uid, new GroupMemberProfiles.P(photoUrl, thumbUrl,
                            ver != null ? ver : 0L, name));
                }
                applyResolvedProfile(uid, photoUrl != null ? photoUrl : thumbUrl, name, nameMissing);
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        });
    }

    // v1125: resolved profiles (cached OR freshly read) are applied here and flushed ONCE per ~2 frames. On open the
    // profiles of the whole group arrive together; each one used to rebuild the mention list, re-set the paging
    // adapter's map and bump the seen-by / photo epochs separately (N x). Now one updateMembers + one batched
    // onMemberPhotosChanged (which itself coalesces the row scan).
    private final java.util.LinkedHashSet<String> pendingProfilePhotoUids = new java.util.LinkedHashSet<>();
    private boolean profileFlushQueued;
    private final android.os.Handler profileFlushHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable profileFlushRunnable = () -> {
        profileFlushQueued = false;
        if (isDestroyed()) return;
        if (groupMentionController != null) groupMentionController.updateMembers(memberNames, memberPhotos);
        if (pagingAdapter != null) {
            pagingAdapter.setMemberPhotos(memberPhotos);
            if (!pendingProfilePhotoUids.isEmpty()) {
                final java.util.ArrayList<String> changed = new java.util.ArrayList<>(pendingProfilePhotoUids);
                pendingProfilePhotoUids.clear();
                pagingAdapter.onMemberPhotosChanged(changed);
            }
        } else {
            pendingProfilePhotoUids.clear();
        }
    };

    private void applyResolvedProfile(String uid, @Nullable String photo, @Nullable String name, boolean nameMissing) {
        // v1127: "changed" means changed — a cached profile with the same photo/name no longer schedules a
        // flush (updateMembers O(N) signature + setMemberPhotos) on every open.
        boolean changed = false;
        if (photo != null && !photo.isEmpty() && putMemberPhoto(uid, photo)) {
            pendingProfilePhotoUids.add(uid);
            changed = true;
        }
        if (nameMissing && name != null && !name.isEmpty() && !name.equals(memberNames.get(uid))) {
            memberNames.put(uid, name);
            invalidateMembersSnapshot();
            memberSnapDirty = true;
            changed = true;
            // v1129: the bubble name row reads the live name -> refresh that member's visible rows (batched).
            pendingMemberLabelUids.add(uid);
            pendingMemberNamesChanged = true;
            scheduleMembersFlush();
        }
        if (changed && !profileFlushQueued) {
            profileFlushQueued = true;
            profileFlushHandler.postDelayed(profileFlushRunnable, 32L);
        }
    }

    /**
     * Stores a member's photo URL in the live memberPhotos map and reports
     * whether the stored value ACTUALLY changed — a first non-empty value
     * for that uid, or a different URL than before. The presence listener
     * re-delivers every member's (unchanged) photoUrl on every lastSeen
     * tick; without this diff each tick would fire an avatar refresh.
     */
    private boolean putMemberPhoto(String uid, String photo) {
        String prev = memberPhotos.put(uid, photo);
        final boolean changed = prev == null ? (photo != null && !photo.isEmpty()) : !prev.equals(photo);
        if (changed) memberPhotosPersistDirty = true;   // v1127: drives the dirty-only persist in runPauseWork
        return changed;
    }

    // ─────────────────────────────────────────────────────────────────────
    // BACK PRESS — close search / mention before finishing
    // ─────────────────────────────────────────────────────────────────────

    private void setupGroupBackPressHandler() {
        getOnBackPressedDispatcher().addCallback(this,
                new androidx.activity.OnBackPressedCallback(true) {
                    @Override public void handleOnBackPressed() {
                        // 1. Close search if open
                        if (searchController != null && searchController.isOpen()) {
                            searchController.closeSearch();
                            return;
                        }
                        // 2. Dismiss @mention dropdown if visible
                        if (groupMentionController != null && groupMentionController.isShowing()) {
                            groupMentionController.dismissSuggestions();
                            return;
                        }
                        // 3. Normal back
                        setEnabled(false);
                        getOnBackPressedDispatcher().onBackPressed();
                    }
                });
    }

    // ── "Watching banner" (overlapping avatars for in-chat-screen members) ──

    private void setupGroupWatching() {
        watchingController = new GroupWatchingController(this);
        watchingController.init();
        starredController = new GroupStarredController(this);
    }

    @Override public Activity getActivity() { return this; }
    @Override public ActivityChatBinding getBinding() { return binding; }
    @Override public String getGroupId() { return groupId; }
    @Override public String getCurrentUid() { return currentUid; }

    // ── GroupStarredController.Delegate (getActivity/getGroupId above
    //    already satisfy two of its five methods) ────────────────────────
    @Override public AppDatabase getDb() { return db; }
    @Override public Executor getIoExecutor() { return ioExecutor; }
    @Override public DatabaseReference getGroupMessagesRef() { return groupMessagesRef; }
    // ─────────────────────────────────────────────────────────────────────
    // SCROLL TO MESSAGE BY ID — shared by reply "jump to original" and the
    // watching-banner "jump to their position" feature. If the message
    // isn't currently loaded in the paging adapter's window, falls back to
    // a Room lookup (same approach as ChatActivity's 1:1 equivalent) to
    // compute an approximate position and scroll there.
    // ─────────────────────────────────────────────────────────────────────

    private void scrollToMessageId(String messageId) {
        scrollToMessageId(messageId, 0);
    }

    private void scrollToMessageId(String messageId, int attempt) {
        if (messageId == null || messageId.isEmpty()) return;
        int count = pagingAdapter.getItemCount();
        for (int i = 0; i < count; i++) {
            com.callx.app.models.Message m = pagingAdapter.peek(i);
            if (m != null && (messageId.equals(m.id) || messageId.equals(m.messageId))) {
                com.callx.app.chat.ui.MessageHighlightAnimator.scrollAndHighlight(
                    binding.rvMessages, i, null);
                MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
                return;
            }
        }
        // Some peek() slots returned null — paging hasn't loaded that page yet.
        // Retry up to 3 times with increasing delay before falling back to DB approximation.
        if (attempt < 3) {
            binding.rvMessages.postDelayed(() -> scrollToMessageId(messageId, attempt + 1),
                    200L * (attempt + 1));
            return;
        }
        // Keyset jump: use the target's compound cursor directly. This
        // avoids both the old rank lookup and the OFFSET scan that followed
        // it, while MessageKeysetPagingSource centers the first page around
        // the exact message (including same-timestamp siblings).
        final String gId = groupId;
        ioExecutor.execute(() -> {
            if (db == null || gId == null) {
                runOnUiThread(() -> android.widget.Toast.makeText(GroupChatActivity.this,
                        "Message not in view — scroll up to find it", android.widget.Toast.LENGTH_SHORT).show());
                return;
            }
            MessageEntity target = db.messageDao().getMessageById(messageId);
            if (target == null || target.timestamp == null || target.id == null) {
                runOnUiThread(() -> android.widget.Toast.makeText(GroupChatActivity.this,
                        "Original message not found", android.widget.Toast.LENGTH_SHORT).show());
                return;
            }
            final MessageCursor targetCursor = new MessageCursor(
                    target.timestamp, target.id);
            runOnUiThread(() -> {
                MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
                attachPagerWithKey(targetCursor);
                final kotlin.jvm.functions.Function0<kotlin.Unit>[] listenerHolder =
                        new kotlin.jvm.functions.Function0[1];
                listenerHolder[0] = () -> {
                    pagingAdapter.removeOnPagesUpdatedListener(listenerHolder[0]);
                    int pos = pagingAdapter.positionOfMessage(messageId);   // PERF: indexed, no peek() scan
                    if (pos >= 0) {
                        final int fpos = pos;
                        binding.rvMessages.post(() -> {
                            com.callx.app.chat.ui.MessageHighlightAnimator.scrollAndHighlight(
                    binding.rvMessages, fpos, null);
                MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
                            com.callx.app.chat.ui.MessageHighlightAnimator.flashWhenLaidOut(
                                    binding.rvMessages, fpos);
                        });
                    } else {
                        android.widget.Toast.makeText(GroupChatActivity.this,
                                "Original message not found", android.widget.Toast.LENGTH_SHORT).show();
                    }
                    return kotlin.Unit.INSTANCE;
                };
                pagingAdapter.addOnPagesUpdatedListener(listenerHolder[0]);
            });
        });
    }

    // ─────────────────────────────────────────────────────────────────────
    // WHATSAPP-STYLE SCROLL STATE MANAGEMENT
    // ─────────────────────────────────────────────────────────────────────

    private static final java.util.concurrent.atomic.AtomicBoolean LEGACY_SCROLL_PREFS_DELETED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * v1405: "pos_/off_/lastTs_" in group_scroll_prefs_v2 had no reader anywhere (open path does zero programmatic
     * scrolls and the group chat has no unread-boundary feature), yet every pause rewrote the whole prefs file.
     * Writes are gone; the stale file is deleted once, off the main thread.
     */
    private void saveScrollState() {
        if (!LEGACY_SCROLL_PREFS_DELETED.compareAndSet(false, true)) return;
        final android.content.Context app = getApplicationContext();
        com.callx.app.utils.ChatIoExecutor.execute(() -> {
            // ContextCompat has no deleteSharedPreferences(); Context's own method is API 24+, minSdk is 23.
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                app.deleteSharedPreferences(SCROLL_PREFS);
            } else {
                app.getSharedPreferences(SCROLL_PREFS, android.content.Context.MODE_PRIVATE).edit().clear().apply();
                new java.io.File(app.getApplicationInfo().dataDir, "shared_prefs/" + SCROLL_PREFS + ".xml").delete();
            }
        });
    }

    private void restoreScrollOrGoToUnread() {
        // Chat-open scroll behaviour: ZERO programmatic scroll calls — see
        // ChatActivity's restoreScrollOrGoToUnread() comment for full
        // reasoning. stackFromEnd(true) alone anchors the bottom message
        // on first layout; we only reset indicator/state here.
        if (pagingAdapter == null || binding == null) return;
        if (pagingAdapter.getItemCount() == 0) return;
        pendingNewMsgCount = 0;
        hideNewMessagesIndicator();
        isUserAtBottom = true;
    }

    private void updateNewMessagesIndicator(int count) {
        if (binding.tvNewMessagesIndicator == null) return;
        String text = count == 1 ? "↓ 1 new message" : "↓ " + count + " new messages";
        binding.tvNewMessagesIndicator.setText(text);
        MessageHighlightAnimator.showIndicator(binding.tvNewMessagesIndicator);
        MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
    }

    private void hideNewMessagesIndicator() {
        MessageHighlightAnimator.hideIndicator(binding.tvNewMessagesIndicator);
    }

    /** GroupWatchingController.Delegate — "jump to their position" entry point. */
    @Override public void navigateToMessage(String messageId) { scrollToMessageId(messageId); }

    @Override public Map<String, String> getMemberNames() { return memberNames; }
    @Override public Map<String, String> getMemberPhotos() { return memberPhotos; }
    @Override public MessagePagingAdapter getPagingAdapter() { return pagingAdapter; }



    private void setMyTyping(boolean typing) {
        // v1116: onCreate finish()es early when groupId is null (bad launcher extras / logged out),
        // and onDestroy/onPause still run → child(null) NPE crash. Nothing to publish in that case.
        if (groupId == null || currentUid == null) return;
        DatabaseReference replyRef = FirebaseUtils.getChatTypingReplyRef(groupId).child(currentUid);
        if (typing == amTyping) {
            // Typing state itself unchanged — still re-publish the reply
            // target in case the user switched which message they're
            // replying to without toggling typing off in between.
            publishMyTypingReplyTarget(replyRef);
            return;
        }
        amTyping = typing;
        DatabaseReference me = FirebaseUtils.getGroupTypingRef(groupId).child(currentUid);
        if (typing) {
            me.setValue(currentName != null ? currentName : "Someone");
            me.onDisconnect().removeValue();
            publishMyTypingReplyTarget(replyRef);
        } else {
            me.removeValue();
            lastWrittenReplyTargetId = null;
            replyRef.removeValue();
            replyRef.onDisconnect().cancel();
        }
    }

    /** uid of whatever message id we last actually wrote to
     *  chatTypingReply/{groupId}/{currentUid}, so unchanged values (e.g.
     *  still typing, reply bar unchanged) skip the Firebase round trip. */
    private String lastWrittenReplyTargetId = null;

    private void publishMyTypingReplyTarget(DatabaseReference replyRef) {
        String targetId = replyingTo != null
                ? (replyingTo.messageId != null ? replyingTo.messageId : replyingTo.id)
                : null;
        if (targetId == null ? lastWrittenReplyTargetId == null : targetId.equals(lastWrittenReplyTargetId)) {
            return;
        }
        lastWrittenReplyTargetId = targetId;
        if (targetId == null) {
            replyRef.removeValue();
            replyRef.onDisconnect().cancel();
        } else {
            replyRef.setValue(targetId);
            replyRef.onDisconnect().removeValue();
        }
    }

    // v1062 PERF: dedupe on the two ints (online,total) — the String is built ONLY when one of them changed.
    // (v1061 built the String on every presence tick and compared afterwards.)
    private int lastSubOnline = -1, lastSubTotal = -1;
    // v1062 PERF: the O(members) online-count loop only re-runs when (a) a member's lastSeen value really changed
    // (subtitleDirty, set by the presence listener) or (b) an online member's window expired (onlineValidUntil).
    // Photo-only snapshots and the 30 s subtitleTick no longer walk the whole member map.
    private boolean subtitleDirty = true;
    private long onlineValidUntil = 0L;
    private int cachedOnline = 0;

    private void refreshSubtitle() {
        if (binding == null || binding.chatHeaderText == null) return;
        // Typing no longer shown in the subtitle — see ll_typing_strip
        // (floating bottom-left pill, driven by refreshTypingStrip()).
        long now = System.currentTimeMillis();
        if (subtitleDirty || now >= onlineValidUntil) {
            int cnt = 0;
            long expiry = Long.MAX_VALUE;   // earliest moment a currently-online member drops out of the window
            for (Long ls : memberLastSeen.values()) {
                if (ls != null && (now - ls) < com.callx.app.utils.Constants.ONLINE_WINDOW_MS) {
                    cnt++;
                    final long exp = ls + com.callx.app.utils.Constants.ONLINE_WINDOW_MS;
                    if (exp < expiry) expiry = exp;
                }
            }
            cachedOnline = cnt;
            onlineValidUntil = expiry;
            subtitleDirty = false;
        }
        int online = cachedOnline;
        int total = totalMembers > 0 ? totalMembers : (memberLastSeen.size() + 1);
        if (online == lastSubOnline && total == lastSubTotal) return;   // nothing changed -> no String, no setText
        lastSubOnline = online;
        lastSubTotal = total;
        String sub = total + (total == 1 ? " member" : " members");
        if (online > 0) sub = online + " online, " + sub;
        binding.chatHeaderText.setStatus(sub);   // v1062: invalidate-only (fixed-height canvas header)
    }

    // ── Typing strip (floating bottom-left, avatar + name + animated dots) ──
    // Mirrors ChatPresenceController's 1:1 typing strip, but aggregates
    // potentially multiple simultaneous typers from typingNames (uid -> name,
    // populated by the existing typingListener in setupTypingHeader()).


    /** Mirrors ChatPresenceController's same-named flag — true while this
     *  screen is paused/backgrounded, so the dots loop stays stopped even
     *  if typingNames is non-empty. */
    private boolean screenPaused = false;

    /** Call from onPause(). Stops the dots loop only — the strip itself
     *  stays as-is (visible/hidden), and the underlying typingListener
     *  keeps tracking typingNames in the background exactly like before. */
    private void onTypingStripScreenPaused() {
        screenPaused = true;
        if (binding.llTypingStrip != null) binding.llTypingStrip.stopDots();
    }

    /** Call from onResume(). Restarts the dots loop if someone is (still)
     *  typing — covers backgrounding the app mid-typing-burst. */
    private void onTypingStripScreenResumed() {
        screenPaused = false;
        if (!typingNames.isEmpty() && binding.llTypingStrip != null
                && binding.llTypingStrip.getVisibility() == View.VISIBLE) {
            binding.llTypingStrip.startDots();
        }
    }

    private void refreshTypingStrip() {
        if (binding.llTypingStrip == null) return;
        if (typingNames.isEmpty()) {
            hideTypingStrip();
            return;
        }

        int n = typingNames.size();
        java.util.Iterator<Map.Entry<String, String>> it = typingNames.entrySet().iterator();
        Map.Entry<String, String> first = it.next();
        String label;
        if (n == 1) {
            label = first.getValue() + " typing";
        } else if (n == 2) {
            Map.Entry<String, String> second = it.next();
            label = first.getValue() + ", " + second.getValue() + " typing";
        } else {
            label = first.getValue() + " +" + (n - 1) + " typing";
        }
        binding.llTypingStrip.setName(label);
        binding.llTypingStrip.setAvatarUrl(memberPhotos.get(first.getKey()));

        // Don't start the bounce loop while backgrounded — onTypingStripScreenResumed()
        // will pick it back up once we're visible again.
        if (!screenPaused) binding.llTypingStrip.startDots();

        if (binding.llTypingStrip.getVisibility() == View.VISIBLE) {
            // Already showing — still make sure the watching banner reflects
            // current priority.
            com.callx.app.chat.ui.BannerPriorityCoordinator.onTypingStripShown(
                    binding.llWatchingBanner, binding.llTypingStrip);
            return;
        }

        binding.llTypingStrip.setAlpha(1f);
        binding.llTypingStrip.setScaleX(1f);
        binding.llTypingStrip.setScaleY(1f);
        binding.llTypingStrip.setVisibility(View.VISIBLE);
        com.callx.app.chat.ui.BannerPriorityCoordinator.onTypingStripShown(
                binding.llWatchingBanner, binding.llTypingStrip);
    }

    private void hideTypingStrip() {
        if (binding.llTypingStrip == null) return;
        if (binding.llTypingStrip.getVisibility() != View.VISIBLE) return;

        binding.llTypingStrip.stopDots();
        binding.llTypingStrip.setVisibility(View.GONE);
        binding.llTypingStrip.setAlpha(1f);
        binding.llTypingStrip.setScaleX(1f);
        binding.llTypingStrip.setScaleY(1f);
        com.callx.app.chat.ui.BannerPriorityCoordinator.onTypingStripHidden(
                binding.llWatchingBanner);
    }

    // ─────────────────────────────────────────────────────────────────────
    // ADMIN CONTROLS (Feature 9)
    // ─────────────────────────────────────────────────────────────────────

    /**
     * v1136: no persistent listener any more (the old anonymous addValueEventListener was never removed, so every
     * open of a group left one more live listener behind). Live role changes of the current user arrive through
     * membersListener -> applyMemberChild() -> applySelfRole(); this one-shot read (served from the members
     * listener's synced data) only covers "no members child delivered yet / not in the list".
     */
    private void checkAdminStatus() {
        FirebaseUtils.getGroupMembersRef(groupId).child(currentUid).child("role")
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(@NonNull DataSnapshot s) {
                        if (isFinishing() || isDestroyed() || adminStatusResolved) return;
                        applySelfRole(s.getValue(String.class));
                    }
                    @Override public void onCancelled(@NonNull DatabaseError e) {}
                });
    }

    /** Current user's role (from membersListener or the one-shot read). Refreshes menu/input lock only on change. */
    private void applySelfRole(@Nullable String role) {
        final boolean admin = "admin".equals(role);
        final boolean first = !adminStatusResolved;
        adminStatusResolved = true;
        if (!first && admin == isAdmin) return;
        isAdmin = admin;
        invalidateOptionsMenu();
        updateInputLockState();
    }

    private void showAdminPanel() {
        List<String> display = new ArrayList<>(), uids = new ArrayList<>();
        for (Map.Entry<String, String> e : memberNames.entrySet()) {
            if (e.getKey().equals(currentUid)) continue;
            uids.add(e.getKey());
            String role = memberRoles.get(e.getKey());
            display.add(e.getValue() + ("admin".equals(role) ? "  👑" : ""));
        }
        if (display.isEmpty()) {
            Toast.makeText(this, "No other members", Toast.LENGTH_SHORT).show(); return;
        }
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Group Members")
                .setItems(display.toArray(new String[0]),
                        (d, i) -> showMemberOptions(uids.get(i)))
        .create());
    }

    private void showMemberOptions(String uid) {
        String name   = memberNames.getOrDefault(uid, "Member");
        boolean isAdm = "admin".equals(memberRoles.getOrDefault(uid, "member"));
        String[] opts = { "Remove from group", isAdm ? "Revoke admin" : "Make admin" };
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(opts, (d, which) -> {
                    if (which == 0) confirmRemoveMember(uid, name);
                    else            toggleMemberAdmin(uid, name, isAdm);
                }).create());
    }

    private void confirmRemoveMember(String uid, String name) {
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                "group_remove_member", com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Remove " + name + "?", null,
                "Remove", () -> {
                    FirebaseUtils.getGroupMembersRef(groupId).child(uid).removeValue();
                    FirebaseUtils.db().getReference("users")
                            .child(uid).child("groups").child(groupId).removeValue();
                },
                null, null,
                "Cancel");
    }

    private void toggleMemberAdmin(String uid, String name, boolean wasAdmin) {
        String newRole = wasAdmin ? "member" : "admin";
        FirebaseUtils.getGroupMembersRef(groupId).child(uid).child("role").setValue(newRole);
        memberRoles.put(uid, newRole);
        // v1339: role isn't drawn in bubbles any more -> no visible-row refresh; just persist on next pause.
        memberSnapDirty = true;
        Toast.makeText(this, name + (wasAdmin ? ": admin revoked" : ": now admin 👑"),
                Toast.LENGTH_SHORT).show();
    }

    private boolean canEditGroupInfo() { return isAdmin || editInfoAllMembers; }

    private void renameGroup() {
        EditText et = new EditText(this);
        et.setText(groupName);
        et.setSelection(et.getText().length());
        int p = dp(16); et.setPadding(p, p, p, p);
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Rename Group")
                .setView(et)
                .setPositiveButton("Save", (d, w) -> {
                    String newName = et.getText().toString().trim();
                    if (newName.isEmpty() || newName.equals(groupName)) return;
                    groupName = newName;
                    FirebaseUtils.getGroupsRef().child(groupId).child("name").setValue(newName);
                    String who = currentName != null && !currentName.isEmpty() ? currentName : "Someone";
                    com.google.firebase.database.DatabaseReference sysRef = groupMessagesRef.push();
                    Map<String, Object> sys = new java.util.HashMap<>();
                    sys.put("id", sysRef.getKey());
                    sys.put("senderId", "system");
                    sys.put("senderName", "System");
                    sys.put("text", who + " changed the group name to \"" + newName + "\"");
                    sys.put("type", "system");
                    sys.put("timestamp", System.currentTimeMillis());
                    sysRef.setValue(sys);
                    if (getSupportActionBar() != null) getSupportActionBar().setTitle(newName);
                })
                .setNegativeButton("Cancel", null).create(),
                com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT);
    }

    // ─────────────────────────────────────────────────────────────────────
    // INVITE LINK (Feature 10)
    // ─────────────────────────────────────────────────────────────────────

    private void shareInviteLink() {
        String link = com.callx.app.utils.Constants.DEEP_LINK_BASE_URL + "/join/" + groupId;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TEXT, "Join my group on CallX: " + link);
        startActivity(Intent.createChooser(i, "Share invite link"));
    }

    // ─────────────────────────────────────────────────────────────────────
    // MEDIA
    // ─────────────────────────────────────────────────────────────────────

    private void setupPickers() {
        wallpaperPicker = registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> {
                    if (uri == null) return;
                    try {
                        getContentResolver().takePersistableUriPermission(
                            uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException ignored) {}
                    // v1072: shared preview screen (crop + bubble colours + scope + Apply)
                    startActivity(com.callx.app.chat.bubblecolor.BubblePreviewActivity
                            .wallpaperImageIntent(this, uri, groupId));
                });
        imagePicker = registerForActivityResult(new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) uploadAndSend(uri, "image", "image", null); });
        stickerPicker = registerForActivityResult(new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) sendStickerMessage(uri); });
        gifPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK
                            || result.getData() == null) return;
                    String url = result.getData().getStringExtra("gif_url");
                    boolean isVideo = result.getData().getBooleanExtra("gif_is_video", false);
                    if (url != null && !url.isEmpty()) sendTenorGif(url, isVideo);
                });
        videoPicker = registerForActivityResult(new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) uploadAndSend(uri, "video", "video", null); });
        audioPicker = registerForActivityResult(new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) uploadAndSend(uri, "audio", "raw", null); });
        pdfToolsLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                r -> {
                    if (r.getResultCode() != RESULT_OK || r.getData() == null) return;
                    java.util.ArrayList<Uri> l = r.getData().getParcelableArrayListExtra(com.callx.app.pdf.PdfUtils.EXTRA_URIS);
                    if (l == null) return;
                    for (Uri u : l) uploadAndSend(u, "file", "raw", com.callx.app.pdf.PdfUtils.name(this, u));
                });
        filePicker  = registerForActivityResult(new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null)
                    uploadAndSend(uri, "file", "raw", FileUtils.fileName(this, uri)); });
        // "More apps" row in the Recents ▾ dropdown — see the matching comment
        // in ChatMediaController for why this can't just reuse filePicker's
        // plain GetContent() contract: on devices with a default handler set
        // for ACTION_GET_CONTENT, GetContent() skips straight to that default
        // (usually the system Files app's own browse UI) instead of showing
        // the app-picker dialog. Wrapping in Intent.createChooser() forces
        // that picker every time.
        moreAppsChooser = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) return;
                    Uri uri = result.getData().getData();
                    if (uri == null) return;
                    uploadAndSend(uri, "file", "raw", FileUtils.fileName(this, uri));
                });
        // Result of the full-screen editor opened from the attach sheet's
        // "Edit" action — see onMediaEdit below and ChatMediaController's
        // matching launcher for the 1-1 chat equivalent.
        mediaEditLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
                    java.util.ArrayList<String> uriStrings = result.getData().getStringArrayListExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.RESULT_URIS);
                    if (uriStrings == null || uriStrings.isEmpty()) return;
                    java.util.List<Uri> uris = new java.util.ArrayList<>();
                    for (String s : uriStrings) uris.add(Uri.parse(s));
                    String caption = result.getData().getStringExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.RESULT_CAPTION);
                    boolean isHD = result.getData().getBooleanExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.RESULT_HD, false);

                    // Feature: Voice Caption on Photo — group chat mirror of
                    // ChatMediaController's 1:1 handling of the same result
                    // extras (see that class's mediaEditLauncher). Only
                    // wired for the single-image case, same restriction as
                    // 1:1 — MediaEditActivity itself hides the mic button
                    // for a multi-photo send.
                    String voiceUriStr = result.getData().getStringExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.RESULT_VOICE_URI);
                    long voiceDurationMs = result.getData().getLongExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.RESULT_VOICE_DURATION, 0);
                    if (voiceUriStr != null && !voiceUriStr.isEmpty() && uris.size() == 1) {
                        Uri voiceUri = Uri.parse(voiceUriStr);
                        String finalCaption = caption == null || caption.isEmpty() ? null : caption;
                        uploadGroupImageWithVoice(uris.get(0), finalCaption, voiceUri, voiceDurationMs);
                        return;
                    }

                    uploadSequentially(uris, null, caption == null || caption.isEmpty() ? null : caption,
                            0, new java.util.ArrayList<>(), isHD);
                });

        multiMediaPicker = registerForActivityResult(
                new androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(MAX_MULTI_PICK),
                uris -> {
                    if (uris == null || uris.isEmpty()) return;
                    for (Uri u : uris) {
                        try {
                            getContentResolver().takePersistableUriPermission(
                                    u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (SecurityException ignored) {}
                    }
                    if (uris.size() == 1) {
                        final Uri only = uris.get(0);
                        // v1344: getType off the main thread
                        ioExecutor.execute(() -> {
                            final String mt = getContentResolver().getType(only);
                            final boolean vid = mt != null && mt.startsWith("video");
                            runOnUiThread(() -> uploadAndSend(only, vid ? "video" : "image", vid ? "video" : "image", null));
                        });
                    } else {
                        com.callx.app.conversation.MultiMediaPreviewDialog.show(this, uris,
                                (selectedUris, perItemCaptions, caption) -> uploadSequentially(
                                        selectedUris, perItemCaptions, caption, 0, new java.util.ArrayList<>()));
                    }
                });
    }

    // Attach sheet: shared with 1-1 chat (see AttachSheetController); this class only supplies what each chip does.
    private com.callx.app.conversation.controllers.AttachSheetController attachSheet;

    private com.callx.app.conversation.controllers.AttachSheetController attachSheet() {
        if (attachSheet == null) {
            // supportsViewOnce=false: group chat has no ChatViewOnceController-equivalent send/state-machine yet,
            // so the toggle is hidden rather than left as a dead control (1-1 ChatMediaController has the working one).
            attachSheet = new com.callx.app.conversation.controllers.AttachSheetController(
                    this, () -> attachMediaExecutor,
                    new com.callx.app.conversation.controllers.AttachSheetRecentMediaBinder.Config()
                            .viewOnce(false).precompress(true),
                    new com.callx.app.conversation.controllers.AttachSheetController.Host() {
                @Override public void onGallery() {
                    // Combined image+video picker (covers old Gallery + Video + Multi chips).
                    multiMediaPicker.launch(new androidx.activity.result.PickVisualMediaRequest.Builder()
                            .setMediaType(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE)
                            .build());
                }
                @Override public void onDocument() { filePicker.launch("*/*"); }
                @Override public void onPdf() {
                    pdfToolsLauncher.launch(new Intent(GroupChatActivity.this, com.callx.app.pdf.PdfToolsActivity.class)
                            .putExtra(com.callx.app.pdf.PdfUtils.EXTRA_CHAT_MODE, true));
                }
                @Override public void onAudio() { audioPicker.launch("audio/*"); }
                @Override public void onPoll() { showCreatePollDialog(); }
                @Override public void onContact() { contactShareController.launch(); }
                @Override public void onLocation() { locationShareController.launch(); }
                // Group payment: choose a real member first, then reuse the tested payment flow with that member
                // as the counterparty. A group itself is never treated as a bank-account recipient.
                @Override public void onPayment() { showGroupPaymentPicker(); }
                @Override public void onEvent() { showCreateGroupEventDialog(); }
                @Override public void onAiImages() { showAiImagePromptDialog(); }
                // Group: the camera tile opens the image picker (1-1 opens the real camera).
                @Override public void onCamera() { imagePicker.launch("image/*"); }
                @Override public void onMoreApps() {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.setType("*/*");
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    moreAppsChooser.launch(Intent.createChooser(intent, "Open with"));
                }
                @Override public void onSeeMore() {
                    multiMediaPicker.launch(new androidx.activity.result.PickVisualMediaRequest.Builder()
                            .setMediaType(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE)
                            .build());
                }
                @Override public void onMediaSend(
                        java.util.List<com.callx.app.conversation.controllers.RecentMediaLoader.Item> items,
                        String caption, boolean isHD, boolean isViewOnce) {
                    if (items.isEmpty()) return;
                    // v956: stage above the input bar; sent from the input bar's Send (text = caption).
                    // v959: only when the user typed something; empty input bar = send straight away.
                    if (pendingMedia != null && pendingMedia.shouldStage()) {
                        pendingMedia.stage(items, caption, isHD, isViewOnce);
                        return;
                    }
                    dispatchGroupMediaSend(items, caption, isHD);
                }
                @Override public void onMediaEdit(
                        java.util.List<com.callx.app.conversation.controllers.RecentMediaLoader.Item> items,
                        String caption, boolean isHD) {
                    if (items.isEmpty()) return;
                    java.util.ArrayList<String> uriStrings = new java.util.ArrayList<>();
                    java.util.ArrayList<Integer> videoFlags = new java.util.ArrayList<>();
                    for (com.callx.app.conversation.controllers.RecentMediaLoader.Item item : items) {
                        uriStrings.add(item.uri.toString());
                        videoFlags.add(item.isVideo ? 1 : 0);
                    }
                    Intent intent = new Intent(GroupChatActivity.this,
                            com.callx.app.conversation.controllers.MediaEditActivity.class);
                    intent.putStringArrayListExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_URIS, uriStrings);
                    intent.putIntegerArrayListExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_IS_VIDEO, videoFlags);
                    intent.putExtra(com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_CAPTION, caption);
                    intent.putExtra(com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_HD, isHD);
                    mediaEditLauncher.launch(intent);
                }
            });
        }
        return attachSheet;
    }

    /** Idle-time pre-build of the attach sheet + warm Recents cache/thumbs (see AttachSheetPrewarmPool). */
    private void prewarmAttachSheet() {
        attachSheet().prewarm();
    }

    private void showAttachSheet() {
        attachSheet().show();
    }

    private void warmAttachSheetNow() {
        if (attachSheet != null) attachSheet.warmNow();
    }

    private void warmAttachSheetSoon() {
        if (attachSheet != null) attachSheet.warmSoon();
    }

    /** Pick a member before opening the existing payment flow. */
    private void showGroupPaymentPicker() {
        Runnable show = () -> {
            List<String> uids = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (Map.Entry<String, String> entry : memberNames.entrySet()) {
                if (entry.getKey() == null || entry.getKey().equals(currentUid)) continue;
                uids.add(entry.getKey());
                names.add(entry.getValue() == null || entry.getValue().isEmpty()
                        ? "Member" : entry.getValue());
            }
            if (uids.isEmpty()) {
                Toast.makeText(this, "No other group members found", Toast.LENGTH_SHORT).show();
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Pay a group member")
                    .setItems(names.toArray(new String[0]), (dialog, which) ->
                            ChatPaymentBottomSheet.show(this, uids.get(which), names.get(which), groupId))
                    .setNegativeButton("Cancel", null)
                    .show();
        };
        if (!memberNames.isEmpty()) {
            show.run();
            return;
        }
        FirebaseUtils.getGroupMembersRef(groupId).addListenerForSingleValueEvent(
                new ValueEventListener() {
                    @Override public void onDataChange(@NonNull DataSnapshot snap) {
                        for (DataSnapshot child : snap.getChildren()) {
                            String uid = child.getKey();
                            if (uid == null) continue;
                            String name = child.child("name").getValue(String.class);
                            memberNames.put(uid, name == null ? "Member" : name);
                            invalidateMembersSnapshot();
                        }
                        show.run();
                    }
                    @Override public void onCancelled(@NonNull DatabaseError error) {
                        Toast.makeText(GroupChatActivity.this,
                                "Members load failed: " + error.getMessage(),
                                Toast.LENGTH_LONG).show();
                    }
                });
    }

    /** Creates a Firebase-backed group event and shares a readable event card
     * as a normal chat message so every existing client can see it. */
    private void showCreateGroupEventDialog() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, 0, pad, 0);

        EditText title = new EditText(this);
        title.setHint("Event title");
        title.setSingleLine(true);
        root.addView(title, new LinearLayout.LayoutParams(-1, -2));

        EditText description = new EditText(this);
        description.setHint("Description (optional)");
        description.setMinLines(2);
        root.addView(description, new LinearLayout.LayoutParams(-1, -2));

        EditText location = new EditText(this);
        location.setHint("Location or meeting link (optional)");
        location.setSingleLine(true);
        root.addView(location, new LinearLayout.LayoutParams(-1, -2));

        TextView selectedTime = new TextView(this);
        selectedTime.setText("Choose date and time");
        selectedTime.setTextColor(getResources().getColor(R.color.text_secondary));
        selectedTime.setPadding(0, dp(14), 0, dp(10));
        root.addView(selectedTime, new LinearLayout.LayoutParams(-1, -2));

        Calendar eventTime = Calendar.getInstance();
        eventTime.add(Calendar.HOUR_OF_DAY, 1);
        final boolean[] timeChosen = {false};
        selectedTime.setOnClickListener(v -> {
            new android.app.DatePickerDialog(this, (dialog, year, month, day) -> {
                eventTime.set(Calendar.YEAR, year);
                eventTime.set(Calendar.MONTH, month);
                eventTime.set(Calendar.DAY_OF_MONTH, day);
                new android.app.TimePickerDialog(this, (timeDialog, hour, minute) -> {
                    eventTime.set(Calendar.HOUR_OF_DAY, hour);
                    eventTime.set(Calendar.MINUTE, minute);
                    eventTime.set(Calendar.SECOND, 0);
                    eventTime.set(Calendar.MILLISECOND, 0);
                    timeChosen[0] = true;
                    selectedTime.setText(android.text.format.DateFormat
                            .getMediumDateFormat(this).format(eventTime.getTime())
                            + " " + android.text.format.DateFormat
                            .getTimeFormat(this).format(eventTime.getTime()));
                }, eventTime.get(Calendar.HOUR_OF_DAY),
                        eventTime.get(Calendar.MINUTE), false).show();
            }, eventTime.get(Calendar.YEAR), eventTime.get(Calendar.MONTH),
                    eventTime.get(Calendar.DAY_OF_MONTH)).show();
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Create group event")
                .setView(root)
                .setPositiveButton("Create", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String eventTitle = title.getText().toString().trim();
                    if (eventTitle.isEmpty()) {
                        title.setError("Title is required");
                        return;
                    }
                    if (!timeChosen[0]) {
                        Toast.makeText(this, "Choose a date and time", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (eventTime.getTimeInMillis() <= System.currentTimeMillis()) {
                        Toast.makeText(this, "Event time must be in the future", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    createGroupEvent(eventTitle, description.getText().toString().trim(),
                            location.getText().toString().trim(), eventTime.getTimeInMillis());
                    dialog.dismiss();
                }));
        dialog.show();
    }

    private void createGroupEvent(String title, String description, String location, long startAt) {
        String eventId = groupMessagesRef.push().getKey();
        if (eventId == null) eventId = UUID.randomUUID().toString();
        Map<String, Object> event = new HashMap<>();
        event.put("id", eventId);
        event.put("groupId", groupId);
        event.put("title", title);
        event.put("description", description);
        event.put("location", location);
        event.put("startAt", startAt);
        event.put("createdBy", currentUid);
        event.put("createdByName", currentName);
        event.put("createdAt", System.currentTimeMillis());

        FirebaseUtils.getGroupsRef().child(groupId).child("events").child(eventId)
                .setValue(event)
                .addOnSuccessListener(unused -> {
                    Message message = buildOutgoing();
                    message.type = "text";
                    message.text = "📅 " + title + "\n"
                            + android.text.format.DateFormat.getMediumDateFormat(this)
                            .format(new Date(startAt)) + " "
                            + android.text.format.DateFormat.getTimeFormat(this)
                            .format(new Date(startAt))
                            + (location.isEmpty() ? "" : "\n📍 " + location)
                            + (description.isEmpty() ? "" : "\n" + description);
                    pushMessage(message, "📅 Event: " + title);
                    Toast.makeText(this, "Event shared", Toast.LENGTH_SHORT).show();
                })
                .addOnFailureListener(error -> Toast.makeText(this,
                        "Event creation failed: " + error.getMessage(), Toast.LENGTH_LONG).show());
    }

    /** Generates an image from a prompt, uploads it through the existing
     * Cloudinary pipeline, and sends it as a normal group image message. */
    private void showAiImagePromptDialog() {
        EditText promptInput = new EditText(this);
        promptInput.setHint("Describe the image");
        promptInput.setSingleLine(false);
        promptInput.setMinLines(2);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("AI image")
                .setView(promptInput)
                .setPositiveButton("Generate", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String prompt = promptInput.getText().toString().trim();
                    if (prompt.isEmpty()) {
                        promptInput.setError("Describe the image first");
                        return;
                    }
                    dialog.dismiss();
                    generateAndSendAiImage(prompt);
                }));
        dialog.show();
    }

    private void generateAndSendAiImage(String prompt) {
        if (!isOnline()) {
            Toast.makeText(this, "Internet is required for AI images", Toast.LENGTH_LONG).show();
            return;
        }
        binding.uploadProgress.setVisibility(View.VISIBLE);
        Toast.makeText(this, "Generating image…", Toast.LENGTH_SHORT).show();
        final String encoded;
        try {
            encoded = java.net.URLEncoder.encode(prompt, "UTF-8")
                    .replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            binding.uploadProgress.setVisibility(View.GONE);
            Toast.makeText(this, "Could not encode prompt", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            File generated = null;
            try {
                java.net.URL url = new java.net.URL(
                        "https://image.pollinations.ai/prompt/" + encoded
                                + "?width=1024&height=1024&nologo=true");
                java.net.HttpURLConnection connection =
                        (java.net.HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(20_000);
                connection.setReadTimeout(60_000);
                connection.setRequestMethod("GET");
                if (connection.getResponseCode() != 200)
                    throw new java.io.IOException("AI service returned " + connection.getResponseCode());
                generated = new File(getCacheDir(), "group_ai_" + System.currentTimeMillis() + ".jpg");
                try (java.io.InputStream input = connection.getInputStream();
                     java.io.FileOutputStream output = new java.io.FileOutputStream(generated)) {
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                } finally {
                    connection.disconnect();
                }
                File generatedFile = generated;
                runOnUiThread(() -> {
                    Uri uri = FileProvider.getUriForFile(this,
                            getPackageName() + ".fileprovider", generatedFile);
                    uploadAndSend(uri, "image", "image", "ai_generated.jpg");
                });
            } catch (Exception error) {
                if (generated != null) generated.delete();
                runOnUiThread(() -> {
                    binding.uploadProgress.setVisibility(View.GONE);
                    Toast.makeText(this, "AI image failed: " + error.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            }
        }, "group-ai-image").start();
    }

    // ─────────────────────────────────────────────────────────────────────
    // GIF MESSAGE — Google Keyboard se aaya GIF send karo
    // ─────────────────────────────────────────────────────────────────────

    private void sendGifMessage(Uri gifUri, androidx.core.view.inputmethod.InputContentInfoCompat contentInfo) {
        if (gifUri == null) {
            if (contentInfo != null) contentInfo.releasePermission();
            return;
        }
        if (!isOnline()) {
            if (contentInfo != null) contentInfo.releasePermission();
            Toast.makeText(this, "No connection — GIF send nahi ho sakta", Toast.LENGTH_SHORT).show();
            return;
        }
        binding.uploadProgress.setVisibility(View.VISIBLE);
        Toast.makeText(this, "GIF bhej raha hai...", Toast.LENGTH_SHORT).show();
        CloudinaryUploader.upload(this, gifUri, "callx/gif", "image",
                new CloudinaryUploader.UploadCallback() {
                    @Override
                    public void onSuccess(CloudinaryUploader.Result r) {
                        if (contentInfo != null) contentInfo.releasePermission();
                        binding.uploadProgress.setVisibility(View.GONE);
                        Message m  = buildOutgoing();
                        m.type     = "gif";
                        // Cloudinary URL as-is use karo — m.type="gif" se Glide
                        // asGif() use karega. URL pe .gif append karna GALAT tha —
                        // Cloudinary URL break ho jaata tha, GIF blank dikhta tha.
                        String gifUrl = r.secureUrl;
                        m.mediaUrl = gifUrl;
                        m.imageUrl = gifUrl;
                        m.fileSize = r.bytes; // PERF: lets the receiver show the size label with no getRemoteSize() round-trip
                        pushMessage(m, "🎞️ GIF");
                    }
                    @Override
                    public void onError(String err) {
                        if (contentInfo != null) contentInfo.releasePermission();
                        binding.uploadProgress.setVisibility(View.GONE);
                        Toast.makeText(GroupChatActivity.this,
                                err != null ? err : "GIF upload failed",
                                Toast.LENGTH_LONG).show();
                    }
                });
    }

    // ─────────────────────────────────────────────────────────────────────
    // STICKER MESSAGE — gallery se pick karke "sticker" type se bhejo
    // ─────────────────────────────────────────────────────────────────────

    private void sendStickerMessage(Uri stickerUri) {
        if (stickerUri == null) return;
        if (!isOnline()) {
            Toast.makeText(this, "No connection — Sticker send nahi ho sakta", Toast.LENGTH_SHORT).show();
            return;
        }
        binding.uploadProgress.setVisibility(View.VISIBLE);
        CloudinaryUploader.upload(this, stickerUri, "callx/sticker", "image",
                new CloudinaryUploader.UploadCallback() {
                    @Override
                    public void onSuccess(CloudinaryUploader.Result r) {
                        binding.uploadProgress.setVisibility(View.GONE);
                        Message m  = buildOutgoing();
                        m.type     = "sticker";
                        m.mediaUrl = r.secureUrl;
                        m.imageUrl = r.secureUrl;
                        m.fileSize = r.bytes; // PERF: lets the receiver show the size label with no getRemoteSize() round-trip
                        pushMessage(m, "🏷️ Sticker");
                    }
                    @Override
                    public void onError(String err) {
                        binding.uploadProgress.setVisibility(View.GONE);
                        Toast.makeText(GroupChatActivity.this,
                                err != null ? err : "Sticker upload failed",
                                Toast.LENGTH_LONG).show();
                    }
                });
    }

    // ── GIF picker (Tenor) — direct send, no Cloudinary upload ──────────────

    private void sendTenorGif(String gifUrl, boolean isVideo) {
        if (gifUrl == null || gifUrl.isEmpty()) return;
        Message m    = buildOutgoing();
        m.type       = "gif";
        m.mediaUrl   = gifUrl;
        m.imageUrl   = gifUrl;
        m.gifIsVideo = isVideo; // WhatsApp-style mp4 delivery — see Message#gifIsVideo
        pushMessage(m, "🎞️ GIF");
    }

    /** Multi-image/video pick → uploads (v1135: in PARALLEL), then pushes ONE grouped multi_media message
     *  (same shape as 1:1 chat's ChatMediaController#uploadSequentially). Name kept for the existing callers. */
    private void uploadSequentially(java.util.List<Uri> uris, java.util.List<String> perItemCaptions,
                                     String caption, int index,
                                     java.util.List<java.util.Map<String, Object>> collected) {
        uploadSequentially(uris, perItemCaptions, caption, index, collected, false);
    }

    /** Receives one finished album item (null = that file failed and is skipped) + live per-cell progress. */
    private interface MultiItemDone {
        void done(java.util.Map<String, Object> item);
        default void progress(int percent) {}
    }

    /**
     * v1135: album upload in PARALLEL (photos 3 lanes / 2 with videos; videos on their own single lane, pick order kept).
     * v1137: LOCAL-FIRST — ONE multi_media bubble (status=uploading, every cell holds its local file + "uploading")
     * is inserted into Room the moment the user taps send; each cell shows its own progress ring
     * (MessagePagingAdapter#onGroupItemUploadProgress) and flips to its real URL as soon as ITS upload finishes.
     * When every cell settled, the SAME message id goes through the normal send pipeline (Room pending -> RTDB ->
     * group metadata -> push). Files that failed are dropped from the album (same as before); if all failed the
     * bubble is marked failed. Classification (ContentResolver.getType) runs off the main thread.
     * @param isHD true = compress images at the WhatsApp-style HD cap instead of Standard (see ImageCompressor).
     */
    private void uploadSequentially(java.util.List<Uri> uris, java.util.List<String> perItemCaptions,
                                     String caption, int index,
                                     java.util.List<java.util.Map<String, Object>> collected, boolean isHD) {
        final int total = uris.size();
        if (total == 0 || index >= total) return;
        if (sendPermissionAdminsOnly && !isAdmin) {
            Toast.makeText(this, "Only admins can send messages in this group", Toast.LENGTH_SHORT).show();
            return;
        }
        final boolean online = isOnline();
        final String key = groupMessagesRef.push().getKey();
        if (key == null) return;
        showLatestForOwnSend();
        final int startIndex = index;
        final int count = total - startIndex;

        final Message pending = buildOutgoing();   // reply/time captured on main
        pending.id = key;
        pending.messageId = key;
        pending.type = "multi_media";
        if (caption != null && !caption.isEmpty()) {
            pending.caption = caption;
            pending.text = caption;
        }
        pending.mediaLocalPath = uris.get(startIndex).toString();   // lets retry / resume hand the album to the worker
        clearReply();
        if (online) com.callx.app.sync.OfflineOutbox.markForegroundUpload(key);

        ioExecutor.execute(() -> {
            android.os.Trace.beginSection("GroupAlbum#insert");
            final java.util.List<java.util.Map<String, Object>> items = new java.util.ArrayList<>(count);
            final java.util.concurrent.ConcurrentLinkedQueue<Integer> imgQ = new java.util.concurrent.ConcurrentLinkedQueue<>();
            final java.util.concurrent.ConcurrentLinkedQueue<Integer> vidQ = new java.util.concurrent.ConcurrentLinkedQueue<>();
            for (int i = startIndex; i < total; i++) {
                final Uri u = uris.get(i);
                final String rawMime = getContentResolver().getType(u);
                final boolean vid = rawMime != null && rawMime.startsWith("video");
                final int slot = i - startIndex;
                (vid ? vidQ : imgQ).add(slot);
                java.util.Map<String, Object> cell = new java.util.LinkedHashMap<>();
                cell.put("mediaType", vid ? "video" : "image");
                cell.put("url", "");                       // filled when this cell's upload succeeds
                cell.put("localPath", u.toString());       // own bubble decodes this meanwhile
                cell.put("thumbUrl", u.toString());        // Glide loads image / video frame straight from the uri
                cell.put("uploading", true);
                if (!vid) {
                    // Bounds-only read (known attach-sheet size first): the grid cell has its real aspect ratio on first layout.
                    final int[] ib = groupLocalMediaBounds(u, false);
                    if (ib != null && ib[0] > 0 && ib[1] > 0) { cell.put("width", ib[0]); cell.put("height", ib[1]); }
                }
                String ic = (perItemCaptions != null && i < perItemCaptions.size()) ? perItemCaptions.get(i) : null;
                if (ic != null && !ic.isEmpty()) cell.put("caption", ic);
                items.add(cell);
            }
            pending.mediaItems = items;
            MessageEntity entity = modelToEntity(pending);
            entity.status = "uploading";
            db.messageDao().insertMessage(entity);
            android.os.Trace.endSection();
            // Cell previews are made beside the uploads.
            final java.util.List<java.util.concurrent.Future<String>> blurs = new java.util.ArrayList<>();
            for (int c = 0; c < count; c++) {
                blurs.add(com.callx.app.utils.GroupBlurHash.start(this, uris.get(startIndex + c)));
            }
            if (!online) {   // one album bubble, uploaded by the worker when the network returns
                for (int c = 0; c < count; c++) {
                    final String blur = com.callx.app.utils.GroupBlurHash.get(blurs.get(c));
                    if (blur != null) items.get(c).put("blur", blur);
                }
                entity = modelToEntity(pending);
                entity.status = "uploading";
                db.messageDao().insertMessage(entity);
                com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(getApplicationContext(), entity, isHD);
                return;
            }

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) { handOffAlbumFailure(pending); return; }
                if (pagingAdapter != null) {
                    for (int c = 0; c < count; c++) pagingAdapter.onGroupItemUploadState(key, c, count, 1);
                }
                final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(count);
                final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean(false);
                final class Lane {
                    final java.util.concurrent.ConcurrentLinkedQueue<Integer> q;
                    final boolean video;
                    Lane(java.util.concurrent.ConcurrentLinkedQueue<Integer> q, boolean video) { this.q = q; this.video = video; }
                    void next() {
                        final Integer slot = q.poll();
                        if (slot == null) return;
                        final Uri u = uris.get(startIndex + slot);
                        final String itemCaption = (perItemCaptions != null && startIndex + slot < perItemCaptions.size())
                                ? perItemCaptions.get(startIndex + slot) : null;
                        uploadMultiItem(u, itemCaption, startIndex + slot, isHD, video, new MultiItemDone() {
                            @Override public void progress(int percent) {
                                if (!progressGatePass(key + "#" + slot, percent, 0)) return;   // v1344 throttle
                                runOnUiThread(() -> { if (pagingAdapter != null)
                                        pagingAdapter.onGroupItemUploadProgress(key, slot, percent); });
                            }
                            @Override public void done(java.util.Map<String, Object> result) {
                                runOnUiThread(() -> {
                                    java.util.Map<String, Object> cell = items.get(slot);
                                    cell.remove("uploading");
                                    // Ready long before an upload ends; never blocks the main thread.
                                    if (blurs.get(slot).isDone()) {
                                        final String blur = com.callx.app.utils.GroupBlurHash.get(blurs.get(slot));
                                        if (blur != null) cell.put("blur", blur);
                                    }
                                    if (result != null) {
                                        cell.remove("thumbUrl");    // local uri placeholder must never reach the wire
                                        cell.putAll(result);        // real url / thumbUrl / size / duration
                                    } else {
                                        cell.put("failed", true);
                                    }
                                    persistAlbumItems(key, items);
                                    if (pagingAdapter != null) pagingAdapter.onGroupItemUploadState(
                                            key, slot, count, result != null ? 0 : 2);
                                    if (remaining.decrementAndGet() == 0 && finished.compareAndSet(false, true)) {
                                        finishAlbumUpload(pending, items);
                                    }
                                });
                                next();
                            }
                        });
                    }
                }
                final int imgLanes = Math.min(vidQ.isEmpty() ? 3 : 2, imgQ.size());
                final Lane imgLane = new Lane(imgQ, false);
                for (int l = 0; l < imgLanes; l++) imgLane.next();
                if (!vidQ.isEmpty()) new Lane(vidQ, true).next();
            });
        });
    }

    /** Persists the album's per-cell state (url / uploading / failed) so the Room-driven bubble refreshes the grid. */
    private void persistAlbumItems(String key, java.util.List<java.util.Map<String, Object>> items) {
        final String json = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(items);
        ioExecutor.execute(() -> db.messageDao().updateMediaItemsJson(key, json));
    }

    /** Every cell settled: drop failed ones, then the SAME message id goes through the normal send pipeline. */
    private void finishAlbumUpload(Message pending, java.util.List<java.util.Map<String, Object>> items) {
        final String key = pending.id;
        java.util.List<java.util.Map<String, Object>> ok = new java.util.ArrayList<>(items.size());
        for (java.util.Map<String, Object> cell : items) {
            Object url = cell.get("url");
            if (url instanceof String && !((String) url).isEmpty()) {
                cell.remove("uploading");
                cell.remove("failed");
                ok.add(cell);
            }
        }
        com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(key);
        progressGateClear(key);
        if (pagingAdapter != null) {
            pagingAdapter.onMediaUploadFinished(key);
            pagingAdapter.onGroupUploadFinished(key);
        }
        if (ok.isEmpty()) {
            ioExecutor.execute(() -> db.messageDao().updateStatus(key, "failed"));
            Toast.makeText(this, "Sab files fail ho gayi", Toast.LENGTH_SHORT).show();
            return;
        }
        pending.mediaItems = ok;
        Object firstUrl = ok.get(0).get("url");
        if (firstUrl instanceof String) pending.mediaUrl = (String) firstUrl;
        String preview = ok.size() == 1 ? "📷 Photo" : "📷 " + ok.size() + " photos";
        sendSerialExecutor.execute(() -> persistAndDispatchOnWorker(pending, key, preview, isOnline()));
    }

    /** Screen already gone before the upload could start: no upload runs, so mark the bubble failed (tap to retry). */
    private void handOffAlbumFailure(Message pending) {
        com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(pending.id);
        final String key = pending.id;
        ioExecutor.execute(() -> db.messageDao().updateStatus(key, "failed"));
    }

    /** One album file: IMAGE -> ImageCompressor (Standard / HD cap) -> Cloudinary; VIDEO -> VideoCompressor ->
     *  VideoUploader (raw Cloudinary upload if compression fails). Always calls done exactly once. */
    private void uploadMultiItem(Uri uri, String itemCaption, int index, boolean isHD, boolean isVideo,
                                 MultiItemDone done) {
        if (!isVideo) {
            com.callx.app.utils.ImageCompressor.compress(this, uri, isHD,
                new com.callx.app.utils.ImageCompressor.Callback() {
                    @Override public void onSuccess(com.callx.app.utils.ImageCompressor.Result r) {
                        uploadGroupImage(uri.toString(), Uri.fromFile(r.fullFile), itemCaption, index, done, r.fullWidth, r.fullHeight);
                    }
                    @Override public void onError(Exception e) {
                        android.util.Log.w("GroupChat", "Multi-image compress failed, raw upload", e);
                        uploadGroupImage(uri.toString(), uri, itemCaption, index, done, 0, 0);
                    }
                });
            return;
        }

        com.callx.app.utils.VideoQualityPreferences.Quality vq = isHD
                ? com.callx.app.utils.VideoQualityPreferences.Quality.HD
                : com.callx.app.utils.VideoQualityPreferences.Quality.STANDARD;
        com.callx.app.utils.VideoCompressor.compress(this, uri, vq,
            new com.callx.app.utils.VideoCompressor.Callback() {
                @Override public void onProgress(int pct) { done.progress(pct / 2); }
                @Override public void onSuccess(com.callx.app.utils.VideoCompressor.Result r) {
                    com.callx.app.utils.ShareUploadOnce.video(GroupChatActivity.this, uri.toString(), r, true,
                        new com.callx.app.utils.VideoUploader.UploadCallback() {
                            @Override public void onProgress(int pct) { done.progress(50 + pct / 2); }
                            @Override public void onSuccess(String thumbUrl, String videoUrl,
                                                            int durationMs, int width, int height) {
                                java.util.Map<String, Object> item = new java.util.HashMap<>();
                                item.put("url", videoUrl);
                                item.put("mediaType", "video");
                                if (width > 0 && height > 0) { item.put("width", width); item.put("height", height); }
                                // compressed copy becomes the local cache file of the uploaded url (plays instantly), then temp is freed
                                if (r.videoFile != null && videoUrl != null && !videoUrl.isEmpty()) {
                                    final java.io.File vf = r.videoFile;
                                    com.callx.app.utils.MediaCache.put(GroupChatActivity.this, videoUrl, Uri.fromFile(vf),
                                            () -> com.callx.app.utils.VideoCompressor.safeDelete(vf));
                                }
                                com.callx.app.utils.VideoCompressor.safeDelete(r.thumbFile);
                                if (thumbUrl != null && !thumbUrl.isEmpty()) item.put("thumbUrl", thumbUrl);
                                if (durationMs > 0) {
                                    item.put("duration", formatDuration(durationMs));
                                    item.put("durationMs", (long) durationMs);
                                }
                                if (itemCaption != null && !itemCaption.isEmpty()) item.put("caption", itemCaption);
                                done.done(item);
                            }
                            @Override public void onError(Exception e) {
                                com.callx.app.utils.VideoCompressor.safeDelete(r.videoFile);
                                com.callx.app.utils.VideoCompressor.safeDelete(r.thumbFile);
                                runOnUiThread(() -> Toast.makeText(GroupChatActivity.this,
                                        "Video " + (index + 1) + " upload failed", Toast.LENGTH_SHORT).show());
                                done.done(null);
                            }
                        });
                }
                @Override public void onError(Exception e) {
                    // Compress failed — fall back to direct Cloudinary upload
                    com.callx.app.utils.CloudinaryUploader.upload(GroupChatActivity.this, uri, "callx/video", "video",
                        new com.callx.app.utils.CloudinaryUploader.UploadCallback() {
                            @Override public void onSuccess(com.callx.app.utils.CloudinaryUploader.Result r) {
                                java.util.Map<String, Object> item = new java.util.HashMap<>();
                                item.put("url", r.secureUrl);
                                item.put("mediaType", "video");
                                if (r.thumbnailUrl != null && !r.thumbnailUrl.isEmpty()) item.put("thumbUrl", r.thumbnailUrl);
                                if (r.durationMs != null) { item.put("duration", formatDuration(r.durationMs)); item.put("durationMs", r.durationMs); }
                                if (r.bytes != null) item.put("fileSize", r.bytes);
                                if (itemCaption != null && !itemCaption.isEmpty()) item.put("caption", itemCaption);
                                done.done(item);
                            }
                            @Override public void onError(String err) { done.done(null); }
                        });
                }
            });
    }

    private static org.json.JSONObject metaOf(java.util.List<String> metas, int index) {
        try {
            if (metas != null && index < metas.size()) return new org.json.JSONObject(metas.get(index));
        } catch (Exception ignored) { }
        return new org.json.JSONObject();
    }

    private static boolean notBlank(String s) { return s != null && !s.isEmpty(); }

    /** Source info of a 1:1 E2E message that is being forwarded into this group. */
    private static final class SealedForward {
        String keyEnc, localPath, origPartner, origMsgId, voiceUrl, voiceKeyEnc, voiceLocalPath;
        boolean sentByMe;
    }

    /** One thread: keeps the forward order, and may block while a download finishes. */
    private static final class ForwardExec {
        static final java.util.concurrent.ExecutorService IO = java.util.concurrent.Executors.newSingleThreadExecutor();
    }

    /**
     * Groups don't E2E their media, so the group must get its own plaintext upload: recover the original
     * (cache / local / download + decrypt), upload it, then send through the normal pipeline.
     */
    private void forwardSealed(Message m, SealedForward f) {
        final android.content.Context app = getApplicationContext();
        Toast.makeText(app, "Forward ho raha hai…", Toast.LENGTH_SHORT).show();
        ForwardExec.IO.execute(() -> {
            try {
                m.imageUrl = null;
                if (notBlank(f.keyEnc)) {
                    com.callx.app.utils.MediaE2ECrypto.KeyEnvelope env = null;
                    try {
                        env = com.callx.app.utils.MediaE2ECrypto.decryptEnvelopeForMessage(
                                app, f.keyEnc, f.origPartner, f.origMsgId);
                    } catch (Throwable ignored) { }
                    m.thumbnailUrl = null;   // any remote thumb of an E2E message is ciphertext
                    if (env != null) {
                        if (notBlank(env.blurHash)) m.blurHash = env.blurHash;
                        if (notBlank(env.inlineJpegB64)) m.inlineThumbB64 = env.inlineJpegB64;
                    }
                    // A normal E2E video encrypts only its poster; video notes encrypt the file too.
                    boolean cipher = !"video".equals(m.type) || (env != null ? env.fullDigest != null
                            : com.callx.app.utils.VideoNote.MARKER.equals(m.fileName));
                    if (cipher) {
                        Uri plain = plainForForward(app, m.mediaUrl, f.sentByMe, f.localPath,
                                env != null ? env.fullKey() : null, env != null ? env.fullDigest : null);
                        if (plain == null) { forwardFailed(); return; }
                        if ("image".equals(m.type) && plain.toString().equals(f.localPath)) {
                            // the camera original: compress like a normal send
                            plain = Uri.fromFile(com.callx.app.utils.ImageCompressor
                                    .compressSync(app, plain, false).fullFile);
                        }
                        String hint = "image".equals(m.type) ? "photo.jpg"
                                : "video".equals(m.type) ? "video.mp4"
                                : notBlank(m.fileName) && m.fileName.lastIndexOf('.') > 0 ? m.fileName
                                : "audio".equals(m.type) ? "voice.m4a" : "document.txt";
                        String resource = "image".equals(m.type) ? "image"
                                : "video".equals(m.type) ? "video" : "raw";
                        String url = uploadForward(app, plain, "callx/" + m.type, resource, hint);
                        if (url == null) { forwardFailed(); return; }
                        com.callx.app.utils.MediaCache.put(app, url, plain);
                        m.mediaUrl = url;
                    }
                }
                if ("image".equals(m.type)) m.imageUrl = m.mediaUrl;
                if (notBlank(f.voiceUrl)) {
                    if (!notBlank(f.voiceKeyEnc)) {
                        m.voiceUrl = f.voiceUrl;
                    } else {
                        byte[] key = null;
                        try {
                            key = com.callx.app.utils.MediaE2ECrypto.decryptVoiceCaptionKeyOnly(
                                    app, f.voiceKeyEnc, f.origPartner, f.origMsgId);
                        } catch (Throwable ignored) { }
                        Uri voice = plainForForward(app, f.voiceUrl, f.sentByMe, f.voiceLocalPath, key, null);
                        // Same as a 1:1 forward: if the clip can't be recovered the photo still goes.
                        m.voiceUrl = voice == null ? null
                                : uploadForward(app, voice, "callx/voice_caption", "raw", "voice.m4a");
                    }
                }
                final String preview = "image".equals(m.type)
                        ? (m.voiceUrl != null ? "\uD83D\uDCF7\uD83C\uDFA4 Photo (forwarded)" : "\uD83D\uDCF7 Photo (forwarded)")
                        : "video".equals(m.type) ? "\uD83C\uDFAC Video (forwarded)"
                        : "audio".equals(m.type) ? "\uD83C\uDFA4 Voice (forwarded)"
                        : "\uD83D\uDCCE File (forwarded)";
                runOnUiThread(() -> pushMessage(m, preview));
            } catch (Exception e) {
                android.util.Log.w("GroupChat", "sealed forward failed", e);
                forwardFailed();
            }
        });
    }

    /** Readable plaintext for a forwarded item, or null. Blocking. */
    private static Uri plainForForward(android.content.Context app, String url, boolean sentByMe, String localPath,
                                       byte[] key, byte[] digest) throws InterruptedException {
        java.io.File cached = com.callx.app.utils.MediaCache.getCached(app, url);
        if (cached != null) return Uri.fromFile(cached);
        if (sentByMe && notBlank(localPath)
                && com.callx.app.utils.LocalMediaAvailability.isAvailable(app, localPath)) {
            return localPath.startsWith("/") ? Uri.fromFile(new java.io.File(localPath)) : Uri.parse(localPath);
        }
        if (key == null) return null;   // never download ciphertext without its key
        final java.io.File[] out = {null};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        com.callx.app.utils.MediaCache.get(app, url, key, digest, new com.callx.app.utils.MediaCache.Callback() {
            @Override public void onReady(java.io.File file) { out[0] = file; latch.countDown(); }
            @Override public void onError(String reason) { latch.countDown(); }
        });
        latch.await(5, java.util.concurrent.TimeUnit.MINUTES);
        return out[0] != null ? Uri.fromFile(out[0]) : null;
    }

    /** Blocking upload; null on failure. */
    private static String uploadForward(android.content.Context app, Uri file, String folder, String resource,
                                        String nameHint) throws InterruptedException {
        final String[] url = {null};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        CloudinaryUploader.upload(app, file, folder, resource, nameHint, true,
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onSuccess(CloudinaryUploader.Result r) { url[0] = r.secureUrl; latch.countDown(); }
                    @Override public void onError(String err) { latch.countDown(); }
                });
        latch.await(10, java.util.concurrent.TimeUnit.MINUTES);
        return url[0];
    }

    private void forwardFailed() {
        runOnUiThread(() -> Toast.makeText(getApplicationContext(),
                "Forward nahi hua, pehle media download karke dobara try karein", Toast.LENGTH_LONG).show());
    }

    /** IMAGE upload of one album file — see uploadSequentially(). */
    private void uploadGroupImage(String source, Uri uri, String itemCaption, int index, MultiItemDone done,
                                  int w, int h) {
        com.callx.app.utils.ShareUploadOnce.cloudinary(this, source, uri, "callx/image", "image",
            new com.callx.app.utils.CloudinaryUploader.UploadCallback() {
                @Override public void onProgress(int percent) { done.progress(percent); }
                @Override public void onSuccess(com.callx.app.utils.CloudinaryUploader.Result r) {
                    java.util.Map<String, Object> item = new java.util.HashMap<>();
                    item.put("url", r.secureUrl);
                    item.put("mediaType", "image");
                    if (w > 0 && h > 0) { item.put("width", w); item.put("height", h); }   // receivers size the cell before load
                    if (r.thumbnailUrl != null && !r.thumbnailUrl.isEmpty())
                        item.put("thumbUrl", r.thumbnailUrl);
                    if (r.bytes != null) item.put("fileSize", r.bytes);
                    if (itemCaption != null && !itemCaption.isEmpty())
                        item.put("caption", itemCaption);
                    // v1321: the compressed temp file (file://) becomes the local cache file of the uploaded url, so the
                    // sent cell loads it like a downloaded one; a content:// original is never copied (stays remote thumb).
                    if ("file".equals(uri.getScheme()) && r.secureUrl != null && !r.secureUrl.isEmpty()) {
                        final java.io.File tmpFile = new java.io.File(uri.getPath());
                        // v1344: cache copy no longer gates the cell's "done" - it runs in parallel, temp deleted after it
                        com.callx.app.utils.MediaCache.put(GroupChatActivity.this, r.secureUrl, uri, tmpFile::delete);
                    }
                    done.done(item);
                }
                @Override public void onError(String err) {
                    runOnUiThread(() -> Toast.makeText(GroupChatActivity.this,
                            "File " + (index + 1) + " fail: " + (err != null ? err : "Unknown"),
                            Toast.LENGTH_SHORT).show());
                    done.done(null);
                }
            });
    }

    private static String formatDuration(long ms) {
        long totalSec = ms / 1000;
        long min = totalSec / 60;
        long sec = totalSec % 60;
        return String.format(java.util.Locale.US, "%d:%02d", min, sec);
    }

    private void uploadAndSend(Uri uri, String msgType, String resourceType, String fileName) {
        // v1251: a PICKED audio file (no recorded waveform pending) must carry its real name so the receiver draws the
        // music bubble; recorded voice notes (nextAudioWave != null) keep the old behaviour.
        if ("audio".equals(msgType) && fileName == null && nextAudioWave == null) {
            fileName = FileUtils.fileName(this, uri);
        }
        uploadAndSend(uri, msgType, resourceType, fileName, false);
    }

    private void uploadAndSend(Uri uri, String msgType, String resourceType, String fileName, boolean isHD) {
        uploadAndSend(uri, msgType, resourceType, fileName, isHD, null);
    }

    /**
     * v1135: LOCAL-FIRST media send (online AND offline). The bubble (status=uploading, local file path) is
     * inserted into Room immediately, so it shows the instant the user taps send instead of after the whole upload.
     *  - offline: the outbox worker owns the upload (unchanged behaviour),
     *  - online: the upload runs in-process (compress + progress ring via OutboxProgressBus), then the normal
     *    pushMessage pipeline sends it (RTDB write + group metadata + notification) under the SAME message id.
     *    If the in-process upload fails, the file is handed to the outbox worker for automatic retry.
     * OfflineOutbox.markForegroundUpload() makes the worker skip this id while we are uploading, so a file is
     * never uploaded twice.
     */
    private void uploadAndSend(Uri uri, String msgType, String resourceType, String fileName, boolean isHD,
                               String caption) {
        if (sendPermissionAdminsOnly && !isAdmin) {
            Toast.makeText(this, "Only admins can send messages in this group", Toast.LENGTH_SHORT).show();
            return;
        }
        final String key = groupMessagesRef.push().getKey();
        if (key == null) return;
        showLatestForOwnSend();
        final boolean online = isOnline();

        final Message pending = buildOutgoing();   // captures reply/time on main, cheap
        pending.id = key;
        pending.messageId = key;
        pending.type = msgType;
        pending.mediaLocalPath = uri.toString();
        pending.mediaResourceType = resourceType;
        pending.fileName = fileName;
        if (caption != null && !caption.isEmpty()) { pending.caption = caption; pending.text = caption; }
        if ("audio".equals(msgType)) {
            pending.wave = nextAudioWave; nextAudioWave = null;
            if (nextAudioDurationMs > 0) pending.duration = nextAudioDurationMs;
            nextAudioDurationMs = 0L;
        }
        clearReply();
        if (online) com.callx.app.sync.OfflineOutbox.markForegroundUpload(key);
        final boolean visual = "image".equals(msgType) || "video".equals(msgType);

        // v1135: ContentResolver size query + 5-JSON modelToEntity + Room insert all run off the main thread.
        ioExecutor.execute(() -> {
            long size = FileUtils.fileSize(this, uri);
            if (size > 0) pending.fileSize = size;
            if ("audio".equals(msgType) && pending.wave == null && (pending.duration == null || pending.duration <= 0)) {
                // v1252: picked song - read its total duration here (IO thread) so the tile shows it even if the host reports none
                final android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
                try {
                    mmr.setDataSource(this, uri);
                    final String d = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) pending.duration = Long.parseLong(d);
                } catch (Throwable ignored) { } finally { try { mmr.release(); } catch (Throwable ignored) { } }
            }
            if (visual && (pending.mediaWidth == null || pending.mediaWidth <= 0
                    || pending.mediaHeight == null || pending.mediaHeight <= 0)) {
                // Bounds-only read (no bitmap / no frame decode) BEFORE the insert: the bubble's very first layout
                // is already the real aspect ratio, no default-ratio -> resize jump.
                final int[] b = groupLocalMediaBounds(uri, "video".equals(msgType));
                if (b != null && b[0] > 0 && b[1] > 0) { pending.mediaWidth = b[0]; pending.mediaHeight = b[1]; }
            }
            MessageEntity entity = modelToEntity(pending);
            entity.status = "uploading";
            db.messageDao().insertMessage(entity);
            if (visual && !online) {   // the worker sends the row, so the hash must be in it now
                final String blur = com.callx.app.utils.GroupBlurHash.of(this, uri);
                if (blur != null) {
                    pending.blurHash = blur;
                    entity.blurHash = blur;
                    db.messageDao().insertMessage(entity);
                }
            } else if (visual) {       // beside the upload
                final android.content.Context app = getApplicationContext();
                final String blurId = entity.id;
                new Thread(() -> {
                    final String blur = com.callx.app.utils.GroupBlurHash.of(app, uri);
                    if (blur == null) return;
                    pending.blurHash = blur;
                    db.messageDao().updateBlurHash(blurId, blur);
                }, "group-blur").start();
            }
            if (!online) {
                // queued state is shown by the bubble clock icon + OutboxBannerController (no toast)
                com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(GroupChatActivity.this, entity, isHD);
                return;
            }
            // Queue: max 3 concurrent compress+upload chains, paused while offline. The slot is released from the
            // terminal callbacks (finishForegroundMediaUpload / handOffMediaToOutbox).
            groupQueuedKeys.add(key);
            getGroupUploadQueue().enqueue(key, groupCancelledUploadIds, () -> {
                if (!groupQueuedKeys.remove(key)) { groupUploadSlotDone(key); return; }   // handed to outbox on destroy
                runOnUiThread(() -> runForegroundMediaUpload(pending, uri, msgType, resourceType, fileName, isHD));
            });
        });
    }

    /** Group twin of ChatMessageSender#insertLocalPendingMedia: instant local bubble (status uploading), returns its key. */
    private String insertLocalPendingMediaGroup(Message m) {
        final String key = groupMessagesRef.push().getKey();
        if (key == null) return null;
        showLatestForOwnSend();
        m.id = key;
        m.messageId = key;
        m.status = "uploading";
        if (isOnline()) com.callx.app.sync.OfflineOutbox.markForegroundUpload(key);
        ioExecutor.execute(() -> {
            MessageEntity e = modelToEntity(m);
            e.status = "uploading";
            db.messageDao().insertMessage(e);
        });
        return key;
    }

    /** Group twin of ChatMessageSender#markMediaFailed: flips the row to failed (tap-to-retry). */
    private void markGroupMediaFailed(String messageId) {
        if (messageId == null) return;
        groupUploadSlotDone(messageId);
        ioExecutor.execute(() -> db.messageDao().updateStatus(messageId, "failed"));
    }

    /** Online half of uploadAndSend(): compress (image/video) + upload while the local bubble shows its progress ring. */
    private void runForegroundMediaUpload(Message pending, Uri uri, String msgType, String resourceType,
                                          String fileName, boolean isHD) {
        final String key = pending.id;
        final int STAGE_COMPRESS = com.callx.app.conversation.MediaUploadProgressTracker.STAGE_COMPRESS;
        final int STAGE_UPLOAD = com.callx.app.conversation.MediaUploadProgressTracker.STAGE_UPLOAD;
        reportGroupUploadProgress(key, 0, STAGE_COMPRESS, 0);
        if ("video".equals(msgType)) {
            // Video: v21 pipeline — thumbnail + compress + dual Firebase upload
            com.callx.app.utils.VideoQualityPreferences.Quality videoQuality = isHD
                    ? com.callx.app.utils.VideoQualityPreferences.Quality.HD
                    : com.callx.app.utils.VideoQualityPreferences.Quality.STANDARD;
            // v874: display-correct (rotation-aware) ratio, read off-main while compress runs.
            // v1344: uploadAndSend() already read the bounds before the Room insert (pending.mediaWidth/Height) -
            // a second MediaMetadataRetriever pass only runs when that first read found nothing.
            final java.util.concurrent.atomic.AtomicReference<int[]> vidBoundsRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            if (pending.mediaWidth == null || pending.mediaWidth <= 0
                    || pending.mediaHeight == null || pending.mediaHeight <= 0) {
                com.callx.app.utils.AppBgExecutor.execute(() -> vidBoundsRef.set(
                        com.callx.app.utils.VideoCompressor.readDisplayBounds(GroupChatActivity.this, uri)));
            }
            com.callx.app.utils.VideoCompressor.compress(
                    this, uri, videoQuality, new com.callx.app.utils.VideoCompressor.Callback() {

                @Override
                public void onProgress(int percent) {
                    reportGroupUploadProgress(key, percent / 2, STAGE_COMPRESS, percent);
                }

                @Override
                public void onSuccess(com.callx.app.utils.VideoCompressor.Result result) {
                    reportGroupUploadTotalBytes(key, result.compressedBytes);
                    com.callx.app.utils.ShareUploadOnce.video(
                            GroupChatActivity.this, uri.toString(), result, true,
                            new com.callx.app.utils.VideoUploader.UploadCallback() {

                        @Override
                        public void onProgress(int percent) {
                            reportGroupUploadProgress(key, 50 + percent / 2, STAGE_UPLOAD, percent);
                        }

                        @Override
                        public void onSuccess(String thumbUrl, String videoUrl,
                                              int durationMs, int width, int height) {
                            pending.mediaUrl     = videoUrl;
                            pending.thumbnailUrl = thumbUrl;
                            pending.duration     = (long) durationMs;
                            if (result.videoFile != null && videoUrl != null && !videoUrl.isEmpty()) {
                                final java.io.File vf = result.videoFile;
                                com.callx.app.utils.MediaCache.put(GroupChatActivity.this, videoUrl, Uri.fromFile(vf),
                                        () -> com.callx.app.utils.VideoCompressor.safeDelete(vf));
                            }
                            com.callx.app.utils.VideoCompressor.safeDelete(result.thumbFile);
                            int[] vb = vidBoundsRef.get();
                            if (vb != null && vb[0] > 0 && vb[1] > 0) {
                                pending.mediaWidth  = vb[0];
                                pending.mediaHeight = vb[1];
                            }
                            finishForegroundMediaUpload(pending, "🎬 Video");
                        }

                        @Override
                        public void onError(Exception e) {
                            com.callx.app.utils.VideoCompressor.safeDelete(result.videoFile);
                            com.callx.app.utils.VideoCompressor.safeDelete(result.thumbFile);
                            handOffMediaToOutbox(pending, e != null ? e.getMessage() : null);
                        }
                    });
                }

                @Override
                public void onError(Exception e) {
                    android.util.Log.w("GroupChat", "Video compress failed, fallback", e);
                    uploadRawForeground(pending, uri, msgType, resourceType, fileName);
                }
            });
            return;
        }

        if ("image".equals(msgType)) {
            // v1135: single photos were uploaded at full camera size; same Standard/HD compression as albums + 1:1.
            com.callx.app.utils.ImageCompressor.compress(this, uri, isHD,
                new com.callx.app.utils.ImageCompressor.Callback() {
                    @Override public void onSuccess(com.callx.app.utils.ImageCompressor.Result r) {
                        if ((pending.mediaWidth == null || pending.mediaWidth <= 0) && r.fullWidth > 0
                                && r.fullHeight > 0) {
                            pending.mediaWidth = r.fullWidth;      // receivers size the bubble before the image loads
                            pending.mediaHeight = r.fullHeight;
                        }
                        uploadRawForeground(pending, Uri.fromFile(r.fullFile), msgType, resourceType, fileName);
                    }
                    @Override public void onError(Exception e) {
                        android.util.Log.w("GroupChat", "Image compress failed, uploading original", e);
                        uploadRawForeground(pending, uri, msgType, resourceType, fileName);
                    }
                });
            return;
        }
        uploadRawForeground(pending, uri, msgType, resourceType, fileName);
    }

    /** Straight Cloudinary upload for the local-first bubble (file / audio / image / video-compress fallback). */
    private void uploadRawForeground(Message pending, Uri uploadUri, String msgType,
                                     String resourceType, String fileName) {
        final String key = pending.id;
        final int STAGE_UPLOAD = com.callx.app.conversation.MediaUploadProgressTracker.STAGE_UPLOAD;
        long wireBytes = 0;
        if ("file".equals(uploadUri.getScheme()) && uploadUri.getPath() != null) {
            wireBytes = new java.io.File(uploadUri.getPath()).length();
        } else if (pending.fileSize != null && pending.fileSize > 0) {
            wireBytes = pending.fileSize;
        }
        reportGroupUploadTotalBytes(key, wireBytes);
        reportGroupUploadProgress(key, 0, STAGE_UPLOAD, 0);
        com.callx.app.utils.ShareUploadOnce.cloudinary(this, pending.mediaLocalPath, uploadUri,
                "callx/" + msgType, resourceType,
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onProgress(int percent) {
                        reportGroupUploadProgress(key, percent, STAGE_UPLOAD, percent);
                    }
                    @Override public void onSuccess(CloudinaryUploader.Result r) {
                        pending.mediaUrl = r.secureUrl;
                        pending.imageUrl = "image".equals(msgType) ? r.secureUrl : null;
                        pending.fileName = fileName;
                        if (r.bytes != null) pending.fileSize = r.bytes;   // else keeps the local size read earlier
                        if (r.durationMs != null) pending.duration = r.durationMs;   // v1252: never wipe the locally probed duration
                        if ("image".equals(msgType) && "file".equals(uploadUri.getScheme()) && uploadUri.getPath() != null
                                && !uploadUri.toString().equals(pending.mediaLocalPath)
                                && r.secureUrl != null && !r.secureUrl.isEmpty()) {
                            // compressed temp = local cache file of the uploaded url: the bubble flips local -> remote with no reload
                            // v1344: the cache copy runs in parallel with the send (it used to gate it). The sender's bubble keeps
                            // showing its local original meanwhile (MessagePagingAdapter useLocalSent), so no reload either way.
                            final java.io.File tmp = new java.io.File(uploadUri.getPath());
                            com.callx.app.utils.MediaCache.put(GroupChatActivity.this, r.secureUrl, uploadUri, tmp::delete);
                        }
                        finishForegroundMediaUpload(pending, mediaPreview(msgType, fileName));
                    }
                    @Override public void onError(String err) {
                        handOffMediaToOutbox(pending, err);
                    }
                });
    }

    /** Upload done: the SAME id goes through the normal send pipeline (Room pending -> RTDB -> metadata -> push). */
    private void finishForegroundMediaUpload(Message pending, String preview) {
        final String key = pending.id;
        groupUploadSlotDone(key);
        com.callx.app.sync.OutboxProgressBus.finish(key);
        com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(key);
        sendSerialExecutor.execute(() -> persistAndDispatchOnWorker(pending, key, preview, isOnline()));
    }

    /** In-process upload failed: let the outbox worker retry it (backoff, banner, tap-to-retry all come with it). */
    private void handOffMediaToOutbox(Message pending, String err) {
        final String key = pending.id;
        groupUploadSlotDone(key);
        com.callx.app.sync.OutboxProgressBus.finish(key);
        com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(key);
        ioExecutor.execute(() -> {
            MessageEntity e = db.messageDao().getMessageById(key);
            if (e == null) return;   // bubble was deleted meanwhile
            com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(GroupChatActivity.this, e);
        });
        runOnUiThread(() -> Toast.makeText(GroupChatActivity.this,
                "Upload fail — auto retry hoga" + (err != null && !err.isEmpty() ? " (" + err + ")" : ""),
                Toast.LENGTH_SHORT).show());
    }

    /**
     * v1135: process death mid-upload leaves "uploading" rows with no outbox op (the in-process upload died with
     * the process). Re-queue them so they resume instead of spinning forever. Rows still owned by a live
     * foreground upload or by the queue are left alone.
     */
    private void resumeOrphanedUploads() {
        ioExecutor.execute(() -> {
            try {
                java.util.List<MessageEntity> stuck = db.messageDao().getUploadingMessages(groupId);
                if (stuck == null || stuck.isEmpty()) return;
                for (MessageEntity e : stuck) {
                    if (com.callx.app.sync.OfflineOutbox.isForegroundUpload(e.id)) continue;
                    if (db.outboxOperationDao().countPendingSendFor(e.id) > 0) continue;
                    if (e.mediaLocalPath == null || e.mediaLocalPath.isEmpty()) {
                        db.messageDao().updateStatus(e.id, "failed");
                        continue;
                    }
                    com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(getApplicationContext(), e);
                }
            } catch (Exception ex) {
                android.util.Log.w(TAG, "resumeOrphanedUploads failed", ex);
            }
        });
    }

    /** Tap-to-retry on a failed bubble: media still missing a url goes to the upload queue, else just re-send. */
    private void retryGroupMessage(Message m) {
        final String id = m == null ? null : (m.id != null ? m.id : m.messageId);
        if (id == null) return;
        ioExecutor.execute(() -> {
            MessageEntity e = db.messageDao().getMessageById(id);
            if (e == null) return;
            final boolean needsUpload = e.mediaLocalPath != null && !e.mediaLocalPath.isEmpty()
                    && (e.mediaUrl == null || e.mediaUrl.isEmpty()
                    || (e.voiceLocalPath != null && !e.voiceLocalPath.isEmpty()
                        && (e.voiceUrl == null || e.voiceUrl.isEmpty())));
            if (needsUpload) {
                db.messageDao().updateStatus(id, "uploading");
                com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(getApplicationContext(), e);
            } else {
                com.callx.app.sync.OfflineOutbox.retry(getApplicationContext(), e);
            }
        });
    }

    private static String mediaPreview(String type, String fileName) {
        switch (type) {
            case "image": return "📷 Photo";
            case "video": return "🎬 Video";
            case "audio": return com.callx.app.utils.AudioKind.isMusic("audio", null, fileName)
                    ? "🎵 " + com.callx.app.utils.AudioKind.title(fileName) : "🎤 Voice";
            case "file":  return "📎 " + (fileName != null ? fileName : "File");
            default:      return "Media";
        }
    }

    /**
     * Photo + voice caption, local-first: the bubble appears at once (online and offline). Online, photo and
     * voice upload in parallel; whatever fails is handed to the outbox worker, which uploads only the missing part.
     */
    private void uploadGroupImageWithVoice(Uri imageUri, String caption, Uri voiceUri, long voiceDurationMs) {
        if (sendPermissionAdminsOnly && !isAdmin) {
            Toast.makeText(this, "Only admins can send messages in this group", Toast.LENGTH_SHORT).show();
            return;
        }
        final String key = groupMessagesRef.push().getKey();
        if (key == null) return;
        showLatestForOwnSend();
        final boolean online = isOnline();
        final Message m = buildOutgoing();
        m.id = key;
        m.messageId = key;
        m.type = "image";
        m.mediaLocalPath = imageUri.toString();
        m.mediaResourceType = "image";
        m.voiceLocalPath = voiceUri.toString();
        m.voiceDuration = voiceDurationMs > 0 ? voiceDurationMs : null;
        if (caption != null && !caption.isEmpty()) { m.text = caption; m.caption = caption; }
        clearReply();
        if (online) com.callx.app.sync.OfflineOutbox.markForegroundUpload(key);

        ioExecutor.execute(() -> {
            final int[] b = groupLocalMediaBounds(imageUri, false);
            if (b != null && b[0] > 0 && b[1] > 0) { m.mediaWidth = b[0]; m.mediaHeight = b[1]; }
            MessageEntity entity = modelToEntity(m);
            entity.status = "uploading";
            db.messageDao().insertMessage(entity);
            if (!online) {
                com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(getApplicationContext(), entity);
                return;
            }
            runOnUiThread(() -> uploadGroupImageAndVoice(m, imageUri, voiceUri));
        });
    }

    private void uploadGroupImageAndVoice(Message m, Uri imageUri, Uri voiceUri) {
        final String key = m.id;
        final int stage = com.callx.app.conversation.MediaUploadProgressTracker.STAGE_UPLOAD;
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(2);
        final Runnable maybeFinish = () -> {
            if (remaining.decrementAndGet() != 0) return;
            if (m.mediaUrl != null && m.voiceUrl != null) {
                finishForegroundMediaUpload(m, "\uD83D\uDCF7\uD83C\uDFA4 Photo");
                return;
            }
            // Save whichever half succeeded, then let the worker upload the rest.
            com.callx.app.sync.OutboxProgressBus.finish(key);
            progressGateClear(key);
            ioExecutor.execute(() -> {
                MessageEntity e = db.messageDao().getMessageById(key);
                com.callx.app.sync.OfflineOutbox.unmarkForegroundUpload(key);
                if (e == null) return;
                e.mediaUrl = m.mediaUrl;
                e.voiceUrl = m.voiceUrl;
                db.messageDao().insertMessage(e);
                com.callx.app.sync.OfflineOutbox.enqueueMediaUpload(getApplicationContext(), e);
            });
        };

        final java.util.concurrent.atomic.AtomicReference<java.io.File> tmpRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final CloudinaryUploader.UploadCallback imgCb = new CloudinaryUploader.UploadCallback() {
            @Override public void onProgress(int percent) {
                reportGroupUploadProgress(key, percent, stage, percent);
            }
            @Override public void onSuccess(CloudinaryUploader.Result r) {
                m.mediaUrl = r.secureUrl;
                m.imageUrl = r.secureUrl;
                m.fileSize = r.bytes;
                final java.io.File tmp = tmpRef.get();
                if (tmp != null && r.secureUrl != null && !r.secureUrl.isEmpty()) {
                    com.callx.app.utils.MediaCache.put(GroupChatActivity.this, r.secureUrl, Uri.fromFile(tmp), tmp::delete);
                }
                maybeFinish.run();
            }
            @Override public void onError(String err) {
                final java.io.File tmp = tmpRef.get();
                if (tmp != null) tmp.delete();
                maybeFinish.run();
            }
        };
        com.callx.app.utils.ImageCompressor.compress(this, imageUri, false,
                new com.callx.app.utils.ImageCompressor.Callback() {
                    @Override public void onSuccess(com.callx.app.utils.ImageCompressor.Result r) {
                        tmpRef.set(r.fullFile);
                        CloudinaryUploader.upload(GroupChatActivity.this, Uri.fromFile(r.fullFile), "callx/image", "image", imgCb);
                    }
                    @Override public void onError(Exception e) {
                        CloudinaryUploader.upload(GroupChatActivity.this, imageUri, "callx/image", "image", imgCb);
                    }
                });

        CloudinaryUploader.upload(this, voiceUri, "callx/voice_caption", "raw", FileUtils.fileName(this, voiceUri),
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onSuccess(CloudinaryUploader.Result r) {
                        m.voiceUrl = r.secureUrl;
                        maybeFinish.run();
                    }
                    @Override public void onError(String err) {
                        android.util.Log.w("GroupChat", "Voice caption upload failed, handing to outbox: " + err);
                        maybeFinish.run();
                    }
                });
    }

    // ── Voice recording — press & hold, WhatsApp style ──────────────────────
    // Same behaviour as the 1:1 chat screen (see ChatMediaController):
    // ACTION_DOWN on the mic starts recording immediately (permission
    // permitting). The first ~12dp of drag is a deadzone; past that the
    // gesture commits to ONE axis — LEFT past the cancel threshold discards
    // the recording mid-drag, UP past the lock threshold locks it hands-free
    // so Delete/Send buttons take over. Releasing with neither triggered
    // sends the recording as-is (this is what makes a plain quick tap record
    // + send a short clip — same as WhatsApp, not a bug).

    private void scheduleGroupCurrentText() {
        String text = binding.etMessage.getText().toString().trim();
        getGroupScheduledController().showSchedulePicker(text, () -> {
            binding.etMessage.setText("");
            clearReply();
        });
    }

    @Override
    public void onRequestPermissionsResult(int req, @NonNull String[] perms, @NonNull int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_AUDIO && res.length > 0 && res[0] != PackageManager.PERMISSION_GRANTED) {
            com.callx.app.utils.PermissionSettingsDialog.showIfBlocked(this, perms[0], "Microphone");
        }
        // Original press gesture is gone by the time the permission dialog
        // resolves — closest equivalent is to start recording straight away
        // (user taps mic again for the full hold gesture next time).
        if (req == REQ_AUDIO && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            voice.onAudioPermissionGranted();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (contactShareController  != null && contactShareController.handleResult(requestCode, resultCode, data))  return;
        if (locationShareController != null && locationShareController.handleResult(requestCode, resultCode, data)) return;
    }

    // ─────────────────────────────────────────────────────────────────────
    // MENU
    // ─────────────────────────────────────────────────────────────────────

    @Override public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, R.id.menu_group_info, 0, "ℹ Group Info")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        menu.add(0, R.id.menu_group_settings, 1, "⚙ Group Settings")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        menu.add(0, R.id.action_search, 2, "🔍 Search Messages")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        menu.add(0, R.id.menu_invite, 3, "🔗 Invite Link")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        menu.add(0, R.id.menu_starred, 3, "⭐ Starred Messages")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        menu.add(0, R.id.action_chat_customization, 4, "🎨 Chat Customization")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        menu.add(0, R.id.action_chat_privacy, 5, "🛡 Chat Privacy")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        menu.add(0, R.id.action_display_mode, 6, "🖥️ Display Mode")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        if (isAdmin) {
            menu.add(0, R.id.menu_admin_panel, 4, "👑 Admin Panel")
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        }
        if (canEditGroupInfo()) {
            menu.add(0, R.id.menu_rename, 5, "✏ Rename Group")
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        }
        return true;
    }

    // Topics shortcut — opens GroupTopicsActivity for this group
    private void openTopics() {
        Intent i = new Intent(this, GroupTopicsActivity.class);
        i.putExtra(GroupTopicsActivity.EXTRA_GROUP_ID,   groupId);
        i.putExtra(GroupTopicsActivity.EXTRA_GROUP_NAME, groupName);
        startActivity(i);
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        if (handleGroupMenuAction(item.getItemId())) return true;
        return super.onOptionsItemSelected(item);
    }

    /** v942: single action table shared by the ⋮ popup and the legacy options-menu path. */
    private boolean handleGroupMenuAction(int id) {
        if (id == R.id.menu_group_voice_call) { startGroupCall(false); return true; }
        if (id == R.id.menu_group_video_call) { startGroupCall(true);  return true; }
        if (id == R.id.menu_group_info) {
            Intent i = new Intent(this, GroupInfoActivity.class);
            i.putExtra(GroupInfoActivity.EXTRA_GROUP_ID,   groupId);
            i.putExtra(GroupInfoActivity.EXTRA_GROUP_NAME, groupName);
            startActivity(i); return true;
        }
        if (id == R.id.menu_group_settings) {
            Intent i = new Intent(this, GroupSettingsActivity.class);
            i.putExtra(GroupSettingsActivity.EXTRA_GROUP_ID,   groupId);
            i.putExtra(GroupSettingsActivity.EXTRA_GROUP_NAME, groupName);
            startActivity(i); return true;
        }
        if (id == R.id.action_search) {
            ensureSearchController().openSearch();
            return true;
        }
        if (id == R.id.menu_invite)      { shareInviteLink(); return true; }
        if (id == R.id.menu_starred) {
            starredController.openManageList();
            return true;
        }
        if (id == R.id.menu_admin_panel) { if (isAdmin) showAdminPanel(); return true; }
        if (id == R.id.menu_rename)      { if (canEditGroupInfo()) renameGroup(); return true; }
        if (id == R.id.menu_bot_settings && isAdmin) {
            Intent botI = new Intent(this, com.callx.app.bots.BotSettingsActivity.class);
            botI.putExtra(com.callx.app.bots.BotSettingsActivity.EXTRA_GROUP_ID,   groupId);
            botI.putExtra(com.callx.app.bots.BotSettingsActivity.EXTRA_GROUP_NAME, groupName);
            startActivity(botI);
            return true;
        }
        if (id == R.id.action_export_chat) {
            if (exportController != null) exportController.showExportSheet();
            return true;
        }
        if (id == R.id.action_chat_backup) {
            Intent backupI = new Intent(this, ChatBackupActivity.class);
            backupI.putExtra(ChatBackupActivity.EXTRA_GROUP_ID,  groupId);
            backupI.putExtra(ChatBackupActivity.EXTRA_CHAT_NAME, groupName);
            startActivity(backupI);
            return true;
        }
        if (id == R.id.action_chat_customization) { showChatCustomizationMenu(); return true; }
        if (id == R.id.action_edit_wallpaper) {
            android.content.Intent wi = com.callx.app.chat.bubblecolor.BubblePreviewActivity.editWallpaperIntent(this, groupId);
            if (wi != null) startActivity(wi);
            return true;
        }
        if (id == R.id.action_chat_privacy) { showGroupChatPrivacySheet(); return true; }
        if (id == R.id.action_display_mode) { showChatDisplayModePicker(); return true; }
        return false;
    }

    // ─────────────────────────────────────────────────────────────────────
    // CHAT DISPLAY MODE (Immersive vs Normal) — mirrors Reels-tab toggle,
    // shared ChatDisplayModePrefs + ChatDisplayModeBottomSheet with 1:1 chat.
    // ─────────────────────────────────────────────────────────────────────

    /** Applies the currently saved display mode (immersive or normal) to this window. */
    private void applyChatDisplayMode() {
        boolean immersive = com.callx.app.utils.ChatDisplayModePrefs.isImmersiveMode(this);
        com.callx.app.utils.ImmersiveModeUtils.applyMode(this, immersive);
        // v1475: Normal mode = classic static solid header bar; Immersive (full screen) = floating capsule (unchanged).
        if (binding != null) com.callx.app.chat.ui.ChatHeaderMode.apply(
                binding.toolbar, binding.rvMessages, binding.llFloatingBottomStack,
                binding.tvStickyDateHeader, !immersive);
    }

    /** Shown once — the very first time the user ever opens a chat. Not cancelable. */
    private void showChatDisplayModeFirstVisitChooser() {
        if (isFinishing() || isDestroyed()) return;
        com.callx.app.chat.ui.ChatDisplayModeBottomSheet sheet =
            com.callx.app.chat.ui.ChatDisplayModeBottomSheet.newInstance(
                com.callx.app.utils.ChatDisplayModePrefs.MODE_IMMERSIVE, true);
        sheet.show(getSupportFragmentManager(), com.callx.app.chat.ui.ChatDisplayModeBottomSheet.TAG);
    }

    /** Reopened anytime afterwards from the 3-dot menu's "Display Mode" item. */
    private void showChatDisplayModePicker() {
        String current = com.callx.app.utils.ChatDisplayModePrefs.getMode(this);
        com.callx.app.chat.ui.ChatDisplayModeBottomSheet sheet =
            com.callx.app.chat.ui.ChatDisplayModeBottomSheet.newInstance(current, false);
        sheet.show(getSupportFragmentManager(), com.callx.app.chat.ui.ChatDisplayModeBottomSheet.TAG);
    }

    /** ChatDisplayModeBottomSheet.OnModeSelectedListener — user picked a mode. */
    @Override
    public void onChatModeSelected(String mode) {
        com.callx.app.utils.ChatDisplayModePrefs.setMode(this, mode);
        com.callx.app.utils.ChatDisplayModePrefs.markAsked(this);
        applyChatDisplayMode();
    }

    private void showGroupChatPrivacySheet() {
        com.callx.app.chat.ui.ChatPrivacyBottomSheet sheet =
                com.callx.app.chat.ui.ChatPrivacyBottomSheet.newInstance(
                        groupId, true, groupName != null ? groupName : "Group");
        sheet.show(getSupportFragmentManager(),
                com.callx.app.chat.ui.ChatPrivacyBottomSheet.TAG);
    }

    // ── Apply Chat Screen Theme ───────────────────────────────────────────
    private void applyScreenTheme() {
        com.callx.app.utils.ChatThemeManager mgr =
                com.callx.app.utils.ChatThemeManager.get(this);

        android.view.View toolbar   = binding.toolbar;
        android.view.View chatRoot  = binding.getRoot();
        android.view.View inputRow  = binding.cvInputCapsule;
        android.view.View replyAccent =
                binding.getRoot().findViewById(R.id.view_reply_accent);

        android.view.View replyName =
                binding.getRoot().findViewById(R.id.tv_reply_bar_name);
        if (replyName instanceof TextView) {
            ((TextView) replyName).setTextColor(mgr.getPrimaryColor());
        }

        mgr.applyScreenTheme(
                toolbar,
                chatRoot,
                inputRow,
                binding.fabBackToLatest,
                replyAccent);

        // Icon-bar merge: mic/send are now painted inside the single
        // ChatIconBarView, so the accent is applied via setAccentColor()
        // instead of swapping a GradientDrawable background on separate
        // btnSend/btnMic ImageButtons.
        binding.chatIconBar.setAccentColor(
                com.callx.app.chat.ui.ChatIconBarView.accentFor(this));

        // Apply wallpaper
        applyWallpaper();
    }

    // ── Wallpaper apply ───────────────────────────────────────────────────
    private void applyWallpaper() {
        // v1072: shared painter (same as 1:1 chat)
        com.callx.app.chat.ui.WallpaperApplier.apply(this, binding.ivChatWallpaper, groupId);
    }

    // ── Chat Customization submenu — change / solid color / remove ───────
    private void showChatCustomizationMenu() {
        com.callx.app.chat.ui.ChatCustomizationBottomSheet sheet =
                com.callx.app.chat.ui.ChatCustomizationBottomSheet.newInstance();
        sheet.setOnOptionSelectedListener(option -> {
            if (option == com.callx.app.chat.ui.ChatCustomizationBottomSheet.OPTION_WALLPAPER) {
                showWallpaperPicker();
            } else if (option == com.callx.app.chat.ui.ChatCustomizationBottomSheet.OPTION_SOLID_COLOR) {
                com.callx.app.utils.ChatWallpaperColorPicker.pick(this, color ->
                        startActivity(com.callx.app.chat.bubblecolor.BubblePreviewActivity
                                .wallpaperColorIntent(this, color, groupId)));
            } else if (option == com.callx.app.chat.ui.ChatCustomizationBottomSheet.OPTION_REMOVE) {
                com.callx.app.utils.ChatWallpaperManager wm = com.callx.app.utils.ChatWallpaperManager.get(this);
                wm.clearWallpaper(groupId);
                wm.clearGlobalWallpaper();
                applyWallpaper();
                android.widget.Toast.makeText(this, "Wallpaper removed", android.widget.Toast.LENGTH_SHORT).show();
            }
        });
        sheet.setOnAvatarsToggledListener(() -> {
            if (pagingAdapter != null) pagingAdapter.onAvatarSettingChanged();
        });
        sheet.show(getSupportFragmentManager(), com.callx.app.chat.ui.ChatCustomizationBottomSheet.TAG);
    }

    // ── Wallpaper Picker ──────────────────────────────────────────────────
    private void showWallpaperPicker() {
        wallpaperPicker.launch("image/*");
    }






    private int dp(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density);
    }
}
