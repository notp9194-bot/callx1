package com.callx.app.conversation;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MediatorLiveData;
import androidx.lifecycle.Transformations;
import androidx.paging.Pager;
import androidx.paging.PagingConfig;
import androidx.paging.PagingData;
import androidx.paging.PagingDataTransforms;
import androidx.paging.PagingLiveData;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;
import com.callx.app.cache.CacheManager;
import com.callx.app.cache.LastMessagesCache;
import com.callx.app.cache.LastMessagesDiskCache;
import com.callx.app.chat.R;
import com.callx.app.chat.analytics.ReplyAnalyticsTracker;
import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.chat.gesture.SwipeReplyHandler;
import com.callx.app.chat.performance.SwipeOptimizer;
import com.callx.app.chat.reply.ReplyController;
import com.callx.app.chat.reply.ReplyDataMapper;
import com.callx.app.chat.ui.ChatLazyViewUtils;
import com.callx.app.chat.ui.GifAwareEditText;
import com.callx.app.chat.ui.MessageHighlightAnimator;
import com.callx.app.conversation.controllers.ChatActivityDelegate;
import com.callx.app.conversation.controllers.ChatBlockController;
import com.callx.app.conversation.controllers.ChatEmojiBurstController;
import com.callx.app.conversation.controllers.ChatLiveTypingController;
import com.callx.app.conversation.controllers.ChatMediaController;
import com.callx.app.conversation.controllers.ChatMessageSender;
import com.callx.app.conversation.controllers.ChatPinController;
import com.callx.app.conversation.controllers.ChatPollController;
import com.callx.app.conversation.controllers.ChatStarredController;
import com.callx.app.conversation.controllers.ChatReactionController;
import com.callx.app.conversation.controllers.MessageEditHistoryController;
import com.callx.app.conversation.controllers.ChatPresenceController;
import com.callx.app.conversation.controllers.ChatPlaybackPresenceController;
import com.callx.app.conversation.controllers.RecordingPreviewController;
import com.callx.app.conversation.controllers.ChatScheduledSendController;
import com.callx.app.conversation.controllers.ChatViewOnceController;
import com.callx.app.conversation.controllers.ChatScreenshotNotifier;
import com.callx.app.conversation.controllers.ChatSearchController;
import com.callx.app.conversation.controllers.ChatThemeController;
import com.callx.app.conversation.controllers.ChatExportController;
import com.callx.app.group.ChatBackupActivity;
import com.callx.app.conversation.controllers.ChatContactShareController;
import com.callx.app.conversation.controllers.ChatLocationShareController;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.db.paging.MessageCursor;
import com.callx.app.models.Message;
import com.callx.app.repository.ChatRepository;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.ChatIoExecutor;
import com.callx.app.utils.ChatPresenceRepo;
import com.callx.app.utils.AdaptiveChatScrollPolicy;
import com.google.android.material.snackbar.Snackbar;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.ChildEventListener;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.Query;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * ChatActivity — 1:1 chat screen coordinator.
 *
 * All heavy logic is delegated to controller classes:
 *   • ChatBlockController    — block / perma-block / unblock-joy / special-request
 *   • ChatPresenceController — typing, online-status, in-chat-screen presence, mute, mark-read
 *   • ChatPlaybackPresenceController — "listening…/watching…" badge while partner plays a voice note/video
 *   • ChatPinController      — pin / unpin
 *   • MessageEditHistoryController — edit message text + view prior versions
 *   • ChatScheduledSendController — schedule a message to auto-send later (WorkManager)
 *   • ChatSearchController   — in-chat search
 *   • ChatThemeController    — theme, wallpaper, customization, privacy dialogs
 *   • ChatMediaController    — media pickers, upload, camera, GIF, voice
 *   • ChatMessageSender      — local-first send, Firebase push, pending retry
 *
 * Architecture:
 *   Firebase RT DB ──ChildEventListener──► Room DB ──explicit current-chat refresh──► PagingSource
 *   Pager<MessageCursor, MessageEntity> (keyset) ──LiveData──► PagingAdapter ──► RecyclerView
 */
public class ChatActivity extends AppCompatActivity implements ChatActivityDelegate,
        com.callx.app.conversation.info.MessageInfoBottomSheet.HostRecyclerPauseListener,
        com.callx.app.chat.ui.ChatDisplayModeBottomSheet.OnModeSelectedListener {

    // ── Constants ──────────────────────────────────────────────────────────
    private static final String TAG           = "ChatActivity";
    // ── TELEGRAM+WHATSAPP HYBRID APPROACH ─────────────────────────────────
    // Telegram: Smaller page sizes (15), aggressive prefetch (snap loading)
    // WhatsApp: Smart DiffUtil payloads, hardware acceleration during scroll
    // Result: Smooth 1000+ messages without lag or flicker
    //
    // PAGE_SIZE=15 (was 20) — smaller chunks = less DiffUtil work per scroll
    //   Telegram loads ~10-15 msgs per page, this matches that aggressive pattern
    // PREFETCH_DIST=30 (was 15) — 2x PAGE_SIZE. Telegram prefetches at ~1x page
    //   size, so a fast fling can still outrun the DB query and hit a real
    //   loading gap. Doubling the distance means Room's PagingSource query
    //   for the next page fires while the user is still ~2 pages away from
    //   the edge, giving Room's ioExecutor a full page-load's worth of extra
    //   head start to finish before the RecyclerView actually needs it —
    //   the load latency is fully hidden even on a hard fling.
    // INITIAL_LOAD=20 — matches the persisted last-message snapshot, so the
    // warm generation and the first Room generation have the same window.
    private static final int    PAGE_SIZE     = 15;
    private static final int    PREFETCH_DIST = 30;
    private static final int    INITIAL_LOAD  = 20;
    // v1228: Paging's own first page. INITIAL_LOAD (20) is also the Room warm fetch / Firebase limitToLast size, so it stays;
    // but with PREFETCH_DIST=30 a 20-row first page made Paging chain-load 15+15+16 more rows right after open (log: 22 -> 37 -> 52 -> 68,
    // 3 diffs + binds in ~250 ms). One bigger first page (>= prefetch + visible rows) replaces that chain with a single insert.
    private static final int    PAGING_INITIAL_LOAD = 45;
    // PERF: bounded paging window so a very long scroll-back doesn't keep growing pages/layouts.
    // Must stay >= PAGE_SIZE + 2*PREFETCH_DIST (=75) and above the keyset source's 400-row
    // anchored-refresh window (MAX_PRESERVED_BEFORE_CONTEXT) so a refresh never trims itself.
    private static final int    MAX_PAGED_ITEMS = 600;
    /** v1407/v1408: separator generators and the model field read run inline on the collecting thread instead of
     *  hopping to ioExecutor and back per row. Models are built by the paging source on its load thread. */
    private static final Executor DIRECT_EXECUTOR = Runnable::run;
    private static final int    MAX_MESSAGE_LENGTH = 4000;
    // Threshold above which the send button shows a "Send as Text / Send as
    // .txt file" choice instead of immediately pushing the message — mirrors
    // the same GifAwareEditText.PASTE_AS_FILE_THRESHOLD_CHARS prompt that
    // fires on large pastes, but now also triggered for typed long messages.
    private static final int    LARGE_MSG_SEND_THRESHOLD = 500;

    // Share intents can be delivered more than once while an Activity is
    // recreated. Compile the regexes once and cache repeated share payloads.
    private static final java.util.regex.Pattern FIRST_HTTP_URL_PATTERN =
            java.util.regex.Pattern.compile("https?://[^\\s]+");
    private static final java.util.regex.Pattern SHARED_USERNAME_PATTERN =
            java.util.regex.Pattern.compile("@([A-Za-z0-9._]+)");
    private static final android.util.LruCache<String, String> FIRST_URL_CACHE =
            new android.util.LruCache<>(64);
    private static final String NO_URL_CACHE_VALUE = "";

    // ── View binding ───────────────────────────────────────────────────────
    private ActivityChatBinding binding;

    // ── Chat identifiers ───────────────────────────────────────────────────
    private String chatId;
    private String partnerUid;

    // ── Header story ring dedupe (mirrors HomeFragment's post-row ring
    //    guard) — StatusCacheManager.hasStatus()/hasUnseen() are cheap but
    //    this skips even that + the ImageView calls entirely when nothing
    //    changed since the last bind (e.g. repeated onResume/listener ticks
    //    while the chat stays open). ─────────────────────────────────────
    private String lastHeaderRingUid;
    private int lastHeaderRingState = -1;
    private boolean headerRingRegistered;

    // WHATSAPP-LEVEL SELF-HEAL: fires when E2EEncryptionManager completes a
    // fresh handshake with partnerUid, so any of THEIR messages already
    // stuck on DECRYPT_FAILED_MARKER in Room get re-fetched and retried
    // instead of staying stuck forever. Registered in onCreate(), removed
    // in onDestroy() — see redecryptStuckMessagesFrom().
    private com.callx.app.utils.E2EEncryptionManager.SessionHealedListener sessionHealedListener;
    private String partnerName;
    private String partnerPhoto;
    private String partnerThumb;
    // PERF (single-fetch guard): see fetchPartnerProfileOnce() — ensures the
    // partner's Firebase node is read at most once per chat open for the
    // header-avatar fallback.
    private boolean partnerNodeSingleFetchDone = false;
    private String currentUid;
    // Embeddable quote thumbnail for the active reply (lazy, see ReplyThumbLoader / activateReplyDirect / buildOutgoing).
    private com.callx.app.chat.reply.ReplyThumbLoader replyThumbLoader;
    private com.callx.app.chat.reply.ReplyThumbLoader replyThumbLoader() {
        if (replyThumbLoader == null) replyThumbLoader = new com.callx.app.chat.reply.ReplyThumbLoader(this);
        return replyThumbLoader;
    }
    private String currentName;

    // ── State flags ────────────────────────────────────────────────────────
    private boolean isMuted               = false;
    private boolean isBlocked             = false;
    private boolean isRecording           = false;
    private boolean partnerPermaBlockedMe = false;
    private boolean iPermaBlockedPartner  = false;

    // ── Paging 3 ──────────────────────────────────────────────────────────
    private MessagePagingAdapter pagingAdapter;
    private AdaptiveChatScrollPolicy messageScrollPolicy;
    private int lastAdaptivePrefetchCount = -1;
    private int lastAdaptiveCacheSize = -1;
    // BUG FIX (WhatsApp-level theme switch): system light↔dark toggle used
    // to destroy+recreate this entire Activity (fresh Firebase listeners,
    // adapter rebuild, scroll-jump/flicker) because "uiMode" wasn't in the
    // manifest's configChanges — only orientation/screenSize/keyboardHidden
    // were handled that way. Tracked here so onConfigurationChanged (now
    // also called for uiMode) can tell a REAL night-mode flip apart from
    // some other config change and only then run the in-place re-theme
    // below, instead of doing it on every callback.
    private int lastUiNightMode;
    private boolean isViewOnceModeOn = false;
    /** Feature 2: expiry duration chosen by sender (0 = no expiry). */
    private long selectedViewOnceExpiryMs = 0L;
    /** Feature 1: track active view-once dialog so onPause() can auto-dismiss it. */
    private android.app.Dialog activeViewOnceDialog = null;
    private AppDatabase          db;
    // PERF FIX: 2 → 4. On chat open, getMessageCount / getLastSyncTimestamp /
    // LastMessagesCache-seeding all queue on this pool; 2 threads was enough
    // to serialize them on low-end devices and add visible delay.
    // PERF FIX: was `Executor` backed by newFixedThreadPool(4) with NO
    // shutdown() anywhere — every ChatActivity open (tap into a chat, back
    // out, tap another — completely normal WhatsApp-style usage) spun up 4
    // brand-new live threads that were never released. Over a session of
    // opening even 15-20 chats that's 60-80 leaked non-daemon threads
    // sitting in memory (~1MB stack each) and competing for CPU scheduling
    // app-wide — degrading the chat LIST's scroll performance and every
    // later chat screen's load time too, not just this one. Typed as
    // WHATSAPP-STYLE FIX: was its own per-Activity `newFixedThreadPool(4)`,
    // created in onCreate() and shutdown() in onDestroy(). Every chat opened
    // and closed spun up and tore down 4 threads — wasteful, and the tear-down
    // is exactly what caused the RejectedExecutionException crash fixed
    // above (a delayed task racing onDestroy()'s shutdown() call). Now backed
    // by ChatIoExecutor — one shared, app-lifetime pool reused by every
    // ChatActivity/GroupChatActivity instance, same idiom as AppBgExecutor /
    // UiCriticalReadExecutor elsewhere in the app. Never shut down by this
    // Activity, so that whole crash class is structurally impossible now,
    // not just guarded against.
    private final Executor ioExecutor = ChatIoExecutor.get();

    // PERF FIX (ultra-opt pass v2): E2eeDecryptExecutor is now sharded by
    // partnerUid (see its class doc) instead of one global thread — every
    // decrypt task queued from this Activity's listeners below is for THIS
    // chat's partnerUid, so forPartner(partnerUid) pins them all to the one
    // FIFO bucket that partner's ratchet requires, while chats open for
    // OTHER partners (another ChatActivity, a SmallWindow overlay, an FCM
    // background decrypt) run on a different bucket instead of queueing
    // behind this one. Resolved lazily (not at field-init time) because
    // partnerUid isn't known yet until onCreate()/intent extras are read.
    private Executor e2eeDecryptExecutor;

    private Executor e2eeDecryptExecutor() {
        if (e2eeDecryptExecutor == null) {
            e2eeDecryptExecutor = com.callx.app.utils.E2eeDecryptExecutor.forPartner(partnerUid);
        }
        return e2eeDecryptExecutor;
    }

    // NOTE (history): this fix originally guarded against
    // ioExecutor.shutdown() racing a delayed post, which was the actual
    // crash cause. ioExecutor is now ChatIoExecutor's shared, never-shut-down
    // pool (see field above), so that specific race is gone structurally.
    // Cancelling here is still worth doing — no point running
    // pruneOldMessages/preloadRecentChats/controller inits for a screen the
    // user already left — so this Handler + the removeCallbacksAndMessages()
    // call in onDestroy() stay.
    // OPTIMIZATION (isolation / regression-risk reduction): all "not needed
    // on the very first frame" controller inits and background cleanup
    // tasks now go through this shared scheduler instead of each being its
    // own hand-rolled deferredTaskHandler.postDelayed(...) block with a
    // copy-pasted isFinishing()/isDestroyed() guard. See
    // ChatDeferredTaskScheduler's class doc for why. Adding a new deferred
    // controller going forward = one deferredTasks.schedule(delayMs, ...)
    // call, not a new postDelayed block.
    private final com.callx.app.conversation.controllers.ChatDeferredTaskScheduler deferredTasks =
            new com.callx.app.conversation.controllers.ChatDeferredTaskScheduler(
                    () -> isFinishing() || isDestroyed());

    // NOTE (history): originally a last-line-of-defense against
    // RejectedExecutionException from a shut-down ioExecutor. ioExecutor is
    // now a shared pool that's never shut down, so that specific exception
    // can't happen here anymore — kept as a general safety net (Room/Firebase
    // calls inside these tasks can still throw for other reasons, e.g. a
    // detached DB after logout) rather than removed, since every call site
    // already routes through it.
    private void safeIoExecute(Runnable task) {
        try {
            ioExecutor.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Task no longer matters — ignore instead of crashing.
        }
    }

    // ── Firebase ───────────────────────────────────────────────────────────
    private DatabaseReference  messagesRef;
    private ChildEventListener messageListener;
    // LISTENER-LEAK FIX: messageListener/statusSyncListener are attached to
    // FILTERED Query objects (messagesRef.orderByChild("timestamp")...), not
    // to messagesRef itself. Firebase's removeEventListener(listener) only
    // detaches a listener from the EXACT Query it was added to — path +
    // order/filter params all have to match. onDestroy() used to call
    // messagesRef.removeEventListener(...) (the bare reference, no
    // orderByChild/limitToLast), which never matched and silently no-opped:
    // the real listeners were NEVER removed. Every close+reopen of the same
    // chat leaked one more live ChildEventListener on the messages node —
    // 2nd open = 2 listeners firing onChildAdded for the initial burst, 3rd
    // open = 3, etc. That's the "message dikhta hai do baar" symptom (every
    // incoming/initial message got saved/markRead/emoji-burst'd once per
    // leaked listener) and a growing memory/CPU/battery leak the longer the
    // app session ran. Fix: keep the actual Query instances these listeners
    // were attached to, and remove from THOSE in onDestroy.
    private Query               messageQuery;
    // PERF ADV (#1): keep active Firebase disk sync bounded to the latest
    // message window instead of maintaining the entire conversation path.
    private Query               messagesSyncQuery;
    // GAP FIX (stale edit/delete): messageQuery above is cursor-bound —
    // orderByChild("timestamp").startAt(cursor.timestamp) — by construction
    // it can NEVER report onChildChanged/onChildRemoved for a message whose
    // timestamp is older than the last delta-sync cursor, because that
    // message was never inside this query's filtered result set to begin
    // with. Net effect without a second watcher: if a message from before
    // the last sync gets edited or deleted on the server (or by the other
    // device in a multi-device account) while this cursor has already moved
    // past it, this device never finds out — the stale copy just sits in
    // Room forever. historyQuery is a second, bounded (HISTORY_WATCH_WINDOW)
    // listener over the same node, independent of the cursor, that exists
    // ONLY to catch changed/removed events on that older slice. It
    // deliberately ignores onChildAdded (messageQuery / cold delta sync /
    // MessageRemoteMediator already own inserts) so it never duplicates
    // work — it only ever feeds edits/deletes into the same
    // pendingUpserts/pendingRemovals coalescing buffer messageQuery already
    // uses, so there's no separate write path to keep in sync.
    private Query               historyQuery;
    private ChildEventListener  historyListener;
    private static final int    HISTORY_WATCH_WINDOW = 200;
    // TICK FIX v2 (per-message ack, WhatsApp-style): tick sync used to be a
    // second ChildEventListener on messagesRef.orderByChild("timestamp")
    // .limitToLast(STATUS_SYNC_WINDOW) — but a Firebase ChildEventListener
    // fires onChildAdded for EVERY child already inside its window the
    // instant it's attached, and that callback only fires after the SDK has
    // already downloaded that child's full node over the network. So every
    // single chat re-open re-downloaded the full data (text/mediaUrl/
    // captions/ciphertext) of the last 100 messages, even though onChildAdded
    // itself was a no-op that threw the data away — real bandwidth spent on
    // fully-synced messages the client already had. WhatsApp doesn't do
    // "resubscribe to last N and replay them" — it acks per-message. Fix:
    // don't watch a time window at all. Watch only the messages that can
    // still change — our own outgoing messages not yet 'read' — with one
    // lightweight node listener per pending message (messagesRef.child(id)).
    // That listener is removed the moment the message reaches 'read', so the
    // live set self-shrinks to exactly what's still in flight (usually zero
    // or a handful), never a fixed 100-message re-fetch.
    private final java.util.Map<String, ValueEventListener> pendingStatusListeners = new java.util.HashMap<>();

    // ── PERF FIX: write-coalescing buffer for Firebase → Room sync ─────────
    // Root cause of the "chat opens with 3-4s delay + up/down jump" bug:
    // Firebase replays the last N messages as N separate onChildAdded()
    // events fired back-to-back. The old code wrote each one to Room the
    // instant it arrived, so opening a chat with 30 messages meant 30
    // separate Room writes → 30 separate PagingSource invalidations → 30
    // separate submitData()/diff/layout passes, visible as the list
    // growing and re-jumping to the bottom one message at a time.
    // Fix: buffer every add/change/remove/read-receipt that arrives within
    // a short window and flush them all in ONE Room transaction — see
    // MessageDao#applyBufferedChanges(). One transaction = one invalidation
    // = one single-pass render.
    private static final long WRITE_FLUSH_DEBOUNCE_MS = 30;
    private final java.util.Map<String, Message> pendingUpserts = new java.util.LinkedHashMap<>();
    private final java.util.LinkedHashSet<String> pendingRemovals = new java.util.LinkedHashSet<>();
    private final java.util.LinkedHashSet<String> pendingReadIds = new java.util.LinkedHashSet<>();
    private boolean pendingStructuralPagingRefresh = false;
    private final android.os.Handler writeFlushHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean writeFlushScheduled = false;
    private final Runnable writeFlushRunnable = this::flushPendingRoomWrites;
    private final com.callx.app.utils.ChatUiEventBatcher chatUiEventBatcher =
            new com.callx.app.utils.ChatUiEventBatcher();

    // ── PERF FIX: don't fight stackFromEnd on the very first render ────────
    // The LinearLayoutManager's stackFromEnd(true) already anchors the
    // layout at the bottom the first time items are inserted into an empty
    // RecyclerView. Forcing an extra explicit scrollToPosition() on that
    // same first insert produced a visible double-scroll / snap right as
    // the chat opened. We only need the explicit scroll for LATER inserts
    // (a genuinely new message arriving while the user is at the bottom).
    private boolean firstPageRendered = false;

    // initialScrollDone: guards the one-time "first data on screen" scroll.
    // The real Paging generation is the only source allowed to perform this
    // first layout; the reopen cache is never submitted to the adapter.
    private boolean initialScrollDone = false;

    // ── WhatsApp-style intelligent scroll state ───────────────────────────
    // SCROLL_PREFS: SharedPreferences key for persisting scroll position and
    // last-seen-message timestamp across chat screen opens/closes.
    private static final String SCROLL_PREFS   = "chat_scroll_prefs_v2";
    // isUserAtBottom: true when user is within 3 items of the last message.
    // NOTE: starts as FALSE — restoreScrollOrGoToUnread() sets it to true
    //       only when we actually land at the bottom after the first render.
    //       Starting true caused Paging 3's second+ insert bursts (which fire
    //       BEFORE the post()-delayed restoreScrollOrGoToUnread() runs) to
    //       call scrollToPosition(total-1) and produce the visible top→bottom
    //       scroll every time the chat opened.
    // Used to decide whether to auto-scroll on new inserts.
    private volatile boolean isUserAtBottom    = false;
    /*
     * Older-page loads must never make the list re-anchor at the tail. The
     * mediator arms this state before Firebase/Room work starts; the source
     * factory then uses the exact visible message as its refresh anchor.
     */
    private volatile boolean historyPrependInProgress = false;
    private volatile boolean historyViewportRestoreRequested = false;
    private volatile boolean historyRoomInvalidated = false;
    private volatile String historyViewportAnchorId = null;
    private volatile long historyViewportAnchorTimestamp = 0L;
    private volatile int historyViewportTopOffset = 0;
    private int historyViewportRestoreAttempts = 0;
    // FLICKER FIX: true only while the user's FINGER is actually down on
    // rvMessages (ACTION_DOWN..ACTION_UP/CANCEL). Needed to gate the
    // fling-only hardware-layer toggle below — see that listener for why.
    private boolean isUserTouchOnMessages      = false;
    // v2 FastFlingRecyclerView: true only while a real touch-released,
    // velocity-boosted fling is still coasting (finger already lifted).
    // Kept separate from isUserTouchOnMessages so handleLayerTypeStateChanged()
    // can extend the hardware layer across the whole (now longer) boosted
    // glide without re-opening the insert-driven-reveal flicker case that
    // isUserTouchOnMessages was deliberately scoped to exclude.
    private boolean isBoostedUserFlingActive   = false;
    // pendingNewMsgCount: count of messages from others that arrived while
    // user was scrolled up. Shown in the "↓ N new messages" indicator.
    private int     pendingNewMsgCount         = 0;

    // SCROLL-TO-LATEST FAB THRESHOLD (polish #4).
    // The FAB used to appear on ANY upward scroll once >3 items from the tail, so a tiny
    // 1px nudge made it flicker in. Now it appears only after the user has scrolled up by
    // at least this fraction of the message list's HEIGHT (0.5 = about half a screen,
    // similar to WhatsApp). It is still hidden as soon as the user is back at the bottom.
    private static final float FAB_SHOW_MIN_DISTANCE_VIEWPORT_FRACTION = 0.5f;
    // Safety net: if pixel-distance is unreliable (variable-height rows + Paging placeholders
    // make computeVerticalScrollRange() an estimate) we still show the FAB once the user is
    // this many items away from the newest message.
    private static final int   FAB_SHOW_MIN_ITEMS_FROM_TAIL = 10;
    // PERF #1: how often (ms) the "is the user far enough to show the FAB" check may run
    // while the FAB is still hidden. Throttles the per-frame onScrolled hot path.
    private static final long  FAB_CHECK_INTERVAL_MS = 60L;
    private long lastFabCheckUptimeMs = 0L;
    /** False while the loaded Paging window does not contain the newest message. */
    private boolean tailLoaded = true;
    private long newestSeenTs = 0L;
    private long liveCountedTs = 0L;   // rows already added to the chip while outside the window
    private final long screenOpenedAtMs = System.currentTimeMillis();
    // PERF #3: last count rendered in the chip; setText() (-> layout + text re-record) is
    // skipped when the visible number did not change.
    private int lastChipCount = -1;

    // ── Unread divider + open-at-first-unread (WhatsApp/Telegram style) ──────────────────
    /** Timestamp of the last message the user had SEEN when they last left this chat
     *  (-1 = not loaded yet, 0 = never opened / none). Constant for this Activity's lifetime
     *  so the divider boundary never moves while the chat is open. */
    private volatile long unreadBoundaryTs = -1L;
    /** Activity-open wall clock: only messages sent BEFORE this can be "unread at open";
     *  a live message arriving while the chat is open must never spawn a divider. */
    private volatile long unreadOpenMs = Long.MAX_VALUE;
    /** Set once the divider row was ever produced; lets later Paging generations skip pass 2 entirely
     *  for the (vast majority of) chats that opened with nothing unread. */
    private volatile boolean unreadDividerInserted = false;
    /** Set once the open phase is over, the user is at the bottom and the divider is off-screen:
     *  pass 2 (the extra insertSeparators sweep) is dropped from every later Paging generation, so
     *  send/receive no longer pays for it. The divider row disappears on the next refresh (off-screen). */
    private volatile boolean unreadDividerRetired = false;
    private boolean unreadAnchorApplied = false;   // one-shot: open-time scroll to the divider
    private boolean userTouchedList     = false;   // user took over -> never auto-anchor
    private long    unreadPhaseDeadlineMs = 0L;    // open burst window (uptime ms)
    private static final long UNREAD_PHASE_MS = 3000L;
    private Runnable unreadAnchorRunnable;
    /** Memoized "↓ N new messages" strings, index = displayed count (100 = "99+"). */
    private final String[] chipTextCache = new String[101];

    // ── WHATSAPP-STYLE REVEAL SCROLL TUNING ─────────────────────────────
    // Only one auto-scroll should ever be "in flight" toward the tail —
    // if several inserts land in quick succession (fast back-to-back
    // messages), each one cancels the previous pending post and reposts
    // with the freshest target instead of stacking multiple competing
    // smoothScrollBy() calls (which is what causes a stutter/"double
    // bounce" feel instead of one continuous glide).
    private Runnable pendingAutoScrollRunnable = null;
    // Room writes can arrive in pairs (local pending -> sent) or in a burst
    // (Firebase initial replay). Refresh the live PagingSource once per burst,
    // not once per write, so the differ's anchor cannot be repeatedly reset.
    private Runnable pendingPagingRefreshRunnable = null;
    private static final long PAGING_REFRESH_DEBOUNCE_MS = 50L;
    // Set right before WE send a message: the very next Paging refresh runs with
    // no debounce so our own bubble shows up as soon as the Room insert commits.
    private volatile boolean fastNextPagingRefresh;
    // Material "standard decelerate" bezier — fast start, gentle settle.
    // Matches the motion feel WhatsApp/Telegram use for their own list
    // reveal instead of RecyclerView's default (linear-ish) scroller curve.
    private static final android.view.animation.Interpolator WHATSAPP_REVEAL_INTERPOLATOR =
            new android.view.animation.PathInterpolator(0.22f, 0.61f, 0.36f, 1f);
    // Duration scales gently with distance so a tall multi-line bubble
    // doesn't feel "too fast" while a one-line bubble doesn't feel
    // "too slow" — clamped so it's always a quick, buttery reveal and
    // never a slow crawl or a jarring snap.
    private static final float WHATSAPP_REVEAL_MS_PER_PIXEL   = 0.6f;
    private static final int   WHATSAPP_REVEAL_MIN_DURATION_MS = 160;
    private static final int   WHATSAPP_REVEAL_MAX_DURATION_MS = 280;

    // ── PERF FIX: don't show the skeleton at all for fast/cached loads ─────
    // Shimmer used to be set VISIBLE unconditionally the instant onCreate ran,
    // before Paging even had a chance to check whether Room already had this
    // chat's messages cached. Result: even a 5ms cache hit still showed a
    // guaranteed skeleton flash every single open. Real fix: don't show
    // shimmer immediately — schedule it 150ms out, and cancel that scheduled
    // show the moment data actually arrives. A cached chat resolves in a few
    // ms, so the shimmer runnable gets cancelled before it ever runs — no
    // flash at all. A genuinely slow (cold network) load still shows it,
    // same as before, just slightly delayed.
    private static final long SHIMMER_SHOW_DELAY_MS = 150;
    private final android.os.Handler shimmerHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable shimmerShowRunnable = () -> {
        if (isFinishing() || isDestroyed()) return;
        if (binding.shimmerContainer != null) {
            binding.shimmerContainer.startShimmer();
            binding.shimmerContainer.setVisibility(View.VISIBLE);
        }
    };
    // Reuse the Activity's main-thread scheduler instead of allocating a
    // throwaway Handler for the transition safety ceiling on every chat open.
    // Keeping the Runnable as a field also lets onDestroy() cancel it with the
    // other delayed UI work.
    private final Runnable transitionTimeoutRunnable = () -> {
        this.lockCheckDone = true;   // safety ceiling must never be blocked by the lock gate
        startPostponedContentTransition();
    };
    // v835d: enter transition waits for the async lock check (see onCreate).
    private volatile boolean lockCheckDone = true;
    private volatile boolean lockPendingStart = false;

    // ── Reply state ────────────────────────────────────────────────────────
    // v1485: ReplyController (-> ReplyStateManager) is the ONE source of truth for the active reply; this fallback only
    // exists before setupSwipeToReply() created the controller.
    private Message replyFallback = null;
    private Message replyingTo() {
        return replyController != null ? replyController.getReplyingTo() : replyFallback;
    }
    // Set right before startReply() when the reply was triggered by a
    // swipe-up gesture on a SPECIFIC image/video inside a multi_media
    // gallery (MediaViewerActivity) — lets the reply-bar preview show that
    // exact item's thumb/caption instead of the generic group thumb.
    // -1 = not from gallery / not item-specific.
    private int pendingReplyItemIndex = -1;
    // v819: true only while re-showing a reply restored from savedInstanceState.
    private boolean restoringReply = false;
    private ReplyController  replyController;
    private ItemTouchHelper  swipeHelper;

    // ── Edge-swipe-to-back (left/right screen edge se swipe karke back) ────
    private com.callx.app.utils.EdgeSwipeBackHelper edgeSwipeBackHelper;

    // ── Network ────────────────────────────────────────────────────────────
    private ConnectivityManager connMgr;
    private ConnectivityManager.NetworkCallback netCallback;

    // ── Typing debounce ────────────────────────────────────────────────────
    private final android.os.Handler typingHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    // NOTE: must be a method reference (not a lambda with a field ref) to avoid
    // "illegal forward reference" — presenceController is declared further down.
    private final Runnable stopTypingRunnable = this::onStopTypingTimeout;
    private long lastTypingRearmMs = 0L;   // v957: throttle for the typing-stop timer re-arm

    // ── Draft (shared engine: ChatDraftController) ─────────────────────────
    private com.callx.app.chat.ui.ChatDraftController draftController;

    // ── Disappearing messages expiry ───────────────────────────────────────
    private final android.os.Handler expiryHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable expiryRunnable;

    // ── Selection toolbar ──────────────────────────────────────────────────
    private boolean selectionToolbarSetup = false;

    // PERF: ll_empty_chat is behind a ViewStub in activity_chat.xml
    // (see layout_empty_chat_state.xml) — only inflated the first time
    // the chat is confirmed to have zero messages, instead of on every
    // chat screen open. Cached here once inflated; null until then.
    private View emptyChatView;

    /** Lazily inflates the empty-chat-state ViewStub on first use. Safe to
     *  call repeatedly — only actually inflates once per activity lifetime. */
    private View getOrInflateEmptyChatView() {
        if (emptyChatView == null) {
            emptyChatView = binding.stubEmptyChat.inflate();
        }
        return emptyChatView;
    }

    // Retained only for source compatibility with the legacy warm-up helper
    // below. That helper is no longer invoked; ChatMediaPreloader is the sole
    // runtime media look-ahead path.
    private final java.util.List<WarmCacheTarget> activePreloadTargets = new java.util.ArrayList<>();
    private long lastPreloadTimeMs = 0L;
    private static final long PRELOAD_DEBOUNCE_MS = 3_000L;

    // ── Controllers ────────────────────────────────────────────────────────
    private ChatBlockController    blockController;
    private ChatPresenceController presenceController;
    private ChatPlaybackPresenceController playbackPresenceController;
    private RecordingPreviewController recordingPreviewController;
    private ChatLiveTypingController liveTypingController;
    private ChatEmojiBurstController emojiBurstController;
    private ChatPinController      pinController;
    private TextWatcher messageTextWatcher; // PERF-FIX: stored so it can be detached in onDestroy()
    private String lastCharCountText = null;
    private Integer lastCharCountColor = null;
    // PERF: char-count colours resolved once per uiMode (day/night) instead of ContextCompat.getColor per frame.
    private int cachedCountUiMode = -1;
    private int cachedCountErrorColor;
    private int cachedCountMutedColor;
    private MessageEditHistoryController editHistoryController;
    private ChatReactionController reactionController;
    private ChatPollController     pollController;
    private ChatStarredController  starredController;
    private ChatContactShareController contactShareController;
    private ChatLocationShareController locationShareController;
    private ChatScheduledSendController scheduledSendController;
    /** Feature 13: View Once / Secret Message controller. */
    private ChatViewOnceController viewOnceController;
    private ChatSearchController   searchController;
    private com.callx.app.conversation.controllers.ChatMentionController mentionController;
    private ChatThemeController    themeController;
    private ChatExportController   exportController;
    private ChatMediaController    mediaController;
    private com.callx.app.videonote.VideoNoteController videoNoteController;
    private ChatMessageSender      messageSender;

    // ── WhatsApp-style aggressive lazy init ──────────────────────────────
    // Pure action-triggered controllers (poll create, edit, star, reaction,
    // contact/location share, search, export). Never touched by an average
    // chat-open — no reason to pay their allocation cost on every screen
    // open. Created on first real use, not before. viewOnceController is
    // already lazy-safe (see its usage sites, all null-guarded except at
    // release time) so it's included here too instead of onCreate.
    private ChatReactionController getReactionController() {
        if (reactionController == null) reactionController = new ChatReactionController(this);
        return reactionController;
    }
    private MessageEditHistoryController getEditHistoryController() {
        if (editHistoryController == null) editHistoryController = new MessageEditHistoryController(this);
        return editHistoryController;
    }
    private ChatPollController getPollController() {
        if (pollController == null) pollController = new ChatPollController(this);
        return pollController;
    }
    private ChatStarredController getStarredController() {
        if (starredController == null) starredController = new ChatStarredController(this);
        return starredController;
    }
    private ChatContactShareController getContactShareController() {
        if (contactShareController == null) {
            contactShareController = new ChatContactShareController(this, this::buildOutgoing, this::pushMessage);
        }
        return contactShareController;
    }
    private ChatLocationShareController getLocationShareController() {
        if (locationShareController == null) {
            locationShareController = new ChatLocationShareController(this, this::buildOutgoing, this::pushMessage);
        }
        return locationShareController;
    }
    private ChatSearchController getSearchController() {
        if (searchController == null) searchController = new ChatSearchController(this);
        return searchController;
    }
    private ChatExportController getExportController() {
        if (exportController == null) exportController = new ChatExportController(this);
        return exportController;
    }
    /** v1403: set once the first frame + enter transition are done; gates the emoji burst (see markReady). */
    private boolean chatFirstFrameDone;
    /** v1404: true once the primary listener's initial history/delta replay is done (see attachFirebaseListener). Read on
     *  the decrypt thread, written on main. Lets the burst use a skew-tolerant window for genuinely live messages. */
    private volatile boolean burstLive;
    private volatile long burstAttachElapsedMs;
    /** If the initial-value signal never lands, treat the chat as live after this long (no timer: checked lazily). */
    private static final long BURST_LIVE_FALLBACK_MS = 6_000L;
    private void onChatFirstFrameDone() {
        chatFirstFrameDone = true;
        if (emojiBurstController != null) emojiBurstController.markReady();
    }
    private ChatEmojiBurstController getEmojiBurstController() {
        if (emojiBurstController == null) {
            emojiBurstController = new ChatEmojiBurstController(this, this);
            if (chatFirstFrameDone) emojiBurstController.markReady();
        }
        return emojiBurstController;
    }
    private static final java.util.concurrent.atomic.AtomicBoolean VO_CONTROLLER_WARMED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private ChatViewOnceController getViewOnceController() {
        if (viewOnceController == null) viewOnceController = new ChatViewOnceController(this);
        return viewOnceController;
    }
    private ChatBlockController getBlockController() {
        if (blockController == null) blockController = new ChatBlockController(this);
        return blockController;
    }
    // Group A: allocation deferred to 300ms/600ms post-open handlers (see
    // onCreate), but exposed via getter too so a user action firing BEFORE
    // that deferred window still works safely instead of racing/NPE-ing.
    private ChatPinController getPinController() {
        if (pinController == null) pinController = new ChatPinController(this);
        return pinController;
    }
    private void scheduleCurrentInputText() {
        String text = binding.etMessage.getText().toString().trim();
        getScheduledSendController().showSchedulePicker(text, () -> {
            binding.etMessage.setText("");
            if (presenceController != null) presenceController.clearOurTypingStatus();
            if (liveTypingController != null) liveTypingController.clearOurPreview();
            if (composeLinkPreview != null) composeLinkPreview.reset();
            clearDraft();
        });
    }

    private ChatScheduledSendController getScheduledSendController() {
        if (scheduledSendController == null) scheduledSendController = new ChatScheduledSendController(this);
        return scheduledSendController;
    }
    private RecordingPreviewController getRecordingPreviewController() {
        if (recordingPreviewController == null) recordingPreviewController = new RecordingPreviewController(this);
        return recordingPreviewController;
    }
    private ChatPlaybackPresenceController getPlaybackPresenceController() {
        if (playbackPresenceController == null) playbackPresenceController = new ChatPlaybackPresenceController(this);
        return playbackPresenceController;
    }
    private ChatLiveTypingController getLiveTypingController() {
        if (liveTypingController == null) liveTypingController = new ChatLiveTypingController(this);
        return liveTypingController;
    }
    private ChatScreenshotNotifier getScreenshotNotifier() {
        if (screenshotNotifier == null) screenshotNotifier = new ChatScreenshotNotifier(this);
        return screenshotNotifier;
    }
    private ChatScreenshotNotifier screenshotNotifier;

    /**
     * PERF (consolidated partner-node read): fetches users/{partnerUid}
     * from Firebase AT MOST ONCE per chat open (guarded by
     * partnerNodeSingleFetchDone) and populates the header-avatar
     * fallback (thumbUrl/photoUrl — only if not already known) from that
     * single snapshot. (The reel/x/YouTube toolbar badges that used to
     * share this read were removed from the chat screen.)
     *
     * Previously these were two entirely independent
     * getUserRef(partnerUid).addListenerForSingleValueEvent() calls —
     * one fired immediately when the launch Intent didn't already carry
     * an avatar URL, and a second, unconditional one fired 600ms later
     * just for the badges — so opening a chat without a cached avatar
     * did two full round trips to the exact same database path. Now it's
     * one round trip in every case: whichever call site reaches this
     * first (immediate avatar-fallback branch, or the 600ms deferred
     * slot if the avatar was already known) does the real fetch, and the
     * other becomes a no-op.
     *
     * PERF FIX (duplicate presence read #2): this used to be its OWN
     * addListenerForSingleValueEvent() on users/{partnerUid} — a THIRD
     * independent read of the same node ChatPresenceController's
     * watchPartnerStatus() and (post-fix-#1) attachPartnerPresenceListener()
     * already keep warm via ChatPresenceRepo under key "status:" +
     * partnerUid. Now this rides that same shared entry: if it's already
     * warm (near-certain, since watchPartnerStatus() attaches in batch 1
     * of ChatPresenceController.init(), before this is ever called), the
     * cached snapshot is replayed synchronously with zero network
     * round-trip; if not yet warm it waits for the one real fetch and
     * gets the same snapshot every other consumer gets. Either way this
     * is a one-shot read, so it unsubscribes itself the instant it gets
     * a value — that just tells ChatPresenceRepo this particular
     * consumer is done with the path, on the shared entry's own
     * grace-period schedule, exactly like every other consumer's release.
     */
    private void fetchPartnerProfileOnce() {
        if (partnerNodeSingleFetchDone || partnerUid == null || partnerUid.isEmpty()) return;
        partnerNodeSingleFetchDone = true;
        // PERF: this read exists ONLY for the header-avatar fallback now (the Reel/X/YouTube
        // toolbar badges and their cache are gone). If an avatar is already known there is
        // nothing left to fetch, so skip the whole Firebase read/observe.
        if ((partnerThumb != null && !partnerThumb.isEmpty())
                || (partnerPhoto != null && !partnerPhoto.isEmpty())) {
            return;
        }
        // Lean fetch: only the two avatar children (was the whole users/{uid} node incl. fcmToken/linkedDevices).
        final DatabaseReference ref = FirebaseUtils.getUserRef(partnerUid);
        final com.google.android.gms.tasks.Task<DataSnapshot> tThumb = ref.child("thumbUrl").get();
        final com.google.android.gms.tasks.Task<DataSnapshot> tPhoto = ref.child("photoUrl").get();
        com.google.android.gms.tasks.Tasks.whenAllComplete(tThumb, tPhoto).addOnCompleteListener(ignored -> {
            if (isFinishing() || isDestroyed()) return;
            String headerAvatar = (partnerThumb != null && !partnerThumb.isEmpty()) ? partnerThumb : partnerPhoto;
            if (headerAvatar == null || headerAvatar.isEmpty()) {
                String thumb = tThumb.isSuccessful() ? tThumb.getResult().getValue(String.class) : null;
                String photo = tPhoto.isSuccessful() ? tPhoto.getResult().getValue(String.class) : null;
                String url = (thumb != null && !thumb.isEmpty()) ? thumb : photo;
                if (url != null && !url.isEmpty()) {
                    if (photo != null) partnerPhoto = photo;
                    if (thumb != null) partnerThumb = thumb;
                    if (pagingAdapter != null) pagingAdapter.setPartnerPhotoUrl(ChatActivity.this, url);
                    com.callx.app.cache.ChatAvatarBinder.bind(ChatActivity.this,
                            binding.ivPartnerAvatar, url, 0L, R.drawable.ic_person);
                }
            }
            updateHeaderStoryRing();
        });
    }

    // ─────────────────────────────────────────────────────────────────────
    // LIFECYCLE
    // ─────────────────────────────────────────────────────────────────────

    private boolean forwardAlreadyDone;   // v1534

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        forwardAlreadyDone = savedInstanceState != null;
        t0 = android.os.SystemClock.elapsedRealtimeNanos();
        com.callx.app.debug.OpenPerfLog.add("---- chat open: onCreate start ----");
        com.callx.app.debug.OpenPerfLog.begin();
        // TraceSectionMetric("ChatActivity#onCreate") — full cold-start cost from
        // Activity creation to end of onCreate. This is the top-level benchmark
        // section. Target: < 300ms. If > 300ms, drill into sub-sections:
        //   DB#getInstance    → SQLCipher init slow
        //   SecurityManager#init → EncryptedSharedPreferences slow
        //   ChatRepo#syncDelta   → Firebase query taking too long
        // Trace.endSection() is called at the very end of this method.
        android.os.Trace.beginSection("ChatActivity#onCreate");
        // v1278: Bubble Perf 'armed' -> collection starts at the very top of every chat open, so open-time audio/song costs are captured
        if (com.callx.app.debug.BubblePerfStats.isArmed(this)) com.callx.app.debug.BubblePerfStats.start(this);
        // PERF: kick off the async XML parse of the scroll prefs NOW (non-blocking: SharedPreferencesImpl
        // loads on its own thread). By the time unreadBoundaryTs() reads it, the file is already parsed.
        getSharedPreferences(SCROLL_PREFS, MODE_PRIVATE);

        // Controllers that register ActivityResultLaunchers MUST be created
        // before super.onCreate() or at least before onStart.
        mediaController = new ChatMediaController(this, this);
        mediaController.registerPickers();   // Must happen early
        // Circular video message: registers a permission launcher, so it must exist before STARTED.
        videoNoteController = new com.callx.app.videonote.VideoNoteController(this,
                (uri, ms) -> mediaController.sendVideoNote(uri, ms));

        super.onCreate(savedInstanceState);
        com.callx.app.sync.MessageDecryptor.replyThumbHook = MessagePagingAdapter::prewarmReplyThumb; // v923

        // PERF FIX (disk-persisted link preview cache): wires up
        // LinkPreviewFetcher's Room-backed disk cache — no-ops after the
        // first call (per-process), and the prune it kicks off runs on a
        // background executor, so this is safe to call unconditionally here.
        com.callx.app.utils.LinkPreviewFetcher.init(this);

        // PERF FIX: WhatsApp-style reveal — postpone the slide-in transition
        // until the first page of messages is actually laid out. Without
        // this, the window animation (right→left slide) starts the instant
        // the Activity is created, racing against message load; the user
        // sees an empty screen slide in and messages "pop" in afterward.
        // startPostponedContentTransition() (below) resumes the slide once
        // content is genuinely ready — warm-cache hit resumes almost
        // immediately; a cold load resumes as soon as Paging3's first
        // LoadState.NotLoading arrives.
        //
        // NOTE: the old version of this fired an *unconditional* 500ms
        // Handler.postDelayed as well, racing the real "data ready" signal.
        // Firebase/Paging loads routinely take longer than 500ms, so that
        // timer almost always won the race and played the slide against an
        // empty RecyclerView — messages then popped in after the animation
        // had already finished, instead of sliding in together like
        // WhatsApp. That unconditional timer is gone. The only remaining
        // fallback is a genuine safety ceiling (SAFETY_TRANSITION_TIMEOUT_MS)
        // so a chat whose load truly hangs doesn't freeze the screen forever.
        getWindow().requestFeature(android.view.Window.FEATURE_ACTIVITY_TRANSITIONS);
        getWindow().setEnterTransition(new android.transition.Slide(android.view.Gravity.END));
        getWindow().setExitTransition(new android.transition.Slide(android.view.Gravity.END));
        // PERF: activity_chat.xml's root FrameLayout has an opaque
        // match_parent android:background (bar_background, unified with the
        // header/input bar), so the theme's
        // windowBackground drawn underneath it is never actually visible —
        // it's a full-screen overdraw layer painted and immediately covered
        // every single frame. Killing it here is the standard fix (same one
        // Android Studio's "Debug GPU Overdraw" tool recommends for any
        // screen with its own opaque root background).
        getWindow().setBackgroundDrawable(null);
        postponeEnterTransition();
        shimmerHandler.postDelayed(transitionTimeoutRunnable, SAFETY_TRANSITION_TIMEOUT_MS);

        // v961: start loading the drafts SharedPreferences file NOW (IO thread) so the synchronous read in
        // setupInputBar never waits on disk — it overlaps with the layout inflate below.
        {
            com.callx.app.chat.ui.ChatDraftController.warm(this);   // once per process
        }
        binding = ActivityChatBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        mark("inflate + setContentView");

        // Left/right screen-edge se swipe karke back jaane ke liye
        // (RecyclerView ke andar "swipe to reply" se clash nahi karta —
        // sirf edge se shuru hone wala swipe hi back trigger karta hai).
        edgeSwipeBackHelper = new com.callx.app.utils.EdgeSwipeBackHelper(this, binding.getRoot());
        mark("a1 edgeSwipeBack");

        // Reels-tab jaisa full-screen look: status bar transparent (behind
        // content) + nav bar hidden the moment chat screen khulti hai —
        // unless the user has chosen "Normal" display mode (see
        // ChatDisplayModePrefs / applyChatDisplayMode below).
        applyChatDisplayMode();
        com.callx.app.utils.ImmersiveModeUtils.applyTopInsetPadding(binding.toolbar);
        com.callx.app.utils.ImmersiveModeUtils.applyImeBottomPaddingAnimated(binding.getRoot(), imeShiftHost);
        com.callx.app.utils.ImmersiveModeUtils.keepWallpaperPinned(binding.getRoot(), binding.ivChatWallpaper);   // v1447: first keyboard open is fast too
        mark("a2 displayMode+insets");

        // First time the user EVER opens a chat: ask which display mode they
        // want, same UX as the Reels-tab first-visit chooser. Not cancelable.
        if (!com.callx.app.utils.ChatDisplayModePrefs.hasBeenAsked(this)) {
            binding.getRoot().post(this::showChatDisplayModeFirstVisitChooser);
        }

        // Press-and-hold mic gesture (waveform + swipe-to-cancel/lock) —
        // binding must exist first; presenceController hookup happens once
        // that controller is constructed below.
        mediaController.attachMicGesture();
        mark("a3 attachMicGesture");

        // SKELETON REMOVED (by request): belt-and-suspenders — XML default
        // is now visibility="gone" too, but force it here as well in case
        // any other code path ever flips it back on.
        if (binding.shimmerContainer != null) {
            binding.shimmerContainer.stopShimmer();
            binding.shimmerContainer.setVisibility(View.GONE);
        }

        readIntentExtras();
        mark("a4 readIntentExtras");
        if (partnerUid == null || partnerUid.isEmpty()) {
            android.util.Log.w(TAG, "partnerUid null — finishing");
            finish(); return;
        }
        // Process-death fast path: restore the last known 20 messages before
        // Room/SQLCipher/Firebase initialization. The in-memory cache remains
        // the render source; this only repopulates it from the tiny disk
        // snapshot when Android created a fresh process.
        // v828: disk read + Gson parse moved off the main thread; it overlaps with the
        // toolbar/recycler/input setup below and is joined right before seedInstantRenderFromCache().
        {
            final android.content.Context diskCtx = getApplicationContext();
            final String diskUid = currentUid, diskChat = chatId;
            // PERF v837: done() hook — if the disk snapshot isn't ready when onCreate reaches
            // seedInstantRenderFromCache() (cold process: IO contended by Keystore warm-ups), we no
            // longer block main for up to 250ms; the seed is applied here when the load finishes.
            lastMsgDiskLoad = new java.util.concurrent.FutureTask<Boolean>(
                    () -> {
                        final boolean loaded = LastMessagesDiskCache.loadIntoMemory(diskCtx, diskUid, diskChat);
                        com.callx.app.cache.ChatAvatarBinder.warmSnapshotCards(diskCtx, diskChat);
                        return loaded;
                    }) {
                @Override protected void done() {
                    try { runOnUiThread(() -> seedFromCacheIfStillEmpty()); }
                    catch (Throwable ignored) { }
                }
            };
            // v1406: unread boundary FIRST (own task, parallel to the disk snapshot): hint 0 resolves right here with no
            // I/O at all; otherwise the already-parsing prefs file is read now instead of behind the Room cursor read,
            // so both the seed and the first live Paging generation see it.
            if (unreadHintExtra() == 0L) unreadBoundaryTs(); else safeIoExecute(this::unreadBoundaryTs);
            safeIoExecute(lastMsgDiskLoad);
        mark("a5 lastMsgDiskLoad submit");
        }

        // Chat Lock — if this 1:1 chat is locked, block the screen behind a
        // biometric/PIN gate before anything else. The rest of onCreate
        // still runs underneath (messages load in the background) but stay
        // hidden/untouchable until ChatLockGate reports success; cancelling
        // finishes the Activity so a locked chat is never left visible.
        // v835d: ChatLockManager.isLocked() builds MasterKey + EncryptedSharedPreferences
        // (Android Keystore) on first use — measured 335ms..1.15s ON THE MAIN THREAD.
        // Now: force that build on the IO thread, then attach the (unchanged) gate on
        // main where it is cheap. The enter transition is held until this finishes, so
        // a locked chat is still never visible before its overlay is up.
        // Fast path (normal case): prefs already built -> original synchronous gate, ~0ms,
        // transition is not delayed. Slow path: build on IO thread, gate transition.
        boolean lockPrefsReady = false;
        try {
            lockPrefsReady = com.callx.app.lock.ChatLockManager
                    .getInstance(getApplicationContext()).isPrefsReady();
        } catch (Throwable ignored) { }
        if (lockPrefsReady) {
            lockCheckDone = true;
            com.callx.app.lock.ChatLockGate.attachIfLocked(this, binding.getRoot(),
                    partnerUid, partnerName, new com.callx.app.lock.ChatLockGate.UnlockCallback() {
                        @Override public void onUnlocked() { /* overlay removed itself */ }
                        @Override public void onCancelled() { finish(); }
                    });
            mark("a6 lock gate sync (prefs warm)");
        } else {
            lockCheckDone = false;
            lockPendingStart = false;
            final String lockUid = partnerUid, lockName = partnerName;
            safeIoExecute(() -> {
                try {
                    com.callx.app.lock.ChatLockManager.getInstance(getApplicationContext())
                            .isLocked(lockUid);
                } catch (Throwable ignored) { /* attachIfLocked below handles/retries */ }
                mark("a6 lock prefs warm (IO thread)");
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && binding != null) {
                        com.callx.app.lock.ChatLockGate.attachIfLocked(this, binding.getRoot(),
                                lockUid, lockName, new com.callx.app.lock.ChatLockGate.UnlockCallback() {
                                    @Override public void onUnlocked() { /* overlay removed itself */ }
                                    @Override public void onCancelled() { finish(); }
                                });
                    }
                    lockCheckDone = true;
                    mark("a6b lock gate attached (main)");
                    if (lockPendingStart) { lockPendingStart = false; startPostponedContentTransition(); }
                });
            });
            mark("a6 lock check submitted");
        }

        // E2EE: kick off the X3DH handshake / resume the Double Ratchet
        // session for this partner in the background as soon as we know who
        // we're chatting with. Cheap no-op if a session already exists —
        // see E2EEncryptionManager#ensureSession(). doSendTextMessage() and
        // the Firebase message listener both call encrypt()/decrypt() which
        // rely on this having run at least once.
        // PERF v836: E2EEncryptionManager.getInstance() builds 4 EncryptedSharedPreferences
        // + EC identity keygen. On a fresh process the CallxApp warm-up thread still holds
        // the class lock, so calling it on main blocked onCreate for ~500ms. Everything E2E
        // here is background-only (ensureSession already runs on its own executor), so the
        // whole block moves to the IO thread — main never waits on the singleton.
        final String e2eOurUid = currentUid, e2ePartner = partnerUid;
        final String healPartner = partnerUid;
        sessionHealedListener = healedUid -> {
            if (healedUid != null && healedUid.equals(healPartner)) {
                redecryptStuckMessagesFrom(healedUid);
            }
        };
        final com.callx.app.utils.E2EEncryptionManager.SessionHealedListener healL = sessionHealedListener;
        safeIoExecute(() -> {
            try {
                com.callx.app.utils.E2EEncryptionManager e2e =
                        com.callx.app.utils.E2EEncryptionManager.getInstance(getApplicationContext());
                // WHATSAPP-LEVEL SELF-HEAL: retry stuck DECRYPT_FAILED messages when the
                // session with this partner heals (listener registered BEFORE ensureSession).
                e2e.addSessionHealedListener(healL);
                e2e.ensureSession(e2eOurUid, e2ePartner, success -> {
                    if (!success) {
                        android.util.Log.w(TAG, "E2E: session setup with " + e2ePartner
                                + " did not complete yet — will retry on next send/receive");
                    }
                });
            } catch (Throwable t) {
                android.util.Log.w(TAG, "E2E init failed (will retry on send/receive)", t);
            }
            mark("a7 E2E ensureSession+healedListener (IO thread)");
        });
        mark("a7/a8 E2E submitted");

        // ─────────────────────────────────────────────────────────────────────
        // PERF FIX v8: "Parallel init" — UI aur Firebase listener DB ke
        // ready hone ka intezaar nahi karte.
        //
        // OLD FLOW (slow):
        //   onCreate -> ioExecutor(DB.getInstance) -> [500-2000ms wait] ->
        //   onDbReady -> RecyclerView setup -> Firebase listener -> load
        //   Result: 3-4 second blank screen
        //
        // NEW FLOW (instant):
        //   onCreate -> [IMMEDIATELY] controllers + toolbar + RecyclerView +
        //               Firebase listener (buffering) + shimmer visible
        //           -> [BACKGROUND] DB.getInstance()
        //           -> [DB READY] observePagedMessages() — Room Paging starts
        //           -> [80ms] flushPendingRoomWrites() — buffered Firebase
        //              events written to Room in one transaction
        //   Result: Firebase data appears in <500ms, shimmer only on cold boot
        //
        // Key insight: Paging3 setup aur Firebase listener DB ke bina chal
        // sakte hain. Jab DB ready hota hai tab hi Room query start hoti hai.
        // ─────────────────────────────────────────────────────────────────────

        // STEP 1 [IMMEDIATE, MAIN THREAD]: Controllers + UI init
        // Yeh sab DB-independent hain
        presenceController = new ChatPresenceController(this);
        mark("a9 presenceController new");
        mediaController.setRecordingListener(recording -> {
            // Publish voice-note recording state to Firebase so the partner
            // sees "Rahul is recording a voice message" on their screen.
            if (presenceController != null) presenceController.publishOurRecordingState(recording);
            if (!recording && recordingPreviewController != null) {
                recordingPreviewController.onOurRecordingStopped();
            }
        });
        mediaController.setAmplitudeListener(level -> {
            // Same 100ms sample already computed for our own waveform bar —
            // forwarded here, internally throttled to ~200ms before it ever
            // touches Firebase. See RecordingPreviewController perf notes.
            if (recordingPreviewController != null) {
                recordingPreviewController.onOurAmplitudeSample(level);
            }
        });
        // NOTE: pagingAdapter.setViewOnceOpenListener(...) is wired in
        // setupPagingRecyclerView() right after pagingAdapter is constructed —
        // it CANNOT be set here because pagingAdapter is still null at this
        // point in onCreate, which was crashing ChatActivity with an NPE
        // every time the chat screen was opened.

        themeController    = new ChatThemeController(this);
        com.callx.app.utils.BubbleColorStore.syncUiMode(getResources().getConfiguration().uiMode);   // v930
        com.callx.app.conversation.canvas.MessageBubbleCanvasView.prewarmBubblePool(this);   // v932: pool ready before the first bind
        lastUiNightMode = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        // mentionController is initialized later in setupMentionController() once
        // partnerUid / partnerName / partnerPhoto are known (after profile load).
        messageSender      = new ChatMessageSender(this);
        mark("a10 themeCtrl+messageSender");
        // blockController, pinController, scheduledSendController,
        // recordingPreviewController, playbackPresenceController,
        // liveTypingController, screenshotNotifier: allocation moved into the
        // existing 300ms/600ms deferredTasks.schedule() calls below (WhatsApp-style
        // aggressive lazy init — was previously `new`'d here unconditionally
        // on every chat open even though their real work already waited).
        // reactionController, editHistoryController, pollController,
        // starredController, contactShareController, locationShareController,
        // searchController, exportController, emojiBurstController,
        // viewOnceController: now fully on-demand via getXController(), see
        // the lazy-getter block near the field declarations above.

        // View-once maintenance: flush persisted pending deletes + daily tombstone purge.
        // Cheap prefs check on a bg thread; controller is only built when work is due.
        // v1371: in-memory memo — a chat already found clean this process skips the bg hop + prefs read entirely.
        if (!ChatViewOnceController.Memo.isClean(chatId)) {
            final String voChatId = chatId;
            final android.content.Context voCtx = getApplicationContext();
            com.callx.app.utils.AppBgExecutor.execute(() -> {
                if (ChatViewOnceController.isMaintenanceDue(voCtx, voChatId)) {
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) getViewOnceController().runMaintenance();
                    });
                }
            });
        }

        setupToolbar();
        mark("a11 setupToolbar");
        themeController.applyScreenTheme();
        mark("a13 applyScreenTheme");
        setupPagingRecyclerView();   // RecyclerView + adapter ready (no Room yet)
        // v1373: view-once RAM prefetch only runs while the list is idle (deferred during scroll/fling).
        com.callx.app.conversation.controllers.ViewOnceRamPrefetch.attach(binding.rvMessages);
        // v1376: warm the forward-target list (Room users -> process cache) once, after the first frame.
        android.os.Looper.myQueue().addIdleHandler(() -> {
            try {
                Class.forName("com.callx.app.activities.ContactsActivity")
                        .getMethod("prewarm", android.content.Context.class)
                        .invoke(null, getApplicationContext());
            } catch (Throwable ignored) { }
            return false;
        });
        // v1373: warm the controller once per process, after the first frame, so the FIRST view-once tap
        // does not pay class load + init. Every later chat open registers nothing.
        if (!VO_CONTROLLER_WARMED.get()) {
            android.os.Looper.myQueue().addIdleHandler(() -> {
                if (VO_CONTROLLER_WARMED.compareAndSet(false, true) && !isFinishing() && !isDestroyed()) {
                    getViewOnceController();
                }
                return false;
            });
        }
        mark("toolbar+paging RV done");
        setupInputBar();
        mark("setupInputBar done");
        if (isOfficialChat()) setupOfficialChat();
        setupMentionController();
        setupBackPressHandler();
        if (!isOfficialChat()) setupSwipeToReply();
        restoreReplyIfAny(savedInstanceState);
        setupFabBackToLatest();
        setupStickyDateHeader();
        // PERF: single consolidated OnScrollListener for rv_messages — see
        // attachUnifiedMessagesScrollListener()'s doc. Must come after the
        // setup*() calls above/setupFabBackToLatest() so their state
        // (hideStickyDateHeaderRunnable, etc.) is ready. Header auto-hide was
        // removed entirely (see note near attachUnifiedMessagesScrollListener) —
        // the header is now permanently fixed at the top.
        attachUnifiedMessagesScrollListener();
        // v828: network callback + outbox banner are not needed for the first frame.
        binding.getRoot().post(() -> {
            if (!isFinishing() && !isDestroyed() && binding != null) setupNetworkMonitor();
        });

        // WHATSAPP-LEVEL INSTANT REOPEN (root-cause fix — see
        // seedInstantRenderFromCache() doc): the old approach here dropped
        // the warm-cache submission entirely to dodge a duplicate-render
        // flicker, which meant EVERY open — warm or cold — sat blank until
        // the full onDbReady -> flush -> Room Paging3 chain finished, i.e.
        // "warm reopen looks exactly like a cold load." That's the actual
        // bug being fixed here.
        //
        // The real fix is to kill the flicker at its source instead of
        // removing the fast path: build the cached seed with the SAME
        // date-separator rows the real Paging3 pipeline inserts (see
        // withDateSeparators()), so when Room's real page lands a moment
        // later DiffUtil sees a structurally-identical list and no-ops —
        // one render pass, not two. Room + Firebase remain the only
        // sources of truth; this only ever paints what Room itself wrote
        // into the cache last time this chat was open.
        seedInstantRenderFromCache();

        // PERF FIX: don't flash shimmer for fast/cached loads — schedule it
        // 150ms out instead of showing it unconditionally right away. See
        // shimmerShowRunnable above. Cancelled in addLoadStateListener the
        // moment real data (cached or fresh) actually arrives. Skipped
        // entirely on a warm-cache hit — there's already content on screen.
        // Cold loads (first-ever open this session / no warm cache) still
        // get the shimmer after the short delay below, instead of sitting
        // on a bare llEmptyChat-style blank screen.
        if (!LastMessagesCache.getInstance().has(chatId)) {
            shimmerHandler.postDelayed(shimmerShowRunnable, SHIMMER_SHOW_DELAY_MS);
        }

        // Firebase listener IMMEDIATELY lagao — DB ready hone se pehle bhi
        // messages queue mein buffer hote hain (pendingUpserts map mein).
        // Jab DB ready hoga tab flush hoga — sab ek saath render hoga.
        startRealtimeListenerEarly();
        // ULTRA-OPT (presence-aware throttling): one lightweight listener
        // for the whole chat lifetime — see field doc above.
        // PERF: this listener only gates pending-tick status listeners (deferredStatusIds) - nothing on the first
        // frame reads it, so attach it right AFTER the first traversal instead of inside onCreate's sync part.
        binding.getRoot().post(() -> {
            if (!isFinishing() && !isDestroyed() && binding != null) attachPartnerPresenceListener();
        });

        // Presence: toolbar mein online/typing dikhane ke liye turant chahiye
        presenceController.init();

        // STEP 2 [BACKGROUND-OR-SYNC]: DB warm karo
        //
        // PERF FIX v15: Pehle yahan unconditionally ioExecutor.execute() →
        // runOnUiThread() lagaya jaata tha — chahe DB already warm ho
        // (common case: app-start prewarm already chal gaya, ya yeh dusra/
        // teesra chat screen hai is session mein). Yeh 2 thread-hops khud
        // Handler-queue delay add karte hain (har hop ek extra message-loop
        // cycle), bhale hi koi real I/O na ho — isi wajah se "2 second baad
        // message load" jaisa lag rha tha chahe Room query khud fast thi.
        //
        // AppDatabase.getInstance() jab sInstance already set hai, sirf ek
        // synchronized null-check hai (no I/O) — isliye warm case mein use
        // SEEDHA main thread pe call karna safe hai. Sirf cold case mein
        // (SQLCipher load + migrations + file I/O) background thread chahiye.
        mark("listeners attached, db warm=" + AppDatabase.isWarm());
        if (AppDatabase.isWarm()) {
            // FAST PATH: same frame, synchronous — koi thread-hop nahi.
            db = AppDatabase.getInstance(this);
            onDbReady();
        } else {
            // COLD PATH: pehli baar DB build ho rahi hai — background thread
            // zaroori hai taaki SQLCipher/migration I/O main thread block na kare.
            safeIoExecute(() -> {
                db = AppDatabase.getInstance(this);
                runOnUiThread(this::onDbReady);
            });
        }
        mark("onCreate end (sync part)");
        getWindow().getDecorView().post(() -> mark("first post-onCreate frame tick"));
        {
            final android.view.View dv = getWindow().getDecorView();
            dv.getViewTreeObserver().addOnGlobalLayoutListener(
                    new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                        @Override public void onGlobalLayout() {
                            dv.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                            mark("first measure+layout done");
                        }
                    });
        }
        // Closes TraceSectionMetric("ChatActivity#onCreate") opened at top of method.
        android.os.Trace.endSection();
    }

    // v835: chat-open timing marks (µs since onCreate start) → OpenPerfLog.
    private long t0;
    private void mark(String label) {
        long us = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1000L;
        com.callx.app.debug.OpenPerfLog.add(label + " = " + us + " µs");
    }

    private boolean lastMsgCachePrimed;   // main-thread only

    /** Seeds LastMessagesCache (+ disk snapshot) from Room once per open. Moved out of onDbReady() - see call site. */
    private void primeLastMessagesCacheOnce() {
        if (lastMsgCachePrimed || db == null || chatId == null) return;
        lastMsgCachePrimed = true;
        safeIoExecute(() -> {
            if (db == null) return;
            // FLICKER FIX: keep the Room first page at the same 20-message
            // window used by LastMessagesCache and its disk snapshot. That
            // makes the warm generation and real generation structurally
            // identical when nothing changed, so reconciliation is a no-op.
            java.util.List<MessageEntity> entities = db.messageDao().getLastMessagesAsc(chatId, INITIAL_LOAD);
            java.util.List<Message> models = new java.util.ArrayList<>(entities.size());
            for (MessageEntity e : entities) models.add(entityToModel(e));
            LastMessagesCache.getInstance().setHiddenIds(chatId, db.messageDao().getHiddenMessageIds(chatId)); // v977
            LastMessagesCache.getInstance().seed(chatId, models);
            LastMessagesDiskCache.saveAsync(this, currentUid, chatId, models);
        });
    }

    /** v1407: no unreadHint -> size the first page from Room (indexed COUNT, off main) before building the Pager. */
    private void attachPagerAfterUnreadCount() {
        safeIoExecute(() -> {
            long count = 0L;
            try {
                final long boundary = unreadBoundaryTs();
                if (boundary > 0L && db != null) {
                    count = db.messageDao().countMessagesAfterTimestamp(chatId, boundary);
                }
            } catch (Exception e) {
                android.util.Log.w("ChatActivity", "unread count failed, using default page", e);
            }
            final long rows = count;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                openRowsAfterBoundary = rows;
                observePagedMessages();
                markMessagesReadOnOpen();
            });
        });
    }

    // v1489: "jump_msg_id" (mini-player strip tap): open the chat AT that bubble. Resolved once the first rows are in the adapter,
    // then the SAME path as tapping a reply quote (indexed hit, else Room cursor -> windowed pager around the message + flash).
    private String pendingJumpMsgId;
    private long pendingJumpTs;   // v1490: > 0 -> the FIRST pager attach is anchored on this message (no bottom flash, no 2nd load)

    private void takeJumpExtra(@Nullable Intent it) {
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
        if (pagingAdapter.getItemCount() > 0) { runPendingJump(); return; }   // v1491: synchronous (no extra frame)
        final kotlin.jvm.functions.Function0<kotlin.Unit>[] h = new kotlin.jvm.functions.Function0[1];
        h[0] = () -> {
            if (pagingAdapter.getItemCount() > 0) {
                pagingAdapter.removeOnPagesUpdatedListener(h[0]);
                if (binding != null) runPendingJump();   // v1491: same pass as the diff -> first drawn frame is already on the target
            }
            return kotlin.Unit.INSTANCE;
        };
        pagingAdapter.addOnPagesUpdatedListener(h[0]);
    }

    private void runPendingJump() {
        final String id = pendingJumpMsgId;
        if (id == null || isFinishing() || isDestroyed() || binding == null || pagingAdapter == null) return;
        final long ts = pendingJumpTs;
        pendingJumpMsgId = null;
        pendingJumpTs = 0L;
        scrollToEndPending = false;   // the initial "stick to newest" must not undo the jump
        userTouchedList = true;
        isUserAtBottom = false;
        final int inWindowPos = ts > 0L ? pagingAdapter.positionOfMessage(id) : -1;
        if (inWindowPos >= 0) {
            // v1491: anchored first attach -> position is known; centred scroll in this very pass + flash (no navigate/IO/post chain)
            MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
            MessageHighlightAnimator.scrollCentered(binding.rvMessages, inWindowPos);
            MessageHighlightAnimator.flashWhenLaidOut(binding.rvMessages, inWindowPos);
        } else if (ts <= 0L) {
            navigateToOriginalMsg(id, null);
        } else {
            jumpToMessageViaAnchor(id, ts, id);              // v1490: cursor known from the strip -> no Room getMessageById hop
        }
    }

    private void onDbReady() {
        mark("db ready (onDbReady)");
        if (isFinishing() || isDestroyed()) return;
        takeJumpExtra(getIntent());
        scheduleJumpWhenLoaded();

        // Flush the Firebase replay before attaching the first Pager. This
        // prevents "Pager first render -> Room write -> Pager refresh" during
        // the same open, which was the second source of duplicate drawing.
        writeFlushHandler.removeCallbacks(writeFlushRunnable);
        flushPendingRoomWrites(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (unreadHintExtra() >= 0L) {
                observePagedMessages();
                markMessagesReadOnOpen();
            } else {
                attachPagerAfterUnreadCount();
            }
        });


        // PERF FIX: prime/refresh LastMessagesCache from Room — the actual
        // source of truth — so the warm-render fast path in onCreate() has
        // accurate data NEXT time this chat is opened. Cheap indexed query
        // (DESC+LIMIT on chatId+timestamp index, see MessageDao), runs once
        // in the background and never touches the UI thread.
        // PERF: this re-reads the same Room first page the Pager is loading right now (same SQLCipher DB) and only
        // primes the warm cache for the NEXT open - so it runs ~1s after open (or at pause, whichever is first)
        // instead of competing with the first page load.
        deferredTasks.schedule(1000L, this::primeLastMessagesCacheOnce);

        // Non-critical 300ms baad
        deferredTasks.schedule(300, () -> {
            // v1278 PERF (#3): playback-presence listener is attached lazily (first audio/video bubble), not on every open
            // v1388: the waveform controller shares presence's chatRecording observer (no 2nd Firebase listener)
            getRecordingPreviewController().init();
            if (presenceController != null) {
                presenceController.setPartnerRecordingListener(
                        getRecordingPreviewController()::onPartnerRecordingChanged);
            }
            getLiveTypingController().init();
            getScreenshotNotifier().init();
        });

        // Low-priority 600ms baad
        deferredTasks.schedule(600, () -> {
            getPinController().init();
            // v1370: scheduled-send banner — answered from an in-memory index (zero DB on the open path
            // after the first chat in a process). The controller is only built when this chat has a
            // pending row; no Firebase listener, no allocation for the ~99% of chats without one.
            final String schedChatId = chatId, schedUid = currentUid;
            if (schedChatId != null && schedUid != null) {
                if (com.callx.app.conversation.controllers.ScheduledPendingIndex.isLoadedFor(schedUid)) {
                    if (com.callx.app.conversation.controllers.ScheduledPendingIndex.has(schedChatId)) {
                        getScheduledSendController().init();
                    }
                } else {
                    safeIoExecute(() -> {
                        com.callx.app.conversation.controllers.ScheduledPendingIndex
                                .load(db.scheduledMessageDao(), schedUid);
                        if (com.callx.app.conversation.controllers.ScheduledPendingIndex.has(schedChatId)) {
                            runOnUiThread(() -> {
                                if (!isFinishing() && !isDestroyed()) getScheduledSendController().init();
                            });
                        }
                    });
                }
            }
            // (The deferred partner-node read that used to live here existed only for the
            // reel/x/YouTube toolbar badges — removed together with them. The avatar fallback
            // read is still triggered from setupToolbar() when no avatar is known.)
        });

        // Background cleanup (10s baad — load se compete na kare)
        //
        // GAP FIX (#3 — offline history loss): this used to be an
        // unconditional db.messageDao().pruneOldMessages(chatId, 500) —
        // every single chat open hard-deleted anything beyond the last 500
        // messages, so a chat's older history quietly disappeared from
        // local disk on a schedule that had nothing to do with whether the
        // device actually needed the space. Routed through
        // ChatRepository#pruneOldMessagesIfLowStorage instead: it's now a
        // genuine no-op (not even a DB read) unless the device is actually
        // low on storage, and only prunes down to a much more generous
        // floor (see keepCountWhenLow below) when it does trigger.
        //
        // BUG FIX: pruneOldMessages() pehle turant (no delay) chal raha tha
        // har chat open pe. A table-wide Room observer is deliberately not
        // used for this hand-written PagingSource: a DELETE in any other chat
        // would otherwise refresh this screen too. Current-chat writes now
        // trigger an explicit refresh through the Activity instead.
        deferredTasks.schedule(10_000L, () -> {
            com.callx.app.repository.ChatRepository repo =
                    com.callx.app.repository.ChatRepository.getInstance(getApplicationContext());
            repo.pruneOldMessagesIfLowStorage(getApplicationContext(), chatId, 2000);
            // ULTRA-OPT: unconditional (not storage-gated) but a much higher
            // ceiling — see pruneOldMessagesIfOverHardCap's class doc. Keeps
            // a runaway/very-old chat's local Room footprint bounded even on
            // a device with plenty of free storage, without touching the
            // vast majority of chats that never come close to the cap.
            repo.pruneOldMessagesIfOverHardCap(chatId,
                    com.callx.app.repository.ChatRepository.LOCAL_MESSAGE_HARD_CAP);
        });
        deferredTasks.schedule(10_000L, this::scheduleExpiryCleanup);
        deferredTasks.schedule(3_000L, () ->
                ChatRepository.getInstance(this).preloadRecentChats(chatId));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        final String npu = intent.getStringExtra("partnerUid");
        if (npu == null || npu.equals(partnerUid)) { takeJumpExtra(intent); scheduleJumpWhenLoaded(); }
        if (intent.getBooleanExtra("show_unblock_joy", false)) {
            binding.getRoot().postDelayed(() -> getBlockController().checkAndShowUnblockJoy(), 600);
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
        // System bars ka hide state window focus lose hone par (dialog, share
        // sheet, notification shade) reset ho sakta hai — focus wapas aate hi
        // dobara hide karo taaki status bar ki jagah gap na dikhe.
        if (hasFocus) {
            applyChatDisplayMode();
        }
    }

    /**
     * PERF (no more resubscribe-on-rotate): ChatActivity now declares
     * android:configChanges="orientation|screenSize|screenLayout|
     * keyboardHidden" in the manifest, so a device rotation no longer
     * destroys and recreates this Activity — which used to tear down AND
     * freshly re-subscribe messageListener/historyListener/
     * partnerPresenceListener (plus rebuild every controller, the adapter,
     * etc.) on every single rotation, even though none of that data
     * actually needed to change, only the layout. This override is what
     * that manifest flag requires the system to call instead of
     * recreating; nothing here needs to touch the Firebase listeners at
     * all since they're completely orientation-independent — only
     * display-mode (status/nav bar) re-assertion is relevant, same as the
     * existing onWindowFocusChanged/onResume calls already do.
     */
    @Override
    public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // v1481 PERF: only a day/night flip needs the FORCED re-apply (bar colours / icon contrast). Rotation, screenSize,
        // keyboardHidden... just verify the real bar state (cheap, re-asserts only if the system really changed the bars).
        final boolean nightFlip = (newConfig.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) != lastUiNightMode;
        applyChatDisplayMode(nightFlip);
        handlePossibleNightModeChange(newConfig);
    }

    /**
     * WhatsApp-level dark/light switch: previously "uiMode" wasn't in the
     * manifest's configChanges, so toggling system theme while this chat was
     * open destroyed and recreated the whole Activity — fresh Firebase
     * listeners, adapter/RecyclerView rebuilt from scratch, a visible
     * flicker and a scroll-position jump. Now the system calls
     * onConfigurationChanged() instead of recreating, and this method does
     * exactly what WhatsApp does: re-skins the already-live screen in place.
     *
     * Colors resolved via ContextCompat.getColor()/theme attrs automatically
     * return the new day/night value the moment the Activity's Configuration
     * updates (which has already happened by the time this runs) — no
     * special-casing needed there. What DOES need an explicit nudge:
     *   1. Toolbar / root / input-row / wallpaper — re-applied via the
     *      existing refreshScreenTheme() hook (same one Chat Customization
     *      already uses to live-update these views).
     *   2. Status bar icon contrast (dark icons on light theme / light icons
     *      on dark theme) — the theme attribute that normally sets this only
     *      applies at window creation, which no longer happens here.
     *   3. Every already-bound message bubble — MessageBubbleCanvasView
     *      resolves bubble/text/tick colors from resources inside its own
     *      bind path, so re-running that bind path is enough to redraw the
     *      chat with the new theme; no per-view API needed.
     *
     *      PERF: this used to call pagingAdapter.notifyDataSetChanged(),
     *      which forces a full rebind of the ENTIRE message list on every
     *      theme toggle — expensive and pointless on a long chat, since
     *      only the rows currently on screen are visible to the user.
     *      notifyThemeChanged() reuses the same visible-range-only payload
     *      path already used for multi-select, so a theme flip repaints
     *      just the on-screen bubbles (+ a small prefetch buffer) instead
     *      of the whole conversation.
     */
    private void handlePossibleNightModeChange(android.content.res.Configuration newConfig) {
        com.callx.app.utils.BubbleColorStore.syncUiMode(newConfig.uiMode);   // v930: before any adapter notify
        int newNightMode = newConfig.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        if (newNightMode == lastUiNightMode) return; // some other config change — nothing to re-theme
        lastUiNightMode = newNightMode;

        boolean isNight = newNightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES;

        if (themeController != null) themeController.applyScreenThemeForNightFlip();

        // v833: header icons/text + input pill/EditText/icon bar resolve their colors at inflate time and
        // this Activity is not recreated on uiMode, so re-resolve them here (see ChatNightModeRefresher).
        if (binding != null) {
            com.callx.app.chat.ui.ChatNightModeRefresher.refresh(this, binding);
            if (binding.btnViewOnce != null) {
                binding.btnViewOnce.setImageBitmap(
                        com.callx.app.chat.ui.IconTintCache.get(this,
                                com.callx.app.chat.R.drawable.ic_view_once,
                                com.callx.app.chat.R.color.chat_input_text,
                                dp(22)));
                setViewOnceMode(isViewOnceModeOn); // restores idle/active color filter state
            }
        }

        androidx.core.view.WindowInsetsControllerCompat insetsController =
                androidx.core.view.WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (insetsController != null) {
            insetsController.setAppearanceLightStatusBars(!isNight);
            insetsController.setAppearanceLightNavigationBars(!isNight);
        }

        if (pagingAdapter != null) pagingAdapter.notifyThemeChanged();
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

    private boolean firstResumeWorkDone;

    /** Work that must happen on resume but is not needed to draw the first frame (see onResume). */
    private void runResumeWork() {
        if (isFinishing() || isDestroyed() || binding == null) return;
        // Deferred by a frame: if the user already left, publishing "in chat" now would be wrong.
        if (!getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return;
        if (messageSender != null && partnerUid != null && !partnerUid.isEmpty()) {
            messageSender.insertSecurityEventIfPending(partnerUid, partnerName);
        }
        mark("r2b insertSecurityEventIfPending");
        if (presenceController != null) {
            presenceController.setOurInChatScreen(true);
            mark("r3a setOurInChatScreen");
            presenceController.onScreenResumed();
        }
        if (recordingPreviewController != null) recordingPreviewController.onScreenResumed();
        if (screenshotNotifier != null) screenshotNotifier.onScreenResumed();
    }

    @Override
    protected void onResume() {
        mark("onResume begin");
        super.onResume();
        com.callx.app.conversation.MediaAlbumDialog.onHostResume();
        final boolean fromViewer = pauseWorkDeferred;   // viewer closed: pause work was skipped, so skip its mirror too
        pauseWorkDeferred = false;
        if (!fromViewer) registerDateChangeReceiver();
        com.callx.app.utils.BubbleColorStore.syncUiMode(getResources().getConfiguration().uiMode);   // v930
        applyBubbleColorChangeIfAny();
        // v1072: returning from the wallpaper preview screen -> show the new wallpaper (tag compare: free when unchanged)
        if (themeController != null) themeController.applyWallpaper();
        mark("r1 super.onResume");
        // Re-assert chosen display mode (system can restore bars after
        // returning from a picker / dialog / app-switch).
        // v1080: coming back from the media viewer the bars are unchanged BY DESIGN (the viewer shares this window's
        // bar state), and onWindowFocusChanged(true) re-asserts right after anyway -> skip the duplicate pass here.
        if (!fromViewer) applyChatDisplayMode();
        mark("r2a applyChatDisplayMode");

        // E2EE: surface a "security code changed" system bubble if one
        // fired while this chat was closed/backgrounded (most commonly:
        // an FCM push decrypted by CallxMessagingService detected the
        // partner's identity key changed). See
        // ChatMessageSender#insertSecurityEventIfPending /
        // E2EEncryptionManager#persistSecurityAlert.

        // v8: pick the docked mini reel player back up if the user had one
        // playing when they opened this chat (handed off in ChatListAdapter
        // right before startActivity, or still active from an even earlier
        // screen). Same ExoPlayer instance, no reload — video keeps playing.
        if (!fromViewer) com.callx.app.docked.DockedOverlayRegistry.attachIfActiveAndHidden(this);
        mark("r2c DockedOverlay attach");

        // Publish that we currently have THIS chat screen open & foregrounded,
        // so the partner's chat header can show "active in this chat".
        // PERF: on the FIRST resume of this open, the security-event insert, the "in chat" presence write and the
        // recording/screenshot resume hooks run right after the first traversal instead of inside the cold-open
        // frame. Later resumes (back from background) run inline as before.
        if (!fromViewer) {
            if (!firstResumeWorkDone && binding != null) {
                firstResumeWorkDone = true;
                binding.getRoot().post(this::runResumeWork);
            } else {
                runResumeWork();
            }
        }
        mark("r3 docked+presence");

        // Grouped-media gallery (MediaViewerActivity) swipe-up-to-reply
        // handoff — see GalleryReplyBridge for why this can't be a direct
        // call from the viewer.
        if (chatId != null && pagingAdapter != null) {
            int itemIdx = GalleryReplyBridge.peekItemIndex(chatId);
            String replyMsgId = GalleryReplyBridge.consumeIfMatches(chatId);
            if (replyMsgId != null) {
                Message rm = pagingAdapter.findMessageById(replyMsgId);
                if (rm != null) startReply(rm, itemIdx);
            }
        }

        // Gallery "Forward" (whole group or selected items) handoff.
        if (chatId != null && pagingAdapter != null) {
            String[] fwdMsgIdHolder = new String[1];
            java.util.List<Integer> fwdIndices =
                    GalleryForwardBridge.consumeIfMatches(chatId, fwdMsgIdHolder);
            if (fwdIndices != null && fwdMsgIdHolder[0] != null) {
                Message gm = pagingAdapter.findMessageById(fwdMsgIdHolder[0]);
                if (gm != null) forwardGalleryMessage(gm, fwdIndices);
            }
        }

        // Gallery per-item delete/star/caption-edit handoff.
        if (chatId != null && pagingAdapter != null) {
            GalleryItemActionBridge.PendingAction pa = GalleryItemActionBridge.consumeIfMatches(chatId);
            if (pa != null && pa.messageId != null) {
                Message gm = pagingAdapter.findMessageById(pa.messageId);
                if (gm != null) applyGalleryItemAction(gm, pa);
            }
        }

        // MediaViewerActivity "Edit" action handoff — view a sent/received
        // photo, tweak it in MediaEditActivity, and resend as a new
        // message (see GalleryEditBridge).
        if (chatId != null && mediaController != null) {
            GalleryEditBridge.Pending editPending = GalleryEditBridge.consumeIfMatches(chatId);
            if (editPending != null) {
                mediaController.sendEditedMedia(Uri.parse(editPending.uri), editPending.caption, editPending.isHD);
            }
        }

        // PERF: ChatMediaPreloader is the single media look-ahead path.
        // Do not also warm the last N cached messages here: that onResume
        // preload overlaps the adaptive scroll window and duplicates both
        // network/decode work and Glide memory pressure.
        mark("onResume end");
    }

    // ─────────────────────────────────────────────────────────────────────
    // GLIDE CACHE WARM-UP
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Silent no-op Glide target used purely to warm the in-memory and on-disk
     * Glide caches before the RecyclerView asks for those images.
     *
     * Why CustomTarget and not just preload(w, h)?
     *   • preload() returns a fire-and-forget Target that Glide holds only
     *     weakly — it can be collected before the decode finishes under
     *     memory pressure, making the cache-warm guarantee unreliable.
     *   • A strong reference held in {@link #activePreloadTargets} keeps
     *     every request alive until onResourceReady() fires, at which point
     *     the decoded Bitmap is guaranteed to be in Glide's LRU memory cache.
     *     onResourceReady() intentionally does nothing — the cache entry IS
     *     the side-effect we want.
     *   • Instances are cleared (and the requests cancelled) in
     *     {@link #clearActivePreloadTargets()}, called from onPause() and
     *     onDestroy(), so they never outlive the activity.
     *
     * Dimensions are passed at construction time so each target matches the
     * actual pixel size the RecyclerView will request — Glide's memory-cache
     * key is size-specific, so a mismatch means the preloaded entry is never
     * reused by the adapter.
     */
    private static final class WarmCacheTarget extends CustomTarget<android.graphics.drawable.Drawable> {

        /** @param widthPx  exact pixel width the RecyclerView will request */
        WarmCacheTarget(int widthPx, int heightPx) {
            super(widthPx, heightPx);
        }

        @Override
        public void onResourceReady(
                @NonNull android.graphics.drawable.Drawable resource,
                @androidx.annotation.Nullable Transition<? super android.graphics.drawable.Drawable> transition) {
            // Intentionally empty — the decoded Bitmap is already stored in
            // Glide's LRU memory cache as a side-effect of this call completing.
        }

        @Override
        public void onLoadCleared(
                @androidx.annotation.Nullable android.graphics.drawable.Drawable placeholder) {
            // Intentionally empty — we hold no view reference to null out.
        }
    }

    /**
     * Reads the last ≤10 image/gif/video messages from the in-memory
     * {@link LastMessagesCache} (zero I/O — already populated on previous
     * open or from onDbReady's seed) and fires a Glide preload of each
     * message's THUMBNAIL (never full-res) via a strongly-held
     * {@link WarmCacheTarget}.
     *
     * Debounced: consecutive onResume() calls within {@link #PRELOAD_DEBOUNCE_MS}
     * (e.g. returning from a system permission dialog) are ignored.
     *
     * Pixel size (200x200) matches what MessagePagingAdapter's bubble
     * thumbnail requests at runtime so every preloaded Bitmap is reused
     * directly from Glide's LRU memory cache without a re-decode. Full
     * resolution is intentionally never preloaded here — it only loads
     * when the user taps a bubble (WhatsApp-style lazy media).
     */
    private void preloadLastImageMessages() {
        if (chatId == null || isFinishing() || isDestroyed()) return;

        // Debounce — skip if we ran less than PRELOAD_DEBOUNCE_MS ago.
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastPreloadTimeMs < PRELOAD_DEBOUNCE_MS) return;
        lastPreloadTimeMs = nowMs;

        java.util.List<Message> cached = LastMessagesCache.getInstance().get(chatId);
        if (cached == null || cached.isEmpty()) return;

        int preloaded = 0;
        // Walk newest → oldest so the most-likely-visible images are decoded
        // first (conversation is anchored at the bottom).
        for (int i = cached.size() - 1; i >= 0 && preloaded < 10; i--) {
            Message m = cached.get(i);
            if (m == null || Boolean.TRUE.equals(m.deleted)) continue;

            String url     = null;
            int    widthPx = 200;   // thumbnail size, not bubble/full size
            int    htPx    = 200;

            if ("image".equals(m.type) || "gif".equals(m.type) || "sticker".equals(m.type)) {
                // PERF FIX (WhatsApp-style lazy media): preload the THUMBNAIL
                // only, not the full-resolution mediaUrl. This used to load
                // m.mediaUrl at 720x720 for up to 10 images EVERY time the
                // chat screen opened (onResume) — a real full-quality
                // download per image, even for media the user never tapped.
                // That's why opening the chat looked like it was
                // "downloading everything," and tapping an image afterward
                // looked like "nothing downloads" — it was already fetched.
                // Full resolution now only ever loads on demand, when the
                // user actually taps a bubble (see MessagePagingAdapter's
                // image click → showImageActionSheet/MediaViewerActivity).
                String rawFallback = (m.mediaUrl != null && !m.mediaUrl.isEmpty()) ? m.mediaUrl : m.imageUrl;
                url = (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty())
                        ? m.thumbnailUrl
                        // No real thumbnailUrl — derive a lightweight Cloudinary
                        // transform URL instead of preloading the raw full-res
                        // asset (see CloudinaryUploader.deriveThumbUrl). Force
                        // webp explicitly so the preloaded bytes land in the
                        // same, guaranteed-smaller format the real bind will
                        // request (f_auto could otherwise negotiate a
                        // different format and miss this warm cache entry).
                        : com.callx.app.utils.CloudinaryUploader.deriveThumbUrl(rawFallback, 200, "webp");
                widthPx = 200; htPx = 200;
            } else if ("video".equals(m.type)) {
                // For video we only preload the thumbnail — full assets are
                // streamed on demand and far too large to cache eagerly.
                url = m.thumbnailUrl;
                widthPx = 200; htPx = 200;
            }

            if (url == null || url.isEmpty()) continue;

            // Build a strongly-referenced target so Glide cannot collect it
            // before the decode finishes.  Glide.with(Activity) is main-thread-
            // safe here because onResume() always runs on the main thread.
            WarmCacheTarget target = new WarmCacheTarget(widthPx, htPx);
            activePreloadTargets.add(target);

            Glide.with(this)
                    .load(url)
                    .override(widthPx, htPx)
                    .into(target);

            preloaded++;
        }
    }

    // ── Media viewer is a translucent overlay on top of this chat ─────────────────────────────────
    // Opening it used to run the full onPause (presence "left chat" writes, typing clear, Room snapshot,
    // draft flush, docked-overlay detach ...) and closing it the full onResume (presence "back in chat", etc.):
    // a burst of Firebase writes + main-thread work exactly while the dock animation plays. While the viewer
    // is up the user is still in this chat, so that work is skipped and, if the app is backgrounded from the
    // viewer (onStop without an onResume), it runs then instead.
    private long viewerLaunchUptimeMs;
    private boolean pauseWorkDeferred;

    @Override
    public void startActivity(android.content.Intent intent, @Nullable Bundle options) {
        if (intent != null && intent.getComponent() != null
                && intent.getComponent().getClassName().endsWith(".MediaViewerActivity")) {
            viewerLaunchUptimeMs = android.os.SystemClock.uptimeMillis();
        }
        super.startActivity(intent, options);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (pauseWorkDeferred) {          // left for real (Home / another screen) while the viewer was up
            pauseWorkDeferred = false;
            runPauseWork();
        }
        // Chat Lock: leaving a locked chat re-locks it — the next onCreate
        // (or a fresh attachIfLocked call) will demand auth again. Only
        // clears the in-memory session flag; the encrypted locked-chat-ids
        // set itself is untouched.
        if (partnerUid != null && !partnerUid.isEmpty()) {
            com.callx.app.lock.ChatLockGate.onHostStopped(partnerUid);
        }
    }

    // ── Midnight / timezone rollover: re-resolve "Today"/"Yesterday" on visible date chips ──
    private long dateRowsTodayKey = Long.MIN_VALUE;
    private android.content.BroadcastReceiver dateChangeReceiver;

    private void registerDateChangeReceiver() {
        // Day may have rolled over while we were paused (receiver is only registered while resumed).
        refreshDateRowsIfDayChanged(false);
        if (dateChangeReceiver != null) return;
        dateChangeReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent i) {
                MessagePagingAdapter.invalidateTimeCache();
                refreshDateRowsIfDayChanged(true);
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(android.content.Intent.ACTION_DATE_CHANGED);
        f.addAction(android.content.Intent.ACTION_TIME_CHANGED);
        f.addAction(android.content.Intent.ACTION_TIMEZONE_CHANGED);
        try { registerReceiver(dateChangeReceiver, f); } catch (Throwable ignored) { dateChangeReceiver = null; }
    }

    private void unregisterDateChangeReceiver() {
        if (dateChangeReceiver == null) return;
        try { unregisterReceiver(dateChangeReceiver); } catch (Throwable ignored) { }
        dateChangeReceiver = null;
    }

    private void refreshDateRowsIfDayChanged(boolean force) {
        PagingDateLabels.refreshNow();
        final long today = PagingDateLabels.todayKey();
        if (!force && today == dateRowsTodayKey) return;
        final boolean first = dateRowsTodayKey == Long.MIN_VALUE;
        dateRowsTodayKey = today;
        if (first && !force) return; // initial resume: nothing was rendered under an older day
        if (binding != null && pagingAdapter != null) {
            pagingAdapter.refreshVisibleDateRows(binding.rvMessages);
            if (stickyDateChip != null) stickyDateChip.reset();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        primeLastMessagesCacheOnce();   // PERF: no-op if the deferred run already happened; keeps the warm cache fresh on a quick exit
        if (presenceController != null) presenceController.resetUnreadOnLeave();
        final boolean toViewer = viewerLaunchUptimeMs != 0L
                && android.os.SystemClock.uptimeMillis() - viewerLaunchUptimeMs < 3000L;
        viewerLaunchUptimeMs = 0L;
        if (toViewer && !isFinishing()) {
            pauseWorkDeferred = true;
            saveScrollState();            // cheap, and keeps the restore point fresh
            return;
        }
        runPauseWork();
    }

    private void runPauseWork() {
        unregisterDateChangeReceiver();
        persistLastMessagesSnapshotFromRoom();
        // v8: detach (not stop) the docked mini reel player before this
        // window goes away — playback continues invisibly; whichever
        // screen the user lands on next re-attaches it in its own onResume.
        com.callx.app.docked.DockedOverlayRegistry.detachIfShowing();

        // BUG FIX: reel-share long-press mini preview (ReelPeekPreviewController,
        // reached via ReelSharePeekBridge) is a raw PopupWindow — Android does
        // NOT auto-dismiss it when this Activity pauses (screen off, Home,
        // app-switch, opening another chat). Without this call its ExoPlayer
        // kept playing audio in the background indefinitely, invisibly, even
        // after leaving this chat or opening a different reel.
        ReelSharePeekBridge.dismiss(this);

        // WhatsApp-style: persist scroll position + last-seen-ts so we can
        // intelligently restore (or jump to first unread) on re-open.
        saveScrollState();
        flushDraftSave();
        if (presenceController != null) {
            presenceController.clearOurTypingStatus();
            // We've left this chat screen (backgrounded app, or navigated to
            // another screen) — partner should no longer see "active in this chat".
            presenceController.setOurInChatScreen(false);
            presenceController.clearViewingMessage();
            // Stop the partner's typing-dots bounce loop — no point animating
            // a strip nobody can see while we're backgrounded.
            presenceController.onScreenPaused();
            // If we left mid-recording, clear the recording badge on the partner's screen.
            if (isRecording) {
                presenceController.publishOurRecordingState(false);
                if (recordingPreviewController != null) recordingPreviewController.onOurRecordingStopped();
            }
        }
        if (recordingPreviewController != null) recordingPreviewController.onScreenPaused();
        if (screenshotNotifier != null) screenshotNotifier.onScreenPaused();
        if (liveTypingController != null) liveTypingController.clearOurPreview();
        lastTypingRearmMs = 0L;
        typingHandler.removeCallbacks(stopTypingRunnable);
        // ULTRA-OPT (WorkManager background sync): the in-Activity per-message
        // status listeners (pendingStatusListeners) are about to get torn
        // down in onDestroy(), so anything still "sent"/"delivered" right now
        // stops being tracked the instant this screen goes away. Hand off
        // whatever's still pending to a short-lived background Worker so a
        // read receipt that lands a few seconds after we leave doesn't sit
        // unsynced until the next reopen. Only worth enqueuing if there's
        // actually something in flight.
        if (!pendingStatusListeners.isEmpty() && currentUid != null) {
            com.callx.app.conversation.workers.ChatStatusSyncWorker.enqueue(
                    getApplicationContext(), chatId, currentUid);
        }
        // Feature 1: auto-close view-once dialog when app goes to background
        if (activeViewOnceDialog != null && activeViewOnceDialog.isShowing()) {
            activeViewOnceDialog.dismiss(); // triggers onDismissListener → doCleanupAndDelete
        }
        activeViewOnceDialog = null;
    }

    /**
     * Captures the latest Room window when this Activity leaves the foreground.
     * This covers local-first/offline sends that may not have reached Firebase
     * yet, so a process kill immediately after leaving still reopens with the
     * same last-known state.
     */
    private void persistLastMessagesSnapshotFromRoom() {
        if (db == null || chatId == null || currentUid == null
                || currentUid.isEmpty()) return;
        safeIoExecute(() -> {
            try {
                java.util.List<MessageEntity> entities =
                        db.messageDao().getLastMessagesAsc(chatId, INITIAL_LOAD);
                java.util.List<Message> models = new java.util.ArrayList<>(entities.size());
                for (MessageEntity e : entities) models.add(entityToModel(e));
                LastMessagesCache.getInstance().setHiddenIds(chatId, db.messageDao().getHiddenMessageIds(chatId)); // v977
                if (!models.isEmpty()) {
                    LastMessagesCache.getInstance().seed(chatId, models);
                    LastMessagesDiskCache.saveAsync(
                            getApplicationContext(), currentUid, chatId, models);
                }
            } catch (Exception e) {
                android.util.Log.w(TAG, "snapshot on pause failed", e);
            }
        });
    }

    @Override
    protected void onSaveInstanceState(@androidx.annotation.NonNull android.os.Bundle outState) {
        // BUG FIX (BLANK-SCREEN-ON-RETURN): onSaveInstanceState() fires any
        // time another Activity is about to come on top of this one — e.g.
        // opening the image picker, a profile screen, or ANY screen pushed
        // from the chat — NOT only when this Activity is actually being
        // destroyed. The old code below called
        // pagingAdapter.submitData(getLifecycle(), PagingData.empty()) here
        // to dodge a TransactionTooLargeException, which wipes out the
        // LIVE, ON-SCREEN adapter data (not a copy) every single time that
        // happens. Since the real Room/Firebase Pager only emits a fresh
        // PagingData on invalidation — not just because the differ was
        // cleared — nothing ever re-populated the adapter afterwards, so
        // returning from any screen you navigated to left the chat
        // permanently blank. This is exactly the reported bug.
        //
        // The TransactionTooLargeException this was guarding against is
        // already prevented correctly and much more cheaply by
        // binding.rvMessages.setSaveEnabled(false) (see
        // setupPagingRecyclerView()) — that alone stops the RecyclerView's
        // own view-hierarchy state (the actual 700KB+ payload) from ever
        // entering the saved-state bundle, with zero effect on what's
        // currently visible on screen. So the empty-submit here was both
        // redundant AND the root cause of the blank-screen bug — removed.
        // v819: keep the active reply across rotation / process death (tiny snapshot only).
        com.callx.app.chat.reply.ReplySnapshot.save(outState, replyingTo());
        try {
            super.onSaveInstanceState(outState);
        } catch (Exception e) {
            // Belt-and-suspenders: if something still tried to save a huge
            // state, log it but don't crash.
            android.util.Log.e("ChatActivity", "onSaveInstanceState size issue: " + e.getMessage());
        }
    }

    protected void onDestroy() {
        // v1347: hand a playing / paused song to the app-wide player and drop every listener that points at this Activity
        if (pagingAdapter != null) pagingAdapter.onChatScreenDestroyed();
        // v1062 LEAK FIX: StoryRingRegistry is a static map whose value (this::updateHeaderStoryRing) references this
        // Activity, and the key (avatar view) is reachable from the Activity -> a WeakHashMap can never free it.
        // Explicit unregister lets the destroyed chat Activity be collected.
        if (binding != null) com.callx.app.cache.StoryRingRegistry.unregister(binding.ivPartnerAvatar);
        if (moreMenu != null) moreMenu.dismiss();   // v942: never leak the popup window
        com.callx.app.debug.BubblePerfStats.stop(this);
        chatUiEventBatcher.cancel();
        super.onDestroy();
        flushDraftSave();
        if (draftController != null) draftController.release();
        // PERF ADV: this chat's Canvas ViewHolders may still be parked in
        // the now-shared/static RecycledViewPool with their click listener
        // pointing back at THIS adapter (see getSharedCanvasPool() doc).
        // Trim them out now instead of leaving this Activity reachable
        // until some future chat happens to reuse those exact pool slots.
        com.callx.app.conversation.MessagePagingAdapter.trimSharedCanvasPool();
        if (jankMonitor != null) { jankMonitor.detach(); jankMonitor = null; }
        // Pair with the bounded keepSynced(true) Query set when the Firebase
        // reference was created above. Persistence remains enabled for rows
        // touched by listeners; only active background syncing is stopped.
        if (messagesSyncQuery != null) {
            try { messagesSyncQuery.keepSynced(false); } catch (Exception ignored) {}
        }
        shimmerHandler.removeCallbacks(shimmerShowRunnable);
        shimmerHandler.removeCallbacks(transitionTimeoutRunnable);

        // LISTENER-LEAK FIX: remove from the exact Query each listener was
        // attached to (see field doc above) — removing from bare messagesRef
        // never matched and left these running forever across reopens.
        if (messageQuery != null && messageListener != null)
            messageQuery.removeEventListener(messageListener);
        // GAP FIX (stale edit/delete): historyQuery/historyListener are a
        // separate Query instance from messageQuery (different filter
        // params — limitToLast(HISTORY_WATCH_WINDOW) vs startAt(cursor)) —
        // same leak risk as messageQuery above if not removed from the
        // exact Query it was attached to.
        if (historyQuery != null && historyListener != null)
            historyQuery.removeEventListener(historyListener);
        // ULTRA-OPT (debounced detach): cancel any queued debounce-detach
        // runnables so they don't fire on this Handler after destroy — we're
        // about to remove every listener directly below anyway.
        statusDetachHandler.removeCallbacksAndMessages(null);
        pendingDetachRunnables.clear();
        // TICK FIX v2: detach every still-pending per-message status listener
        // (see pendingStatusListeners field doc) — each was attached to its
        // own messagesRef.child(id), not to messageQuery, so they need their
        // own removeEventListener calls or they'd leak the same way the old
        // blanket statusQuery listener did.
        if (messagesRef != null && !pendingStatusListeners.isEmpty()) {
            for (java.util.Map.Entry<String, ValueEventListener> e : pendingStatusListeners.entrySet()) {
                messagesRef.child(e.getKey()).removeEventListener(e.getValue());
            }
        }
        pendingStatusListeners.clear();
        // ULTRA-OPT: tear down the presence listener + any ids still
        // waiting on it, and drop the optimistic-tick bookkeeping — all
        // scoped to this Activity instance.
        detachPartnerPresenceListener();
        deferredStatusIds.clear();
        optimisticStatusFloor.clear();

        if (sessionHealedListener != null) {
            // PERF v836: getInstance() may still be building on a fresh process — never block main.
            final com.callx.app.utils.E2EEncryptionManager.SessionHealedListener rl = sessionHealedListener;
            final android.content.Context appCtx = getApplicationContext();
            new Thread(() -> {
                try {
                    com.callx.app.utils.E2EEncryptionManager.getInstance(appCtx)
                            .removeSessionHealedListener(rl);
                } catch (Throwable ignored) { }
            }, "e2e-unlisten").start();
        }

        // PERF FIX: flush any buffered Firebase→Room writes immediately
        // instead of losing them if the debounce window hadn't fired yet.
        writeFlushHandler.removeCallbacks(writeFlushRunnable);
        if (pendingPagingRefreshRunnable != null && binding != null) {
            binding.rvMessages.removeCallbacks(pendingPagingRefreshRunnable);
            pendingPagingRefreshRunnable = null;
        }
        flushPendingRoomWrites();

        lastTypingRearmMs = 0L;
        typingHandler.removeCallbacks(stopTypingRunnable);
        if (expiryRunnable != null) expiryHandler.removeCallbacks(expiryRunnable);
        if (pendingInputVisibilityUpdate != null) {
            inputVisibilityDebounceHandler.removeCallbacks(pendingInputVisibilityUpdate);
            pendingInputVisibilityUpdate = null;
        }

        if (connMgr != null && netCallback != null) {
            try { connMgr.unregisterNetworkCallback(netCallback); } catch (Exception ignored) {}
        }
        if (replyController != null) replyController.release();
        if (replyThumbLoader != null) replyThumbLoader.cancel();

        if (presenceController != null) presenceController.release();
        if (playbackPresenceController != null) playbackPresenceController.release();
        if (recordingPreviewController != null) recordingPreviewController.release();
        if (liveTypingController != null) liveTypingController.destroy();
        if (emojiBurstController != null) emojiBurstController.release();
        if (blockController    != null) blockController.release();
        if (pinController      != null) pinController.release();
        if (binding != null && binding.etMessage
                instanceof com.callx.app.chat.ui.GifAwareEditText) {
            ((com.callx.app.chat.ui.GifAwareEditText) binding.etMessage)
                    .setTextChangeListener(null);
        } else if (messageTextWatcher != null && binding != null
                && binding.etMessage != null) {
            binding.etMessage.removeTextChangedListener(messageTextWatcher);
        }
        messageTextWatcher = null;
        if (scheduledSendController != null) scheduledSendController.release();
        if (viewOnceController != null) viewOnceController.release();
        com.callx.app.conversation.controllers.ViewOnceRamPrefetch.detach(binding != null ? binding.rvMessages : null);   // v1373
        com.callx.app.conversation.controllers.ViewOnceRamPrefetch.clearAll();   // v1372: no view-once bitmaps left in RAM
        if (screenshotNotifier != null) screenshotNotifier.release();

        // Feature: clean up search highlights + mention watcher
        if (searchController  != null) searchController.onDestroy();
        if (mentionController != null) mentionController.onDestroy();

        // PERF FIX (ROOT CAUSE of the "50 active threads" / GC-pressure
        // report): ChatMediaController.destroy() existed and correctly shuts
        // down mediaQueryExecutor + the upload queue's cached thread pool —
        // but nothing in this Activity ever called it. Every single chat the
        // user opened and closed leaked that thread pool permanently (the
        // ExecutorService objects themselves were also never eligible for
        // GC since their non-daemon worker threads keep them referenced).
        // A normal session opening a dozen-plus chats easily explains a
        // climbing, never-shrinking thread count everywhere in the app,
        // including on the Chat List screen's own diagnostics.
        if (mediaController != null) mediaController.destroy();

        // CRASH FIX (now belt-and-suspenders, not load-bearing): cancel every
        // pending deferred post (pruneOldMessages, scheduleExpiryCleanup,
        // preloadRecentChats, controller inits) so a destroyed Activity
        // doesn't do pointless work after the user has left. ioExecutor is
        // ChatIoExecutor's shared, app-lifetime pool now (see field comment)
        // and is never shut down here, so a late callback can no longer
        // crash with RejectedExecutionException the way it used to — this
        // cleanup is purely about not wasting cycles on a dead screen.
        deferredTasks.cancelAll();
        writeFlushHandler.removeCallbacksAndMessages(null);

        // WHATSAPP-STYLE FIX: ioExecutor.shutdown() removed. It used to live
        // here (see old field comment) — this Activity's own pool was torn
        // down on every close, which is exactly what raced deferred tasks
        // and caused the RejectedExecutionException crash. ioExecutor is now
        // ChatIoExecutor's shared pool, owned by the app process, not this
        // Activity — nothing here should ever shut it down.
    }


    // ─────────────────────────────────────────────────────────────────────
    // ChatActivityDelegate IMPLEMENTATION
    // ─────────────────────────────────────────────────────────────────────

    @Override public ActivityChatBinding getBinding()        { return binding; }
    @Override public String getChatId()                      { return chatId; }
    @Override public String getPartnerUid()                  { return partnerUid; }
    @Override public String getPartnerName()                 { return partnerName; }
    @Override public String getPartnerPhoto()                { return partnerPhoto; }
    @Override public String getPartnerThumb()                { return partnerThumb; }
    @Override public String getCurrentUid()                  { return currentUid; }
    @Override public String getCurrentName()                 { return currentName; }
    @Override public AppDatabase getDb()                     { return db; }
    @Override public Executor getIoExecutor()                { return ioExecutor; }
    @Override public DatabaseReference getMessagesRef()      { return messagesRef; }
    @Override public boolean isMuted()                       { return isMuted; }
    @Override public void setMuted(boolean v)                { isMuted = v; }
    @Override public boolean isBlocked()                     { return isBlocked; }
    @Override public void setBlocked(boolean v)              { isBlocked = v; }
    @Override public boolean isPartnerPermaBlockedMe()       { return partnerPermaBlockedMe; }
    @Override public void setPartnerPermaBlockedMe(boolean v){ partnerPermaBlockedMe = v; }
    @Override public boolean isIPermaBlockedPartner()        { return iPermaBlockedPartner; }
    @Override public void setIPermaBlockedPartner(boolean v) { iPermaBlockedPartner = v; }
    @Override public boolean isRecording()                   { return isRecording; }
    @Override public void setRecording(boolean v)            { isRecording = v; }
    @Override public void runOnMain(Runnable r)              { runOnUiThread(r); }
    @Override public void showToast(String msg)              { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); }
    @Override public void invalidateMenu()                   { invalidateOptionsMenu(); }
    @Override public android.app.Activity getActivity()      { return this; }
    @Override public androidx.fragment.app.FragmentManager getSupportFragmentManager() {
        return super.getSupportFragmentManager();
    }
    @Override public MessagePagingAdapter getPagingAdapter() { return pagingAdapter; }
    @Override public boolean queueLocalEditWrite(Message m) {
        if (m == null || m.id == null) return false;
        queueRoomWrite(m, false); // coalesced Room txn + LastMessagesCache upsert; no structural refresh
        return true;
    }
    @Override public void refreshScreenTheme()               { themeController.applyScreenTheme(); }
    @Override public void refreshWallpaper()                 { themeController.applyWallpaper(); }
    @Override public void launchWallpaperPicker()            { mediaController.launchWallpaperPicker(); }
    @Override public void onWallpaperImagePicked(android.net.Uri uri) { themeController.onWallpaperImagePicked(uri); }
    @Override public void launchPollCreator()                { getPollController().showCreatePollDialog(); }
    @Override public void launchContactSharePicker()         { getContactShareController().launch(); }
    @Override public void launchLocationSharePicker()        { getLocationShareController().launch(); }
    @Override public void navigateToOriginal(String messageId) { navigateToOriginalMsg(messageId, null); }
    // ChatSearchController.SearchDelegate — search jumps to a match the same
    // way reply-tap jumps to the original: navigateToOriginalMsg() already
    // handles "not currently loaded" via the Room + approximate-position
    // fallback (see its own doc comment), so search gets that for free.
    @Override public void navigateToMessage(String messageId)  { navigateToOriginalMsg(messageId, null); }
    @Override public String getCurrentReplyTargetId() {
        final Message rt = replyingTo();
        if (rt == null) return null;
        return rt.messageId != null ? rt.messageId : rt.id;
    }

    @Override
    public boolean isOnline() {
        if (connMgr == null) return true;
        Network active = connMgr.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities caps = connMgr.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    @Override
    public Message buildOutgoing() {
        Message m    = new Message();
        m.senderId   = currentUid;
        m.senderName = currentName;
        m.timestamp  = System.currentTimeMillis();
        m.status     = "sent";
        final Message activeReply = replyingTo();
        if (activeReply != null) {
            ReplyDataMapper.applyReplyFields(m, activeReply, currentUid);
            // Self-contained quote thumbnail (precomputed off-main at swipe time) — the only way an
            // E2E photo/video quote can render, since its mediaUrl is ciphertext.
            final String rb = replyThumbLoader != null ? replyThumbLoader.get(m.replyToId) : null;
            if (rb != null) m.replyToThumbBase64 = rb;
        }
        return m;
    }

    @Override
    public void pushMessage(Message m, String previewText) {
        if (m != null && "text".equals(m.type)) ChatExtras.rain(this, m.text);
        refreshStreakSoon();
        // ROOT-CAUSE FIX (list flicker/rebuild + forced jump-to-bottom on
        // every text/forward send — NOT present on media sends, which never
        // touch this method): this used to force `isUserAtBottom = true`
        // right here, eagerly, before the Room write / Paging refresh even
        // ran — even when the user was genuinely scrolled up reading old
        // history. That value feeds straight into
        // reanchorPagingToBottom() → MessageKeysetPagingSource.setRefreshAtLatest(),
        // which trims the refreshed window down to just MIN_BOTTOM_CONTEXT
        // (6) messages of "before" context around the anchor — correct for
        // someone who really is at the bottom, but catastrophic for someone
        // in history: it silently dropped most of the already-loaded older
        // messages from Paging's window. Nothing looked wrong yet — until
        // the auto-scroll (below) landed the user at the bottom and they
        // scrolled back up, at which point Paging had to reload all that
        // "forgotten" history from Room from scratch. THAT reload is what
        // showed up as old messages flickering/rebuilding, immediately
        // followed by getting yanked back to the bottom.
        //
        // This eager set was never actually needed for the auto-scroll
        // itself: onItemRangeInserted's `ownMessageInThisInsert` check
        // (search that name below) already auto-scrolls to any message WE
        // just sent regardless of isUserAtBottom's prior value — that's
        // the real "Telegram/WhatsApp never leave you stranded in old
        // history after you hit Send" mechanism, and it correctly sets
        // isUserAtBottom = true itself, AFTER the refresh, once we've
        // actually decided to land there. Forcing the flag here, before
        // the refresh, only fed the wrong bias into the refresh sizing
        // above — so it's removed rather than fixed-in-place.

        // Feature 13: View Once — apply tag if toggle is ON, then auto-reset
        // (one-shot per message, same UX pattern as WhatsApp's view-once camera).
        if (isViewOnceModeOn) {
            com.callx.app.conversation.controllers.ChatViewOnceController.tagMessageAsViewOnce(m);
            // Feature 2: store expiry duration on the message — ChatMessageSender
            // schedules the WorkManager job after the Firebase key is assigned.
            // -1 = "Expire with View Once" (no timer — delete on open only, classic flow)
            // >0  = timer duration — set expiresAt; ChatMessageSender schedules WorkManager job
            if (selectedViewOnceExpiryMs > 0L) {
                m.viewOnceExpiresAt = System.currentTimeMillis() + selectedViewOnceExpiryMs;
            }
            // -1 and 0 both leave viewOnceExpiresAt null → no timer scheduled
            selectedViewOnceExpiryMs = 0L;
            setViewOnceMode(false);
            // HIDE real content from chat list — replace preview with generic label.
            previewText = "🔒 View Once";
        }
        fastNextPagingRefresh = true;
        messageSender.pushMessage(m, previewText);
        reloadLatestIfNeeded();

        // TELEGRAM-STYLE SEND ANIMATION: messageSender.pushMessage() sets
        // m.id synchronously before returning, so by this point the id is
        // final. Stash it so the adapter can play a one-shot rise+fade-in
        // animation on this exact bubble the moment it's bound, instead of
        // it just instantly popping into the list.
        if (m.id != null && pagingAdapter != null) {
            pagingAdapter.markMessageForSendAnimation(m.id);
        }
    }


    // ─────────────────────────────────────────────────────────────────────
    // POLLS — moved to ChatPollController (showCreatePollDialog / castVote /
    // toggleClosed). launchPollCreator() and the onPollVote/onPollToggleClose
    // action-sheet callbacks now delegate straight to it.
    // ─────────────────────────────────────────────────────────────────────

    @Override
    public String insertLocalPendingMedia(Message m) {
        final String key = messageSender.insertLocalPendingMedia(m);
        runOnUiThread(() -> reloadLatestIfNeeded());
        return key;
    }

    @Override
    public void finalizeMediaMessage(Message m, String previewText) {
        messageSender.finalizeMediaMessage(m, previewText);
    }

    @Override
    public void markMediaFailed(String messageId) {
        messageSender.markMediaFailed(messageId);
    }

    @Override
    public void firebasePushMessage(Message m, String key, String previewText) {
        messageSender.firebasePushMessage(m, key, previewText);
    }

    @Override
    public void clearReply() {
        replyFallback = null;
        if (replyThumbLoader != null) replyThumbLoader.cancel();
        if (replyController != null) replyController.cancel();
        // Don't wait for the next keystroke — replyingTo just became null,
        // so if we're still typing, immediately drop the highlight on
        // whatever bubble was being replied to.
        if (presenceController != null) presenceController.publishTypingReplyTarget();
        if (replyBarView == null) return;
        replyBarView.setVisibility(View.GONE); // ReplyBarLayout animates out + resets alpha/translation
        if (replyBarThumbView != null) replyBarThumbView.setVisibility(View.GONE);
    }

    @Override
    public void startReply(Message m) { startReply(m, -1); }

    /** @param galleryItemIndex which mediaItems[] entry was on-screen when the
     *  swipe-up happened inside MediaViewerActivity's gallery, or -1 if this
     *  reply wasn't triggered from there / isn't item-specific. */
    public void startReply(Message m, int galleryItemIndex) {
        pendingReplyItemIndex = galleryItemIndex;
        if (replyController != null) {
            replyController.onSwipeReply(m);
        } else {
            activateReplyDirect(m);
        }
    }

    @Override
    public void activateReplyDirect(Message m) {
        if (replyController != null) { if (replyController.getReplyingTo() != m) replyController.adopt(m); }
        else replyFallback = m;
        if (!ensureReplyBarViews()) return;

        // Item-specific gallery reply: if the swipe-up happened on a specific
        // image/video inside a multi_media group, quote THAT item instead of
        // the generic group preview. One-shot — consumed and reset here.
        // (v819: the item-quote logic lives in ReplyPreviewBinder.describe(ctx, m, idx),
        // shared with GroupChatActivity.)
        int itemIndex = pendingReplyItemIndex;
        pendingReplyItemIndex = -1;

        final boolean replyToMine = currentUid != null && currentUid.equals(m.senderId);
        String senderName = replyToMine
                ? getString(R.string.chat_reply_you) : (m.senderName != null ? m.senderName : "");
        // v814: WhatsApp-style preview (type icon + label, 3 lines, thumb on the right).
        com.callx.app.chat.ui.ReplyPreviewBinder.Preview pv =
                com.callx.app.chat.ui.ReplyPreviewBinder.describe(this, m, itemIndex);
        String thumbUrl = pv.thumbUrl;
        com.callx.app.chat.ui.ReplyPreviewBinder.bind(this, replyBarView, senderName, pv, thumbUrl,
                replyToMine ? com.callx.app.utils.ChatThemeManager.get(this).getPrimaryColor()
                        : com.callx.app.chat.ui.ReplyPreviewBinder.colorFor(
                                m.senderId != null ? m.senderId : senderName));

        if (replyBarView instanceof com.callx.app.chat.ui.ReplyBarLayout) {
            ((com.callx.app.chat.ui.ReplyBarLayout) replyBarView).showForReply();   // retarget while shown = no-op
        } else {
            replyBarView.setAlpha(1f);
            replyBarView.setTranslationY(0f);
            replyBarView.setVisibility(View.VISIBLE);
        }
        // Received E2E media with nothing decodable yet: decrypt the envelope's ThumbHash OFF the main
        // thread, then re-bind the bar with it (only if this reply is still the active one).
        if (itemIndex < 0 && com.callx.app.chat.ui.ReplyPreviewBinder.needsE2eBlurFallback(m, pv)) {
            final Message eSrc = m;
            final String eName = senderName;
            final int eAccent = replyToMine ? com.callx.app.utils.ChatThemeManager.get(this).getPrimaryColor()
                    : com.callx.app.chat.ui.ReplyPreviewBinder.colorFor(
                            m.senderId != null ? m.senderId : senderName);
            final android.content.Context eCtx = getApplicationContext();
            com.callx.app.utils.E2eeDecryptExecutor.execute(m.senderId, () -> {
                if (com.callx.app.chat.ui.ReplyPreviewBinder.fillE2eBlurThumb(eCtx, eSrc, pv)) {
                    runOnUiThread(() -> {
                        if (replyingTo() != eSrc || isFinishing() || isDestroyed()) return;
                        com.callx.app.chat.ui.ReplyPreviewBinder.bind(this, replyBarView, eName, pv, pv.thumbUrl, eAccent);
                    });
                }
            });
        }
        // Embeddable quote thumbnail (image/video, whole message only): built ~300ms later off-main, cancelled on
        // retarget / cancel, so a swipe that is cancelled costs nothing (see ReplyThumbLoader).
        if (itemIndex < 0 && ("image".equals(m.type) || "video".equals(m.type))) replyThumbLoader().schedule(m);
        else if (replyThumbLoader != null) replyThumbLoader.cancel();
        if (presenceController != null) presenceController.publishTypingReplyTarget();   // cheap no-op if unchanged
        if (restoringReply) return;   // v819: silent restore after recreate — no keyboard / analytics
        binding.etMessage.requestFocus();
        // WhatsApp-style: swiping to reply should pop the keyboard back up
        // immediately, exactly like tapping the input field would — plain
        // requestFocus() only sets focus and does nothing if the keyboard
        // was already dismissed (e.g. user was scrolling with keyboard
        // closed when they swiped). Force it open on the next frame so the
        // reply bar's requestFocus() has actually taken effect first.
        // v905: held back two frames + skipped when already visible (see ReplyKeyboard).
        com.callx.app.chat.reply.ReplyKeyboard.showAfterReplyBar(binding.etMessage);
        // v1446 PERF: onSwipeTriggered analytics removed (WorkManager enqueue per reply)
    }

    // ─────────────────────────────────────────────────────────────────────
    // DRAFT
    // ─────────────────────────────────────────────────────────────────────

    // Draft = ONE store (DraftStore, SharedPreferences, readable before the first frame), driven by the shared
    // ChatDraftController (same engine as group / topic chat). Room's chats.draft column was dropped (DB v76).

    private String draftKey() {
        return chatId != null ? "chat_" + chatId : null;
    }

    private com.callx.app.chat.ui.ChatDraftController draftController() {
        if (draftController == null && chatId != null && binding != null) {
            draftController = new com.callx.app.chat.ui.ChatDraftController(this, draftKey(), binding.etMessage);
        }
        return draftController;
    }

    private void clearDraft() {
        final com.callx.app.chat.ui.ChatDraftController dc = draftController();
        if (dc != null) dc.clear();
    }

    /** Synchronous first-frame draft restore (called from setupInputBar). One in-memory read; no-op when empty. */
    private void seedDraftFromMirror() {
        final com.callx.app.chat.ui.ChatDraftController dc = draftController();
        if (dc == null) return;
        dc.restore(binding.chatIconBar, binding.cvInputCapsule, draftRestoreCallback);
    }

    private final com.callx.app.chat.ui.ChatDraftController.RestoreCallback draftRestoreCallback =
            new com.callx.app.chat.ui.ChatDraftController.RestoreCallback() {
        @Override public void onHasText() {
            lastInputHasText = Boolean.TRUE;
            inputIconsExpanded = Boolean.FALSE;
        }
        @Override public void onRestoredSilently(@NonNull String draft) {
            // Silent restore: no typing presence / live preview / re-save. Only the UI a draft itself needs.
            if (draft.length() > MAX_MESSAGE_LENGTH - 200) updateCharCount(binding.etMessage.getText());
            if (urlSignalIndexOf(binding.etMessage.getText()) >= 0) {
                // v1401: link card at main-thread idle (stub inflate + preview lookup never compete with the
                // first frame of the message list).
                android.os.Looper.myQueue().addIdleHandler(() -> { refreshLinkPreviewForField(); return false; });
            }
        }
    };

    private void scheduleDraftSave() {
        final com.callx.app.chat.ui.ChatDraftController dc = draftController;
        if (dc != null) dc.onTextChanged();
    }

    /** Flushes the latest field value when the chat leaves view (no-op when nothing changed since the last save). */
    private void flushDraftSave() {
        final com.callx.app.chat.ui.ChatDraftController dc = draftController;
        if (dc != null) dc.flush();
    }

    // ─────────────────────────────────────────────────────────────────────
    // EXPIRY CLEANUP (Disappearing messages)
    // ─────────────────────────────────────────────────────────────────────

    private void scheduleExpiryCleanup() {
        expiryRunnable = new Runnable() {
            @Override public void run() {
                if (db == null) return;
                safeIoExecute(() -> {
                    int deleted = db.messageDao().deleteExpiredMessages(System.currentTimeMillis());
                    if (deleted > 0) deleteExpiredFromFirebase();
                });
                expiryHandler.postDelayed(this, 30_000L);
            }
        };
        expiryHandler.post(expiryRunnable);
    }

    private void deleteExpiredFromFirebase() {
        if (messagesRef == null || chatId == null) return;
        long nowMs = System.currentTimeMillis();
        messagesRef.orderByChild("expiresAt").endAt(nowMs)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(@NonNull DataSnapshot snap) {
                        for (DataSnapshot child : snap.getChildren()) {
                            Object raw = child.child("expiresAt").getValue();
                            if (raw instanceof Long) {
                                long expiresAt = (Long) raw;
                                if (expiresAt > 0 && expiresAt <= nowMs) child.getRef().removeValue();
                            }
                        }
                    }
                    @Override public void onCancelled(@NonNull DatabaseError e) {}
                });
    }

    // ─────────────────────────────────────────────────────────────────────
    // NETWORK MONITORING
    // ─────────────────────────────────────────────────────────────────────

    private OutboxBannerController outboxBanner;

    private void setupNetworkMonitor() {
        outboxBanner = new OutboxBannerController(binding.getRoot(), this, chatId);
        OutboxProgressBinder.bind(this, () -> pagingAdapter);
        connMgr = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (connMgr == null) return;

        boolean online = isOnline();
        updateOfflineBanner(!online);
        messageSender.updateSendButtonState(online);

        // v1527: default network + real changes only
        netCallback = ChatNetworkWatcher.register(connMgr, online, nowOnline -> {
            if (isDestroyed() || binding == null) return;
            updateOfflineBanner(!nowOnline);
            messageSender.updateSendButtonState(nowOnline);
            if (pagingAdapter != null) pagingAdapter.refreshUploadGates();
            if (nowOnline) flushAfterOnline();
        });
        if (online) binding.getRoot().post(this::flushAfterOnline);   // once per open, as before
    }

    private void flushAfterOnline() {
        if (isDestroyed()) return;
        messageSender.retryPendingMessages();
        // Feature 13: flush any offline view-once deletes. The Firebase child listener stays the only live sync path.
        if (viewOnceController != null) viewOnceController.flushPendingDeletes();
    }

    // PERF: tv_offline_banner is behind a ViewStub in activity_chat.xml
    // (see layout_offline_banner.xml) — only inflated the first time the
    // device actually goes offline, instead of on every chat screen open
    // (most sessions never go offline).
    private void updateOfflineBanner(boolean offline) {
        if (binding == null || outboxBanner == null) return;
        outboxBanner.setOffline(offline);
    }

    // ─────────────────────────────────────────────────────────────────────
    // INTENT EXTRAS
    // ─────────────────────────────────────────────────────────────────────

    private void readIntentExtras() {
        Intent i    = getIntent();
        // v1377: heavy forward extras parked in-process by ContactsActivity (see ForwardHandoff) -> merge back.
        com.callx.app.utils.ForwardHandoff.merge(i);
        partnerUid  = i.getStringExtra("partnerUid");
        partnerName = i.getStringExtra("partnerName");
        partnerPhoto= i.getStringExtra("partnerPhoto");
        partnerThumb= i.getStringExtra("partnerThumb");
        currentName = i.getStringExtra("currentName");

        // HUN-FIX: currentName is only ever set via this intent extra, but
        // notification taps (message notif, reaction notif, etc.) never pass
        // it — so if the user reacts to a message right after opening chat
        // from a notification, PushNotify.notifyMessageReaction() sends an
        // empty fromName, and the OTHER person's reaction notification shows
        // "Someone" instead of this user's real name. Fall back to the
        // FirebaseAuth display name (set at signup/profile update) so
        // currentName is never silently empty.
        if (currentName == null || currentName.trim().isEmpty()) {
            com.google.firebase.auth.FirebaseUser selfUser =
                    FirebaseAuth.getInstance().getCurrentUser();
            if (selfUser != null && selfUser.getDisplayName() != null) {
                currentName = selfUser.getDisplayName();
            }
        }

        // Feature 5: notification tap passes notif_msg_id so we can scroll to the
        // message. We intentionally do NOT auto-open view-once content from here —
        // the user must manually tap the bubble to open view-once messages.
        String notifMsgId = i.getStringExtra("notif_msg_id");
        if (notifMsgId != null && !notifMsgId.isEmpty()) {
            // Scroll to that message after adapter loads, without opening media
            binding.getRoot().postDelayed(() -> scrollToMessageById(notifMsgId), 800);
        }

        com.google.firebase.auth.FirebaseUser fu = FirebaseAuth.getInstance().getCurrentUser();
        currentUid = fu != null ? fu.getUid() : "";
        chatId     = buildChatId(currentUid, partnerUid);
        com.callx.app.chat.ui.WallpaperApplier.preloadFor(getApplicationContext(), chatId);   // v1073: decode overlaps inflate
        // PERF ADV (#1/#2): keep the active sync bounded and defer gallery warm-up.
        messagesRef= FirebaseUtils.getMessagesRef(chatId);
        // PERF ADV (#1): actively sync only the latest small window, not the
        // whole messages node. Firebase persistence still serves rows touched
        // by the live/history listeners; old media-heavy messages stay off
        // the active open path.
        messagesSyncQuery = messagesRef.orderByChild("timestamp").limitToLast(INITIAL_LOAD);
        try { messagesSyncQuery.keepSynced(true); } catch (Exception ignored) {}

        // PERF ADV (#2): gallery indexing is useful after the first frame.
        // Starting the full chat-media scan here competes with Room, Firebase
        // and Paging during open; defer it until the screen has rendered.
        deferredTasks.schedule(900L, () ->
                MessagePagingAdapter.warmUpChatMediaGallery(
                        getApplicationContext(), chatId));

        // Forward payload handling
        String fwdText  = i.getStringExtra("forwardText");
        String fwdType  = i.getStringExtra("forwardType");
        String fwdMedia = i.getStringExtra("forwardMedia");
        String fwdMediaKeyEnc         = i.getStringExtra("forwardMediaKeyEnc");
        String fwdThumbnailUrl        = i.getStringExtra("forwardThumbnailUrl");
        boolean fwdWasSentByMe        = i.getBooleanExtra("forwardWasSentByMe", false);
        String fwdMediaLocalPath      = i.getStringExtra("forwardMediaLocalPath");
        String fwdOriginalChatPartner = i.getStringExtra("forwardOriginalChatPartner");
        String fwdOriginalMessageId   = i.getStringExtra("forwardOriginalMessageId");
        // ── Voice Caption on Photo — forward extras (see forwardMessage() above) ──
        String fwdVoiceUrl       = i.getStringExtra("forwardVoiceUrl");
        String fwdVoiceKeyEnc    = i.getStringExtra("forwardVoiceKeyEnc");
        long   fwdVoiceDuration  = i.getLongExtra("forwardVoiceDuration", 0L);
        String fwdVoiceLocalPath = i.getStringExtra("forwardVoiceLocalPath");
        ArrayList<String> fwdTexts     = i.getStringArrayListExtra("forwardTexts");
        ArrayList<String> fwdTypes     = i.getStringArrayListExtra("forwardTypes");
        ArrayList<String> fwdMedias    = i.getStringArrayListExtra("forwardMedias");
        ArrayList<String> fwdFileNames = i.getStringArrayListExtra("forwardFileNames");
        ArrayList<String> fwdMediaItemsJsonList = i.getStringArrayListExtra("forwardMediaItemsJsonList");
        ArrayList<String> fwdCaptionsList       = i.getStringArrayListExtra("forwardCaptionsList");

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
            final ArrayList<String> fwdItemMetaList = i.getStringArrayListExtra("forwardItemMetaList");
            final String fwdJobIdMulti = i.getStringExtra("forwardJobId");
            binding.getRoot().post(() -> {
                // PERF (v1044): the old loop staggered every message with postDelayed(idx * 150 ms) — pure dead
                // time (N messages = (N-1)*150 ms of nothing). Everything is dispatched in this ONE pass now.
                // Order is kept by giving each message its own strictly increasing timestamp up front, so media
                // that finishes its (async) re-encrypt later still lands in the right place.
                final long baseTs = System.currentTimeMillis();
                for (int idx = 0; idx < fwdTexts.size(); idx++) {
                    final long ts = baseTs + idx;
                    String t  = fwdTexts.get(idx);
                    String tp = fwdTypes.get(idx);
                    String mu = fwdMedias.get(idx);
                    // #2 fix — a multi_media (grouped) message inside a multi-select forward carries its
                    // mediaItems here instead of just mu (the first item's URL); rebuild the full gallery.
                    String groupJson = fwdMediaItemsJsonList != null && idx < fwdMediaItemsJsonList.size()
                            ? fwdMediaItemsJsonList.get(idx) : "";
                    if ("multi_media".equals(tp) && com.callx.app.utils.MediaItemsJsonUtil.mediaItemsFromJson(groupJson).isEmpty()) {
                        android.util.Log.w("FwdAlbum", "receive(multi): empty list, not sent");
                        android.widget.Toast.makeText(this, "Album forward nahi hua, dobara forward karein", android.widget.Toast.LENGTH_LONG).show();
                        continue;
                    }
                    if ("multi_media".equals(tp) && groupJson != null && !groupJson.isEmpty()) {
                        Message m2 = buildOutgoing();
                        m2.timestamp = ts;
                        m2.forwardedFrom = partnerName;
                        m2.type = "multi_media";
                        m2.mediaItems = com.callx.app.utils.MediaItemsJsonUtil.mediaItemsFromJson(groupJson);
                        String cap = fwdCaptionsList != null && idx < fwdCaptionsList.size()
                                ? fwdCaptionsList.get(idx) : null;
                        m2.caption = (cap != null && !cap.isEmpty()) ? cap : null;
                        if (m2.caption != null) m2.text = m2.caption;
                        Object firstUrl = !m2.mediaItems.isEmpty() ? m2.mediaItems.get(0).get("url") : null;
                        if (firstUrl instanceof String) m2.mediaUrl = (String) firstUrl;
                        pushMessage(m2, "\uD83D\uDCF7 Photos (forwarded)");
                    } else if (com.callx.app.utils.ForwardMeta.isCard(tp)) {
                        Message m2 = buildOutgoing();
                        m2.timestamp = ts;
                        m2.forwardedFrom = partnerName;
                        pushMessage(m2, com.callx.app.utils.ForwardMeta.applyCard(m2, tp, t,
                                fwdItemMetaList != null && idx < fwdItemMetaList.size() ? fwdItemMetaList.get(idx) : ""));
                    } else if ("text".equals(tp) || tp == null) {
                        Message m2 = buildOutgoing();
                        m2.timestamp = ts;
                        m2.forwardedFrom = partnerName;
                        m2.type = "text"; m2.text = t;
                        pushMessage(m2, t != null ? t : "");
                    } else if (mu != null && !mu.isEmpty()) {
                        // BUG FIX (v1044): this branch used to copy ONLY mediaUrl. An E2E photo/voice/video then
                        // reached the new recipient with the old ciphertext and NO usable key envelope = broken.
                        // Now each item carries its own source info and goes through the SAME re-encrypt path as a
                        // single forward (shared encrypt+upload across all target chats of this forward action).
                        String metaJson = fwdItemMetaList != null && idx < fwdItemMetaList.size()
                                ? fwdItemMetaList.get(idx) : null;
                        String fnm = fwdFileNames != null && idx < fwdFileNames.size() ? fwdFileNames.get(idx) : null;
                        FwdItem f = fwdItemFromMeta(metaJson, tp, mu, fnm, fwdOriginalChatPartner);
                        dispatchForwardedMedia(f, fwdJobIdMulti != null ? fwdJobIdMulti + ":" + idx : null, ts);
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
        } else if (fwdText != null && !fwdText.isEmpty() && "reel_share".equals(fwdType)) {
            // Reel shared from Instagram via ContactsActivity — OR forwarded reel card
            final String sharedText    = fwdText;
            final String fwdReelId     = i.getStringExtra("forwardReelId");
            final String fwdReelUrl    = i.getStringExtra("forwardReelShareUrl");
            final String fwdReelThumb  = i.getStringExtra("forwardReelShareThumb");
            final String fwdReelThumbB64 = i.getStringExtra("forwardReelShareThumbBase64");
            final String fwdReelCap    = i.getStringExtra("forwardReelShareCaption");
            final String fwdReelUser   = i.getStringExtra("forwardReelShareUsername");
            final String fwdReelPhoto  = i.getStringExtra("forwardReelShareOwnerPhoto");

            boolean isForwardedCard = (fwdReelId != null && !fwdReelId.isEmpty())
                    || (fwdReelUrl != null && !fwdReelUrl.isEmpty());

            if (isForwardedCard) {
                // Full reel card forward — all fields available, build card directly
                binding.getRoot().post(() -> {
                    com.callx.app.models.Message msg = buildOutgoing();
                    msg.type               = "reel_share";
                    msg.reelId             = fwdReelId;
                    msg.reelShareUrl       = fwdReelUrl;
                    msg.reelShareThumb     = fwdReelThumb;
                    // Reusing an already-embedded copy costs nothing (no
                    // re-download) — carries the WhatsApp-level guarantee
                    // forward too, so the forwarded card also survives the
                    // original reel later being deleted.
                    msg.reelShareThumbBase64 = (fwdReelThumbB64 != null && !fwdReelThumbB64.isEmpty())
                            ? fwdReelThumbB64 : null;
                    msg.reelShareCaption   = fwdReelCap;
                    msg.reelShareUsername  = fwdReelUser;
                    msg.reelShareOwnerPhoto= fwdReelPhoto;
                    msg.text               = fwdReelUrl != null ? fwdReelUrl : sharedText;
                    msg.forwardedFrom      = partnerName;
                    pushMessage(msg, "📹 Reel");
                });
            } else {
                // External Instagram share — extract URL from text
                binding.getRoot().post(() -> {
                    String url = extractFirstUrl(sharedText);
                    if (url == null) return;
                    java.util.regex.Matcher um = SHARED_USERNAME_PATTERN.matcher(sharedText);
                    String username = um.find() ? um.group(1) : "";
                    String caption  = sharedText.replace(url, "").trim();
                    com.callx.app.models.Message msg = buildOutgoing();
                    msg.type              = "reel_share";
                    msg.reelShareUrl      = url;
                    msg.reelShareUsername = username;
                    msg.reelShareCaption  = caption.isEmpty() ? null : caption;
                    msg.reelShareThumb    = null;
                    msg.text              = url;
                    pushMessage(msg, "📹 Reel");
                });
            }
        } else if ("multi_media".equals(fwdType)
                && i.getStringExtra("forwardMediaItemsJson") != null
                && !i.getStringExtra("forwardMediaItemsJson").isEmpty()) {
            // #1 fix — must be checked BEFORE the generic fwdMedia branch
            // below: a multi_media message also carries m.mediaUrl as a
            // fallback (first item's url, set by ChatMediaController), so
            // if this check ran after the generic branch it would always
            // win first and silently downgrade the forward into a single
            // image with no mediaItems (= the "doesn't look like grouped
            // media" bug).
            String fwdMediaItemsJson = i.getStringExtra("forwardMediaItemsJson");
            String fwdCaption        = i.getStringExtra("forwardCaption");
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
                m.forwardedFrom = partnerName;
                pushMessage(m, "\uD83D\uDCF7 Photos (forwarded)");
            });
        } else if ("multi_media".equals(fwdType)) {
            android.util.Log.w("FwdAlbum", "receive: list missing, not sent");
            android.widget.Toast.makeText(this, "Album forward nahi hua, dobara forward karein", android.widget.Toast.LENGTH_LONG).show();
        } else if (fwdMedia != null && !fwdMedia.isEmpty()) {
            // Single-message media forward (image / video / video note / audio / file, E2E or plain) — one
            // unified path, shared with the multi-select forward above. See dispatchForwardedMedia().
            final FwdItem f = new FwdItem();
            f.type = fwdType != null ? fwdType : "image";
            f.mediaUrl = fwdMedia;
            f.fileName = i.getStringExtra("forwardFileName");
            f.thumbnailUrl = fwdThumbnailUrl;
            f.mediaKeyEnc = fwdMediaKeyEnc;
            f.sentByMe = fwdWasSentByMe;
            f.localPath = fwdMediaLocalPath;
            f.origPartner = fwdOriginalChatPartner;
            f.origMsgId = fwdOriginalMessageId;
            f.blurHash = i.getStringExtra("forwardBlurHash");
            f.inlineThumbB64 = i.getStringExtra("forwardInlineThumbB64");
            int fw = i.getIntExtra("forwardMediaWidth", 0), fh = i.getIntExtra("forwardMediaHeight", 0);
            if (fw > 0 && fh > 0) { f.width = fw; f.height = fh; }
            if (i.hasExtra("forwardDuration")) f.duration = i.getLongExtra("forwardDuration", 0L);
            if (i.hasExtra("forwardFileSize")) f.fileSize = i.getLongExtra("forwardFileSize", 0L);
            f.voiceUrl = fwdVoiceUrl;
            f.voiceKeyEnc = fwdVoiceKeyEnc;
            f.voiceDuration = fwdVoiceDuration;
            f.voiceLocalPath = fwdVoiceLocalPath;
            final String fwdJobIdSingle = i.getStringExtra("forwardJobId");
            final String jobKey = fwdJobIdSingle != null ? fwdJobIdSingle + ":s" : null;
            binding.getRoot().post(() -> dispatchForwardedMedia(f, jobKey, 0L));
        }

        // ── Instagram reel share intent handling ──────────────────────────
        // When user shares a reel from Instagram, it fires ACTION_SEND with
        // text/plain containing the reel URL. We detect this and send it as
        // a rich "reel_share" message type instead of a plain text link.
        String action = i.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String sharedText = i.getStringExtra(Intent.EXTRA_TEXT);
            if (sharedText != null && !sharedText.isEmpty()) {
                handleIncomingShareText(sharedText);
            }
        }
    }

    /** Content picked in the system share sheet; see ShareReceiverActivity. */
    private void dispatchExternalShare(Intent i) {
        ArrayList<String> raw = i.getStringArrayListExtra(com.callx.app.utils.ShareDispatch.EXTRA_URIS);
        if (raw != null) {
            java.util.List<android.net.Uri> uris = new java.util.ArrayList<>();
            for (String s : raw) uris.add(android.net.Uri.parse(s));
            mediaController.sendShared(uris, i.getStringExtra(com.callx.app.utils.ShareDispatch.EXTRA_CAPTION));
        } else {
            String text = i.getStringExtra(com.callx.app.utils.ShareDispatch.EXTRA_TEXT);
            if (text != null && (text.contains("instagram.com/reel/") || text.contains("instagram.com/reels/"))) {
                handleIncomingShareText(text);   // rich reel card
            } else if (text != null && !text.isEmpty()) {
                com.callx.app.models.Message m = buildOutgoing();
                m.type = "text";
                m.text = text;
                pushMessage(m, text);
            }
        }
        binding.getRoot().postDelayed(() -> com.callx.app.utils.ShareDispatch.next(this), 150);
    }

    private static String buildChatId(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        return a.compareTo(b) < 0 ? a + "_" + b : b + "_" + a;
    }

    /**
     * Called when ChatActivity is launched via a share intent (ACTION_SEND, text/plain).
     * Detects Instagram reel URLs and sends them as a rich "reel_share" message.
     * All other shared URLs/text fall back to pre-filling the input box.
     */
    private void handleIncomingShareText(String sharedText) {
        // Extract first URL from the shared text
        String url = extractFirstUrl(sharedText);
        if (url == null) {
            // No URL — just pre-fill the compose box
            if (binding != null && binding.etMessage != null) {
                binding.etMessage.post(() -> {
                    binding.etMessage.setText(sharedText);
                    binding.etMessage.setSelection(sharedText.length());
                });
            }
            return;
        }

        // Detect Instagram reel URL patterns:
        // https://www.instagram.com/reel/XYZ
        // https://instagram.com/reel/XYZ
        // https://www.instagram.com/p/XYZ  (some reels share with /p/)
        boolean isInstagramReel = url.contains("instagram.com/reel/")
                || url.contains("instagram.com/reels/")
                || (url.contains("instagram.com/p/") && sharedText.toLowerCase().contains("reel"));

        if (isInstagramReel) {
            // Extract @username if present in the shared text (Instagram often includes it)
            String username = "";
            java.util.regex.Matcher m = SHARED_USERNAME_PATTERN.matcher(sharedText);
            if (m.find()) username = m.group(1);

            // Use the rest of the text (minus the URL) as caption
            String caption = sharedText.replace(url, "").trim();

            final String finalUsername = username;
            final String finalCaption  = caption;
            final String finalUrl      = url;

            binding.getRoot().post(() -> {
                com.callx.app.models.Message msg = buildOutgoing();
                msg.type               = "reel_share";
                msg.reelShareUrl       = finalUrl;
                msg.reelShareUsername  = finalUsername;
                msg.reelShareCaption   = finalCaption.isEmpty() ? null : finalCaption;
                msg.reelShareThumb     = null; // no thumb from share intent; card still looks good
                msg.text               = finalUrl; // fallback text for notifications
                pushMessage(msg, "📹 Reel");
            });
        } else {
            // Non-Instagram URL — pre-fill compose box (user can send manually)
            if (binding != null && binding.etMessage != null) {
                binding.etMessage.post(() -> {
                    binding.etMessage.setText(sharedText);
                    binding.etMessage.setSelection(sharedText.length());
                });
            }
        }
    }

    /** Extracts the first http/https URL from a string, or null if none found. */
    private static String extractFirstUrl(String text) {
        if (text == null) return null;
        String cached = FIRST_URL_CACHE.get(text);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        java.util.regex.Matcher m = FIRST_HTTP_URL_PATTERN.matcher(text);
        String result = m.find() ? m.group() : null;
        FIRST_URL_CACHE.put(text, result == null ? NO_URL_CACHE_VALUE : result);
        return result;
    }

    // ─────────────────────────────────────────────────────────────────────
    // TOOLBAR
    // ─────────────────────────────────────────────────────────────────────

    /** Shows the streak next to the name, from the messages stored on this phone. */
    private void loadStreak() {
        final String id = chatId;
        if (id == null) return;
        final long now = System.currentTimeMillis();
        final long day = ChatExtras.dayNumber(now);
        final long[] known = ChatExtras.STREAKS.get(id);
        if (known != null && known[0] == day) {
            showStreak((int) known[1]);          // same frame as the name, no extra redraw
            if (known[2] == 1) return;
        }
        final android.content.Context app = getApplicationContext();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            final com.callx.app.db.dao.MessageDao dao =
                    com.callx.app.db.AppDatabase.getInstance(app).messageDao();
            final android.content.SharedPreferences cache = app.getSharedPreferences("chat_streak", MODE_PRIVATE);
            int base;                            // streak up to yesterday: counted once a day
            if (cache.getLong(id + ":on", -1L) == day) {
                base = cache.getInt(id + ":base", 0);
            } else {
                final java.util.List<String> days =
                        dao.getTwoSidedDays(id, now - 400L * 24 * 60 * 60 * 1000);
                days.remove(ChatExtras.today());
                base = ChatExtras.streak(days);
                cache.edit().putLong(id + ":on", day).putInt(id + ":base", base).apply();
            }
            // Only today's messages are looked at from here on.
            final boolean done = !dao.getTwoSidedDays(id, ChatExtras.startOfDay(now) - 1).isEmpty();
            final int n = done ? base + 1 : base;
            ChatExtras.STREAKS.put(id, new long[]{day, n, done ? 1 : 0});
            runOnUiThread(() -> showStreak(n));
        });
    }

    private final Runnable streakRefresh = this::loadStreak;

    private void showStreak(int n) {
        if (binding != null) binding.chatHeaderText.setNameSuffix(n >= 2 ? "  \uD83D\uDD25" + n : "");
    }

    /** A new message may complete today; wait for it to reach the database first. */
    private void refreshStreakSoon() {
        if (binding == null) return;
        binding.getRoot().removeCallbacks(streakRefresh);   // the last message of a burst always counts
        binding.getRoot().postDelayed(streakRefresh, 3500L);
    }

    private boolean isOfficialChat() {
        return com.callx.app.official.OfficialAccount.UID.equals(partnerUid);
    }

    /** Official CallX account: same chat screen, but no calls and no sending. */
    private void setupOfficialChat() {
        binding.headerActions.setCallsVisible(false);
        android.view.View.OnClickListener info = v -> startActivity(new android.content.Intent(
                this, com.callx.app.official.OfficialInfoActivity.class));
        binding.chatHeaderText.setOnClickListener(info);
        binding.ivPartnerAvatar.setOnClickListener(info);

        android.view.ViewGroup parent = (android.view.ViewGroup) binding.cvInputCapsule.getParent();
        android.widget.TextView footer = new android.widget.TextView(this);
        footer.setText("Only CallX can send messages");
        footer.setGravity(android.view.Gravity.CENTER);
        footer.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
        footer.setPadding(dp(12), dp(14), dp(12), dp(18));
        parent.addView(footer, parent.indexOfChild(binding.cvInputCapsule),
                new android.view.ViewGroup.LayoutParams(-1, -2));
        binding.cvInputCapsule.setVisibility(android.view.View.GONE);
    }

    private void setupToolbar() {
        binding.btnBack.setOnClickListener(v -> {
            if (pagingAdapter != null && pagingAdapter.isInMultiSelectMode()) {
                pagingAdapter.exitMultiSelectMode();
                hideMultiSelectBar();
            } else {
                finish();
                // Mirror the open animation on the way back out, so a
                // toolbar-back tap feels the same as the edge-swipe-back
                // gesture instead of snapping shut with no animation.
                overridePendingTransition(R.anim.chat_slide_in_left, R.anim.chat_slide_out_right);
            }
        });

        if (partnerName != null) binding.chatHeaderText.setName(partnerName);
        loadStreak();
        bindHeaderVerified(partnerUid);
        binding.ivPartnerAvatar.setOnClickListener(v -> openAvatarZoom());

        String headerAvatar = (partnerThumb != null && !partnerThumb.isEmpty()) ? partnerThumb : partnerPhoto;
        if (headerAvatar != null && !headerAvatar.isEmpty()) {
            // FIX (avatar optimization — reuse core pipeline): same switch
            // as fetchPartnerProfileOnce()'s header-avatar fallback above —
            // ChatAvatarBinder.bind() instead of a flat hardcoded-96px load.
            com.callx.app.cache.ChatAvatarBinder.bind(this,
                    binding.ivPartnerAvatar, headerAvatar, 0L, R.drawable.ic_person);
        } else {
            // PERF: was its own independent getUserRef(partnerUid)
            // .addListenerForSingleValueEvent() read here just for the
            // avatar fallback — now shares the single consolidated read
            // (see fetchPartnerProfileOnce() doc) so a chat opened without
            // a cached avatar does ONE partner-node round trip total.
            // v1064 PERF: placeholder is set ONLY here (layout no longer carries android:src="@drawable/ic_person",
            // which made CircleImageView build + draw a vector Bitmap on every open even with a cached avatar).
            binding.ivPartnerAvatar.setImageResource(R.drawable.ic_person);
            fetchPartnerProfileOnce();
        }
        updateHeaderStoryRing();

        // v1062: voice / video / ⋮ are ONE canvas view now (ChatHeaderActionsView).
        // v942: prebuilt + pre-measured popup (no per-tap inflate / MenuBuilder / per-row width pass).
        // v1062 PERF: built lazily on the first ACTION_DOWN on ⋮ (~100 ms before the tap completes) instead of at
        // idle on every chat open (17 TextViews + 17 ripples + ScrollView + PopupWindow on the main thread), so
        // the first tap is still instant and chats that never open the menu pay nothing.
        binding.headerActions.setOnActionDownListener(action -> {
            if (action == com.callx.app.chat.ui.ChatHeaderActionsView.ACTION_MORE) ensureMoreMenu();
        });
        binding.headerActions.setOnActionClickListener(action -> {
            if (action == com.callx.app.chat.ui.ChatHeaderActionsView.ACTION_VOICE) {
                startCall(false);
            } else if (action == com.callx.app.chat.ui.ChatHeaderActionsView.ACTION_VIDEO) {
                startCall(true);
            } else {
                final com.callx.app.chat.ui.ChatMoreMenu m = ensureMoreMenu();
                m.setTitle(R.id.action_mute, isMuted ? "Unmute" : "Mute");
                // "Edit Wallpaper" only exists while a wallpaper is set; otherwise the old Wallpaper flow is all there is
                m.setVisible(R.id.action_edit_wallpaper, themeController.hasWallpaper());
                m.show();
            }
        });
        // Idle work is now only the OFF-main-thread warm-up (emoji font, prefs files) — no view building.
        android.os.Looper.myQueue().addIdleHandler(() -> {
            if (!isFinishing() && !isDestroyed()) {
                com.callx.app.chat.ui.ChatMoreMenu.warm(this, chatId);
            }
            return false;   // one-shot
        });
    }

    private com.callx.app.chat.ui.ChatMoreMenu moreMenu;

    /** v942: the ⋮ menu, built once per screen. v1440: perf report rows are shown in release too. */
    private com.callx.app.chat.ui.ChatMoreMenu ensureMoreMenu() {
        if (moreMenu != null) return moreMenu;
        final int[] ids = {
                R.id.action_view_profile, R.id.action_edit_profile, R.id.action_search, R.id.action_starred,
                R.id.action_chat_customization, R.id.action_edit_wallpaper, R.id.action_mute, R.id.action_block, R.id.action_clear_chat,
                R.id.action_media_links_docs, R.id.action_chat_privacy, R.id.action_security,
                R.id.action_export_chat, R.id.action_chat_backup, R.id.action_small_window,
                R.id.action_display_mode, R.id.action_paging_debug_log, R.id.action_bubble_perf };
        final String[] titles = {
                "View Profile", "Edit Profile", "Search",
                "Starred Messages", "Chat Customization", "Edit Wallpaper", "Mute",
                "Block", "Clear Chat", "Media, Links & Docs",
                "Chat Privacy", "Security", "Export Chat",
                "Backup Chat", "Small window", "Display Mode",
                "Paging Debug Log", "Bubble Perf" };
        moreMenu = new com.callx.app.chat.ui.ChatMoreMenu(this, binding.headerActions, ids, titles,
                id -> handleMenuAction(id));
        moreMenu.arrange(new Object[]{
                R.id.action_view_profile, R.id.action_search, R.id.action_media_links_docs, R.id.action_mute,
                new Object[]{"Customize", R.id.action_chat_customization, R.id.action_edit_wallpaper,
                        R.id.action_display_mode},
                new Object[]{"Privacy & security", R.id.action_chat_privacy, R.id.action_security,
                        R.id.action_block},
                new Object[]{"More", R.id.action_starred, R.id.action_small_window, R.id.action_export_chat,
                        R.id.action_chat_backup, R.id.action_edit_profile, R.id.action_clear_chat,
                        new Object[]{"Developer", R.id.action_paging_debug_log, R.id.action_bubble_perf}}});
        moreMenu.style(new Object[]{
                R.id.action_view_profile, com.callx.app.chat.R.drawable.ic_person,
                R.id.action_edit_profile, com.callx.app.chat.R.drawable.ic_edit,
                R.id.action_search, com.callx.app.chat.R.drawable.ic_search,
                R.id.action_media_links_docs, com.callx.app.chat.R.drawable.ic_gallery,
                R.id.action_mute, com.callx.app.chat.R.drawable.ic_volume_off,
                R.id.action_starred, com.callx.app.chat.R.drawable.ic_star_outline,
                R.id.action_chat_customization, com.callx.app.chat.R.drawable.ic_wp_palette,
                R.id.action_edit_wallpaper, com.callx.app.chat.R.drawable.ic_wp_gallery,
                R.id.action_display_mode, com.callx.app.chat.R.drawable.ic_input_expand,
                R.id.action_chat_privacy, com.callx.app.chat.R.drawable.ic_shield,
                R.id.action_security, com.callx.app.chat.R.drawable.ic_record_lock_closed,
                R.id.action_block, com.callx.app.chat.R.drawable.ic_block,
                R.id.action_export_chat, com.callx.app.chat.R.drawable.ic_share_reel,
                R.id.action_chat_backup, com.callx.app.chat.R.drawable.ic_media_edit_download,
                R.id.action_small_window, com.callx.app.chat.R.drawable.ic_input_collapse,
                R.id.action_clear_chat, com.callx.app.chat.R.drawable.ic_delete,
                R.id.action_paging_debug_log, com.callx.app.chat.R.drawable.ic_info,
                R.id.action_bubble_perf, com.callx.app.chat.R.drawable.ic_schedule,
                "Customize", com.callx.app.chat.R.drawable.ic_wp_palette,
                "Privacy", com.callx.app.chat.R.drawable.ic_shield,
                "More", com.callx.app.chat.R.drawable.ic_more_vert,
                "Developer", com.callx.app.chat.R.drawable.ic_info},
                R.id.action_block, R.id.action_clear_chat);
        return moreMenu;
    }

    private void startCall(boolean isVideo) {
        Intent i = new Intent().setClassName(this, "com.callx.app.call.CallActivity");
        i.putExtra("partnerUid",   partnerUid);
        i.putExtra("partnerName",  partnerName);
        i.putExtra("partnerPhoto", partnerPhoto);
        i.putExtra("partnerThumb", partnerThumb);
        i.putExtra("isCaller",     true);
        i.putExtra("video",        isVideo);
        startActivity(i);
    }

    // ─────────────────────────────────────────────────────────────────────
    // PAGING 3 — RecyclerView + Adapter
    // ─────────────────────────────────────────────────────────────────────

    private void setupPagingRecyclerView() {
        mark("rv0 setupPagingRV enter");
        pagingAdapter = new MessagePagingAdapter(currentUid, false);
        mark("rv1 adapter constructed");
        pagingAdapter.setChatId(chatId);
        pagingAdapter.setPartnerUid(partnerUid);
        // Chat avatars beside bubbles (received = partner, sent = me): URLs the screen already
        // holds, so no extra call. Same URL choice as the toolbar header avatar -> shared cache hit.
        pagingAdapter.setPartnerPhotoUrl(this,
                (partnerThumb != null && !partnerThumb.isEmpty()) ? partnerThumb : partnerPhoto);

        // Feature 13: View Once — wire adapter listener to controller + viewer launch
        // (Moved here from early onCreate block — pagingAdapter must exist first.)
        pagingAdapter.setViewOnceOpenListener(message ->
            getViewOnceController().openViewOnce(message, () -> showViewOnceDialog(message)));

        // Feature 3: long-press on sender's lock bubble → revoke confirm dialog
        pagingAdapter.setViewOnceRevokeListener(message -> {
            String msgId = message.messageId != null ? message.messageId : message.id;
            // PERF: reusable singleton dialog — can be tapped repeatedly in
            // quick succession (revoke, revoke, revoke...), same as delete-confirm.
            com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this, "revoke_view_once",
                com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE,
                "Remove message?",
                "This will permanently delete the message before your partner opens it. They will see \"Removed\".",
                "Remove", () -> {
                    if (msgId != null) {
                        getViewOnceController().revokeViewOnce(msgId,
                            () -> Toast.makeText(this, "Message removed", Toast.LENGTH_SHORT).show(),
                            () -> Toast.makeText(this, "Failed to remove, try again", Toast.LENGTH_SHORT).show());
                    }
                },
                null, null,
                "Cancel");
        });

        pagingAdapter.setActionListener(new MessagePagingAdapter.ActionListener() {
            @Override public void onReply(Message m)               { startReply(m); }
            @Override public void onDelete(Message m)              { confirmDeleteMessage(m); }
            @Override public void onReact(Message m, String emoji) { getReactionController().toggleReaction(m, emoji); }
            @Override public void onReactionTap(Message m)        { getReactionController().showReactedUsers(m); }
            @Override public void onStar(Message m)                { getStarredController().toggleStar(m); }
            @Override public void onCopy(Message m)                { copyText(m); }
            @Override public void onTranslate(Message m)           { translateMessage(m); }
            @Override public void onForward(Message m)             { forwardMessage(m); }
            @Override public void onNavigateToOriginal(String mid) { navigateToOriginalMsg(mid, null); }
            @Override public void onNavigateToOriginal(String mid, String senderId) { navigateToOriginalMsg(mid, senderId); }
            @Override public void onRetry(Message m) {
                if (m.id == null) return;
                // Failed/partly-failed media GROUP upload — retry just the failed cells. Returns false when
                // every cell already has a URL (only the push failed), which falls through to the resend below.
                if ("multi_media".equals(m.type) && mediaController != null
                        && mediaController.retryFailedGroupMedia(m)) {
                    return;
                }
                // Failed local-first media upload (mediaLocalPath still set,
                // never got a real mediaUrl) — retry the compress/upload
                // pipeline instead of re-pushing straight to Firebase.
                boolean isFailedMediaUpload = m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()
                        && (m.mediaUrl == null || m.mediaUrl.isEmpty());
                if (isFailedMediaUpload) {
                    mediaController.retryFailedMediaUpload(m);
                    return;
                }
                String preview = m.text != null ? m.text : (m.type != null ? "[" + m.type + "]" : "[message]");
                // Manual retry resets the durable backoff and replays the
                // original Room row (including its encrypted wire copy).
                com.callx.app.sync.OfflineOutbox.retry(
                        ChatActivity.this,
                        com.callx.app.utils.MessageEntityMapper.fromModel(m, chatId));
            }
            @Override public void onEdit(Message m)                { getEditHistoryController().editMessage(m); }
            @Override public void onShowEditHistory(Message m)     { getEditHistoryController().showHistory(m); }
            @Override public void onPin(Message m)                 { getPinController().pinMessage(m); }
            @Override public void onPollVote(Message m, int idx)   { getPollController().castVote(m, idx); }
            @Override public void onPollToggleClose(Message m)    { getPollController().toggleClosed(m); }
            @Override public void onPollVotersTap(Message m)      { getPollController().showVoters(m); }
            @Override public boolean canCancelUpload()            { return true; }
            @Override public void onCancelUpload(Message m) {
                final String id = m.messageId != null ? m.messageId : m.id;
                if (id == null || mediaController == null) return;
                // A stray tap on the small X must not silently kill a long upload.
                new androidx.appcompat.app.AlertDialog.Builder(ChatActivity.this)
                        .setTitle(com.callx.app.chat.R.string.upload_cancel_title)
                        .setMessage(com.callx.app.chat.R.string.upload_cancel_message)
                        .setPositiveButton(com.callx.app.chat.R.string.upload_cancel_confirm,
                                (d, w) -> { if (mediaController != null) mediaController.cancelUpload(id); })
                        .setNegativeButton(com.callx.app.chat.R.string.upload_cancel_keep, null)
                        .show();
            }
            @Override public void onMediaBubbleBound() {
                getPlaybackPresenceController().init();   // v1278 (#3): idempotent
            }
            @Override public void onPlaybackStateChanged(Message m, boolean playing) {
                if (playbackPresenceController != null && m != null) {
                    String mid = m.messageId != null ? m.messageId : m.id;
                    playbackPresenceController.publishPlaybackState(mid, playing);
                }
            }
        });

        pagingAdapter.setMultiSelectListener(count -> {
            if (count > 0) showMultiSelectBar(count);
            else hideMultiSelectBar();
        });

        // PERF: Custom LinearLayoutManager — overrides calculateExtraLayoutSpace()
        // to pre-layout one full screen worth of items beyond each edge.
        // Default is 0: RV only lays out exactly what fits on screen, so fast
        // flings hit blank frames before new items are laid out. One extra
        // screen (display height pixels) hides that entirely.
        LinearLayoutManager llm = new LinearLayoutManager(this) {
            @Override
            protected void calculateExtraLayoutSpace(@NonNull RecyclerView.State state,
                                                     @NonNull int[] extraLayoutSpace) {
                int screenHeight = getResources().getDisplayMetrics().heightPixels;
                // Keep layout runway proportional to the current gesture,
                // but also account for RAM and network budget. The old code
                // paid 1.5x (up to 2.2x) on every layout, including idle and
                // low-memory devices.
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
        llm.setReverseLayout(false);
        // Start with a bounded budget; the unified scroll listener adjusts it
        // when the gesture state/velocity changes.
        llm.setInitialPrefetchItemCount(
                messageScrollPolicy().initialPrefetchCount(
                        RecyclerView.SCROLL_STATE_IDLE, 0));
        mark("rv2 listeners+llm built");
        binding.rvMessages.setLayoutManager(llm);
        // v2 FastFlingRecyclerView: a real touch-released fling now glides
        // noticeably further than a stock RecyclerView (see that class's
        // javadoc), so the hardware-layer window opened below for real
        // gestures needs to stay open for the whole boosted glide, not just
        // until the finger lifts — otherwise the longer coast pays full
        // per-frame bubble-canvas repaint cost with no layer, worse than
        // before this feature existed. Only fires for genuine touch-released
        // flings (never the programmatic new-message reveal scroll), so the
        // deliberate anti-flicker exclusion in handleLayerTypeStateChanged()
        // is untouched.
        if (binding.rvMessages instanceof com.callx.app.chat.performance.FastFlingRecyclerView) {
            ((com.callx.app.chat.performance.FastFlingRecyclerView) binding.rvMessages)
                    .setOnUserFlingListener(boostedVelocityY -> isBoostedUserFlingActive = true);
        }
        // PERF: build the 4 bubble-drawable combos now, before the first
        // layout pass — see ChatThemeManager.preWarm() for why.
        com.callx.app.utils.ChatThemeManager.get(this).preWarm(this);
        mark("rv3 ChatThemeManager.preWarm");
        // PERF: setScrollingTouchSlop(TOUCH_SLOP_DEFAULT) — RV defaults to
        // TOUCH_SLOP_PAGING (larger tolerance, designed for ViewPagers).
        // TOUCH_SLOP_DEFAULT is the standard touch threshold used by ListView/ScrollView.
        // Result: scroll starts responding earlier → feels snappier.
        binding.rvMessages.setScrollingTouchSlop(RecyclerView.TOUCH_SLOP_DEFAULT);
        binding.rvMessages.setAdapter(pagingAdapter);
        // FIX #2b: setHasFixedSize(true) — RecyclerView won't re-measure
        // its own size every time an item changes; valid because the RV fills
        // the screen and its own size never changes (only item content changes).
        binding.rvMessages.setHasFixedSize(true);
        mark("rv4 setAdapter");
        // The policy raises this only for a settling fling and shrinks it
        // during idle/dragging to avoid retaining a 28-holder decode/layout
        // footprint all the time.
        jankMonitor = com.callx.app.chat.performance.ChatJankMonitor.attachIfEnabled(this, "chat");
        applyAdaptiveMessageRecyclerBudget(RecyclerView.SCROLL_STATE_IDLE, 0);
        // FIX #2d: Tune RecycledViewPool per view type (5 types × 5 each).
        // Default pool size is 5 already but explicit sizing prevents the pool
        // from being exhausted on fast flings that scroll past many bubbles.
        // PERF ADV: shared/static pool (MessagePagingAdapter.getSharedCanvasPool())
        // instead of `new RecyclerView.RecycledViewPool()` — a second+ chat
        // opened in the same process reuses already-warm Canvas ViewHolders
        // instead of paying their ~30-Paint-field allocation again. See
        // trimSharedCanvasPool() call in onDestroy() for the matching
        // leak-safety half of this change.
        RecyclerView.RecycledViewPool pool = MessagePagingAdapter.getSharedCanvasPool();
        // v612: per-type capacities now live in ONE place (device-tier aware, raise-only)
        // — see MessagePagingAdapter.configureSharedPool(). The 18/6/10 table that was
        // inlined here (and a different one in GroupChatActivity) is the same table now.
        MessagePagingAdapter.configureSharedPool(this, pool);
        binding.rvMessages.setRecycledViewPool(pool);
        mark("rv5 pool configured");
        // PERF (v176): warm the pool with a few TYPE_CANVAS_SENT/RECEIVED
        // holders BEFORE the user's first scroll, so the very first fling
        // never pays onCreateViewHolder() cost mid-gesture. Posted (not
        // inline) so it runs after the current cold-open frame, not during
        // it — see MessagePagingAdapter.warmUpRecycledViewPool() doc.
        // PERF v836: NOT posted here anymore — that ran 12 onCreateViewHolder (~100ms) BEFORE the
        // first frame. Now stepped one holder per idle slot after "first frame draw finished"
        // (see scheduleIdlePoolWarmup()).
        warmupPool = pool;
        // PERF: scroll-ahead image preloading — fast fling ke dauran agli
        // ~14 items ki thumbnail Glide cache mein pehle se fetch ho jaati
        // hai, taaki late-load blank image na dikhe. Size (200,200) wahi
        // hai jo bind() mein image/video thumbnail ke liye sabse pehle
        // load hoti hai — isliye preload aur actual load same cache-key
        // use karte hain (dobara download nahi hota).
        // v3 ULTRA-ADVANCED: window bumped 8 -> 14 for this list specifically
        // (via the new maxPreload overload) — FastFlingRecyclerView's
        // boosted flings sustain higher average speed for longer, covering
        // more items per second than the old ~8-item window was sized for.
        // Kept scoped to rv_messages only, not the shared default, so
        // slower Glide-preloading screens elsewhere don't pay extra
        // bandwidth for a speed profile they don't have.
        // PERF: scroll-ahead image preloading is only useful once the user can scroll - attach it right after the
        // first traversal instead of inside the cold-open frame.
        binding.rvMessages.post(() -> {
            if (isFinishing() || isDestroyed() || binding == null || pagingAdapter == null) return;
            com.callx.app.utils.ChatMediaPreloader.attach(this, binding.rvMessages, 200, 200, 14,
                    position -> {
                        Message m = pagingAdapter.peek(position);
                        if (m == null || m.type == null) return null;
                        switch (m.type) {
                            case "video":
                                // v873: new videos carry an inline poster and no thumbnailUrl —
                                // never fall back to the raw mp4 URL for scroll preloading.
                                return (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty())
                                        ? m.thumbnailUrl
                                        : null;
                            case "image":
                            case "gif":
                            case "sticker":
                                return (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty())
                                        ? m.thumbnailUrl
                                        : m.mediaUrl;
                            default:
                                return null;
                        }
                    }, position -> pagingAdapter.preloadAlbumAt(this, position)); // v1057: album cells at their real decode size
        });
        SwipeOptimizer.disableChangeAnimations(binding.rvMessages);
        // WHATSAPP-STYLE FIX: kill the default ItemAnimator entirely.
        // WHATSAPP-STYLE ANIMATOR: Instead of disabling animations completely,
        // use a custom animator that:
        // - Disables add/remove animations for bulk loads (cold start, history)
        // - Enables smooth fade-in for single new messages
        // - No move animations (prevents flicker when messages scroll up)
        androidx.recyclerview.widget.DefaultItemAnimator animator = new androidx.recyclerview.widget.DefaultItemAnimator() {
            // Track if this is a bulk insert (multiple messages at once)
            private int bulkInsertThreshold = 3;
            
            @Override
            public boolean canReuseUpdatedViewHolder(@NonNull RecyclerView.ViewHolder viewHolder, 
                                                      @NonNull java.util.List<Object> payloads) {
                // PERF v890: ALWAYS re-bind the same ViewHolder in place. Returning false for
                // payload-less changes made RecyclerView grab a second ViewHolder and run a
                // 250ms old/new cross-fade — every such change (e.g. Read more / Read less)
                // measured, recorded and drew the bubble twice and flickered.
                return true;
            }

            @Override
            public long getChangeDuration() {
                return 0;
            }
            
            @Override
            public long getAddDuration() {
                // Single message: 150ms smooth fade-in
                // Bulk messages: 0ms instant (no animation)
                // This is a simplified heuristic; the pagingAdapter listener
                // could pass itemCount via ItemAnimator context if needed.
                return 0; // Conservative: instant for safety
            }
            
            @Override
            public long getRemoveDuration() {
                return 0; // No remove animations (already gone)
            }
            
            @Override
            public long getMoveDuration() {
                return 0; // No move animations — messages scrolling up causes flicker
            }
        };
        animator.setSupportsChangeAnimations(false); // Disable change animation
        binding.rvMessages.setItemAnimator(animator);
        // PERF: disable nested scrolling — chat RV lives inside a CoordinatorLayout
        // but should own its own fling; nested-scroll overhead adds friction and
        // causes subtle frame drops during fast swipes.
        binding.rvMessages.setNestedScrollingEnabled(false);
        // UPDATED: was OVER_SCROLL_NEVER (killed all edge feedback to save the old
        // glow effect's extra Canvas draw). Re-enabled with a custom
        // RubberBandEdgeEffectFactory instead — on Android 12+ that's the platform's
        // own GPU-composited stretch (no extra Canvas layer, effectively free), and
        // on older APIs it's a lightweight manual translateY bounce, so we get the
        // modern rubber-band feel without paying the old glow's per-frame cost.
        binding.rvMessages.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        binding.rvMessages.setEdgeEffectFactory(new com.callx.app.chat.performance.RubberBandEdgeEffectFactory());
        // PERF OPT #2: LAYER_TYPE_NONE — ensure no software layer is inherited.
        // Hardware-accelerated drawing is default on API 14+; a stray software layer
        // forces every frame to paint into a CPU Bitmap — fatal for scroll perf.
        binding.rvMessages.setLayerType(View.LAYER_TYPE_NONE, null);
        // PERF OPT #3: setSaveEnabled(false) — skips the O(n) child-state traversal
        // at onSaveInstanceState time. Chat scroll position is managed programmatically,
        // so the automatic state-save is useless work.
        binding.rvMessages.setSaveEnabled(false);

        // PERF OPT #4: fling-only hardware layer on the RecyclerView.
        // Every text bubble draws a rounded-corner GradientDrawable background
        // (BubbleShapeManager) plus a TextView — cheap individually, but during
        // a fast fling the layout is repainting many of these every frame.
        // Switching the whole RecyclerView to LAYER_TYPE_HARDWARE only while
        // actively dragging/settling turns that repeated bubble-shape drawing
        // into a single cached GPU texture that's just translated per frame;
        // switching back to LAYER_TYPE_NONE the instant scrolling stops avoids
        // paying the (larger) GPU memory cost of a hardware layer while idle.
        // This is the same technique WhatsApp/Telegram-style chat lists use to
        // keep fling buttery on mid-range devices.
        //
        // FLICKER/JUNK FIX: this used to switch to LAYER_TYPE_HARDWARE on ANY
        // SCROLL_STATE_SETTLING, including the short programmatic
        // smoothScrollBy() reveal fired from onItemRangeInserted() below when
        // a new message arrives. THAT is the exact bug reported — "naya
        // message aane pe purani bubbles upar shift hoti hain tab
        // flicker/junk hota hai": stackFromEnd(true) repositions every
        // already-visible bubble upward in the SAME insert pass that a new
        // row is added, and switching the whole RecyclerView to a fresh GPU
        // layer in that very frame forces Android to rebuild the layer while
        // the content underneath is still changing — one stale/blank
        // composited frame flashes through before the new layer catches up.
        // A real user fling never has this problem because the content is
        // static while dragging; only the insert-driven reveal does.
        // Fix: only allow the HARDWARE layer while the user's finger is
        // physically down on the list (isUserTouchOnMessages, tracked by the
        // OnItemTouchListener right below). The short 1-2 row auto-reveal
        // scroll is cheap enough on its own that it never needed the layer
        // in the first place.
        binding.rvMessages.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull android.view.MotionEvent e) {
                int action = e.getActionMasked();
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    isUserTouchOnMessages = true;
                    userTouchedList = true;
                } else if (action == android.view.MotionEvent.ACTION_UP
                        || action == android.view.MotionEvent.ACTION_CANCEL) {
                    isUserTouchOnMessages = false;
                }
                return false; // never actually intercept — just observing
            }
        });
        // PERF (scroll-listener consolidation): layer-type toggle logic
        // moved into handleLayerTypeStateChanged(), invoked from the single
        // unified listener registered by attachUnifiedMessagesScrollListener()
        // — see that method's doc for why all 4 of rv_messages' independent
        // OnScrollListeners were merged into one.

        pagingAdapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            @Override public void onItemRangeInserted(int positionStart, int itemCount) {
                super.onItemRangeInserted(positionStart, itemCount);
                if (!initialScrollDone) {
                    // Very first data on screen — whether it came from the
                    // warm-cache path (firstPageRendered already true) or a
                    // cold Paging 3 load. stackFromEnd(true) anchors the
                    // layout at the bottom on its own; no scroll call is
                    // issued here or in restoreScrollOrGoToUnread() — see
                    // that method for why even a non-animated scroll call
                    // was removed entirely.
                    initialScrollDone = true;
                    firstPageRendered = true;
                    // PERF: anchor on the unread divider NOW (inside the data observer, before the first
                    // layout of this data) instead of after it: no bottom-first layout + jump + rebind.
                    // No-op (phase stays open) when there is no unread / divider not loaded yet.
                    applyUnreadAnchorIfNeeded();
                    binding.rvMessages.post(() -> restoreScrollOrGoToUnread());
                    return;
                }
                int total = pagingAdapter.getItemCount();
                // WHATSAPP-STYLE AUTO-SCROLL: only fires when the freshly
                // inserted rows land at the very TAIL of the list (a real new
                // message — not an older page getting prepended while the
                // user has scrolled up to read history; that insert happens
                // at positionStart 0 and must NOT move the viewport).
                boolean isTailInsert = (positionStart + itemCount) >= total;
                // UNREAD-ONLY CHIP FIX: "N new messages" must count ONLY genuinely new,
                // still-unread incoming rows that landed at the TAIL. Before, this loop ran
                // for every insert, so scrolling UP (older page prepended at position 0)
                // counted history messages from the other user as "new" and the chip popped
                // up while merely reading old chat. Now: tail inserts only, real message
                // rows only (no date separators / seen markers), and not already "read".
                // PERF: the scan is only needed for a TAIL insert while the user is scrolled
                // up (at-bottom already auto-scrolls; a prepended history page of 30-50 rows
                // is never scanned at all). Own-message check is folded into the same pass.
                int othersCount = 0;
                boolean ownMessageInThisInsert = false;
                if (isTailInsert && !isUserAtBottom) {
                    final int end = Math.min(positionStart + itemCount, total);
                    for (int i = positionStart; i < end; i++) {
                        Message m = pagingAdapter.peek(i);
                        if (m == null || m.senderId == null) continue;
                        // v1408: older unread pages appended into the window are not "new" arrivals.
                        if (openWindowed && m.timestamp != null && m.timestamp <= unreadOpenMs) continue;
                        if (m.timestamp != null && m.timestamp <= liveCountedTs) continue;
                        if (m.senderId.equals(currentUid)) {
                            ownMessageInThisInsert = true;
                            break; // own send wins the auto-scroll; count is irrelevant then
                        }
                        if (isUnreadIncomingMessageRow(m)) othersCount++;
                    }
                }
                // OPEN-AT-FIRST-UNREAD: during the short open burst, unread messages that
                // land at the tail must NOT drag the list to the bottom — anchor on the
                // "N unread messages" divider instead (one-shot, see applyUnreadAnchorIfNeeded).
                if (isTailInsert && unreadPhaseOpen()
                        && insertedRowsAreUnread(positionStart, Math.min(positionStart + itemCount, total))) {
                    postUnreadAnchor();
                    return;
                }
                // v1407: a bigger first page can add the divider ABOVE the warm seed (not a tail insert).
                if (!isTailInsert && unreadPhaseOpen()
                        && insertedRowsContainDivider(positionStart, Math.min(positionStart + itemCount, total))) {
                    postUnreadAnchor();
                }
                {
                    com.callx.app.debug.DebugLogBuffer.d("ChatPagingDebug",
                            "onItemRangeInserted: positionStart=" + positionStart + " itemCount=" + itemCount
                             + " total=" + total + " isTailInsert=" + isTailInsert
                             + " isUserAtBottom(before)=" + isUserAtBottom);
                }
                // TELEGRAM-LEVEL: a message WE just sent always wins the
                // auto-scroll, even if isUserAtBottom somehow hasn't been
                // flipped yet by pushMessage()'s eager set (belt-and-braces
                // — pushMessage() already sets it, this just removes any
                // possible race entirely instead of depending on timing).
                if (isTailInsert && (isUserAtBottom || ownMessageInThisInsert)) {
                    // User is already sitting at the bottom, so the new
                    // message should reveal itself the way WhatsApp does:
                    // the existing bubbles glide upward smoothly and the new
                    // one settles into view — not an instant jump, and not
                    // "nothing happens until you scroll manually" (that was
                    // the old AUTO-SCROLL DISABLED behaviour, which made new
                    // messages feel stuck/laggy instead of alive).
                    // The distance covered is only the height of the 1-2 new
                    // rows since we're already pinned at the tail, so the
                    // built-in smooth scroller covers it in a couple of
                    // frames — no janky "flying past many items" like a
                    // long-distance smoothScrollToPosition would cause.
                    if (pendingAutoScrollRunnable != null) {
                        binding.rvMessages.removeCallbacks(pendingAutoScrollRunnable);
                    }
                    // v1417: the old runnable returned when the list was not IDLE and never retried, so a new row
                    // landed in the bottom padding zone (= behind the floating capsule) and stayed there (burst of
                    // messages, send right after a reveal, list still settling). Now: finger down -> gesture wins;
                    // own message -> stop the running scroll and reveal; otherwise retry every 40 ms (max ~480 ms).
                    boolean ownTmp = ownMessageInThisInsert;
                    if (!ownTmp && total > 0 && currentUid != null) {
                        final Message tail = pagingAdapter.peek(total - 1);
                        ownTmp = tail != null && currentUid.equals(tail.senderId);
                    }
                    final boolean ownInsert = ownTmp;
                    pendingAutoScrollRunnable = new Runnable() {
                        int tries = 0;
                        @Override public void run() {
                            if (binding == null || isFinishing() || isDestroyed()) { pendingAutoScrollRunnable = null; return; }
                            final RecyclerView rvm = binding.rvMessages;
                            if (rvm.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
                                if (isUserTouchOnMessages) { pendingAutoScrollRunnable = null; return; }
                                if (ownInsert) {
                                    rvm.stopScroll();
                                } else if (++tries <= 12) {
                                    rvm.postDelayed(this, 40);
                                    return;
                                } else {
                                    pendingAutoScrollRunnable = null;
                                    return;
                                }
                            }
                            pendingAutoScrollRunnable = null;
                            smoothScrollToBottomWhatsAppStyle(pagingAdapter.getItemCount() - 1);
                        }
                    };
                    binding.rvMessages.post(pendingAutoScrollRunnable);
                    pendingNewMsgCount = 0;
                    hideNewMessagesIndicator();
                    isUserAtBottom = true; // keep flag consistent with where we're actually landing
                } else if (othersCount > 0 && !isUserAtBottom) {
                    pendingNewMsgCount += othersCount;
                    updateNewMessagesIndicator(pendingNewMsgCount);
                }
            }
        });

        // WHATSAPP-STYLE REVEAL — the definitive fix.
        //
        // Everything tried before this (submitData()-adjacent calls,
        // onItemRangeInserted-based heuristics) was an approximation of
        // "content is really on screen now." AndroidX Paging ships an
        // exact, purpose-built signal for this: addOnPagesUpdatedListener().
        // Per Paging3's own docs, it fires once a new generation of
        // PagingData has been fully diffed AND applied to the RecyclerView
        // — i.e. the adapter's presented list == what's about to be drawn.
        // This is the officially recommended hook for coordinating Paging
        // with postponed activity transitions / shared elements.
        //
        // Guard flag: only the first firing with real items matters — the
        // reveal only needs to happen once. Later generations (new
        // messages arriving, etc.) just update in place with no transition
        // replay, same as before.
        final boolean[] pagesReadyForReveal = {false};
        pagingAdapter.addOnPagesUpdatedListener(() -> {
            // v1409: window reached the newest message -> back to normal bottom behaviour.
            if ((openWindowed || scrollToEndPending)
                    && currentKeysetSource != null && currentKeysetSource.isAtTail()) {
                openWindowed = false;
                if (scrollToEndPending && pagingAdapter.getItemCount() > 0) {
                    scrollToEndPending = false;
                    binding.rvMessages.scrollToPosition(pagingAdapter.getItemCount() - 1);
                }
            }
            // v1491: strip jump is resolved BEFORE the slide/reveal is armed -> the first drawn frame is already on the bubble.
            if (pendingJumpMsgId != null && pendingJumpTs > 0L && pagingAdapter.getItemCount() > 0) runPendingJump();
            if (!pagesReadyForReveal[0] && pagingAdapter.getItemCount() > 0) {
                pagesReadyForReveal[0] = true;
                startPostponedContentTransition();
                // BUG FIX (cold-open big-bubble race): keep the adapter's
                // text-precompute path synchronous until the very first
                // page has actually settled on screen, then flip it back
                // to async for fling performance. See asyncTextEnabled's
                // javadoc in MessagePagingAdapter for the full story.
                binding.rvMessages.postDelayed(
                        () -> pagingAdapter.asyncTextEnabled = true, 400L);
            }
            if (historyPrependInProgress && historyRoomInvalidated) {
                if (historyViewportRestoreRequested) {
                    // Let Paging finish its adapter diff/layout before
                    // applying the saved message offset.
                    binding.rvMessages.post(this::restoreHistoryViewport);
                } else {
                    historyPrependInProgress = false;
                    historyRoomInvalidated = false;
                }
            }
            // addOnPagesUpdatedListener() takes a Kotlin Function0<Unit>, not a
            // java.lang.Runnable — from Java that lambda must explicitly hand
            // back Unit.INSTANCE or javac rejects it as "missing return value".
            return kotlin.Unit.INSTANCE;
        });

        pagingAdapter.addLoadStateListener(states -> {
            androidx.paging.LoadState refresh = states.getRefresh();
            if (refresh instanceof androidx.paging.LoadState.Loading) {
                // Still loading — let the already-scheduled delayed shimmer
                // fire on its own (don't show it earlier than planned).
                // PERF: don't force-inflate the empty-state ViewStub just to
                // hide it — if it was never shown yet it's already GONE.
                if (emptyChatView != null) emptyChatView.setVisibility(View.GONE);
            } else {
                // Data resolved (cached or fresh) — cancel the pending
                // shimmer-show before it ever gets a chance to appear.
                shimmerHandler.removeCallbacks(shimmerShowRunnable);
                binding.shimmerContainer.stopShimmer();
                binding.shimmerContainer.setVisibility(View.GONE);
                if (refresh instanceof androidx.paging.LoadState.Error) {
                    String msg = ((androidx.paging.LoadState.Error) refresh).getError().getMessage();
                    Toast.makeText(this, "Failed to load messages: " + msg, Toast.LENGTH_SHORT).show();
                }
                boolean isEmpty = pagingAdapter.getItemCount() == 0;
                binding.rvMessages.setVisibility(isEmpty ? View.GONE : View.VISIBLE);
                if (isEmpty) {
                    // PERF: only ever inflated for a genuinely empty chat —
                    // most chat opens have messages and never touch this.
                    getOrInflateEmptyChatView().setVisibility(View.VISIBLE);
                } else if (emptyChatView != null) {
                    emptyChatView.setVisibility(View.GONE);
                }
                // Confirmed-empty chat (genuinely zero messages, ever) —
                // onItemRangeInserted() will never fire since nothing is
                // being inserted, so this is the only signal we'll get.
                // Safe to reveal immediately: there's no content to wait
                // for a layout pass on. Non-empty chats are deliberately
                // NOT handled here — onItemRangeInserted() above triggers
                // the reveal once real items are actually laid out, which
                // is what removed the blink/pop.
                if (isEmpty) {
                    startPostponedContentTransition();
                }
            }
            return null;
        });
    }

    // Swappable Paging source: a MediatorLiveData lets us tear down the old
    // Pager's LiveData and attach a brand-new, freshly-anchored one on demand
    // (see attachPagerWithKey / reanchorPagingToBottomAfterWrite below) instead
    // of being stuck with whatever refresh-key Paging 3's own Room-invalidation
    // path decides to center on.
    private MediatorLiveData<PagingData<Message>> pagingMediator;
    private LiveData<PagingData<Message>> currentPagingLiveSource;

    // LIVE-UPDATE FIX: reference to whichever MessageKeysetPagingSource
    // instance is CURRENTLY backing the live Pager (see attachPagerWithKey's
    // factory lambda, which updates this on every new instance Paging3
    // creates — including the ones it creates internally after a prior
    // invalidate()). severPagingIfAtBottom()/reanchorPagingToBottom() call
    // .invalidate() on this instead of tearing down/rebuilding the whole
    // Pager — invalidate() is the correct, lightweight Paging3 API for
    // "the data changed, please reload," and (unlike a full Pager rebuild)
    // it does NOT reset the RemoteMediator or the LiveData/Transformations
    // pipeline, so the adapter's AsyncPagingDataDiffer just quietly diffs
    // the refreshed page against what's already on screen — no visible
    // "whole list rebuilding" moment, and messages actually show up live
    // again (a bare no-op here — the previous fix — silenced the flicker
    // by never refreshing anything at all, which is why sends/receives
    // stopped appearing until the chat was reopened).
    private volatile com.callx.app.db.paging.MessageKeysetPagingSource currentKeysetSource;

    // PERF FIX: guards startPostponedContentTransition() so it only ever
    // actually resumes the transition once, no matter how many of the
    // trigger points below fire (warm-cache hit, first real Paging load,
    // or the safety timeout).
    private boolean contentTransitionStarted = false;

    // Genuine ceiling only — a normal load is expected to resolve via the
    // real "data ready" triggers (warm-cache hit at line ~488, or Paging's
    // LoadState.NotLoading at line ~1771) well before this fires. This
    // exists purely so a chat whose load hangs/fails doesn't leave the
    // screen frozen mid-transition forever.
    private static final long SAFETY_TRANSITION_TIMEOUT_MS = 3000L;

    // PERF v836: idle-time, one-holder-at-a-time RecycledViewPool warm-up (post first frame).
    private RecyclerView.RecycledViewPool warmupPool;
    private boolean poolWarmupScheduled;
    private void scheduleIdlePoolWarmup() {
        if (poolWarmupScheduled || warmupPool == null) return;
        poolWarmupScheduled = true;
        android.os.Looper.myQueue().addIdleHandler(new android.os.MessageQueue.IdleHandler() {
            @Override public boolean queueIdle() {
                if (isFinishing() || isDestroyed() || binding == null || pagingAdapter == null) return false;
                // stepped: ~3.5ms per idle slot, never one 100ms block
                // v936: 10 per hot type (was 6) on normal-RAM devices: perf report showed ~450 onCreateViewHolder (avg 1.7 ms, 17 GCs)
                // in one scroll; still one holder per idle slot, never a main-thread block. Low-RAM keeps 6.
                // v1280: never build holders while the list is moving (that is exactly the jank we are avoiding);
                // stay armed and top the pool up the moment the list is idle again.
                if (binding.rvMessages.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) return true;
                return pagingAdapter.warmUpRecycledViewPoolStep(binding.rvMessages, warmupPool,
                        com.callx.app.utils.DeviceTier.isLowRamDevice(ChatActivity.this) ? 6 : 12);
            }
        });
    }

    private void startPostponedContentTransition() {
        if (!lockCheckDone) { lockPendingStart = true; return; }
        if (contentTransitionStarted) return;
        contentTransitionStarted = true;
        mark("first data ready (transition armed)");
        // Wait one layout pass so the just-submitted RecyclerView content
        // is actually measured/laid out before the slide plays — otherwise
        // the transition can still start a frame too early.
        binding.getRoot().getViewTreeObserver().addOnPreDrawListener(
                new android.view.ViewTreeObserver.OnPreDrawListener() {
                    @Override public boolean onPreDraw() {
                        binding.getRoot().getViewTreeObserver().removeOnPreDrawListener(this);
                        mark("first real frame drawn (slide starts)");
                        binding.getRoot().post(() -> {
                            mark("first frame draw finished");
                            com.callx.app.debug.OpenPerfLog.flushAccs();
                            scheduleIdlePoolWarmup();
                            // v1403: emoji burst waits out the slide-in (~350ms), then plays if still recent.
                            binding.getRoot().postDelayed(ChatActivity.this::onChatFirstFrameDone, 350L);
                        });
                        startPostponedEnterTransition();
                        return true;
                    }
                });
    }

    private void observePagedMessages() {
        pagingMediator = new MediatorLiveData<>();
        pagingMediator.observe(this, pagingData -> pagingAdapter.submitData(getLifecycle(), pagingData));
        attachFreshBottomAnchoredPager();
    }

    /**
     * WHATSAPP-LEVEL INSTANT REOPEN: paints whatever this chat's
     * LastMessagesCache already has — zero I/O, purely in-memory, populated
     * on a previous open or by onDbReady()'s background seed — into the
     * adapter synchronously, in the same frame as setupPagingRecyclerView(),
     * BEFORE the DB-ready/Firebase-flush/Room-Paging3 chain has even
     * started. That chain still runs exactly as before and remains the only
     * source of truth; this just gives the user something real to look at
     * while it does, instead of a blank screen — the same trick WhatsApp
     * uses (show the last-known state immediately, reconcile silently).
     *
     * This is submitted as a raw PagingData.from(list), completely outside
     * pagingMediator — the mediator/real Pager doesn't exist yet at this
     * point in onCreate() (it's built in observePagedMessages(), which only
     * runs once onDbReady() fires). When the real Pager attaches later,
     * pagingMediator's own submitData() call simply replaces this
     * generation — PagingDataAdapter.submitData() is designed for exactly
     * this "swap in a newer generation" flow (see StarredMessagesActivity
     * for the same pattern), so no special teardown is needed here.
     *
     * FLICKER FIX (the actual reason this was ripped out before): the two
     * generations must be structurally identical or DiffUtil sees the real
     * page as full of "new" date-separator rows and visibly inserts them —
     * bubbles shifting on screen right after open. withDateSeparators()
     * mirrors attachPagerWithKey()'s own insertSeparators() transform
     * exactly, so the cached seed and the real first page line up and the
     * swap is a true no-op in the common case (nothing new arrived) or a
     * clean top-of-list/bottom-of-list diff (new messages did arrive) —
     * never a rebuild of the whole visible list.
     */
    // v828: background warm-frame cache load started in onCreate().
    private java.util.concurrent.FutureTask<Boolean> lastMsgDiskLoad;

    private boolean seededFromCache;

    private void seedInstantRenderFromCache() {
        final java.util.concurrent.FutureTask<Boolean> pendingLoad = lastMsgDiskLoad;
        lastMsgDiskLoad = null;
        if (pendingLoad != null) {
            // PERF v837: was get(250ms) — on a cold process that blocked main the FULL 250ms (and
            // then seeded nothing). Wait at most ~25ms; a late result is applied by done().
            try { pendingLoad.get(25, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (Exception ignored) { }
        }
        seedFromCacheIfStillEmpty();
    }

    /** Idempotent. Never overwrites real Room/Paging data: only seeds while Paging isn't attached yet. */
    private void seedFromCacheIfStillEmpty() {
        if (seededFromCache || isFinishing() || isDestroyed() || binding == null) return;
        if (pagingMediator != null) return;
        if (pagingAdapter != null && pagingAdapter.getItemCount() > 0) return;
        if (chatId == null || pagingAdapter == null) return;
        takeJumpExtra(getIntent());
        if (pendingJumpMsgId != null && pendingJumpTs > 0L) return;   // v1490: seeding would flash the bottom, then jump
        if (!LastMessagesCache.getInstance().has(chatId)) return; // nothing to seed — cold open, no shortcut
        java.util.List<Message> cached = LastMessagesCache.getInstance().get(chatId);
        if (cached.isEmpty()) return;
        // v1408: every cached row is unread -> the divider is above them. Seeding would flash the bottom, then jump.
        final long seedBoundary = unreadBoundaryTs();
        final Long oldestCached = cached.get(0).timestamp;
        if (seedBoundary > 0L && oldestCached != null && oldestCached > seedBoundary) return;
        seededFromCache = true;
        final int[] unreadN = new int[1];
        // v1406: getter (not the raw field, which is still -1 on a cold open): the seed now carries the same divider
        // as the live pipeline -> no divider insert / re-layout when the real Paging generation lands.
        final java.util.List<Message> seeded = withDateSeparators(cached,
                Math.max(0L, unreadBoundaryTs()), unreadOpenMs, currentUid, unreadN);
        // Count known up front -> the divider's first bind already shows "N unread messages".
        if (unreadN[0] > 0) pagingAdapter.presetUnreadDividerCount(unreadN[0]);
        pagingAdapter.submitData(getLifecycle(), PagingData.from(seeded));
    }

    /**
     * PERF FIX (root cause of "few messages instant, many messages slow"):
     * this used to look up the row COUNT and anchor a position-keyed Pager
     * at (count - 1). Room's generated PagingSource for that query is
     * OFFSET-based, so anchoring near the end of a LARGE chat meant SQLite
     * had to walk past thousands of rows before returning a page — cost
     * scaled with chat history size. See MessageKeysetPagingSource for the
     * full explanation.
     *
     * With keyset pagination, REFRESH always means "the most recent page"
     * regardless of key (see MessageKeysetPagingSource.loadSingle), so
     * there's no count to look up at all — no thread hop, no OFFSET scan,
     * no per-chat-size cost. This is strictly simpler AND faster than the
     * in-memory count-cache from the previous fix, which is now removed.
     */
    private void attachFreshBottomAnchoredPager() {
        takeJumpExtra(getIntent());
        if (pendingJumpMsgId != null && pendingJumpTs > 0L) {
            // v1490: opened from the mini-player strip -> the very first generation is the window AROUND the playing bubble.
            openWindowed = true;
            openWindowPending = true;
            openWindowAfterRows = JUMP_WINDOW_AFTER;
            scrollToEndPending = false;
            userTouchedList = true;
            isUserAtBottom = false;
            attachPagerWithKey(new com.callx.app.db.paging.MessageCursor(pendingJumpTs, pendingJumpMsgId));
            return;
        }
        final long boundary = unreadBoundaryTs();
        long unread = unreadHintExtra();
        if (unread < 0L) unread = openRowsAfterBoundary;
        if (OPEN_AT_BOUNDARY_WINDOW && boundary > 0L && unread > OPEN_WINDOW_AFTER) {
            openWindowed = true;
            openWindowPending = true;
            openWindowAfterRows = OPEN_WINDOW_AFTER;
            openWindowUnread = (int) Math.min(Integer.MAX_VALUE, unread);
            attachPagerWithKey(new com.callx.app.db.paging.MessageCursor(boundary, ""));
            return;
        }
        attachPagerWithKey(null);
    }

    /** v1408: leave the unread window and show the newest messages (send / back-to-latest). */
    private boolean exitOpenWindow() {
        if (!openWindowed) return false;
        openWindowed = false;
        openWindowPending = false;
        userTouchedList = true;
        isUserAtBottom = true;
        scrollToEndPending = true;
        attachPagerWithKey(null);
        return true;
    }

    /**
     * Replaces whatever Pager is currently feeding the adapter with a brand
     * new one built with the given initialKey. Removing the old LiveData
     * source first means the old Pager's own Room-invalidation-triggered
     * auto-refresh (whose refresh-key centering is what was causing the
     * "jumps to top / lands in some old batch" bug on every send/receive)
     * can never push another update into the adapter once replaced.
     */
    private void attachPagerWithKey(com.callx.app.db.paging.MessageCursor initialKey) {
        if (isFinishing() || isDestroyed() || binding == null || pagingMediator == null) return;
        if (currentPagingLiveSource != null) pagingMediator.removeSource(currentPagingLiveSource);
        // FIX: RemoteMediator added — previously the Pager only ever read
        // from Room, so scrolling up past whatever the one-shot delta sync
        // had fetched simply dead-ended (see MessageRemoteMediator's class
        // doc). This lets PREPEND reach further back into Firebase on demand.
        com.callx.app.repository.ChatRepository chatRepository =
                com.callx.app.repository.ChatRepository.getInstance(this);
        Pager<com.callx.app.db.paging.MessageCursor, MessageEntity> pager = new Pager<>(
                new PagingConfig(PAGE_SIZE, PREFETCH_DIST, false, pagingInitialLoad(), MAX_PAGED_ITEMS),
                initialKey,
                new com.callx.app.db.paging.MessageRemoteMediator(
                        chatRepository, chatId, PAGE_SIZE,
                        this::onHistoryPrependStarted,
                        this::onHistoryPageInserted,
                        this::onHistoryPrependFinished),
                () -> {
                    com.callx.app.db.paging.MessageKeysetPagingSource src =
                            new com.callx.app.db.paging.MessageKeysetPagingSource(
                                    db.messageDao(), chatId, PAGE_SIZE);
                    src.setModelMapper(ChatActivity::entityToModel);
                    // FIX: carry the previous generation's last-known anchor
                    // forward — see MessageKeysetPagingSource#lastKnownAnchor's
                    // doc. Without this, back-to-back sends (e.g. an image
                    // send immediately followed by a text send) can each spin
                    // up their own fresh PagingSource generation fast enough
                    // that the second one's getRefreshKey() finds no anchor
                    // recorded yet on ITS instance, falls back to a bare
                    // newest-page-only load, and silently drops all the
                    // older history the user had already scrolled through —
                    // which then has to be reloaded from scratch (looks like
                    // the whole list rebuilding) the next time they scroll up.
                    com.callx.app.db.paging.MessageKeysetPagingSource previous = currentKeysetSource;
                    if (previous != null) {
                        src.seedLastKnownAnchor(previous.getLastKnownAnchor());
                        // See MessageKeysetPagingSource#seedLastKnownBeforeCount's
                        // doc — carries the real preserved-history size forward
                        // too, not just the anchor cursor itself.
                        src.seedLastKnownBeforeCount(previous.getLastKnownBeforeCount());
                    }
                    // BUG FIX (flicker/double-insert on every send — confirmed via
                    // ChatPagingDebug log): setRefreshAtLatest() used to only be
                    // called from reanchorPagingToBottom(), on the OLD source
                    // instance, right before .invalidate(). But invalidate() makes
                    // Paging3 call THIS factory to build a brand-new
                    // MessageKeysetPagingSource for the next generation — so that
                    // set-on-the-old-instance call never reached the source that
                    // actually runs loadSingle(). The new instance's refreshAtLatest
                    // silently defaulted back to false every time, so a bottom-
                    // anchored send was refreshing as if the user were mid-history:
                    // smaller beforeLimit/afterLimit, nextKey left non-null, and
                    // Paging then auto-fired an immediate follow-up APPEND load a
                    // moment later — two separate insert/rebuild passes per send,
                    // which is exactly the flicker/junk. Seed it here, on every new
                    // instance, from the live isUserAtBottom field — same pattern
                    // already used for lastKnownAnchor/lastKnownBeforeCount above.
                    // A history PREPEND is never a bottom refresh. Use the
                    // exact message/offset captured before Firebase started
                    // so an invalidation cannot rebuild the list at the tail.
                    if (historyPrependInProgress
                            && historyViewportRestoreRequested
                            && historyViewportAnchorId != null) {
                        src.setExplicitRefreshAnchor(new com.callx.app.db.paging.MessageCursor(
                                historyViewportAnchorTimestamp, historyViewportAnchorId));
                        src.setRefreshAtLatest(false);
                    } else {
                        src.setRefreshAtLatest(isUserAtBottom);
                    }
                    // Paging3 calls this factory again on its own every time
                    // the previous source is invalidated (manually via
                    // reanchorPagingToBottom() below, or from any other
                    // invalidation path) — always keep the reference pointed
                    // at whichever instance is actually live right now.
                    if (openWindowPending) { // first generation of a windowed open/jump; must follow the seeding
                        openWindowPending = false;
                        src.setOpenWindow(OPEN_WINDOW_BEFORE, openWindowAfterRows);
                    }
                    currentKeysetSource = src;
                    return src;
                }
        );
        currentPagingLiveSource = Transformations.map(
                PagingLiveData.getLiveData(pager),
                pagingData -> {
                    PagingDateLabels.refresh(); // once per Paging generation (throttled), not per item
                    PagingData<Message> mapped =
                            PagingDataTransforms.map(pagingData, DIRECT_EXECUTOR, ChatActivity::pagedModel);
                    // Insert date separators as synthetic Message rows (type="date_separator").
                    // insertSeparators() is called with (before, after):
                    //   • before=null  → after is first item → always insert a date chip above it.
                    //   • after=null   → before is last item  → no chip needed at the end.
                    //   • both non-null → insert chip only when they belong to different days.
                    PagingData<Message> withDates = PagingDataTransforms.insertSeparators(mapped, DIRECT_EXECUTOR,
                            (before, after) -> {
                                if (after == null) return null; // end of list — no separator needed
                                // PERF: per-message day key is memoized (computed once at model build);
                                // no Calendar / timezone math / per-pair recompute here.
                                final long afterKey = after.timestamp != null
                                        ? PagingDateLabels.dayKeyOf(after) : Long.MIN_VALUE;
                                boolean differentDay = before == null  // first item
                                        || before.timestamp == null
                                        || after.timestamp == null
                                        || PagingDateLabels.dayKeyOf(before) != afterKey;
                                if (!differentDay) return null;
                                return PagingDateLabels.separatorFor(
                                        afterKey != Long.MIN_VALUE ? afterKey : PagingDateLabels.dayKey(0L),
                                        after.timestamp != null ? after.timestamp : 0L,
                                        before != null ? before.timestamp : null);
                            });
                    // PASS 2 — "N unread messages" divider. Pure function of (before, after, T):
                    // no extra state, no invalidate/refresh, identical on every Paging generation.
                    // Runs after the date pass so it lands BETWEEN a day chip and the first
                    // unread message when both apply.
                    final long boundary = unreadBoundaryTs(); // cached after 1st read
                    final long maxTs = unreadOpenMs;
                    // PERF: no unread at open (the common case) -> once the open burst window is
                    // over, later Paging generations skip this whole transform pass.
                    if (boundary <= 0L || !unreadDividerPossible()) return withDates;
                    return PagingDataTransforms.insertSeparators(withDates, DIRECT_EXECUTOR,
                            (before, after) -> {
                                if (before == null || after == null) return null;
                                Long beforeTs = before.sepDayKey != Long.MIN_VALUE // date-separator row (no string compare)
                                        ? before.prevTimestamp : before.timestamp;
                                if (!isUnreadBoundary(boundary, maxTs, currentUid, beforeTs, after)) return null;
                                unreadDividerInserted = true;
                                return newUnreadDividerRow();
                            });
                }
        );
        pagingMediator.addSource(currentPagingLiveSource, pagingMediator::setValue);
    }

    /**
     * FLICKER FIX + LIVE-UPDATE FIX (see currentKeysetSource's field doc for
     * the full story): this used to tear down the entire Pager/LiveData/
     * transform pipeline on every single write (2–3 times per message —
     * insertMessage("pending"), updateStatus("sent"), and every incoming
     * flushPendingRoomWrites()), which is what made the whole chat look
     * like it was rebuilding on every send/receive. A bare no-op fixed
     * that but silently broke live updates entirely. The hand-written
     * MessageKeysetPagingSource is now refreshed explicitly by this Activity
     * for current-chat writes and by MessageRemoteMediator for older-page
     * inserts.
     *
     * The actual fix: call invalidate() on the specific PagingSource
     * instance that's currently live (see reanchorPagingToBottom() below)
     * instead of severing/rebuilding anything. invalidate() is exactly the
     * API Paging3 expects for "the underlying data changed, please
     * reload" — it reuses the SAME Pager/RemoteMediator/LiveData chain
     * (no visible reset). MessageKeysetPagingSource.getRefreshKey() anchors
     * the reload on whatever's closest to the current viewport (see that
     * method's doc) instead of forcing the newest page, so the reload this
     * triggers preserves scroll position for a reader in history and still
     * picks up new tail messages for a reader at the bottom — see
     * setRefreshAtLatest() below for how that distinction is passed in.
     */
    @Override
    public boolean severPagingIfAtBottom() {
        // Return true whenever a live source exists so current-chat writes
        // receive one explicit, debounced refresh; unrelated Room writes
        // never reach this source.
        return currentKeysetSource != null;
    }

    /**
     * Request one lightweight Paging refresh after a Room write. Multiple
     * callbacks in the same send/receive burst collapse into one invalidate().
     * Keeping this on the main queue also guarantees that RecyclerView sees
     * one coherent differ update instead of several competing refreshes.
     */
    @Override
    public void reanchorPagingToBottom() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread(this::reanchorPagingToBottom);
            return;
        }
        if (binding == null || isFinishing() || isDestroyed()) return;
        if (pendingPagingRefreshRunnable == null) {
            pendingPagingRefreshRunnable = () -> {
                final Runnable self = pendingPagingRefreshRunnable;
                pendingPagingRefreshRunnable = null;
                if (isFinishing() || isDestroyed()) return;
                // v1430: never swap the Paging generation under the user's finger. A refresh that lands mid-drag/fling
                // re-anchors the stackFromEnd list and the list "snaps" to the bottom. Wait for idle (bounded, so a long
                // fling can't starve a live update); the refresh is just a coalesced invalidate(), so waiting loses nothing.
                if (self != null && binding != null
                        && binding.rvMessages.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
                    final long now = android.os.SystemClock.uptimeMillis();
                    if (pagingRefreshDeferStartMs == 0L) pagingRefreshDeferStartMs = now;
                    if (now - pagingRefreshDeferStartMs < PAGING_REFRESH_MAX_DEFER_MS) {
                        pendingPagingRefreshRunnable = self;
                        binding.rvMessages.postDelayed(self, PAGING_REFRESH_DEFER_POLL_MS);
                        return;
                    }
                }
                pagingRefreshDeferStartMs = 0L;
                com.callx.app.db.paging.MessageKeysetPagingSource src = currentKeysetSource;
                {
                    com.callx.app.debug.DebugLogBuffer.d("ChatPagingDebug",
                            "reanchorPagingToBottom FIRING: isUserAtBottom=" + isUserAtBottom
                             + " srcNonNull=" + (src != null));
                }
                if (src != null) {
                    // NOTE: this setRefreshAtLatest() call only affects the
                    // CURRENT (about-to-be-invalidated) instance — harmless to
                    // leave in case anything else ever reads the flag off `src`
                    // directly, but it is NOT what the next generation's
                    // loadSingle() actually sees. See the factory lambda in
                    // attachPagerWithKey() (search "BUG FIX (flicker/double-
                    // insert") for where the value that matters is now seeded.
                    src.setRefreshAtLatest(isUserAtBottom);
                    src.invalidate();
                }
            };
        }
        binding.rvMessages.removeCallbacks(pendingPagingRefreshRunnable);
        final boolean fast = fastNextPagingRefresh;
        fastNextPagingRefresh = false;
        binding.rvMessages.postDelayed(
                pendingPagingRefreshRunnable, fast ? 0L : PAGING_REFRESH_DEBOUNCE_MS);
    }

    @Override
    public void updateMessageStatus(String messageId, String status) {
        if (messageId == null || status == null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread(() -> updateMessageStatus(messageId, status));
            return;
        }
        if (pagingAdapter == null) return;
        pagingAdapter.updateMessageStatus(messageId, status);
    }

    private void startRealtimeListenerEarly() {
        // PERF FIX v8: DB ready hone se PEHLE Firebase listener lagao.
        // Incoming messages pendingUpserts buffer mein queue hote hain.
        // flushPendingRoomWrites() onDbReady() mein call hoga — ek transaction.
        //
        // BUG FIX: yeh pehle `this.db != null` check karta tha — lekin `db`
        // field ek ALAG ioExecutor task se set hota hai (Step 2, neeche) jo
        // SAME 2-thread pool pe concurrently chalta hai. Race condition ki
        // wajah se `db` yahan almost always abhi tak null hota tha, har
        // single chat open pe lastTs=0 ban jaata tha — matlab Firebase
        // hamesha FULL limitToLast(30) resync karta tha (delta sync kabhi
        // nahi chalta tha), saare 30 messages re-upsert hote, Room table
        // invalidate hoti, aur Paging poori list reload kar deta — yahi
        // "har baar messages reload hote hain" wapas aane ka asli reason.
        // AppDatabase pehle se warm hai (app-start fix), seedha call karo —
        // koi gating ki zaroorat nahi.
        safeIoExecute(() -> {
            MessageCursor cursor = CacheManager.getInstance(this).getLastSyncCursor(chatId);
            runOnUiThread(() -> attachFirebaseListener(cursor));
            // PERF: Firebase attach is queued FIRST; the unread-boundary prefs read (usually already
            // parsed, see onCreate) happens after, still off the main thread. The main-thread Paging
            // lambda falls back to the same synchronized loader if it ever gets there first.
            unreadBoundaryTs();
        });
    }

    private void startRealtimeListener() {
        safeIoExecute(() -> {
            MessageCursor cursor = CacheManager.getInstance(this).getLastSyncCursor(chatId);
            runOnUiThread(() -> attachFirebaseListener(cursor));
        });
    }

    private void attachFirebaseListener(MessageCursor cursor) {
        com.callx.app.db.CardRepair.run(this, chatId, messagesRef);
        if (messageQuery != null && messageListener != null) {
            messageQuery.removeEventListener(messageListener);
        }
        // GAP FIX (#1 — true server cursor): prefer the seq index the moment
        // this chat's cursor has one — see MessageCursor#hasSeq / Message#seq.
        // Falls back to the original timestamp cursor for chats that haven't
        // synced a seq-bearing message yet (pre-migration history, or a chat
        // whose most recent message hasn't had assignMessageSeq catch up to
        // it yet — see that function's "brief window" note).
        // LIVE-DELIVERY FIX: the live listener must NOT depend on server `seq`.
        // `seq` is assigned later by the server (poll/trigger); a message with
        // no seq yet sorts as null, i.e. OUTSIDE orderByChild("seq").startAt(n),
        // so it never fired onChildAdded until reopen. Live = timestamp query;
        // seq is only used as a gap-check filter (isAfterSyncCursor).
        if (cursor != null) {
            messageQuery = messagesRef.orderByChild("timestamp").startAt((double) cursor.timestamp);
        } else {
            messageQuery = messagesRef.orderByChild("timestamp").limitToLast(INITIAL_LOAD);
        }
        com.google.firebase.database.Query query = messageQuery;

        messageListener = new ChildEventListener() {
            @Override public void onChildAdded(DataSnapshot snapshot, String prev) {
                Message m = snapshot.getValue(Message.class);
                if (m == null) return;
                m.id = snapshot.getKey();
                if (cursor != null && !isAfterSyncCursor(m, cursor)) return;
                // PERF FIX (ultra-opt pass): decryptIncomingIfNeeded() below
                // does real crypto (double-ratchet step) PLUS
                // EncryptedSharedPreferences disk I/O (AES256_GCM read/write)
                // — and Firebase's ChildEventListener callbacks fire on the
                // MAIN THREAD by default. Running that synchronously here
                // meant every single incoming message, including the initial
                // 80-100 message burst on chat-open, blocked the UI thread
                // for its full decrypt+disk cost right as RecyclerView was
                // trying to lay out/scroll the very first frames.
                // Fix: hop the decrypt itself onto e2eeDecryptExecutor — a
                // DEDICATED SINGLE-THREAD executor, not the general 6-thread
                // ChatIoExecutor pool. That's deliberate: the double ratchet
                // is order-dependent (decrypting message N+1 before N can
                // desync the chain), and a single-thread executor processes
                // tasks strictly FIFO in the same order onChildAdded fired
                // them on the main thread, so arrival order is preserved
                // exactly as before — only the expensive work itself moves
                // off the UI thread. Everything that still needs main-thread
                // affinity (pendingUpserts/pendingRemovals are plain, non
                // -thread-safe collections — see queueRoomWrite — plus
                // presenceController/emojiBurstController) hops back via
                // runOnUiThread() once decrypt is done.
                final String burstUid = currentUid;   // v1402: qualification runs here, off the main thread
                // v1404: live = initial replay finished (or fallback elapsed) — qualification no longer trusts the
                // SENDER's clock alone (see ChatEmojiBurstController#isBurstCandidate).
                final boolean burstLiveNow = burstLive
                        || (android.os.SystemClock.elapsedRealtime() - burstAttachElapsedMs) > BURST_LIVE_FALLBACK_MS;
                e2eeDecryptExecutor().execute(() -> {
                    decryptIncomingIfNeeded(m);
                    final boolean burst = ChatEmojiBurstController.isBurstCandidate(m, burstUid, burstLiveNow);
                    // PERF (v_jank2): pre-compute the Linkify pass here too — same
                    // background thread already paying for decrypt, so the chat
                    // UI thread never has to run link-regex on this message.
                    com.callx.app.conversation.MessagePagingAdapter.prewarmLinkifyCache(m);
                    // New rows must keep their structural-refresh semantics;
                    // only subsequent updates for the same ID are keyed.
                    chatUiEventBatcher.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        boolean visible = pagingAdapter != null
                                && pagingAdapter.applyRealtimeUpdate(m);
                        queueRoomWrite(m, !visible);
                        if (!visible) noteMessageBeyondWindow(m);
                        // TICK FIX v2: this is where our own just-sent message
                        // (or one that arrived via delta sync on chat reopen)
                        // first becomes known to this Activity with its real
                        // Firebase key. If it's ours and not read yet, start
                        // tracking it now instead of waiting for the next
                        // syncPendingStatusListeners() pass — see
                        // pendingStatusListeners field doc.
                        if (m.senderId != null && m.senderId.equals(currentUid) && !"read".equals(m.status)) {
                            attachPendingStatusListener(m.id);
                        }
                        // PERF FIX v25: no longer fires MessageStatusSync.upgradeStatus()
                        // (an individual Firebase runTransaction() + synchronous
                        // SharedPreferences/PendingAckQueue write) per incoming message
                        // here. That ran on the main thread for every single message in
                        // the initial burst — opening a chat with 80-100 unread messages
                        // meant 80-100 back-to-back transactions + disk writes competing
                        // with the very first frames of RecyclerView layout/scroll, which
                        // is what made "chat khulna slow" / scroll jank on open. The chat
                        // is open right now, so delivered and read happen in the same
                        // instant anyway — presenceController.markRead() below already
                        // buffers ALL of this into ONE batched updateChildren() call that
                        // now stamps status=read + deliveredAt + readAt together (see
                        // ChatPresenceController#flushPendingReadStatus()). The
                        // transaction-based upgradeStatus() path stays in place for the
                        // genuinely rare, one-off cases where the chat is NOT open —
                        // CallxMessagingService (FCM push) and GlobalDeliveryAckManager.
                        presenceController.markRead(m);
                        if (burst) { getEmojiBurstController().onMessageReceived(m); ChatExtras.rain(ChatActivity.this, m.text); }
                        if (burstLiveNow) refreshStreakSoon();
                    });
                });
            }
            @Override public void onChildChanged(DataSnapshot snapshot, String prev) {
                Message m = snapshot.getValue(Message.class);
                if (m == null) return;
                m.id = snapshot.getKey();
                // PERF (edit path): Firebase delivers this callback on the main thread, so
                // we can recognise the echo of OUR OWN edit right here — before the decrypt
                // executor hop, linkify/layout precompute and Room batching. It is
                // byte-identical to what the adapter already shows (verified field by
                // field), so the only work left is the (no-op) realtime apply, still
                // routed through the per-id batcher so ordering/coalescing is unchanged.
                if (pagingAdapter != null && pagingAdapter.isRedundantEditEcho(m)) {
                    chatUiEventBatcher.postForMessage(m.id, () -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (pagingAdapter != null) pagingAdapter.applyRealtimeUpdate(m);
                    });
                    return;
                }
                // Same off-main-thread decrypt fix as onChildAdded above.
                e2eeDecryptExecutor().execute(() -> {
                    decryptIncomingIfNeeded(m);
                    // PERF (v_jank2): pre-compute the Linkify pass here too — same
                    // background thread already paying for decrypt, so the chat
                    // UI thread never has to run link-regex on this message.
                    com.callx.app.conversation.MessagePagingAdapter.prewarmLinkifyCache(m);
                    // PERF (edit path): warm the canvas text layout + markdown/emoji
                    // spans here, off the UI thread, so the FLAG_TEXT rebind that
                    // applyRealtimeUpdate() triggers for a remote edit is a cache hit.
                    if ("text".equals(m.type)) {
                        com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                .precomputeTextLayoutIfPossible(m.text, Boolean.TRUE.equals(m.deleted), m.senderId);
                    }
                    chatUiEventBatcher.postForMessage(m.id, () -> {
                        if (isFinishing() || isDestroyed()) return;
                        // A changed row is not a structural insert. If it is
                        // outside the loaded window, Room keeps it ready for
                        // the next history load without rebuilding the pager.
                        // Echo of OUR OWN edit (already written to Room by the edit
                        // flow) -> skip the second Room write + Paging invalidation.
                        // Must be evaluated BEFORE applyRealtimeUpdate() overwrites
                        // the adapter's copy.
                        final boolean redundantEditEcho = pagingAdapter != null
                                && pagingAdapter.isRedundantEditEcho(m);
                        boolean visibleNow = pagingAdapter != null
                                && pagingAdapter.applyRealtimeUpdate(m);
                        // A message that was first seen with no seq / outside the
                        // loaded window and is newer than the loaded tail must
                        // trigger a real Paging refresh, else it only shows on reopen.
                        if (!redundantEditEcho) {
                            queueRoomWrite(m, !visibleNow && isBeyondLoadedTail(m));
                        }
                        if (m.senderId != null && m.senderId.equals(currentUid) && !"read".equals(m.status)) {
                            attachPendingStatusListener(m.id);
                        } else if ("read".equals(m.status)) {
                            scheduleStatusListenerDetach(m.id);
                        }
                    });
                });
            }
            @Override public void onChildRemoved(DataSnapshot snapshot) {
                String key = snapshot.getKey();
                if (key == null) return;
                // PERF FIX: buffer the removal too, so a delete that lands in the
                // same burst as the initial load coalesces into the same single
                // Room transaction instead of firing its own invalidation.
                pendingUpserts.remove(key);
                pendingRemovals.add(key);
                pendingStructuralPagingRefresh = true;
                scheduleWriteFlush();
                detachPendingStatusListener(key);
            }
            @Override public void onChildMoved(DataSnapshot s, String p) {}
            @Override public void onCancelled(DatabaseError error) {}
        };
        burstLive = false;
        burstAttachElapsedMs = android.os.SystemClock.elapsedRealtime();
        query.addChildEventListener(messageListener);
        // v1404: Firebase fires this after the child events of the initial replay. We never call getValue() on it, so it
        // costs one empty callback; it only flips the flag the emoji burst uses to tell backlog from live.
        query.addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snapshot) { burstLive = true; }
            @Override public void onCancelled(DatabaseError error) { }
        });
        attachHistoryWatcher();

        // ── TICK FIX v2 (per-message ack) ───────────────────────────────
        // BUG this replaces: messageListener above is attached to a DELTA
        // query — startAfter(lastTs) on every reopen after the first. A
        // brand-new Firebase Query only reports onChildChanged for children
        // INSIDE its own filtered result set; a message whose timestamp is
        // <= lastTs was never part of this query's window, so once the
        // sender leaves the chat and comes back later, Firebase never tells
        // this listener about a "sent" -> "delivered" -> "read" update on
        // that already-synced message. Net effect without SOME fix here:
        // ticks silently freeze at "sent" forever.
        //
        // The previous fix for that (limitToLast(STATUS_SYNC_WINDOW) + a
        // second ChildEventListener) re-introduced a worse bug: attaching a
        // ChildEventListener to a limitToLast window makes Firebase replay
        // onChildAdded — with the FULL node payload already downloaded —
        // for every child in that window, every single time the chat is
        // opened, even though the handler discarded it. That's a real
        // re-fetch of up to 100 messages' full data on every chat open.
        //
        // FIX: don't watch a window at all. Pull the ids of our own
        // outgoing messages that haven't reached 'read' yet from Room (an
        // on-device query, zero network cost) and attach ONE lightweight
        // messagesRef.child(id) listener per pending message — exactly the
        // per-message ack model WhatsApp uses. Each listener detaches itself
        // the moment that message reaches 'read', so the live set is always
        // just "whatever's still in flight", not a fixed re-synced window.
        syncPendingStatusListeners();
    }

    /**
     * GAP FIX (stale edit/delete on old messages): see historyQuery field
     * doc above. Bounded to the last HISTORY_WATCH_WINDOW messages so a
     * long-running chat doesn't keep an unbounded live socket open — that
     * window comfortably covers "someone edited/deleted something from
     * earlier in this session or a bit before," which is the realistic case;
     * anything older than that reconciles on next full reopen (cursor reset)
     * rather than live. onChildAdded is intentionally a no-op: this listener
     * exists only to catch changes/removals, never to (re)insert — messageQuery
     * above and the cold delta/backfill paths already own inserts, and Firebase
     * downloads each child's full payload the instant a ChildEventListener is
     * attached regardless of which callback we act on, so there's no bandwidth
     * saved by skipping the attach — only by not re-processing what it fires.
     */
    private void attachHistoryWatcher() {
        if (historyQuery != null && historyListener != null) {
            historyQuery.removeEventListener(historyListener);
        }
        historyQuery = messagesRef.orderByChild("timestamp").limitToLast(HISTORY_WATCH_WINDOW);
        Query hQuery = historyQuery;

        historyListener = new ChildEventListener() {
            @Override public void onChildAdded(DataSnapshot snapshot, String prev) {
                // No-op by design — see method doc.
            }
            @Override public void onChildChanged(DataSnapshot snapshot, String prev) {
                Message m = snapshot.getValue(Message.class);
                if (m == null) return;
                m.id = snapshot.getKey();
                // Same off-main-thread decrypt as the primary listener — order
                // doesn't matter here since this is strictly older/settled
                // messages, not a live in-order ratchet stream, but keeping it
                // off the UI thread still matters for the same reason (disk
                // I/O in EncryptedSharedPreferences).
                e2eeDecryptExecutor().execute(() -> {
                    decryptIncomingIfNeeded(m);
                    // PERF (v_jank2): pre-compute the Linkify pass here too — same
                    // background thread already paying for decrypt, so the chat
                    // UI thread never has to run link-regex on this message.
                    com.callx.app.conversation.MessagePagingAdapter.prewarmLinkifyCache(m);
                    chatUiEventBatcher.postForMessage(m.id, () -> {
                        if (isFinishing() || isDestroyed()) return;
                        pagingAdapterApplyRealtime(m);
                        queueRoomWrite(m, false);
                        if (m.senderId != null && m.senderId.equals(currentUid) && !"read".equals(m.status)) {
                            attachPendingStatusListener(m.id);
                        } else if ("read".equals(m.status)) {
                            scheduleStatusListenerDetach(m.id);
                        }
                    });
                });
            }
            @Override public void onChildRemoved(DataSnapshot snapshot) {
                String key = snapshot.getKey();
                if (key == null) return;
                // Already on the main thread (Firebase's default callback
                // thread) — same as the primary listener's onChildRemoved.
                pendingUpserts.remove(key);
                pendingRemovals.add(key);
                pendingStructuralPagingRefresh = true;
                scheduleWriteFlush();
                detachPendingStatusListener(key);
            }
            @Override public void onChildMoved(DataSnapshot s, String p) {}
            @Override public void onCancelled(DatabaseError error) {}
        };
        hQuery.addChildEventListener(historyListener);
    }

    // ULTRA-OPT: above this count, skip straight to a persistent listener per
    // pending message and instead resolve current status via parallel
    // one-time reads first (see batchFetchAndAttach doc below) — a large
    // "sent"/"delivered" backlog (broadcast reply burst, coming back online
    // after a while) would otherwise open that many simultaneous sockets at
    // once for no reason: most of them are usually already 'read' by the
    // time we check.
    private static final int BATCH_STATUS_THRESHOLD = 10;
    // ULTRA-OPT: debounce before actually detaching a listener once a
    // message reaches 'read'. A read receipt can flicker (delivered write
    // lands, then read write lands a moment later) — tearing the listener
    // down and never re-attaching it is fine either way since 'read' is
    // terminal, but this debounce avoids listener churn (attach/detach
    // thrash) if saveToRoom/UI processing races the two writes.
    private static final long STATUS_DETACH_DEBOUNCE_MS = 2500;
    private final android.os.Handler statusDetachHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.Map<String, Runnable> pendingDetachRunnables = new java.util.HashMap<>();

    // ── ULTRA-OPT (presence-aware throttling) ───────────────────────────────
    // If the partner is offline there is nobody on the other end to flip
    // sent -> delivered -> read, so opening a live messagesRef.child(id)
    // socket for every pending message the instant they're sent is wasted —
    // it'll just sit there doing nothing until the partner's device comes
    // back online. Instead we track a single lightweight presence listener
    // on users/{partnerUid}/online and defer attaching per-message listeners
    // while offline; the moment presence flips to online we replay the
    // deferred ids in one go. Anything that resolves without us watching
    // (partner came online + read while this listener happened to be
    // mid-flip) is still caught by the next syncPendingStatusListeners()
    // pass on resume or by a live onChildChanged from messageListener.
    private Boolean partnerOnlineCached = null;
    // PERF FIX (duplicate presence read #1): this used to be its own raw
    // ValueEventListener attached straight to users/{partnerUid}/online —
    // a THIRD independent subscription to the exact same users/{partnerUid}
    // node that ChatPresenceController.watchPartnerStatus() already watches
    // via ChatPresenceRepo under the key "status:" + partnerUid (see that
    // class's key naming — same key, same underlying DatabaseReference).
    // Every chat open was therefore firing two separate network
    // subscriptions to one node instead of sharing one. Now this reuses the
    // exact same ChatPresenceRepo key, so it rides the same shared,
    // grace-period-debounced listener: no extra round trip, and reopening
    // the same chat within the grace window replays the cached snapshot
    // instantly instead of resubscribing.
    private Runnable partnerPresenceUnsub;
    private final java.util.LinkedHashSet<String> deferredStatusIds = new java.util.LinkedHashSet<>();

    /** Ordinal rank so optimistic UI never regresses on a stale echo — mirrors MessageStatusSync#rank(). */
    private static int statusRank(String status) {
        if (status == null) return -1;
        switch (status) {
            case "pending":   return 0;
            case "sent":      return 1;
            case "delivered": return 2;
            case "read":
            case "seen":      return 3;
            default:          return -1;
        }
    }

    // ── ULTRA-OPT (local optimistic tick prediction) ────────────────────────
    // messageId -> rank of the status we've already shown optimistically
    // (see markOptimisticDelivered / ChatMessageSender). Firebase's own
    // status writes are monotonic (MessageStatusSync uses a transaction), but
    // the *read* that reaches our listener can still momentarily reflect a
    // status older than what we've already predicted (e.g. we guessed
    // "delivered" the instant the push succeeded; the listener's very next
    // callback can still be carrying the pre-ack "sent" snapshot). Comparing
    // against this floor lets us ignore that stale echo instead of flickering
    // the tick backwards, while still accepting anything that's caught up or
    // moved further (delivered confirmed, or read).
    private final java.util.Map<String, Integer> optimisticStatusFloor = new java.util.HashMap<>();

    @Override
    public Boolean isPartnerOnlineCached() { return partnerOnlineCached; }

    @Override
    public void markOptimisticDelivered(String messageId) {
        if (messageId == null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread(() -> markOptimisticDelivered(messageId));
            return;
        }
        // Never downgrade — if we already know it's read (or already marked
        // delivered), don't stomp a newer floor with an older one.
        Integer existing = optimisticStatusFloor.get(messageId);
        int deliveredRank = statusRank("delivered");
        if (existing != null && existing >= deliveredRank) return;
        optimisticStatusFloor.put(messageId, deliveredRank);
        updateMessageStatus(messageId, "delivered");
    }

    /**
     * Attaches the single, chat-lifetime presence listener used for
     * throttling above.
     *
     * PERF FIX (duplicate presence read #1): routed through
     * ChatPresenceRepo using the SAME key ("status:" + partnerUid) and
     * the SAME full users/{partnerUid} reference that
     * ChatPresenceController.watchPartnerStatus() already subscribes to —
     * so this no longer opens its own second Firebase listener on the
     * node. We just read the "online" child back out of the shared
     * snapshot instead of watching a narrower child path directly.
     */
    private void attachPartnerPresenceListener() {
        if (partnerUid == null || partnerUid.isEmpty() || partnerPresenceUnsub != null) return;
        partnerPresenceUnsub = com.callx.app.utils.PartnerPresence.observe(partnerUid, (online, lastSeen, ghost, incog, lsv) -> {
            boolean wasOffline = Boolean.FALSE.equals(partnerOnlineCached);
            partnerOnlineCached = Boolean.TRUE.equals(online);
            if (partnerOnlineCached && wasOffline && !deferredStatusIds.isEmpty()) {
                java.util.List<String> ids = new java.util.ArrayList<>(deferredStatusIds);
                deferredStatusIds.clear();
                for (String id : ids) attachPendingStatusListener(id);
            }
        });
    }

    private void detachPartnerPresenceListener() {
        if (partnerPresenceUnsub != null) {
            partnerPresenceUnsub.run();
            partnerPresenceUnsub = null;
        }
    }

    /**
     * TICK FIX v2: reads Room for our own outgoing messages in this chat
     * that aren't 'read' yet, and makes sure each one has a live
     * messagesRef.child(id) listener attached. Safe to call repeatedly —
     * attachPendingStatusListener() no-ops for ids already tracked.
     * ULTRA-OPT: routes through a one-time batched fetch first when the
     * backlog is large (see BATCH_STATUS_THRESHOLD).
     */
    private void syncPendingStatusListeners() {
        if (messagesRef == null || currentUid == null) return;
        safeIoExecute(() -> {
            if (db == null) return;
            java.util.List<String> ids = db.messageDao().getPendingOutgoingMessageIds(chatId, currentUid);
            if (ids.isEmpty()) return;
            runOnUiThread(() -> {
                java.util.List<String> notYetTracked = new java.util.ArrayList<>();
                for (String id : ids) {
                    if (!pendingStatusListeners.containsKey(id)) notYetTracked.add(id);
                }
                if (notYetTracked.isEmpty()) return;
                if (notYetTracked.size() > BATCH_STATUS_THRESHOLD) {
                    batchFetchAndAttach(notYetTracked);
                } else {
                    for (String id : notYetTracked) attachPendingStatusListener(id);
                }
            });
        });
    }

    /**
     * ULTRA-OPT (batch listener attach): resolves current status for a large
     * pending backlog via parallel ONE-TIME reads (DatabaseReference#get())
     * instead of opening a persistent ValueEventListener per message up
     * front. Messages that come back already 'read' never get a live
     * listener at all — only the ones still genuinely in flight after this
     * batch resolves do. This is the client-side version of "one batched
     * status-fetch, then tick-only listeners"; a real deployment could swap
     * the parallel get() calls below for a single Cloud Function/REST call
     * that does the multi-path read server-side, but the attach pattern
     * (resolve first, listen only to what's still pending) is identical.
     */
    private void batchFetchAndAttach(java.util.List<String> ids) {
        java.util.List<com.google.android.gms.tasks.Task<DataSnapshot>> tasks = new java.util.ArrayList<>(ids.size());
        for (String id : ids) tasks.add(messagesRef.child(id).get());
        com.google.android.gms.tasks.Tasks.whenAllComplete(tasks).addOnCompleteListener(ignored -> {
            for (int i = 0; i < ids.size(); i++) {
                String id = ids.get(i);
                com.google.android.gms.tasks.Task<DataSnapshot> t = tasks.get(i);
                if (!t.isSuccessful() || t.getResult() == null) {
                    // Couldn't resolve in the batch — fall back to a live listener.
                    attachPendingStatusListener(id);
                    continue;
                }
                DataSnapshot snapshot = t.getResult();
                Message m = snapshot.getValue(Message.class);
                if (m == null) continue;
                m.id = snapshot.getKey();
                e2eeDecryptExecutor().execute(() -> {
                    decryptIncomingIfNeeded(m);
                    // PERF (v_jank2): pre-compute the Linkify pass here too — same
                    // background thread already paying for decrypt, so the chat
                    // UI thread never has to run link-regex on this message.
                    com.callx.app.conversation.MessagePagingAdapter.prewarmLinkifyCache(m);
                    chatUiEventBatcher.postForMessage(m.id, () -> {
                        if (isFinishing() || isDestroyed()) return;
                        pagingAdapterApplyRealtime(m);
                        queueRoomWrite(m, false);
                        // Only messages still not 'read' after this batch
                        // resolve get a persistent listener — this is where
                        // the real listener-count savings come from.
                        if (!"read".equals(m.status)) attachPendingStatusListener(id);
                    });
                });
            }
        });
    }

    /**
     * Attaches a single-node listener for one pending outgoing message so we
     * hear its next status change (sent -> delivered -> read) without
     * re-subscribing to any wider window. No-ops if already tracked. Detach
     * is debounced once the message reaches 'read' (see
     * STATUS_DETACH_DEBOUNCE_MS) so the live-listener set stays close to
     * "still in flight" without thrashing on rapid delivered->read flicker.
     */
    private void attachPendingStatusListener(String messageId) {
        if (messageId == null || pendingStatusListeners.containsKey(messageId)) return;
        // ULTRA-OPT (presence-aware throttling): partner offline → nothing
        // will change server-side until they come back, so don't open a
        // socket for it yet. Queue it and let attachPartnerPresenceListener()
        // replay it the moment presence flips to online.
        if (Boolean.FALSE.equals(partnerOnlineCached)) {
            deferredStatusIds.add(messageId);
            return;
        }
        DatabaseReference ref = messagesRef.child(messageId);
        ValueEventListener listener = new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snapshot) {
                Message m = snapshot.getValue(Message.class);
                if (m == null) {
                    detachPendingStatusListenerImmediate(messageId);
                    return;
                }
                m.id = snapshot.getKey();
                // ULTRA-OPT (local optimistic tick prediction): if we've
                // already predicted a further-along status for this id (see
                // markOptimisticDelivered), ignore a snapshot that's still
                // behind that prediction instead of flickering the tick back
                // — but keep the listener alive so the real confirmation
                // (or the eventual "read") still comes through.
                Integer floor = optimisticStatusFloor.get(messageId);
                if (floor != null) {
                    if (statusRank(m.status) < floor) return;
                    optimisticStatusFloor.remove(messageId); // caught up — reconciled
                }
                // Same off-main-thread decrypt fix as messageListener above:
                // a tick update on an E2E message still carries ciphertext
                // in the raw snapshot (only status/deliveredAt/readAt
                // actually changed), so this must decrypt before it reaches
                // saveToRoom()'s Room REPLACE or it'll clobber the already-
                // decrypted plaintext row with raw "e2r1:" ciphertext.
                e2eeDecryptExecutor().execute(() -> {
                    decryptIncomingIfNeeded(m);
                    // PERF (v_jank2): pre-compute the Linkify pass here too — same
                    // background thread already paying for decrypt, so the chat
                    // UI thread never has to run link-regex on this message.
                    com.callx.app.conversation.MessagePagingAdapter.prewarmLinkifyCache(m);
                    chatUiEventBatcher.postForMessage(m.id, () -> {
                        if (isFinishing() || isDestroyed()) return;
                        pagingAdapterApplyRealtime(m);
                        queueRoomWrite(m, false);
                        if ("read".equals(m.status)) {
                            scheduleStatusListenerDetach(messageId);
                        } else {
                            // Status moved away from 'read' (shouldn't
                            // normally happen — read is terminal — but if a
                            // detach was queued from a stale event, cancel it).
                            cancelScheduledDetach(messageId);
                        }
                    });
                });
            }
            @Override public void onCancelled(DatabaseError error) {
                detachPendingStatusListenerImmediate(messageId);
            }
        };
        pendingStatusListeners.put(messageId, listener);
        ref.addValueEventListener(listener);
    }

    /** ULTRA-OPT: debounced detach — see STATUS_DETACH_DEBOUNCE_MS doc. */
    private void scheduleStatusListenerDetach(String messageId) {
        cancelScheduledDetach(messageId);
        Runnable r = () -> {
            pendingDetachRunnables.remove(messageId);
            detachPendingStatusListenerImmediate(messageId);
        };
        pendingDetachRunnables.put(messageId, r);
        statusDetachHandler.postDelayed(r, STATUS_DETACH_DEBOUNCE_MS);
    }

    private void cancelScheduledDetach(String messageId) {
        Runnable r = pendingDetachRunnables.remove(messageId);
        if (r != null) statusDetachHandler.removeCallbacks(r);
    }

    /** Immediate removal — used for cancel/removed/null cases and by the debounce runnable itself. */
    private void detachPendingStatusListenerImmediate(String messageId) {
        cancelScheduledDetach(messageId);
        ValueEventListener listener = pendingStatusListeners.remove(messageId);
        if (listener != null && messagesRef != null) {
            messagesRef.child(messageId).removeEventListener(listener);
        }
        deferredStatusIds.remove(messageId);
        optimisticStatusFloor.remove(messageId);
    }

    // Kept as the external-facing name used by messageListener's onChildAdded/
    // onChildChanged/onChildRemoved above — routes through the debounce for
    // the 'read' case, immediate for deletion/cancellation.
    private void detachPendingStatusListener(String messageId) {
        detachPendingStatusListenerImmediate(messageId);
    }

    /**
     * E2EE: decrypts m.text in place if it's one of our ratchet envelopes.
     * Called right after a Message comes off the Firebase listener, before
     * it ever reaches Room or the adapter — so everything downstream
     * (bubble rendering, chat search, export, translation, etc.) only ever
     * sees plaintext, exactly like it did before encryption existed.
     *
     * GAP FIX (#6): the actual decrypt rule (own-echo vs. real decrypt) used
     * to be duplicated here and in ChatRepository#decryptIfNeeded — now both
     * delegate to the single canonical {@link com.callx.app.sync.MessageDecryptor}.
     * This method keeps only the one piece that's genuinely specific to this
     * Activity: surfacing a security-alert bubble immediately since the chat
     * is visibly open right now (background paths just leave the alert
     * pending for the next time the chat opens).
     */
    private void decryptIncomingIfNeeded(Message m) {
        com.callx.app.sync.MessageDecryptor.decryptIfNeeded(this, m, currentUid);

        // E2EE: if that decrypt just detected a genuine identity-key change
        // (see E2EEncryptionManager#persistSecurityAlert), surface it as a
        // system bubble immediately instead of waiting for the next
        // onResume — the chat is visibly open right now.
        if (messageSender != null) {
            messageSender.insertSecurityEventIfPending(partnerUid, partnerName);
        }
    }

    private void saveToRoom(Message m, boolean isUpdate) {
        queueRoomWrite(m);
    }

    private static final java.util.Map<String, Integer> STUCK_RETRY_FAILS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * WHATSAPP-LEVEL SELF-HEAL: called once the session with {@code senderUid}
     * heals (see sessionHealedListener above). Old messages from that sender
     * already saved to Room with {@code DECRYPT_FAILED_MARKER} can never be
     * re-decrypted from the marker text alone — the original ciphertext is
     * gone from local storage — so this re-fetches each stuck message's raw
     * envelope from Firebase, retries the (now-healthy) ratchet decrypt via
     * the same canonical path as everything else ({@link
     * com.callx.app.utils.E2EEncryptionManager#decrypt}), and silently
     * updates Room on success. Room's PagingSource auto-invalidates, so the
     * open chat updates itself with no extra UI code needed.
     */
    private void redecryptStuckMessagesFrom(String senderUid) {
        if (db == null || senderUid == null || chatId == null) return;
        safeIoExecute(() -> {
            java.util.List<String> stuck;
            try {
                stuck = db.messageDao().getRecentStuckMessageIdsFrom(
                        chatId, senderUid, com.callx.app.utils.E2EEncryptionManager.DECRYPT_FAILED_MARKER);
            } catch (Exception e) {
                android.util.Log.w(TAG, "redecryptStuckMessagesFrom: query failed", e);
                return;
            }
            if (stuck.isEmpty()) return;

            for (String staleId : stuck) {
                final String messageId = staleId;
                if (messageId == null) continue;
                Integer fails = STUCK_RETRY_FAILS.get(messageId);
                if (fails != null && fails >= 2) continue;   // failed twice already this run
                FirebaseUtils.getMessagesRef(chatId).child(messageId)
                        .addListenerForSingleValueEvent(new ValueEventListener() {
                            @Override public void onDataChange(DataSnapshot snap) {
                                Message raw = snap.getValue(Message.class);
                                if (raw == null || raw.text == null) return;
                                if (!com.callx.app.utils.E2EEncryptionManager.isEncrypted(raw.text)) return;

                                // decrypt off the main thread, in order, on this partner's decrypt queue
                                com.callx.app.utils.E2eeDecryptExecutor.execute(senderUid, () -> {
                                    String plaintext = com.callx.app.utils.E2EEncryptionManager.getInstance(getApplicationContext())
                                            .decrypt(raw.text, senderUid, messageId);
                                    if (plaintext == null
                                            || com.callx.app.utils.E2EEncryptionManager.DECRYPT_FAILED_MARKER.equals(plaintext)) {
                                        STUCK_RETRY_FAILS.merge(messageId, 1, Integer::sum);
                                        return; // still undecryptable: leave the marker
                                    }
                                    safeIoExecute(() -> {
                                        try {
                                            db.messageDao().updateTextSilently(messageId, plaintext);
                                        } catch (Exception e) {
                                            android.util.Log.w(TAG, "redecryptStuckMessagesFrom: Room update failed", e);
                                        }
                                    });
                                });
                            }
                            @Override public void onCancelled(DatabaseError error) {}
                        });
            }
        });
    }

    /**
     * PERF FIX: buffers a Firebase add/change event instead of writing it to
     * Room straight away. Everything queued within WRITE_FLUSH_DEBOUNCE_MS
     * gets applied in a single Room transaction — see scheduleWriteFlush()
     * and MessageDao#applyBufferedChanges() for the full explanation.
     */
    private void queueRoomWrite(Message m) {
        queueRoomWrite(m, true);
    }

    private void queueRoomWrite(Message m, boolean structuralRefresh) {
        if (m == null || m.id == null) return;
        pendingUpserts.put(m.id, m);
        pendingRemovals.remove(m.id); // a fresh upsert always wins over a stale pending removal
        pendingStructuralPagingRefresh |= structuralRefresh;
        scheduleWriteFlush();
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

    private void pagingAdapterApplyRealtime(Message m) {
        if (pagingAdapter != null) pagingAdapter.applyRealtimeUpdate(m);
    }

    @Override
    public void queueMarkRead(String messageId) {
        if (messageId == null) return;
        pendingReadIds.add(messageId);
        scheduleWriteFlush();
    }

    /** v1419: uptime of the last Room flush — an event after an idle gap is flushed at once (leading edge). */
    private long lastRoomFlushUptimeMs = 0L;
    private static final long WRITE_FLUSH_IDLE_GAP_MS = 150L;

    private void scheduleWriteFlush() {
        if (writeFlushScheduled) return;
        writeFlushScheduled = true;
        // v1419: a single incoming message after a quiet period no longer waits the 30 ms debounce; only bursts
        // (and the chat-open backlog, which is not "rendered" yet) are still batched into one transaction.
        final boolean idle = initialScrollDone && firstPageRendered
                && android.os.SystemClock.uptimeMillis() - lastRoomFlushUptimeMs >= WRITE_FLUSH_IDLE_GAP_MS;
        writeFlushHandler.postDelayed(writeFlushRunnable, idle ? 0L : WRITE_FLUSH_DEBOUNCE_MS);
    }

    /**
     * v977 DELETE FOR ME: drop the bubble's warm-cache slot, block any later Firebase-replay upsert of the same id
     * (LastMessagesCache.markHidden), refresh the disk snapshot (a stale snapshot would repaint the message in the
     * next cold open's warm frame, then Room would make it vanish) and write ONE Room UPDATE (hideForMeAll).
     */
    private void hideMessagesForMe(@Nullable final java.util.List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        if (mediaController != null) mediaController.discardUploads(ids);
        LastMessagesCache.getInstance().markHidden(chatId, ids);
        persistWarmCacheAfterDelete();
        safeIoExecute(() -> db.messageDao().hideForMeAll(ids));
        com.callx.app.chatlist.ListActivity.clearReaction(currentUid, partnerUid, ids, false);
    }

    /** Re-snapshots the warm list to disk after a delete changed it (coalesced/async inside saveAsync). */
    private void persistWarmCacheAfterDelete() {
        LastMessagesDiskCache.saveAsync(this, currentUid, chatId, LastMessagesCache.getInstance().get(chatId));
    }

    /** Applies every buffered Firebase event since the last flush in ONE Room transaction. */
    private void flushPendingRoomWrites() {
        flushPendingRoomWrites(null);
    }

    /**
     * Applies the current Firebase batch in one Room transaction. The optional
     * callback is used only during first-open startup so the initial Pager is
     * attached after that batch commits, rather than rendering an old snapshot
     * and immediately refreshing it.
     */
    private void flushPendingRoomWrites(@Nullable Runnable afterCommit) {
        writeFlushScheduled = false;
        lastRoomFlushUptimeMs = android.os.SystemClock.uptimeMillis();
        if (pendingUpserts.isEmpty() && pendingRemovals.isEmpty() && pendingReadIds.isEmpty()) {
            if (afterCommit != null) afterCommit.run();
            return;
        }

        java.util.List<Message> upsertsSnapshot = new java.util.ArrayList<>(pendingUpserts.values());
        java.util.List<String> removalsSnapshot = new java.util.ArrayList<>(pendingRemovals);
        java.util.List<String> readSnapshot = new java.util.ArrayList<>(pendingReadIds);
        pendingUpserts.clear();
        pendingRemovals.clear();
        pendingReadIds.clear();

        if (db == null) {
            if (afterCommit != null) afterCommit.run();
            return;
        }
        // PERF FIX: keep LastMessagesCache in sync with every Firebase-driven
        // Room write — new messages, edits/status changes, and removals all
        // flow through here (see queueRoomWrite/onChildRemoved above), so
        // hooking the cache update here covers every case in one place:
        // next time this chat is reopened, the warm-render fast path in
        // onCreate() will have accurate, current data.
        for (Message m : upsertsSnapshot) LastMessagesCache.getInstance().upsert(chatId, m);
        for (String removedId : removalsSnapshot) LastMessagesCache.getInstance().removeMessage(chatId, removedId);
        LastMessagesDiskCache.saveAsync(
                this, currentUid, chatId, LastMessagesCache.getInstance().get(chatId));

        // Keep the current source alive until the transaction has committed.
        // The refresh is coalesced after the write, so the list never observes
        // a half-written message and never performs two refreshes for one send.
        boolean willRefresh = pendingStructuralPagingRefresh && severPagingIfAtBottom();
        pendingStructuralPagingRefresh = false;
        // v1419: a small batch of new messages while the reader sits at the bottom refreshes paging at once
        // (like our own send already does) instead of waiting another PAGING_REFRESH_DEBOUNCE_MS (50 ms).
        final boolean fastRefresh = willRefresh && isUserAtBottom && !openWindowed && initialScrollDone
                && removalsSnapshot.isEmpty() && upsertsSnapshot.size() <= 3;

        safeIoExecute(() -> {
            java.util.List<MessageEntity> entities = new java.util.ArrayList<>(upsertsSnapshot.size());
            for (Message m : upsertsSnapshot) entities.add(modelToEntity(m));
            db.messageDao().applyBufferedChanges(entities, removalsSnapshot, readSnapshot);
            for (Message m : upsertsSnapshot) {
                if (m != null && m.id != null && m.timestamp != null) {
                    CacheManager.getInstance(getApplicationContext())
                            .advanceSyncCursor(chatId, m.timestamp, m.id, m.seq);
                }
            }

            if (fastRefresh) fastNextPagingRefresh = true;
            if (willRefresh) reanchorPagingToBottom();
            if (afterCommit != null) runOnUiThread(afterCommit);
        });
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
    // WHATSAPP-STYLE SCROLL STATE MANAGEMENT
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Saves the current scroll position and the last-seen message timestamp
     * to SharedPreferences. Called from onPause() so it persists across
     * screen closes (back-press, home, other screen navigations).
     *
     * Saved data:
     *   "pos_<chatId>"    — first visible item index
     *   "off_<chatId>"    — pixel offset of that item's top edge
     *   "lastTs_<chatId>" — timestamp of the last message in the adapter
     *                        (used to detect new messages on re-open)
     */
    /** v1405: last value written to "lastTs_<chatId>" by this Activity (skip identical rewrites). */
    private long lastSavedSeenTs = Long.MIN_VALUE;
    private static final java.util.concurrent.atomic.AtomicBoolean LEGACY_SCROLL_KEYS_CLEANED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void saveScrollState() {
        if (binding == null || chatId == null || pagingAdapter == null) return;
        LinearLayoutManager llm = (LinearLayoutManager) binding.rvMessages.getLayoutManager();
        if (llm == null) return;
        // v1405: "pos_<chatId>" / "off_<chatId>" were written on every pause but never read anywhere (the open path
        // uses zero programmatic scrolls), and they tripled the size of the prefs file that apply() rewrites in full
        // and that is XML-parsed on every cold open. Only the last-seen timestamp is kept.
        if (llm.findFirstVisibleItemPosition() < 0) return;
        // Last message timestamp — used to detect messages that arrived
        // while we were away from this chat.
        long lastMsgTs = 0;
        int total = pagingAdapter.getItemCount();
        if (total > 0) {
            // LAST-SEEN, not last-existing: if the user leaves while scrolled up, messages
            // below the viewport were never seen and must stay "unread" on the next open.
            int seenPos = isUserAtBottom ? total - 1
                    : Math.min(total - 1, Math.max(0, llm.findLastVisibleItemPosition()));
            for (int i = seenPos; i >= 0; i--) {
                Message seen = pagingAdapter.peek(i);
                if (seen != null && seen.timestamp != null) { lastMsgTs = seen.timestamp; break; }
            }
        }
        // Nothing new seen since the last write / since open -> no disk write at all (the common "peek and leave").
        final long known = lastSavedSeenTs != Long.MIN_VALUE ? lastSavedSeenTs : unreadBoundaryTs;
        if (lastMsgTs != known) {
            lastSavedSeenTs = lastMsgTs;
            getSharedPreferences(SCROLL_PREFS, MODE_PRIVATE).edit()
                    .putLong("lastTs_" + chatId, lastMsgTs)
                    .apply();
        }
        cleanupLegacyScrollKeys();
    }

    /** One-time, background: drops the dead pos_/off_ keys so the prefs file shrinks (rewrite + cold parse get cheaper). */
    private void cleanupLegacyScrollKeys() {
        if (!LEGACY_SCROLL_KEYS_CLEANED.compareAndSet(false, true)) return;
        safeIoExecute(() -> {
            final android.content.SharedPreferences sp = getSharedPreferences(SCROLL_PREFS, MODE_PRIVATE);
            if (sp.getBoolean("__legacy_pos_off_cleaned", false)) return;
            final android.content.SharedPreferences.Editor e = sp.edit();
            for (String k : sp.getAll().keySet()) {
                if (k.startsWith("pos_") || k.startsWith("off_")) e.remove(k);
            }
            e.putBoolean("__legacy_pos_off_cleaned", true).apply();
        });
    }

    /**
     * Chat-open scroll behaviour: land on the latest (bottom) message with
     * ZERO programmatic scroll calls of any kind — no scrollToPosition(),
     * no scrollToPositionWithOffset(), no smoothScroll. We rely entirely on
     * LinearLayoutManager's stackFromEnd(true) (set in setupPagingRecyclerView),
     * which anchors its FIRST layout pass at the last adapter item natively —
     * the bottom message is simply where the view starts, not where it
     * "scrolls to". Calling scrollToPosition() here — even though it's a
     * non-animated jump — was occasionally visible as a one-frame snap when
     * a second insert (warm-cache → real Room data reconciliation, or a
     * Paging prefetch batch) landed between the layout pass and this post()
     * callback running, since "total-1" could already be stale by then.
     * Removing the call entirely eliminates that class of bug at the root:
     * there is no longer any code path on chat-open that can move the list.
     */
    private void restoreScrollOrGoToUnread() {
        if (pagingAdapter == null || binding == null) return;
        if (pagingAdapter.getItemCount() == 0) return;

        // No scroll call. stackFromEnd already placed the bottom message
        // in view on first layout. We only reset the indicator/state here.
        pendingNewMsgCount = 0;
        hideNewMessagesIndicator();
        isUserAtBottom = !openWindowed; // windowed open starts mid-history
        if (unreadPhaseDeadlineMs == 0L) {
            unreadPhaseDeadlineMs = android.os.SystemClock.uptimeMillis() + UNREAD_PHASE_MS;
        }
        applyUnreadAnchorIfNeeded();
    }

    // ─────────────────────────────────────────────────────────────────────
    // UNREAD DIVIDER + OPEN AT FIRST UNREAD
    // ─────────────────────────────────────────────────────────────────────

    /** Live unread counter the chat list passed in ("unreadHint"); -1 = unknown (notification / deep link). */
    private long unreadHintExtra() {
        final android.content.Intent in = getIntent();
        return in != null ? in.getLongExtra("unreadHint", -1L) : -1L;
    }

    /** v1406: the divider needs hint+1 rows in the first Paging window (unread rows + the last seen one); the 45-row
     *  default silently dropped the divider/anchor for bigger unread blocks. Only the null-key open REFRESH honours
     *  initialLoadSize (see MessageKeysetPagingSource), so later refreshes stay as small as before. */
    /** v1407: rows newer than the last-seen boundary, for opens without a hint. Main thread only. */
    private long openRowsAfterBoundary = 0L;
    private static final int UNREAD_INITIAL_LOAD_CAP = 400; // same span as the anchor scan
    /** v1408, EXPERIMENTAL, off until device-tested: open a big unread block with only the rows around the boundary. */
    private static final boolean OPEN_AT_BOUNDARY_WINDOW = false;
    private static final int OPEN_WINDOW_BEFORE = 15;
    private static final int OPEN_WINDOW_AFTER = 45;
    private static final int JUMP_WINDOW_AFTER = 30;
    private int openWindowAfterRows;
    private boolean scrollToEndPending;
    /** v1430: first moment a Paging refresh was held back because the list was being scrolled (0 = not deferring). */
    private long pagingRefreshDeferStartMs = 0L;
    private static final long PAGING_REFRESH_DEFER_POLL_MS = 48L;
    private static final long PAGING_REFRESH_MAX_DEFER_MS = 900L;
    private boolean openWindowed;
    private boolean openWindowPending;
    private int openWindowUnread;
    private int pagingInitialLoad() {
        // v1491: strip/anchor jump -> only the small window around the bubble (never the unread-sized 400-row load)
        if (openWindowPending && openWindowAfterRows == JUMP_WINDOW_AFTER) return OPEN_WINDOW_BEFORE + JUMP_WINDOW_AFTER;
        long hint = unreadHintExtra();
        if (hint < 0L) hint = openRowsAfterBoundary; // notification / deep link: counted from Room in onDbReady()
        if (hint <= 0L) return PAGING_INITIAL_LOAD;
        return (int) Math.min(UNREAD_INITIAL_LOAD_CAP, Math.max(PAGING_INITIAL_LOAD, hint + 20L));
    }

    /** Lazily loads (once, ideally off the main thread) the last-seen timestamp of this chat. */
    private long unreadBoundaryTs() {
        long v = unreadBoundaryTs;
        if (v >= 0L) return v; // hot path: volatile read, no lock
        // IO thread (warm-up) and the main-thread Paging map lambda can race here: one load only,
        // so unreadOpenMs / unreadBoundaryTs always come from the same read.
        synchronized (this) {
            v = unreadBoundaryTs;
            if (v >= 0L) return v;
            final long openMs = System.currentTimeMillis();
            // v1405: the chat list already knows the live unread counter ("unreadHint", -1 = unknown: notification /
            // deep link). Hint 0 => nothing can be unread => boundary 0 => Paging pass 2, the 3 s unread phase, the
            // anchor scans and insertedRowsAreUnread() are all dead from the first frame, and the prefs read is skipped.
            final boolean noUnread = unreadHintExtra() == 0L;
            v = (chatId == null || noUnread) ? 0L
                    : getSharedPreferences(SCROLL_PREFS, MODE_PRIVATE).getLong("lastTs_" + chatId, 0L);
            unreadOpenMs = openMs;
            unreadBoundaryTs = v; // published last (volatile) -> readers that see it also see unreadOpenMs
            return v;
        }
    }

    private static boolean isRealChatRow(@Nullable Message m) {
        // Same 7-type "not a real message" set as the adapter's grouping check -> memoized field read.
        return m != null && !MessagePagingAdapter.isNonGroupingRow(m);
    }

    /** First INCOMING real message strictly newer than T whose predecessor is not. */
    private static boolean isUnreadBoundary(long t, long maxTs, @Nullable String myUid,
                                            @Nullable Long beforeTs, @NonNull Message after) {
        return t > 0L && beforeTs != null && after.timestamp != null
                && after.timestamp > t && after.timestamp <= maxTs && beforeTs <= t
                && after.senderId != null && !after.senderId.equals(myUid)
                && isRealChatRow(after);
    }

    /** Single shared divider row (immutable): identical instance on every Paging generation / seed ->
     *  no allocation, DiffUtil identity fast path, memoized view type computed once. */
    private static final Message UNREAD_DIVIDER_ROW = buildUnreadDividerRow();

    private static Message buildUnreadDividerRow() {
        Message d = new Message();
        d.type = "unread_divider";
        d.messageId = "unread_divider"; // stable id -> DiffUtil never re-inserts it
        d.text = "";
        return d;
    }

    private static Message newUnreadDividerRow() {
        return UNREAD_DIVIDER_ROW;
    }

    private boolean unreadDividerPossible() {
        if (unreadDividerRetired) return false;
        return unreadDividerInserted || unreadPhaseDeadlineMs == 0L
                || android.os.SystemClock.uptimeMillis() < unreadPhaseDeadlineMs;
    }

    private boolean unreadPhaseOpen() {
        return !unreadAnchorApplied && !userTouchedList && unreadBoundaryTs > 0L
                && (unreadPhaseDeadlineMs == 0L
                    || android.os.SystemClock.uptimeMillis() < unreadPhaseDeadlineMs);
    }

    /**
     * Drops pass 2 for good once the open phase is over, the user is at the bottom and the divider is
     * NOT on screen (so its removal on the next refresh is invisible). Called only from the at-bottom
     * branch of the scroll listener; costs one boolean read per frame once retired / never inserted.
     */
    private long lastRetireCheckUptimeMs = 0L;
    private static final long RETIRE_CHECK_INTERVAL_MS = 200L;

    private void maybeRetireUnreadDivider(@NonNull RecyclerView rv) {
        if (unreadDividerRetired || !unreadDividerInserted || unreadPhaseOpen()) return;
        // v1405: this runs from the per-frame at-bottom scroll hook and walks up to 40 rows; the answer only changes
        // when the divider scrolls out of the window, so a ~200 ms cadence is indistinguishable and ~12x cheaper.
        final long nowMs = android.os.SystemClock.uptimeMillis();
        if (nowMs - lastRetireCheckUptimeMs < RETIRE_CHECK_INTERVAL_MS) return;
        lastRetireCheckUptimeMs = nowMs;
        final RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (!(lm instanceof LinearLayoutManager) || pagingAdapter == null) return;
        final LinearLayoutManager llm = (LinearLayoutManager) lm;
        final int first = llm.findFirstVisibleItemPosition();
        final int last = llm.findLastVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return;
        final int hi = Math.min(last, first + 40); // visible window only
        for (int i = first; i <= hi; i++) {
            if (pagingAdapter.peek(i) == UNREAD_DIVIDER_ROW) return; // still on screen -> keep
        }
        unreadDividerRetired = true;
    }

    /** True when any inserted row is an incoming real message newer than T (or the divider itself). */
    private boolean insertedRowsAreUnread(int from, int to) {
        final long t = unreadBoundaryTs;
        for (int i = from; i < to; i++) {
            Message m = pagingAdapter.peek(i);
            if (m == null) continue;
            if (m == UNREAD_DIVIDER_ROW) return true;
            if (m.timestamp != null && m.timestamp > t && m.timestamp <= unreadOpenMs && m.senderId != null
                    && !m.senderId.equals(currentUid) && isRealChatRow(m)) return true;
        }
        return false;
    }

    private boolean insertedRowsContainDivider(int from, int to) {
        for (int i = from; i < to; i++) {
            if (pagingAdapter.peek(i) == UNREAD_DIVIDER_ROW) return true;
        }
        return false;
    }

    private void postUnreadAnchor() {
        if (binding == null) return;
        if (unreadAnchorRunnable == null) unreadAnchorRunnable = this::applyUnreadAnchorIfNeeded;
        binding.rvMessages.removeCallbacks(unreadAnchorRunnable);
        binding.rvMessages.post(unreadAnchorRunnable);
    }

    /**
     * One-shot, open-time only: scroll so the "N unread messages" divider sits near the top
     * (WhatsApp/Telegram). Short unread blocks are clamped by stackFromEnd and look unchanged.
     * No-op when there is no unread, the divider is not in the loaded window, the user already
     * touched the list, or it was applied once. Also feeds the bottom-right chip with N.
     */
    private void applyUnreadAnchorIfNeeded() {
        if (binding == null || pagingAdapter == null || !unreadPhaseOpen()) return;
        final int total = pagingAdapter.getItemCount();
        // PERF: newest row not newer than the last-seen boundary -> nothing can be unread; skip the scan
        // (this runs on every insert of the open burst, also for chats with nothing unread).
        if (total > 0) {
            final Message tail = pagingAdapter.peek(total - 1);
            if (tail != null && tail.timestamp != null && tail.timestamp <= unreadBoundaryTs) return;
        }
        // PERF: ONE backward pass from the tail — counts incoming rows on the way and stops at
        // the divider, so the cost is O(unread block), not O(loaded window), and no 2nd scan.
        int divPos = -1;
        int n = 0;
        final int lo = Math.max(0, total - 400);
        for (int i = total - 1; i >= lo; i--) {
            Message m = pagingAdapter.peek(i);
            if (m == null) continue;
            if (m == UNREAD_DIVIDER_ROW) { divPos = i; break; }
            if (m.senderId != null && !m.senderId.equals(currentUid) && isRealChatRow(m)) n++;
        }
        if (divPos < 0) return; // boundary not loaded (yet) — phase stays open for the burst
        if (n == 0) return;
        if (openWindowed) n = openWindowUnread; // only part of the unread block is loaded
        unreadAnchorApplied = true;
        pagingAdapter.setUnreadDividerCount(n, divPos);
        RecyclerView.LayoutManager lm = binding.rvMessages.getLayoutManager();
        if (!(lm instanceof LinearLayoutManager)) return;
        ((LinearLayoutManager) lm).scrollToPositionWithOffset(divPos, dp(72));
        final int unread = n;
        binding.rvMessages.post(() -> {
            if (binding == null || pagingAdapter == null) return;
            LinearLayoutManager l = (LinearLayoutManager) binding.rvMessages.getLayoutManager();
            if (l == null) return;
            int count = pagingAdapter.getItemCount();
            if (l.findLastVisibleItemPosition() < count - 3) {
                isUserAtBottom = false;
                pendingNewMsgCount = unread;
                updateNewMessagesIndicator(unread); // bottom-right "↓ N new messages" chip
            }
        });
    }

    /**
     * WHATSAPP-STYLE SMOOTH REVEAL for a freshly-arrived tail message.
     *
     * FAST PATH: because calculateExtraLayoutSpace() (see setupPagingRecyclerView)
     * already pre-lays one full screen beyond the fold, the new row is almost
     * always already measured & positioned off-screen by the time this runs.
     * That means we can read its exact pixel position and hand RecyclerView's
     * own smoothScrollBy(dx, dy, interpolator, duration) overload the precise
     * distance — one continuous, physically accurate glide with a real
     * Material easing curve, instead of LinearSmoothScroller's frame-by-frame
     * "seek the target" approximation. Duration adapts slightly to distance
     * (a tall multi-line bubble vs. a short one-liner) but stays clamped to a
     * quick, buttery range.
     *
     * FALLBACK: on the rare chance the row isn't laid out yet (e.g. a large
     * batch landed beyond the pre-layout window), LinearSmoothScroller still
     * handles it correctly, just without the exact-pixel precision.
     */
    /** v1417: final safety net — after a reveal / padding change the newest row must end ABOVE the input stack. */
    private final Runnable tailSnapRunnable = this::snapTailClearOfInputStack;

    private void scheduleTailSnap(long delayMs) {
        if (binding == null) return;
        binding.rvMessages.removeCallbacks(tailSnapRunnable);
        binding.rvMessages.postDelayed(tailSnapRunnable, delayMs);
    }

    private void snapTailClearOfInputStack() {
        if (binding == null || isFinishing() || isDestroyed()) return;
        if (!isUserAtBottom || isUserTouchOnMessages || pagingAdapter == null) return;
        final RecyclerView rv = binding.rvMessages;
        if (rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
            rv.postDelayed(tailSnapRunnable, 60);
            return;
        }
        final RecyclerView.LayoutManager rawLm = rv.getLayoutManager();
        final int n = pagingAdapter.getItemCount();
        if (!(rawLm instanceof LinearLayoutManager) || n <= 0) return;
        final LinearLayoutManager lm = (LinearLayoutManager) rawLm;
        final android.view.View last = lm.findViewByPosition(n - 1);
        if (last == null) return;
        final int over = lm.getDecoratedBottom(last) - (rv.getHeight() - rv.getPaddingBottom());
        if (over > 0) rv.scrollBy(0, over);
    }

    /** v1417: cached voice-recording strip (was findViewById on the whole tree every keyboard-animation frame). */
    private android.view.View voiceStripView;

    private android.view.View voiceStrip() {
        if (voiceStripView == null && binding != null && binding.stubVoiceRecordingStrip != null
                && binding.stubVoiceRecordingStrip.getParent() == null) {
            voiceStripView = binding.getRoot().findViewById(R.id.ll_voice_recording_strip);
        }
        return voiceStripView;
    }

    private void smoothScrollToBottomWhatsAppStyle(int targetPosition) {
        if (binding == null || targetPosition < 0) return;
        RecyclerView rv = binding.rvMessages;
        RecyclerView.LayoutManager rawLm = rv.getLayoutManager();
        if (!(rawLm instanceof LinearLayoutManager)) return;
        LinearLayoutManager lm = (LinearLayoutManager) rawLm;

        android.view.View targetView = lm.findViewByPosition(targetPosition);
        if (targetView != null) {
            int viewportBottom = rv.getHeight() - rv.getPaddingBottom();
            int dy = targetView.getBottom() - viewportBottom;
            if (dy <= 0) return; // already fully visible — nothing to reveal
            int duration = (int) Math.max(WHATSAPP_REVEAL_MIN_DURATION_MS,
                    Math.min(WHATSAPP_REVEAL_MAX_DURATION_MS, dy * WHATSAPP_REVEAL_MS_PER_PIXEL));
            rv.smoothScrollBy(0, dy, WHATSAPP_REVEAL_INTERPOLATOR, duration);
            scheduleTailSnap(duration + 60);
            return;
        }
        scheduleTailSnap(WHATSAPP_REVEAL_MAX_DURATION_MS + 120);
        LinearSmoothScroller scroller = new LinearSmoothScroller(this) {
            @Override protected int getVerticalSnapPreference() {
                return LinearSmoothScroller.SNAP_TO_END;
            }
            @Override protected float calculateSpeedPerPixel(android.util.DisplayMetrics dm) {
                return 1.5f / dm.densityDpi;
            }
        };
        scroller.setTargetPosition(targetPosition);
        lm.startSmoothScroll(scroller);
    }

    /** True for a real incoming chat message that the user has not read yet. */
    private static boolean isUnreadIncomingMessageRow(@NonNull Message m) {
        if ("date_separator".equals(m.type)
                || "status_seen".equals(m.type)
                || "reel_seen".equals(m.type)) return false;
        return !"read".equals(m.status);
    }

    /** Shows or updates the "↓ N new messages" floating indicator chip. */
    private void updateNewMessagesIndicator(int count) {
        if (binding.tvNewMessagesIndicator == null) return;
        // POLISH #6: text comes from a plurals resource (translatable, correct plural
        // forms per language) instead of hard-coded English strings.
        // count is passed twice on purpose: 1st = quantity selector, 2nd = the %d value.
        // PERF #3: setText() always requests layout + re-records the text, so skip it when the
        // number shown would be identical. Count is capped at "99+" so the chip can never grow
        // wider than its fixed minWidth for big numbers (see layout: minWidth + gravity=center),
        // which means a 1 -> 2 -> 3 ... update never changes the chip's size = no re-measure of
        // the parent. The plural quantity still uses the REAL count (grammar), only the
        // displayed number is capped.
        int shownCount = Math.min(count, 100);
        if (shownCount != lastChipCount) {
            lastChipCount = shownCount;
            // PERF: formatted text is memoized per displayed count (1..99, 100 = "99+"), so a
            // burst of incoming messages does zero NumberFormat / plural-resource work after
            // the first time each number is shown. Activity-scoped => locale changes recreate it.
            String text = chipTextCache[shownCount];
            if (text == null) {
                String numText = count > 99 ? "99+"
                        : java.text.NumberFormat.getInstance().format(count); // locale digits
                text = getResources().getQuantityString(
                        R.plurals.chat_new_messages_indicator, shownCount, numText);
                chipTextCache[shownCount] = text;
            }
            binding.tvNewMessagesIndicator.setText(text);
        }
        // POLISH #1: fade+scale in (no-op if already shown, so a count change from 1 -> 2
        // only swaps the text and does not re-animate).
        MessageHighlightAnimator.showIndicator(binding.tvNewMessagesIndicator);
        // Also make the FAB visible so both appear together
        MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
    }

    /** Hides the "↓ N new messages" indicator (fade+scale out, never GONE). */
    private void hideNewMessagesIndicator() {
        if (binding.tvNewMessagesIndicator == null) return;
        MessageHighlightAnimator.hideIndicator(binding.tvNewMessagesIndicator);
        lastChipCount = -1; // next show must render fresh text
    }

    // ─────────────────────────────────────────────────────────────────────
    // ENTITY ↔ MODEL CONVERSION
    // ─────────────────────────────────────────────────────────────────────

    // ── Date separator helpers — used by insertSeparators() in the paging pipeline ──
    /**
     * PERF FIX: mirrors the date-separator logic from attachPagerWithKey()'s
     * insertSeparators() transform, but runs synchronously over an in-memory
     * List<Message> — used ONLY for the warm-cache seed path.
     *
     * Root cause of the residual "pop" after screen open: the warm-cache
     * path (LastMessagesCache → PagingData.from(cached)) submitted raw
     * messages with NO date-separator chips, while the real Paging3
     * pipeline a moment later DOES insert them. DiffUtil then saw the
     * separator rows as brand-new items and inserted them live into an
     * already-visible RecyclerView — bubbles visibly shifting to make room,
     * which read as a "pop" even though the actual messages hadn't changed.
     *
     * Building the cached seed with the exact same separators up front means
     * the cached submission and the real submission are structurally
     * identical, so DiffUtil finds no changes at all when real data lands —
     * no insert, no shift, no pop.
     */
    private static java.util.List<Message> withDateSeparators(java.util.List<Message> ascMessages,
                                                              long unreadBoundary, long unreadMaxTs,
                                                              @Nullable String myUid,
                                                              @Nullable int[] unreadCountOut) {
        PagingDateLabels.refresh();
        java.util.List<Message> out = new java.util.ArrayList<>(ascMessages.size() + 4);
        Message prev = null;
        long prevKey = Long.MIN_VALUE;
        boolean dividerAdded = false;
        int unreadCount = 0;
        for (Message m : ascMessages) {
            final long key = m.timestamp != null ? PagingDateLabels.dayKeyOf(m) : Long.MIN_VALUE;
            boolean differentDay = prev == null
                    || prev.timestamp == null
                    || m.timestamp == null
                    || prevKey != key;
            if (differentDay) {
                out.add(PagingDateLabels.separatorFor(
                        key != Long.MIN_VALUE ? key : PagingDateLabels.dayKey(0L),
                        m.timestamp != null ? m.timestamp : 0L,
                        prev != null ? prev.timestamp : null)); // same cached instance as live pipeline
            }
            if (!dividerAdded && prev != null
                    && isUnreadBoundary(unreadBoundary, unreadMaxTs, myUid, prev.timestamp, m)) {
                out.add(newUnreadDividerRow()); // same row the live pipeline inserts -> no diff pop
                dividerAdded = true;
            }
            out.add(m);
            if (dividerAdded && m.senderId != null && !m.senderId.equals(myUid) && isRealChatRow(m)) unreadCount++;
            prev = m;
            prevKey = key;
        }
        if (unreadCountOut != null && unreadCountOut.length > 0) unreadCountOut[0] = dividerAdded ? unreadCount : 0;
        return out;
    }

    /** Today / Yesterday / "d MMM[ yyyy]" — cached per day, no Calendar/SimpleDateFormat allocation. */
    private static String formatPagingDateLabel(long timestamp) {
        return PagingDateLabels.displayLabel(timestamp);
    }

    private static Message pagedModel(MessageEntity e) {
        final Object model = e.uiModel;
        return model != null ? (Message) model : entityToModel(e);
    }

    static Message entityToModel(MessageEntity e) {
        // PERF (item 3): skip the full field-copy + JSON re-parse + Canvas
        // precompute below entirely when this exact message hasn't actually
        // changed since it was last mapped — see MessageModelCache's class
        // doc for why this matters on every anchor-REFRESH, not just once.
        return com.callx.app.utils.MessageModelCache.getOrMap(e, ChatActivity::buildModelUncached);
    }

    private static Message buildModelUncached(MessageEntity e) {
        Message m = com.callx.app.utils.MessageEntityMapper.toModel(e);
        precomputeBindWork(m);
        return m;
    }

    /**
     * v1242: the off-main bind prep (text/caption/poll/reply layouts, waveform, media bind caches, day key) that
     * buildModelUncached always ran for Room-mapped messages. Extracted so ChatOpenPrefetch can run it for the
     * messages restored from the disk snapshot too - those never went through Room mapping, so their first bind
     * built every StaticLayout on the main thread. Must be called off the UI thread; idempotent (caches are keyed).
     */
    static void precomputeBindWork(@Nullable Message m) {
        // PERF: kick off background StaticLayout precompute here — this
        // method already runs on ioExecutor (see PagingDataTransforms.map
        // in attachPagerWithKey()), off the UI thread, before `m` ever
        // reaches the adapter/paging list. See the cache javadoc in
        // MessageBubbleCanvasView for the full safety reasoning. Cheap and
        // safe to call unconditionally — it no-ops for anything not a
        // plain, non-deleted text message.
        if (m != null && "text".equals(m.type)) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeTextLayoutIfPossible(m.text, Boolean.TRUE.equals(m.deleted), m.senderId);
        }
        // PERF: single-image/video captions and media-group captions are
        // plain text runs measured at the exact same maxTextWidth a text
        // bubble uses (see MessageBubbleCanvasView's isMedia/isMediaGroup
        // measure branches), so they share this same cache — no dedicated
        // caption cache needed.
        if (m != null && m.caption != null && !m.caption.isEmpty()
                && ("image".equals(m.type) || "video".equals(m.type) || "multi_media".equals(m.type))) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeTextLayoutIfPossible(m.caption, false, m.senderId);
        }
        if (m != null && "poll".equals(m.type) && m.pollOptions != null) {
            for (String opt : m.pollOptions) {
                com.callx.app.conversation.canvas.MessageBubbleCanvasView
                        .precomputePollOptionLayoutIfPossible(opt);
            }
        }
        // PERF: poll question, reel-share caption, and location address —
        // same background-precompute idea as pollOptions above, for the
        // three onMeasure() StaticLayout sites that still build
        // synchronously on every bind. See MessageBubbleCanvasView's cache
        // javadoc for the full reasoning.
        if (m != null && "poll".equals(m.type) && m.pollQuestion != null) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputePollQuestionLayoutIfPossible(m.pollQuestion);
        }
        if (m != null && "reel_share".equals(m.type) && m.reelShareCaption != null) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeReelCaptionLayoutIfPossible(m.reelShareCaption);
        }
        // v986: off-main reel-share prewarm (embedded thumb decode into the media pool + Glide
        // warm for URL thumb/avatar) so the first bind is a sync pool hit.
        if (m != null && ("reel_share".equals(m.type) || "reel_link".equals(m.type))) {
            MessagePagingAdapter.prewarmReelShare(m);
        }
        if (m != null && "location".equals(m.type) && m.locationAddress != null) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeLocationAddressLayoutIfPossible(m.locationAddress);
        }
        // PERF ADV: same idea, for the reply-preview strip (sender name +
        // quoted text) — one of the most common message shapes in the app.
        // See precomputeReplyLayoutIfPossible() javadoc for full reasoning.
        if (m != null && m.replyToText != null && !m.replyToText.isEmpty()) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeReplyLayoutIfPossible(
                            m.replyToSenderName,
                            m.replyToText,
                            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                                    .replyHasThumbSrc(m.replyToMediaUrl, m.replyToThumbBase64));   // v1411: same rule as the adapter
        }
        // PERF: off-thread waveform-mask precompute — mirrors the text
        // precompute above one layer further down (actual pixels, not a
        // StaticLayout). The mask is colorless (see
        // precomputeAudioWaveformBitmapsIfPossible()'s javadoc), so no
        // sent/received side needs to be worked out here at all.
        if (m != null && "audio".equals(m.type)) {
            if (com.callx.app.utils.AudioKind.isMusic(m.type, m.wave, m.fileName)) {
                // v1268: voice-note waveform mask is baked in MessagePagingAdapter.warmMediaBindCaches (called right below) - single source
                // v1266 (#8): song title measure + ellipsize warmed off-main
                com.callx.app.conversation.canvas.MessageBubbleCanvasView
                        .precomputeMusicTitleIfPossible(com.callx.app.utils.AudioKind.title(m.fileName));
            }
        }
        // PERF (v611): media bind work that used to run on the main thread at first bind
        // (disk-exists stat for received images, ThumbHash placeholder decode) now runs
        // here, off-main, together with the layout precompute above.
        MessagePagingAdapter.warmMediaBindCaches(m);
        // PERF: local day key memoized on the model off-main, so the separator pass is a field read.
        if (m != null && m.timestamp != null) PagingDateLabels.dayKeyOf(m);
    }

    private MessageEntity modelToEntity(Message m) {
        return com.callx.app.utils.MessageEntityMapper.fromModel(m, chatId);
    }

    // ─────────────────────────────────────────────────────────────────────
    // INPUT BAR
    // ─────────────────────────────────────────────────────────────────────

    // Tracks whether the attach/camera icons are currently expanded (shown),
    // so we don't restart the same animation redundantly on every keystroke.
    private Boolean inputIconsExpanded = null;
    private Boolean lastInputHasText = null;

    // Drives the capsule's own height with real spring physics whenever the
    // EditText grows/shrinks between 1-4 lines. Re-entrancy guard prevents
    // our own frame-by-frame LayoutParams writes from re-triggering themselves.

    // PERF: mic<->send swap + attach/camera collapse are what actually
    // drive the capsule's relayout (icon width changes -> ll_input_row
    // relayout -> capsule height spring). onTextChanged can fire faster
    // than the UI can usefully relayout during fast typing/paste, so we
    // coalesce bursts onto a single Choreographer-frame-aligned callback
    // (~16ms) instead of re-deriving hasText and re-triggering the icon
    // animations on every single character.
    private final android.os.Handler inputVisibilityDebounceHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable pendingInputVisibilityUpdate = null;
    private static final long INPUT_VISIBILITY_DEBOUNCE_MS = 16;

    // Smart link detection — compose-time preview card above input bar.
    private com.callx.app.chat.ui.ComposeLinkPreviewController composeLinkPreview;
    private View replyBarView;
    private ImageView replyBarThumbView;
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
        replyBarView = ChatLazyViewUtils.ensureInflated(
                root, R.id.stub_reply_bar, R.id.ll_reply_bar);
        if (replyBarView == null) return false;

        replyBarThumbView = root.findViewById(R.id.iv_reply_bar_thumb);
        replyBarNameView = root.findViewById(R.id.tv_reply_bar_name);
        replyBarTextView = root.findViewById(R.id.tv_reply_bar_text);
        ImageButton cancel = root.findViewById(R.id.btn_cancel_reply);
        if (cancel != null) cancel.setOnClickListener(v -> clearReply());

        // v819: WhatsApp — tapping the reply card above the input jumps to the original message.
        replyBarView.setOnClickListener(v -> jumpToReplyTarget());
        androidx.core.view.ViewCompat.replaceAccessibilityAction(replyBarView,
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                        .AccessibilityActionCompat.ACTION_CLICK,
                getString(R.string.chat_reply_bar_jump), null);

        int primary = com.callx.app.utils.ChatThemeManager.get(this).getPrimaryColor();
        com.callx.app.chat.ui.ReplyPreviewBinder.setAccent(
                root.findViewById(R.id.view_reply_accent), replyBarNameView, primary);
        return true;
    }

    private void jumpToReplyTarget() {
        Message target = replyingTo();
        if (target == null) return;
        String id = target.messageId != null ? target.messageId : target.id;
        if (id == null || id.isEmpty()) return;
        navigateToOriginalMsg(id, target.senderId);
    }

    private void ensureComposeLinkPreviewController() {
        if (composeLinkPreview != null || binding == null) return;
        View root = binding.getRoot();
        linkPreviewBarView = ChatLazyViewUtils.ensureInflated(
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

    private void setupInputBar() {
        setupInputCapsuleAnimations();

        if (binding.etMessage instanceof com.callx.app.chat.ui.GifAwareEditText) {
            // GifAwareEditText owns the one physical TextWatcher for this
            // field. Its frame-coalesced dispatcher combines auto-list,
            // auto-capitalization and this host's input-bar work.
            ((com.callx.app.chat.ui.GifAwareEditText) binding.etMessage)
                    .setTextChangeListener((s, st, before, count) ->
                            handleMessageTextChanged(s));
        } else {
            // Defensive fallback for older layouts that may still use a plain
            // EditText. New chat layouts take the single-dispatcher path.
            messageTextWatcher = new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
                @Override public void afterTextChanged(Editable s) {}
                @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                    handleMessageTextChanged(s);
                }
            };
            binding.etMessage.addTextChangedListener(messageTextWatcher);
        }

        binding.chatIconBar.setOnSendClickListener(this::sendTextMessage);
        android.os.Trace.beginSection("CallX:draftSeed");
        try {
            seedDraftFromMirror();   // v961: draft in the field before the first frame
        } finally {
            android.os.Trace.endSection();
        }
        mark("draft seeded from mirror");
        // v956: media picked in the attach sheet is staged above the input bar, sent with the typed caption.
        pendingMedia = new com.callx.app.chat.ui.PendingMediaController(
                binding.stubPendingMedia, binding.chatIconBar, binding.etMessage);
        if (mediaController != null) {
            mediaController.setPendingMediaController(pendingMedia);
            mediaController.prewarmAttachSheet();   // idle: pre-inflate sheet + warm recents cache/thumbs
            mediaController.prewarmRecordingBar();  // idle: first mic press no longer inflates the recording bar
        }
        // v1369: method refs (no per-open Runnable/lambda allocs); ChatIconBarView already fires the long-press haptic.
        binding.chatIconBar.setOnScheduleClickListener(this::scheduleCurrentInputText);
        binding.chatIconBar.setOnSendLongClickListener(this::scheduleCurrentInputText);
        binding.chatIconBar.setScheduleAvailable(true);
        binding.chatIconBar.setOnAttachClickListener(() -> mediaController.showAttachSheet());
        binding.chatIconBar.setOnAttachTouchDownListener(() -> { if (mediaController != null) mediaController.warmAttachSheetNow(); });
        binding.etMessage.setOnFocusChangeListener((v, hasFocus) -> { if (hasFocus && mediaController != null) { mediaController.warmAttachSheetSoon(); mediaController.warmRecordingBarNow(); } });
        binding.btnViewOnce.setOnClickListener(this::onViewOnceClick);   // v1371: method ref, no lambda alloc
        // ULTRA-OPT: icon bitmap now comes from IconTintCache (process-wide,
        // shared with ChatIconBarView) instead of XML android:src+tint —
        // 1st chat open of the app draws+caches it once, every chat open
        // after that (this screen and any other) reuses the same Bitmap,
        // zero Drawable mutate/tint/draw cost. setColorFilter below still
        // overrides to the idle/active state color exactly as before.
        binding.btnViewOnce.setImageBitmap(
                com.callx.app.chat.ui.IconTintCache.get(this,
                        com.callx.app.chat.R.drawable.ic_view_once,
                        com.callx.app.chat.R.color.chat_input_text,
                        dp(22)));
        // v960: setViewOnceMode(false) at open was redundant (isViewOnceModeOn defaults to false, no colour
        // filter is set, hint comes from XML) — skipped; later toggles still call it.
        // v834/v1371: pre-draw the OPPOSITE day/night icon bitmaps once per process. The idle handler + IO task
        // are only registered when the warm-up has NOT already run (every later chat open registers nothing).
        // The old per-open ripple attach (TypedValue + resolveAttribute + RippleDrawable inflate) is gone:
        // ViewOnceIconView dims on press instead.
        if (!com.callx.app.chat.ui.ChatNightModeRefresher.isWarmed()) {
            final android.content.Context appCtx = getApplicationContext();
            final com.callx.app.chat.ui.ChatIconBarView iconBar = binding.chatIconBar;
            final int viewOnceSize = dp(22);
            android.os.Looper.myQueue().addIdleHandler(() -> {
                safeIoExecute(() -> com.callx.app.chat.ui.ChatNightModeRefresher
                        .prewarmOppositeTheme(appCtx, iconBar, viewOnceSize));
                return false;
            });
        }
        binding.chatIconBar.setOnCameraClickListener(() -> mediaController.launchCamera());
        // Circular video message: swipe up on the camera icon -> instant in-chat recorder overlay.
        binding.chatIconBar.setOnCameraSwipeUpListener(() -> videoNoteController.startFromSwipe());
        binding.chatIconBar.setOnCameraTouchDownListener(videoNoteController::warmNow);   // v1400: built on camera touch, not on every open

        if (binding.etMessage instanceof GifAwareEditText) {
            ((GifAwareEditText) binding.etMessage).setGifReceivedListener(contentInfo -> {
                contentInfo.requestPermission();
                mediaController.sendGifMessage(contentInfo.getContentUri(), contentInfo);
            });
            ((GifAwareEditText) binding.etMessage).setPasteAsFileListener((pastedText, insertAsText) -> {
                // NOTE: showReusableConfirm's "negative" slot is dismiss-only, so the
                // "Send as .txt file" action (which needs a callback) is mapped to the
                // neutral slot here, with plain "Cancel" as the negative/dismiss button.
                com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this, "large_paste",
                        com.callx.app.utils.AlertDialogStyler.DialogSize.DEFAULT,
                        "Large paste detected",
                        "You pasted " + pastedText.length() + " characters. Send as text or as a .txt file?",
                        "Send as Text", insertAsText::run,
                        "Send as .txt file", () -> sendPastedTextAsFile(pastedText),
                        "Cancel");
            });
        }
    }

    /** Char counter (shown when <= 200 chars are left). Shared by typing and the silent draft restore. */
    private void updateCharCount(CharSequence changedText) {
        int length = changedText != null ? changedText.length() : 0;
        int remaining = MAX_MESSAGE_LENGTH - length;
        if (binding.tvCharCount != null) {
            boolean shouldShowCount = remaining <= 200;
            boolean isCountVisible = binding.tvCharCount.getVisibility() == View.VISIBLE;
            if (isCountVisible != shouldShowCount) {
                binding.tvCharCount.setVisibility(
                        shouldShowCount ? View.VISIBLE : View.GONE);
            }
            if (shouldShowCount) {
                String countText = length + "/" + MAX_MESSAGE_LENGTH;
                if (!countText.equals(lastCharCountText)) {
                    binding.tvCharCount.setText(countText);
                    lastCharCountText = countText;
                }
                final int uiMode = getResources().getConfiguration().uiMode;
                if (uiMode != cachedCountUiMode) {
                    cachedCountUiMode = uiMode;
                    cachedCountErrorColor = ContextCompat.getColor(ChatActivity.this, R.color.error_red);
                    cachedCountMutedColor = ContextCompat.getColor(ChatActivity.this, R.color.chat_char_count);
                }
                int countColor = remaining < 0 ? cachedCountErrorColor : cachedCountMutedColor;
                if (lastCharCountColor == null || lastCharCountColor != countColor) {
                    binding.tvCharCount.setTextColor(countColor);
                    lastCharCountColor = countColor;
                }
            }
        }
    }

    /**
     * Handles the input bar from the GifAwareEditText's single,
     * frame-coalesced text dispatcher. Keeping all downstream work here means
     * a fast burst of edits performs one string copy and one UI/presence pass
     * per frame instead of one pass per TextWatcher callback.
     */
    private void handleMessageTextChanged(CharSequence changedText) {
        // v828: no per-keystroke String allocation unless a consumer needs one.
        final boolean hasText = changedText != null
                && android.text.TextUtils.getTrimmedLength(changedText) > 0;

        // Relayout-triggering icon work is still delayed by one short window,
        // but repeated same-state callbacks do not restart the send/mic swap.
        // v957: steady state (already applied == hasText) schedules NOTHING — no remove/post/Runnable
        // allocation per keystroke; only a real empty<->non-empty flip posts the debounced update.
        if (lastInputHasText != null && lastInputHasText == hasText) {
            if (pendingInputVisibilityUpdate != null) {   // flipped back before the debounce fired
                inputVisibilityDebounceHandler.removeCallbacks(pendingInputVisibilityUpdate);
                pendingInputVisibilityUpdate = null;
            }
        } else {
            if (pendingInputVisibilityUpdate != null) {
                inputVisibilityDebounceHandler.removeCallbacks(pendingInputVisibilityUpdate);
            }
            pendingInputVisibilityUpdate = () -> {
                if (lastInputHasText == null || lastInputHasText != hasText) {
                    lastInputHasText = hasText;
                    // Order matters: collapse/expand FIRST, so ChatIconBarView can fold the schedule
                    // slot's width change into the same layout pass as the attach/camera collapse.
                    animateAttachCameraIcons(!hasText);
                    animateSendMicSwap(hasText);
                }
                pendingInputVisibilityUpdate = null;
            };
            inputVisibilityDebounceHandler.postDelayed(
                    pendingInputVisibilityUpdate, INPUT_VISIBILITY_DEBOUNCE_MS);
        }

        updateCharCount(changedText);

        // PERF: no EditText.setError() popup (extra window + layout); the red char counter above shows the limit.

        // ChatPresenceController also guards at the Firebase boundary. This
        // call stays on every frame so the 2-second idle timeout moves with
        // typing, while only first-true and empty-state transitions write.
        if (hasText) {
            // PERF: only call into the presence controller on the false->true flip, not on every frame.
            if (presenceController != null && !presenceController.isOurTypingActive()) {
                presenceController.setOurTypingStatus(true);
            }
            // v957: re-arm the 2s idle timer at most every 400ms (was: remove+post on EVERY frame of typing);
            // the stop still fires 1.6-2.0s after the last keystroke.
            final long nowMs = android.os.SystemClock.uptimeMillis();
            if (nowMs - lastTypingRearmMs >= 400L) {
                lastTypingRearmMs = nowMs;
                typingHandler.removeCallbacks(stopTypingRunnable);
                typingHandler.postDelayed(stopTypingRunnable, 2000);
            }
        } else {
            lastTypingRearmMs = 0L;
            typingHandler.removeCallbacks(stopTypingRunnable);
            if (presenceController != null) presenceController.setOurTypingStatus(false);
        }
        // PERF: one scan of the field per frame; the result is handed to the controller below.
        // Composer field: incremental scan of only the edited window (long drafts stay O(edit) per frame).
        final int urlSignal = urlSignalIndexOf(changedText);
        final boolean linkPossible = urlSignal >= 0;
        // v958: both consumers take the live CharSequence — no per-frame String copy of the whole field
        // (the link preview copies only once the text looks URL-ish; live typing only when a write is due).
        if (liveTypingController != null) liveTypingController.onOurTextChanged(changedText);
        scheduleDraftSave();
        if (composeLinkPreview == null && linkPossible) ensureComposeLinkPreviewController();
        if (composeLinkPreview != null) composeLinkPreview.onTextChanged(changedText, urlSignal);
    }

    private void refreshLinkPreviewForField() {
        if (binding == null || isFinishing() || isDestroyed()) return;
        final CharSequence t = binding.etMessage.getText();
        final int urlSignal = urlSignalIndexOf(t);
        if (urlSignal < 0) return;
        ensureComposeLinkPreviewController();
        if (composeLinkPreview != null) composeLinkPreview.onTextChanged(t, urlSignal);
    }

    /** Earliest "http" in the composer text (-1 = none); incremental on the GifAwareEditText. */
    private int urlSignalIndexOf(CharSequence text) {
        if (text == null) return -1;
        if (binding.etMessage instanceof com.callx.app.chat.ui.GifAwareEditText && text == binding.etMessage.getText()) {
            return ((com.callx.app.chat.ui.GifAwareEditText) binding.etMessage).urlSignalIndex();
        }
        return com.callx.app.chat.ui.ComposeLinkPreviewController.indexOfUrlSignal(text, 0, text.length());
    }

    /**
     * Writes a large pasted string out to a temp .txt file and sends it
     * through the same attachment pipeline a picked document uses — the
     * "Send as .txt file" choice from the paste-detection prompt above.
     */
    private void sendPastedTextAsFile(String text) {
        try {
            java.io.File dir = new java.io.File(getCacheDir(), "pasted_text");
            if (!dir.exists()) dir.mkdirs();
            String fileName = "Pasted text " + new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH-mm-ss", java.util.Locale.getDefault()).format(new java.util.Date()) + ".txt";
            java.io.File file = new java.io.File(dir, fileName);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(file)) {
                fos.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            Uri uri = androidx.core.content.FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", file);
            mediaController.uploadAndSend(uri, "file", "raw", fileName);
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't send as file", Toast.LENGTH_SHORT).show();
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // INPUT CAPSULE ANIMATIONS — smooth multi-line grow + Telegram/Instagram
    // style icon fade-out as the user types.
    // ─────────────────────────────────────────────────────────────────────

    private float dpToPxInput(float dp) {
        return dp * getResources().getDisplayMetrics().density;
    }

    /**
     * Makes the capsule smoothly animate its own height whenever the
     * EditText grows/shrinks between 1 and 4 lines, instead of the height
     * snapping instantly on every layout pass.
     *
     * PERF FIX: the previous version drove this with LayoutParams.height on
     * every spring frame, i.e. a setLayoutParams() -> requestLayout() call
     * ~60x/sec. requestLayout() forces a full measure+layout traversal of
     * the whole window (every ViewGroup.onLayout() in the tree runs again,
     * including rv_messages), which is real jank while messages are on
     * screen. Real height/position never needs to be touched frame-by-frame
     * here: Android already lays the capsule out at its true final size in
     * a single pass (that's what fires this listener). All the animation
     * has to do is *reveal* that already-correct layout gradually.
     *
     * So instead we let the real layout stand untouched, and only clip the
     * capsule's drawn region from the old height up to the new height via
     * View.setClipBounds(). clipBounds only invalidates + redraws that one
     * view (RenderNode property, GPU-composited) -- it never calls
     * requestLayout, so rv_messages and everything else is untouched during
     * the whole animation.
     */
    private void setupInputCapsuleAnimations() {
        // v958: shared allocation-free implementation (same one GroupChatActivity uses).
        com.callx.app.chat.ui.CapsuleRevealAnimator.attach(binding.cvInputCapsule);
    }



    /**
     * Crossfades the mic <-> send buttons instead of an instant GONE/VISIBLE
     * jump-cut.
     */
    private void animateSendMicSwap(boolean hasText) {
        binding.chatIconBar.setHasText(hasText);
    }

    /**
     * Telegram/Instagram-style: attach + camera icons shrink & fade away as
     * soon as text is typed, freeing up room for the multi-line input, and
     * smoothly grow back in when the text is cleared.
     *
     * PERF (icon-bar merge pass): this used to drive two separate
     * ImageButtons via animateIconTo(), which called setLayoutParams() on
     * every animation frame for each of them -- see ChatIconBarView's class
     * doc for the full rationale. Now it's a single call into the combined
     * view, which only touches layout once per cycle.
     */
    private void animateAttachCameraIcons(boolean expand) {
        if (inputIconsExpanded != null && inputIconsExpanded == expand) return;
        inputIconsExpanded = expand;
        binding.chatIconBar.setIconsExpanded(expand);
    }

    // ─────────────────────────────────────────────────────────────────────
    // TYPING TIMEOUT CALLBACK
    // ─────────────────────────────────────────────────────────────────────

    private void onStopTypingTimeout() {
        if (presenceController != null) presenceController.setOurTypingStatus(false);
    }

    // ─────────────────────────────────────────────────────────────────────
    // SEND TEXT MESSAGE
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Feature 2 — Expiry timer picker.
     *
     * Options:
     *  • "Expire with View Once" (-1) — delete on open only, no timer (classic view-once)
     *  • "1 hour / 6 hours / 24 hours / 3 days / 7 days" — delete on open OR when timer runs out,
     *    whichever comes first.
     *
     * selectedViewOnceExpiryMs == -1  → no timer, delete only on receiver open
     * selectedViewOnceExpiryMs >  0   → timer set; also delete on open if receiver opens before timer
     */
    // v1371: constant tables hoisted out of the click path (were re-allocated on every tap).
    private static final String[] VIEW_ONCE_OPTIONS = {
        "Expire with View Once",   // delete on open, no timer
        "1 hour", "6 hours", "24 hours", "3 days", "7 days"
    };
    // -1 = "expire on view" (no timer). >0 = timer duration in ms.
    private static final long[] VIEW_ONCE_DURATIONS =
            {-1L, 3_600_000L, 21_600_000L, 86_400_000L, 259_200_000L, 604_800_000L};
    /** v1371: parsed once (was Color.parseColor on every toggle). */
    private static final int VIEW_ONCE_ACTIVE_COLOR = 0xFF6200EE;

    private void onViewOnceClick(android.view.View v) { showViewOnceExpiryPicker(); }

    private void showViewOnceExpiryPicker() {
        final String[] options = VIEW_ONCE_OPTIONS;
        final long[] durations = VIEW_ONCE_DURATIONS;

        com.callx.app.utils.AlertDialogStyler.showRounded(
            new android.app.AlertDialog.Builder(this)
                .setTitle("View Once — Expiry")
                .setItems(options, (d, which) -> {
                    selectedViewOnceExpiryMs = durations[which];
                    setViewOnceMode(true);
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    if (isViewOnceModeOn) {
                        setViewOnceMode(false);
                        selectedViewOnceExpiryMs = 0L;
                    }
                })
                .create());
    }

    /**
     * Toggles "View Once" send mode. Auto-resets to off after one send.
     */
    private void setViewOnceMode(boolean on) {
        isViewOnceModeOn = on;
        if (binding == null || binding.btnViewOnce == null) return;
        // FIX (light mode contrast): idle state used to force a hardcoded
        // mid-grey (#FF8A8A8A) via setColorFilter, which sat at noticeably
        // lower contrast than the right-side icon-bar icons (attach/camera/
        // mic), which use the theme-aware chat_input_text tint baked into
        // the IconTintCache bitmap with no extra filter. Clearing the
        // filter for the idle state lets the same themed base bitmap show
        // through — matches the other icons in both light and dark mode.
        // FIX (crash): the old ternary here — setColorFilter(on ? Color.parseColor(...) : null) —
        // mixes an int branch with a null branch. Per JLS 15.25 that ternary's static type
        // becomes boxed Integer (not int), so javac resolves the int-overload of
        // setColorFilter() via unboxing; when `on` is false the ternary evaluates to null,
        // and unboxing null (Integer.intValue()) threw NPE on every ChatActivity open
        // (setupInputBar -> setViewOnceMode(false) at onCreate). Split into explicit
        // if/else so no autoboxing/unboxing is involved.
        if (on) {
            binding.btnViewOnce.setColorFilter(VIEW_ONCE_ACTIVE_COLOR); // active tint
        } else {
            binding.btnViewOnce.clearColorFilter(); // idle: themed base color
        }
        binding.etMessage.setHint(on ? "View once message…" : getString(R.string.hint_message));
    }

    /**
     * Feature 2: Schedule a WorkManager job to expire the view-once message
     * after delayMs. The Worker checks that viewOnceState is still "sent"
     * before calling markExpiredByTimer(), so already-opened messages are safe.
     */
    private com.callx.app.chat.ui.PendingMediaController pendingMedia;

    private void sendTextMessage() {
        String text = binding.etMessage.getText() != null
                ? binding.etMessage.getText().toString().trim() : "";
        // v956: staged media (strip above the input bar) goes out now, the typed text is its caption.
        if (pendingMedia != null && pendingMedia.hasPending()) {
            if (text.length() > MAX_MESSAGE_LENGTH) {
                Toast.makeText(this, "Caption too long! Max " + MAX_MESSAGE_LENGTH + " characters allowed.", Toast.LENGTH_SHORT).show();
                return;
            }
            if (mentionController != null) mentionController.dismissSuggestions();
            binding.etMessage.setText("");
            if (presenceController != null) presenceController.clearOurTypingStatus();
            if (liveTypingController != null) liveTypingController.clearOurPreview();
            clearDraft();
            pendingMedia.sendIfPending(text, mediaController::dispatchMediaSend);
            return;
        }
        if (text.isEmpty()) return;
        if (text.length() > MAX_MESSAGE_LENGTH) {
            Toast.makeText(this, "Message too long! Max " + MAX_MESSAGE_LENGTH + " characters allowed.", Toast.LENGTH_SHORT).show();
            return;
        }

        // ── Large typed message: offer "Send as Text" or "Send as .txt file" ──
        // Mirrors the same prompt that fires on large pastes in GifAwareEditText,
        // so the UX is consistent whether content was typed or pasted.
        if (text.length() > LARGE_MSG_SEND_THRESHOLD) {
            final String captured = text;
            // NOTE: "Send as .txt file" needs a callback, so it's mapped to the
            // neutral slot (same convention as the paste-detection dialog above);
            // negative stays plain "Cancel" (dismiss-only).
            com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this, "large_typed_message",
                    com.callx.app.utils.AlertDialogStyler.DialogSize.DEFAULT,
                    "Large message",
                    "This message is " + text.length() + " characters long. How do you want to send it?",
                    "Send as Text", () -> doSendTextMessage(captured),
                    "Send as .txt file", () -> {
                        // Clear the compose field first, then hand off to the
                        // same pipeline used for pasted-text-as-file.
                        binding.etMessage.setText("");
                        sendPastedTextAsFile(captured);
                    },
                    "Cancel");
            return;
        }

        doSendTextMessage(text);
    }

    /**
     * Core send path for a plain-text message — clears the compose field,
     * builds the outgoing Message, and pushes it.  Extracted from
     * sendTextMessage() so both the normal (short-text) path and the
     * "Send as Text" choice in the large-message dialog share one
     * implementation.
     */
    private void doSendTextMessage(String text) {
        // Dismiss @mention suggestions before clearing the field
        if (mentionController != null) mentionController.dismissSuggestions();
        binding.etMessage.setText("");
        if (presenceController != null) presenceController.clearOurTypingStatus();
        if (liveTypingController != null) liveTypingController.clearOurPreview();
        clearDraft();
        Message m = buildOutgoing();
        m.type = "text";
        m.fontStyle = 0;
        m.text = text; // plaintext — used for our own bubble + local Room storage

        // E2EE: encrypt a WIRE-ONLY copy with the Double Ratchet session for
        // this partner. We deliberately do NOT overwrite m.text here — Room
        // and our own bubble must keep the plaintext (see buildOutgoing()
        // call chain: messageToEntity() captures m.text into the local DB
        // entity before any network round trip happens). Only
        // ChatMessageSender#firebasePushMessage swaps m.text -> m.e2eWireText
        // for the instant it actually writes to Firebase, then restores it.
        // If encryption fails (session not ready yet, partner never
        // published keys, etc.) e2eWireText stays null and the message goes
        // out as plaintext rather than being silently dropped.
        try {
            m.e2eWireText = com.callx.app.utils.E2EEncryptionManager.getInstance(this)
                    .encrypt(text, partnerUid);
        } catch (Exception e) {
            android.util.Log.w(TAG, "E2E: encrypt failed, sending plaintext for this message: " + e.getMessage());
        }

        // Chat-list "lastMessage" preview must never carry plaintext for an
        // encrypted conversation — ChatMessageSender#firebasePushMessage
        // writes `previewText` straight into /chats and /users nodes that
        // Firebase (and anyone with DB access) can read directly.
        String preview = (m.e2eWireText != null) ? "🔒 Message" : text;

        pushMessage(m, preview);

        // E2EE: ChatMessageSender.pushMessage() sets m.id synchronously
        // before this call returns. Cache the plaintext now, keyed by that
        // id — our own message WILL echo back down the Firebase listener
        // (chat resync, reconnect, reopening the chat later, etc.) as
        // ciphertext, and we restore this cached plaintext instead of
        // trying to decrypt it (see ChatActivity#decryptIncomingIfNeeded —
        // our own outgoing ciphertext can't be decrypted in reverse, only
        // the original sender-side plaintext we already know works).
        if (m.e2eWireText != null && m.id != null) {
            com.callx.app.utils.E2EEncryptionManager.getInstance(this)
                    .cacheOwnPlaintext(m.id, text);
        }

        clearReply();
        if (composeLinkPreview != null) composeLinkPreview.reset();
    }

    // ─────────────────────────────────────────────────────────────────────
    // MARK READ
    // ─────────────────────────────────────────────────────────────────────

    private void markMessagesReadOnOpen() {
        if (presenceController != null) presenceController.markMessagesRead();
    }

    // ─────────────────────────────────────────────────────────────────────
    // MESSAGE ACTIONS
    // ─────────────────────────────────────────────────────────────────────

    private void copyText(Message m) {
        if (m.text == null || m.text.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("message", m.text));
            Toast.makeText(this, "Message copied", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * "Translate" from the long-press action sheet. Target language is the
     * phone's current locale — translates the message into whatever
     * language the device UI is set to.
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
                    Toast.makeText(ChatActivity.this, "Translate failed: " + message, Toast.LENGTH_SHORT).show();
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
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("translation", translated));
                Toast.makeText(this, "Translation copied", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Close", null)
            .create();
        com.callx.app.utils.AlertDialogStyler.showRounded(dlg);
    }

    // ─────────────────────────────────────────────────────────────────────
    // VIEW ONCE — AlertDialog viewer (content shown inside dialog; deleted on close)
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Shows view-once content inside an AlertDialog.
     * When the user dismisses the dialog (any way: OK / back / outside tap),
     * the message is permanently deleted from Firebase AND local DB on both sides.
     *
     * Supports: text, image, video, audio, file.
     * FLAG_SECURE is set on the dialog's own window below (v1372: the activity-window toggle was removed).
     * v1372: image / first grouped image come from ViewOnceRamPrefetch (RAM only) when ready, so the
     * dialog paints on its first frame instead of waiting for a download that started on tap.
     */
    private void showViewOnceDialog(@NonNull com.callx.app.models.Message message) {
        if (isFinishing() || isDestroyed()) return;

        String msgType = message.type != null ? message.type : "text";
        String msgId   = message.messageId != null ? message.messageId : message.id;

        // Build dialog container
        android.widget.LinearLayout container = new android.widget.LinearLayout(this);
        container.setOrientation(android.widget.LinearLayout.VERTICAL);
        container.setPadding(dp(16), dp(11), dp(16), dp(5));   // v1372: was raw px (48,32,48,16) -> density-dependent
        container.setGravity(android.view.Gravity.CENTER);

        // ── Header icon + label ────────────────────────────────────────────
        android.widget.TextView tvHeader = new android.widget.TextView(this);
        tvHeader.setText("🔒  View Once");
        tvHeader.setTextSize(13f);
        tvHeader.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.dialog_text_secondary));
        tvHeader.setGravity(android.view.Gravity.CENTER);
        tvHeader.setPadding(0, 0, 0, dp(4));
        container.addView(tvHeader);

        // References for cleanup
        final android.widget.ImageView[] ivHolder  = {null};
        final android.media.MediaPlayer[] mpHolder = {null};
        // v1374: ExoPlayer (was VideoView/MediaPlayer): created + prepare()d right here, before show()
        final androidx.media3.exoplayer.ExoPlayer[] exoHolder = {null};
        // v1372: prefetched (RAM-only) bitmap owned by this dialog + the pager to detach before releasing it
        final com.callx.app.conversation.controllers.ViewOnceRamPrefetch.Entry[] preHolder = {null};
        final androidx.viewpager2.widget.ViewPager2[] pagerHolder = {null};
        final int voImgPx = com.callx.app.conversation.controllers.ViewOnceRamPrefetch.targetPx(this);
        // Guard: ensure cleanup+delete runs exactly once
        final boolean[] dismissed = {false};

        switch (msgType) {

            case "image": {
                android.widget.ImageView iv = new android.widget.ImageView(this);
                iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                final int imgSize = voImgPx;
                android.widget.LinearLayout.LayoutParams lpImg =
                        new android.widget.LinearLayout.LayoutParams(imgSize, imgSize);
                lpImg.gravity = android.view.Gravity.CENTER;
                iv.setLayoutParams(lpImg);
                ivHolder[0] = iv;
                container.addView(iv);
                // v1372: use the RAM prefetch when it is ready (instant first frame); else load as before,
                // decoded at the dialog size (was a fixed 720x720).
                // v1374: claim() also hands over a prefetch that is STILL LOADING -> join it (no 2nd download).
                final com.callx.app.conversation.controllers.ViewOnceRamPrefetch.Entry pre =
                        msgId != null ? com.callx.app.conversation.controllers.ViewOnceRamPrefetch.claim(msgId, 0) : null;
                if (pre != null) {
                    preHolder[0] = pre;
                    pre.setListener(new com.callx.app.conversation.controllers.ViewOnceRamPrefetch.Entry.Listener() {
                        @Override public void onReady(@androidx.annotation.NonNull android.graphics.Bitmap b) {
                            if (!dismissed[0]) iv.setImageBitmap(b);
                        }
                        @Override public void onFailed() {
                            if (dismissed[0] || message.mediaUrl == null || isDestroyed()) return;
                            com.bumptech.glide.Glide.with(ChatActivity.this)
                                    .load(message.mediaUrl)
                                    .skipMemoryCache(true)
                                    .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                                    .override(imgSize, imgSize)
                                    .into(iv);
                        }
                    });
                } else if (message.mediaUrl != null) {
                    com.bumptech.glide.Glide.with(this)
                            .load(message.mediaUrl)
                            .skipMemoryCache(true)
                            .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                            .override(imgSize, imgSize)
                            .into(iv);
                }
                break;
            }

            case "video": {
                // v1374: ExoPlayer on a SurfaceView, size from the real video aspect ratio.
                final int vidMaxW = (int) (getResources().getDisplayMetrics().widthPixels * 0.75f);
                final int vidMaxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.55f);
                android.view.SurfaceView sv = new android.view.SurfaceView(this);
                android.widget.LinearLayout.LayoutParams lpVid =
                        new android.widget.LinearLayout.LayoutParams(vidMaxW, (int) (vidMaxW * 9f / 16f));
                lpVid.gravity = android.view.Gravity.CENTER;
                sv.setLayoutParams(lpVid);
                container.addView(sv);
                if (message.mediaUrl != null) {
                    // Start after ~0.7s of buffered video instead of the 2.5s default. Nothing is
                    // downloaded before the tap, so view-once privacy is unchanged.
                    final androidx.media3.exoplayer.ExoPlayer player =
                            new androidx.media3.exoplayer.ExoPlayer.Builder(this)
                                    .setLoadControl(new androidx.media3.exoplayer.DefaultLoadControl.Builder()
                                            .setBufferDurationsMs(
                                                    15_000,  // min buffer
                                                    50_000,  // max buffer
                                                    700,     // needed to start playback
                                                    1_500)   // needed to resume after a stall
                                            .build())
                                    .build();
                    exoHolder[0] = player;
                    player.addListener(new androidx.media3.common.Player.Listener() {
                        @Override public void onVideoSizeChanged(@androidx.annotation.NonNull androidx.media3.common.VideoSize vs) {
                            if (vs.width <= 0 || vs.height <= 0) return;
                            final float ratio = (vs.width * vs.pixelWidthHeightRatio) / vs.height;
                            int w = vidMaxW;
                            int h = Math.round(w / ratio);
                            if (h > vidMaxH) { h = vidMaxH; w = Math.round(h * ratio); }
                            final android.view.ViewGroup.LayoutParams lp = sv.getLayoutParams();
                            if (lp.width != w || lp.height != h) {
                                lp.width = w; lp.height = h;
                                sv.setLayoutParams(lp);
                            }
                        }
                    });
                    player.setVideoSurfaceView(sv);
                    player.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.parse(message.mediaUrl)));
                    player.setPlayWhenReady(true);
                    player.prepare();   // starts buffering now, in parallel with dialog build/show
                }
                break;
            }

            case "audio": {
                // Play/stop button + duration label
                android.widget.LinearLayout row = new android.widget.LinearLayout(this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding(0, 8, 0, 8);

                android.widget.ImageButton btnPlay = new android.widget.ImageButton(this);
                btnPlay.setImageResource(android.R.drawable.ic_media_play);
                btnPlay.setBackground(null);
                btnPlay.setPadding(8, 8, 8, 8);
                row.addView(btnPlay);

                android.widget.TextView tvDur = new android.widget.TextView(this);
                long durMs = message.duration != null ? message.duration : 0L;
                tvDur.setText(durMs > 0 ? formatDurationVo(durMs) : "--:--");
                tvDur.setTextSize(16f);
                tvDur.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.dialog_text_primary)); // theme-aware (was theme default on a forced-dark panel)
                tvDur.setPadding(16, 0, 0, 0);
                row.addView(tvDur);
                container.addView(row);

                if (message.mediaUrl != null) {
                    android.media.MediaPlayer mp = new android.media.MediaPlayer();
                    mpHolder[0] = mp;
                    try {
                        mp.setDataSource(message.mediaUrl);
                        mp.prepareAsync();
                        mp.setOnPreparedListener(prepared -> {
                            prepared.start();
                            btnPlay.setImageResource(android.R.drawable.ic_media_pause);
                        });
                        mp.setOnCompletionListener(done ->
                                btnPlay.setImageResource(android.R.drawable.ic_media_play));
                        btnPlay.setOnClickListener(v -> {
                            if (mp.isPlaying()) {
                                mp.pause();
                                btnPlay.setImageResource(android.R.drawable.ic_media_play);
                            } else {
                                mp.start();
                                btnPlay.setImageResource(android.R.drawable.ic_media_pause);
                            }
                        });
                    } catch (Exception ignored) {}
                }
                break;
            }

            case "multi_media": {
                // #9 fix — grouped/multi-image view-once messages previously
                // fell through to the generic text/default branch (blank
                // dialog). Now shown as a simple swipeable ViewPager2 of
                // every item, same "tap to open, gone on close" contract as
                // the single image/video cases above.
                java.util.List<java.util.Map<String, Object>> items = message.mediaItems;
                if (items != null && !items.isEmpty()) {
                    final int size = voImgPx;
                    androidx.viewpager2.widget.ViewPager2 pager =
                            new androidx.viewpager2.widget.ViewPager2(this);
                    pagerHolder[0] = pager;
                    if (msgId != null) {
                        preHolder[0] = com.callx.app.conversation.controllers.ViewOnceRamPrefetch.claim(msgId, 0);
                    }
                    android.widget.LinearLayout.LayoutParams lpPager =
                            new android.widget.LinearLayout.LayoutParams(size, size);
                    lpPager.gravity = android.view.Gravity.CENTER;
                    pager.setLayoutParams(lpPager);

                    pager.setAdapter(new androidx.recyclerview.widget.RecyclerView.Adapter<
                            androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
                        @Override public int getItemCount() { return items.size(); }
                        @androidx.annotation.NonNull @Override
                        public androidx.recyclerview.widget.RecyclerView.ViewHolder onCreateViewHolder(
                                @androidx.annotation.NonNull android.view.ViewGroup parent, int viewType) {
                            android.widget.ImageView iv = new android.widget.ImageView(parent.getContext());
                            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                            iv.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                            return new androidx.recyclerview.widget.RecyclerView.ViewHolder(iv) {};
                        }
                        @Override public void onBindViewHolder(
                                @androidx.annotation.NonNull androidx.recyclerview.widget.RecyclerView.ViewHolder h, int pos) {
                            Object urlObj = items.get(pos).get("url");
                            android.widget.ImageView iv = (android.widget.ImageView) h.itemView;
                            iv.setContentDescription("Photo " + (pos + 1) + " of " + items.size());
                            final com.callx.app.conversation.controllers.ViewOnceRamPrefetch.Entry pre0 = preHolder[0];
                            iv.setTag(pos);
                            if (pos == 0 && pre0 != null) {
                                // v1372/v1374: first image from RAM prefetch; if still loading, join it (no 2nd download)
                                com.bumptech.glide.Glide.with(iv.getContext()).clear(iv);
                                final String url0 = (urlObj instanceof String) ? (String) urlObj : null;
                                pre0.setListener(new com.callx.app.conversation.controllers.ViewOnceRamPrefetch.Entry.Listener() {
                                    @Override public void onReady(@androidx.annotation.NonNull android.graphics.Bitmap b) {
                                        if (!dismissed[0] && Integer.valueOf(0).equals(iv.getTag())) iv.setImageBitmap(b);
                                    }
                                    @Override public void onFailed() {
                                        if (dismissed[0] || url0 == null || !Integer.valueOf(0).equals(iv.getTag())) return;
                                        com.bumptech.glide.Glide.with(iv.getContext())
                                                .load(url0)
                                                .skipMemoryCache(true)
                                                .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                                                .override(size, size)
                                                .into(iv);
                                    }
                                });
                            } else if (urlObj instanceof String) {
                                com.bumptech.glide.Glide.with(iv.getContext())
                                        .load((String) urlObj)
                                        .skipMemoryCache(true)
                                        .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                                        .override(size, size)
                                        .into(iv);
                            }
                        }
                    });
                    container.addView(pager);

                    if (items.size() > 1) {
                        android.widget.TextView tvCounter = new android.widget.TextView(this);
                        tvCounter.setTextSize(11f);
                        tvCounter.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.dialog_text_secondary));
                        tvCounter.setGravity(android.view.Gravity.CENTER);
                        tvCounter.setPadding(0, 6, 0, 0);
                        tvCounter.setText("1 / " + items.size());
                        container.addView(tvCounter);
                        pager.registerOnPageChangeCallback(
                                new androidx.viewpager2.widget.ViewPager2.OnPageChangeCallback() {
                                    @Override public void onPageSelected(int position) {
                                        tvCounter.setText((position + 1) + " / " + items.size());
                                    }
                                });
                    }
                } else {
                    android.widget.TextView tvEmpty = new android.widget.TextView(this);
                    tvEmpty.setText("\uD83D\uDCF7 Photos");
                    tvEmpty.setTextSize(16f);
                    tvEmpty.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.dialog_text_primary)); // theme-aware (was theme default on a forced-dark panel)
                    tvEmpty.setGravity(android.view.Gravity.CENTER);
                    container.addView(tvEmpty);
                }
                break;
            }

            case "file": {
                android.widget.TextView tvFile = new android.widget.TextView(this);
                tvFile.setText("📄  " + (message.fileName != null ? message.fileName : "File"));
                tvFile.setTextSize(16f);
                tvFile.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.dialog_text_primary)); // theme-aware (was theme default on a forced-dark panel)
                tvFile.setGravity(android.view.Gravity.CENTER);
                tvFile.setPadding(0, 8, 0, 8);
                container.addView(tvFile);
                break;
            }

            default: {
                // text (and anything else)
                android.widget.TextView tvContent = new android.widget.TextView(this);
                tvContent.setText(message.text != null ? message.text : "");
                tvContent.setTextSize(17f);
                tvContent.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.dialog_text_primary)); // theme-aware (was theme default on a forced-dark panel)
                tvContent.setGravity(android.view.Gravity.CENTER);
                tvContent.setPadding(0, 8, 0, 8);
                container.addView(tvContent);
                break;
            }
        }

        // ── Warning footer ─────────────────────────────────────────────────
        android.widget.TextView tvWarn = new android.widget.TextView(this);
        tvWarn.setText("⚠️  This message will be permanently deleted when you close this dialog.");
        tvWarn.setTextSize(11f);
        tvWarn.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sec_danger_red));
        tvWarn.setGravity(android.view.Gravity.CENTER);
        tvWarn.setPadding(0, 20, 0, 0);
        container.addView(tvWarn);

        // Helper: release media + trigger permanent delete — runs exactly once
        Runnable doCleanupAndDelete = () -> {
            if (dismissed[0]) return;
            dismissed[0] = true;

            // v1372: stop drawing any prefetched bitmap BEFORE handing it back to Glide's pool,
            // then drop everything still held in RAM for this message.
            if (ivHolder[0] != null) ivHolder[0].setImageDrawable(null);
            if (pagerHolder[0] != null) { try { pagerHolder[0].setAdapter(null); } catch (Exception ignored) {} }
            if (preHolder[0] != null) { preHolder[0].release(); preHolder[0] = null; }
            com.callx.app.conversation.controllers.ViewOnceRamPrefetch.release(msgId);

            // Release Glide image
            if (ivHolder[0] != null && !isDestroyed()) {
                try { com.bumptech.glide.Glide.with(this).clear(ivHolder[0]); } catch (Exception ignored) {}
            }
            // Release ExoPlayer
            if (exoHolder[0] != null) {
                try { exoHolder[0].stop(); exoHolder[0].release(); } catch (Exception ignored) {}
                exoHolder[0] = null;
            }
            // Release MediaPlayer
            if (mpHolder[0] != null) {
                try { if (mpHolder[0].isPlaying()) mpHolder[0].stop(); } catch (Exception ignored) {}
                try { mpHolder[0].release(); } catch (Exception ignored) {}
                mpHolder[0] = null;
            }
            // Trigger permanent delete on both sides + notify sender (viewed silent push)
            if (viewOnceController != null && msgId != null) {
                viewOnceController.onViewerClosed(msgId, message.senderId);
            }
        };

        // ── Build dialog ───────────────────────────────────────────────────
        // v1374: plain Dialog (was AlertDialog: title panel / button panel / scroll inflate).
        // The rounded drawable is the WINDOW background before show() (no 2nd draw in OnShowListener).
        // setCancelable(false): back button and outside tap do NOT dismiss; user must tap "Close & Delete".
        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        // Title row + content + button, all in one root (no AlertDialog panels)
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(8));

        android.widget.TextView tvTitle = new android.widget.TextView(this);
        tvTitle.setText("View Once Message");
        tvTitle.setTextSize(20f);
        tvTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.dialog_text_primary));
        tvTitle.setPadding(dp(8), 0, dp(8), dp(4));
        root.addView(tvTitle);
        root.addView(container);

        android.widget.Button btnClose = new android.widget.Button(this, null, android.R.attr.borderlessButtonStyle);
        btnClose.setText("Close & Delete");
        android.widget.LinearLayout.LayoutParams lpBtn = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lpBtn.gravity = android.view.Gravity.END;
        lpBtn.topMargin = dp(8);
        btnClose.setLayoutParams(lpBtn);
        // Manual dismiss after cleanup (no auto-dismiss race with the dismiss listener)
        btnClose.setOnClickListener(v -> {
            doCleanupAndDelete.run();
            dialog.dismiss();
        });
        root.addView(btnClose);

        dialog.setContentView(root);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);

        // SECURITY: Block screenshot/screen-record inside dialog too (defence-in-depth).
        final android.view.Window dw = dialog.getWindow();
        if (dw != null) {
            dw.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            dw.setBackgroundDrawable(androidx.core.content.ContextCompat.getDrawable(
                    this, com.callx.app.chat.R.drawable.bg_view_once_dialog));
            dw.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.9f),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        // Dismiss listener is a safety net: if dialog is dismissed by any other
        // means (e.g., activity finish, system), ensure cleanup still runs.
        dialog.setOnDismissListener(d -> {
            doCleanupAndDelete.run();
            activeViewOnceDialog = null; // Feature 1: clear reference on any dismiss
        });

        dialog.show();
        activeViewOnceDialog = dialog; // Feature 1: track for onPause auto-dismiss
    }

    /**
     * Feature 5: Scroll RecyclerView to the message with the given ID.
     * Called after notification tap. Does NOT open view-once content automatically.
     */
    private void scrollToMessageById(String targetMsgId) {
        if (pagingAdapter == null || targetMsgId == null) return;
        int count = pagingAdapter.getItemCount();
        for (int i = 0; i < count; i++) {
            com.callx.app.models.Message m = pagingAdapter.peek(i);
            if (m == null) continue;
            String id = m.messageId != null ? m.messageId : m.id;
            if (targetMsgId.equals(id)) {
                binding.rvMessages.scrollToPosition(i);
                return;
            }
        }
    }

    /** Format milliseconds → M:SS for view-once audio label. */
    private static String formatDurationVo(long ms) {
        long secs = ms / 1000;
        long mins = secs / 60;
        secs = secs % 60;
        return String.format(java.util.Locale.US, "%d:%02d", mins, secs);
    }

    // editMessage() moved to MessageEditHistoryController#editMessage —
    // now also pushes the pre-edit text into editHistory (see controller).

    // toggleStar() moved to ChatStarredController#toggleStar — same
    // Firebase + Room write, just no longer inline on the Activity.

    // sendReaction() moved to ChatReactionController#toggleReaction — now
    // also writes through to Room (reactionsJson) and supports un-reacting
    // by tapping the same emoji again.

    private void confirmDeleteMessage(Message m) {
        boolean isMine = currentUid != null && currentUid.equals(m.senderId);
        // PERF: same reusable-singleton pattern as the multi-select bulk delete
        // confirm above — single-message delete is tapped just as often.
        if (isMine) {
            // NOTE: separate tag from the "not mine" branch below — the reusable
            // dialog shell (and its button set) is built once per tag, and this
            // branch has an extra neutral button the other doesn't.
            com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                    "delete_message_single_mine", com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE,
                    "Delete message", null,
                    "Delete for everyone", () -> {
                        // v973: ONE Firebase write (was two: deleted + text)
                        java.util.Map<String, Object> delUpd = new java.util.HashMap<>(4);
                        delUpd.put("deleted", true);
                        delUpd.put("text", "");
                        if (mediaController != null) mediaController.discardUploads(java.util.Collections.singletonList(m.id));
                        messagesRef.child(m.id).updateChildren(delUpd);
                        com.callx.app.sync.OfflineOutbox.enqueueDeleteForEveryone(
                                ChatActivity.this, chatId, m.id, false);
                        safeIoExecute(() -> db.messageDao().softDelete(m.id));
                        LastMessagesCache.getInstance().markDeleted(chatId, m.id);
                        persistWarmCacheAfterDelete();
                        com.callx.app.chatlist.ListActivity.clearReaction(currentUid, partnerUid, java.util.Collections.singletonList(m.id), true);
                    },
                    "Delete for me", () -> {
                        // v977: delete-for-me = the bubble DISAPPEARS (no "You deleted this message" tombstone)
                        hideMessagesForMe(java.util.Collections.singletonList(m.id));
                    },
                    "Cancel");
        } else {
            com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                    "delete_message_single_other", com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE,
                    "Delete message", "Delete this message for you only?",
                    "Delete for me", () -> {
                        // v977: was a "This message was deleted" tombstone, which wrongly implied the SENDER deleted it
                        hideMessagesForMe(java.util.Collections.singletonList(m.id));
                    },
                    null, null,
                    "Cancel");
        }
    }

    /** Everything needed to re-send ONE forwarded media message (see dispatchForwardedMedia). */
    private static final class FwdItem {
        String type, mediaUrl, fileName, thumbnailUrl, mediaKeyEnc, localPath, origPartner, origMsgId;
        String blurHash, inlineThumbB64;
        boolean sentByMe;
        Integer width, height;
        Long duration, fileSize;
        String voiceUrl, voiceKeyEnc, voiceLocalPath;
        long voiceDuration;
    }

    /** Builds a FwdItem from the per-message JSON written by buildForwardItemMeta (multi-select forward). */
    private static FwdItem fwdItemFromMeta(String metaJson, String type, String url, String fileName,
                                           String origPartner) {
        FwdItem f = new FwdItem();
        f.type = type; f.mediaUrl = url;
        f.fileName = (fileName != null && !fileName.isEmpty()) ? fileName : null;
        f.origPartner = origPartner;
        if (metaJson == null || metaJson.isEmpty()) return f;
        try {
            org.json.JSONObject o = new org.json.JSONObject(metaJson);
            f.mediaKeyEnc = o.optString("ke", null);
            f.thumbnailUrl = o.optString("tu", null);
            f.sentByMe = o.optBoolean("me", false);
            f.localPath = o.optString("lp", null);
            f.origMsgId = o.optString("mid", null);
            f.blurHash = o.optString("bh", null);
            f.inlineThumbB64 = o.optString("it", null);
            int w = o.optInt("w", 0), h = o.optInt("h", 0);
            if (w > 0 && h > 0) { f.width = w; f.height = h; }
            if (o.has("d")) f.duration = o.optLong("d");
            if (o.has("fs")) f.fileSize = o.optLong("fs");
            f.voiceUrl = o.optString("vu", null);
            f.voiceKeyEnc = o.optString("vk", null);
            f.voiceDuration = o.optLong("vd", 0L);
            f.voiceLocalPath = o.optString("vl", null);
        } catch (Exception ignored) { }
        return f;
    }

    /** Per-message source info for a multi-select forward (parallel to forwardTexts). "" = nothing extra. */
    private String buildForwardItemMeta(Message m) {
        if (m.mediaUrl == null || m.mediaUrl.isEmpty()) return "";
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            if (m.mediaKeyEnc != null && !m.mediaKeyEnc.isEmpty()) o.put("ke", m.mediaKeyEnc);
            if (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty() && !m.thumbnailUrl.startsWith("file://")) {
                o.put("tu", m.thumbnailUrl);
            }
            o.put("me", currentUid != null && currentUid.equals(m.senderId));
            if (m.mediaLocalPath != null && !m.mediaLocalPath.isEmpty()) o.put("lp", m.mediaLocalPath);
            String mid = m.messageId != null ? m.messageId : m.id;
            if (mid != null) o.put("mid", mid);
            if (m.blurHash != null && !m.blurHash.isEmpty()) o.put("bh", m.blurHash);
            if (m.mediaWidth != null && m.mediaHeight != null && m.mediaWidth > 0 && m.mediaHeight > 0) {
                o.put("w", m.mediaWidth.intValue()); o.put("h", m.mediaHeight.intValue());
            }
            if (m.duration != null) o.put("d", m.duration.longValue());
            if (m.fileSize != null) o.put("fs", m.fileSize.longValue());
            if (m.inlineThumbB64 != null && !m.inlineThumbB64.isEmpty()) o.put("it", m.inlineThumbB64);
            if (m.voiceUrl != null && !m.voiceUrl.isEmpty()) {
                o.put("vu", m.voiceUrl);
                if (m.voiceKeyEnc != null && !m.voiceKeyEnc.isEmpty()) o.put("vk", m.voiceKeyEnc);
                if (m.voiceDuration != null) o.put("vd", m.voiceDuration.longValue());
                if (m.voiceLocalPath != null && !m.voiceLocalPath.isEmpty()) o.put("vl", m.voiceLocalPath);
            }
            return o.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String forwardPreview(String type, boolean withVoice) {
        if ("image".equals(type)) return withVoice ? "\uD83D\uDCF7\uD83C\uDFA4 Photo (forwarded)" : "\uD83D\uDCF7 Photo (forwarded)";
        if ("video".equals(type)) return "\uD83C\uDFAC Video (forwarded)";
        if ("audio".equals(type)) return "\uD83C\uDFA4 Voice (forwarded)";
        return "\uD83D\uDCCE File (forwarded)";
    }

    /**
     * Sends ONE forwarded media message into THIS chat.
     *
     * - Original NOT E2E: the plain CDN link + all display meta (blurHash / size / duration / poster) are carried
     *   as-is, pushed immediately — no async work at all.
     * - Original E2E: MediaForwardReEncryptor re-wraps a fresh key envelope for THIS partner's session. The heavy
     *   part (decrypt original, encrypt, upload) is SHARED across every target chat of the same forward action
     *   via {@code jobKey}, so forwarding one photo to N contacts encrypts + uploads it ONCE.
     * - Voice caption on a photo rides along (its own independent shared job), failure there just drops the clip.
     * - Width/height/duration/size are copied so the bubble has its final size from the first frame (no jump).
     *
     * @param ts fixed timestamp to keep multi-select order, or 0 for "now"
     */
    private void dispatchForwardedMedia(final FwdItem f, final String jobKey, final long ts) {
        final Message m = buildOutgoing();
        if (ts > 0L) m.timestamp = ts;
        m.type = (f.type != null && !f.type.isEmpty()) ? f.type : "image";
        m.forwardedFrom = partnerName;
        m.fileName = f.fileName;           // keeps the video-note marker (VideoNote.MARKER) too
        if (f.width != null && f.height != null && f.width > 0 && f.height > 0) {
            m.mediaWidth = f.width;
            m.mediaHeight = f.height;
            m.mediaAspectRatio = (float) f.width / (float) f.height;
        }
        if (f.duration != null) m.duration = f.duration;
        if (f.fileSize != null) m.fileSize = f.fileSize;

        final boolean isImage = "image".equals(m.type);
        final boolean e2e = f.mediaKeyEnc != null && !f.mediaKeyEnc.isEmpty();
        final boolean hasVoice = isImage && f.voiceUrl != null && !f.voiceUrl.isEmpty();
        final boolean hasVoiceE2E = hasVoice && f.voiceKeyEnc != null && !f.voiceKeyEnc.isEmpty();
        if (hasVoice && !hasVoiceE2E) {
            // Voice clip was never E2E — nothing to rotate, carry as-is.
            m.voiceUrl = f.voiceUrl;
            m.voiceDuration = f.voiceDuration > 0 ? f.voiceDuration : null;
        }
        if (!e2e) {
            m.mediaUrl = f.mediaUrl;
            m.imageUrl = isImage ? f.mediaUrl : null;
            m.thumbnailUrl = f.thumbnailUrl;
            m.blurHash = f.blurHash;
            m.inlineThumbB64 = f.inlineThumbB64;
        }

        final int jobs = (e2e ? 1 : 0) + (hasVoiceE2E ? 1 : 0);
        if (jobs == 0) {
            pushMessage(m, forwardPreview(m.type, m.voiceUrl != null));
            return;
        }
        final java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(jobs);
        final java.util.concurrent.atomic.AtomicBoolean mediaOk = new java.util.concurrent.atomic.AtomicBoolean(!e2e);
        final Runnable maybeFinish = () -> {
            if (remaining.decrementAndGet() != 0) return;
            if (!mediaOk.get()) return; // error toast already shown by the media job
            pushMessage(m, forwardPreview(m.type, m.voiceUrl != null));
        };

        if (e2e) {
            com.callx.app.utils.MediaForwardReEncryptor.Source src = new com.callx.app.utils.MediaForwardReEncryptor.Source();
            src.type = m.type;
            src.mediaUrl = f.mediaUrl;
            src.thumbUrl = f.thumbnailUrl;
            src.mediaKeyEnc = f.mediaKeyEnc;
            src.sentByMe = f.sentByMe;
            src.localPath = f.localPath;
            src.originalChatPartnerUid = f.origPartner;
            src.originalMessageId = f.origMsgId;
            src.fileName = f.fileName;
            src.blurHash = f.blurHash;
            src.inlineThumbB64 = f.inlineThumbB64;
            com.callx.app.utils.MediaForwardReEncryptor.forwardMedia(this, jobKey, src, partnerUid,
                    new com.callx.app.utils.MediaForwardReEncryptor.ResultCallback() {
                        @Override public void onSuccess(com.callx.app.utils.MediaForwardReEncryptor.Result r) {
                            m.mediaUrl = r.mediaUrl;
                            m.imageUrl = isImage ? r.mediaUrl : null;
                            m.thumbnailUrl = r.thumbnailUrl;
                            m.mediaKeyEnc = r.mediaKeyEnc;
                            m.blurHash = null;                    // E2E: placeholder travels only inside the envelope
                            m.inlineThumbB64 = r.inlineThumbB64;  // local mirror for the sender's own video bubble
                            if (r.fileSize != null && m.fileSize == null) m.fileSize = r.fileSize;
                            mediaOk.set(true);
                            maybeFinish.run();
                        }
                        @Override public void onError(String reason) {
                            Toast.makeText(ChatActivity.this,
                                    "Couldn't forward media: " + reason, Toast.LENGTH_SHORT).show();
                            maybeFinish.run();
                        }
                    });
        }

        if (hasVoiceE2E) {
            // Fired immediately alongside the media job (NOT chained after it) — both run at the same time.
            com.callx.app.utils.MediaForwardReEncryptor.forwardVoiceClip(this, jobKey,
                    f.voiceUrl, f.voiceKeyEnc, f.sentByMe, f.voiceLocalPath,
                    f.origPartner, f.origMsgId, partnerUid,
                    new com.callx.app.utils.MediaForwardReEncryptor.VoiceCallback() {
                        @Override public void onSuccess(String newVoiceUrl, String newVoiceKeyEnc) {
                            m.voiceUrl = newVoiceUrl;
                            m.voiceKeyEnc = newVoiceKeyEnc;
                            m.voiceDuration = f.voiceDuration > 0 ? f.voiceDuration : null;
                            maybeFinish.run();
                        }
                        @Override public void onError(String reason) {
                            // Same graceful fallback as a fresh send's voice-caption failure — media still
                            // sends, just without the clip.
                            android.util.Log.w("ChatActivity",
                                    "Voice caption forward failed, sending without it: " + reason);
                            maybeFinish.run();
                        }
                    });
        }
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
        i.putExtra("forwardText",  m.text);
        i.putExtra("forwardType",  m.type != null ? m.type : "text");
        com.callx.app.utils.InviteShare.putExtras(i, m);
        i.putExtra("forwardMedia", m.mediaUrl);
        i.putExtra("forwardFileName", m.fileName);
        // v1044: carry everything the receiving bubble needs (size / placeholder / duration) so a forwarded
        // photo/video appears at its final size from the first frame instead of blank-then-jump. E2E video notes
        // are forwardable now too — they go through the same re-encrypt path (MediaForwardReEncryptor).
        if (m.blurHash != null && !m.blurHash.isEmpty()) i.putExtra("forwardBlurHash", m.blurHash);
        if (m.mediaWidth != null && m.mediaHeight != null && m.mediaWidth > 0 && m.mediaHeight > 0) {
            i.putExtra("forwardMediaWidth", m.mediaWidth.intValue());
            i.putExtra("forwardMediaHeight", m.mediaHeight.intValue());
        }
        if (m.duration != null) i.putExtra("forwardDuration", m.duration.longValue());
        if (m.fileSize != null) i.putExtra("forwardFileSize", m.fileSize.longValue());
        if (m.inlineThumbB64 != null && !m.inlineThumbB64.isEmpty()) i.putExtra("forwardInlineThumbB64", m.inlineThumbB64);
        if (m.thumbnailUrl != null && !m.thumbnailUrl.isEmpty() && !m.thumbnailUrl.startsWith("file://")) {
            i.putExtra("forwardThumbnailUrl", m.thumbnailUrl);
        }
        // Media E2E key rotation on forward: a forwarded E2E image must be
        // re-encrypted with a FRESH key for the new recipient rather than
        // reusing the original ciphertext/key (see MediaForwardReEncryptor
        // for why the old direct-URL-copy approach was broken/insecure for
        // E2E media). These extras carry what's needed to recover the
        // original plaintext — captured HERE, at forward-tap time, since
        // partnerUid is this (source) chat's partner, not the destination's.
        if (m.mediaKeyEnc != null && !m.mediaKeyEnc.isEmpty()) {
            i.putExtra("forwardMediaKeyEnc",         m.mediaKeyEnc);
            i.putExtra("forwardWasSentByMe",         currentUid != null && currentUid.equals(m.senderId));
            i.putExtra("forwardMediaLocalPath",      m.mediaLocalPath);
            i.putExtra("forwardOriginalChatPartner", partnerUid);
            i.putExtra("forwardOriginalMessageId",   m.messageId != null ? m.messageId : m.id);
        }
        // ── Voice Caption on Photo — carry the attached voice clip along
        // with the photo forward. Re-encryption (if it was E2E) happens on
        // the receiving side — see MediaForwardReEncryptor#forwardVoiceClip
        // and this activity's handleIncomingForward-equivalent block below.
        // originalChatPartner/originalMessageId/wasSentByMe are shared with
        // the photo's own forward extras above since they describe the same
        // source message, not the voice clip specifically.
        if (m.voiceUrl != null && !m.voiceUrl.isEmpty()) {
            i.putExtra("forwardVoiceUrl",      m.voiceUrl);
            i.putExtra("forwardVoiceKeyEnc",   m.voiceKeyEnc);
            i.putExtra("forwardVoiceDuration", m.voiceDuration != null ? m.voiceDuration : 0L);
            i.putExtra("forwardVoiceLocalPath", m.voiceLocalPath);
            if (m.mediaKeyEnc == null || m.mediaKeyEnc.isEmpty()) {
                // Photo itself wasn't E2E but the voice clip still might be
                // (independent envelopes) — make sure the shared source-message
                // extras are present either way so forwardVoiceClip can resolve them.
                i.putExtra("forwardWasSentByMe",         currentUid != null && currentUid.equals(m.senderId));
                i.putExtra("forwardOriginalChatPartner", partnerUid);
                i.putExtra("forwardOriginalMessageId",   m.messageId != null ? m.messageId : m.id);
            }
        }
        // ── multi_media: pass the full mediaItems group so a tap on
        // "Forward" (whole group, no quick-forward subset) sends every
        // image/video together, not just the first one ──
        if ("multi_media".equals(m.type) && m.mediaItems != null && !m.mediaItems.isEmpty()) {
            i.putExtra("forwardMediaItemsJson",
                    com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(m.mediaItems));
            i.putExtra("forwardCaption", m.caption);
        }
        // ── reel_share: pass all card fields so forwarded card renders correctly ──
        if ("reel_share".equals(m.type)) {
            i.putExtra("forwardReelId",            m.reelId             != null ? m.reelId             : "");
            i.putExtra("forwardReelShareUrl",       m.reelShareUrl       != null ? m.reelShareUrl       : "");
            i.putExtra("forwardReelShareThumb",     m.reelShareThumb     != null ? m.reelShareThumb     : "");
            i.putExtra("forwardReelShareThumbBase64", m.reelShareThumbBase64 != null ? m.reelShareThumbBase64 : "");
            i.putExtra("forwardReelShareCaption",   m.reelShareCaption   != null ? m.reelShareCaption   : "");
            i.putExtra("forwardReelShareUsername",  m.reelShareUsername  != null ? m.reelShareUsername  : "");
            i.putExtra("forwardReelShareOwnerPhoto",m.reelShareOwnerPhoto!= null ? m.reelShareOwnerPhoto: "");
        }
        // v1376: heavy payloads (base64 thumbs, media-items JSON, ...) go through an in-process handoff instead of the
        // startActivity() Binder transaction (smaller/faster launch, no TransactionTooLarge risk).
        com.callx.app.utils.ForwardHandoff.offload(i);   // no-op for small payloads
        startActivity(i);
    }

    /**
     * Forward called from MediaViewerActivity's gallery selection toolbar
     * (#1 — select/multi-forward gallery se nahi hota — fixed). If
     * {@code indices} is empty, the WHOLE group is forwarded (mirrors
     * forwardMessage()'s multi_media branch); otherwise only the selected
     * items are bundled into a subset and forwarded.
     */
    private void forwardGalleryMessage(Message groupMessage, java.util.List<Integer> indices) {
        if (groupMessage.mediaItems == null || groupMessage.mediaItems.isEmpty()) return;
        if (indices == null || indices.isEmpty()) {
            forwardMessage(groupMessage);
            return;
        }
        java.util.List<java.util.Map<String, Object>> subset = new ArrayList<>();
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

    /**
     * Applies a per-item delete/star/caption-edit action requested from the
     * gallery (#4, #2) by mutating the group's mediaItems list and pushing
     * the updated array to Firebase. If a delete empties the group entirely,
     * the whole message is soft-deleted instead of left as an empty bubble.
     */
    private void applyGalleryItemAction(Message groupMessage, GalleryItemActionBridge.PendingAction action) {
        if (groupMessage.mediaItems == null || action.itemIndex < 0
                || action.itemIndex >= groupMessage.mediaItems.size()) return;
        String msgId = groupMessage.id != null && !groupMessage.id.isEmpty()
                ? groupMessage.id : groupMessage.messageId;
        if (msgId == null || messagesRef == null) return;

        java.util.List<java.util.Map<String, Object>> updated =
                new ArrayList<>(groupMessage.mediaItems);

        switch (action.action) {
            case GalleryItemActionBridge.ACTION_DELETE_ITEM: {
                updated.remove(action.itemIndex);
                if (updated.isEmpty()) {
                    // Last item removed — delete the whole message like a
                    // normal single-media delete (consistent with existing
                    // confirmDeleteMessage() soft-delete behavior).
                    messagesRef.child(msgId).child("deleted").setValue(true);
                    messagesRef.child(msgId).child("text").setValue("");
                    messagesRef.child(msgId).child("mediaItems").setValue(null);
                    com.callx.app.chatlist.ListActivity.clearReaction(currentUid, partnerUid, java.util.Collections.singletonList(msgId), true);
                } else {
                    messagesRef.child(msgId).child("mediaItems").setValue(updated);
                }
                Toast.makeText(this, "Photo removed", Toast.LENGTH_SHORT).show();
                break;
            }
            case GalleryItemActionBridge.ACTION_STAR_ITEM:
            case GalleryItemActionBridge.ACTION_UNSTAR_ITEM: {
                java.util.Map<String, Object> item =
                        new java.util.LinkedHashMap<>(updated.get(action.itemIndex));
                item.put("starred", GalleryItemActionBridge.ACTION_STAR_ITEM.equals(action.action));
                updated.set(action.itemIndex, item);
                messagesRef.child(msgId).child("mediaItems").setValue(updated);
                Toast.makeText(this,
                        GalleryItemActionBridge.ACTION_STAR_ITEM.equals(action.action) ? "Starred" : "Unstarred",
                        Toast.LENGTH_SHORT).show();
                break;
            }
            case GalleryItemActionBridge.ACTION_EDIT_CAPTION: {
                java.util.Map<String, Object> item =
                        new java.util.LinkedHashMap<>(updated.get(action.itemIndex));
                if (action.caption == null || action.caption.isEmpty()) {
                    item.remove("caption");
                } else {
                    item.put("caption", action.caption);
                }
                updated.set(action.itemIndex, item);
                messagesRef.child(msgId).child("mediaItems").setValue(updated);
                break;
            }
            default: break;
        }
    }

    private void forwardSelectedMessages() {
        List<Message> selected = pagingAdapter.getSelectedMessages();
        if (selected.isEmpty()) { Toast.makeText(this, "Koi message select nahi", Toast.LENGTH_SHORT).show(); return; }
        ArrayList<String> texts = new ArrayList<>(), types = new ArrayList<>(),
                medias = new ArrayList<>(), fileNames = new ArrayList<>();
        // #2 fix — multi-select forward of a multi_media (grouped) message
        // was flattening it down to just m.mediaUrl (first item only) and
        // dropping mediaItems entirely, so the forwarded bubble showed as
        // a plain "📷 Photos" text fallback instead of the gallery grid.
        // These two parallel arrays carry the full group + caption through
        // ContactsActivity so the receiving side can rebuild it properly.
        ArrayList<String> mediaItemsJsonList = new ArrayList<>(), captions = new ArrayList<>();
        // v1044: per-message source info (E2E key envelope, local path, size, duration, ...) so multi-select can
        // re-encrypt E2E media for the new recipient instead of copying a dead ciphertext link.
        ArrayList<String> itemMetas = new ArrayList<>();
        selected.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
        for (Message m : selected) {
            texts.add(m.text != null ? m.text : ""); types.add(m.type == null ? "text" : m.type);
            medias.add(m.mediaUrl != null ? m.mediaUrl : ""); fileNames.add(m.fileName != null ? m.fileName : "");
            boolean isGroup = "multi_media".equals(m.type) && m.mediaItems != null && !m.mediaItems.isEmpty();
            mediaItemsJsonList.add(isGroup
                    ? com.callx.app.utils.MediaItemsJsonUtil.mediaItemsToJson(m.mediaItems) : "");
            captions.add(isGroup && m.caption != null ? m.caption : "");
            itemMetas.add(isGroup ? "" : com.callx.app.utils.ForwardMeta.isCard(m.type)
                    ? com.callx.app.utils.ForwardMeta.cardJson(m) : buildForwardItemMeta(m));
        }
        Intent i = new Intent().setClassName(this, "com.callx.app.activities.ContactsActivity");
        i.putStringArrayListExtra("forwardTexts", texts); i.putStringArrayListExtra("forwardTypes", types);
        i.putStringArrayListExtra("forwardMedias", medias); i.putStringArrayListExtra("forwardFileNames", fileNames);
        i.putStringArrayListExtra("forwardMediaItemsJsonList", mediaItemsJsonList);
        i.putStringArrayListExtra("forwardCaptionsList", captions);
        i.putStringArrayListExtra("forwardItemMetaList", itemMetas);
        i.putExtra("forwardOriginalChatPartner", partnerUid);
        startActivity(i);
        pagingAdapter.exitMultiSelectMode();
    }

    // ─────────────────────────────────────────────────────────────────────
    // SELECTION TOOLBAR
    // ─────────────────────────────────────────────────────────────────────

    // PERF: ll_selection_toolbar is behind a ViewStub in activity_chat.xml
    // (see layout_selection_toolbar.xml) — only inflated the first time the
    // user actually enters multi-select, instead of on every chat screen
    // open (most sessions never multi-select).
    private void setupSelectionToolbar() {
        if (selectionToolbarSetup) return;
        selectionToolbarSetup = true;

        View stub = binding.getRoot().findViewById(com.callx.app.chat.R.id.stub_selection_toolbar);
        if (stub instanceof android.view.ViewStub) ((android.view.ViewStub) stub).inflate();

        View btnClose = binding.getRoot().findViewById(com.callx.app.chat.R.id.btn_selection_close);
        if (btnClose != null) btnClose.setOnClickListener(v -> { pagingAdapter.exitMultiSelectMode(); hideMultiSelectBar(); });
        View btnFwd = binding.getRoot().findViewById(com.callx.app.chat.R.id.btn_selection_forward);
        if (btnFwd != null) btnFwd.setOnClickListener(v -> forwardSelectedMessages());
        View btnDel = binding.getRoot().findViewById(com.callx.app.chat.R.id.btn_selection_delete);
        if (btnDel != null) btnDel.setOnClickListener(v -> {
            List<Message> sel = pagingAdapter.getSelectedMessages();
            if (sel.isEmpty()) return;
            String msg = sel.size() == 1 ? "Delete this message?" : "Delete " + sel.size() + " messages?";
            // PERF: this dialog can reopen many times in one chat session
            // (delete, delete, delete...) — showReusableConfirm() keeps one
            // Dialog instance for this Activity+tag instead of building a
            // fresh AlertDialog.Builder().create() on every tap.
            com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                    "delete_messages", com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE,
                    "Delete messages", msg,
                    "Delete for everyone", () -> {
                        // v973: bulk path — ONE Firebase multi-path write, ONE Room UPDATE (=1 paging
                        // invalidation, not N), ONE outbox transaction + ONE worker schedule.
                        final java.util.List<String> delIds = new java.util.ArrayList<>(sel.size());
                        final java.util.Map<String, Object> delUpd = new java.util.HashMap<>(sel.size() * 2);
                        for (Message m : sel) {
                            if (m.id == null) continue;
                            delIds.add(m.id);
                            delUpd.put(m.id + "/deleted", true);
                            delUpd.put(m.id + "/text", "");
                            LastMessagesCache.getInstance().markDeleted(chatId, m.id);
                        }
                        if (!delIds.isEmpty()) {
                            messagesRef.updateChildren(delUpd);
                            com.callx.app.sync.OfflineOutbox.enqueueDeleteForEveryoneBatch(
                                    ChatActivity.this, chatId, delIds, false);
                            safeIoExecute(() -> db.messageDao().softDeleteAll(delIds));
                            com.callx.app.chatlist.ListActivity.clearReaction(currentUid, partnerUid, delIds, true);
                            persistWarmCacheAfterDelete();
                        }
                        pagingAdapter.exitMultiSelectMode(); hideMultiSelectBar();
                    },
                    "Delete for me", () -> {
                        // v977: delete-for-me = bubbles DISAPPEAR; ONE Room UPDATE for the whole selection
                        final java.util.List<String> delIds = new java.util.ArrayList<>(sel.size());
                        for (Message m : sel) {
                            if (m.id != null) delIds.add(m.id);
                        }
                        hideMessagesForMe(delIds);
                        pagingAdapter.exitMultiSelectMode(); hideMultiSelectBar();
                    },
                    "Cancel");
        });
        View btnStar = binding.getRoot().findViewById(com.callx.app.chat.R.id.btn_selection_star);
        if (btnStar != null) btnStar.setOnClickListener(v -> {
            for (Message m : pagingAdapter.getSelectedMessages()) getStarredController().toggleStar(m);
            pagingAdapter.exitMultiSelectMode(); hideMultiSelectBar();
        });
        View btnReply = binding.getRoot().findViewById(com.callx.app.chat.R.id.btn_selection_reply);
        if (btnReply != null) btnReply.setOnClickListener(v -> {
            List<Message> sel = pagingAdapter.getSelectedMessages();
            if (!sel.isEmpty()) startReply(sel.get(0));
            pagingAdapter.exitMultiSelectMode(); hideMultiSelectBar();
        });
        View btnInfo = binding.getRoot().findViewById(com.callx.app.chat.R.id.btn_selection_info);
        if (btnInfo != null) btnInfo.setOnClickListener(v -> {
            List<Message> sel = pagingAdapter.getSelectedMessages();
            if (sel.size() == 1) showMessageInfoDialog(sel.get(0));
            pagingAdapter.exitMultiSelectMode(); hideMultiSelectBar();
        });
    }

    private void showMultiSelectBar(int count) {
        setupSelectionToolbar();
        binding.toolbar.setVisibility(View.GONE);
        View selBar = binding.getRoot().findViewById(com.callx.app.chat.R.id.ll_selection_toolbar);
        if (selBar != null) selBar.setVisibility(View.VISIBLE);
        android.widget.TextView tvCount = binding.getRoot().findViewById(com.callx.app.chat.R.id.tv_selection_count);
        if (tvCount != null) tvCount.setText(String.valueOf(count));
        View btnInfo = binding.getRoot().findViewById(com.callx.app.chat.R.id.btn_selection_info);
        if (btnInfo != null) btnInfo.setVisibility(count == 1 ? View.VISIBLE : View.GONE);
    }

    private void hideMultiSelectBar() {
        binding.toolbar.setVisibility(View.VISIBLE);
        View selBar = binding.getRoot().findViewById(com.callx.app.chat.R.id.ll_selection_toolbar);
        if (selBar != null) selBar.setVisibility(View.GONE);
    }

    private void showMessageInfoDialog(Message m) {
        if (m == null) return;
        // BUG FIX: getSelectedMessages() reads off the PagingDataAdapter's
        // current snapshot, which can be mid-reload right after a fast send
        // (Paging invalidate/reload window) — that can hand back a stale or
        // near-empty Message for the id the user actually selected, which
        // then renders Message Info as if it were a *received* message
        // ("Sent" only, no Seen/Delivered breakdown) even for the user's
        // own outgoing message. Re-resolve the same id straight off the
        // adapter's live snapshot (findMessageById does a fresh linear scan,
        // not the same possibly-stale reference) right before building the
        // sheet's data, so the sheet always reflects the real message.
        String infoId = m.messageId != null ? m.messageId : m.id;
        String originalSenderId = m.senderId;
        if (pagingAdapter != null && infoId != null) {
            Message fresh = pagingAdapter.findMessageById(infoId);
            if (fresh != null) m = fresh;
        }
        // Same guard as GroupChatActivity's group Info sheet: a fresh-but-
        // partial paging snapshot can carry a null senderId, which would
        // otherwise mis-flag the sender's own message as "received".
        if ((m.senderId == null || m.senderId.isEmpty()) && originalSenderId != null) {
            m.senderId = originalSenderId;
        }
        boolean isOutgoing = m.senderId != null && currentUid != null && m.senderId.equals(currentUid);

        com.callx.app.conversation.info.MessageInfoData data = new com.callx.app.conversation.info.MessageInfoData();
        data.isGroup = false;
        data.isOutgoing = isOutgoing;
        data.messageType = m.type != null ? m.type : "text";
        data.previewLabel = com.callx.app.conversation.info.MessageInfoPreviewUtil.buildPreview(m);
        data.sentAt = m.timestamp != null ? m.timestamp : 0L;
        data.deliveredAt = (m.deliveredAt != null && m.deliveredAt > 0) ? m.deliveredAt : null;
        data.readAt = (m.readAt != null && m.readAt > 0) ? m.readAt : null;
        data.incomingStatus = m.status;

        com.callx.app.conversation.info.MessageInfoBridge.set(data);
        com.callx.app.conversation.info.MessageInfoBottomSheet.newInstance()
                .show(getSupportFragmentManager(), com.callx.app.conversation.info.MessageInfoBottomSheet.TAG);
    }

    // ── MessageInfoBottomSheet.HostRecyclerPauseListener ────────────────────
    // The sheet fully covers rvMessages while open — nothing the user does
    // can scroll it — so pause its layout/scroll compute for that interval
    // instead of having both RecyclerViews do layout work in the same frame.
    @Override
    public void onMessageInfoOpened() {
        binding.rvMessages.suppressLayout(true);
    }

    @Override
    public void onMessageInfoClosed() {
        binding.rvMessages.suppressLayout(false);
    }


    // ─────────────────────────────────────────────────────────────────────
    // NAVIGATION
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Header story ring — reuses the same StoryRingGradientDrawable +
     * StatusCacheManager pattern as ReelCommentsAdapter/HomeFragment's post
     * rows (see StoryRingGradientDrawable class doc: shared, pre-rasterized
     * bitmap per stroke width, so this is a single cached bitmap blit, not
     * a live gradient/shader — adds no measurable per-frame cost).
     *
     * PERF: guarded by lastHeaderRingUid/lastHeaderRingState so repeated
     * calls (partner-node listener ticks, onResume, etc.) with no actual
     * change are a single String/int comparison and nothing else — no
     * redundant setBackground/setImageDrawable/setVisibility churn on a
     * screen that's already busy (RecyclerView, WebRTC, typing listeners).
     */
    private void updateHeaderStoryRing() {
        if (partnerUid == null || partnerUid.isEmpty()) return;
        com.callx.app.cache.StatusCacheManager scm =
                com.callx.app.cache.StatusCacheManager.getInstance(this);
        // FIX: header ring ab live — story expire / seen hone pe screen khuli
        // rehte hue bhi repaint hota hai (pehle sirf open/resume pe hota tha).
        // v1062: ring ab avatar ka background hai, to registry host = avatar view (same lifetime, same
        // isAttachedToWindow() check). Same View ke liye register() callback replace karta hai -> repeat safe.
        // v1062 PERF: register ONCE (callback is always this::updateHeaderStoryRing, host view never changes) —
        // used to be a synchronized WeakHashMap.put on every call (onResume, partner ticks, ...).
        if (!headerRingRegistered) {
            headerRingRegistered = true;
            com.callx.app.cache.StoryRingRegistry.register(this, binding.ivPartnerAvatar, this::updateHeaderStoryRing);
        }
        int state = scm.ringState(partnerUid);   // v1063: one list scan instead of hasUnseen() + hasStatus()

        boolean unchanged = partnerUid.equals(lastHeaderRingUid) && state == lastHeaderRingState;
        if (unchanged) return;
        lastHeaderRingUid = partnerUid;
        final int prevRingState = lastHeaderRingState;
        lastHeaderRingState = state;

        // v1062 PERF: the ring is now simply the BACKGROUND of the (42dp, 2dp-padded) header avatar — no overlay
        // view, no ViewStub, nothing to inflate. State 0 (no status, the common case) touches nothing.
        final android.widget.ImageView avatar = binding.ivPartnerAvatar;
        if (state == 2) {
            avatar.setBackground(com.callx.app.utils.StoryRingGradientDrawable.withStrokeDp(
                    1.5f, getResources().getDisplayMetrics().density));
        } else if (state == 1) {
            avatar.setBackgroundResource(com.callx.app.core.R.drawable.circle_status_seen_thin);
        } else if (prevRingState > 0) {
            avatar.setBackground(null);   // only clear if a ring was actually set before
        }
    }

    /**
     * v1062: verified badge for the canvas header (same cache-first logic as VerifiedBadgeUtils.bindForUid,
     * minus the ImageView). Cache hit = one setVerified() call, no Firebase; miss = async resolve on main thread.
     */
    private void bindHeaderVerified(String uid) {
        final com.callx.app.chat.ui.ChatHeaderTextView h = binding.chatHeaderText;
        if (uid == null || uid.isEmpty()) { h.setVerified(false); return; }
        final com.callx.app.cache.VerifiedStatusCache cache = com.callx.app.cache.VerifiedStatusCache.getInstance();
        final Boolean cached = cache.getCached(uid);
        if (cached != null) { h.setVerified(cached); return; }
        cache.resolve(uid, h::setVerified);
    }

    private void openAvatarZoom() {
        if (partnerUid == null || partnerUid.isEmpty()) return;
        Intent intent = new Intent().setClassName(this, "com.callx.app.activities.UserProfileActivity");
        intent.putExtra("uid",    partnerUid);
        intent.putExtra("name",   partnerName  != null ? partnerName  : "");
        intent.putExtra("photo",  partnerPhoto != null ? partnerPhoto : "");
        intent.putExtra("chatId", chatId       != null ? chatId       : "");
        startActivity(intent);
    }

    private void openEditProfile() {
        try {
            startActivity(new Intent().setClassName(this, "com.callx.app.activities.ProfileActivity"));
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, "Edit Profile unavailable", Toast.LENGTH_SHORT).show();
        }
    }

    private void openAllMediaLinksDocs() {
        try {
            Intent i = new Intent().setClassName(this, "com.callx.app.activities.AllMediaLinksDocsActivity");
            i.putExtra("chatId",      chatId);
            i.putExtra("partnerName", partnerName);
            i.putExtra("isGroup",     false);
            startActivity(i);
        } catch (android.content.ActivityNotFoundException e) {
            android.util.Log.e(TAG, "AllMediaLinksDocsActivity not found", e);
        }
    }

    private void openSmallWindow() {
        Context appCtx = getApplicationContext();
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M
                && !android.provider.Settings.canDrawOverlays(appCtx)) {
            Intent permIntent = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + appCtx.getPackageName()));
            startActivity(permIntent);
            Toast.makeText(this, "'Display over other apps' permission dijiye phir Small Window use karo", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Class<?> svcClass = Class.forName("com.callx.app.smallwindow.SmallWindowService");
            Intent svc = new Intent(appCtx, svcClass);
            svc.putExtra("userId", partnerUid   != null ? partnerUid   : "");
            svc.putExtra("name",   partnerName  != null ? partnerName  : "Chat");
            svc.putExtra("photo",  partnerPhoto != null ? partnerPhoto : "");
            svc.putExtra("status", "Online"); // live presence listener overwrites this immediately
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                appCtx.startForegroundService(svc);
            } else {
                appCtx.startService(svc);
            }
            moveTaskToBack(true);
        } catch (ClassNotFoundException e) {
            Toast.makeText(this, "Small Window unavailable", Toast.LENGTH_SHORT).show();
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // NAVIGATE TO ORIGINAL (reply jump)
    // ─────────────────────────────────────────────────────────────────────

    // Small delay before flashHighlight() so the just-scrolled-to row has
    // actually finished its layout pass and findViewHolderForAdapterPosition()
    // reliably returns a bound holder instead of null.
    private static final long SCROLL_SETTLE_DELAY_MS = 150L;

    private void navigateToOriginalMsg(String messageId, @Nullable String senderId) {
        if (messageId == null || messageId.isEmpty()) return;
        // WhatsApp-style: a reply-to-status quote box is not a real chat
        // message (StatusReplyBottomSheet.sendReply stamps replyToId as
        // "status_" + statusId), so searching for it in pagingAdapter/DB
        // like a normal reply always missed and surfaced a confusing
        // "Original message not found" toast. Tapping that quote box
        // should instead open the status itself (same ACTION_OPEN_STATUS
        // deep-link the status_seen bubble uses).
        //
        // BUG FIX: the chat partner is NOT always the status owner. This
        // quote box appears on BOTH sides of the 1:1 chat:
        //   • If I sent this message (I replied/reacted to partner's
        //     status), the partner owns the status.
        //   • If the PARTNER sent this message (they replied/reacted to
        //     MY status), I own the status — this is the case that was
        //     broken, since ownerUid was always hardcoded to partnerUid,
        //     so opening a reply/reaction to your OWN status tried to load
        //     a status from partnerUid's collection that never existed
        //     there, surfacing "This status is no longer available" even
        //     though the status was mine and still live.
        // senderId tells us which side sent the chat message; fall back to
        // the old partner-owns-it assumption only if it's unavailable.
        if (messageId.startsWith("status_")) {
            String ownerUid;
            if (senderId != null && !senderId.isEmpty()) {
                ownerUid = senderId.equals(currentUid) ? partnerUid : currentUid;
            } else {
                ownerUid = partnerUid;
            }
            if (ownerUid == null || ownerUid.isEmpty()) {
                Toast.makeText(this, "This status is no longer available", Toast.LENGTH_SHORT).show();
                return;
            }
            boolean isMine = ownerUid.equals(currentUid);
            String targetStatusId = messageId.substring("status_".length());
            android.content.Intent intent = new android.content.Intent(
                    com.callx.app.utils.Constants.ACTION_OPEN_STATUS);
            intent.putExtra("ownerUid", ownerUid);
            intent.putExtra("ownerName", isMine ? "You" : (partnerName != null ? partnerName : ""));
            intent.putExtra("targetStatusId", targetStatusId);
            intent.setPackage(getPackageName());
            try {
                startActivity(intent);
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(this, "Status viewer not available", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        // PERF: indexed lookup (O(1) when bound/indexed) instead of a main-thread peek() scan of the whole list.
        int pos = pagingAdapter.positionOfMessage(messageId);
        if (pos >= 0) {
            // FAB is shown with the animated helper; null tells the (shared) legacy helper not to
                // force VISIBLE/alpha=1 itself, which would desync the animator's state tag.
                MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
                MessageHighlightAnimator.scrollAndHighlight(binding.rvMessages, pos, null);
            // Flash as soon as the scrolled-to row is laid out (no fixed timer that can miss a slow layout).
            MessageHighlightAnimator.flashWhenLaidOut(binding.rvMessages, pos);
        } else {
            final String cId = chatId;
            safeIoExecute(() -> {
                if (db == null || cId == null) {
                    runOnUiThread(() -> Toast.makeText(this, "Message not in view — scroll up to find it", Toast.LENGTH_SHORT).show());
                    return;
                }
                MessageEntity target = db.messageDao().getMessageById(messageId);
                if (target == null || target.timestamp == null || target.id == null) {
                    runOnUiThread(() -> Toast.makeText(this, "Original message not found", Toast.LENGTH_SHORT).show());
                    return;
                }
                final long anchorTs = target.timestamp;
                final String anchorId = target.id;
                runOnUiThread(() -> jumpToMessageViaAnchor(messageId, anchorTs, anchorId));
            });
        }
    }

    /**
     * BUG FIX — "jump to original" landing on the wrong message for old
     * replies in large chats. The old fallback approximated the target's
     * adapter position as (pagingAdapter.getItemCount() - posFromBottom - 1):
     * posFromBottom came from an accurate DB COUNT, but pagingAdapter's
     * itemCount only reflects however many rows Paging3 had actually loaded
     * into the live window so far — which, for an old reply in a big chat,
     * is nowhere near the true total message count. The subtraction then
     * produced a position that pointed at whatever happened to be loaded,
     * not the real target — hence "kabhi kabhi galat message pe ja raha".
     *
     * Telegram-style fix: rebuild the Pager anchored exactly on the target
     * message's own (timestamp, id) (MessageKeysetPagingSource's
     * anchor-REFRESH — see its class doc) so the target is guaranteed to be
     * inside the very first page loaded, regardless of how old it is or how
     * large the chat is. Once that fresh page lands (addOnPagesUpdatedListener
     * — the same official Paging3 signal already used elsewhere in this
     * class), find the message's exact adapter position by id and scroll+
     * flash it.
     *
     * ADVANCED FIX: the anchor used to be just the target's timestamp. If
     * another message in the chat happened to share that exact millisecond
     * (see MessageCursor's class doc), the old `timestamp >=` query could
     * land the anchor page on the WRONG one of the two, or include both and
     * leave the highlight searching for the right adapter position. Passing
     * the target's id alongside its timestamp (MessageCursor) makes the
     * anchor unambiguous.
     */
    private void jumpToMessageViaAnchor(String messageId, long anchorTimestamp, String anchorId) {
        if (binding == null || pagingAdapter == null) return;
        // Animated show (was instant VISIBLE + alpha 1).
        MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
        // v1409: load only the rows around the target (was up to 400 after it when tapped from the bottom).
        openWindowed = true;
        openWindowPending = true;
        openWindowAfterRows = JUMP_WINDOW_AFTER;
        scrollToEndPending = false;
        userTouchedList = true;
        isUserAtBottom = false;
        attachPagerWithKey(new com.callx.app.db.paging.MessageCursor(anchorTimestamp, anchorId));
        final kotlin.jvm.functions.Function0<kotlin.Unit>[] listenerHolder = new kotlin.jvm.functions.Function0[1];
        listenerHolder[0] = () -> {
            pagingAdapter.removeOnPagesUpdatedListener(listenerHolder[0]);
            int pos = pagingAdapter.positionOfMessage(messageId);   // PERF: indexed, no peek() scan
            if (pos >= 0) {
                final int fpos = pos;
                binding.rvMessages.post(() -> {
                    if (binding == null) return; // PERF-FIX: guard — this whole chain is async across a Pager reload
                    MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
                    MessageHighlightAnimator.scrollAndHighlight(binding.rvMessages, fpos, null);
                    MessageHighlightAnimator.flashWhenLaidOut(binding.rvMessages, fpos);
                });
            } else {
                // Should not happen — the anchor page is built to always
                // contain this exact timestamp — but don't leave the user
                // stuck with no feedback if it somehow does.
                Toast.makeText(this, "Original message not found", Toast.LENGTH_SHORT).show();
            }
            return kotlin.Unit.INSTANCE;
        };
        pagingAdapter.addOnPagesUpdatedListener(listenerHolder[0]);
    }

    // ─────────────────────────────────────────────────────────────────────
    // SWIPE TO REPLY + FAB
    // ─────────────────────────────────────────────────────────────────────

    // ─────────────────────────────────────────────────────────────────────
    // @MENTION CONTROLLER — 1:1 chat
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Initialize and attach the ChatMentionController.
     * Called after setupInputBar() — partnerUid/partnerName/partnerPhoto are
     * already populated by readIntentExtras() earlier in onCreate.
     */
    private void setupMentionController() {
        if (partnerUid == null || partnerUid.isEmpty()) return;
        // v1066 PERF: not needed for the first frame (adapter + TextWatcher only); every use of mentionController is
        // null-checked, so build + attach it when the main looper first goes idle after onCreate.
        android.os.Looper.myQueue().addIdleHandler(() -> {
            if (isFinishing() || isDestroyed() || binding == null || mentionController != null) return false;
            mentionController = new com.callx.app.conversation.controllers.ChatMentionController(
                    this, partnerUid, partnerName, partnerPhoto);
            mentionController.attach();
            return false;   // one-shot
        });
    }

    // ─────────────────────────────────────────────────────────────────────
    // BACK PRESS — close search/mention before finishing activity
    // ─────────────────────────────────────────────────────────────────────

    private void setupBackPressHandler() {
        getOnBackPressedDispatcher().addCallback(this,
                new androidx.activity.OnBackPressedCallback(true) {
                    @Override public void handleOnBackPressed() {
                        // 1. Search open → close it first
                        if (searchController != null && searchController.isOpen()) {
                            searchController.closeSearch();
                            return;
                        }
                        // 2. Mention suggestions visible → dismiss them
                        if (mentionController != null && mentionController.isShowing()) {
                            mentionController.dismissSuggestions();
                            return;
                        }
                        // 3. Normal back
                        setEnabled(false);
                        getOnBackPressedDispatcher().onBackPressed();
                        overridePendingTransition(R.anim.chat_slide_in_left, R.anim.chat_slide_out_right);
                    }
                });
    }

    /** One rule-set for swipe AND the TalkBack "Reply" action. */
    private boolean canSwipeReplyNow() {
        return !isBlocked && !isRecording
                && (pagingAdapter == null || !pagingAdapter.isInMultiSelectMode());
    }

    private void setupSwipeToReply() {
        final java.util.AbstractList<Message> messageList = new java.util.AbstractList<Message>() {
            @Override public Message get(int index) { return pagingAdapter.peek(index); }
            @Override public int size() { return pagingAdapter.getItemCount(); }
        };
        SwipeReplyHandler handler = new SwipeReplyHandler(this,
                messageList,
                currentUid,
                (message, adapterPosition) -> {
                    // v1446 PERF: swipe analytics removed (WorkManager enqueue + Firebase batch write per swipe)
                    startReply(message);
                }).setGate(this::canSwipeReplyNow);

        handler.attachTo(binding.rvMessages);   // ItemTouchHelper, or the light engine (SwipeReplyHandler.USE_LIGHT_ENGINE)

        // v819: TalkBack / switch-access "Reply" action on every replyable row.
        com.callx.app.chat.gesture.ReplyAccessibility.attach(binding.rvMessages,
                new com.callx.app.chat.gesture.ReplyAccessibility.Host() {
                    @Override public Message messageAt(int pos) {
                        return pos < 0 || pos >= pagingAdapter.getItemCount()
                                ? null : pagingAdapter.peek(pos);
                    }
                    @Override public boolean canReply() { return canSwipeReplyNow(); }
                    @Override public void reply(Message m) { startReply(m); }
                });

        replyController = new ReplyController(new ReplyController.Callback() {
            @Override public void onReplyActivated(Message message) { activateReplyDirect(message); }
            @Override public void onReplyCancelled() {}
            @Override public void onNavigateToOriginal(String messageId) { navigateToOriginalMsg(messageId, null); }
        });

        // PERF (v905): inflate the lazy reply-bar stub while the app is idle, so the first
        // swipe-to-reply doesn't pay for the inflate in the release frame. It stays GONE.
        binding.rvMessages.postDelayed(() -> android.os.Looper.myQueue().addIdleHandler(() -> {
            if (!isFinishing() && !isDestroyed() && binding != null) {
                ensureReplyBarViews();
                handler.prewarm(binding.rvMessages); // v1409: no addView + layout on the first touch
            }
            return false;
        }), 1200L);
    }

    /** v819: re-show the reply that was active before the activity was recreated. */
    private void restoreReplyIfAny(@Nullable Bundle saved) {
        Message rm = com.callx.app.chat.reply.ReplySnapshot.restore(saved);
        if (rm == null || replyController == null) return;
        restoringReply = true;
        try {
            replyController.onSwipeReply(rm);
        } finally {
            restoringReply = false;
        }
    }

    // ═════════════════════════════════════════════════════════════════
    // HEADER — now permanently fixed at the top (auto-hide-on-scroll
    // removed for performance: no per-scroll-frame accumulator math, no
    // animate()/withLayer() hardware-layer churn while the list is
    // actively flinging). See attachUnifiedMessagesScrollListener() —
    // it no longer calls into any header-hide handler at all.
    // ═════════════════════════════════════════════════════════════════

    // ═════════════════════════════════════════════════════════════════
    // STICKY DATE HEADER — Telegram-style. Shows whichever date is
    // currently at the top of the viewport while the user is actively
    // scrolling a big chat, and fades away shortly after scrolling stops
    // — same behaviour as Telegram/WhatsApp's floating date chip.
    // ═════════════════════════════════════════════════════════════════
    private StickyDateChip stickyDateChip;   // v1524: logic shared with group chat

    private void setupStickyDateHeader() {
        if (binding.tvStickyDateHeader == null || pagingAdapter == null) return;
        stickyDateChip = new StickyDateChip(binding.rvMessages, binding.tvStickyDateHeader, pagingAdapter);
    }

    private void handleStickyDateScrolled(int dy) {
        if (stickyDateChip != null) stickyDateChip.onScrolled(dy);
    }

    private void handleStickyDateStateChanged(int newState) {
        if (stickyDateChip != null) stickyDateChip.onScrollStateChanged(newState);
    }

    private com.callx.app.chat.performance.ChatJankMonitor jankMonitor;

    private AdaptiveChatScrollPolicy messageScrollPolicy() {
        if (messageScrollPolicy == null) {
            messageScrollPolicy = new AdaptiveChatScrollPolicy(this);
        }
        return messageScrollPolicy;
    }

    /**
     * Applies the small RecyclerView-side part of the adaptive budget on
     * state transitions. Layout-space calculation reads the same policy live,
     * while these two setters are intentionally skipped when their value did
     * not change.
     */
    private void applyAdaptiveMessageRecyclerBudget(int scrollState, int flingVelocity) {
        if (binding == null || binding.rvMessages == null) return;
        // v612: debug-only JankStats; null in release builds. Piggybacks on this existing
        // per-scroll-state-change hook instead of adding another RecyclerView listener.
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

    /**
     * PERF (scroll-listener consolidation): rv_messages previously had FOUR
     * separate RecyclerView.OnScrollListener instances registered on it —
     * layer-type toggle (setupPagingRecyclerView), header auto-hide
     * (now removed entirely — header is permanently fixed at the top),
     * sticky date chip (setupStickyDateHeader), and bottom/FAB-tracking +
     * Glide pause-resume + presence-publish (setupFabBackToLatest) — each
     * an independent object RecyclerView invoked on every single scroll
     * frame. The remaining three are combined into ONE listener here,
     * registered once every chat open, so a scroll frame does one dispatch
     * instead of three; each original behavior is preserved unchanged in
     * its own handle*() method, still individually null/flag-guarded
     * exactly as it was before.
     *
     * The adaptive ChatMediaPreloader is intentionally separate: it owns
     * bounded media look-ahead and is not part of this UI-state listener.
     *
     * Must run after setupPagingRecyclerView()/setupFabBackToLatest()/
     * setupStickyDateHeader() so every field each handler touches
     * (pagingAdapter, hideStickyDateHeaderRunnable, etc.) is already
     * initialized.
     */
    private void attachUnifiedMessagesScrollListener() {
        if (binding.rvMessages == null) return;
        binding.rvMessages.addOnScrollListener(new RecyclerView.OnScrollListener() {
            // PERF ADV #4: velocity tracking for MessagePagingAdapter's
            // link-preview thumbnail prefetch — same technique CallsFragment
            // uses for CallAvatarBinder.prefetch() (elapsed-time-delta over
            // dy). Local to this listener instance; one chat screen only.
            private long lastLinkPreviewPrefetchTimeMs = 0L;

            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                handleStickyDateScrolled(dy);
                // PERF (v911): onScrolled fires EVERY frame and three handlers below each used to
                // call lm.findLastVisibleItemPosition() themselves (a child-view scan each time,
                // + a 4th scan for findFirstVisible inside the anchor capture). The visible
                // tail position cannot change between these handlers (none of them scroll or
                // lay out), so it is read ONCE here and passed down. Pure refactor: same
                // values, same order, same behaviour — just 1 scan instead of 3.
                RecyclerView.LayoutManager frameLm = rv.getLayoutManager();
                final int frameLast = (frameLm instanceof LinearLayoutManager)
                        ? ((LinearLayoutManager) frameLm).findLastVisibleItemPosition()
                        : RecyclerView.NO_POSITION;
                handleBottomTrackingScrolled(rv, dy, frameLast);
                captureHistoryViewportAnchor(rv, frameLast);
                handleLinkPreviewPrefetch(rv, dy, frameLast);
            }

            @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                com.callx.app.debug.BubblePerfStats.setScrollState(newState);   // v935: perf report fling/idle split
                handleLayerTypeStateChanged(rv, newState);
                handleStickyDateStateChanged(newState);
                handleGlideAndPresenceStateChanged(rv, newState);
            }

            private void handleLinkPreviewPrefetch(@NonNull RecyclerView rv, int dy, int lastVisible) {
                if (pagingAdapter == null) return;
                // lastVisible is supplied by onScrolled() (shared scan) — see PERF (v911) there.
                if (lastVisible < 0) return;
                long now = android.os.SystemClock.elapsedRealtime();
                long dt = lastLinkPreviewPrefetchTimeMs == 0L ? 0L : (now - lastLinkPreviewPrefetchTimeMs);
                float velocity = (dt > 0) ? Math.abs(dy) / (float) dt : 0f;
                lastLinkPreviewPrefetchTimeMs = now;
                pagingAdapter.prefetchLinkPreviews(ChatActivity.this, lastVisible + 1, velocity);
            }
        });
    }

    /**
     * Remembers the real message currently at the top of the viewport while
     * the user is reading history. This is deliberately captured continuously
     * rather than only when the mediator starts: the mediator runs off the UI
     * thread and the Room insert can invalidate Paging very quickly.
     */
    private void captureHistoryViewportAnchor(@NonNull RecyclerView rv, int last) {
        if (pagingAdapter == null || isUserAtBottom || historyViewportRestoreRequested) return;
        RecyclerView.LayoutManager raw = rv.getLayoutManager();
        if (!(raw instanceof LinearLayoutManager)) return;
        LinearLayoutManager lm = (LinearLayoutManager) raw;
        // PERF (v911): `last` is the shared per-frame scan from onScrolled(). `first` is still
        // read here (and ONLY here, and only when the user is scrolled up) so the at-bottom
        // frames never pay for it. Anchor semantics are unchanged: still captured every frame.
        int first = lm.findFirstVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return;

        for (int position = first; position <= last; position++) {
            Message message = pagingAdapter.peek(position);
            if (message == null || message.timestamp == null
                    || "date_separator".equals(message.type)) {
                continue;
            }
            String id = message.id != null ? message.id : message.messageId;
            View itemView = lm.findViewByPosition(position);
            if (id == null || itemView == null) continue;

            historyViewportAnchorId = id;
            historyViewportAnchorTimestamp = message.timestamp;
            historyViewportTopOffset = lm.getDecoratedTop(itemView);
            return;
        }
    }

    /**
     * Called by MessageRemoteMediator before the older Firebase page starts.
     * It only touches volatile state, so it is safe even though the mediator
     * invokes it from its Rx/IO chain.
     */
    private void onHistoryPrependStarted() {
        historyPrependInProgress = true;
        historyRoomInvalidated = false;
        if (historyViewportAnchorId != null && !isUserAtBottom) {
            historyViewportRestoreRequested = true;
            historyViewportRestoreAttempts = 0;
        }
    }

    private void onHistoryPageInserted() {
        // Room's table-wide invalidation observer was intentionally removed:
        // it refreshed this chat for writes belonging to every other chat.
        // The mediator knows this page belongs to this chat, so invalidate
        // only the currently visible chat source explicitly.
        historyRoomInvalidated = true;
        com.callx.app.db.paging.MessageKeysetPagingSource src = currentKeysetSource;
        if (src != null) src.invalidate();
    }

    private void onHistoryPrependFinished(int insertedCount) {
        // If Firebase had no more rows (or returned an error) there may be no
        // Room invalidation to complete the normal restore path. Clear the
        // guard so a later ordinary message write is not treated as history.
        // For insertedCount > 0 we intentionally wait for Room's actual
        // invalidation callback; it can be dispatched slightly after the
        // repository Single emits.
        if (insertedCount <= 0 && !historyRoomInvalidated) {
            historyPrependInProgress = false;
            historyViewportRestoreRequested = false;
            historyViewportRestoreAttempts = 0;
        }
    }

    /**
     * Paging's diff normally preserves an item's position, but a custom
     * keyset source can refresh before Paging has an anchorPosition. Restore
     * the exact message/offset once the new generation is applied so a
     * history prepend never falls through to the bottom of the chat.
     */
    private void restoreHistoryViewport() {
        if (!historyViewportRestoreRequested || binding == null || pagingAdapter == null) return;
        LinearLayoutManager lm = (LinearLayoutManager) binding.rvMessages.getLayoutManager();
        if (lm == null) return;

        int target = RecyclerView.NO_POSITION;
        for (int i = 0; i < pagingAdapter.getItemCount(); i++) {
            Message message = pagingAdapter.peek(i);
            if (message == null || "date_separator".equals(message.type)) continue;
            String id = message.id != null ? message.id : message.messageId;
            if (historyViewportAnchorId.equals(id)) {
                target = i;
                break;
            }
        }

        if (target != RecyclerView.NO_POSITION) {
            lm.scrollToPositionWithOffset(target, historyViewportTopOffset);
            historyViewportRestoreRequested = false;
            historyPrependInProgress = false;
            historyRoomInvalidated = false;
            historyViewportRestoreAttempts = 0;
            return;
        }

        // The transform/differ can take one extra frame to expose the mapped
        // item. Retry briefly rather than snapping to the tail or abandoning
        // the user's position.
        if (++historyViewportRestoreAttempts < 4) {
            binding.rvMessages.postDelayed(this::restoreHistoryViewport, 32L);
        } else {
            historyViewportRestoreRequested = false;
            historyPrependInProgress = false;
            historyRoomInvalidated = false;
            historyViewportRestoreAttempts = 0;
        }
    }

    private void handleLayerTypeStateChanged(@NonNull RecyclerView rv, int newState) {
        // v1596: no HARDWARE layer on the list while scrolling. Rows move every frame, so the
        // layer was redrawn and then composited again: extra GPU work. Bubbles keep their own RenderNodes.
        if (newState == RecyclerView.SCROLL_STATE_IDLE) {
            isBoostedUserFlingActive = false;
        }
    }

    /**
     * Reads the date of whatever message is currently topmost on screen and
     * updates the sticky chip's text if it changed.
     *
     * Fast paths, checked in order:
     *  - position unchanged since last tick -> return immediately, no
     *    peek(), no LayoutManager call beyond findFirstVisibleItemPosition
     *    (itself O(1) on LinearLayoutManager).
     *  - position changed but still the same calendar day -> reuse the
     *    cached label string, skip formatPagingDateLabel()'s allocations
     *    entirely.
     *  - genuinely new day -> pay for one Calendar/SimpleDateFormat pass,
     *    cache the result for subsequent same-day ticks.
     */
    /** True if a fresh latest page is being loaded (window does not end at the newest message). */
    private boolean reloadLatestIfNeeded() {
        if (!tailLoaded) {
            openWindowed = true;
            tailLoaded = true;            // one reload per send/tap
            currentKeysetSource = null;   // do not seed the new source with the history anchor
        }
        return exitOpenWindow();
    }

    /** Live incoming message that is newer than anything seen but outside the loaded window. */
    private void noteMessageBeyondWindow(Message m) {
        if (tailLoaded || m.senderId == null || m.senderId.equals(currentUid) || m.timestamp == null
                || !isUnreadIncomingMessageRow(m)
                || m.timestamp <= Math.max(newestSeenTs, screenOpenedAtMs)) return;
        newestSeenTs = m.timestamp;
        liveCountedTs = m.timestamp;
        pendingNewMsgCount++;
        updateNewMessagesIndicator(pendingNewMsgCount);
    }

    private void setupFabBackToLatest() {
        if (binding.fabBackToLatest == null) return;
        pagingAdapter.addOnPagesUpdatedListener(() -> {
            final int n = pagingAdapter.getItemCount();
            if (tailLoaded && n > 0) {
                final Message last = pagingAdapter.peek(n - 1);
                if (last != null && last.timestamp != null) newestSeenTs = Math.max(newestSeenTs, last.timestamp);
            }
            return kotlin.Unit.INSTANCE;
        });
        pagingAdapter.addLoadStateListener(states -> {
            if (currentKeysetSource != null   // static warm-cache pages say nothing about the tail
                    && !(states.getSource().getRefresh() instanceof androidx.paging.LoadState.Loading)) {
                tailLoaded = states.getSource().getAppend().getEndOfPaginationReached();
            }
            return null;
        });

        // POLISH #3/#7: keep FAB + chip centred and anchored above the input stack.
        anchorScrollIndicatorsToInputStack();

        // "Back to latest" FAB — also clears the new-messages indicator
        binding.fabBackToLatest.setOnClickListener(v -> {
            pendingNewMsgCount = 0;
            hideNewMessagesIndicator();
            int last = reloadLatestIfNeeded() ? -1 : pagingAdapter.getItemCount() - 1;
            if (last >= 0) {
                // scrollToPositionWithOffset(pos, 0) anchors the target item flush at the
                // top of the viewport instantly — no animation, no jank, no mid-scroll
                // layout invalidations. smoothScrollToPosition() was visually janky when
                // the user was far from the bottom (list flew past many items).
                ((LinearLayoutManager) binding.rvMessages.getLayoutManager())
                        .scrollToPositionWithOffset(last, 0);
            }
            MessageHighlightAnimator.hideIndicator(binding.fabBackToLatest);
        });

        // "↓ N new messages" indicator chip — tapping scrolls to bottom
        if (binding.tvNewMessagesIndicator != null) {
            binding.tvNewMessagesIndicator.setOnClickListener(v -> {
                pendingNewMsgCount = 0;
                hideNewMessagesIndicator();
                int last = reloadLatestIfNeeded() ? -1 : pagingAdapter.getItemCount() - 1;
                if (last >= 0) {
                    ((LinearLayoutManager) binding.rvMessages.getLayoutManager())
                            .scrollToPositionWithOffset(last, 0);
                }
                MessageHighlightAnimator.hideIndicator(binding.fabBackToLatest);
            });
        }

        // PERF: adaptive ChatMediaPreloader is the single media look-ahead
        // path. Keeping a second fixed Glide preloader here used to stack
        // another five requests on top of the 14-item chat window.
        // The bottom/FAB-tracking + Glide pause/resume + presence-publish logic
        // below moved into
        // handleBottomTrackingScrolled() / handleGlideAndPresenceStateChanged(),
        // invoked from the single unified listener — see
        // attachUnifiedMessagesScrollListener()'s doc.
    }

    /**
     * POLISH #7 (+ #3): positions the scroll-to-latest FAB and the "new messages" chip
     * relative to the REAL height of ll_floating_bottom_stack instead of fixed 84dp/132dp
     * margins.
     *
     * Why: the stack contains the input capsule, and can also contain the reply bar,
     * link preview, block banner or a multi-line (taller) input. With fixed margins the
     * FAB used to end up UNDER the capsule in those cases. Now every time the stack's
     * height changes we recompute:
     *   FAB bottom margin  = stackHeight + 12dp
     *   chip lift          = same as FAB (chip sits bottom-right, FAB stays centred)
     * Both are horizontally centred (layout_gravity in XML), so they form one tidy column.
     */
    /** Extra px the floating strips are lifted above their XML baseline (see anchorScrollIndicatorsToInputStack). */
    private int inputStackExtraLiftPx = 0;

    /** Lift (px) currently applied to the FAB / new-messages chip above the input stack. */
    private float fabLiftPx = 0f;
    /** Keyboard shift (px) currently applied by the fast IME path (0 outside a keyboard animation). */
    private int imeShiftPx = 0;

    /**
     * v1415: keyboard open/close without per-frame relayout. While the keyboard animates, the bottom-anchored
     * content (list, input stack, FAB/chip, strips) is moved with translationY only; the real padding change
     * (one relayout) happens once at the start (closing) or end (opening) — see
     * ImmersiveModeUtils.applyImeBottomPaddingAnimated(View, ImeShiftHost). Falls back to the per-frame padding
     * path whenever something that is NOT shifted could visibly disagree with the layout (wallpaper, shimmer,
     * empty-chat state, list not shown yet).
     */
    private final com.callx.app.utils.ImmersiveModeUtils.ImeShiftHost imeShiftHost =
            new com.callx.app.utils.ImmersiveModeUtils.ImeShiftHost() {
                @Override public boolean canShift() {
                    if (binding == null || isFinishing() || isDestroyed()) return false;
                    if (binding.rvMessages.getVisibility() != View.VISIBLE) return false;
                    if (binding.shimmerContainer != null && binding.shimmerContainer.getVisibility() == View.VISIBLE) return false;
                    final View root = binding.getRoot();
                    // v1418: views come from the binding / a one-time cache instead of 2 findViewById per keyboard animation.
                    final View wall = binding.ivChatWallpaper;
                    if (wall != null && wall.getVisibility() == View.VISIBLE && !wallpaperPinnedForShift(root, wall)) return false;
                    // emptyChatView is the existing field, assigned when the empty-state ViewStub is inflated.
                    return emptyChatView == null || emptyChatView.getVisibility() != View.VISIBLE;
                }
                @Override public void onShift(int shiftPx) { applyImeShift(shiftPx); }
            };

    /**
     * v1418: the wallpaper used to force the slow per-frame keyboard path (it is match_parent inside the padded root,
     * so the keyboard's final padding would re-scale its centerCrop). With a FIXED height equal to the keyboard-closed
     * size it ignores the padding change (the root clips it to the padded area), so the translate-only path is safe.
     * The first keyboard animation after the wallpaper appears pins it (one same-size relayout) and still takes the
     * old path; later ones are fast. A stale pin (rotation / insets change) is detected while the keyboard is closed.
     */
    private boolean wallpaperPinnedForShift(View root, View wall) {
        return com.callx.app.utils.ImmersiveModeUtils.wallpaperPinnedForShift(root, wall);   // v1447: shared helper
    }

    private void applyImeShift(int shiftPx) {
        if (binding == null) return;
        imeShiftPx = shiftPx;
        final float s = -shiftPx;
        binding.rvMessages.setTranslationY(s);
        binding.llFloatingBottomStack.setTranslationY(s);
        binding.fabBackToLatest.setTranslationY(-fabLiftPx + s);
        if (binding.tvNewMessagesIndicator != null) binding.tvNewMessagesIndicator.setTranslationY(-fabLiftPx + s);
        final float strip = -inputStackExtraLiftPx + s;
        if (binding.llTypingStrip != null) binding.llTypingStrip.setTranslationY(strip);
        if (binding.llLiveTypingPreview != null) binding.llLiveTypingPreview.setTranslationY(strip);
        final View voice = voiceStrip();
        if (voice != null) voice.setTranslationY(strip);
    }


    /** v1485: stack height BEFORE the layout change being applied (0 = first layout -> no rise animation). */
    private int lastStackOldH = 0;

    private void anchorScrollIndicatorsToInputStack() {
        final View stack = binding.llFloatingBottomStack;
        final View fab   = binding.fabBackToLatest;
        final View chip  = binding.tvNewMessagesIndicator;
        if (stack == null || fab == null) return;

        // PERF #2: we move the FAB/chip with setTranslationY(), NOT with bottomMargin.
        // A margin change = setLayoutParams() = requestLayout() on the parent FrameLayout,
        // which re-measures the whole chat area (RecyclerView included) every time the input
        // stack grows/shrinks (typing multi-line, reply bar open ...). translationY is a
        // RenderNode property: no measure, no layout, no display-list re-record — the GPU just
        // draws the same recorded view at a new offset. The XML bottom margins are therefore 0
        // (the views sit at the very bottom) and the translation lifts them above the stack.
        // v1414 FIX (messages hiding behind the input bar): rv_messages used to keep a FIXED 76dp bottom
        // padding while the stack is wrap_content and grows with multi-line text / reply bar / pending media /
        // link preview / block banner / char counter — so the newest bubbles slid UNDER the capsule. The list's
        // bottom padding (and the typing / live-typing / voice strips that sit above the stack) now follow the
        // stack's REAL height. LinearLayoutManager (stackFromEnd) already keeps the bottom item pinned when its
        // available space changes, so no extra scroll call is needed. Runs only when the HEIGHT changes.
        final View rv = binding.rvMessages;
        final int baseLiftPx = dp(76);                       // the old fixed XML value = single-row stack + gap
        final Runnable apply = () -> {
            if (binding == null) return;
            int stackH = stack.getHeight();
            if (stackH <= 0) return; // not laid out yet — views are INVISIBLE anyway
            float fabLift = stackH + dp(12);
            fabLiftPx = fabLift;
            fab.setTranslationY(-fabLift - imeShiftPx);
            if (chip != null) {
                // Chip lives at the bottom-RIGHT (layout_gravity bottom|end) on the same row
                // as the FAB; it only needs the same lift above the input stack.
                chip.setTranslationY(-fabLift - imeShiftPx);
            }
            final int wantPad = com.callx.app.chat.ui.InputStackListSync
                    .wantPadding(stack, baseLiftPx, stackH, dp(6));
            if (rv != null && rv.getPaddingBottom() != wantPad) {
                final int oldPad = rv.getPaddingBottom();
                if (!isUserAtBottom && lastStackOldH > 0) com.callx.app.chat.ui.InputStackListSync.keepRows(binding.rvMessages);
                rv.setPadding(rv.getPaddingLeft(), rv.getPaddingTop(), rv.getPaddingRight(), wantPad);
                // v1485: grow = list rises WITH the capsule's reveal spring (was: list jumped, capsule followed ~250ms later)
                if (isUserAtBottom && !isUserTouchOnMessages && lastStackOldH > 0) {   // v1525: grow and shrink
                    com.callx.app.chat.ui.InputStackListSync.rise(binding.rvMessages, wantPad - oldPad);
                }
                if (isUserAtBottom) scheduleTailSnap(0);   // v1417: keep the newest row clear of the resized stack
            }
            // Strips whose XML bottom margin is the old fixed 76dp/126dp: lift only by the EXTRA height
            // (translationY = no layout pass, same trick as the FAB above).
            inputStackExtraLiftPx = wantPad - baseLiftPx;
            final float lift = -inputStackExtraLiftPx - imeShiftPx;
            if (binding.llTypingStrip != null) binding.llTypingStrip.setTranslationY(lift);
            if (binding.llLiveTypingPreview != null) binding.llLiveTypingPreview.setTranslationY(lift);
            final View voice = voiceStrip();
            if (voice != null) voice.setTranslationY(lift);
        };
        if (binding.stubVoiceRecordingStrip != null) {
            // Lazily inflated strip (see layout_voice_recording_strip): give it the current lift the moment it appears.
            binding.stubVoiceRecordingStrip.setOnInflateListener(
                    (s, inflated) -> { voiceStripView = inflated; inflated.setTranslationY(-inputStackExtraLiftPx - imeShiftPx); });
        }

        stack.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            // Only the HEIGHT matters; ignore pure position shifts (keyboard open/close).
            if ((b - t) != (ob - ot)) { lastStackOldH = ob - ot; apply.run(); }
        });
        // Initial pass (the stack may already be laid out when this runs).
        stack.post(apply);
    }

    private void handleBottomTrackingScrolled(@NonNull RecyclerView rv, int dy, int lastVis) {
        // lastVis = shared per-frame scan from onScrolled() (PERF v911) — no own scan here.
        if (rv.getLayoutManager() == null) return;
        int total   = pagingAdapter.getItemCount();
        boolean atBottom = tailLoaded && lastVis >= total - 3;
        isUserAtBottom = atBottom && !openWindowed; // window end is not the chat's end
        if (atBottom) {
            if (unreadDividerInserted && !unreadDividerRetired) maybeRetireUnreadDivider(rv);
            if (!historyPrependInProgress) {
                historyViewportAnchorId = null;
                historyViewportRestoreRequested = false;
                historyViewportRestoreAttempts = 0;
            }
            // User reached (or is at) the bottom:
            //   • reset pending counter
            //   • hide the "new messages" indicator
            //   • hide the FAB
            // PERF: onScrolled fires every frame; when nothing is pending and both
            // indicators are already hidden there is nothing to reset.
            if (pendingNewMsgCount != 0
                    || binding.fabBackToLatest.getVisibility() == View.VISIBLE
                    || binding.tvNewMessagesIndicator.getVisibility() == View.VISIBLE) {
                pendingNewMsgCount = 0;
                hideNewMessagesIndicator();
                MessageHighlightAnimator.hideIndicator(binding.fabBackToLatest);
            }
        } else if (dy < 0) {
            // User is scrolling UP away from the bottom.
            // POLISH #4: do NOT show the FAB for a tiny nudge. Only once the user is
            // far enough from the newest message (about half a screen, or many items).
            // (The "new messages" chip is separate: it only appears when new msgs arrive.)
            // NOTE: we deliberately do not hide the FAB again between "half a screen" and
            // "3 items" — it is still hidden when the user reaches the bottom (branch above),
            // and hiding here could wrongly dismiss the FAB that jump-to-original-message
            // shows on purpose.
            //
            // PERF #1 (per-frame hot path — onScrolled fires every frame):
            //   a) FAB already up (or fading in) -> nothing to decide, return immediately.
            //      The 3 computeVerticalScroll*() calls below each walk the visible children,
            //      so doing them every frame while the FAB is ALREADY visible was pure waste.
            //   b) FAB not up yet -> evaluate at most once per FAB_CHECK_INTERVAL_MS, not
            //      every frame; a human can't tell a 60ms delay on a half-screen threshold.
            if (MessageHighlightAnimator.isShowing(binding.fabBackToLatest)) return;
            long nowMs = android.os.SystemClock.uptimeMillis();
            if (nowMs - lastFabCheckUptimeMs < FAB_CHECK_INTERVAL_MS) return;
            lastFabCheckUptimeMs = nowMs;

            // Cheap item-count test first (no scroll maths at all when it already passes).
            boolean farEnoughItems = !tailLoaded || (total - 1 - lastVis) >= FAB_SHOW_MIN_ITEMS_FROM_TAIL;
            boolean farEnoughPx = false;
            if (!farEnoughItems) {
                int range  = rv.computeVerticalScrollRange();
                int offset = rv.computeVerticalScrollOffset();
                int extent = rv.computeVerticalScrollExtent();
                int distanceFromBottomPx = Math.max(0, range - offset - extent);
                farEnoughPx = distanceFromBottomPx
                        >= (int) (rv.getHeight() * FAB_SHOW_MIN_DISTANCE_VIEWPORT_FRACTION);
            }
            if (farEnoughPx || farEnoughItems) {
                MessageHighlightAnimator.showIndicator(binding.fabBackToLatest);
            }
        }
    }

    private void handleGlideAndPresenceStateChanged(@NonNull RecyclerView rv, int newState) {
        // FIX (crash): RecyclerView.onDetachedFromWindow() calls
        // stopScroll(), which fires this listener with newState=IDLE
        // even during activity teardown (e.g. handleDestroyActivity
        // → removeViewImmediate → dispatchDetachedFromWindow) — by
        // then the Activity is already destroyed and Glide.with()
        // throws IllegalArgumentException("cannot start a load for a
        // destroyed activity"). Same guard already used everywhere
        // else in this class before touching Glide/UI post-teardown.
        if (isFinishing() || isDestroyed()) return;
        int flingVelocity = 0;
        if (rv instanceof com.callx.app.chat.performance.FastFlingRecyclerView) {
            flingVelocity = Math.abs(((com.callx.app.chat.performance.FastFlingRecyclerView) rv)
                    .getLastFlingVelocityY());
        }
        applyAdaptiveMessageRecyclerBudget(newState, flingVelocity);
        // PERF: Glide pause/resume — during a fast fling, pausing Glide stops
        // it from starting new image-decode tasks for off-screen items that
        // will scroll past before they're needed. Resuming on idle/settling
        // lets it catch up with whatever is now actually visible.
        // This mirrors WhatsApp's image-loading strategy.
        // PERF FIX: Glide pause/resume strategy.
        // OLD: pause on SETTLING, resume on DRAGGING — wrong because
        //   DRAGGING includes fast finger swipes, resuming Glide while
        //   the list is still moving causes mid-fling image decodes.
        // NEW: pause on SETTLING (fling) AND DRAGGING (while finger
        //   moves), resume ONLY on IDLE (list fully stopped).
        //   This mirrors Glide's own RecyclerViewPreloader recommendation.
        // FLICKER/JUNK FIX (image bubbles, post-send): same root cause
        // as the LAYER_TYPE_HARDWARE fix above — this used to pause on
        // ANY SETTLING, including the short programmatic
        // smoothScrollBy() reveal fired from onItemRangeInserted()
        // when OUR OWN new message (text or media) auto-scrolls the
        // list to the bottom while already at the tail. That
        // pendingAutoScrollRunnable settle is exactly the "naya
        // message send karne par upar ke image messages flicker/
        // rebuild" report: pauseRequestsRecursive() froze any image
        // bubble bind that happened to land in the same frame as that
        // settle (a row reattached/rebound by the layout pass the
        // insert triggers) mid-load, holding it on the skeleton
        // placeholder — invisible for text bubbles (no async load),
        // very visible for image ones — until resumeRequestsRecursive()
        // finally ran on IDLE moments later, popping the real thumbnail
        // in. A real user fling never had this problem because
        // isUserTouchOnMessages is true throughout it.
        // Fix: only pause for a genuine finger-driven drag/fling, same
        // gate already used for the hardware-layer switch above — the
        // short 1-2 row auto-scroll-to-bottom settle never needed
        // Glide paused in the first place.
        // v5 ULTRA-ADVANCED: same gap the hardware-layer fix (see
        // handleLayerTypeStateChanged) already closed, just for Glide's
        // decode pipeline instead of the GPU layer. isUserTouchOnMessages
        // flips false the instant the finger lifts, but TELEGRAM_FRICTION
        // (0.007, down from stock 0.015) now makes the list keep flinging
        // fast for well over a second after that. Gating on
        // isUserTouchOnMessages alone meant resumeRequestsRecursive() fired
        // right at finger-up and Glide started decoding every newly-visible
        // row WHILE the list was still racing past them — full-res decodes
        // for thumbnails visible for a couple of frames, thrown away and
        // immediately redone for the next row, repeated for the whole
        // low-friction tail of the glide. isBoostedUserFlingActive (set by
        // FastFlingRecyclerView.OnUserFlingListener, cleared on IDLE — see
        // its wiring above) keeps requests paused for that entire glide, so
        // decodes only happen once each, for the rows actually still on
        // screen when the list finally settles.
        if ((isUserTouchOnMessages || isBoostedUserFlingActive)
                && (newState == RecyclerView.SCROLL_STATE_SETTLING
                || newState == RecyclerView.SCROLL_STATE_DRAGGING)) {
            // Finger moving or list flinging — halt all pending decodes.
            com.bumptech.glide.Glide.with(ChatActivity.this).pauseRequestsRecursive();
            com.callx.app.utils.LinkPreviewFetcher.setScrolling(true);
        } else if (newState == RecyclerView.SCROLL_STATE_IDLE) {
            // List fully stopped — resume image loading for visible items.
            com.bumptech.glide.Glide.with(ChatActivity.this).resumeRequestsRecursive();
            com.callx.app.utils.LinkPreviewFetcher.setScrolling(false);
        }

        // TELEGRAM-STYLE SCROLL OPTIMIZATION: notify adapter of scroll state
        // so it can defer expensive operations during fling/drag
        if (pagingAdapter != null) {
            pagingAdapter.setRecyclerViewScrollState(newState);
        }

        if (newState != RecyclerView.SCROLL_STATE_IDLE) return;
        if (presenceController == null) return;
        LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
        if (lm == null) return;
        int pos = lm.findLastCompletelyVisibleItemPosition();
        if (pos < 0) pos = lm.findLastVisibleItemPosition();
        if (pos < 0 || pos >= pagingAdapter.getItemCount()) return;
        com.callx.app.models.Message m = pagingAdapter.peek(pos);
        if (m == null) return;
        String mid = m.messageId != null ? m.messageId : m.id;
        presenceController.publishViewingMessage(mid);
    }

    // ─────────────────────────────────────────────────────────────────────
    // MENU
    // ─────────────────────────────────────────────────────────────────────

    @Override public boolean onCreateOptionsMenu(android.view.Menu menu) {
        getMenuInflater().inflate(R.menu.chat_menu, menu); return true;
    }

    @Override public boolean onPrepareOptionsMenu(android.view.Menu menu) {
        MenuItem muteItem = menu.findItem(R.id.action_mute);
        if (muteItem != null) muteItem.setTitle(isMuted ? "\uD83D\uDD14 Unmute" : "\uD83D\uDD15 Mute");
        MenuItem editWp = menu.findItem(R.id.action_edit_wallpaper);
        if (editWp != null) editWp.setVisible(themeController.hasWallpaper());
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (handleMenuAction(item.getItemId())) return true;
        return super.onOptionsItemSelected(item);
    }

    /** v942: single action table shared by the ⋮ popup and the (legacy) options-menu path. */
    private boolean handleMenuAction(int id) {
        if (id == R.id.action_view_profile)          { openAvatarZoom();                          return true; }
        if (id == R.id.action_edit_profile)           { openEditProfile();                          return true; }
        if (id == R.id.action_starred) {
            getStarredController().openManageList();
            return true;
        }
        if (id == R.id.action_search)                { getSearchController().openSearch();             return true; }
        if (id == R.id.action_mute)                  { presenceController.toggleMute();           return true; }
        if (id == R.id.action_block)                 { getBlockController().confirmBlockUser();        return true; }
        if (id == R.id.action_clear_chat)            { confirmClearChat();                         return true; }
        if (id == R.id.action_chat_customization)    { themeController.showChatCustomizationMenu(); return true; }
        if (id == R.id.action_edit_wallpaper)        { themeController.openWallpaperEditor();      return true; }
        if (id == R.id.action_media_links_docs)      { openAllMediaLinksDocs();                   return true; }
        if (id == R.id.action_security)              { themeController.showChatSecuritySheet();   return true; }
        if (id == R.id.action_chat_privacy)          { themeController.showChatPrivacySheet();    return true; }
        if (id == R.id.action_export_chat)           { getExportController().showExportSheet();        return true; }
        if (id == R.id.action_chat_backup) {
            Intent bi = new Intent(this, ChatBackupActivity.class);
            bi.putExtra(ChatBackupActivity.EXTRA_CHAT_ID,   chatId);
            bi.putExtra(ChatBackupActivity.EXTRA_CHAT_NAME, partnerName);
            startActivity(bi);
            return true;
        }
        if (id == R.id.action_small_window)          { openSmallWindow();                          return true; }
        if (id == R.id.action_display_mode)          { showChatDisplayModePicker();                return true; }
        if (id == R.id.action_paging_debug_log)      { showPagingDebugLogDialog();                 return true; }
        if (id == R.id.action_bubble_perf)           { showBubblePerfDialog();                     return true; }
        return false;
    }

    // ─────────────────────────────────────────────────────────────────────
    // TEMPORARY: on-device viewer for the buffered "ChatPagingDebug" log
    // lines (send/scroll flicker investigation). No adb/computer needed —
    // open this, reproduce the flicker, tap Copy, paste wherever it needs
    // to go. Safe to delete this method + its menu item once the root
    // cause is confirmed fixed.
    // ─────────────────────────────────────────────────────────────────────
    /** v863: Start collecting -> use the chat -> reopen: shows numbers + Copy. */
    private void showBubblePerfDialog() {
        if (!com.callx.app.debug.BubblePerfStats.on && !com.callx.app.debug.BubblePerfStats.hasData()) {
            com.callx.app.debug.BubblePerfStats.setArmed(this, true);   // v1278: every next chat open auto-collects from onCreate
            com.callx.app.debug.BubblePerfStats.start(this);
            Toast.makeText(this, "Armed. Chat band karke dobara kholo (open ka data), scroll/play karo, phir menu > Bubble Perf > Copy.", Toast.LENGTH_LONG).show();
            return;
        }
        final String text = com.callx.app.debug.BubblePerfStats.report();
        final android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextSize(11f);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(tv);
        new android.app.AlertDialog.Builder(this)
                .setTitle("📊 Bubble Perf")
                .setView(scroll)
                .setPositiveButton("Copy", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("Bubble Perf", text));
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Restart", (d, w) -> {
                    com.callx.app.debug.BubblePerfStats.start(this);
                    Toast.makeText(this, "Restarted", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Disarm & Close", (d, w) -> {   // v1278: stop auto-collect on every open
                    com.callx.app.debug.BubblePerfStats.setArmed(this, false);
                    com.callx.app.debug.BubblePerfStats.stop(this);
                    Toast.makeText(this, "Disarmed", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private void showPagingDebugLogDialog() {
        String logText = "== CHAT OPEN TIMING ==\n"
                + com.callx.app.debug.OpenPerfLog.getAll()
                + "\n== PAGING DEBUG ==\n"
                + com.callx.app.debug.DebugLogBuffer.getAll();

        final android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(logText);
        tv.setTextIsSelectable(true);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextSize(11f);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(tv);

        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("🐞 Paging Debug Log (" + com.callx.app.debug.DebugLogBuffer.size() + " lines)")
                .setView(scroll)
                .setPositiveButton("Copy", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("ChatPagingDebug log",
                                com.callx.app.debug.OpenPerfLog.getAll() + "\n"
                                + com.callx.app.debug.DebugLogBuffer.getAll()));
                        Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Clear", (d, w) -> {
                    com.callx.app.debug.DebugLogBuffer.clear();
                    com.callx.app.debug.OpenPerfLog.clear();
                    Toast.makeText(this, "Log cleared", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .create();
        dialog.show();
    }

    // ─────────────────────────────────────────────────────────────────────
    // CHAT DISPLAY MODE (Immersive vs Normal) — mirrors Reels-tab toggle
    // ─────────────────────────────────────────────────────────────────────

    /** Applies the currently saved display mode (immersive or normal) to this window. */
    private void applyChatDisplayMode() {
        applyChatDisplayMode(false);
    }

    private void applyChatDisplayMode(boolean force) {
        boolean immersive = com.callx.app.utils.ChatDisplayModePrefs.isImmersiveMode(this);
        com.callx.app.utils.ImmersiveModeUtils.applyMode(this, immersive, force);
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

    // ─────────────────────────────────────────────────────────────────────
    // CLEAR CHAT
    // ─────────────────────────────────────────────────────────────────────

    private void confirmClearChat() {
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                "clear_chat", com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Clear chat?", "All messages will be deleted locally.",
                "Clear", () -> {
                    safeIoExecute(() -> db.messageDao().deleteAllForChat(chatId));
                    CacheManager.getInstance(this).invalidateMessages(chatId);
                    Toast.makeText(this, "Chat cleared", Toast.LENGTH_SHORT).show();
                },
                null, null,
                "Cancel");
    }

    // ─────────────────────────────────────────────────────────────────────
    // PERMISSIONS
    // ─────────────────────────────────────────────────────────────────────

    @Override
    public void onRequestPermissionsResult(int requestCode,
            @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if ((requestCode == ChatMediaController.REQ_CAMERA || requestCode == ChatMediaController.REQ_AUDIO)
                && grantResults.length > 0 && grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            com.callx.app.utils.PermissionSettingsDialog.showIfBlocked(this, permissions[0],
                    requestCode == ChatMediaController.REQ_CAMERA ? "Camera" : "Microphone");
        }
        if (requestCode == ChatMediaController.REQ_CAMERA
                && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            mediaController.launchCamera();
        }
        if (requestCode == ChatMediaController.REQ_AUDIO
                && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            mediaController.onAudioPermissionGranted();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (getContactShareController().handleResult(requestCode, resultCode, data)) return;
        if (getLocationShareController().handleResult(requestCode, resultCode, data)) return;
    }

    // ─────────────────────────────────────────────────────────────────────
    // UTILS
    // ─────────────────────────────────────────────────────────────────────

    private int dp(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density);
    }

    private String buildTypePreviewLocal(Message m) {
        if (m.type == null) return "[message]";
        switch (m.type) {
            case "image":  return "\uD83D\uDCF7 Photo";
            case "gif":    return "\uD83C\uDEDF\uFE0F GIF";
            case "sticker": return "\uD83C\uDFF7\uFE0F Sticker";
            case "video":  return "\uD83C\uDFAC Video";
            case "audio":  return com.callx.app.utils.AudioKind.isMusic("audio", m.wave, m.fileName)
                    ? "\uD83C\uDFB5 " + com.callx.app.utils.AudioKind.title(m.fileName) : "\uD83C\uDFA4 Voice message";
            case "file":   return "\uD83D\uDCCE " + (m.fileName != null ? m.fileName : "File");
            case "poll":   return "\uD83D\uDCCA " + (m.pollQuestion != null ? m.pollQuestion : "Poll");
            default:       return "[" + m.type + "]";
        }
    }
}
