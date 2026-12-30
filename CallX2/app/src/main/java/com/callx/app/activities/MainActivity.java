package com.callx.app.activities;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import androidx.appcompat.app.AppCompatActivity;
import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.viewpager2.widget.ViewPager2;
import com.bumptech.glide.Glide;
import com.callx.app.cache.ChatAvatarBinder;
import com.callx.app.cache.AvatarVersionSyncManager;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions;
import com.bumptech.glide.request.RequestOptions;
import com.callx.app.R;
import com.callx.app.adapters.ViewPagerAdapter;
import com.callx.app.databinding.ActivityMainBinding;
import com.callx.app.utils.Constants;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import com.google.firebase.messaging.FirebaseMessaging;
import com.callx.app.notifications.ReelNotificationsActivity;
import com.callx.app.workers.StoryNotificationWorker;
import com.callx.app.feed.ReelsFragment;
import com.callx.app.utils.AppUpdateManager;
import android.animation.ObjectAnimator;
import com.callx.app.upload.ReelUploadActivity;
import com.callx.app.profile.UserReelsActivity;
  import android.view.View;
  import android.widget.TextView;
  import android.widget.ImageButton;
  import android.widget.ImageView;
  import com.bumptech.glide.Glide;
  import de.hdodenhof.circleimageview.CircleImageView;
  import com.callx.app.feed.XActivity;
  import com.callx.app.notifications.XNotificationWorker;
  import com.callx.app.utils.XFirebaseUtils;
  import com.callx.app.home.YouTubeActivity;
  import com.callx.app.notifications.YouTubeNotificationWorker;
  import com.callx.app.utils.YouTubeFirebaseUtils;
  import android.graphics.Bitmap;
  import android.graphics.BitmapShader;
  import android.graphics.Canvas;
  import android.graphics.Paint;
  import android.graphics.Shader;
  import android.graphics.drawable.BitmapDrawable;
  import com.bumptech.glide.request.target.CustomTarget;
  import com.bumptech.glide.request.transition.Transition;
  import androidx.annotation.Nullable;
import com.callx.app.group.NewGroupActivity;
import com.callx.app.services.CallForegroundService;
import com.callx.app.compose.NewStatusActivity;
import com.callx.app.hub.GamesHubActivity;
import com.callx.app.feed.ReelChatDockedPlayer;
import com.callx.app.feed.ReelDisplayModeListener;
import com.callx.app.social.ReelDisplayModeBottomSheet;
import com.callx.app.utils.ReelDisplayModePrefs;
import com.callx.app.utils.OptionalPermissionPrefs;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import com.callx.app.audio.GlobalVoicePlaybackManager;
import com.callx.app.conversation.ChatActivity;

public class MainActivity extends AppCompatActivity
        implements com.callx.app.feed.ReelDisplayModeListener,
                   com.callx.app.social.ReelDisplayModeBottomSheet.OnModeSelectedListener {

    private ActivityMainBinding binding;

    // v240 — splash-hold gate (see onCreate/installSplashScreen). Captured
    // as early as possible so the elapsed-time cap is measured from
    // Activity creation, not from further down onCreate.
    private static final long sProcessStartMs = android.os.SystemClock.elapsedRealtime();
    // Cap on how long the splash icon is allowed to stay up waiting for
    // AppDatabase's warm-up. Tuned to cover the common-case cold open
    // without risking the "app looks frozen" perception on a genuinely
    // slow device — past this, MainActivity proceeds and ChatsFragment
    // pays whatever DB-open cost is left, exactly like before this fix.
    private static final long SPLASH_MAX_HOLD_MS = 500L; // v803: was 1200 — cold start never waits >0.5s on DB warm-up; Chats paints its own loading state

    // My profile cache — for UserReelsActivity launch
    private String myName     = "";
    private String myPhotoUrl = "";

    // ── Chat-tab docked reel player ──────────────────────────────────────────
    /** Manages the mini floating reel overlay shown when user leaves Reels for Chat. */
    private ReelChatDockedPlayer dockedPlayer;
    /** Tracks the ViewPager2 page position BEFORE the current switch. */
    private int prevTabPosition = TAB_CHATS;

    // ── Voice-note mini player (WhatsApp-style persistent playback) ──────
    private final GlobalVoicePlaybackManager.Listener voiceMiniPlayerListener =
            new GlobalVoicePlaybackManager.Listener() {
        @Override public void onPlaybackStarted(String messageId, String chatId, String partnerUid,
                                                  String displayName, String avatarUrl, boolean outgoing) {
            runOnUiThread(() -> scheduleMiniPlayerUpdate());
        }
        @Override public void onPlaybackToggled(String messageId, boolean playing) {
            runOnUiThread(() -> scheduleMiniPlayerUpdate());
        }
        @Override public void onPlaybackStopped(String messageId) {
            runOnUiThread(() -> scheduleMiniPlayerUpdate());
        }
    };

    // v1357 PERF: Started + Toggled fire back-to-back, and while a chat is on top every play/pause fires again. Resumed (user is
    // looking at this screen) -> apply at once (play/pause must feel instant). Not resumed (chat on top) -> ONE coalesced
    // update ~300 ms later, so the ViewStub inflate + avatar bind never land on the chat's tap-to-sound frame.
    private final Handler miniUpdateHandler = new Handler(Looper.getMainLooper());
    private boolean miniUpdatePending = false;
    private final Runnable miniUpdateRunnable = () -> { miniUpdatePending = false; updateVoiceMiniPlayer(); };

    private void scheduleMiniPlayerUpdate() {
        if (isActivityResumed()) {
            if (miniUpdatePending) { miniUpdateHandler.removeCallbacks(miniUpdateRunnable); miniUpdatePending = false; }
            updateVoiceMiniPlayer();
        } else if (!miniUpdatePending) {
            miniUpdatePending = true;
            miniUpdateHandler.postDelayed(miniUpdateRunnable, 300L);
        }
    }

    // PERF: resolved once in setupVoiceMiniPlayer() instead of re-running
    // findViewById() down the view tree on every updateVoiceMiniPlayer()
    // call (which fires on every toggle/start/stop AND every onResume).
    private View miniPlayerBanner;
    private ImageButton miniPlayerBtnPlay;
    private ImageView miniPlayerIvBadge;       // v1490
    private int miniPlayerBadgeMusic = -1;     // v1490: -1 unknown, 0 mic, 1 music note
    private TextView miniPlayerTvName;
    private CircleImageView miniPlayerIvAvatar;
    // PERF: last avatar URL actually loaded into the mini player — skips
    // re-issuing a Glide request when a toggle/resume refresh has nothing
    // new to show (Glide's own memory cache makes a repeat load cheap, but
    // skipping the call entirely avoids even that lookup on a path that
    // can run several times a second while scrubbing play/pause).
    private String miniPlayerLoadedAvatarUrl;
    private String miniPlayerShownName;   // v1357
    private int miniPlayerShowsPause = -1;   // v949: -1 unknown, 0 play icon, 1 pause icon


      // ── X Module ────────────────────────────────────────────────────────────────
      private ValueEventListener xNotifBadgeListener;
      private int xUnreadCount = 0;

      // ── YouTube Module ───────────────────────────────────────────────────────
      private ValueEventListener ytNotifBadgeListener;
      private int ytUnreadCount = 0;

      // ── Games Module ─────────────────────────────────────────────────────────
      // No badge listener needed for now — Games has no notifications yet

    // Notification badge counter
    private int totalNotifUnread = 0;
    private int notifChatUnread   = 0;
    private int notifGroupUnread  = 0;
    private int notifReelUnread   = 0;
    private int notifCallUnread   = 0;
    // Status unseen count — included in the header notification ball
    private int notifStatusUnread = 0;
    private final java.util.Map<Integer, Integer> navBadgeCounts =
            new java.util.HashMap<>();
    private String lastNotificationBadgeText;
    private boolean badgeListenersAttached;
    private String badgeListenersUid;

    // Firebase listeners — attached only while MainActivity is started.
    private ValueEventListener missedCallsListener;
    private com.google.firebase.database.Query missedCallsQuery;   // v1158: bounded (startAt lastSeen, last 100)
    // v554: unseen-status badge listens per contact (status/{uid}) instead of the whole status root.
    private final java.util.Map<String, ValueEventListener> statusBadgeListeners = new java.util.HashMap<>();
    private final java.util.Map<String, DataSnapshot> statusBadgeSnaps = new java.util.HashMap<>();
    // Raw per-group unread from userGroups/{me}; badge excludes muted/archived
    // groups (those lists are kept in "group_list_settings" prefs by
    // GroupChatListSource), so it is recomputed when either changes.
    private final java.util.Map<String, Long> groupUnreadById = new java.util.HashMap<>();
    private android.content.SharedPreferences groupListPrefs;
    private android.content.SharedPreferences.OnSharedPreferenceChangeListener groupPrefsListener;

    private void recomputeGroupBadge() {
        java.util.Set<String> muted = groupListPrefs == null ? java.util.Collections.<String>emptySet()
                : groupListPrefs.getStringSet("muted_ids", java.util.Collections.<String>emptySet());
        java.util.Set<String> archived = groupListPrefs == null ? java.util.Collections.<String>emptySet()
                : groupListPrefs.getStringSet("archived", java.util.Collections.<String>emptySet());
        int unread = 0;
        int threads = 0;
        for (java.util.Map.Entry<String, Long> e : groupUnreadById.entrySet()) {
            long u = e.getValue() == null ? 0L : e.getValue();
            if (u <= 0 || muted.contains(e.getKey()) || archived.contains(e.getKey())) continue;
            unread += u;
            threads++;
        }
        groupBadgeUnread = unread;
        refreshChatsNavBadge();
        notifGroupUnread = threads;
        updateNotifBadge();
    }
    private ValueEventListener unreadReelNotifsListener;
    private com.google.firebase.database.Query unreadReelNotifsQuery;   // v1158: last 100 only
    private final java.util.Map<DatabaseReference, ChildEventListener>
            storyStatusListeners = new java.util.HashMap<>();
    private boolean storyListenersLoading;
    // v757: ONE statusFeed/{me} listener (StatusFeedHub) replaces the per-contact status listeners;
    // the per-contact ones remain only as a fallback when the server feed is unavailable.
    private com.callx.app.utils.StatusFeedHub.Listener statusFeedListener;
    private java.util.Set<String> lastContactKeys;   // v1159: live contact uid set (child-delta), replaces full snapshot
    // v1159: contacts/{me} child-delta state -> no full-node loop on every lastMessage/unread change
    private final java.util.Map<String, Long> contactUnread = new java.util.HashMap<>();
    private final java.util.Set<String> contactKeySet = new java.util.HashSet<>();
    private long contactUnreadTotal = 0;
    private int contactUnreadThreads = 0;
    private boolean contactKeysDirty = false;
    private ChildEventListener contactsChildListener;
    private ChildEventListener statusSeenChildListener;
    private ChildEventListener userGroupsChildListener;
    private final java.util.Map<String, java.util.Set<String>> seenByOwner = new java.util.HashMap<>();
    private final android.os.Handler badgeDeltaHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable contactsDeltaRun = new Runnable() {
        @Override public void run() {
            String uid = badgeListenersUid;
            if (uid == null) return;
            chatBadgeUnread = (int) contactUnreadTotal;
            refreshChatsNavBadge();
            notifChatUnread = contactUnreadThreads;
            updateNotifBadge();
            favBadgeLive = true;
            updateFavBadge();   // heart-ed contact's badge rides on the same 40ms-debounced delta
            if (contactKeysDirty) {
                contactKeysDirty = false;
                lastContactKeys = new java.util.HashSet<>(contactKeySet);
                syncStatusBadgeListeners(uid, lastContactKeys);
                maybeStartLegacyStoryNotif(uid, lastContactKeys);
            }
        }
    };
    private final Runnable seenDeltaRun = new Runnable() {
        @Override public void run() {
            java.util.Map<String, java.util.Set<String>> m = new java.util.HashMap<>(seenByOwner);
            lastStatusSeenMap = m;
            scheduleStatusBadgeRecount();
        }
    };
    private final Runnable groupsDeltaRun = new Runnable() {
        @Override public void run() { recomputeGroupBadge(); }
    };
    private void scheduleBadgeDelta(Runnable r) {
        badgeDeltaHandler.removeCallbacks(r);
        badgeDeltaHandler.postDelayed(r, 40L);
    }
    // ── Header heart avatar (neon) ─────────────────────────────────────────
    // favUid != null  => header shows that contact's avatar + its unread badge instead of my avatar.
    // Unread comes from contactUnread (already maintained by the contacts/{me} child listener above),
    // so the badge costs zero extra network calls / listeners.
    private String favUid, favName, favPhoto;
    private View headerOnlineDot;
    private TextView headerFavBadge;
    private String lastFavBadgeText, lastHeaderAvatarUrl, favAvatar;
    private boolean favBadgeShown, favApplied;
    private boolean favBadgeLive;          // true after the first live contacts/{me} delta
    private int favCachedBadge;            // last known badge for favUid (cold start, before Firebase answers)
    private int favPersistedCount = -1;
    private static final String FAV_BADGE_KEY = "fav_badge";   // "uid|count" in nav_badge_cache (single entry)
    private android.content.SharedPreferences.OnSharedPreferenceChangeListener favPrefListener;

    private void applyHeaderFavorite() {
        com.callx.app.utils.HeaderFavStore.Fav f = com.callx.app.utils.HeaderFavStore.get(this, currentUid());
        final String nUid = f == null ? null : f.uid, nAvatar = f == null ? null : f.avatar;
        // The prefs listener fires once per changed key; skip repeats when nothing we show actually changed.
        if (favApplied && java.util.Objects.equals(nUid, favUid) && java.util.Objects.equals(nAvatar, favAvatar)
                && java.util.Objects.equals(f == null ? null : f.name, favName)) return;
        favApplied = true;
        final boolean uidChanged = !java.util.Objects.equals(nUid, favUid);
        favUid    = nUid;
        favName   = f == null ? null : f.name;
        favPhoto  = f == null ? null : f.photo;
        favAvatar = nAvatar;
        if (uidChanged) loadCachedFavBadge();
        if (uidChanged && favUid == null) {   // heart removed: drop the cached circle file(s), off the main thread
            final java.io.File dir = getCacheDir();
            new Thread(() -> {
                java.io.File[] old = dir.listFiles((d, n) -> n.startsWith("header_fav_avatar_v1_"));
                if (old != null) for (java.io.File o : old) o.delete();
            }, "header-fav-avatar-clean").start();
        }
        // My own "online" dot makes no sense on a contact's avatar.
        if (headerOnlineDot != null) headerOnlineDot.setVisibility(favUid == null ? View.VISIBLE : View.GONE);
        showHeaderAvatar();
        updateFavBadge();
    }

    /** Cold start: last badge count for the hearted contact, so it shows in the first frame (like v1170 nav badges). */
    private void loadCachedFavBadge() {
        favCachedBadge = 0;
        favPersistedCount = -1;
        if (favUid == null) return;
        try {
            String v = getSharedPreferences("nav_badge_cache", MODE_PRIVATE).getString(FAV_BADGE_KEY, null);
            if (v == null) return;
            int bar = v.indexOf('|');
            if (bar > 0 && favUid.equals(v.substring(0, bar))) {
                favCachedBadge = Integer.parseInt(v.substring(bar + 1));
                favPersistedCount = favCachedBadge;
            }
        } catch (Throwable ignored) { }
    }

    /** Cheap + idempotent: only touches the view when the text actually changes (same idiom as updateNotifBadge). */
    private void updateFavBadge() {
        final TextView b = headerFavBadge;
        if (b == null) return;
        // Early out: no heart and badge already hidden -> nothing to do (runs on every contacts delta).
        if (favUid == null && !favBadgeShown) return;
        int count = 0;
        if (favUid != null) {
            if (favBadgeLive) {
                Long n = contactUnread.get(favUid);
                count = n == null ? 0 : (int) Math.min(n, Integer.MAX_VALUE);
                if (count != favPersistedCount) {   // persist only on change, async apply()
                    favPersistedCount = count;
                    getSharedPreferences("nav_badge_cache", MODE_PRIVATE).edit()
                            .putString(FAV_BADGE_KEY, favUid + "|" + count).apply();
                }
            } else {
                count = favCachedBadge;
            }
        }
        if (count > 0) {
            String text = com.callx.app.ui.BadgeLabels.of(count);
            if (text != lastFavBadgeText) { b.setText(text); lastFavBadgeText = text; }
            if (b.getVisibility() != View.VISIBLE) b.setVisibility(View.VISIBLE);
            favBadgeShown = true;
        } else {
            lastFavBadgeText = null;
            if (b.getVisibility() != View.INVISIBLE) b.setVisibility(View.INVISIBLE);   // INVISIBLE = no relayout
            favBadgeShown = false;
        }
    }

    private void openFavChat() {
        if (favUid == null) return;
        Intent i = new Intent(this, ChatActivity.class);
        i.putExtra("partnerUid", favUid);
        if (favName != null && !favName.isEmpty()) i.putExtra("partnerName", favName);
        if (favPhoto != null && !favPhoto.isEmpty()) i.putExtra("partnerPhoto", favPhoto);
        startActivity(i);
        overridePendingTransition(0, 0);
    }

    private void applyContactUnread(DataSnapshot c) {
        String k = c.getKey();
        if (k == null) return;
        Long u = c.child("unread").getValue(Long.class);
        long nu = (u != null && u > 0) ? u : 0L;
        Long old = nu > 0 ? contactUnread.put(k, nu) : contactUnread.remove(k);
        long ov = old == null ? 0L : old;
        contactUnreadTotal += nu - ov;
        if (ov > 0 && nu == 0) contactUnreadThreads--;
        else if (ov == 0 && nu > 0) contactUnreadThreads++;
    }

    // Header/chrome views are resolved once from ViewBinding. These methods are
    // hit on tab changes and lifecycle callbacks, so walking the root view tree
    // there is unnecessary work.
    private View headerView;
    private View navContainerView;
    private TextView notificationBadgeView;
    private View returnToCallBannerView;
    private TextView returnToCallNameView;
    private TextView returnToCallTimerView;
    private View navDividerView;   // v1161
    private boolean chromeNavVisible;
    private boolean chromeHeaderVisible;
    private boolean chromeStateInitialized;

    // Cached profile/avatar state prevents a Firebase + Glide round trip on
    // every onResume (which happens whenever a child Activity is closed).
    private static final String PREFS_MAIN_PROFILE_CACHE = "main_header_cache";
    private static final long HEADER_CACHE_TTL_MS = 6 * 60 * 60 * 1000L;
    private String reelsAvatarLoadedUrl;
    private com.bumptech.glide.request.target.CustomTarget<Bitmap> reelsAvatarTarget;

    // Direct callback from the foreground call service; no reflection or
    // 500ms service-state polling is needed.
    private final CallForegroundService.StateListener callStateListener =
            () -> runOnUiThread(this::updateReturnToCallBanner);

    // Track already-notified status IDs so we don't re-notify on re-attach
    private final java.util.Set<String> notifiedStatusIds = new java.util.HashSet<>();

    // ── Tab history for Instagram-style back navigation ──────────────────
    private final java.util.Deque<Integer> tabHistoryStack = new java.util.ArrayDeque<>();
    private static final int TAB_CHATS  = 0;
    private static final int TAB_REELS  = 1;
    private static final int TAB_STATUS = 2;
    // Groups tab removed — groups now live inside the Chats list (filter chip "Groups").
    private static final int TAB_CALLS  = 3;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        com.callx.app.debug.TabOpenPerfLog.mark("MainActivity.onCreate start");
        // Kick off the async disk load of the tiny prefs files now; by the time the header reads them
        // (after inflate) they are already in memory, so no main-thread disk wait.
        com.callx.app.utils.HeaderFavStore.prefs(this);
        getSharedPreferences("nav_badge_cache", MODE_PRIVATE);
        // ── FASTEST-OPEN FIX: install the system splash screen FIRST ──────
        // Must be called before super.onCreate(). This makes the OS keep
        // showing the Theme.CallX.Splash icon/background (already on
        // screen since before Application.onCreate even ran) instead of
        // tearing it down for a blank window while the rest of onCreate
        // below does its work. Default dismiss condition is "this
        // Activity's first frame is drawn", which — since we now gate
        // everything behind the auth check right below — means the splash
        // stays up either through the brief auth-check-and-redirect (not
        // logged in) or straight through to the real UI being ready to
        // paint (logged in), never a blank/white flash in between.
        androidx.core.splashscreen.SplashScreen.installSplashScreen(this)
                // v240 — PERF FIX: "chats tab first open is a 500ms-3sec
                // blank/loading wait" — root cause was that the splash's
                // default dismiss condition (this Activity's first frame
                // drawn) fires the moment ChatsFragment's layout inflates,
                // which happens LONG before AppDatabase's real file-open +
                // migration cost (paid on the db-warmup thread, see
                // CallxApp) finishes. So the splash vanished instantly and
                // the user watched an empty Chat List for the real wait
                // instead — same total time, but felt like the app was
                // slow/broken rather than "still launching".
                //
                // v392 WHATSAPP-LEVEL FIX — this gate was written before
                // ChatSnapshotCache's SharedPreferences instant snapshot
                // (v210) existed, and never got revisited afterwards. Once
                // v210 landed, "the user watched an empty Chat List" is no
                // longer actually true for the common case (any user who's
                // opened the app before): ChatsFragment can repaint a real
                // chat list INSTANTLY from that plain-SharedPreferences
                // snapshot regardless of whether the encrypted Room DB is
                // warm yet. Holding the branded splash icon up to
                // SPLASH_MAX_HOLD_MS in that case was pure redundant wait
                // stacked on top of a problem v210 already solved — exactly
                // the extra ~200ms-1.2s that still made cold start feel
                // slower than WhatsApp even after v390/v391. Now: if a
                // snapshot exists, dismiss the splash immediately and let
                // ChatsFragment's own instant-snapshot path (already wired,
                // see its onCreateView) take over the very next frame — the
                // DB-warmup wait below is now reserved for the one case it's
                // actually still needed: a genuinely first-ever open (no
                // snapshot yet) where there'd otherwise be nothing to paint.
                .setKeepOnScreenCondition(() ->
                        !com.callx.app.chatlist.ChatSnapshotCache.hasSnapshot(this)
                                && !com.callx.app.db.AppDatabase.isDbWarmupComplete()
                                && (android.os.SystemClock.elapsedRealtime() - sProcessStartMs) < SPLASH_MAX_HOLD_MS);

        // MUST be called before super.onCreate / setContentView so the window
        // is configured for edge-to-edge before any layout pass happens.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        // Cutout mode set ONCE here (not toggled per tab-switch) — repeatedly
        // calling getWindow().setAttributes() on every Reels<->tab switch was
        // forcing a window relayout race that intermittently left nav_container
        // mismeasured/invisible after returning from Reels.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            android.view.WindowManager.LayoutParams attrs = getWindow().getAttributes();
            attrs.layoutInDisplayCutoutMode =
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                            ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                            : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(attrs);
        }

        super.onCreate(savedInstanceState);
        // v1100: remember which day/night mode this instance was built for (see onConfigurationChanged)
        createdNightKey = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        recreatedForNight = sNightRecreate;
        sNightRecreate = false;

        // ── FASTEST-OPEN FIX: auth check BEFORE inflating anything ────────
        // Old order inflated the ENTIRE ActivityMainBinding (toolbar,
        // ViewPager2 host, bottom nav, FAB, return-to-call banner, etc.)
        // and ran a full layout+draw pass EVERY cold start, even for a
        // logged-out user who was just about to get redirected straight to
        // AuthActivity anyway — pure wasted inflate + an extra Activity
        // hop on top. Checking first means the not-logged-in path (rare —
        // fresh install / after logout) redirects immediately with zero
        // wasted work, and the logged-in path (the common one) goes
        // straight into the real inflate below with nothing in front of it.
        // FirebaseAuth.getInstance().getCurrentUser() is a synchronous read
        // of the already-cached local auth state (no network call), so
        // this check itself costs effectively nothing.
        if (FirebaseAuth.getInstance().getCurrentUser() == null) {
            startActivity(new Intent(this, AuthActivity.class));
            overridePendingTransition(0, 0); // no slide — this isn't a real tab/screen transition
            finish();
            return;
        }

        // Align FirebaseAuth's photo with the app avatar (Google photo is not auto-used).
        // Delayed + async so it stays off the cold-start critical path.
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(com.callx.app.utils.AuthPhotoSync::sync, 3000);

        com.callx.app.debug.TabOpenPerfLog.mark("main inflate start");
        binding = com.callx.app.ui.NeonTheme.ON
                ? ActivityMainBinding.bind(getLayoutInflater().inflate(R.layout.activity_main_neon, null, false))
                : ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        cacheHeaderViews();
        com.callx.app.debug.TabOpenPerfLog.mark("main inflate done");
        binding.getRoot().getViewTreeObserver().addOnPreDrawListener(
                new android.view.ViewTreeObserver.OnPreDrawListener() {
                    @Override public boolean onPreDraw() {
                        binding.getRoot().getViewTreeObserver().removeOnPreDrawListener(this);
                        com.callx.app.debug.TabOpenPerfLog.mark("main first frame (pre-draw)");
                        binding.getRoot().post(() ->
                                com.callx.app.debug.TabOpenPerfLog.mark("main first frame drawn"));
                        return true;
                    }
                });

        // v391 WHATSAPP-LEVEL FIX — moved off the critical cold-start path.
        // See requestPermissions()'s own doc + OptionalPermissionPrefs for
        // the full root-cause explanation: this used to run synchronously
        // right here, and two of its three checks could launch a full
        // system Settings screen on every cold start, hijacking the
        // Activity before the Chats tab ever got to draw. The
        // POST_NOTIFICATIONS dialog is cheap and harmless to keep eager
        // (it's a lightweight system dialog, not a screen navigation), but
        // the two Settings-redirect checks are now gated to ask once ever
        // AND deferred with post() so they run after this frame is already
        // queued to draw — never in front of it.
        requestNotificationPermission();
        binding.getRoot().post(this::requestOptionalSettingsPermissionsOnce);
        binding.getRoot().post(this::offerRestoreOnce);
        // Step 4 (Instagram-style rollout): one-time forced "choose your
        // username" prompt for accounts created before real usernames
        // existed (their `username` is still just the phone number).
        // Deferred with post() same as the line above — a Firebase read
        // here, not blocking the cold-start render.
        binding.getRoot().post(this::checkUsernameMigrationOnce);

        // ── Handle tap from system reel notification (Doze / killed state) ─────
        // v1100: only on a real launch — a day/night recreate (or restore) must not replay the launch intent
        // (it would yank the user back to the deep-link tab / re-open the reel notification).
        if (savedInstanceState == null) {
            handleReelNotifIntent(getIntent());
            handleDeepLinkIntent(getIntent());  // Tab deep link
            // v1113: resume a group invite link that was tapped while logged out.
            android.net.Uri pendingJoin = JoinGroupActivity.consumePendingJoin(this);
            if (pendingJoin != null) {
                Intent j = new Intent(Intent.ACTION_VIEW, pendingJoin);
                j.setClass(this, JoinGroupActivity.class);
                startActivity(j);
            }
        }
        // ──────────────────────────────────────────────────────────────────────

        // v1166: NO setSupportActionBar — the toolbar is a plain view now (title = static
        // tv_toolbar_title, 3-dot = static btn_more_toolbar). Skips ActionBar/ToolbarWidgetWrapper
        // setup and the post-frame options-menu inflate that made the 3-dot appear late.
        binding.btnMoreToolbar.setOnClickListener(v -> showMoreMenu());
        // v1167: pre-build the Chats-tab popup once, when the main thread is idle after the first
        // frame, so the first tap is just show(). (Menus are static -> safe to cache per tab type.)
        binding.toolbar.post(() -> android.os.Looper.myQueue().addIdleHandler(() -> {
            if (!isFinishing() && !isDestroyed() && popupChats == null) popupChats = buildMoreMenu(true);
            return false;
        }));

        if (com.callx.app.ui.NeonTheme.ON) {
        android.text.SpannableString brand = new android.text.SpannableString("CallX");
        brand.setSpan(new android.text.style.ForegroundColorSpan(getColor(com.callx.app.core.R.color.neon_accent)), 4, 5, 0);
        binding.tvToolbarTitle.setText(brand);
        final android.widget.ImageView headerAvatar = findViewById(R.id.iv_header_avatar);
        headerOnlineDot = findViewById(R.id.v_header_online);
        headerFavBadge  = findViewById(R.id.tv_header_fav_badge);
        // Normal: avatar -> My account. When a contact is hearted: tap -> that chat.
        headerAvatar.setOnClickListener(v -> {
            if (favUid != null) openFavChat(); else startActivity(new Intent(this, AccountMenuActivity.class));
        });
        // ChatsFragment (feature-chat) writes the heart into HeaderFavStore prefs; this listener applies it
        // instantly. Pure local prefs -> no Firebase read/write, no new listener on the database.
        favPrefListener = (favPrefs, favKey) -> applyHeaderFavorite();
        com.callx.app.utils.HeaderFavStore.prefs(this).registerOnSharedPreferenceChangeListener(favPrefListener);
        applyHeaderFavorite();
        }

        binding.btnSearchToolbar.setOnClickListener(v -> {
            startActivity(new Intent(this, SearchActivity.class));
            overridePendingTransition(0, 0); // Tab switch — instant 0ms
        });

        binding.btnNotificationsToolbar.setOnClickListener(v -> {
            startActivity(new Intent(this, AllNotificationsActivity.class));
            overridePendingTransition(0, 0); // Tab switch — instant 0ms
        });

        setupVoiceMiniPlayer();
        setupReturnToCallBanner();

        // v244: avatar removed from toolbar — Settings (AccountMenuActivity)
        // now opens from the 3-dot overflow menu instead (see onOptionsItemSelected).

        binding.viewPager.setAdapter(new ViewPagerAdapter(this));
        com.callx.app.debug.TabOpenPerfLog.mark("viewPager adapter set");
        // Keep ViewPager2's default adaptive retention. A fixed limit of 1
        // eagerly creates the adjacent Reels fragment (and its player) on
        // every cold start; the default lets RecyclerView retain only what
        // the current layout actually needs.
        binding.viewPager.setOffscreenPageLimit(ViewPager2.OFFSCREEN_PAGE_LIMIT_DEFAULT);
        // v1158: pages are still created lazily (first visit), but once created they stay cached instead of being
        // recycled after two other tabs are visited (Chats/Status/Calls no longer rebuild their views on return).
        try {
            View vpChild = binding.viewPager.getChildAt(0);
            if (vpChild instanceof androidx.recyclerview.widget.RecyclerView) {
                ((androidx.recyclerview.widget.RecyclerView) vpChild).setItemViewCacheSize(3);
            }
        } catch (Throwable ignored) { /* best effort */ }
        
        // Initialize tab history with starting tab (chats)
        tabHistoryStack.push(TAB_CHATS);
        if (recreatedForNight && sTabHistory != null && !sTabHistory.isEmpty()) {   // v1101: keep back-navigation history
            tabHistoryStack.clear();
            tabHistoryStack.addAll(sTabHistory);
        }
        sTabHistory = null;
        // Bottom nav tap par instant switch (no scroll animation) — WhatsApp jaisa
        // v1162: LiteBottomNav tabs (order = pager order: Chats, Reels, Status, Calls).
        binding.bottomNav.addItem(R.id.nav_chats,  R.string.tab_chats,  R.drawable.ic_nav_chats_outline,  R.drawable.ic_nav_chats_filled);
        binding.bottomNav.addItem(R.id.nav_reels,  R.string.tab_reels,  R.drawable.ic_nav_reels_outline,  R.drawable.ic_nav_reels_filled);
        binding.bottomNav.addItem(R.id.nav_status, R.string.tab_status, R.drawable.ic_nav_status_outline, R.drawable.ic_nav_status_filled);
        binding.bottomNav.addItem(R.id.nav_calls,  R.string.tab_calls,  R.drawable.ic_nav_calls_outline,  R.drawable.ic_nav_calls_filled);
        seedReelsNavAvatarSync();   // v1169: Reels avatar is on the nav BEFORE the first frame (tiny raw file, <1 ms)
        seedNavBadgesSync();        // v1170: last-known badge counts are on the nav BEFORE the first frame
        // v1162: tab swipe is OFF on Chats/Status/Calls (no half-dragged Reels page while swiping, tabs switch
        // only by nav tap). It stays ON while on the Reels tab (nav is hidden there, swipe is the way out) unless
        // a multi-photo reel holds ReelTabSwipeLock.
        applyPagerSwipe(binding.viewPager.getCurrentItem());
        if (com.callx.app.ui.NeonTheme.ON) {
        neonBg = new com.callx.app.ui.NeonBackground(this);
        getWindow().setBackgroundDrawable(neonBg);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }
        applyChatsChrome(true);
        }
        // FIX: multi-photo reel ke left/right swipe se tab switch ho jaata tha —
        // Reels feature (different module) is deterministic backstop ke through
        // is pager ka swipe on/off karta hai jab tak koi multi-photo reel screen
        // par visible hai. See ReelTabSwipeLock for the full explanation.
        com.callx.app.utils.ReelTabSwipeLock.setController(
            enabled -> { reelSwipeAllowed = enabled; applyPagerSwipe(binding.viewPager.getCurrentItem()); });
        binding.viewPager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override public void onPageSelected(int position) {
                // Add to history stack if different from current top
                if (tabHistoryStack.isEmpty() || tabHistoryStack.peek() != position) {
                    tabHistoryStack.push(position);
                    if (tabHistoryStack.size() > 24) tabHistoryStack.removeLast();   // v949: was unbounded
                }
                
                int[] ids = {
                    R.id.nav_chats,
                    R.id.nav_reels,
                    R.id.nav_status,
                    R.id.nav_calls
                };
                // v1156: only sync when it actually differs — otherwise a tap (tap ->
                // setCurrentItem -> onPageSelected -> setSelectedItemId) re-enters the nav
                // listener / fires a bogus "reselected" event on every tab switch.
                if (position >= 0 && position < ids.length
                        && binding.bottomNav.getSelectedItemId() != ids[position])
                    binding.bottomNav.setSelectedItemId(ids[position]);
                updateFab(position);
                // First time ever landing on the Reels tab: ask the user which
                // display mode they want (Immersive vs Normal) before applying
                // any chrome visibility change for this tab.
                if (position == TAB_REELS && !com.callx.app.utils.ReelDisplayModePrefs.hasBeenAsked(MainActivity.this)) {
                    showReelDisplayModeFirstVisitChooser();
                }
                // Hide app's own header + bottom nav when Reels tab is active
                // (always, in both display modes); phone status/nav bar
                // visibility depends on the chosen Reels display mode.
                // v1162: only the cheap visibility flips run on the tap frame; the window-inset work
                // (setDecorFitsSystemWindows) and the Reels player hand-off run right after that frame is drawn,
                // so the nav indicator / ripple / new page appear first.
                applyPagerSwipe(position);
                updateNeonBgCover();
                applyReelsNavChrome(position == TAB_REELS);
                scheduleTabHeavyWork();
                prevTabPosition = position;
            }

            // v1204: backdrop comes back the moment a swipe starts (neighbour page shows through), and is dropped
            // again once the pager settles on Reels.
            @Override public void onPageScrollStateChanged(int state) { updateNeonBgCover(); }
        });

        binding.bottomNav.setOnItemSelectedListener(id -> {
            // false = instant switch (no scroll animation) — WhatsApp/Instagram jaisa snap
            if      (id == R.id.nav_chats)  { binding.viewPager.setCurrentItem(TAB_CHATS, false); }
            else if (id == R.id.nav_status) {
                binding.viewPager.setCurrentItem(TAB_STATUS, false);
                clearBadge(R.id.nav_status);
                // Also clear status contribution from header notification ball
                notifStatusUnread = 0;
                updateNotifBadge();
            }
            else if (id == R.id.nav_reels)  {
                binding.viewPager.setCurrentItem(TAB_REELS, false);
                clearBadge(R.id.nav_reels);
            }
            else if (id == R.id.nav_calls)  {
                binding.viewPager.setCurrentItem(TAB_CALLS, false);
                // Mark missed calls as seen
                getSharedPreferences("callx_prefs", MODE_PRIVATE).edit()
                    .putLong("last_seen_calls_ts", System.currentTimeMillis()).apply();
                clearBadge(R.id.nav_calls);
            }
            return true;
        });

        // v1156: WhatsApp-style — tapping the already-selected tab scrolls its list to top.
        binding.bottomNav.setOnItemReselectedListener(id -> {
            if (id != R.id.nav_chats) return;
            androidx.fragment.app.Fragment f = getSupportFragmentManager()
                    .findFragmentByTag("f" + binding.viewPager.getAdapter().getItemId(TAB_CHATS));
            if (f instanceof com.callx.app.chatlist.ChatsFragment)
                ((com.callx.app.chatlist.ChatsFragment) f).scrollToTop();
        });

        binding.fabAction.setOnClickListener(v -> {
            int pos = binding.viewPager.getCurrentItem();
            if      (pos == TAB_CHATS)  startActivity(new Intent(this, SearchActivity.class));
            else if (pos == TAB_STATUS) startActivity(new Intent(this, NewStatusActivity.class));
            else if (pos == TAB_REELS)  startActivity(new Intent(this, ReelUploadActivity.class));
            else                        startActivity(new Intent(this, SearchActivity.class));
        });

        // Everything that is NOT needed to draw the Chats tab now runs in ordered stages
        // (avatars -> badges/status prewarm -> background work), each after the previous one.
        scheduleStartupStages();
    }

    // ── Staged cold start (WhatsApp/Instagram-style) ──────────────────────
    // Stage 1 (before this): inflate + Chats tab from its cached snapshot.
    // Stage 2 (after first frame): header/nav avatars.
    // Stage 3 (+~400ms): nav badges + Status card prewarm (startBadgeListeners).
    // Stage 4 (+~2.5s):  FCM token, in-app update check, YouTube notification worker.
    // Each task is queued and run one by one with a small gap so none of them stack on one frame.
    private final java.util.ArrayDeque<Runnable> startupQueue = new java.util.ArrayDeque<>();
    private final android.os.Handler startupHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean startupBadgesStarted = false;

    private void scheduleStartupStages() {
        // v1170: user-visible work first (badges, tab prewarm); the Reels nav avatar is already seeded synchronously in
        // onCreate, so loadReelsAvatarIntoNavTab() is only the TTL refresh (queued early ONLY when nothing was seeded,
        // i.e. the very first launch). loadMyAvatar() just fills myName/myPhotoUrl for openMyReelsProfile() -> tail.
        if (reelsAvatarLoadedUrl == null) startupQueue.add(() -> loadReelsAvatarIntoNavTab());
        startupQueue.add(() -> { startupBadgesStarted = true; startBadgeListeners(); });
        startupQueue.add(() -> com.callx.app.feed.StatusCardViewPool.warm(this, 7)); // v952: Status carousel cards pre-inflated off-thread
        startupQueue.add(this::prewarmTabLayouts);   // v1157: first tap on Status/Calls/Reels no longer pays cold inflate
        startupQueue.add(() -> ReelsFragment.warmUp(this));   // v1236: cached first reel page + one pooled ExoPlayer ready before the first Reels tap
        if (reelsAvatarLoadedUrl != null) startupQueue.add(() -> loadReelsAvatarIntoNavTab());
        startupQueue.add(() -> loadMyAvatar());
        if (!recreatedForNight) {   // v1101: already done this launch — a theme rebuild must not redo network / worker work
            startupQueue.add(() -> refreshFcmToken());
            startupQueue.add(() -> AppUpdateManager.check(this));
            startupQueue.add(() -> YouTubeNotificationWorker.schedule(this));
        }
        // Wait for the first frame, then drain.
        binding.getRoot().post(() -> android.view.Choreographer.getInstance().postFrameCallback(
                f -> startupHandler.postDelayed(this::drainStartupQueue, 150L)));
    }

    /**
     * v1157: inflate the Status / Calls / Reels fragment layouts once on a low-priority worker thread
     * and throw the result away. This warms class loading, the XML/resource caches and the drawable
     * cache, so the first real tab open (on the main thread) is much cheaper. Best effort: any view that
     * needs a Looper simply throws on the worker and is ignored.
     */
    private void prewarmTabLayouts() {
        final android.view.LayoutInflater li = getLayoutInflater().cloneInContext(this);
        final int[] layouts = { R.layout.fragment_status, R.layout.fragment_calls, R.layout.fragment_reels };
        final Thread t = new Thread(() -> {
            for (int id : layouts) {
                if (isFinishing() || isDestroyed()) return;
                try { li.inflate(id, null, false); } catch (Throwable ignored) { /* best effort */ }
            }
        }, "tab-prewarm");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    private void drainStartupQueue() {
        if (isFinishing() || isDestroyed()) { startupQueue.clear(); return; }
        Runnable r = startupQueue.poll();
        if (r == null) return;
        try { r.run(); } catch (Exception e) { android.util.Log.w("Startup", "stage task failed", e); }
        // Gap grows for the background-only tail (token/update/worker) so nothing competes with scrolling.
        long gap = startupQueue.size() <= 3 ? 1200L : 200L;
        startupHandler.postDelayed(this::drainStartupQueue, gap);
    }

    // Called when app is ALREADY running and user taps a reel notification or deep link
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleReelNotifIntent(intent);
        handleDeepLinkIntent(intent);  // Deep link handling
    }

    /** Handle incoming deep links from DeepLinkRouterActivity or direct App Links */
    private void handleDeepLinkIntent(Intent intent) {
        if (intent == null) return;
        String tab = intent.getStringExtra("open_tab");
        if (tab == null) return;
        switch (tab) {
            case "chats":        binding.viewPager.setCurrentItem(TAB_CHATS,  false); break;
            case "reels":        binding.viewPager.setCurrentItem(TAB_REELS,  false); break;
            case "status":       binding.viewPager.setCurrentItem(TAB_STATUS, false); break;
            case "groups":       binding.viewPager.setCurrentItem(TAB_CHATS,  false); break; // groups live in Chats now
            case "calls":        binding.viewPager.setCurrentItem(TAB_CALLS,  false); break;
        }
    }

    /** Navigate to ReelNotificationsActivity when user taps the system
     *  "notification" payload notification (Doze / extreme killed state).
     *  The FCM click_action "OPEN_REEL_NOTIFICATION" routes here via manifest
     *  intent-filter; the data extras carry reel_id etc. */
    private void handleReelNotifIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        boolean isReelNotif =
            "OPEN_REEL_NOTIFICATION".equals(action)
            || intent.hasExtra("reel_notif_type")
            || intent.hasExtra("reel_id");
        if (!isReelNotif) return;
        // Delay slightly so MainActivity finishes setup first
        binding.getRoot().post(() ->
            startActivity(new Intent(this, ReelNotificationsActivity.class)));
    }

    @Override protected void onResume() {
        com.callx.app.debug.TabOpenPerfLog.markOnce("MainActivity.onResume start");
        super.onResume();
        // v1101: came back after a day/night flip while stopped -> rebuild now and skip all the work below (it would be thrown away)
        if (nightModeMismatch()) { requestNightRecreate(); return; }
        int currentTab = binding.viewPager.getCurrentItem();
        boolean isReelsTab = currentTab == TAB_REELS;

        // v8: pick the docked mini reel player back up first — e.g. the user
        // just returned from ChatActivity with one still playing. Same
        // ExoPlayer instance, no reload, only the rendering surface moves.
        if (dockedPlayer != null && dockedPlayer.isActive() && !dockedPlayer.isShowing()) {
            dockedPlayer.attachToActivity(this);
        }

        // onResume doesn't represent a tab switch. If a docked session is
        // already active (just reattached above, or was already showing
        // before this pause/resume cycle) skip the normal dock/undock
        // transition below entirely — re-running it here would immediately
        // tear down the session we just reattached and rebuild a brand new
        // one from whatever ReelsFragment's internal pager happens to be on.
        boolean dockedAlreadyActive = dockedPlayer != null && dockedPlayer.isActive();
        if (!dockedAlreadyActive) {
            // Pass current tab as destination — onResume doesn't represent a "switch",
            // so we treat it as a no-op dock transition (normal resume path).
            notifyReelsTabVisibility(isReelsTab, currentTab);
        }
        applyReelsTabChrome(isReelsTab);
        // Feature 1: Return to Call Banner
        updateReturnToCallBanner();
        // Voice-note mini player — re-sync in case a clip started/stopped
        // while this Activity wasn't the one on screen (e.g. was paused
        // behind ChatActivity when playback state last changed).
        if (miniUpdatePending) { miniUpdateHandler.removeCallbacks(miniUpdateRunnable); miniUpdatePending = false; }   // v1357
        updateVoiceMiniPlayer();
        com.callx.app.debug.TabOpenPerfLog.markOnce("MainActivity.onResume end");
    }

    @Override protected void onStart() {
        com.callx.app.debug.TabOpenPerfLog.markOnce("MainActivity.onStart");
        super.onStart();
        CallForegroundService.addStateListener(callStateListener);
        // First start: badges are attached by startup stage 3 (after the Chats tab drew). Later starts: immediately.
        if (startupBadgesStarted) startBadgeListeners();
        updateReturnToCallBanner();
    }

    // ── Voice-note mini player ────────────────────────────────────────────
    // WhatsApp-style green strip — shown above the toolbar whenever
    // GlobalVoicePlaybackManager has an active voice note (playing OR
    // paused-but-still-active), which happens once the user leaves the
    // ChatActivity screen it was started from. See MessagePagingAdapter's
    // onDetachedFromRecyclerView for the hand-off that keeps it alive.
    private static void setNeonBg(View root, int id, android.graphics.drawable.Drawable d) {
        final View t = root.findViewById(id);
        if (t != null) t.setBackground(d);
    }

    private static void setToolbarIcon(android.widget.ImageButton b, android.content.Context c, int res, int px, int tint) {
        if (b == null) return;
        final android.graphics.Bitmap bmp = com.callx.app.ui.NeonIconCache.get(c, res, px, tint);
        if (bmp != null) b.setImageBitmap(bmp);
        else b.setImageResource(res);
    }

    private void cacheHeaderViews() {
        headerView = binding.appBarLayout;
        navContainerView = binding.bottomNav;   // v1156: wrapper removed — nav is the container itself
        notificationBadgeView = binding.tvNotifBadge;
        if (com.callx.app.ui.NeonTheme.ON) {
            final View root = binding.getRoot();
            final android.content.Context nc = root.getContext();
            setNeonBg(root, R.id.iv_header_avatar, com.callx.app.ui.NeonDrawables.headerAvatar(nc));
            setNeonBg(root, R.id.v_header_online, com.callx.app.ui.NeonDrawables.onlineDot(nc));
            setNeonBg(root, R.id.btn_search_toolbar, com.callx.app.ui.NeonDrawables.headerButton(nc));
            setNeonBg(root, R.id.btn_notifications_toolbar, com.callx.app.ui.NeonDrawables.headerButton(nc));
            setNeonBg(root, R.id.btn_more_toolbar, com.callx.app.ui.NeonDrawables.headerButton(nc));
            // v1197: badges are GONE until a count arrives -> built after first frame is queued, not in the inflate burst.
            root.post(() -> {
                setNeonBg(root, R.id.tv_header_fav_badge, com.callx.app.ui.NeonDrawables.badge(nc));
                setNeonBg(root, R.id.tv_notif_badge, com.callx.app.ui.NeonDrawables.badge(nc));
            });
        } else {
            // default theme: same code-built shared states as neon (was 3x ripple XML with ?attr + badge XML in activity_main)
            final View root = binding.getRoot();
            final android.content.Context dc = root.getContext();
            setNeonBg(root, R.id.btn_search_toolbar, com.callx.app.ui.DefaultDrawables.headerButton(dc));
            setNeonBg(root, R.id.btn_notifications_toolbar, com.callx.app.ui.DefaultDrawables.headerButton(dc));
            setNeonBg(root, R.id.btn_more_toolbar, com.callx.app.ui.DefaultDrawables.headerButton(dc));
            // toolbar icons: shared pre-tinted bitmaps (was 3x vector inflate + ?attr tint resolve + per-view mutate in activity_main.xml)
            final int ipx = Math.round(24f * dc.getResources().getDisplayMetrics().density);
            final int itint = androidx.core.content.ContextCompat.getColor(dc, R.color.text_primary);
            setToolbarIcon(binding.btnSearchToolbar, dc, com.callx.app.core.R.drawable.ic_search, ipx, itint);
            setToolbarIcon(binding.btnNotificationsToolbar, dc, R.drawable.ic_notifications, ipx, itint);
            setToolbarIcon(binding.btnMoreToolbar, dc, R.drawable.ic_more_vert_toolbar, ipx, itint);
            updateFab(binding.viewPager.getCurrentItem());   // FAB icon is no longer in XML: first frame must already have it
            root.post(() -> setNeonBg(root, R.id.tv_notif_badge, com.callx.app.ui.DefaultDrawables.pill(dc,
                    androidx.core.content.ContextCompat.getColor(dc, R.color.action_call_accept))));
        }
        // v949: return-to-call banner + voice mini player are ViewStubs, resolved lazily (ensureReturnBanner /
        // ensureMiniPlayer) — not even inflated unless a call / voice note is active.
        returnToCallBannerView = null;
        navDividerView = binding.navDivider;
        chromeStateInitialized = false;
    }

    private void setupReturnToCallBanner() {
        // v949: nothing at startup — see ensureReturnBanner().
    }

    private static final String[] CALL_DOTS = {"●○○", "○●○", "○○●"};

    /** Inflates the return-to-call strip (ViewStub) the first time a call is actually running. */
    private boolean ensureReturnBanner() {
        if (returnToCallBannerView != null) return true;
        if (binding.stubReturnToCall.getParent() == null) return false;
        returnToCallBannerView = binding.stubReturnToCall.inflate();
        returnToCallBannerView.setForeground(com.callx.app.ui.DefaultDrawables.selectable(returnToCallBannerView.getContext()));   // shared ripple state
        returnToCallNameView = returnToCallBannerView.findViewById(R.id.tv_return_to_call_name);
        returnToCallTimerView = returnToCallBannerView.findViewById(R.id.tv_return_to_call_timer);
        // ●/○ have different advances: pin the timer width once so the 500ms tick never re-layouts the AppBar.
        float w = 0f;
        for (String d : CALL_DOTS) w = Math.max(w, returnToCallTimerView.getPaint().measureText(d));
        returnToCallTimerView.setMinWidth((int) Math.ceil(w));
        returnToCallBannerView.setVisibility(View.GONE);
        returnToCallBannerView.setOnClickListener(v -> {
            Intent i = new Intent(this, com.callx.app.call.CallActivity.class);
            i.putExtra("partnerUid", CallForegroundService.activePartnerUid);
            i.putExtra("partnerName", CallForegroundService.activePartnerName);
            i.putExtra("partnerPhoto", CallForegroundService.activePartnerPhoto);
            i.putExtra("partnerThumb", CallForegroundService.activePartnerThumb);
            i.putExtra("callId", CallForegroundService.activeCallId);
            i.putExtra("video", CallForegroundService.activeIsVideo);
            i.putExtra("isCaller", CallForegroundService.activeIsCaller);
            i.putExtra("isRestore", true);
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        });
        return true;
    }

    private void setupVoiceMiniPlayer() {
        // v949: only the playback listener is registered at startup; the strip itself is a ViewStub.
        GlobalVoicePlaybackManager.getInstance().addListener(voiceMiniPlayerListener);
    }

    /** Inflates the voice mini-player strip (ViewStub) the first time a voice note is active. */
    private boolean ensureMiniPlayer() {
        if (miniPlayerBanner != null) return true;
        if (binding.stubVoiceMiniPlayer.getParent() == null) return false;
        View banner = binding.stubVoiceMiniPlayer.inflate();
        banner.setVisibility(View.INVISIBLE);   // v1356: INVISIBLE (not GONE) - toggling never requests a layout pass
        banner.setForeground(com.callx.app.ui.DefaultDrawables.selectable(banner.getContext()));   // shared ripple state (was ?attr in XML)
        // PERF: resolve every child view once here; updateVoiceMiniPlayer()
        // (the hot path — runs on every play/pause/start/stop and every
        // onResume) then just reads these fields instead of walking the
        // view tree again.
        miniPlayerBanner = banner;
        // v1356: banner is an overlay under the header (translationY = header bottom). Keep it glued if the header height
        // changes (return-to-call strip shows/hides). Listener exists only once the banner has been inflated.
        {   // v1358: binding.appBarLayout (not the headerView field, which is null before cacheHeaderViews())
            binding.appBarLayout.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (b != ob && miniPlayerWanted && miniPlayerBanner.getVisibility() == View.VISIBLE) {
                    miniPlayerBanner.animate().cancel();
                    miniPlayerBanner.setAlpha(1f);
                    miniPlayerBanner.setTranslationY(b);
                }
            });
        }
        banner.setContentDescription(getString(R.string.mini_player_now_playing));   // v1358: TalkBack label
        miniPlayerBtnPlay = banner.findViewById(R.id.btn_mini_player_play);
        miniPlayerTvName = banner.findViewById(R.id.tv_mini_player_name);
        miniPlayerIvAvatar = banner.findViewById(R.id.iv_mini_player_avatar);
        miniPlayerIvBadge = banner.findViewById(R.id.iv_mini_player_badge);
        miniPlayerBtnPlay.setBackground(com.callx.app.ui.DefaultDrawables.borderless(banner.getContext()));
        final View miniClose = banner.findViewById(R.id.btn_mini_player_close);
        if (miniClose != null) miniClose.setBackground(com.callx.app.ui.DefaultDrawables.borderless(banner.getContext()));

        miniPlayerBtnPlay.setOnClickListener(v ->
                GlobalVoicePlaybackManager.getInstance().togglePlayPause());

        banner.findViewById(R.id.btn_mini_player_close).setOnClickListener(v ->
                GlobalVoicePlaybackManager.getInstance().stopAndClear());

        // Tap anywhere else on the strip → reopen the chat this clip came
        // from, same as tapping the return-to-call banner reopens CallActivity.
        banner.setOnClickListener(v -> {
            final GlobalVoicePlaybackManager gm = GlobalVoicePlaybackManager.getInstance();
            final String mid = gm.getCurrentMessageId();
            final Intent i;
            if (gm.isGroup()) {
                // v1489: a clip played inside a GROUP used to do nothing here (partnerUid is null in groups).
                final String gid = gm.getCurrentChatId();
                if (gid == null || gid.isEmpty()) return;
                i = new Intent(this, com.callx.app.group.GroupChatActivity.class);
                i.putExtra("groupId", gid);
            } else {
                final String partnerUid = gm.getCurrentPartnerUid();
                if (partnerUid == null || partnerUid.isEmpty()) return;
                i = new Intent(this, ChatActivity.class);
                i.putExtra("partnerUid", partnerUid);
                if (!gm.isOutgoing()) {
                    String name = gm.getDisplayName();
                    String avatar = gm.getAvatarUrl();
                    if (name != null) i.putExtra("partnerName", name);
                    if (avatar != null) i.putExtra("partnerPhoto", avatar);
                }
            }
            // v1489 WhatsApp-style: open the chat AT the playing bubble (scroll + flash), not just the chat.
            if (mid != null && !mid.isEmpty()) {
                i.putExtra("jump_msg_id", mid);
                final long ts = gm.getCurrentMessageTs();
                if (ts > 0L) i.putExtra("jump_ts", ts);   // v1490: first pager attach is already anchored here (no Room lookup, no 2nd load)
            }
            startActivity(i);
            overridePendingTransition(0, 0);
        });
        return true;
    }

    // v1356: last target state applied to the overlay banner (true = shown / showing).
    private boolean miniPlayerWanted = false;

    // v1358: the strip is an overlay (no layout on show/hide). To keep the Chats search field visible, the Chats page
    // top padding grows by the strip height ONCE when a clip starts / stops (chat is on top then -> the pass is
    // folded into the first layout on return, nothing moves visibly and back-navigation adds no extra pass).
    private int miniInsetPx = 0;
    private boolean miniInsetCallbacksRegistered = false;

    private void applyMiniInsetTo(androidx.fragment.app.Fragment f) {
        if (!(f instanceof com.callx.app.chatlist.ChatsFragment)) return;
        final View v = f.getView();
        if (v == null) return;
        final Object t = v.getTag(R.id.tag_mini_inset);
        final int applied = t instanceof Integer ? (Integer) t : 0;
        if (applied == miniInsetPx) return;
        v.setPadding(v.getPaddingLeft(), v.getPaddingTop() - applied + miniInsetPx, v.getPaddingRight(), v.getPaddingBottom());
        v.setTag(R.id.tag_mini_inset, miniInsetPx);
    }

    private void setMiniPlayerInset(boolean on) {
        final int want = on ? Math.round(48f * getResources().getDisplayMetrics().density) : 0;
        if (!miniInsetCallbacksRegistered) {
            miniInsetCallbacksRegistered = true;
            getSupportFragmentManager().registerFragmentLifecycleCallbacks(
                    new androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                        @Override public void onFragmentViewCreated(androidx.fragment.app.FragmentManager fm,
                                androidx.fragment.app.Fragment f, View v, Bundle savedInstanceState) {
                            applyMiniInsetTo(f);
                        }
                    }, false);
        }
        if (want == miniInsetPx) return;
        miniInsetPx = want;
        for (androidx.fragment.app.Fragment f : getSupportFragmentManager().getFragments()) applyMiniInsetTo(f);
    }

    private float miniPlayerHeaderBottom() {
        if (headerView != null && headerView.getHeight() > 0) return headerView.getBottom();
        return 57f * getResources().getDisplayMetrics().density;   // before first layout: toolbar 56dp + 1px divider
    }

    private boolean isActivityResumed() {
        return getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED);
    }

    private void showMiniPlayer() {
        final View b = miniPlayerBanner;
        final float y = miniPlayerHeaderBottom();
        if (miniPlayerWanted && b.getVisibility() == View.VISIBLE) return;   // already shown / showing: nothing to do
        miniPlayerWanted = true;
        setMiniPlayerInset(true);
        b.animate().cancel();
        b.setVisibility(View.VISIBLE);
        if (!isActivityResumed()) {   // shown while the chat is on top: final state at once -> already in place when the user comes back
            b.setTranslationY(y); b.setAlpha(1f);
            return;
        }
        final float slide = 12f * getResources().getDisplayMetrics().density;
        b.setTranslationY(y - slide); b.setAlpha(0f);
        b.animate().translationY(y).alpha(1f).setDuration(160).withLayer().start();   // render thread only: no measure / layout
    }

    private void hideMiniPlayer() {
        final View b = miniPlayerBanner;
        if (b == null) return;
        miniPlayerWanted = false;
        setMiniPlayerInset(false);
        if (b.getVisibility() != View.VISIBLE) return;
        b.animate().cancel();
        if (!isActivityResumed()) { b.setVisibility(View.INVISIBLE); return; }
        final float slide = 12f * getResources().getDisplayMetrics().density;
        b.animate().translationY(b.getTranslationY() - slide).alpha(0f).setDuration(120).withLayer()
                .withEndAction(() -> { if (!miniPlayerWanted) b.setVisibility(View.INVISIBLE); }).start();
    }

    private void updateVoiceMiniPlayer() {
        if (binding == null) return;
        GlobalVoicePlaybackManager mgr = GlobalVoicePlaybackManager.getInstance();
        final boolean hasActive = mgr.hasActiveMessage();
        // header is INVISIBLE on the Reels tab -> the strip hides with it
        final boolean headerOn = headerView == null || headerView.getVisibility() == View.VISIBLE;
        if (!hasActive || !headerOn) {
            hideMiniPlayer();
            if (!hasActive) miniPlayerLoadedAvatarUrl = null;
            return;
        }
        // v1356: inflated as soon as a clip starts (the listener fires while the chat is open) -> no inflate on the way back
        if (!ensureMiniPlayer()) return;
        showMiniPlayer();

        final boolean playingNow = mgr.isPlaying();
        if (miniPlayerShowsPause != (playingNow ? 1 : 0)) {
            miniPlayerShowsPause = playingNow ? 1 : 0;
            miniPlayerBtnPlay.setImageDrawable(com.callx.app.ui.DefaultDrawables.res(this, playingNow ? R.drawable.ic_pause : R.drawable.ic_play));
        }

        // v1490: a SONG shows the music-note badge and its title (was: voice mic + "Voice message" / sender for songs too)
        final boolean musicNow = mgr.isMusic();
        if (miniPlayerIvBadge != null && miniPlayerBadgeMusic != (musicNow ? 1 : 0)) {
            miniPlayerBadgeMusic = musicNow ? 1 : 0;
            miniPlayerIvBadge.setImageDrawable(com.callx.app.ui.DefaultDrawables.res(this, musicNow ? R.drawable.ic_music_note : R.drawable.ic_mic));
        }
        String name = mgr.getDisplayName();
        if (musicNow) { final String t = mgr.getTitle(); if (t != null && !t.isEmpty()) name = t; }
        final String shownName = name != null && !name.isEmpty() ? name : (musicNow ? "Song" : "Voice message");
        if (!shownName.equals(miniPlayerShownName)) { miniPlayerShownName = shownName; miniPlayerTvName.setText(shownName); }   // v1357: skip identical setText (relayout of the label)

        // PERF: only touch Glide when the avatar actually changed — a
        // play/pause toggle re-renders this method without a new avatar,
        // so re-issuing the same load request every time is wasted work.
        String avatarUrl = mgr.getAvatarUrl();
        if (!java.util.Objects.equals(avatarUrl, miniPlayerLoadedAvatarUrl)) {
            miniPlayerLoadedAvatarUrl = avatarUrl;
            // FIX (avatar optimization wiring): this mini-player avatar is the same
            // chat partner shown in ChatListAdapter/ChatActivity, but was a raw
            // Glide.load() with no tier bucketing, no L2/L3 write-through, and no
            // shared cache entry with the rest of chat's avatar pipeline — every
            // play/pause-triggered rebind (guarded above) paid a fresh decode even
            // if the SAME partner's avatar was already hot in ChatAvatarL2Cache
            // from the chat list/ChatActivity. Now routed through ChatAvatarBinder
            // (34dp tier) so it reuses those entries instead of a separate copy,
            // and picks up AvatarVersionSyncManager's cached version for a
            // mid-session avatar change the same way chat list rows do.
            String partnerUid = mgr.getCurrentPartnerUid();
            long version = (partnerUid != null && !partnerUid.isEmpty())
                    ? AvatarVersionSyncManager.getInstance(this).getCachedVersion(partnerUid) : 0L;
            if (avatarUrl != null && !avatarUrl.isEmpty()) {
                ChatAvatarBinder.bind(this, miniPlayerIvAvatar, avatarUrl, version, R.drawable.ic_person,
                        com.callx.app.utils.AvatarSizeTier.forViewSizeDp(34));
            } else {
                miniPlayerIvAvatar.setImageDrawable(com.callx.app.ui.DefaultDrawables.res(this, R.drawable.ic_person));
            }
        }
    }

    // ── Feature 1: Return to Call Banner ─────────────────────────────────
    // WhatsApp-style green strip — tab dikhata hai jab user call mein ho aur
    // alag screen pe chala jaye. Tap karne par CallActivity wapas khul jaati hai.
    private final Handler bannerTickHandler = new Handler(Looper.getMainLooper());
    private int bannerDotIdx = -1;
    private final Runnable bannerTickRunnable = new Runnable() {
        @Override public void run() {
            if (!CallForegroundService.isRunning) {
                updateReturnToCallBanner();
                return;
            }
            if (returnToCallTimerView != null) {
                final int idx = (int) ((System.currentTimeMillis() / 500) % 3);
                if (idx != bannerDotIdx) {
                    bannerDotIdx = idx;
                    returnToCallTimerView.setText(CALL_DOTS[idx]);
                }
            }
            bannerTickHandler.postDelayed(this, 500);
        }
    };

    private void updateReturnToCallBanner() {
        boolean callActive = CallForegroundService.isRunning;
        if (callActive && !ensureReturnBanner()) return;
        if (!callActive && returnToCallBannerView == null) {
            bannerTickHandler.removeCallbacksAndMessages(null);
            return;
        }

        if (!callActive) {
            if (returnToCallBannerView.getVisibility() != View.GONE) {
                returnToCallBannerView.setVisibility(View.GONE);
            }
            bannerTickHandler.removeCallbacksAndMessages(null);
            return;
        }

        if (returnToCallBannerView.getVisibility() != View.VISIBLE) {
            returnToCallBannerView.setVisibility(View.VISIBLE);
        }
        String name = CallForegroundService.activePartnerName;
        if (returnToCallNameView != null) {
            String label = (name == null || name.isEmpty())
                    ? "Tap to return to call" : name + " · Tap to return";
            if (!label.contentEquals(returnToCallNameView.getText())) {
                returnToCallNameView.setText(label);
            }
        }

        // Only the visual timer is periodic; service state changes arrive via
        // StateListener, so this runnable never performs reflection/polling.
        // v949: ONE runnable for the activity's lifetime (was a new Runnable + a new String[] per update/tick),
        // and the label is only set when the dot index really changes.
        bannerTickHandler.removeCallbacks(bannerTickRunnable);
        bannerTickHandler.post(bannerTickRunnable);
    }

    @Override protected void onPause() {
        super.onPause();
        bannerTickHandler.removeCallbacksAndMessages(null);
    }

    @Override protected void onStop() {
        CallForegroundService.removeStateListener(callStateListener);
        detachBadgeListeners();
        bannerTickHandler.removeCallbacksAndMessages(null);
        super.onStop();
        // Some OEMs skip onUserLeaveHint; retain the PiP fallback.
        if (dockedPlayer != null && dockedPlayer.isShowing()
                && !dockedPlayer.isInPipMode()
                && !isFinishing()) {
            dockedPlayer.enterPipIfSupported();
        }
    }

    // ── Feature 5: Picture-in-Picture support ─────────────────────────────
    //
    // Three-layer PiP trigger strategy (most → least reliable):
    //
    //  Layer 1 — API 31+  setAutoEnterEnabled(true): system handles gesture-home
    //             nav automatically; onUserLeaveHint is NOT needed on these devices.
    //  Layer 2 — onUserLeaveHint(): fires on back-button / power-button home.
    //             Covers API 26-30 and older gesture models.
    //  Layer 3 — onStop(): last-resort fallback for ROM variants that skip both
    //             of the above (observed on some Xiaomi / MIUI builds).
    //
    // expandForPip() is called INSIDE enterPipIfSupported() BEFORE the system call
    // so the video surface is already full-window when PiP clips it — this prevents
    // the jarring "mini player → PiP" size jump.

    @Override
    public void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Layer 2 fallback — covers hardware home button + API 26-30 gesture
        if (dockedPlayer != null && dockedPlayer.isShowing()
                && !dockedPlayer.isInPipMode()) {
            dockedPlayer.enterPipIfSupported();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPipMode,
                                              android.content.res.Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPipMode, newConfig);

        // NOTE: do NOT guard with dockedPlayer.isShowing() here.
        // expandForPip() sets inPipMode=true, which means isShowing() may behave
        // differently depending on implementation. Track PiP state via isInPipMode flag.
        if (dockedPlayer == null) return;

        if (isInPipMode) {
            // Safety net: expand again in case the system triggered PiP via autoEnter
            // before our enterPipIfSupported() could call expandForPip() first.
            dockedPlayer.expandForPip();
        } else {
            // User swiped PiP overlay away or returned to the app → restore corner
            if (dockedPlayer.isInPipMode()) {
                dockedPlayer.restoreFromPip();
            }
        }
    }

    @Override protected void onDestroy() {
        if (popupChats != null) popupChats.dismiss();
        if (popupOther != null) popupOther.dismiss();
        // FIX: detach so a destroyed Activity's binding.viewPager can't be
        // touched by a stray lock()/unlock() call from a Reels fragment
        // still finishing off its own lifecycle.
        com.callx.app.utils.ReelTabSwipeLock.setController(null);
        startupHandler.removeCallbacksAndMessages(null);
        startupQueue.clear();
        com.callx.app.feed.StatusCardViewPool.release(); // v952: drop pooled card views (they hold this Activity)
        CallForegroundService.removeStateListener(callStateListener);
        detachBadgeListeners();
        if (favPrefListener != null) {
            com.callx.app.utils.HeaderFavStore.prefs(this).unregisterOnSharedPreferenceChangeListener(favPrefListener);
            favPrefListener = null;
        }
        GlobalVoicePlaybackManager.getInstance().removeListener(voiceMiniPlayerListener);
        miniUpdateHandler.removeCallbacksAndMessages(null);   // v1357
        com.callx.app.utils.StatusFeedHub.stopOwnStatusWatch(); // v757 (kept alive across onStop so posts made in NewStatusActivity sync)
        // Clean up any active docked reel player to release the ExoPlayer surface
        if (dockedPlayer != null) {
            dockedPlayer.dismiss(false);
            dockedPlayer = null;
        }
        super.onDestroy();
    }

    private String currentUid() {
        return FirebaseAuth.getInstance().getCurrentUser() == null
            ? null : FirebaseUtils.getCurrentUid();
    }

    // ── Overlay permission callback — auto-retry SmallWindow ─────────────────
    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == com.callx.app.smallwindow.PrivacyDirectDialog.REQ_OVERLAY_PERMISSION) {
            // User returned from overlay permission settings
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M
                    && android.provider.Settings.canDrawOverlays(this)) {
                // Permission granted — auto-launch if pending data exists
                String uid    = getIntent().getStringExtra("_sw_pending_uid");
                String name   = getIntent().getStringExtra("_sw_pending_name");
                String status = getIntent().getStringExtra("_sw_pending_status");
                String photo  = getIntent().getStringExtra("_sw_pending_photo");

                if (uid != null || name != null) {
                    // Clean up pending extras
                    getIntent().removeExtra("_sw_pending_uid");
                    getIntent().removeExtra("_sw_pending_name");
                    getIntent().removeExtra("_sw_pending_status");
                    getIntent().removeExtra("_sw_pending_photo");

                    // Launch service
                    android.content.Intent svc = new android.content.Intent(
                        this, com.callx.app.smallwindow.SmallWindowService.class);
                    svc.putExtra(com.callx.app.smallwindow.SmallWindowService.EXTRA_USER_ID, uid);
                    svc.putExtra(com.callx.app.smallwindow.SmallWindowService.EXTRA_NAME,
                        name != null ? name : "");
                    svc.putExtra(com.callx.app.smallwindow.SmallWindowService.EXTRA_STATUS,
                        status != null ? status : "");
                    svc.putExtra(com.callx.app.smallwindow.SmallWindowService.EXTRA_PHOTO,
                        photo != null ? photo : "");

                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        startForegroundService(svc);
                    } else {
                        startService(svc);
                    }

                    android.widget.Toast.makeText(this,
                        "Small window open!", android.widget.Toast.LENGTH_SHORT).show();
                }
            } else {
                android.widget.Toast.makeText(this,
                    "Permission nahi mili — Settings mein jaake ON karo",
                    android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }

    /**
     * v391: split out of the old requestPermissions() — this half is a
     * standard system permission dialog (lightweight overlay, not a screen
     * navigation), so it's still fine to ask eagerly on every cold start
     * where it isn't yet granted/denied. Kept as its own method so the
     * (much heavier) Settings-redirect half below can be gated + deferred
     * independently — see requestOptionalSettingsPermissionsOnce() doc.
     */
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED)
                ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
        }
    }

    /**
     * v391 WHATSAPP-LEVEL FIX — see OptionalPermissionPrefs's class doc for
     * the full root-cause explanation of why this used to make cold starts
     * feel "slow"/broken.
     *
     * Neither of these two permissions is needed for the Chats tab itself:
     * overlay is only for the small-window/chat-heads feature (already
     * requested contextually, right when actually needed, by
     * PrivacyDirectDialog / SmallWindowManager / ChatActivity /
     * NotificationActionReceiver); full-screen-intent only matters for the
     * incoming-call UI on Android 14+. So instead of forcing a Settings
     * screen in front of the user on every single cold start:
     *
     *  1. Each is asked at most ONCE EVER (OptionalPermissionPrefs — same
     *     one-time-prompt idiom as ReelDisplayModePrefs.hasBeenAsked()). A
     *     user who ignores or declines it isn't redirected again on their
     *     next relaunch.
     *  2. This whole method is only ever invoked via
     *     binding.getRoot().post(...) from onCreate() — i.e. after the
     *     current frame (the real Chats tab UI) is already queued to draw,
     *     so even the one time this does redirect to Settings, it can
     *     never again be the thing standing between a cold start and the
     *     user's first real view of their chat list.
     */
    /** Once per install: offer to bring back messages from a Google Drive backup. */
    private void offerRestoreOnce() {
        android.content.SharedPreferences p = getSharedPreferences("restore_offer", MODE_PRIVATE);
        if (p.getBoolean("asked", false) || isFinishing()
                || com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser() == null) return;
        p.edit().putBoolean("asked", true).apply();
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Purani chat wapas layein?")
                .setMessage("Agar aapne Google Drive par backup liya tha, to abhi restore kar sakte ho.")
                .setPositiveButton("Restore", (d, w) ->
                        startActivity(new Intent(this, com.callx.app.backup.CloudBackupActivity.class)))
                .setNegativeButton("Baad me", null).show();
    }

    private void requestOptionalSettingsPermissionsOnce() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && !android.provider.Settings.canDrawOverlays(this)
                && !OptionalPermissionPrefs.hasAskedOverlay(this)) {
            OptionalPermissionPrefs.markAskedOverlay(this);
            try { startActivity(new Intent(
                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
            return; // don't stack a second Settings redirect on top of this one
        }
        if (Build.VERSION.SDK_INT >= 34
                && !OptionalPermissionPrefs.hasAskedFullScreenIntent(this)) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && !nm.canUseFullScreenIntent()) {
                OptionalPermissionPrefs.markAskedFullScreenIntent(this);
                try { startActivity(new Intent(
                    android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    android.net.Uri.parse("package:" + getPackageName())));
                } catch (Exception ignored) {}
            }
        }
    }

    // Step 4 (Instagram-style rollout): SharedPreferences flag so, once an
    // account's username is confirmed to be a real chosen handle, this
    // never fires another Firebase read for that uid on later cold starts —
    // same "persist a known-good state so we can skip the check next time"
    // idiom as ChatActivity's chat_prune_check_state.
    private static final String PREFS_USERNAME_MIGRATION = "username_migration_state";

    /**
     * One-time forced "choose your username" gate for accounts created
     * before ProfileSetupActivity started asking for a real, independently-
     * chosen @username (see ProfileSetupActivity's class history) — those
     * accounts still have username == callxId (the phone number) or no
     * username at all. Fires at most once per uid: a confirmed-good result
     * is cached in SharedPreferences so this never re-reads Firebase for
     * that uid again.
     */
    private void checkUsernameMigrationOnce() {
        String uid = currentUid();
        if (uid == null) return;
        android.content.SharedPreferences prefs =
            getSharedPreferences(PREFS_USERNAME_MIGRATION, MODE_PRIVATE);
        if (prefs.getBoolean(uid, false)) return; // already confirmed good previously

        FirebaseUtils.getUserRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot s) {
                String username = s.child("username").getValue(String.class);
                String callxId  = s.child("callxId").getValue(String.class);
                boolean usernameMissing = username == null || username.trim().isEmpty();
                boolean usernameIsPhone = !usernameMissing && callxId != null
                        && !callxId.isEmpty() && username.equalsIgnoreCase(callxId);
                if (usernameMissing || usernameIsPhone) {
                    Intent i = new Intent(MainActivity.this, ProfileSetupActivity.class);
                    i.putExtra(ProfileSetupActivity.EXTRA_FORCE_USERNAME_MIGRATION, true);
                    startActivity(i);
                } else {
                    prefs.edit().putBoolean(uid, true).apply();
                }
            }
            @Override public void onCancelled(DatabaseError e) {}
        });
    }

    private int fabPosition = -1;   // v949

    private void updateFab(int position) {
        if (position == fabPosition) return;
        fabPosition = position;
        int res;
        switch (position) {
            case TAB_CHATS:  res = com.callx.app.ui.NeonTheme.ON ? R.drawable.ic_fab_chat_new : R.drawable.ic_status_add; break;
            case TAB_STATUS: res = R.drawable.ic_camera;     break;
            case TAB_REELS:  res = R.drawable.ic_add_reels;  break;
            case TAB_CALLS:  res = R.drawable.ic_phone;      break;
            default: return;
        }
        // v1157: vector is inflated once per tab, later switches reuse the Drawable
        // (setImageResource re-decoded the VectorDrawable XML on every tab change).
        if (position < 0 || position >= fabIcons.length) return;
        android.graphics.drawable.Drawable d = fabIcons[position];
        if (d == null) {
            // v1219: white pre-tinted shared bitmap (24dp) -> no VectorDrawable inflate / FAB tint pass on first use of a tab
            final int fpx = Math.round(24f * getResources().getDisplayMetrics().density);
            final android.graphics.Bitmap fb = com.callx.app.ui.NeonTheme.ON ? null
                    : com.callx.app.ui.NeonIconCache.get(this, res, fpx, 0xFFFFFFFF);
            d = fb != null ? new android.graphics.drawable.BitmapDrawable(getResources(), fb)
                           : androidx.appcompat.content.res.AppCompatResources.getDrawable(this, res);
            fabIcons[position] = d;
        }
        binding.fabAction.setImageDrawable(d);
    }
    private final android.graphics.drawable.Drawable[] fabIcons = new android.graphics.drawable.Drawable[4];

    private void loadMyAvatar() {
        String uid = currentUid();
        if (uid == null) return;
        android.content.SharedPreferences cache =
                getSharedPreferences(PREFS_MAIN_PROFILE_CACHE, MODE_PRIVATE);
        String prefix = uid + "_";
        myName = cache.getString(prefix + "name", "");
        myPhotoUrl = cache.getString(prefix + "photo", "");
        showHeaderAvatar();
        long cachedAt = cache.getLong(prefix + "updated_at", 0L);
        if (!myName.isEmpty() || !myPhotoUrl.isEmpty()) {
            if (cachedAt > 0
                    && System.currentTimeMillis() - cachedAt < HEADER_CACHE_TTL_MS) {
                return;
            }
        }
        FirebaseUtils.getUserRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                String name  = snap.child("name").getValue(String.class);
                String photo = snap.child("photoUrl").getValue(String.class);
                if (name  != null) myName     = name;
                if (photo != null) myPhotoUrl = photo;
                cache.edit()
                        .putString(prefix + "name", myName)
                        .putString(prefix + "photo", myPhotoUrl)
                        .putLong(prefix + "updated_at", System.currentTimeMillis())
                        .apply();
                showHeaderAvatar();
                // v244: toolbar avatar (ivAvatarMenu) removed — Settings now lives
                // in the 3-dot overflow menu instead. myName/myPhotoUrl fetched
                // above are still used elsewhere (e.g. openMyReelsProfile()), so
                // this method stays; only the Glide-into-view call is gone.
            }
            @Override public void onCancelled(DatabaseError e) {}
        });
    }

    private CustomTarget<Bitmap> headerFavTarget;

    private java.io.File headerFavAvatarFile(String url) {
        return new java.io.File(getCacheDir(), "header_fav_avatar_v1_" + com.callx.app.cache.AvatarRawStore.name(url));
    }

    private void showHeaderAvatar() {
        final View header = findViewById(R.id.iv_header_avatar);   // Neon header only
        if (header == null || isFinishing() || isDestroyed()) return;
        // Hearted contact's photo wins; otherwise my own avatar (original behaviour).
        final String url = favUid != null ? favAvatar : myPhotoUrl;
        final android.widget.ImageView iv = (android.widget.ImageView) header;
        final String key = url == null ? "" : url;
        if (key.equals(lastHeaderAvatarUrl)) return;   // same image already shown -> skip a redundant request
        lastHeaderAvatarUrl = key;
        // Whatever was in flight (Glide into the view, or the heart bitmap target) must not land after this.
        if (headerFavTarget != null) { com.bumptech.glide.Glide.with(this).clear(headerFavTarget); headerFavTarget = null; }
        if (key.isEmpty()) {
            com.bumptech.glide.Glide.with(this).clear(iv);
            iv.setImageDrawable(com.callx.app.ui.DefaultDrawables.res(this, R.drawable.ic_person));
            return;
        }
        // Header image area is 56dp - 2*3dp padding = 50dp: decode at exactly that size (not the full photo).
        final int px = Math.max(1, Math.round(50f * getResources().getDisplayMetrics().density));
        if (favUid == null) {
            com.bumptech.glide.Glide.with(this).load(key).override(px, px).circleCrop().dontAnimate()
                    .placeholder(R.drawable.ic_person).into(iv);
            return;
        }
        // Heart avatar: the final circle bitmap is kept as a tiny RAW file (same AvatarRawStore as the v1169 Reels
        // nav avatar). Warm path = one ~90 KB read + copyPixelsFromBuffer on the main thread, no Glide, no thread,
        // and it runs inside onCreate -> the avatar is in the very first frame. Glide only on the first-ever load.
        final java.io.File cacheFile = headerFavAvatarFile(key);
        if (cacheFile.isFile()) {
            final Bitmap bmp = com.callx.app.cache.AvatarRawStore.read(cacheFile);
            if (bmp != null) {
                com.bumptech.glide.Glide.with(this).clear(iv);   // cancel a possible earlier request on the view
                iv.setImageBitmap(bmp);
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();   // corrupt -> fall through to Glide
        }
        com.bumptech.glide.Glide.with(this).clear(iv);
        iv.setImageDrawable(com.callx.app.ui.DefaultDrawables.res(this, R.drawable.ic_person));
        headerFavTarget = new CustomTarget<Bitmap>(px, px) {
            @Override public void onResourceReady(@NonNull Bitmap resource, @Nullable Transition<? super Bitmap> t) {
                if (!key.equals(lastHeaderAvatarUrl) || isDestroyed()) return;   // heart changed meanwhile
                iv.setImageBitmap(resource);
                final Bitmap copy = resource.copy(Bitmap.Config.ARGB_8888, false);
                if (copy == null) return;
                new Thread(() -> {
                    try {
                        java.io.File dir = cacheFile.getParentFile();
                        java.io.File[] old = dir == null ? null : dir.listFiles(
                                (d, n) -> n.startsWith("header_fav_avatar_v1_") && !n.equals(cacheFile.getName()));
                        if (old != null) for (java.io.File o : old) o.delete();
                        java.io.File tmp = new java.io.File(dir, cacheFile.getName() + ".tmp");
                        if (!com.callx.app.cache.AvatarRawStore.write(copy, tmp) || !tmp.renameTo(cacheFile)) tmp.delete();
                    } catch (Exception ignored) {}
                }, "header-fav-avatar-save").start();
            }
            @Override public void onLoadCleared(@Nullable android.graphics.drawable.Drawable p) {}
        };
        com.bumptech.glide.Glide.with(this).asBitmap().load(key).apply(new RequestOptions().circleCrop().override(px, px))
                .into(headerFavTarget);
    }

    private void openMyReelsProfile() {
        String uid = currentUid();
        if (uid == null) return;
        try {
            Class<?> cls = Class.forName("com.callx.app.profile.UserReelsActivity");
            Intent i = new Intent(this, cls);
            i.putExtra("uid",   uid);
            i.putExtra("name",  myName);
            i.putExtra("photo", myPhotoUrl);
            startActivity(i);
        } catch (ClassNotFoundException e) {
            startActivity(new Intent(this, AccountMenuActivity.class));
        }
    }

    // ── Badge System ────────────────────────────────────────────────────────

    private void startBadgeListeners() {
        String uid = currentUid();
        if (uid == null) return;
        if (badgeListenersAttached && uid.equals(badgeListenersUid)) return;
        detachBadgeListeners();
        badgeListenersAttached = true;
        badgeListenersUid = uid;

        // 1. Unread chats → nav_chats badge
        // v1159: ChildEventListener — only the changed contact row is parsed; total/threads are kept incrementally.
        contactsChildListener = new ChildEventListener() {
            @Override public void onChildAdded(DataSnapshot c, String prev) {
                String k = c.getKey();
                if (k != null && contactKeySet.add(k)) contactKeysDirty = true;
                applyContactUnread(c);
                scheduleBadgeDelta(contactsDeltaRun);
            }
            @Override public void onChildChanged(DataSnapshot c, String prev) {
                applyContactUnread(c);
                scheduleBadgeDelta(contactsDeltaRun);
            }
            @Override public void onChildRemoved(DataSnapshot c) {
                String k = c.getKey();
                if (k != null) {
                    if (contactKeySet.remove(k)) contactKeysDirty = true;
                    Long old = contactUnread.remove(k);
                    if (old != null && old > 0) { contactUnreadTotal -= old; contactUnreadThreads--; }
                }
                scheduleBadgeDelta(contactsDeltaRun);
            }
            @Override public void onChildMoved(DataSnapshot c, String prev) {}
            @Override public void onCancelled(DatabaseError e) {}
        };
        FirebaseUtils.getContactsRef(uid).addChildEventListener(contactsChildListener);
        // Child events land first, then this fires once: guarantees the initial sync runs even with zero contacts.
        FirebaseUtils.getContactsRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                if (!badgeListenersAttached || !uid.equals(badgeListenersUid)) return;
                contactKeysDirty = true;
                scheduleBadgeDelta(contactsDeltaRun);
            }
            @Override public void onCancelled(DatabaseError e) {}
        });

        // v757: server-built status feed. Re-runs the badge/notification wiring whenever the feed changes.
        statusFeedListener = (feedState, feedOwners) -> {
            if (!badgeListenersAttached || !uid.equals(badgeListenersUid)) return;
            java.util.Set<String> cs = lastContactKeys;
            if (cs != null) {
                syncStatusBadgeListeners(uid, cs);
                maybeStartLegacyStoryNotif(uid, cs);
            }
            if (feedState == com.callx.app.utils.StatusFeedHub.State.READY) {
                notifyFreshFeedStatuses(feedOwners);
            }
        };
        com.callx.app.utils.StatusFeedHub.attach(uid, statusFeedListener);
        // Notices every post/delete/privacy change of MY statuses and asks the server to refresh my contacts' feeds.
        com.callx.app.utils.StatusFeedHub.startOwnStatusWatch(getApplicationContext(), uid);

        // 2. Missed calls → nav_calls badge
        missedCallsListener = new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                long seenTs = getSharedPreferences("callx_prefs", MODE_PRIVATE)
                    .getLong("last_seen_calls_ts", 0L);
                int missed = 0;
                for (DataSnapshot c : snap.getChildren()) {
                    String dir = c.child("direction").getValue(String.class);
                    String status = c.child("status").getValue(String.class);
                    Long ts    = c.child("timestamp").getValue(Long.class);
                    boolean isMissed = "missed".equals(dir) || "missed".equals(status);
                    if (isMissed && ts != null && ts > seenTs) missed++;
                }
                setBadge(R.id.nav_calls, missed);
                notifCallUnread = missed;
                updateNotifBadge();
            }
            @Override public void onCancelled(DatabaseError e) {}
        };
        // v1158: only calls newer than the last-seen mark (index: calls/$uid/.indexOn timestamp), capped at 100,
        // instead of downloading + recounting the whole calls history on every change.
        long attachSeenTs = getSharedPreferences("callx_prefs", MODE_PRIVATE).getLong("last_seen_calls_ts", 0L);
        missedCallsQuery = FirebaseUtils.getCallsRef(uid)
            .orderByChild("timestamp").startAt((double) (attachSeenTs + 1)).limitToLast(100);
        missedCallsQuery.addValueEventListener(missedCallsListener);

        // 3. Unseen statuses → nav_status badge
        //    Cross-references statusSeen/{myUid}/{ownerUid}/{statusId} for accurate count.
        //    Only items whose timestamp is within 24 h AND not in statusSeen are "unseen".
        // Seen map is live: marking a story seen updates the badge immediately.
        // Contact status listeners are attached by syncStatusBadgeListeners() (called from the contacts listener above).
        // v1159: child-delta per owner (only the changed owner's seen-ids are rebuilt).
        statusSeenChildListener = new ChildEventListener() {
            private void put(DataSnapshot owner) {
                String k = owner.getKey();
                if (k == null) return;
                java.util.Set<String> ids = new java.util.HashSet<>();
                for (DataSnapshot idNode : owner.getChildren()) ids.add(idNode.getKey());
                seenByOwner.put(k, ids);
                scheduleBadgeDelta(seenDeltaRun);
            }
            @Override public void onChildAdded(DataSnapshot d, String p) { put(d); }
            @Override public void onChildChanged(DataSnapshot d, String p) { put(d); }
            @Override public void onChildRemoved(DataSnapshot d) {
                if (d.getKey() != null) seenByOwner.remove(d.getKey());
                scheduleBadgeDelta(seenDeltaRun);
            }
            @Override public void onChildMoved(DataSnapshot d, String p) {}
            @Override public void onCancelled(DatabaseError e) {}
        };
        FirebaseUtils.getStatusSeenRef(uid).addChildEventListener(statusSeenChildListener);
        // Initial-load marker: lastStatusSeenMap stays null until seen data landed (no flash of a wrong badge).
        FirebaseUtils.getStatusSeenRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                if (!badgeListenersAttached || !uid.equals(badgeListenersUid)) return;
                scheduleBadgeDelta(seenDeltaRun);
            }
            @Override public void onCancelled(DatabaseError e) {}
        });

        // 4. Unread group messages → folded into the nav_chats badge (Groups tab removed)
        groupListPrefs = getSharedPreferences("group_list_settings", MODE_PRIVATE);
        groupPrefsListener = (sp, key) -> {
            if ("muted_ids".equals(key) || "archived".equals(key)) recomputeGroupBadge();
        };
        groupListPrefs.registerOnSharedPreferenceChangeListener(groupPrefsListener);
        // v1159: child-delta; groupUnreadById updated per group, badge recomputed once per burst.
        userGroupsChildListener = new ChildEventListener() {
            private void apply(DataSnapshot g) {
                String k = g.getKey();
                if (k == null) return;
                Long u = g.child("unread").getValue(Long.class);
                if (u != null && u > 0) groupUnreadById.put(k, u); else groupUnreadById.remove(k);
                scheduleBadgeDelta(groupsDeltaRun);
            }
            @Override public void onChildAdded(DataSnapshot g, String p) { apply(g); }
            @Override public void onChildChanged(DataSnapshot g, String p) { apply(g); }
            @Override public void onChildRemoved(DataSnapshot g) {
                if (g.getKey() != null) groupUnreadById.remove(g.getKey());
                scheduleBadgeDelta(groupsDeltaRun);
            }
            @Override public void onChildMoved(DataSnapshot g, String p) {}
            @Override public void onCancelled(DatabaseError e) {}
        };
        FirebaseUtils.getUserGroupsRef(uid).addChildEventListener(userGroupsChildListener);

        // 5. Unread reel notifications → nav_reels badge
        unreadReelNotifsListener = new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                int unread = 0;
                for (DataSnapshot n : snap.getChildren()) {
                    Boolean read = n.child("read").getValue(Boolean.class);
                    if (read == null || !read) unread++;
                }
                setBadge(R.id.nav_reels, unread);
                notifReelUnread = unread;
                updateNotifBadge();
            }
            @Override public void onCancelled(DatabaseError e) {}
        };
        // v1158: bounded to the newest 100 (index: reel_notifications/$uid/.indexOn timestamp). 'read' is often
        // absent on new rows, so equalTo(false) would miss them; a recent window keeps the same count semantics.
        unreadReelNotifsQuery = FirebaseUtils.db().getReference("reel_notifications")
            .child(uid).orderByChild("timestamp").limitToLast(100);
        unreadReelNotifsQuery.addValueEventListener(unreadReelNotifsListener);
    }

    // ── Status badge: expiry-aware count ───────────────────────────────────
    private java.util.Map<String, java.util.Set<String>> lastStatusSeenMap;
    private final android.os.Handler statusBadgeHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable statusBadgeRecount = new Runnable() {
        @Override public void run() {
            String u = badgeListenersUid;
            if (u == null || lastStatusSeenMap == null) return;
            // Contacts attached but no snapshot landed yet -> wait, don't flash a 0 badge.
            if (!statusBadgeListeners.isEmpty() && statusBadgeSnaps.isEmpty()) return;
            int c = computeUnseenStatusCount(u, statusBadgeSnaps, lastStatusSeenMap);
            setBadge(R.id.nav_status, c);
            notifStatusUnread = c;
            updateNotifBadge();
        }
    };

    /** Coalesces bursts of per-contact snapshots into one recount. */
    private void scheduleStatusBadgeRecount() {
        statusBadgeHandler.removeCallbacks(statusBadgeRecount);
        statusBadgeHandler.postDelayed(statusBadgeRecount, 60L);
    }

    /** Keeps one status/{uid} listener per contact (adds new ones, drops removed ones). */
    private void syncStatusBadgeListeners(String myUid, java.util.Set<String> contactKeys) {
        if (!badgeListenersAttached || !myUid.equals(badgeListenersUid)) return;
        java.util.Set<String> want = new java.util.HashSet<>();
        for (String k : contactKeys) {
            if (k != null && !k.isEmpty() && !k.equals(myUid)) want.add(k);
        }
        // v757: only contacts that currently have a live, visible status need a listener.
        com.callx.app.utils.StatusFeedHub.State feedState = com.callx.app.utils.StatusFeedHub.state();
        if (feedState == com.callx.app.utils.StatusFeedHub.State.PENDING) return; // hub callback re-runs this
        if (feedState == com.callx.app.utils.StatusFeedHub.State.READY) {
            want.retainAll(com.callx.app.utils.StatusFeedHub.owners().keySet());
        }
        boolean changed = false;
        for (java.util.Iterator<java.util.Map.Entry<String, ValueEventListener>> it =
                 statusBadgeListeners.entrySet().iterator(); it.hasNext(); ) {
            java.util.Map.Entry<String, ValueEventListener> e = it.next();
            if (want.contains(e.getKey())) continue;
            FirebaseUtils.getStatusRef().child(e.getKey()).removeEventListener(e.getValue());
            statusBadgeSnaps.remove(e.getKey());
            it.remove();
            changed = true;
        }
        for (final String contactUid : want) {
            if (statusBadgeListeners.containsKey(contactUid)) continue;
            ValueEventListener l = new ValueEventListener() {
                @Override public void onDataChange(DataSnapshot snap) {
                    statusBadgeSnaps.put(contactUid, snap);
                    scheduleStatusBadgeRecount();
                    prewarmStatusCard(snap); // v557: card image ready in Glide's cache before the Status tab opens
                }
                @Override public void onCancelled(DatabaseError e) {
                    statusBadgeSnaps.remove(contactUid);
                    scheduleStatusBadgeRecount();
                }
            };
            statusBadgeListeners.put(contactUid, l);
            FirebaseUtils.getStatusRef().child(contactUid).addValueEventListener(l);
            changed = true;
        }
        if (changed) scheduleStatusBadgeRecount();
    }

    private final java.util.Map<String, String> warmedStatusKeys = new java.util.HashMap<>();   // v1158

    /** v557: preload the contact's latest live status thumb with the exact request the carousel card will use. */
    private void prewarmStatusCard(DataSnapshot ownerSnap) {
        try {
            final long now = com.callx.app.utils.ServerClock.now();
            final long cutoff = now - java.util.concurrent.TimeUnit.HOURS.toMillis(24);
            DataSnapshot best = null; long bestTs = -1L;
            for (DataSnapshot st : ownerSnap.getChildren()) {
                if (Boolean.TRUE.equals(st.child("deleted").getValue(Boolean.class))) continue;
                Long exp = st.child("expiresAt").getValue(Long.class);
                Long ts  = st.child("timestamp").getValue(Long.class);
                if (ts == null) continue;
                if (com.callx.app.models.StatusItem.effectiveExpiry(exp, ts) <= now) continue;
                if (ts > bestTs) { bestTs = ts; best = st; }
            }
            if (best == null) return;
            // v1158: snapshot fires on every view/reply count change too; warm only when the newest status changed.
            final String ownerKey = ownerSnap.getKey();
            final String warmKey = best.getKey() + ":" + bestTs;
            if (ownerKey != null) {
                if (warmKey.equals(warmedStatusKeys.get(ownerKey))) return;
                warmedStatusKeys.put(ownerKey, warmKey);
            }
            com.callx.app.feed.StatusCardPrewarm.warm(getApplicationContext(),
                    best.child("type").getValue(String.class),
                    best.child("thumbnailUrl").getValue(String.class),
                    best.child("mediaUrl").getValue(String.class));
        } catch (Exception ignored) { /* warm-up is best effort */ }
    }

    /**
     * Unseen story count (own stories skip). Ek story tabhi count hoti hai jab:
     *  - deleted nahi ho
     *  - expiresAt guzra na ho (expiresAt na ho to 24h timestamp fallback)
     *  - statusSeen me na ho
     * Saath hi agli expiry pe recount schedule karta hai.
     */
    private int computeUnseenStatusCount(String myUid, java.util.Map<String, DataSnapshot> ownerSnaps,
                                         java.util.Map<String, java.util.Set<String>> seenMap) {
        final long now = com.callx.app.utils.ServerClock.now();
        final long cutoff = now - java.util.concurrent.TimeUnit.HOURS.toMillis(24);
        long nextExpiry = Long.MAX_VALUE;
        int count = 0;
        for (DataSnapshot ownerSnap : ownerSnaps.values()) {
            String ownerUid = ownerSnap.getKey();
            if (myUid.equals(ownerUid)) continue; // skip own statuses
            java.util.Set<String> seen = seenMap.get(ownerUid);
            for (DataSnapshot st : ownerSnap.getChildren()) {
                if (Boolean.TRUE.equals(st.child("deleted").getValue(Boolean.class))) continue;
                Long exp = st.child("expiresAt").getValue(Long.class);
                Long ts  = st.child("timestamp").getValue(Long.class);
                long eff = com.callx.app.models.StatusItem.effectiveExpiry(exp, ts); // same rule as StatusItem.isLive
                if (eff <= now) continue;
                if (eff < nextExpiry) nextExpiry = eff;
                if (seen == null || !seen.contains(st.getKey())) count++;
            }
        }
        statusBadgeHandler.removeCallbacks(statusBadgeRecount);
        if (nextExpiry != Long.MAX_VALUE) {
            long delay = Math.max(1_000L, nextExpiry - now + 500L);
            statusBadgeHandler.postDelayed(statusBadgeRecount, Math.min(delay, 10 * 60_000L));
        }
        return count;
    }

    private void detachBadgeListeners() {
        contactUnread.clear(); contactKeySet.clear(); seenByOwner.clear();
        contactUnreadTotal = 0; contactUnreadThreads = 0; contactKeysDirty = false;
        badgeDeltaHandler.removeCallbacks(contactsDeltaRun);
        badgeDeltaHandler.removeCallbacks(seenDeltaRun);
        badgeDeltaHandler.removeCallbacks(groupsDeltaRun);
        groupUnreadById.clear();
        statusBadgeHandler.removeCallbacks(statusBadgeRecount);
        lastStatusSeenMap = null;
        for (java.util.Map.Entry<String, ValueEventListener> e : statusBadgeListeners.entrySet())
            FirebaseUtils.getStatusRef().child(e.getKey()).removeEventListener(e.getValue());
        statusBadgeListeners.clear();
        statusBadgeSnaps.clear();
        warmedStatusKeys.clear();
        if (statusFeedListener != null) {
            com.callx.app.utils.StatusFeedHub.detach(statusFeedListener);
            statusFeedListener = null;
        }
        lastContactKeys = null;
        String uid = badgeListenersUid;
        if (uid != null) {
            if (contactsChildListener != null) {
                FirebaseUtils.getContactsRef(uid).removeEventListener(contactsChildListener);
            }
            if (missedCallsListener != null && missedCallsQuery != null) {
                missedCallsQuery.removeEventListener(missedCallsListener);
            }
            if (statusSeenChildListener != null) {
                FirebaseUtils.getStatusSeenRef(uid).removeEventListener(statusSeenChildListener);
            }
            if (userGroupsChildListener != null) {
                FirebaseUtils.getUserGroupsRef(uid).removeEventListener(userGroupsChildListener);
            }
            if (unreadReelNotifsListener != null && unreadReelNotifsQuery != null) {
                unreadReelNotifsQuery.removeEventListener(unreadReelNotifsListener);
            }
        }
        for (java.util.Map.Entry<DatabaseReference, ChildEventListener> entry
                : storyStatusListeners.entrySet()) {
            entry.getKey().removeEventListener(entry.getValue());
        }
        storyStatusListeners.clear();
        storyListenersLoading = false;
        contactsChildListener = null;
        missedCallsListener = null;
        missedCallsQuery = null;
        statusSeenChildListener = null;
        userGroupsChildListener = null;
        if (groupListPrefs != null && groupPrefsListener != null) {
            groupListPrefs.unregisterOnSharedPreferenceChangeListener(groupPrefsListener);
        }
        groupPrefsListener = null;
        unreadReelNotifsListener = null;
        unreadReelNotifsQuery = null;
        badgeListenersAttached = false;
        badgeListenersUid = null;
    }

    /** Reels tab ke bottom nav icon mein Reels profile ka avatar load karo.
     *  Firebase path: reels/users/{uid} → photoUrl / thumbUrl */
    private void loadReelsAvatarIntoNavTab() {
        String uid = currentUid();
        if (uid == null) return;
        android.content.SharedPreferences cache =
                getSharedPreferences(PREFS_MAIN_PROFILE_CACHE, MODE_PRIVATE);
        String prefix = uid + "_reels_";
        String cachedUrl = cache.getString(prefix + "url", "");
        long cachedAt = cache.getLong(prefix + "updated_at", 0L);
        if (!cachedUrl.isEmpty()) {
            applyReelsAvatar(cachedUrl);
            if (cachedAt > 0
                    && System.currentTimeMillis() - cachedAt < HEADER_CACHE_TTL_MS) {
                return;
            }
        }
        com.google.firebase.database.FirebaseDatabase.getInstance()
            .getReference("reels/users").child(uid)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull com.google.firebase.database.DataSnapshot snap) {
                    String thumbUrl = snap.child("thumbUrl").getValue(String.class);
                    String photoUrl = snap.child("photoUrl").getValue(String.class);
                    String url = (thumbUrl != null && !thumbUrl.isEmpty()) ? thumbUrl : photoUrl;
                    if (url == null || url.isEmpty()) return;
                    cache.edit().putString(prefix + "url", url)
                            .putLong(prefix + "updated_at", System.currentTimeMillis())
                            .apply();
                    applyReelsAvatar(url);
                }
                @Override public void onCancelled(@NonNull com.google.firebase.database.DatabaseError e) {}
            });
    }

    // v1169: the decoded 24dp circle is stored as a tiny RAW ARGB file (AvatarRawStore: w/h header + pixels,
    // ~20 KB) named by SHA-1 of the url. Restoring = one read + copyPixelsFromBuffer (no PNG inflate, no thread,
    // no Glide) and it is done SYNCHRONOUSLY in onCreate (seedReelsNavAvatarSync) so the avatar is on the nav
    // before the first frame instead of ~0.5 s later via the staged startup queue.
    private java.io.File reelsNavAvatarFile(String url) {
        return new java.io.File(getCacheDir(),
                "reels_nav_avatar_v2_" + com.callx.app.cache.AvatarRawStore.name(url));
    }

    /** onCreate (main thread, before first frame): url from prefs + tiny raw file -> setIconOverride. */
    private void seedReelsNavAvatarSync() {
        try {
            final String uid = currentUid();
            if (uid == null) return;
            final String url = getSharedPreferences(PREFS_MAIN_PROFILE_CACHE, MODE_PRIVATE)
                    .getString(uid + "_reels_url", "");
            if (url == null || url.isEmpty()) return;
            final java.io.File f = reelsNavAvatarFile(url);
            if (!f.isFile()) return;
            final Bitmap bmp = com.callx.app.cache.AvatarRawStore.read(f);
            if (bmp == null) { //noinspection ResultOfMethodCallIgnored
                f.delete(); return; }
            reelsAvatarLoadedUrl = url;
            setReelsNavIcon(bmp);
        } catch (Throwable ignored) { }
    }

    private void applyReelsAvatar(String url) {
        if (url == null || url.isEmpty() || url.equals(reelsAvatarLoadedUrl)) return;
        reelsAvatarLoadedUrl = url;
        final int iconSizePx = (int) (24 * getResources().getDisplayMetrics().density);
        final java.io.File cacheFile = reelsNavAvatarFile(url);
        if (cacheFile.isFile()) {
            // v1169: tiny raw file -> read inline (no Thread / runOnUiThread hop)
            final Bitmap bmp = com.callx.app.cache.AvatarRawStore.read(cacheFile);
            if (bmp != null) { setReelsNavIcon(bmp); return; }
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();   // corrupt -> fall through to Glide
        }
        loadReelsAvatarViaGlide(url, iconSizePx, cacheFile);
    }

    private void setReelsNavIcon(Bitmap resource) {
        // v1162: LiteBottomNav draws the override as-is (never tinted), same in selected / unselected state.
        binding.bottomNav.setIconOverride(R.id.nav_reels, new BitmapDrawable(getResources(), resource));
    }

    private void loadReelsAvatarViaGlide(String url, int iconSizePx, java.io.File cacheFile) {
        // v1169: first-ever load fetches the small CDN-resized 24dp variant (same url the app's other 24dp avatars
        // use) instead of the full-size photo; falls back to the raw url when it is not a Cloudinary url.
        String loadUrl = null;
        try { loadUrl = com.callx.app.cache.ChatAvatarBinder.inlineUrl(getApplicationContext(), url); }
        catch (Throwable ignored) { }
        if (loadUrl == null || loadUrl.isEmpty()) loadUrl = url;
        reelsAvatarTarget = new CustomTarget<Bitmap>() {
            @Override public void onResourceReady(
                    @NonNull Bitmap resource,
                    @Nullable Transition<? super Bitmap> transition) {
                setReelsNavIcon(resource);
                // Tiny copy (24dp) -> written off the main thread; stale files of older urls (and the legacy
                // .png files) are removed.
                final Bitmap copy = resource.copy(Bitmap.Config.ARGB_8888, false);
                if (copy == null) return;
                new Thread(() -> {
                    try {
                        java.io.File dir = cacheFile.getParentFile();
                        java.io.File[] old = dir == null ? null : dir.listFiles(
                                (d, n) -> n.startsWith("reels_nav_avatar_") && !n.equals(cacheFile.getName()));
                        if (old != null) for (java.io.File o : old) o.delete();
                        java.io.File tmp = new java.io.File(dir, cacheFile.getName() + ".tmp");
                        if (!com.callx.app.cache.AvatarRawStore.write(copy, tmp) || !tmp.renameTo(cacheFile)) tmp.delete();
                    } catch (Exception ignored) {}
                }, "reels-nav-avatar-save").start();
            }
            @Override public void onLoadCleared(@Nullable android.graphics.drawable.Drawable p) {}
        };
        Glide.with(this).asBitmap().load(loadUrl)
                .apply(new RequestOptions().circleCrop().override(iconSizePx, iconSizePx))
                .into(reelsAvatarTarget);
    }

    // v242: setupXEntryButton() / setupYouTubeEntryButton() / setupGamesEntryButton()
    // removed entirely — the old toolbar strip buttons (include_x_entry / include_yt_entry /
    // include_games_entry) no longer exist in activity_main.xml, so these methods (and their
    // R.id references) would fail to compile. That functionality now lives in the Chats-tab
    // quick-access card row instead. YouTubeNotificationWorker.schedule(this) — the one
    // non-UI side effect these methods had — is still called from onCreate() above.

    private void updateNotifBadge() {
        totalNotifUnread = notifChatUnread + notifGroupUnread + notifReelUnread + notifCallUnread + notifStatusUnread;
        TextView badge = notificationBadgeView;
        if (badge == null) return;
        if (totalNotifUnread > 0) {
            String text = com.callx.app.ui.BadgeLabels.of(totalNotifUnread);
            if (text != lastNotificationBadgeText) {
                badge.setText(text);
                lastNotificationBadgeText = text;
            }
            if (badge.getVisibility() != View.VISIBLE) badge.setVisibility(View.VISIBLE);
        } else {
            lastNotificationBadgeText = null;
            if (badge.getVisibility() != View.INVISIBLE) badge.setVisibility(View.INVISIBLE);   // v1160: INVISIBLE = no relayout
        }
    }

    // Chats nav badge = unread 1:1 messages + unread group messages
    // (groups no longer have their own tab/badge).
    private int chatBadgeUnread  = 0;
    private int groupBadgeUnread = 0;
    private void refreshChatsNavBadge() {
        setBadge(R.id.nav_chats, chatBadgeUnread + groupBadgeUnread);
    }

    // v1170: last applied badge counts are persisted (tiny prefs, per uid) and re-applied synchronously in onCreate, so the
    // nav badges are there on the first frame instead of after startBadgeListeners (queued) + the Firebase round trip.
    // The live listeners still correct them as soon as they report.
    private android.content.SharedPreferences navBadgePrefs;
    private android.content.SharedPreferences navBadgePrefs() {
        if (navBadgePrefs == null) navBadgePrefs = getSharedPreferences("nav_badge_cache", MODE_PRIVATE);
        return navBadgePrefs;
    }
    private static String navBadgeKey(String uid, int navItemId) {
        final String t = navItemId == R.id.nav_chats ? "c" : navItemId == R.id.nav_reels ? "r"
                : navItemId == R.id.nav_status ? "s" : navItemId == R.id.nav_calls ? "k" : null;
        return t == null ? null : uid + "_" + t;
    }
    private void persistNavBadge(int navItemId, int count) {
        final String uid = currentUid();
        final String k = uid == null ? null : navBadgeKey(uid, navItemId);
        if (k != null) navBadgePrefs().edit().putInt(k, count).apply();
    }
    private void seedNavBadgesSync() {
        try {
            final String uid = currentUid();
            if (uid == null) return;
            final android.content.SharedPreferences sp = navBadgePrefs();
            final int[] ids = { R.id.nav_chats, R.id.nav_reels, R.id.nav_status, R.id.nav_calls };
            for (int id : ids) {
                final int n = sp.getInt(navBadgeKey(uid, id), 0);
                if (n <= 0) continue;
                navBadgeCounts.put(id, n);
                binding.bottomNav.setBadge(id, n);
            }
        } catch (Throwable ignored) { }
    }

    // v1162: badge updates are coalesced. Several Firebase events in one frame only record the latest count
    // per tab; ONE posted flush applies them (LiteBottomNav.setBadge only flips text/visibility on change).
    private final android.util.SparseIntArray pendingBadges = new android.util.SparseIntArray(4);
    private boolean badgeFlushPosted;
    private final Runnable badgeFlush = () -> {
        badgeFlushPosted = false;
        if (binding == null) return;
        for (int i = 0; i < pendingBadges.size(); i++) {
            final int id = pendingBadges.keyAt(i);
            final int count = pendingBadges.valueAt(i);
            Integer previous = navBadgeCounts.get(id);
            if (previous != null && previous == count) continue;
            navBadgeCounts.put(id, count);
            binding.bottomNav.setBadge(id, count);
            persistNavBadge(id, count);
        }
        pendingBadges.clear();
    };

    private void setBadge(int navItemId, int count) {
        Integer applied = navBadgeCounts.get(navItemId);
        if (pendingBadges.indexOfKey(navItemId) < 0 && applied != null && applied == count) return;
        pendingBadges.put(navItemId, count);
        if (!badgeFlushPosted) {
            badgeFlushPosted = true;
            startupHandler.post(badgeFlush);
        }
    }

    private void clearBadge(int navItemId) {
        pendingBadges.delete(navItemId);   // a queued count for this tab must not resurrect it
        Integer applied = navBadgeCounts.get(navItemId);
        if (applied != null && applied == 0) return;
        navBadgeCounts.put(navItemId, 0);
        binding.bottomNav.setBadge(navItemId, 0);
        persistNavBadge(navItemId, 0);
    }

    /**
     * Show or hide the main app header and bottom nav (the app's OWN tab
     * bar — Chats/Reels/Status/Groups/Calls), independent of the phone's
     * system status bar / navigation bar. See applyReelsTabChrome() below
     * for how these combine on the Reels tab.
     */
    private void setMainNavVisible(boolean visible) {
        setMainNavVisible(visible, visible);
    }

    private void setMainNavVisible(boolean navVisible, boolean headerVisible) {
        // v1161: INVISIBLE (not GONE) for nav/divider/FAB: they are overlays now, so toggling never relayouts the pager.
        int navVisibility = navVisible ? View.VISIBLE : View.INVISIBLE;
        // v1158: INVISIBLE (not GONE): header is an overlay now, so hiding it must not trigger a CoordinatorLayout relayout.
        int headerVisibility = headerVisible ? View.VISIBLE : View.INVISIBLE;
        boolean changed = !chromeStateInitialized
                || chromeNavVisible != navVisible
                || chromeHeaderVisible != headerVisible;

        if (headerView != null && headerView.getVisibility() != headerVisibility) {
            headerView.setVisibility(headerVisibility);
            changed = true;
            updateVoiceMiniPlayer();   // v1356: strip follows the header (cheap early-return when nothing changed)
        }
        if (navContainerView != null
                && navContainerView.getVisibility() != navVisibility) {
            navContainerView.setVisibility(navVisibility);
            changed = true;
        }
        // v1162: on Status the fragment draws its own pencil + camera FAB stack: the shared FAB stays INVISIBLE
        // there (was a third FAB drawn on top of the two = extra shadow/overdraw pass).
        final int fabVisibility = (navVisible && fabPosition != TAB_STATUS) ? View.VISIBLE : View.INVISIBLE;
        if (binding.fabAction.getVisibility() != fabVisibility) {
            binding.fabAction.setVisibility(fabVisibility);
            changed = true;
        }
        if (navVisible && com.callx.app.ui.NeonTheme.ON) applyChatsChrome(true);
        final int dividerVisibility = (navVisible && !com.callx.app.ui.NeonTheme.ON) ? View.VISIBLE : View.INVISIBLE;
        if (navDividerView != null && navDividerView.getVisibility() != dividerVisibility) {
            navDividerView.setVisibility(dividerVisibility);
            changed = true;
        }

        // v1161: pager margin + root background are no longer touched here (pager is constant full-size,
        // pages draw their own colour; Reels page is black itself) = no setLayoutParams, no root invalidate.
        chromeNavVisible = navVisible;
        chromeHeaderVisible = headerVisible;
        chromeStateInitialized = true;
        if (navVisible && sysBarsState == 1) applyTabBarColors();
        // Visibility changes invalidate themselves; nothing else to do (v1161).
    }

    /**
     * WhatsApp-level behaviour: the app's own top header — title, search,
     * notification bell, avatar menu, and the X / YouTube / Games entry
     * chips — is Chats-specific chrome, not a generic app-wide bar. In
     * WhatsApp itself each tab (Chats, Updates/Status, Communities, Calls)
     * owns its own top area; here that means the shared header only shows
     * on the Chats tab and is hidden everywhere else (Status, Groups,
     * Calls each already render their own in-fragment top bar where
     * needed — e.g. Status's search field).
     *
     * The Reels tab is intentionally skipped: it already fully owns its
     * chrome (header AND bottom nav both hidden) via applyReelsTabChrome()
     * / setMainNavVisible(), so re-touching the header here would fight
     * that logic. Bottom nav is never touched by this method — it must
     * stay visible on every non-Reels tab so the user can still switch tabs.
     */
    private void updateHeaderVisibilityForTab(int position) {
        if (position == TAB_REELS) return; // Reels owns its own chrome fully
        setMainNavVisible(true, position == TAB_CHATS);
    }

    /**
     * Applies the correct combination of chrome for the current tab.
     *
     *  Non-Reels tabs: app header + app bottom nav VISIBLE, phone status bar
     *                  + phone navigation bar VISIBLE (fully normal).
     *
     *  Reels tab:      app header + app bottom nav ALWAYS HIDDEN — Reels is
     *                  always full-bleed edge-to-edge for its own chrome,
     *                  in BOTH display modes.
     *                    - Immersive mode: phone status bar + nav bar HIDDEN too
     *                      (true full-screen, swipe-to-reveal).
     *                    - Normal mode:    phone status bar + nav bar VISIBLE
     *                      (only the app's own header/tab-bar stay hidden).
     */
    // ── v1162 helpers ─────────────────────────────────────────────────────
    private boolean reelSwipeAllowed = true;   // driven by ReelTabSwipeLock (multi-photo reel on screen = false)

    private void applyPagerSwipe(int position) {
        final boolean enabled = position == TAB_REELS && reelSwipeAllowed;
        if (binding.viewPager.isUserInputEnabled() != enabled) binding.viewPager.setUserInputEnabled(enabled);
    }

    /** Cheap part of the tab chrome (visibility flips only): runs synchronously on the tab frame. */
    private void applyReelsNavChrome(boolean isReelsTab) {
        if (!isReelsTab) setMainNavVisible(true, binding.viewPager.getCurrentItem() == TAB_CHATS);
        else             setMainNavVisible(false, false);
    }

    private boolean tabHeavyPosted;
    private final Runnable tabHeavyRunnable = () -> {
        tabHeavyPosted = false;
        if (isFinishing() || isDestroyed() || binding == null) return;
        final int pos = binding.viewPager.getCurrentItem();   // latest tab wins if taps came in quick succession
        applyReelsSystemBars(pos == TAB_REELS);
        notifyReelsTabVisibility(pos == TAB_REELS, pos);
    };

    /** Window-inset work + Reels player hand-off: one coalesced run right AFTER the tab frame is drawn. */
    private void scheduleTabHeavyWork() {
        if (tabHeavyPosted) return;
        tabHeavyPosted = true;
        android.view.Choreographer.getInstance().postFrameCallback(t -> startupHandler.post(tabHeavyRunnable));
    }

    private void applyReelsSystemBars(boolean isReelsTab) {
        if (!isReelsTab) {
            setImmersiveMode(false);
            return;
        }
        setReelsSystemBarsVisible(com.callx.app.utils.ReelDisplayModePrefs.isNormalMode(this));
    }

    private void applyReelsTabChrome(boolean isReelsTab) {
        if (!isReelsTab) {
            setMainNavVisible(true, binding.viewPager.getCurrentItem() == TAB_CHATS);
            setImmersiveMode(false);
            return;
        }
        setMainNavVisible(false, false);
        boolean showSystemBars = com.callx.app.utils.ReelDisplayModePrefs.isNormalMode(this);
        setReelsSystemBarsVisible(showSystemBars);
    }

    /**
     * Reels-tab-only system bar toggle (used by applyReelsTabChrome). Unlike
     * setImmersiveMode(), this always keeps status/nav bar ICONS light —
     * Reels' background is black in both display modes, so dark icons would
     * be invisible against it even when the bars themselves are visible.
     */
    private void setReelsSystemBarsVisible(boolean visible) {
        final int target = visible ? 3 : 4;
        if (sysBarsState == target) return;
        sysBarsState = target;
        barsAppliedLight = -1;   // other branches set appearance directly
        WindowInsetsControllerCompat controller =
            WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (visible) {
            // Normal mode: phone status bar + nav bar VISIBLE, light (white)
            // icons/buttons so they read over the black Reels background.
            WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
            controller.show(WindowInsetsCompat.Type.statusBars()
                | WindowInsetsCompat.Type.navigationBars());
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
            controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_DEFAULT);
            getWindow().setStatusBarColor(android.graphics.Color.BLACK);
            getWindow().setNavigationBarColor(android.graphics.Color.BLACK);
        } else {
            // Immersive mode: both bars HIDDEN, edge-to-edge, swipe to reveal.
            WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
            controller.hide(WindowInsetsCompat.Type.statusBars()
                | WindowInsetsCompat.Type.navigationBars());
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
            controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
            getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        }
    }

    /**
     * Enable or disable full-screen immersive (edge-to-edge) mode.
     * When enabled (Reels tab) — true full-screen TikTok style:
     *   - Status bar AND navigation bar are both HIDDEN.
     *   - User can swipe from top/bottom edge to temporarily reveal them.
     *   - Content draws behind both bars (edge-to-edge).
     * When disabled (other tabs), normal system chrome is fully restored.
     */
    private String reelsFragmentTag;   // v949
    private int sysBarsState = 0;   // v949: 0 unknown, 1 normal, 2 immersive, 3 reels+bars, 4 reels hidden

    /** Chats tab uses black bars (neon theme); other tabs follow colorSurface. Unchanged values are skipped. */
    private void applyTabBarColors() {
        if (!com.callx.app.ui.NeonTheme.ON) {
            final int surface = resolveSurfaceColor();
            if (barsAppliedLight != (barsSurfaceLuminanceLight ? 1 : 0)) {
                barsAppliedLight = barsSurfaceLuminanceLight ? 1 : 0;
                WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
                c.setAppearanceLightStatusBars(barsSurfaceLuminanceLight);
                c.setAppearanceLightNavigationBars(barsSurfaceLuminanceLight);
            }
            if (getWindow().getStatusBarColor() != surface) getWindow().setStatusBarColor(surface);
            if (getWindow().getNavigationBarColor() != surface) getWindow().setNavigationBarColor(surface);
            return;
        }
        // Transparent bars: the window's NeonBackground runs from the status bar to the system navigation bar.
        final int night = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        final boolean lightIcons = night != android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (barsAppliedLight != (lightIcons ? 1 : 0)) {
            barsAppliedLight = lightIcons ? 1 : 0;
            WindowInsetsControllerCompat controller =
                    WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
            controller.setAppearanceLightStatusBars(lightIcons);
            controller.setAppearanceLightNavigationBars(lightIcons);
        }
        final int clear = android.graphics.Color.TRANSPARENT;
        if (getWindow().getStatusBarColor() != clear) getWindow().setStatusBarColor(clear);
        if (getWindow().getNavigationBarColor() != clear) getWindow().setNavigationBarColor(clear);
    }

    /** v1204: window backdrop (neon theme only, else null). */
    private com.callx.app.ui.NeonBackground neonBg;

    /** v1204: Reels (opaque black, full window) settled on screen → backdrop draws a plain clear, not the bitmap. */
    private void updateNeonBgCover() {
        if (neonBg == null || binding == null) return;
        neonBg.setCovered(binding.viewPager.getCurrentItem() == TAB_REELS
                && binding.viewPager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE);
    }

    private int chatsChromeState = -1;

    /** Floating neon nav + green FAB on Chats; the normal look elsewhere. */
    private void applyChatsChrome(boolean chats) {
        if (chatsChromeState == (chats ? 1 : 0)) return;
        chatsChromeState = chats ? 1 : 0;
        binding.bottomNav.setNeon(chats);
        binding.fabAction.setBackgroundTintList(com.callx.app.ui.DefaultDrawables.solidCsl(chats ? 0xFF10D955
                : androidx.core.content.ContextCompat.getColor(this, R.color.brand_primary)));   // shared CSL, no alloc per tab switch
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            binding.fabAction.setOutlineSpotShadowColor(chats ? 0xFF1BF25E : 0xFF000000);
            binding.fabAction.setOutlineAmbientShadowColor(chats ? 0xFF1BF25E : 0xFF000000);
        }
        binding.fabAction.setCompatElevation((chats ? 10f : 2f) * getResources().getDisplayMetrics().density);
        if (navDividerView != null && chats) navDividerView.setVisibility(View.INVISIBLE);
    }

    private void setImmersiveMode(boolean immersive) {
        // v949: this ran (setDecorFitsSystemWindows + show/hide + colours = window insets dispatch) on EVERY page
        // change and EVERY onResume. Only re-apply when the target state actually differs.
        final int target = immersive ? 2 : 1;
        if (sysBarsState == target) return;
        sysBarsState = target;
        barsAppliedLight = -1;   // other branches set appearance directly
        WindowInsetsControllerCompat controller =
            WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (immersive) {
            // Content draws behind status bar + nav bar (edge-to-edge)
            WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

            // Status bar: HIDDEN (same as ChatActivity) — swipe from top to reveal temporarily
            controller.hide(WindowInsetsCompat.Type.statusBars());
            // White icons on status bar so they are readable over dark video (on swipe-reveal)
            controller.setAppearanceLightStatusBars(false);
            // Navigation bar: hide so video extends to bottom
            controller.hide(WindowInsetsCompat.Type.navigationBars());
            controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);

            getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
            getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        } else {
            WindowCompat.setDecorFitsSystemWindows(getWindow(), true);

            controller.show(WindowInsetsCompat.Type.statusBars()
                | WindowInsetsCompat.Type.navigationBars());
            controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_DEFAULT);
            // Tabs (Chats etc.): bars sit over colorSurface (AppBarLayout on top, bottom-nav container below).
            // Icon contrast follows that surface in BOTH themes: dark icons on light, light icons on dark.
            // (Was hard-coded light-status=true and nav never set -> bad icons in dark mode / after Reels.)
            applyTabBarColors();
        }
    }

    // Surface colour + its luminance verdict are per-theme constants: resolve once per day/night flip,
    // not on every tab change (resolveAttribute + luminance math on the main thread each time).
    private int barsSurfaceCache = 0, barsSurfaceNightKey = -1;
    private boolean barsSurfaceLuminanceLight = true;
    private int createdNightKey = -1;           // v1100: day/night mode this activity instance was created under
    private boolean nightRecreatePending;       // v1100: recreate() already queued for a day/night flip
    // v1101: survive the recreate (same process): tab back-history + "this onCreate is a theme rebuild" marker
    private static boolean sNightRecreate;
    private static java.util.ArrayList<Integer> sTabHistory;
    private boolean recreatedForNight;

    private boolean nightModeMismatch() {
        return createdNightKey != -1 && (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK) != createdNightKey;
    }

    /** One coalesced recreate() for a real day/night flip; re-checks at run time so a flip-back cancels it. */
    private void requestNightRecreate() {
        if (nightRecreatePending) return;
        nightRecreatePending = true;
        barsSurfaceNightKey = -1;
        getWindow().getDecorView().post(() -> {
            if (!isFinishing() && !isDestroyed() && nightModeMismatch()) {
                sNightRecreate = true;
                sTabHistory = new java.util.ArrayList<>(tabHistoryStack);   // head (= current tab) first
                recreate();
            } else {
                nightRecreatePending = false;   // flipped back / going away -> nothing to rebuild
            }
        });
    }
    private int barsAppliedLight = -1;   // -1 unknown, 0 dark icons off, 1 dark icons on; reset by Reels/immersive paths

    /** Resolved ?attr/colorSurface of the current theme (day/night aware). */
    private int resolveSurfaceColor() {
        final int nightKey = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        if (barsSurfaceNightKey == nightKey) return barsSurfaceCache;
        final int c = resolveSurfaceColorUncached();
        barsSurfaceCache = c;
        barsSurfaceNightKey = nightKey;
        barsSurfaceLuminanceLight = androidx.core.graphics.ColorUtils.calculateLuminance(c) > 0.5;
        return c;
    }

    private int resolveSurfaceColorUncached() {
        final android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(com.google.android.material.R.attr.colorSurface, tv, true)) {
            if (tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT
                    && tv.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT) return tv.data;
            if (tv.resourceId != 0) return androidx.core.content.ContextCompat.getColor(this, tv.resourceId);
        }
        return android.graphics.Color.WHITE;
    }

    @Override
    public void onConfigurationChanged(@androidx.annotation.NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // uiMode is in configChanges (no recreate): re-resolve bar colours/icons, but ONLY on a real day/night
        // flip (rotation / screenSize / keyboard changes arrive here too and must not re-layout the window).
        final int night = newConfig.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        // v1100: the whole tab UI (chat list rows, chips, bottom nav, header, status/calls/reels tabs) resolved its
        // colours/drawables at inflate time, so on a real day/night flip only the bars were re-themed and the rest
        // stayed in the old theme. Correct approach = rebuild the activity under the new configuration (framework
        // re-inflates every layout / drawable / ColorStateList; ViewPager2 restores the selected tab itself).
        if (createdNightKey != -1 && night != createdNightKey) {
            // v1101: rebuild only while the user can see the screen. Stopped/background -> onResume() does it when they
            // come back (and a flip back to the original mode before that cancels it: no rebuild at all).
            if (getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) requestNightRecreate();
            return;
        }
        if (night == barsSurfaceNightKey) return;
        barsSurfaceNightKey = -1;   // theme changed -> drop cached surface colour
        if (sysBarsState == 1 || sysBarsState == 2 || sysBarsState == 0) {
            sysBarsState = 0;
            if (binding != null && binding.viewPager != null) {
                applyReelsTabChrome(binding.viewPager.getCurrentItem() == TAB_REELS);
            }
        }
    }

    /**
     * Called once — the very first time the user ever lands on the Reels tab.
     * Shown non-cancelable so the user picks a real answer; MainActivity itself
     * is the listener since it shows the sheet on its own FragmentManager.
     */
    private void showReelDisplayModeFirstVisitChooser() {
        ReelDisplayModeBottomSheet sheet = ReelDisplayModeBottomSheet.newInstance(
            ReelDisplayModePrefs.MODE_IMMERSIVE, true);
        sheet.show(getSupportFragmentManager(), ReelDisplayModeBottomSheet.TAG);
    }

    /** ReelDisplayModeBottomSheet.OnModeSelectedListener — first-visit chooser answered. */
    @Override
    public void onModeSelected(String mode) {
        ReelDisplayModePrefs.setMode(this, mode);
        ReelDisplayModePrefs.markAsked(this);
        applyReelDisplayModeIfOnReelsTab();
    }

    /**
     * ReelDisplayModeListener — the user changed their mind from the Reels
     * 3-dot menu while still sitting on the Reels tab (no tab-switch to
     * trigger the usual re-check), so re-apply chrome visibility right now.
     */
    @Override
    public void onReelDisplayModeChanged(String mode) {
        applyReelDisplayModeIfOnReelsTab();
    }

    private void applyReelDisplayModeIfOnReelsTab() {
        if (binding.viewPager.getCurrentItem() == TAB_REELS) {
            applyReelsTabChrome(true);
        }
    }

    /**
     * Called by ReelsFragment back button to return to the Chats tab.
     */
    public void exitReelsTab() {
        binding.viewPager.setCurrentItem(TAB_CHATS, true);
    }

    /**
     * Notifies the ReelsFragment whether it is the currently visible tab.
     *
     * When the user navigates AWAY from Reels to the Chat tab specifically,
     * the current reel's ExoPlayer surface is transferred to a small floating
     * overlay (ReelChatDockedPlayer) so playback continues uninterrupted while
     * the user reads/sends messages.
     *
     * When the user returns to Reels, the surface is transferred back and
     * playback resumes seamlessly.
     *
     * For any other tab switch (Status, Groups, Calls), normal pause applies.
     *
     * @param isReelsTabActive true when the Reels tab is the newly selected tab.
     * @param newTabPosition   the ViewPager2 position that was just selected.
     */
    @OptIn(markerClass = UnstableApi.class)
    private void notifyReelsTabVisibility(boolean isReelsTabActive, int newTabPosition) {
        if (reelsFragmentTag == null) {
            reelsFragmentTag = "f" + binding.viewPager.getAdapter().getItemId(TAB_REELS);   // v949: built once
        }
        androidx.fragment.app.Fragment f = getSupportFragmentManager().findFragmentByTag(reelsFragmentTag);
        if (!(f instanceof ReelsFragment)) return;
        ReelsFragment reelsFragment = (ReelsFragment) f;

        if (isReelsTabActive) {
            // ── Returning to Reels ────────────────────────────────────────────
            if (dockedPlayer != null && dockedPlayer.isActive()) {
                // Transfer ExoPlayer surface back to fragment BEFORE resuming playback.
                // collapseBack() calls originalFragmentPlayerView.setPlayer(player),
                // so when onTabResumed() → startPlayback() runs, the view is ready.
                // v11: isActive() (not isShowing()) — must still hand the surface
                // back even if the docked overlay happens to be mid cross-Activity
                // handoff (detached but session still alive) right now.
                dockedPlayer.collapseBack();
                dockedPlayer = null;
            }
            reelsFragment.onTabResumed();

        } else {
            // ── Leaving Reels ─────────────────────────────────────────────────
            boolean isGoingToChat = (newTabPosition == TAB_CHATS)
                && com.callx.app.docked.DockedPlayerSettings.isEnabled(this);

            if (isGoingToChat) {
                // ── Chat-tab docking: keep reel playing in mini overlay ────────
                // Dismiss any stale docked player first (e.g. from a previous switch)
                if (dockedPlayer != null && dockedPlayer.isActive()) {
                    dockedPlayer.dismiss(false);
                }
                dockedPlayer = new ReelChatDockedPlayer(this);
                final ReelChatDockedPlayer dockedRef = dockedPlayer;

                reelsFragment.onTabPausedForChat((player, fragmentPlayerView, thumbUrl) -> {
                    // Safety: activity might have been destroyed by the time the
                    // callback fires (synchronous in practice, but guard anyway)
                    if (isDestroyed() || isFinishing()) return;

                    dockedRef.show(player, fragmentPlayerView, thumbUrl,
                            new ReelChatDockedPlayer.Callback() {

                        @Override
                        public void onDockedPlayerDismissed() {
                            // User closed the mini-player → disable PiP then release.
                            dockedRef.disableAutoEnterPip();
                            if (dockedPlayer == dockedRef) dockedPlayer = null;
                            reelsFragment.onTabPaused();
                        }

                        @Override
                        public void onDockedPlayerExpandRequested() {
                            // Feature 2: Double-tap → collapse surface back + switch to Reels.
                            dockedRef.disableAutoEnterPip();
                            dockedRef.collapseBack();
                            if (dockedPlayer == dockedRef) dockedPlayer = null;
                            binding.viewPager.setCurrentItem(TAB_REELS, false);
                        }

                        @Override
                        public void onDockedPlayerNextReel() {
                            // Feature 4: Swipe-up → advance to next reel in mini player.
                            reelsFragment.advanceToNextForDockedPlayer(dockedRef);
                        }
                    });

                    // Feature 5 — register PiP params immediately after show().
                    // API 31+: setAutoEnterEnabled(true) handles gesture-home nav
                    //          without needing onUserLeaveHint() at all.
                    // API 26-30: params pre-registered for reliable onUserLeaveHint.
                    dockedRef.enableAutoEnterPip();
                });

            } else {
                // ── Other tab (Status, Groups, Calls): normal pause ───────────
                // If a docked player is showing (user switches from Chat → Groups),
                // dismiss it properly so we don't leak the player surface.
                if (dockedPlayer != null && dockedPlayer.isActive()) {
                    dockedPlayer.dismiss(false);
                    dockedPlayer = null;
                    // Normal pause handles player release
                }
                reelsFragment.onTabPaused();
            }
        }
    }

    /** v757: per-contact story-notification listeners are only the fallback when the server feed is unavailable. */
    private void maybeStartLegacyStoryNotif(String uid, java.util.Set<String> contactsSnap) {
        com.callx.app.utils.StatusFeedHub.State st = com.callx.app.utils.StatusFeedHub.state();
        if (st == com.callx.app.utils.StatusFeedHub.State.READY) {
            if (!storyStatusListeners.isEmpty()) {
                for (java.util.Map.Entry<DatabaseReference, ChildEventListener> entry
                        : storyStatusListeners.entrySet()) {
                    entry.getKey().removeEventListener(entry.getValue());
                }
                storyStatusListeners.clear();
            }
            storyListenersLoading = false;
            return;
        }
        if (st != com.callx.app.utils.StatusFeedHub.State.UNAVAILABLE) return; // PENDING: wait for the hub
        if (!storyListenersLoading && storyStatusListeners.isEmpty()) {
            storyListenersLoading = true;
            loadContactUidsForStoryNotif(uid, contactsSnap);
        }
    }

    /** v757: same in-app story notification as the legacy listeners, driven by the feed (no per-contact listeners). */
    private void notifyFreshFeedStatuses(java.util.Map<String, com.callx.app.utils.StatusFeedHub.Entry> feedOwners) {
        final long nowMs = System.currentTimeMillis();
        for (final com.callx.app.utils.StatusFeedHub.Entry e : feedOwners.values()) {
            if (e.id == null || e.ts <= 0 || nowMs - e.ts > 60_000L) continue; // only fresh (< 60 s) statuses
            if (!notifiedStatusIds.add(e.id)) continue;
            FirebaseUtils.getUserRef(e.ownerUid).addListenerForSingleValueEvent(
                new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot userSnap) {
                        if (!badgeListenersAttached) return;
                        String cName  = userSnap.child("name").getValue(String.class);
                        String cThumb = userSnap.child("thumbUrl").getValue(String.class);
                        String cPhotoFull = userSnap.child("photoUrl").getValue(String.class);
                        String cPhoto = (cThumb != null && !cThumb.isEmpty()) ? cThumb : cPhotoFull;
                        StoryNotificationWorker.enqueue(
                                MainActivity.this,
                                e.ownerUid,
                                cName,
                                cPhoto,
                                e.type  != null ? e.type  : "text",
                                e.text  != null ? e.text  : "",
                                e.media != null ? e.media : "");
                    }
                    @Override public void onCancelled(DatabaseError err) {}
                });
        }
    }

    /**
     * Loads the current user's contact UIDs, then attaches a ChildEventListener on
     * statuses/{contactUid} for each contact. When a new child is added (new status
     * posted), enqueues StoryNotificationWorker to show a notification kill-safely.
     */
    private void loadContactUidsForStoryNotif(String myUid, java.util.Set<String> snap) {
        for (final String contactUid : snap) {
                        if (contactUid == null) continue;

                        // Fetch contact's name + photo for the notification
                        FirebaseUtils.getUserRef(contactUid).addListenerForSingleValueEvent(
                            new ValueEventListener() {
                                @Override public void onDataChange(DataSnapshot userSnap) {
                                    if (!badgeListenersAttached) return;
                                    String cName  = userSnap.child("name").getValue(String.class);
                                    String cThumb = userSnap.child("thumbUrl").getValue(String.class);
                                    String cPhotoFull = userSnap.child("photoUrl").getValue(String.class);
                                    String cPhoto = (cThumb != null && !cThumb.isEmpty()) ? cThumb : cPhotoFull;

                                    // Listen for new status items from this contact
                                    DatabaseReference statusRef =
                                            FirebaseUtils.getUserStatusRef(contactUid);
                                    ChildEventListener statusListener =
                                        new ChildEventListener() {
                                            @Override public void onChildAdded(
                                                    DataSnapshot statusSnap, String prev) {
                                                String sid = statusSnap.getKey();
                                                if (sid == null
                                                    || notifiedStatusIds.contains(sid)) return;
                                                // Only notify for fresh statuses (< 60 s old)
                                                Long ts = statusSnap
                                                    .child("timestamp").getValue(Long.class);
                                                if (ts == null
                                                    || System.currentTimeMillis() - ts > 60_000)
                                                    return;
                                                notifiedStatusIds.add(sid);

                                                String type = statusSnap.child("type")
                                                    .getValue(String.class);
                                                String text = statusSnap.child("text")
                                                    .getValue(String.class);
                                                String media= statusSnap.child("mediaUrl")
                                                    .getValue(String.class);

                                                StoryNotificationWorker.enqueue(
                                                    MainActivity.this,
                                                    contactUid,
                                                    cName,
                                                    cPhoto,
                                                    type != null ? type : "text",
                                                    text  != null ? text  : "",
                                                    media != null ? media : "");
                                            }
                                            @Override public void onChildChanged(DataSnapshot s, String p) {}
                                            @Override public void onChildRemoved(DataSnapshot s) {}
                                            @Override public void onChildMoved(DataSnapshot s, String p) {}
                                            @Override public void onCancelled(DatabaseError e) {}
                                        };

                                    if (!badgeListenersAttached) return;
                                    if (com.callx.app.utils.StatusFeedHub.state()
                                            == com.callx.app.utils.StatusFeedHub.State.READY) return; // v757: feed took over meanwhile
                                    storyStatusListeners.put(statusRef, statusListener);
                                    statusRef.addChildEventListener(statusListener);
                                }
                                @Override public void onCancelled(DatabaseError e) {}
                            });
        }
    }

    private void refreshFcmToken() {
        String uid = currentUid();
        if (uid == null) return;
        FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> {
            if (token == null) return;
            FirebaseDatabase.getInstance(Constants.DB_URL)
                .getReference("users").child(uid)
                .child("fcmToken").setValue(token);
        });
    }

    @Override
    public void onBackPressed() {
        // Instagram-style tab history navigation:
        // If we have more than one tab in history, pop the current and go to previous
        if (!tabHistoryStack.isEmpty()) {
            tabHistoryStack.pop();  // Remove current tab
        }
        
        if (!tabHistoryStack.isEmpty()) {
            // Navigate to the previous tab without adding to history again
            int previousTab = tabHistoryStack.peek();
            binding.viewPager.setCurrentItem(previousTab, false);
        } else {
            // No history, fall back to default behavior (close app)
            super.onBackPressed();
        }
    }

    // ── v21: Overflow menu — Delete All Chats ────────────────────────────

    // v1166: onCreateOptionsMenu removed — menu is inflated lazily by the 3-dot PopupMenu (see onCreate).

    // v1167: 3-dot popup. Two cached variants (Chats tab / other tabs). Menus are split into
    // chats / debug / common XML so no per-item setVisible is needed; debug items only in DEBUG builds.
    private android.widget.PopupWindow popupChats, popupOther;

    private interface MenuRowAdder { android.widget.TextView add(android.widget.LinearLayout page, CharSequence title, Runnable run); }   // minSdk 23: no BiConsumer

    // Rows are plain TextViews built once and reused (PopupMenu re-inflated them on every show).
    private android.widget.PopupWindow buildMoreMenu(boolean chatsTab) {
        androidx.appcompat.widget.PopupMenu source =
                new androidx.appcompat.widget.PopupMenu(this, binding.btnMoreToolbar);
        android.view.MenuInflater mi = source.getMenuInflater();
        android.view.Menu menu = source.getMenu();
        if (chatsTab) {
            mi.inflate(R.menu.main_menu_chats, menu);
            mi.inflate(R.menu.main_menu_debug, menu);
        }
        mi.inflate(R.menu.main_menu_common, menu);

        final float d = getResources().getDisplayMetrics().density;
        final int width = Math.round(240 * d);
        android.util.TypedValue bg = new android.util.TypedValue();
        getTheme().resolveAttribute(androidx.appcompat.R.attr.colorBackgroundFloating, bg, true);

        android.widget.LinearLayout list = new android.widget.LinearLayout(this);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        final Runnable[] goBack = new Runnable[1];
        final com.callx.app.chat.ui.MenuScroll scroller =
                new com.callx.app.chat.ui.MenuScroll(this, () -> goBack[0].run());
        scroller.addView(list);
        final android.widget.PopupWindow window = new android.widget.PopupWindow(
                scroller, width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(bg.data));
        window.setElevation(8 * d);

        android.util.TypedValue ripple = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
        final int textColor = androidx.core.content.ContextCompat.getColor(this, R.color.text_primary);
        Object[] tree = chatsTab ? new Object[]{
                R.id.action_new_group, R.id.action_broadcast_list,
                new Object[]{"Apps", R.id.action_open_x, R.id.action_open_youtube, R.id.action_open_games,
                        R.id.action_open_voice_rooms},
                R.id.action_payments, R.id.action_settings,
                new Object[]{"More", R.id.action_theme, R.id.action_about, R.id.action_delete_all_chats,
                        new Object[]{"Developer", R.id.action_performance_report, R.id.action_chats_open_log,
                                R.id.action_ultra_diagnostics}}}
                : new Object[]{R.id.action_theme, R.id.action_settings, R.id.action_payments};

        // one row of the menu; a group swaps the rows in place and a back row returns
        final android.util.SparseIntArray icons = new android.util.SparseIntArray();
        icons.put(R.id.action_new_group, R.drawable.ic_group);
        icons.put(R.id.action_broadcast_list, R.drawable.ic_broadcast);
        icons.put(R.id.action_delete_all_chats, R.drawable.ic_delete);
        icons.put(R.id.action_open_x, R.drawable.ic_x_logo);
        icons.put(R.id.action_open_youtube, R.drawable.ic_youtube_logo);
        icons.put(R.id.action_open_games, R.drawable.ic_more_apps_stack);
        icons.put(R.id.action_open_voice_rooms, R.drawable.ic_mic);
        icons.put(R.id.action_about, R.drawable.ic_info);
        icons.put(R.id.action_performance_report, R.drawable.ic_schedule);
        icons.put(R.id.action_chats_open_log, R.drawable.ic_file);
        icons.put(R.id.action_ultra_diagnostics, R.drawable.ic_search);
        icons.put(R.id.action_theme, R.drawable.ic_wp_palette);
        icons.put(R.id.action_settings, R.drawable.ic_settings);
        icons.put(R.id.action_payments, R.drawable.ic_payment);
        final MenuRowAdder addRow = (page, title, run) -> {
            android.widget.TextView row = new android.widget.TextView(this);
            row.setText(title);
            row.setTextSize(16);
            row.setTextColor(textColor);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(Math.round(16 * d), 0, Math.round(16 * d), 0);
            row.setBackgroundResource(ripple.resourceId);
            row.setOnClickListener(v -> run.run());
            page.addView(row, new android.widget.LinearLayout.LayoutParams(width, Math.round(48 * d)));
            return row;
        };
        final java.util.ArrayDeque<Object[]> path = new java.util.ArrayDeque<>();
        final Runnable[] render = new Runnable[1];
        final java.util.IdentityHashMap<Object[], android.widget.LinearLayout> pages = new java.util.IdentityHashMap<>();
        pages.put(tree, list);
        final java.util.Set<Object[]> built = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<Object[], Boolean>());
        render[0] = () -> {
            Object[] nodes = path.isEmpty() ? tree : path.peek();
            android.widget.LinearLayout page = pages.get(nodes);
            if (page == null) {
                page = new android.widget.LinearLayout(this);
                page.setOrientation(android.widget.LinearLayout.VERTICAL);
                pages.put(nodes, page);
            }
            if (page.getParent() == null) {
                scroller.removeAllViews();
                scroller.addView(page);
            }
            scroller.scrollTo(0, 0);
            if (built.add(nodes)) {   // rows and icons are made on the first visit only
            if (!path.isEmpty()) addRow.add(page, "\u2039  " + nodes[0], () -> goBack[0].run());
            for (Object node : nodes) {
                if (node instanceof Object[]) {
                    Object[] group = (Object[]) node;
                    android.widget.TextView header = addRow.add(page, group[0] + "  \u203A", () -> {
                        path.push(group);
                        render[0].run();
                        scroller.setInSubmenu(true);
                        com.callx.app.chat.ui.MenuScroll.slide(scroller.getChildAt(0), true);
                    });
                    com.callx.app.chat.ui.MenuScroll.style(header, "Apps".equals(group[0]) ? R.drawable.ic_more_apps_stack
                            : "More".equals(group[0]) ? R.drawable.ic_more_vert : R.drawable.ic_info, false);
                } else if (node instanceof Integer) {
                    android.view.MenuItem item = menu.findItem((Integer) node);
                    if (item == null) continue;
                    android.widget.TextView row = addRow.add(page, item.getTitle(), () -> {
                        window.dismiss();
                        onOptionsItemSelected(item);
                    });
                    com.callx.app.chat.ui.MenuScroll.style(row, icons.get(item.getItemId()),
                            item.getItemId() == R.id.action_delete_all_chats);
                }
            }
            }
            scroller.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED));
            if (window.isShowing()) window.update(width, scroller.getMeasuredHeight());
        };
        goBack[0] = () -> {
            path.poll();
            render[0].run();
            scroller.setInSubmenu(!path.isEmpty());
            com.callx.app.chat.ui.MenuScroll.slide(scroller.getChildAt(0), false);
        };
        window.setOnDismissListener(() -> {
            scroller.setInSubmenu(false);
            path.clear();
            binding.btnMoreToolbar.post(render[0]);   // the popup views are detached by now
        });
        render[0].run();
        return window;
    }

    private void showThemeDialog() {
        final int current = com.callx.app.ui.NeonTheme.ON ? 1 : 0;
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Theme (app restarts)")
                .setSingleChoiceItems(new String[]{"Default", "Neon"}, current, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == current) return;
                    // A restart would drop a live call
                    if (com.callx.app.services.CallForegroundService.isRunning) {
                        android.widget.Toast.makeText(this, "Call khatam hone ke baad theme badlein",
                                android.widget.Toast.LENGTH_SHORT).show();
                        return;
                    }
                    com.callx.app.ui.NeonTheme.save(this, which == 1);
                    Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
                    if (launch == null) return;
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(launch);
                    Runtime.getRuntime().exit(0);   // drops row pools and static caches of the old theme
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showMoreMenu() {
        final boolean chatsTab = binding.viewPager.getCurrentItem() == TAB_CHATS;
        android.widget.PopupWindow pm = chatsTab ? popupChats : popupOther;
        if (pm == null) {
            pm = buildMoreMenu(chatsTab);
            if (chatsTab) popupChats = pm; else popupOther = pm;
        }
        pm.showAsDropDown(binding.btnMoreToolbar, 0, -binding.btnMoreToolbar.getHeight(),
                android.view.Gravity.END);
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        int id = item.getItemId();

        // ── New Group (entry point moved here with the Groups tab merge) ────
        if (id == R.id.action_new_group) {
            startActivity(new Intent(this, NewGroupActivity.class));
            return true;
        }

        // ── Broadcast List entry point ──────────────────────────────────────
        if (id == R.id.action_broadcast_list) {
            startActivity(new Intent(this,
                com.callx.app.broadcast.BroadcastListsActivity.class));
            return true;
        }

        if (id == R.id.action_chats_open_log) {
            showChatsOpenLogDialog();
            return true;
        }
        if (id == R.id.action_performance_report) {
            startActivity(new Intent(this, PerformanceReportActivity.class));
            return true;
        }

        if (id == R.id.action_ultra_diagnostics) {
            startActivity(new Intent(this, UltraDiagnosticsActivity.class));
            return true;
        }

        // v251: X / YouTube / Games — moved here from the Chats tab
        // quick-access row (header_quick_access removed from
        // fragment_chats.xml). Same target Activities the row used to open.
        if (id == R.id.action_open_x) {
            try {
                startActivity(new Intent(this, com.callx.app.feed.XActivity.class));
            } catch (Exception e) {
                android.widget.Toast.makeText(this, "X not available",
                    android.widget.Toast.LENGTH_SHORT).show();
            }
            return true;
        }

        if (id == R.id.action_open_youtube) {
            try {
                startActivity(new Intent(this, com.callx.app.home.YouTubeActivity.class));
            } catch (Exception e) {
                android.widget.Toast.makeText(this, "YouTube not available",
                    android.widget.Toast.LENGTH_SHORT).show();
            }
            return true;
        }

        // v792: Voice Rooms home (UI only — demo data)
        if (id == R.id.action_open_voice_rooms) {
            try {
                startActivity(new Intent(this,
                    com.callx.app.voicerooms.VoiceRoomsHomeActivity.class));
            } catch (Exception e) {
                android.widget.Toast.makeText(this, "Voice Rooms coming soon!",
                    android.widget.Toast.LENGTH_SHORT).show();
            }
            return true;
        }

        if (id == R.id.action_open_games) {
            try {
                startActivity(new Intent(this, com.callx.app.hub.GamesHubActivity.class));
            } catch (Exception e) {
                android.widget.Toast.makeText(this, "Games coming soon!",
                    android.widget.Toast.LENGTH_SHORT).show();
            }
            return true;
        }

        if (id == R.id.action_about) {
            // Kotlin AboutActivity — app module ka pehla Kotlin screen
            startActivity(new Intent(this, com.callx.app.activities.AboutActivity.class));
            return true;
        }

        if (id == R.id.action_theme) {
            showThemeDialog();
            return true;
        }
        if (id == R.id.action_settings) {
            startActivity(new Intent(this, AccountMenuActivity.class));
            overridePendingTransition(0, 0);
            return true;
        }

        if (id == R.id.action_payments) {
            startActivity(new Intent(this,
                    com.callx.app.payments.ui.PaymentsHomeActivity.class));
            overridePendingTransition(0, 0);
            return true;
        }

        if (id == R.id.action_delete_all_chats) {
            // v1167: direct call (was reflection getMethod/invoke)
            androidx.fragment.app.Fragment frag = getSupportFragmentManager()
                    .findFragmentByTag("f" + binding.viewPager.getAdapter().getItemId(TAB_CHATS));
            if (frag instanceof com.callx.app.chatlist.ChatsFragment) {
                ((com.callx.app.chatlist.ChatsFragment) frag).confirmDeleteAll();
            } else {
                android.widget.Toast.makeText(this,
                    "Delete All not available", android.widget.Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // v843: on-device viewer for the Chats-tab open timing log (no adb needed).
    private void showChatsOpenLogDialog() {
        final String logText = "== CHATS TAB OPEN TIMING (ms since process start) ==\n"
                + com.callx.app.debug.TabOpenPerfLog.getAll();
        final android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(logText);
        tv.setTextIsSelectable(true);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextSize(11f);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(tv);
        new android.app.AlertDialog.Builder(this)
                .setTitle("🐞 Chats Open Log")
                .setView(scroll)
                .setPositiveButton("Copy", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                "ChatsOpenLog", logText));
                        android.widget.Toast.makeText(this, "Log copied",
                                android.widget.Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Clear", (d, w) -> {
                    com.callx.app.debug.TabOpenPerfLog.clear();
                    android.widget.Toast.makeText(this, "Log cleared",
                            android.widget.Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }
}
