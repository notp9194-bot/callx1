package com.callx.app;
import com.callx.app.utils.FirebaseUtils;

import android.app.Activity;
import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import com.callx.app.notifications.XNotificationWorker;
import com.callx.app.activities.AuthActivity;
import com.callx.app.activities.LockScreenActivity;
import com.callx.app.cache.CacheAnalytics;
import com.callx.app.cache.ReelCacheManager;
import com.callx.app.cache.XTweetCacheManager;
import com.callx.app.cache.UnifiedVideoCacheManager;
import com.callx.app.cache.StatusVideoCacheManager;
import com.callx.app.cache.CacheManager;
import com.callx.app.cache.NetworkCacheHelper;
import com.callx.app.cache.StatusCacheManager;
import com.callx.app.sync.SyncWorker;
import com.callx.app.utils.AppLockManager;
import com.callx.app.utils.Constants;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;
import androidx.work.Configuration;

// PERF FIX (cold start): implementing Configuration.Provider is what lets
// WorkManager 2.6+ initialize itself ON DEMAND — on whichever thread first
// calls WorkManager.getInstance(context) — instead of via the default
// androidx-startup ContentProvider, which runs synchronously on the MAIN
// THREAD before this class's own onCreate() ever executes (see the
// matching <provider tools:node="remove"> block in AndroidManifest.xml for
// the full explanation). Every WorkManager.getInstance()-triggering call in
// this app already happens off the cold-start critical path (the
// "app-init-bg" thread below, or a later user action), so this interface
// is the only piece needed to actually move that cost there too.
public class CallxApp extends Application implements Configuration.Provider {

    private static final long PROCESS_STARTED_AT = System.currentTimeMillis();

    private static final String TAG = "CallxApp";
    private static int    sActivityRefs = 0;
    private static String sMyPhotoUrl   = "";

    public static boolean isAppInForeground()  { return sActivityRefs > 0; }
    public static String  getMyPhotoUrlCached() { return sMyPhotoUrl; }

    // ──────────────────────────────────────────────────────────────
    // FIX #STARTUP: Heavy init ko background thread pe daala gaya hai.
    //
    // MAIN THREAD (instant, blocking nahi):
    //   - Activity lifecycle callbacks register (PresenceManager, foreground tracking)
    //   - Domain verification check (async internally)
    //
    // BACKGROUND THREAD (app-init-bg):
    //   - WorkManager workers schedule (v401 — see comment below)
    //   - Privacy settings sync to Firebase (v401)
    //   - Notification channels
    //   - Firebase persistence config
    //   - Photo URL cache
    //   - Cache system + SyncWorker
    //   - ExoPlayer disk cache (200MB)
    //   - ReelCacheManager (500MB)
    //   - XTweetCacheManager
    //   - StatusVideoCacheManager (200MB)
    //
    // Faida: ~300-600ms startup improvement on mid/low-end devices.
    // ──────────────────────────────────────────────────────────────
    @Override
    public void onCreate() {
        super.onCreate();
        com.callx.app.perf.MainThreadWatch.install(this);
        com.callx.app.utils.AppLockManager.warmUp(this);
        new Thread(() -> {
            try {
                com.callx.app.lock.ChatLockManager.getInstance(this).isLocked("");
                // loads the ICU date patterns that otherwise stall the first channel-list bind
                android.text.format.DateUtils.getRelativeTimeSpanString(System.currentTimeMillis() - 60_000L,
                        System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS,
                        android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE);
            } catch (Exception ignored) { }
        }, "startup-warm").start();
        try {
            android.content.IntentFilter tf = new android.content.IntentFilter();
            tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            tf.addAction(Intent.ACTION_TIME_CHANGED);
            tf.addAction(Intent.ACTION_LOCALE_CHANGED);
            registerReceiver(new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context c, Intent i) {
                    com.callx.app.utils.FastTime.invalidate();
                }
            }, tf);
        } catch (Throwable ignored) {}
        // Pay SimpleDateFormat/locale class-init off the main thread so the first list bind never hitches.
        new Thread(com.callx.app.utils.FastTime::prewarm, "FastTime-prewarm").start();
        com.callx.app.ui.NeonTheme.init(this);
        final Runnable themeWarm = () -> {
        if (com.callx.app.ui.NeonTheme.ON) { com.callx.app.ui.NeonBackground.prewarm(this); com.callx.app.ui.NeonDrawables.prewarm(this); com.callx.app.ui.NeonCardDrawable.prewarm(this); com.callx.app.conversation.canvas.ForwardNeonView.prewarm(this); }   // v1193/v1194/v1195
        else {
            // v1213: default theme — bake the hot XML drawables' ConstantStates off-thread (chips, search, badges, placeholders).
            com.callx.app.ui.DefaultDrawables.prewarm(this,
                    com.callx.app.R.drawable.bg_search_bar, com.callx.app.R.drawable.bg_calls_chip,
                    com.callx.app.R.drawable.chip_unselected, com.callx.app.R.drawable.chip_selected,
                    com.callx.app.R.drawable.bg_chat_chip, com.callx.app.R.drawable.bg_folder_tab_unselected,
                    com.callx.app.R.drawable.bg_unread_badge, com.callx.app.R.drawable.ic_person,
                    com.callx.app.R.drawable.ic_phone, com.callx.app.R.drawable.ic_video_call,
                    // v1219: status ring / hidden tile / search field / FAB add icon (no ?attr inside, safe on the app context)
                    com.callx.app.core.R.drawable.bg_search_field, com.callx.app.core.R.drawable.circle_status_seen_thin,
                    com.callx.app.core.R.drawable.ic_eye_off, com.callx.app.R.drawable.ic_status_add);
            // v1223: rasterize the first-paint icons (toolbar, FAB per tab, chat search, call-row phone, status add) into the shared
            // NeonIconCache off the main thread, so MainActivity/ChatsFragment/rows just pick up ready bitmaps.
            final android.content.Context iconCtx = this;
            final Thread iconWarm = new Thread(() -> {
                try {
                    final android.content.res.Resources r = iconCtx.getResources();
                    final float d = r.getDisplayMetrics().density;
                    final int p24 = Math.round(24f * d), p20 = Math.round(20f * d), p16 = Math.round(16f * d);
                    final int primary = androidx.core.content.ContextCompat.getColor(iconCtx, com.callx.app.R.color.text_primary);
                    final int secondary = androidx.core.content.ContextCompat.getColor(iconCtx, com.callx.app.R.color.text_secondary);
                    final int white = 0xFFFFFFFF;
                    final int[][] jobs = {
                        {com.callx.app.core.R.drawable.ic_search, p24, primary},
                        {com.callx.app.R.drawable.ic_notifications, p24, primary},
                        {com.callx.app.R.drawable.ic_more_vert_toolbar, p24, primary},
                        {com.callx.app.R.drawable.ic_status_add, p24, white},
                        {com.callx.app.R.drawable.ic_camera, p24, white},
                        {com.callx.app.R.drawable.ic_add_reels, p24, white},
                        {com.callx.app.R.drawable.ic_phone, p24, white},
                        {com.callx.app.core.R.drawable.ic_search, p20, secondary},
                        {com.callx.app.core.R.drawable.ic_close, p20, secondary},
                        {com.callx.app.core.R.drawable.ic_phone, p24, secondary},
                        {android.R.drawable.ic_input_add, p16, white},
                    };
                    for (int[] j : jobs) {
                        try { com.callx.app.ui.NeonIconCache.get(iconCtx, j[0], j[1], j[2]); } catch (Throwable ignored) { }
                    }
                } catch (Throwable ignored) { }
            }, "DefaultIcons-prewarm");
            iconWarm.setPriority(Thread.MIN_PRIORITY);
            iconWarm.start();
        }
        };
        runWhenUiNeeded(themeWarm);
        com.callx.app.debug.TabOpenPerfLog.mark("CallxApp.onCreate start");
        // v803: cheap static assign so deferred video-cache init can be triggered lazily by any caller.
        UnifiedVideoCacheManager.registerAppContext(this);

        // "Just watched" reels-grid overlay is scoped to the CURRENT app
        // session (see AppSessionTracker + UserReelsActivity#loadWatchedReelIds
        // in feature-reels) — touching it here, first thing, forces its
        // session-start timestamp to be captured at actual process start
        // instead of lazily whenever the Reels tab first happens to load.
        com.callx.app.utils.AppSessionTracker.getSessionStartMs();

        // v929: load the user's bubble colours off the main thread so the first chat bubble bind never
        // touches SharedPreferences (disk). ensureLoaded() is idempotent + thread-safe.
        final Runnable chatWarm = () -> {
        new Thread(() -> {
            com.callx.app.utils.BubbleColorStore.ensureLoaded(this);
            // v930: custom colour saved -> build tick bitmaps now (off main), not at the first chat draw
            if (com.callx.app.utils.BubbleColorStore.isCustom()) {
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.prewarmBubbleColorsNow(this);
            }
        }, "bubble-color-preload").start();

        // v1388: chat input bar warm-up OFF the main thread: the 5 mic/send/attach/camera/schedule icons into
        // IconTintCache + the voice-use flag, so the first chat open of the process does 5 cache hits instead of
        // 5 vector-drawable tint+draw passes on the UI thread.
        final Thread inputWarm = new Thread(() -> com.callx.app.chat.ui.ChatInputPrewarm.run(this), "chat-input-prewarm");
        inputWarm.setPriority(Thread.MIN_PRIORITY + 1);
        inputWarm.start();
        };
        runWhenUiNeeded(chatWarm);


        // FIX (cold-start priority queue): marks process-start time so
        // AvatarBinderCore#prefetch can stagger its LOW-priority
        // scroll-ahead work for the next couple seconds instead of letting
        // it compete with the visible screen's own HIGH-priority avatar
        // binds during the exact window first-paint matters most. Released
        // by markFirstScreenPainted() below (first Activity resume) or its
        // own safety-ceiling timeout — see AvatarColdStartQueue.
        com.callx.app.cache.AvatarColdStartQueue.onProcessStart();
        com.callx.app.debug.TabOpenPerfLog.mark("app: tracker/avatarQueue done");

        // PERF: warm up ProcessCameraProvider now instead of paying its
        // ~100-300ms cold-resolve cost the first time a camera screen opens
        // (chat's in-app camera, reels' camera, status camera, etc.) — see
        // CameraProviderCache for details. Fire-and-forget: kicks off
        // CameraX's internal binder setup on a background thread inside
        // CameraX itself, doesn't block this onCreate().
        // (CameraProviderCache.warmUp moved to deferred init — v803)

        // PERF (advance #1): ThumbHashPlaceholder disk-persist. Reloads the
        // most-recently-used decoded chat-media placeholders from the new
        // Room-backed L2 cache straight into ThumbHashPlaceholder's L1
        // LruCache(50), on a background thread, so this cold app start
        // doesn't need to re-run ThumbHash.decode() once ChatActivity's
        // RecyclerView starts binding rows.
        // (ThumbHashPlaceholder.warmUpFromDisk moved to deferred init — v803)

        // PERF/UX (EmojiCompat): render emoji from a bitmap font instead of
        // the OEM system font — identical look across devices, and
        // MessageBubbleCanvasView's StaticLayout skips per-cluster
        // font-fallback shaping for emoji once this is ready.
        //
        // No manual init call needed here: androidx.emoji2 self-registers
        // an androidx.startup Initializer (EmojiCompatInitializer) that
        // runs automatically at process start and configures the
        // downloadable-font provider on its own — no FontRequest/cert
        // boilerplate for this app to get right. It fetches the font via
        // Play Services on first use (cached by it afterwards), so no font
        // bytes are bundled in the APK. If Play Services or the provider
        // is ever unavailable, EmojiCompat just never becomes ready and
        // MessageBubbleCanvasView's isEmojiCompatReady() check (see that
        // file) skips processing — plain system emoji render, no crash.

        // ── CRASH CAPTURE: on-device crash trace (no adb/logcat needed) ────
        // Registered first so it wraps every subsequent line in onCreate too.
        // On any uncaught exception anywhere in the app: saves the full
        // stack trace to files/last_crash.txt AND launches CrashReportActivity
        // so the trace can be read/copied straight off the crashed screen.
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                java.io.PrintWriter pw = new java.io.PrintWriter(sw);
                pw.println("Thread: " + thread.getName());
                pw.println("Time: " + new java.util.Date());
                throwable.printStackTrace(pw);
                // v1438: Firebase run loop swallows its ROOT exception (logs it, shuts the loop down, then a LATER
                // call fails with RejectedExecutionException). Append our own process's recent error logs (allowed
                // without READ_LOGS) so the real first exception shows on the crash screen.
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{
                            "logcat", "-d", "-t", "600", "-v", "time", "*:W"});
                    java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(p.getInputStream()));
                    StringBuilder lg = new StringBuilder();
                    String ln;
                    int guard = 0;
                    while ((ln = br.readLine()) != null && guard++ < 700) {
                        if (ln.contains("Firebase") || ln.contains("Exception") || ln.contains("Error")
                                || ln.contains("FATAL") || ln.contains("Caused by") || ln.contains("\tat com.callx")) {
                            lg.append(ln.length() > 300 ? ln.substring(0, 300) : ln).append('\n');
                        }
                    }
                    p.destroy();
                    if (lg.length() > 0) {
                        if (lg.length() > 6000) lg.delete(0, lg.length() - 6000);
                        pw.flush();
                        sw.getBuffer().append("\n===== RECENT LOGCAT (root cause usually here) =====\n").append(lg);
                    }
                } catch (Throwable ignoredLog) { }
                pw.flush();
                String trace = sw.toString();

                com.callx.app.activities.CrashReportActivity.saveTraceToFile(this, trace);

                Intent i = new Intent(this, com.callx.app.activities.CrashReportActivity.class);
                i.putExtra(com.callx.app.activities.CrashReportActivity.EXTRA_TRACE, trace);
                i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivity(i);
            } catch (Throwable ignored) {
                // Fall through to previous/default handler below no matter what.
            } finally {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(1);
            }
        });

        // ── PERF: StrictMode (DEBUG builds only) ──────────────────────────
        // Catches exactly the class of bug the user asked to check for:
        // accidental disk/DB/network calls hiding inside RecyclerView
        // bind() paths, which show up as scroll jank/frame drops rather
        // than a crash, and are otherwise easy to miss. Logs a stack trace
        // to Logcat (StrictMode.ThreadPolicy default penalty) instead of
        // crashing — safe to leave on for regular dev testing, and this
        // block is entirely compiled out of release builds since
        // BuildConfig.DEBUG is a compile-time constant.
        //
        // If this starts logging violations, check for: SharedPreferences
        // .commit()/apply() reads, Room DAO calls, File I/O, or Firebase
        // synchronous calls made directly from onBindViewHolder() or from
        // a main-thread listener callback instead of a background executor.
        if (BuildConfig.DEBUG) {
            // v243: detectAll() — every ThreadPolicy check the current API
            // level supports (disk reads/writes, network, custom slow calls,
            // resource mismatches on O+, unbuffered I/O on P+, explicit GC
            // on S+), instead of hand-picking a subset. Catches the small
            // accidental main-thread call (e.g. a stray SharedPreferences
            // read added later in some unrelated screen) that a manually
            // curated list would silently miss.
            android.os.StrictMode.setThreadPolicy(
                    new android.os.StrictMode.ThreadPolicy.Builder()
                            .detectAll()
                            .penaltyLog()
                            .build());
            android.os.StrictMode.setVmPolicy(
                    new android.os.StrictMode.VmPolicy.Builder()
                            .detectLeakedSqlLiteObjects()
                            .detectLeakedClosableObjects()
                            // detectActivityLeaks() removed: it forces a 260-325ms GC on
                            // the main thread at every activity destroy.
                            .detectLeakedRegistrationObjects() // v243: unregistered BroadcastReceiver/ServiceConnection
                            .penaltyLog()
                            .build());
        }

        com.callx.app.debug.TabOpenPerfLog.mark("app: crash handler + strictmode done");
        // ── PERF FIX v33: Firebase Realtime Database disk persistence ─────
        // Root cause of "chat khulne ke 2 sec baad messages load hote hain":
        // setPersistenceEnabled(false) tha (see old comment: "we use our own
        // 3-tier cache") — lekin woh 3-tier cache (Room/LastMessagesCache)
        // sirf PURANE messages turant dikhata hai. Naye/latest messages ke
        // liye ChatActivity ka ChildEventListener HAMESHA Firebase server se
        // fresh network round-trip karta tha har single chat open pe — wahi
        // asli 2 second wait hai, aur slow network pe aur zyada.
        // Fix: persistence ENABLE karo. Firebase SDK apna khud ka on-disk
        // cache maintain karega — listener attach hote hi cached data turant
        // (same-frame, disk se) mil jaata hai, aur background mein silently
        // server se sync ho jaata hai. Isi wajah se WhatsApp/Telegram jaisa
        // "instant" feel aata hai.
        // MUST be the very first FirebaseDatabase call in the process — call
        // it synchronously here, before the db-warmup thread below and
        // before any other code path can touch FirebaseDatabase.getInstance().
        try {
            FirebaseDatabase.getInstance(Constants.DB_URL)
                    .setPersistenceEnabled(true);
            // Default persistence cache is 10MB — bump it a bit since chat
            // history + presence + typing nodes all share this cache.
            FirebaseDatabase.getInstance(Constants.DB_URL)
                    .setPersistenceCacheSizeBytes(20L * 1024 * 1024); // 20MB
        } catch (Exception e) {
            // Can throw if some other code already touched FirebaseDatabase
            // before this line ran (e.g. process re-used after config
            // change) — safe to ignore, DB just runs without local disk
            // cache for this process lifetime.
            Log.w(TAG, "Firebase persistence enable failed: " + e.getMessage());
        }

        // ── PERF FIX: dedicated AppDatabase (SQLCipher) warm-up thread ────
        // Root cause of "chat khulta hai aur 3 sec baad messages aate hain":
        // AppDatabase.getInstance() does SQLCipher loadLibs() + Android
        // Keystore key retrieval + Room schema check — 500ms to 3sec, and
        // it's a synchronized singleton. The old code only warmed it up
        // INSIDE the shared "app-init-bg" thread, AFTER Firebase persistence
        // config + photo listener — by the time it actually started building,
        // a user who opened a chat right after launch would have their
        // ChatActivity's own AppDatabase.getInstance() call BLOCK on the same
        // lock, waiting for this thread to finish. That wait is the visible
        // "3 second" delay.
        // Fix: build it on its OWN thread, started first thing, so SQLCipher
        // init begins at the earliest possible moment (process start) and
        // races independently of every other background task below.
        //
        // PERF FIX v237 — Chat List "Load time 378ms vs 150ms target":
        // AppDatabase.getInstance() itself (Room.databaseBuilder(...).build())
        // is CHEAP — it's just object construction, no I/O. The real cost
        // (SQLCipher/Keystore init, opening the .db file, running the 16
        // migrations' schema-hash validation across ~20 entities) only
        // happens lazily, on whichever thread makes the FIRST ACTUAL DAO
        // query. This thread only ever called getInstance() and never
        // touched a DAO — so that entire cost was silently deferred to
        // whatever screen the user opened first. In a normal cold start
        // that's the Chat List (default tab), so ChatsFragment.loadFromRoom()
        // was the one eating the full DB-open tax on top of its own tiny
        // 11-row query — exactly the gap between the reported 378ms and the
        // 150ms target. Same trick already applied to Glide below (see
        // "PERF FIX" comment on the Glide warm-up) — do the identical thing
        // for Room: run one trivial, real DAO call here so the file-open +
        // migration-validation cost is paid on this background thread,
        // BEFORE the user ever reaches the Chat List, instead of on the
        // Chat List's own timed load-start→load-end window.
        final Runnable dbWarm = () -> new Thread(() -> {
            try {
                com.callx.app.db.AppDatabase db =
                        com.callx.app.db.AppDatabase.getInstance(CallxApp.this);
                // Cheapest possible real query — forces SQLiteOpenHelper to
                // actually open/create/migrate the file right here. Result
                // is thrown away; only the "DB is genuinely open" side
                // effect matters.
                db.chatDao().getChatCount();
                Log.d(TAG, "AppDatabase warm-up complete");
            } catch (Exception e) {
                Log.w(TAG, "AppDatabase warm-up failed (will retry on first use): " + e.getMessage());
            } finally {
                // v240 — ALWAYS flip this, even on failure. MainActivity's
                // splash gate (see setKeepOnScreenCondition) waits on this
                // flag with its own bounded timeout, but flipping it here
                // too means a failed warm-up doesn't leave the flag stuck
                // false relying only on the timeout — the real first DAO
                // call from ChatsFragment will just re-pay the cost as
                // before this fix ever existed.
                com.callx.app.db.AppDatabase.markDbWarmupComplete();
            }
        }, "db-warmup").start();
        runWhenUiNeeded(dbWarm);   // a push-only start must not compete with the notification

        // ── PERF FIX: E2EEncryptionManager / ChatLockManager warm-up thread ──
        // Same class of bug as the AppDatabase one above, different singletons:
        // both E2EEncryptionManager.getInstance() and ChatLockManager.getInstance()
        // build a MasterKey + EncryptedSharedPreferences on first call — an
        // Android Keystore hardware round-trip plus (for E2EE) EC identity
        // keypair generation if this is a fresh install. ChatActivity.onCreate()
        // calls BOTH of these directly on the main thread (ensureSession() for
        // E2EE, ChatLockGate.attachIfLocked() for the lock check) — so on a
        // genuine cold start (e.g. tapping a message notification straight into
        // ChatActivity, no chat list in between) that Keystore cost sits right
        // in front of the first frame.
        //
        // Fix, same shape as AppDatabase's warm-up: build both singletons here,
        // on their own thread, as early as possible, so by the time
        // ChatActivity's onCreate() reaches its own getInstance() calls the
        // MasterKey/EncryptedSharedPreferences are already built and those
        // calls just return the existing instance (cheap synchronized
        // null-check, same as AppDatabase.isWarm()'s fast path).
        // PERF v837: Android Keystore serialises every MasterKey/EncryptedSharedPreferences build, and
        // E2E alone builds 4 prefs + EC keygen (~1.5-2s). v836 ran lock / applock / E2E in PARALLEL, so
        // the two prefs that MAIN THREAD actually waits on (ChatLock gate -> holds the enter transition;
        // AppLockManager -> built inside super.onResume) queued behind E2E on the Keystore + stole CPU
        // from main during inflate (measured: super.onResume 433ms, lock gate 1290ms).
        // Now ONE thread, strict priority order: chat lock -> app lock -> E2E last. E2E is never needed
        // by main (ChatActivity builds/awaits it on its own IO thread), so it goes at the back.
        runWhenUiNeeded(() -> new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
            // v843: AppLock FIRST — MainActivity (Chats tab cold start) needs it in super.onResume();
            // ChatLock is only needed once a chat is opened, so it goes second.
            try {
                // onActivityResumed() calls AppLockManager.getInstance(a) inside super.onResume()
                // of EVERY activity — build its EncryptedSharedPreferences here, off main.
                AppLockManager.getInstance(CallxApp.this).isLockEnabled();
                Log.d(TAG, "AppLockManager warm-up complete");
            } catch (Exception e) {
                Log.w(TAG, "AppLockManager warm-up failed (will retry on first use): " + e.getMessage());
            }
            try {
                // forces the lazy MasterKey/EncryptedSharedPreferences build
                com.callx.app.lock.ChatLockManager.getInstance(CallxApp.this).isLocked("__warmup__");
                Log.d(TAG, "ChatLockManager warm-up complete");
            } catch (Exception e) {
                Log.w(TAG, "ChatLockManager warm-up failed (will retry on first use): " + e.getMessage());
            }
            // E2E (heavy, CPU + Keystore): lowest priority so it never competes with first-frame work.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            try {
                com.callx.app.utils.E2EEncryptionManager.getInstance(CallxApp.this);
                com.callx.app.utils.KeyArchive.warm(CallxApp.this);
                Log.d(TAG, "E2EEncryptionManager warm-up complete");
            } catch (Exception e) {
                Log.w(TAG, "E2EEncryptionManager warm-up failed (will retry on first use): " + e.getMessage());
            }
        }, "keystore-warmup").start());

        // PERF v841: cold-process chat open spent 50-130ms in `rv1 adapter constructed` and a large part
        // of `inflate` just LOADING / VERIFYING two huge classes (MessagePagingAdapter ~12k lines,
        // MessageBubbleCanvasView ~10k lines) on the main thread. Load them here, in parallel with
        // app start. Default priority on purpose: if main needs the class first it blocks on this
        // thread's class-init lock, so this thread must not be de-prioritised (priority inversion).
        // Both static initialisers are Context/Looper-free (LruCache, Resources.getSystem()), so
        // running them off-main is safe; every failure is swallowed (class then loads normally on main).
        runWhenUiNeeded(() -> {
        new Thread(() -> {
            final ClassLoader cl = CallxApp.this.getClassLoader();
            final String[] init = {
                    "com.callx.app.conversation.MessagePagingAdapter",
                    "com.callx.app.conversation.canvas.MessageBubbleCanvasView",
                    // v842: every custom / library view activity_chat.xml inflates. Their static
                    // initialisers are constants only (checked: no Looper/Choreographer/Context in
                    // statics), so they are safe off-main; this takes class load/verify out of `inflate`.
                    "com.callx.app.chat.performance.FastFlingRecyclerView",
                    "com.callx.app.chat.ui.ChatIconBarView",
                    "com.callx.app.chat.ui.ChatInputBarContainer",
                    "com.callx.app.chat.ui.GifAwareEditText",
                    "com.callx.app.conversation.canvas.TypingStripCanvasView",
                    "com.callx.app.conversation.canvas.WatchingBannerCanvasView",
                    "com.callx.app.conversation.canvas.LiveTypingCanvasView",
                    "com.callx.app.conversation.canvas.EmojiBurstCanvasView",
                    "com.google.android.material.card.MaterialCardView",
                    "com.google.android.material.floatingactionbutton.FloatingActionButton",
                    "com.facebook.shimmer.ShimmerFrameLayout",
                    "de.hdodenhof.circleimageview.CircleImageView"
            };
            for (String n : init) {
                try { Class.forName(n, true, cl); }
                catch (Throwable t) { Log.w(TAG, "chat class preload skipped: " + n + " (" + t + ")"); }
            }
            try { Class.forName("com.callx.app.conversation.ChatActivity", false, cl); }
            catch (Throwable ignored) { }
            // v971: warm the two fixed deleted-message placeholder layouts off the UI thread so a deleted
            // bubble's first measure on chat open is a cache hit (no StaticLayout build on main).
            try {
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.precomputeDeletedLayoutIfPossible(true);
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.precomputeDeletedLayoutIfPossible(false);
            } catch (Throwable ignored) { }
        }, "chat-class-preload").start();
        });

        // v843 CHATS-TAB cold start: same trick as the chat screen (v841/v842). Load/verify the
        // Chats-tab classes and warm the two plain SharedPreferences files ChatsFragment.onCreateView
        // reads on MAIN (chat_list_snapshot via ChatSnapshotCache, chat_list_settings pinned/archived),
        // so main never blocks on class verification or first-touch disk reads. Default priority on
        // purpose (class-init lock priority inversion, see v841 note). All failures swallowed.
        runWhenUiNeeded(() -> {
        new Thread(() -> {
            final ClassLoader cl = CallxApp.this.getClassLoader();
            try {
                getSharedPreferences("chat_list_snapshot", MODE_PRIVATE).getAll();
                getSharedPreferences("chat_list_settings", MODE_PRIVATE).getAll();
            } catch (Throwable ignored) { }
            final String[] init = {
                    "com.callx.app.adapters.ViewPagerAdapter",
                    "com.callx.app.chatlist.ChatsFragment",
                    "com.callx.app.chatlist.ChatListAdapter",
                    "com.callx.app.chatlist.ChatListLayoutManager",
                    "com.callx.app.chatlist.ChatListTextPrecompute",
                    "com.callx.app.chatlist.ChatSnapshotCache",
                    "com.callx.app.chatlist.ChatRowPrewarmPool",
                    "com.callx.app.chatlist.canvas.ChatRowContentView",
                    "com.callx.app.chatlist.canvas.ChatListNameTimeView",
                    "com.callx.app.chatlist.canvas.ChatListLastMessageView",
                    "com.callx.app.chatlist.canvas.ChatListUnreadBadgeView",
                    "com.callx.app.chatlist.canvas.ChatListStoryRingView",
                    "com.callx.app.chatlist.canvas.ChatListCallButtonsView",
                    "com.callx.app.chatlist.canvas.ChatRowAvatarView",
                    "com.callx.app.chatlist.canvas.ChatRowMetaView",
                    "com.google.android.material.bottomnavigation.BottomNavigationView",
                    "androidx.viewpager2.widget.ViewPager2",
                    "com.callx.app.databinding.ActivityMainBinding"
            };
            // PERF: avatar warm-up FIRST (async Glide decode into the row caches) so the decodes overlap with the
            // class preloads below instead of starting after all ~19 of them. Parse + text precompute are cheap.
            try { com.callx.app.chatlist.ChatSnapshotCache.prewarm(CallxApp.this); }
            catch (Throwable t) { Log.w(TAG, "chats snapshot prewarm skipped: " + t); }
            for (String n : init) {
                try { Class.forName(n, true, cl); }
                catch (Throwable t) { Log.w(TAG, "chats class preload skipped: " + n + " (" + t + ")"); }
            }
            try { Class.forName("com.callx.app.activities.MainActivity", false, cl); }
            catch (Throwable ignored) { }
            // v967: parse the Chats snapshot into memory + pre-compute its row text + warm its avatars,
            // so ChatsFragment.onCreateView's first paint does no disk read / JSON parse / ellipsize.
            com.callx.app.debug.TabOpenPerfLog.mark("chats class preload done");
        }, "chats-class-preload").start();
        });

        // ── MAIN THREAD: sirf lightweight kaam ────────────────────────

        // Notification channels moved to background thread below (see
        // "PERF FIX v238" comment on that thread) — ~55+ createNotification
        // Channel() Binder/IPC calls to system_server were all running here
        // synchronously on EVERY cold start, direct main-thread cost sitting
        // in front of the very first frame. None of this needs to be ready
        // before the UI paints — channels only need to exist before the
        // FIRST notification is ever shown, which is always well after
        // launch.
        //
        // PERF FIX v401 — WorkManager schedule() calls AND the privacy
        // sync moved to the background thread below too. The old comment
        // here said these were "one-line enqueue, not heavy" — true for
        // each individual call, but WorkManager.getInstance(context) on
        // its FIRST call in the process is not free: it lazily builds
        // WorkManager's own Configuration + opens ITS OWN Room database
        // (androidx.work.impl.WorkDatabase) right there, sychronously, on
        // whatever thread makes that first call. With 6 separate
        // schedule()/scheduleIfNeeded() calls stacked here before the very
        // first frame, that one-time WorkManager-DB-open tax (plus 6
        // small enqueue writes) sat directly on the cold-start critical
        // path for no benefit — none of these workers need to be
        // scheduled before the user sees the Chat List, only before their
        // OWN next periodic/one-off run window. Same reasoning for the
        // privacy-sync Firebase write. Moved to app-init-bg below,
        // unchanged otherwise.

        // Activity lifecycle + AppLock wiring — must stay on main thread
        // (registerActivityLifecycleCallbacks has to be registered before
        // any Activity can start, so this can't be deferred).
        com.callx.app.debug.TabOpenPerfLog.mark("app: before presence init");
        com.callx.app.utils.PresenceManager.getInstance().init(this);
        com.callx.app.debug.TabOpenPerfLog.mark("app: presence init done");
        registerForegroundTracking();
        com.callx.app.debug.TabOpenPerfLog.mark("app: foreground tracking done");

        // v843: getDomainVerificationUserState() is a binder IPC (API 31+) — was on MAIN in
        // Application.onCreate. Nothing needs it for first frame: run it later, off main.
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                () -> new Thread(this::checkAndRequestDomainVerification, "domain-verify").start(),
                5000);

        // ── BACKGROUND THREAD: heavy init ─────────────────────────────
        new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            // PERF FIX v401 — WorkManager schedule calls + privacy sync,
            // moved off the main thread (see comment above where these
            // used to live). Enqueue-only work, safe to run here — no UI
            // depends on any of these having run by first frame.

            // Sync privacy settings to Firebase (if user already logged in)

            // PERF FIX v238 — "app fresh open / recent-apps-kill open slow":

            // Notification channel registration (createChannels() — ~15
            // channels — plus ReelNotificationChannelManager's 39 and
            // YouTubeNotificationChannelManager's) used to run synchronously
            // on the MAIN thread, first thing in onCreate, on every single
            // cold start. Each createNotificationChannel() call is a real
            // Binder IPC round-trip to system_server, not free local work —
            // 55+ of them stacked in front of the very first frame added a
            // real, measurable chunk of the "slow open" the user was
            // reporting even after the Chat List's own snapshot-cache fix.
            // None of this needs to be done before the UI paints — a
            // channel only needs to exist before the FIRST notification
            // through it is shown, which is always well after the user is
            // already looking at the Chat List. Runs early on this
            // background thread (right after the WorkManager/privacy-sync
            // block above), off the critical path to first paint but well
            // before any notification could realistically be posted.
            try {
                createChannels();
                com.callx.app.notifications.ReelNotificationChannelManager.ensureChannels(CallxApp.this);
                com.callx.app.notifications.YouTubeNotificationChannelManager.ensureChannels(CallxApp.this);
                Log.d(TAG, "Notification channels registered (background)");
            } catch (Exception e) {
                Log.w(TAG, "Notification channel registration failed: " + e.getMessage());
            }

            // Firebase persistence already enabled synchronously above
            // (must run before any FirebaseDatabase.getInstance() call).

            // PERF FIX: warm up Glide's singleton HERE, off the main thread,
            // instead of letting it happen for free on the Chat List's first
            // row bind. Glide.get(context) triggers the same one-time cost
            // that used to land inside ChatListAdapter.onBindViewHolder()
            // for whichever row bound first — GlideBuilder/registry setup,
            // disk cache directory creation + journal open, memory cache
            // allocation. That one-time tax was showing up as a real ~30ms
            // outlier in the Chat List's row-bind p99 (see Ultra Advanced
            // Diagnostics → Row Bind Cost). Doing it here means it's already
            // paid for, on a background thread, by the time the user ever
            // scrolls to the Chats tab.
            try {
                com.bumptech.glide.Glide.get(CallxApp.this);
                Log.d(TAG, "Glide warm-up complete");
            } catch (Exception e) {
                Log.w(TAG, "Glide warm-up failed (will fall back to lazy init on first use): " + e.getMessage());
            }

            // User photo URL Firebase listener
            runWhenUiNeeded(this::cacheMyPhotoUrl);

            // ── E2E RE-KEY FIX: self-healing "🔒 Unable to decrypt message" ──
            // Listens for other devices telling us they lost their session
            // with a partner of ours and need us to re-key (see
            // E2EEncryptionManager#listenForReKeyRequests for the full
            // explanation — asymmetric session loss after a reinstall/new
            // device is the actual root cause of that marker persisting on
            // every message instead of just failing once). Cheap to attach
            // (a single Firebase listener on our own uid's node) and only
            // ever does real work when a partner is genuinely stuck.

            // ── GROUP E2E RE-KEY FIX: self-healing "Waiting for encryption
            // key…" in group chat — the group counterpart of the listener
            // right above. Listens for other members telling us they lost
            // their locally-received copy of OUR Sender Key for a group and
            // need us to redistribute it (see
            // GroupE2EManager#listenForGroupKeyRequests / #requestSenderKeyResend
            // for the full explanation — a member reinstalling/clearing data
            // is the actual root cause of that marker persisting forever
            // instead of just failing once). Cheap to attach and only ever
            // does real work when a groupmate is genuinely stuck.

            // Cache system: CacheManager, SyncWorker, StatusCacheManager
            runWhenUiNeeded(this::preloadChatsEarly);
            runWhenUiNeeded(() -> com.callx.app.utils.NotifAvatar.prefetchRecent(this));

            // v32 Unified Video Cache — replaces 4 separate caches (was 1150MB total)
            // Now: 500MB shared, partial caching (4MB/reel = ~125 reels), weighted quotas

            // Verified-badge cache: loads previously-resolved uid→isVerified
            // pairs from disk so a cold restart shows badges immediately
            // instead of every list row waiting on a fresh Firebase read.
            com.callx.app.cache.VerifiedStatusCache.init(CallxApp.this);
            // Live invalidation for our OWN badge only (see class doc for
            // why this isn't done for every cached uid) — an admin
            // grant/revoke reflects instantly instead of waiting on the
            // cache's 12h TTL.

            // ── PERF v803 (cold start): DEFERRED INIT ─────────────────────────────
            // Everything below is NOT needed to paint the Chat List: WorkManager
            // schedules, E2E key-request listeners, video/ExoPlayer caches, privacy
            // sync, cache-system listeners, CameraX + ThumbHash warm-ups. Running them
            // during cold start made 5+ threads (plus 2 SQLite opens) fight the UI
            // thread for CPU. They now run at BACKGROUND priority DEFERRED_INIT_DELAY_MS
            // after process start. Video-cache getters self-initialise if touched earlier
            // (see UnifiedVideoCacheManager#ensureInit), so an early Reels/Status open is safe.
            final Runnable deferredInit = () -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                runWhenUiNeeded(() -> {
                try { com.callx.app.cache.CameraProviderCache.warmUp(CallxApp.this); } catch (Throwable ignored) {}
                try { com.callx.app.utils.ThumbHashPlaceholder.warmUpFromDisk(CallxApp.this); } catch (Throwable ignored) {}
                // v1073: parse wallpaper prefs + sweep orphan baked files + warm the global wallpaper into Glide's memory cache
                try {
                    final String gw = com.callx.app.utils.ChatWallpaperManager.get(CallxApp.this).prewarm();
                    com.callx.app.chat.ui.WallpaperApplier.preload(CallxApp.this, gw);
                } catch (Throwable ignored) {}
                });
                initCacheSystem();
                // ── moved blocks ──
                try {
                    XNotificationWorker.schedule(this);
                    com.callx.app.notifications.ReelNotificationWorker.schedule(this);
                    // YouTube background polling worker — killed/background state notifications
                    com.callx.app.notifications.YouTubeNotificationWorker.schedule(this);
                    // Trending Sound worker enqueue.
                    com.callx.app.workers.TrendingSoundWorker.scheduleIfNeeded(this);
                    // Reels avatar background pre-warm — charging+WiFi(+idle) only.
                    com.callx.app.workers.AvatarPreWarmWorker.schedule(this);
                    // Channel scheduled posts: auto-publish overdue posts every 15 min.
                    com.callx.app.channel.ChannelScheduledPostWorker.schedulePeriodicWork(this);
                    // Status scheduled posts: same cadence/pattern as the channel worker above.
                    com.callx.app.services.StatusScheduledPostWorker.schedulePeriodicWork(this);
                    // Status media: hourly Wi-Fi background pre-download (scheduled here, not only when the Status tab opens),
                    // and wipe account-specific status caches on sign-out / account switch.
                    com.callx.app.services.StatusMediaPrefetchWorker.schedule(this);
                    com.google.firebase.auth.FirebaseAuth.getInstance().addAuthStateListener(a -> {
                        com.google.firebase.auth.FirebaseUser u = a.getCurrentUser();
                        com.callx.app.cache.StatusCacheController.onAuthChanged(CallxApp.this, u == null ? null : u.getUid());
                    });
                } catch (Exception e) {
                    Log.w(TAG, "WorkManager schedule (background) failed: " + e.getMessage());
                }

                try {
                    if (com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser() != null) {
                        new com.callx.app.utils.SecurityManager(CallxApp.this).syncAllPrivacyToFirebase();
                    }
                } catch (Exception ignored) {}

                try {
                    if (FirebaseAuth.getInstance().getCurrentUser() != null) {
                        String myUid = FirebaseUtils.getCurrentUid();
                        com.callx.app.utils.E2EEncryptionManager.getInstance(CallxApp.this)
                                .listenForReKeyRequests(myUid);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "E2E re-key listener attach failed: " + e.getMessage());
                }

                try {
                    if (FirebaseAuth.getInstance().getCurrentUser() != null) {
                        String myUid = FirebaseUtils.getCurrentUid();
                        com.callx.app.utils.GroupE2EManager.getInstance(CallxApp.this)
                                .listenForGroupKeyRequests(myUid);
                        // a few seconds later, so it does not compete with startup
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() ->
                                com.callx.app.utils.GroupE2EManager.getInstance(CallxApp.this)
                                        .prefetchSenderKeys(myUid), 4000);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Group E2E key-resend listener attach failed: " + e.getMessage());
                }

                UnifiedVideoCacheManager.init(CallxApp.this);
                // Legacy managers auto-delegate to UnifiedVideoCacheManager
                com.callx.app.utils.ExoPlayerManager.init(CallxApp.this);

                // Reels: 500MB dedicated cache for Instagram-like instant playback
                ReelCacheManager.init(CallxApp.this);

                // X tweet video cache
                XTweetCacheManager.init(CallxApp.this);

                // Status: 200MB dedicated cache — same pattern as Reels
                StatusVideoCacheManager.init(CallxApp.this);

                try {
                    if (FirebaseAuth.getInstance().getCurrentUser() != null) {
                        com.callx.app.cache.VerifiedStatusCache.getInstance()
                                .listenSelf(FirebaseUtils.getCurrentUid());
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Verified-status self listener attach failed: " + e.getMessage());
                }
            };
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    () -> new Thread(deferredInit, "app-init-deferred").start(),
                    DEFERRED_INIT_DELAY_MS);

            Log.d(TAG, "Background init complete");
        }, "app-init-bg").start();
        com.callx.app.debug.TabOpenPerfLog.mark("app: onCreate end");
        // v1228 diag: log shows ~2.4 s between "chats class preload done" and "MainActivity.onCreate start" with no app mark in
        // between. If this first posted message runs EARLY the main thread was idle and the delay is system-side (launch / debugger);
        // if it runs LATE, something queued on the main looper (providers, posted tasks) is what blocked the activity start.
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                com.callx.app.debug.TabOpenPerfLog.mark("app: first main-looper message after onCreate"));
        android.os.Looper.myQueue().addIdleHandler(() -> {
            com.callx.app.debug.TabOpenPerfLog.mark("app: main looper first idle");
            return false;
        });
    }

    @Override
    protected void attachBaseContext(android.content.Context base) {
        com.callx.app.debug.TabOpenPerfLog.mark("app: attachBaseContext");
        super.attachBaseContext(base);
    }

    // ──────────────────────────────────────────────────────────────
    // PERF FIX (cold start): required by Configuration.Provider — this is
    // what WorkManager 2.6+'s on-demand initialization calls, lazily, on
    // whichever thread first calls WorkManager.getInstance(context). With
    // the default androidx-startup WorkManagerInitializer removed (see
    // AndroidManifest.xml's <provider tools:node="remove"> block), this
    // method is now the ONLY place WorkManager's Configuration gets built —
    // and it no longer runs synchronously on the main thread at process
    // attach, before this class's own onCreate() even starts.
    // Same DEBUG-only verbosity CallxApp already uses elsewhere (StrictMode
    // above) — release builds stay quiet, debug builds get WorkManager's
    // own Logcat output for its schedule()/enqueue() calls above.
    /** Cold-start critical: warm the in-memory top-chats cache for the Chat List (cheap, background thread). */
    /**
     * v1586: UI warm-ups. Run at once on a normal launch; when the process was started in the
     * background (push, worker) wait for the first Activity, so the notification gets the CPU.
     */
    private void runWhenUiNeeded(Runnable warm) {
        android.app.ActivityManager.RunningAppProcessInfo info =
                new android.app.ActivityManager.RunningAppProcessInfo();
        android.app.ActivityManager.getMyMemoryState(info);
        if (info.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
            warm.run();
            return;
        }
        // Posted to main: safe from the deferred-init thread, and registration stays ordered.
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
            registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
                private void go() { unregisterActivityLifecycleCallbacks(this); warm.run(); }
                @Override public void onActivityCreated(android.app.Activity a, android.os.Bundle b) { go(); }
                @Override public void onActivityStarted(android.app.Activity a) {}
                @Override public void onActivityResumed(android.app.Activity a) {}
                @Override public void onActivityPaused(android.app.Activity a) {}
                @Override public void onActivityStopped(android.app.Activity a) {}
                @Override public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle b) {}
                @Override public void onActivityDestroyed(android.app.Activity a) {}
            }));
    }

    private void preloadChatsEarly() {
        try {
            CacheManager.getInstance(this).preloadTopChats();
        } catch (Exception e) {
            Log.w(TAG, "preloadChatsEarly failed: " + e.getMessage());
        }
    }

    /** Delay before non-critical startup work runs (after the first frame has had time to paint). */
    private static final long DEFERRED_INIT_DELAY_MS = 2500L;

    @Override
    public Configuration getWorkManagerConfiguration() {
        return new Configuration.Builder()
                .setMinimumLoggingLevel(BuildConfig.DEBUG ? Log.DEBUG : Log.ERROR)
                .build();
    }

    // ──────────────────────────────────────────────────────────────
    // v930: keep the single bubble theme epoch honest on system dark/light flips (Application gets every uiMode change)
    @Override
    public void onConfigurationChanged(@androidx.annotation.NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        com.callx.app.utils.BubbleColorStore.syncUiMode(newConfig.uiMode);
    }

    // onTrimMemory — respond to Android low-memory signals
    //
    // FIX #6: evictConnectionPool() added for TRIM_MEMORY_UI_HIDDEN.
    //   Closes idle TCP connections when app fully backgrounds.
    //   Prevents wasted file descriptors + allows OS to reclaim sockets.
    // ──────────────────────────────────────────────────────────────
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        try {
            CacheManager cache = CacheManager.getInstance(this);

            // ✅ ROOT-CAUSE FIX: TRIM_MEMORY_UI_HIDDEN (20) fires on EVERY
            // single app backgrounding — home button, app switch, screen
            // lock — it is NOT a real memory-pressure signal, just "the UI
            // isn't visible right now". UI_HIDDEN does only lightweight,
            // reversible cleanup and NEVER touches the disk video cache.
            if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                cache.evictLowPriority();
                NetworkCacheHelper.evictConnectionPool(this);
                // v1119: do NOT evict the avatar CDN connection pool on UI_HIDDEN (fires on every backgrounding).
                // Idle connections expire on their own (OkHttp keep-alive); keeping the HTTP/2 connection means a
                // quick return pays zero DNS+TCP+TLS for the first cold avatar. Only flush the HTTP cache journal.
                com.callx.app.cache.AvatarHttpCache.flushCache();
                Log.d(TAG, "onTrimMemory UI_HIDDEN — light cleanup only, video cache preserved");
                return;
            }

            // FIX #5 (avatar versioning plan): previously called
            // Glide.get(this).clearMemory() on every level >= MODERATE — but
            // MODERATE fires constantly during normal use (any time Android
            // wants some memory back, nowhere near "about to kill this
            // process"), so it was wiping every decoded avatar bitmap on
            // routine backgrounding and killing warm-restart speed for no
            // real benefit. Now: MODERATE only lowers Glide's memory
            // category (lets its LRU trim gradually as new requests come
            // in, non-destructive) and the dedicated per-module L2 avatar
            // caches (AvatarL2MemoryCache/ReelsAvatarL2Cache/ChatAvatarL2Cache,
            // each registered independently via its own
            // registerComponentCallbacks) are left completely untouched at
            // this level by design. A full clearMemory() only happens at
            // COMPLETE below, alongside those L2 caches' own COMPLETE-only
            // eviction — the only level where trimming decoded bitmaps is
            // actually justified.
            if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
                com.callx.app.cache.AvatarHttpCache.evictConnectionPool();   // v1119: real memory pressure only
                com.bumptech.glide.Glide.get(this).setMemoryCategory(
                        com.bumptech.glide.MemoryCategory.LOW);
            }
            if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                com.bumptech.glide.Glide.get(this).clearMemory();
            }

            // ✅ ROOT-CAUSE FIX #2: BACKGROUND(40) fires as soon as the
            // process enters Android's background/cached process list —
            // basically every single time the app is backgrounded, not
            // just under real memory pressure. RUNNING_CRITICAL(15) is a
            // *foreground* signal and can genuinely mean "about to OOM
            // right now", but in practice fires far more often than an
            // actual OOM on many devices too. Both used to call
            // ReelCacheManager.trimMemory(), which deletes ~50% of the
            // PERSISTENT reel video disk cache (SimpleCache.removeResource)
            // — meaning reels re-downloaded on almost every reopen, even
            // right after being watched minutes earlier. These two levels
            // now only touch genuinely in-memory, instantly-reconstructible
            // state — the disk video cache is left completely alone.
            // NOTE: deliberately NOT calling ExoPlayerManager.trimMemory()
            // here — it shares the same UnifiedVideoCacheManager SimpleCache
            // as ReelCacheManager (see ExoPlayerManager.init()) and would
            // silently reintroduce the exact same disk-cache wipe under a
            // different name.
            if (level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
                    || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                cache.evictLowPriority();
                Log.d(TAG, "onTrimMemory BACKGROUND/CRITICAL — memory-only cleanup, disk video cache preserved");
                return;
            }

            // Real "process about to be reclaimed" pressure only from here:
            // MODERATE(60)/COMPLETE(80) are the levels Android sends as a
            // background process gets closer to being killed outright for
            // memory — this is the only tier where trimming the persistent
            // disk video cache is actually justified.
            if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                cache.clearMemoryCache();
                // FIX #MEM-3B / FIX #cache-compound: ReelCacheManager,
                // ExoPlayerManager and UnifiedVideoCacheManager all delegate
                // to the SAME underlying SimpleCache (see each class' init())
                // — calling trimMemory() on all three back-to-back doesn't
                // trim 50% once, it compounds to ~50%×50%×50% ≈ 12.5% of the
                // original cache surviving. One call already trims every
                // module's disk cache (reels + chat/status/x share pool).
                UnifiedVideoCacheManager.trimMemory();
                // PERF FIX: per-chat last-messages cache — drop everything under
                // real memory pressure. Room remains the source of truth, so
                // this only disables the instant-render fast path until chats
                // are reopened (which re-primes it) — no data loss.
                com.callx.app.cache.LastMessagesCache.getInstance().trimMemory(level);
                com.callx.app.cache.ReelFirstFrameCache.get(this).trimMemory();
                // PERF/STABILITY FIX: chat's static StaticLayout/audio-levels
                // caches (sTextLayoutCache, sPollOptionLayoutCache,
                // sReplyLayoutCache, sAudioLevelsCache) were previously only
                // size-bounded, never memory-pressure-bounded — see
                // MessageBubbleCanvasView#trimMemory doc. Full clear here,
                // same tier as the Glide/video-cache wipe above.
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.trimMemory(level);
                Log.w(TAG, "onTrimMemory COMPLETE — full memory cache + video caches cleared");

            } else if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
                cache.evictLowPriority();
                // FIX #cache-compound-2: pehle yahan ReelCacheManager.trimMemory() seedha
                // call hota tha — wahi shared SimpleCache jo UnifiedVideoCacheManager bhi
                // use karta hai, isliye duplicate wipe path yahin se wapas aa jata tha.
                // Ab sirf ek hi function (UnifiedVideoCacheManager.trimMemory()) shared
                // cache ko touch karta hai — reels + chat/status/x sab modules ke liye.
                UnifiedVideoCacheManager.trimMemory();
                com.callx.app.cache.LastMessagesCache.getInstance().trimMemory(level);
                // MODERATE: partial trim only (keep hottest quarter) — see
                // MessageBubbleCanvasView#trimMemory doc.
                com.callx.app.conversation.canvas.MessageBubbleCanvasView.trimMemory(level);
                Log.d(TAG, "onTrimMemory MODERATE — low priority + unified video cache trimmed");
            }
        } catch (Exception e) {
            Log.w(TAG, "onTrimMemory error: " + e.getMessage());
        }
    }

    private long lastOutboxKickAt;
    /**
     * Global reconnect hook for the offline message queue: when a VALIDATED internet network appears,
     * un-park queued messages and flush them right away — independent of which screen is open.
     */
    private void registerOutboxNetworkKick() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            android.net.NetworkRequest req = new android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .build();
            cm.registerNetworkCallback(req, new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - lastOutboxKickAt < 2000L) return;   // debounce flapping callbacks
                    lastOutboxKickAt = now;
                    com.callx.app.sync.OfflineOutbox.kick(CallxApp.this);
                    com.callx.app.activities.ShareSendService.retryPending(CallxApp.this);
                }
            });
        } catch (Exception ignored) {
            // never let a connectivity quirk break app start; WorkManager's CONNECTED constraint still applies
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Ultra Advanced Cache System init
    // ──────────────────────────────────────────────────────────────
    private void initCacheSystem() {
        try {
            CacheManager cacheManager = CacheManager.getInstance(this);
            // preloadTopChats() runs early via preloadChatsEarly() (v803)
            SyncWorker.schedule(this);
            // Durable chat writes are independent from the visible chat
            // screen. Schedule the network-constrained outbox on every
            // process start so force-stop/app-kill recovery is automatic.
            com.callx.app.sync.OfflineOutbox.schedule(this);
            if (FirebaseAuth.getInstance().getCurrentUser() != null) {
                com.callx.app.sync.OfflineOutbox.recoverSharedUploads(
                        this, FirebaseUtils.getCurrentUid(), PROCESS_STARTED_AT);
            }
            registerOutboxNetworkKick();

            // Start global status cache — ek baar Firebase read, pure app mein reuse
            if (FirebaseAuth.getInstance().getCurrentUser() != null) {
                String uid = FirebaseUtils.getCurrentUid();
                runWhenUiNeeded(() -> StatusCacheManager.getInstance(this).startListening(uid));
            }

            // WhatsApp-level approach: don't run a permanent foreground
            // service just to "watch" for new statuses — that's what kept
            // the sticky "Watching for new statuses…" notification alive
            // in the tray the whole time the app was ever opened once.
            // CallxMessagingService#showStatus() already posts the status
            // notification directly from the FCM "status" push (including
            // the app-killed case, since FCM wakes the process on its own)
            // — StatusBackgroundService's realtime listeners were fully
            // redundant with that path and never actually got started by
            // it. Left the service class/manifest entry in place in case
            // it's wired up again later; just no longer auto-started here.
            Log.d(TAG, "Ultra Advanced Cache System initialized");
        } catch (Exception e) {
            Log.w(TAG, "Cache init error: " + e.getMessage());
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Foreground tracking + FIX #5: guaranteed analytics flush
    //
    // FIX #5: When sActivityRefs drops to 0 (all activities stopped,
    //   app going to background), call CacheAnalytics.flushNow().
    //   This guarantees analytics are written to SharedPreferences
    //   BEFORE the OS can send SIGKILL.
    //   SIGKILL can only arrive after onStop() returns, so this flush
    //   always completes in time.
    // ──────────────────────────────────────────────────────────────
    // WhatsApp-style background grace period: chhoti background trips
    // (notification check, 2-3 second app-switch) par turant presence/ack
    // disconnect NAHI karte — sirf agar app is duration se zyada der
    // background me rahe tabhi goOffline() fire hota hai. Foreground pe
    // wapas aane se pehle hi cancel ho jaye to koi disconnect/reconnect
    // hota hi nahi (bilkul WhatsApp jaisa "halka connection zinda" behavior).
    private static final long BACKGROUND_GRACE_MS = 2 * 60 * 1000L; // 2 minutes
    private final android.os.Handler backgroundGraceHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable pendingGoOffline;

    private void registerForegroundTracking() {
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {

            @Override public void onActivityCreated(Activity a, Bundle s) {}

            @Override public void onActivityStarted(Activity a) {
                if (sActivityRefs == 0) {
                    // App is coming back to foreground within (or after) the
                    // grace window — cancel any pending offline-flip first.
                    if (pendingGoOffline != null) {
                        backgroundGraceHandler.removeCallbacks(pendingGoOffline);
                        pendingGoOffline = null;
                    }
                    // goOnline() itself no-ops if we never actually went
                    // offline (isOnline still true) — so a quick app-switch
                    // inside the grace window causes zero Firebase writes.
                    com.callx.app.utils.PresenceManager.getInstance().goOnline();
                }
                sActivityRefs++;
            }

            @Override public void onActivityResumed(Activity a) {
                if (!(a instanceof LockScreenActivity)
                        && !(a instanceof AuthActivity)
                        && !AppLockManager.knownDisabled(a)) {
                    // FIX-AL1: Singleton use karo — heavy EncryptedSharedPreferences
                    // init har resume pe nahi hoga
                    AppLockManager lm = AppLockManager.getInstance(a);
                    // FIX-AL2: shouldLockNow() delay check karta hai — pehle hamesha lock hota tha
                    if (lm.isLockEnabled() && !LockScreenActivity.isUnlocked(a) && lm.shouldLockNow()) {
                        a.startActivity(new Intent(a, LockScreenActivity.class));
                    }
                }
            }

            @Override public void onActivityPaused(Activity a) {}

            @Override public void onActivityStopped(Activity a) {
                if (sActivityRefs > 0) sActivityRefs--;

                if (sActivityRefs == 0) {
                    // All activities stopped — app going to background.
                    //
                    // Don't flip presence offline immediately: schedule it
                    // BACKGROUND_GRACE_MS out. onActivityStarted() above
                    // cancels this if the user comes back before it fires —
                    // so brief switches (notification pull-down, another
                    // app for a few seconds) never touch Firebase at all,
                    // exactly like WhatsApp keeping a light connection alive.
                    if (pendingGoOffline != null) {
                        backgroundGraceHandler.removeCallbacks(pendingGoOffline);
                    }
                    pendingGoOffline = () -> {
                        com.callx.app.utils.PresenceManager.getInstance().goOffline();
                        pendingGoOffline = null;
                    };
                    backgroundGraceHandler.postDelayed(pendingGoOffline, BACKGROUND_GRACE_MS);

                    // FIX #5: flush analytics NOW before OS can SIGKILL
                    try {
                        CacheAnalytics.getInstance(CallxApp.this).flushNow();
                    } catch (Exception e) {
                        Log.w(TAG, "Analytics flush on background: " + e.getMessage());
                    }

                    // FIX-AL2: Background timestamp record karo (auto-lock delay ke liye)
                    // resetUnlock tabhi karo jab delay = 0 (immediately)
                    AppLockManager lm = AppLockManager.getInstance(CallxApp.this);
                    lm.recordBackgroundTime();
                    if (lm.getAutoLockDelayMs() == AppLockManager.DELAY_IMMEDIATELY) {
                        // Immediately lock — session reset karo abhi
                        LockScreenActivity.resetUnlock(CallxApp.this);
                    } else {
                        // Delay mode — session reset nahi karo abhi.
                        // onActivityResumed mein shouldLockNow() check karega.
                        // Agar delay expire ho gaya hoga to lock lagega.
                        LockScreenActivity.resetUnlock(CallxApp.this);
                        // Note: resetUnlock always karo taaki delay expire hone ke baad
                        // fresh lock dikhaye — shouldLockNow() timestamp se decide karega.
                    }
                }
            }

            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}
        });
    }

    // ──────────────────────────────────────────────────────────────
    private void cacheMyPhotoUrl() {
        try {
            if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
            String uid = FirebaseUtils.getCurrentUid();
            FirebaseDatabase.getInstance(Constants.DB_URL)
                .getReference("users").child(uid).child("photoUrl")
                .addValueEventListener(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot s) {
                        Object v = s.getValue();
                        sMyPhotoUrl = v == null ? "" : String.valueOf(v);
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });
        } catch (Exception ignored) {}
    }

    // ── Android App Links — Auto Domain Verification ──────────────────────
    // Android 12+ (API 31+) pe DomainVerificationManager se check karo.
    // Agar domain verified nahi hai, user ko settings mein bhejo automatically.
    // Older Android pe ye silently skip hota hai — wahan assetlinks.json
    // install time pe verify ho jaata hai.
    private void checkAndRequestDomainVerification() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return; // API 31+
        try {
            DomainVerificationManager manager =
                getSystemService(DomainVerificationManager.class);
            if (manager == null) return;
            DomainVerificationUserState userState =
                manager.getDomainVerificationUserState(getPackageName());
            if (userState == null) return;

            // Check karo — callx-server.onrender.com verified hai ya nahi
            java.util.Map<String, Integer> hostToStateMap = userState.getHostToStateMap();
            boolean verified = false;
            for (java.util.Map.Entry<String, Integer> entry : hostToStateMap.entrySet()) {
                if (entry.getKey().contains("onrender.com") &&
                    entry.getValue() == DomainVerificationUserState.DOMAIN_STATE_VERIFIED) {
                    verified = true;
                    break;
                }
            }

            if (!verified) {
                // Verified nahi — system ko re-verify trigger karne do
                // User ko settings mein nahi bhejna — bas log karo
                Log.i(TAG, "[AppLinks] Domain not yet verified, will retry on next launch");
            } else {
                Log.i(TAG, "[AppLinks] Domain verified ✓");
            }
        } catch (Exception e) {
            Log.w(TAG, "[AppLinks] Verification check failed: " + e.getMessage());
        }
    }

    // ──────────────────────────────────────────────────────────────
    private void createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm =
            (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();

        makeChannel(nm, Constants.CHANNEL_CALLS, "Incoming Calls",
            NotificationManager.IMPORTANCE_HIGH, true, true, attrs,
            android.app.Notification.VISIBILITY_PUBLIC, true);

        makeChannel(nm, Constants.CHANNEL_CALLS_INCOMING, "Incoming Ring",
            NotificationManager.IMPORTANCE_HIGH, true, true, attrs,
            android.app.Notification.VISIBILITY_PUBLIC, true);

        // HUN-FIX: IMPORTANCE_HIGH required for heads-up notification (peeking banner)
        // No ringtone (null sound), vibrate ON, badge ON, public lock-screen visibility
        // Channel ID bumped to v2 in Constants — forces Android to recreate with correct importance
        makeChannel(nm, Constants.CHANNEL_CALLS_MISSED, "Missed Calls",
            NotificationManager.IMPORTANCE_HIGH, true, false, null,
            android.app.Notification.VISIBILITY_PUBLIC, true);

        makeChannel(nm, Constants.CHANNEL_MESSAGES, "Messages",
            NotificationManager.IMPORTANCE_HIGH, true, false, null,
            android.app.Notification.VISIBILITY_PRIVATE, false);

        makeChannel(nm, Constants.CHANNEL_GROUPS, "Group Messages",
            NotificationManager.IMPORTANCE_HIGH, true, false, null,
            android.app.Notification.VISIBILITY_PRIVATE, true);

        makeChannel(nm, Constants.CHANNEL_GROUPS_MUTED, "Group Messages (Muted)",
            NotificationManager.IMPORTANCE_LOW, false, false, null,
            android.app.Notification.VISIBILITY_PRIVATE, false);

        makeChannel(nm, Constants.CHANNEL_STATUS, "Status / Story",
            NotificationManager.IMPORTANCE_DEFAULT, false, false, null,
            android.app.Notification.VISIBILITY_PUBLIC, false);

        makeChannel(nm, Constants.CHANNEL_REQUESTS, "Contact Requests",
            NotificationManager.IMPORTANCE_HIGH, true, false, null,
            android.app.Notification.VISIBILITY_PUBLIC, false);

        makeChannel(nm, Constants.CHANNEL_BLOCK, "Blocked Senders",
            NotificationManager.IMPORTANCE_HIGH, false, false, null,
            android.app.Notification.VISIBILITY_PUBLIC, false);

        makeChannel(nm, Constants.CHANNEL_MUTED, "Muted Conversations",
            NotificationManager.IMPORTANCE_LOW, false, false, null,
            android.app.Notification.VISIBILITY_PRIVATE, false);

        // Emoji reaction notifications — background/killed-state safe (see
        // PushNotify.notifyMessageReaction / notifyGroupMessageReaction and
        // CallxMessagingService#handleMessageReaction).
        // HUN-FIX: was IMPORTANCE_DEFAULT — that's why heads-up (peeking banner)
        // never showed for reactions. Android 8+ ONLY shows heads-up when the
        // channel importance is IMPORTANCE_HIGH; NotificationCompat.Builder's
        // setPriority() is ignored on O+, only the channel importance matters.
        makeChannel(nm, Constants.CHANNEL_REACTIONS, "Message Reactions",
            NotificationManager.IMPORTANCE_HIGH, true, false, null,
            android.app.Notification.VISIBILITY_PRIVATE, false);

        // Group call channels
        NotificationChannel gcallIn = new NotificationChannel(
            Constants.CHANNEL_GROUP_CALLS_INCOMING, "Incoming Group Calls",
            NotificationManager.IMPORTANCE_HIGH);
        gcallIn.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), attrs);
        gcallIn.enableVibration(true);
        gcallIn.setVibrationPattern(new long[]{0, 500, 250, 500});
        gcallIn.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
        gcallIn.setShowBadge(true);
        nm.createNotificationChannel(gcallIn);

        makeChannel(nm, Constants.CHANNEL_GROUP_CALLS_ONGOING, "Ongoing Group Call",
            NotificationManager.IMPORTANCE_LOW, false, false, null,
            android.app.Notification.VISIBILITY_PUBLIC, false);

        makeChannel(nm, Constants.CHANNEL_GROUP_CALLS_MISSED, "Missed Group Calls",
            NotificationManager.IMPORTANCE_DEFAULT, true, false, null,
            android.app.Notification.VISIBILITY_PRIVATE, true);

        makeChannel(nm, Constants.CHANNEL_STATUS_BG_SERVICE, "Status Sync Service",
            NotificationManager.IMPORTANCE_MIN, false, false, null,
            android.app.Notification.VISIBILITY_SECRET, false);

        // ── Channel post notifications ─────────────────────────────────────
        makeChannel(nm, "channel_posts", "Channel Updates",
            NotificationManager.IMPORTANCE_DEFAULT, false, false, null,
            android.app.Notification.VISIBILITY_PUBLIC, true);
    }

    @Override
    public void onTerminate() {
        ReelCacheManager.release();
        XTweetCacheManager.release(); // X tweet video cache
        StatusVideoCacheManager.release();
        UnifiedVideoCacheManager.release();
        super.onTerminate();
    }

    private static void makeChannel(NotificationManager nm,
                                    String id, String name, int importance,
                                    boolean vibrate, boolean sound,
                                    AudioAttributes attrs, int lockscreen,
                                    boolean badge) {
        NotificationChannel ch = new NotificationChannel(id, name, importance);
        ch.enableVibration(vibrate);
        if (sound && attrs != null)
            ch.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), attrs);
        else
            ch.setSound(null, null);
        ch.setLockscreenVisibility(lockscreen);
        ch.setShowBadge(badge);
        nm.createNotificationChannel(ch);
    }
}
