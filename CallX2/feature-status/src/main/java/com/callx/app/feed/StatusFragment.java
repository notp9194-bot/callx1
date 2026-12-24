package com.callx.app.feed;
import com.callx.app.utils.AlertDialogStyler;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.base.BaseFragment;                    // ← WhatsApp-level BaseFragment
import com.callx.app.db.entity.ChannelEntity;
import com.callx.app.db.entity.StatusEntity;
import com.callx.app.models.StatusItem;
import com.callx.app.status.R;
import com.callx.app.feed.StatusListAdapter;
import com.callx.app.channel.ChannelSectionAdapter;
import com.callx.app.channel.ChannelViewerActivity;
import com.callx.app.channel.ExploreChannelsActivity;
import com.callx.app.channel.CreateChannelInfoSheet;
import com.callx.app.viewmodel.ChannelViewModel;          // ← core ViewModel
import com.callx.app.viewmodel.StatusViewModel;            // ← core ViewModel
import com.callx.app.utils.*;
import com.google.firebase.database.*;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * StatusFragment v28 — WhatsApp-level architecture (shared core + feature layer).
 *
 * KEY CHANGES from v27:
 *   • Extends BaseFragment (common auth guard, runSafely helpers)
 *   • ChannelViewModel drives the channels section — NO direct Firebase calls for channels
 *   • StatusViewModel drives status loading — replaces scattered Firebase listeners
 *   • ChannelSectionAdapter now uses ChannelEntity (from core) instead of Channel model
 *   • ConcatAdapter: StatusListAdapter + ChannelSectionAdapter (unchanged)
 *
 * Data flow:
 *   Firebase → ChannelRepository/StatusRepository → Room
 *              → ChannelViewModel/StatusViewModel → LiveData → this Fragment
 */
public class StatusFragment extends BaseFragment {

    private StatusListAdapter    statusAdapter;
    private ChannelSectionAdapter channelAdapter;

    private ChannelViewModel channelViewModel;
    private StatusViewModel  statusViewModel;

    // Legacy live Firebase listeners kept for now (StatusListAdapter still needs them
    // for per-contact seen/mute/close-friends logic — will migrate in next sprint)
    private final Map<String, List<StatusItem>> statusMap  = new LinkedHashMap<>();
    // Instagram-style continuous playback queue — see rebuildStatusAdapter().
    private final ArrayList<String> queueOwnerUids  = new ArrayList<>();
    private final ArrayList<String> queueOwnerNames = new ArrayList<>();
    /** Same avatar URLs the tray already renders — handed to the viewer so its header avatar needs no lookup. */
    private final ArrayList<String> queueOwnerPhotos = new ArrayList<>();
    private final Map<String, Set<String>>       seenMap   = new HashMap<>();
    private final List<StatusItem>               myStatuses = new ArrayList<>();

    // ── BUG FIX (WhatsApp-level status expiry) ──────────────────────────────
    // statusMap/myStatuses were previously only ever filtered by expiresAt
    // at FETCH time — inside attachStatusListener's onDataChange, loadFromRoom,
    // and seedFromStatusCache. Those only re-run when something actually
    // changes on the watched Firebase path (a new status posted/deleted) —
    // never merely because time passed. So a status tile that was valid when
    // the Status tab was opened stayed in the carousel (media now failing to
    // load → placeholder) for as long as the fragment sat open with no other
    // write happening, instead of vanishing the instant its own 24h timer hit.
    // This sweep self-reschedules to fire exactly when the next entry is due
    // to expire (not blind fixed-interval polling), so an item disappears
    // from the carousel within ~1s of its real expiry — same as WhatsApp.
    private final android.os.Handler statusExpirySweepHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable statusExpirySweepRunnable = this::sweepExpiredStatuses;
    private long lastTimeLabelRefreshMs = 0L;
    // v555: wall-clock time at which the first visible "5m ago"/"2h ago" label changes. The sweep only
    // rebuilds for labels when this is due (was: full rebuild every 60s even if no label would change).
    private long nextLabelChangeMs = Long.MAX_VALUE;
    // v554: per-contact listeners (status/{uid}) instead of one listener on the whole status root.
    private final Map<String, ValueEventListener> statusListeners = new HashMap<>();
    private final Set<String> pendingFirst = new HashSet<>();        // watched uids whose first snapshot hasn't landed yet
    private final Set<String> firstValueDelivered = new HashSet<>(); // uids whose live (Firebase) snapshot has landed
    // v757: the server-built feed (StatusFeedHub) says which contacts have a live status; only those get a status/{uid} listener.
    private final Set<String> statusContactUids = new HashSet<>();
    private StatusFeedHub.Listener statusFeedListener;
    private volatile int statusListenerGen = 0;                               // invalidates in-flight background parses on detach
    // v554: one shared worker for snapshot parse + Room I/O (was: new thread per call, never shut down).
    private static final java.util.concurrent.ExecutorService STATUS_IO =
        Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "status-io");
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
    private ValueEventListener seenListener;
    private ValueEventListener highlightsListener;
    private final java.util.Set<String> blockedUids = new java.util.HashSet<>();
    private boolean restoredFromState;      // v731: collections were filled from StatusTabState in onCreateView
    private long    lastBuildSig;           // v731: signature of what the adapter was last given (skip identical rebuilds)
    private boolean hasBuilt;

    private com.callx.app.cache.StatusMediaPreloader mediaPreloader;
    // App-wide preloader: its dedupe maps + per-session full-video quota must survive tab open/close,
    // otherwise every open re-queues the same media from scratch.
    private static volatile com.callx.app.cache.StatusMediaPreloader sPreloader;
    private static com.callx.app.cache.StatusMediaPreloader sharedPreloader(android.content.Context c) {
        com.callx.app.cache.StatusMediaPreloader p = sPreloader;
        if (p == null) {
            synchronized (StatusFragment.class) {
                p = sPreloader;
                if (p == null) { p = new com.callx.app.cache.StatusMediaPreloader(c.getApplicationContext()); sPreloader = p; }
            }
        }
        return p;
    }
    // Housekeeping (expired-video sweep + worker schedule) is process-wide, not per tab open.
    private static long sLastHousekeepMs = 0L;
    private static final long HOUSEKEEP_EVERY_MS = 10 * 60_000L;
    // Re-open policy: listeners stay attached for a grace period after onStop, and a reload is skipped while data is fresh.
    private static final long DETACH_GRACE_MS = 30_000L;
    private static final long FRESH_MS = 45_000L;
    private long lastLoadAtMs = 0L;
    private long lastChannelRefreshMs = 0L;
    private final Runnable detachRunnable = () -> { if (isAuthenticated()) removeListeners(); };
    private long lastPreloadSig = 0L;                                        // see rebuildStatusAdapterNow()
    private com.callx.app.cache.StatusMediaPreloader preloadedBy;           // preloader instance the last sig was run on
    private EditText etSearch;
    private androidx.swiperefreshlayout.widget.SwipeRefreshLayout swipeRefresh;
    private String   searchQuery = "";

    // v952: "dirty" = something the card list depends on may have changed since the last rebuild. onStart of a LIVE fragment
    // skips the (alloc-heavy) main-thread rebuild unless dirty / a label is due / a status expired. Data callbacks all go through
    // rebuildStatusAdapter()/rebuildStatusAdapterNow() (which set it); mute/hide/close-friends/seen prefs set it via the listener.
    private boolean rebuildDirty = true;
    private android.content.Context viewCtx;
    private static final String[] DIRTY_PREFS = {"status_mute_prefs", "status_hide_prefs", "close_friends_prefs", "story_seen_state"};
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener prefsDirtyListener =
        (sp, key) -> rebuildDirty = true;   // field = strong ref (SharedPreferences holds listeners weakly)
    private List<StatusListAdapter.Entry> lbUnseen, lbSeen, lbMuted, lbHidden;   // last lists given to the adapter (saved to StatusTabState in onStop)

    // ── Lifecycle ─────────────────────────────────────────────────────────

    /** Lightweight FAB show/hide (scale+fade) — replaces FloatingActionButton.show()/hide(). */
    private static void setFabShown(View f, boolean show) {
        if (f == null) return;
        Object tag = f.getTag(R.id.fab_camera_status);
        boolean target = tag == null || (Boolean) tag;
        if (target == show) return;
        f.setTag(R.id.fab_camera_status, show);
        f.animate().cancel();
        if (show) {
            f.setVisibility(View.VISIBLE);
            f.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(150).start();
        } else {
            f.animate().scaleX(0f).scaleY(0f).alpha(0f).setDuration(120)
                .withEndAction(() -> f.setVisibility(View.INVISIBLE)).start();
        }
    }

    @Nullable @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup parent,
                             @Nullable Bundle savedInstanceState) {
        com.callx.app.utils.StatusPerf.begin("StatusTab#create");
        try { return onCreateViewImpl(inflater, parent, savedInstanceState); }
        finally { com.callx.app.utils.StatusPerf.end(); }
    }

    /**
     * v1197: the status list (my-status, carousel, headers, contact rows, channel rows) used to inflate every holder
     * synchronously in the first layout/scroll. Once the first data is in the ConcatAdapter we create the missing
     * holders for the view types actually present (2 per main-thread idle callback) and park them in the
     * RecyclerView's own pool — same technique as CallsFragment.warmRowPool, but keyed by the ConcatAdapter's
     * real (isolated) view types, so no type ids are guessed.
     */
    private void warmStatusRowPool(final RecyclerView rv, final ConcatAdapter ca) {
        if (ca.getItemCount() > 0) { startStatusRowWarm(rv, ca); return; }
        final boolean[] fired = {false};
        final RecyclerView.AdapterDataObserver obs = new RecyclerView.AdapterDataObserver() {
            private void fire() {
                if (fired[0] || ca.getItemCount() <= 0) return;
                fired[0] = true;
                rv.post(() -> {
                    try { ca.unregisterAdapterDataObserver(this); } catch (Throwable ignored) { }
                });
                startStatusRowWarm(rv, ca);
            }
            @Override public void onChanged() { fire(); }
            @Override public void onItemRangeInserted(int positionStart, int itemCount) { fire(); }
        };
        ca.registerAdapterDataObserver(obs);
    }

    private void startStatusRowWarm(final RecyclerView rv, final ConcatAdapter ca) {
        android.os.Looper.myQueue().addIdleHandler(new android.os.MessageQueue.IdleHandler() {
            @Override public boolean queueIdle() {
                if (!isAdded() || getView() == null || rv.getAdapter() != ca) return false;
                final int n = Math.min(ca.getItemCount(), 40);
                if (n <= 0) return false;
                final android.util.SparseIntArray seen = new android.util.SparseIntArray();
                for (int i = 0; i < n; i++) {
                    final int vt = ca.getItemViewType(i);
                    seen.put(vt, seen.get(vt) + 1);
                }
                final RecyclerView.RecycledViewPool pool = rv.getRecycledViewPool();
                int made = 0;
                boolean more = false;
                for (int k = 0; k < seen.size(); k++) {
                    final int vt = seen.keyAt(k);
                    final int want = seen.valueAt(k) >= 3 ? 6 : 1;   // repeated row type -> a few; singleton (header, my-status, carousel, footer) -> one
                    pool.setMaxRecycledViews(vt, Math.max(want, 5));
                    int have = pool.getRecycledViewCount(vt);
                    while (have < want && made < 2) {
                        pool.putRecycledView(ca.createViewHolder(rv, vt));
                        have++; made++;
                    }
                    if (have < want) more = true;
                }
                return more;
            }
        });
    }

    private View onCreateViewImpl(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup parent,
                             @Nullable Bundle savedInstanceState) {
        View v = inflater.inflate(com.callx.app.ui.NeonTheme.ON ? R.layout.fragment_status_neon : R.layout.fragment_status, parent, false);
        if (!isAuthenticated()) return v;
        viewCtx = v.getContext();
        StatusCardViewPool.warm(viewCtx, 7);   // v952: cards for the first carousel screen are inflated off-thread, before the first layout needs them
        registerDirtyPrefs();

        // ── ViewModels ───────────────────────────────────────────────────
        channelViewModel = new ViewModelProvider(this).get(ChannelViewModel.class);
        statusViewModel  = new ViewModelProvider(this).get(StatusViewModel.class);

        // ── Search ───────────────────────────────────────────────────────
        // v952: the inline search field (EditText + box) is a ViewStub — inflated on the first tap of the search icon only.
        final View btnSearchOpen  = v.findViewById(R.id.btn_status_search_open);
        final ViewStub searchStub = v.findViewById(R.id.stub_status_search);
        final TextView titleView  = v.findViewById(R.id.tv_status_title);
        if (titleView != null) {
            androidx.core.view.ViewCompat.setAccessibilityHeading(titleView, true);
            // 21sp title: stop it growing past the 1.3x font-scale size (huge fonts would crowd the icons).
            if (getResources().getConfiguration().fontScale > 1.3f)
                titleView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 21f * 1.3f);
        }
        // v561: search is an icon in the top row; tapping it swaps title + icon for the inline field.
        if (btnSearchOpen != null && searchStub != null) {
            btnSearchOpen.setOnClickListener(x -> {
                View searchBox = v.findViewById(R.id.fl_status_search);
                if (searchBox == null) searchBox = inflateSearchField(searchStub, v, btnSearchOpen, titleView);
                searchBox.setVisibility(View.VISIBLE);
                btnSearchOpen.setVisibility(View.GONE);
                if (titleView != null) titleView.setVisibility(View.GONE);
                if (etSearch != null) {
                    etSearch.requestFocus();
                    android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                            requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(etSearch, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }

        // ── Status privacy shortcut (v51) ───────────────────────────────
        View btnPrivacy = v.findViewById(R.id.btn_status_privacy);
        if (btnPrivacy != null) {
            btnPrivacy.setOnClickListener(x -> {
                if (getContext() == null) return;
                com.callx.app.privacy.StatusPrivacyBottomSheet.show(
                    requireContext(), myUid(), (mode, selectedUids) ->
                        Toast.makeText(getContext(), "Status privacy updated",
                            Toast.LENGTH_SHORT).show());
            });
        }

        // ── Pull-to-refresh (v51) ────────────────────────────────────────
        // Status/seen listeners are already realtime (addValueEventListener),
        // so there's nothing "stale" to re-fetch there. blocks/contacts are
        // one-time reads though (addListenerForSingleValueEvent), so a manual
        // refresh re-runs that chain — matches what pull-to-refresh should do
        // (re-sync) without duplicating realtime listeners.
        swipeRefresh = v.findViewById(R.id.swipe_status_refresh);
        if (swipeRefresh != null) {
            swipeRefresh.setOnRefreshListener(() -> {
                loadStatuses();
                swipeRefresh.postDelayed(() -> {
                    if (swipeRefresh != null) swipeRefresh.setRefreshing(false);
                }, 1000);
            });
        }

        RecyclerView rv = v.findViewById(R.id.rv_status);
        rv.setLayoutManager(new LinearLayoutManager(getContext()));
        com.callx.app.utils.RecyclerViewFrictionTuner.applyReducedFriction(rv);
        rv.setItemAnimator(null);
        rv.setHasFixedSize(true);          // v1199: rv is match_parent, so item changes never need a self-measure pass
        rv.setItemViewCacheSize(4);        // v1199: same as Calls tab — short back-scrolls rebind nothing

        // v731: a recreated fragment (ViewPager2 destroys it 2+ tabs away) starts from the last known tray, not from nothing
        restoredFromState = StatusTabState.restore(myUid(), statusMap, myStatuses, seenMap, blockedUids);

        // ── Status adapter ───────────────────────────────────────────────
        statusAdapter = new StatusListAdapter(
            myUid(), myStatuses,
            () -> {
                if (myStatuses.isEmpty())
                    startActivity(new Intent(requireContext(),
                        com.callx.app.compose.NewStatusActivity.class));
                else if (StatusListAdapter.liveOnly(myStatuses).size() > 1)   // v1510: 2+ live statuses -> manage screen
                    MyStatusActivity.open(requireContext(), myStatuses);
                else {
                    Intent i = new Intent(requireContext(),
                        com.callx.app.viewer.StatusViewerActivity.class);
                    i.putExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_OWNER_UID, myUid());
                    i.putExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_OWNER_NAME, "My Status");
                    com.callx.app.models.StatusItem mine = myStatuses.get(myStatuses.size() - 1);
                    if (mine != null && mine.ownerPhoto != null && !mine.ownerPhoto.isEmpty())
                        i.putExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_OWNER_PHOTO, mine.ownerPhoto);
                    startActivity(i);
                }
            },
            () -> startActivity(new Intent(requireContext(),
                com.callx.app.compose.NewStatusActivity.class)),
            (ownerUid, ownerName) -> {
                Intent i = new Intent(requireContext(),
                    com.callx.app.viewer.StatusViewerActivity.class);
                i.putExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_OWNER_UID, ownerUid);
                i.putExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_OWNER_NAME, ownerName);
                // Instagram-style: hand over the whole tray order so the
                // viewer auto-advances into the next contact once this
                // one's stories finish, instead of just closing.
                i.putStringArrayListExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_QUEUE_OWNER_UIDS, queueOwnerUids);
                i.putStringArrayListExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_QUEUE_OWNER_NAMES, queueOwnerNames);
                i.putStringArrayListExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_QUEUE_OWNER_PHOTOS, queueOwnerPhotos);
                int qp = queueOwnerUids.indexOf(ownerUid);
                if (qp >= 0 && qp < queueOwnerPhotos.size())
                    i.putExtra(com.callx.app.viewer.StatusViewerActivity.EXTRA_OWNER_PHOTO, queueOwnerPhotos.get(qp));
                startActivity(i);
            },
            (ownerUid, ownerName, isMuted) -> showContactContextMenu(ownerUid, ownerName, isMuted)
        );
        statusAdapter.setOnHiddenCardClickListener(this::openHiddenUpdates); // v236
        // Skeleton cards until the first status data lands (skipped when we already hold data).
        if (statusMap.isEmpty() && myStatuses.isEmpty()) statusAdapter.beginInitialLoad();
        else {
            int[] sc = StatusTabState.scroll();
            if (sc != null) statusAdapter.setPendingCarouselScroll(sc[0], sc[1]);   // same carousel position as when the tab was left
        }
        // v50 FIX: Highlights strip removed from the Status tab. Highlights are
        // already surfaced on the profile screen (UserReelsActivity), so showing
        // them again here was redundant. We simply stop wiring the click listener
        // and stop feeding data into it below (loadHighlights() call removed in
        // onStart()) — statusAdapter.updateHighlights() is never invoked, so
        // StatusListAdapter's ITEM_HIGHLIGHTS section (which only renders when
        // its highlights list is non-empty) never appears. The underlying
        // highlight system/adapter code is left intact and untouched.

        // ── Channel section adapter ──────────────────────────────────────
        channelAdapter = new ChannelSectionAdapter();
        wireChannelAdapterCallbacks();

        // ── Observe ChannelViewModel LiveData (WhatsApp-level pattern) ───
        channelViewModel.followedChannels.observe(getViewLifecycleOwner(),
            followed -> channelAdapter.setFollowedChannels(followed));
        channelViewModel.suggestedChannels.observe(getViewLifecycleOwner(),
            suggested -> channelAdapter.setSuggestedChannels(suggested));
        channelViewModel.toastMessage.observe(getViewLifecycleOwner(), msg -> {
            if (msg != null && !msg.isEmpty() && getContext() != null)
                Toast.makeText(getContext(), msg, Toast.LENGTH_SHORT).show();
        });

        // ── ConcatAdapter ─────────────────────────────────────────────────
        ConcatAdapter concatAdapter = new ConcatAdapter(
            new ConcatAdapter.Config.Builder().setIsolateViewTypes(true).build(),
            statusAdapter, channelAdapter);
        rv.setAdapter(concatAdapter);
        warmStatusRowPool(rv, concatAdapter);   // v1197: neon (and default) status/channel rows are created in idle time, not inside the first scroll

        // FABs
        final View fabCamera = v.findViewById(R.id.fab_camera_status);
        final View fabEdit   = v.findViewById(R.id.fab_edit_status);
        View.OnClickListener openComposer =
            x -> startActivity(new Intent(requireContext(),
                com.callx.app.compose.NewStatusActivity.class));
        if (fabCamera != null) fabCamera.setOnClickListener(openComposer);
        if (fabEdit   != null) fabEdit.setOnClickListener(openComposer);
        if (fabCamera != null && fabEdit != null) {
            rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override public void onScrolled(@NonNull RecyclerView r, int dx, int dy) {
                    if (dy > 4)  { setFabShown(fabCamera, false); setFabShown(fabEdit, false); }
                    if (dy < -4) { setFabShown(fabCamera, true);  setFabShown(fabEdit, true); }
                }
            });
        }

        // FIX (velocity-based avatar prefetch): brings the same
        // AvatarPrefetcher (reels) / ChatAvatarBinder (chat) scroll-speed-
        // aware prefetch to the Status contact list — was previously the
        // one list screen with NO prefetch at all (every avatar bind waited
        // for onBindViewHolder). Fast fling skips prefetch entirely; slow,
        // deliberate scroll warms several rows ahead via
        // StatusAvatarBinder.prefetch() (disk-bytes-only, decode deferred to
        // a real bind — see that method's doc).
        final android.content.Context prefetchCtx = requireContext().getApplicationContext();   // v1200: resolved once, not per scroll event
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            private long lastTimeMs = 0L;

            @Override public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                // v1200: velocity first — a fast fling (prefetch depth 0) returns before any layout-manager query.
                long now = android.os.SystemClock.elapsedRealtime();
                long dt = lastTimeMs == 0L ? 0L : (now - lastTimeMs);
                float velocity = (dt > 0) ? Math.abs(dy) / (float) dt : 0f;
                lastTimeMs = now;
                if (velocity >= 3.5f) return;   // = StatusAvatarBinder.FAST_FLING_THRESHOLD (DEPTH_FAST = 0)

                LinearLayoutManager lm = (LinearLayoutManager) recyclerView.getLayoutManager();
                if (lm == null || statusAdapter == null) return;
                int lastVisible = lm.findLastVisibleItemPosition();
                if (lastVisible < 0) return;

                com.callx.app.cache.StatusAvatarBinder.prefetch(prefetchCtx,
                        statusAdapter.contactAvatarSource(), lastVisible + 1, velocity);
            }
        });

        View btnArchive = v.findViewById(R.id.btn_status_archive);
        if (btnArchive != null)
            btnArchive.setOnClickListener(x ->
                startActivity(new Intent(requireContext(),
                    com.callx.app.archive.StatusArchiveActivity.class)));

        View btnScheduled = v.findViewById(R.id.btn_status_scheduled);
        if (btnScheduled != null)
            btnScheduled.setOnClickListener(x ->
                startActivity(new Intent(requireContext(),
                    com.callx.app.compose.StatusScheduledActivity.class)));

        View btnTemplates = v.findViewById(R.id.btn_status_templates);
        if (btnTemplates != null)
            btnTemplates.setOnClickListener(x ->
                startActivity(new Intent(requireContext(),
                    com.callx.app.compose.TemplateBrowserActivity.class)));

        // Ripples were ?attr/selectableItemBackgroundBorderless in XML (resolved + inflated per open): shared state now.
        {
            final android.content.Context rc = v.getContext();
            for (int id : new int[]{R.id.btn_status_search_open, R.id.btn_status_privacy, R.id.btn_status_archive,
                                    R.id.btn_status_scheduled, R.id.btn_status_templates}) {
                final View b = v.findViewById(id);
                if (b != null) b.setBackground(com.callx.app.ui.DefaultDrawables.borderless(rc));
            }
            for (int id : new int[]{R.id.fab_edit_status, R.id.fab_camera_status}) {
                final View b = v.findViewById(id);
                if (b != null) b.setForeground(com.callx.app.ui.DefaultDrawables.borderless(rc));
            }
        }

        return v;
    }

    /** v952: inflates the search field stub once and wires the EditText watcher + clear/close button. */
    private View inflateSearchField(ViewStub stub, View root, final View btnSearchOpen, final TextView titleView) {
        final View searchBox = stub.inflate();
        etSearch = root.findViewById(R.id.et_status_search);
        final View btnSearchClear = root.findViewById(R.id.btn_status_search_clear);
        if (btnSearchClear != null) btnSearchClear.setBackground(com.callx.app.ui.DefaultDrawables.borderless(root.getContext()));
        if (etSearch != null) {
            etSearch.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                    searchQuery = s.toString().trim().toLowerCase();
                    scheduleSearchRebuild();   // v1222: 120ms debounce, was a full map loop + sort + diff per keystroke
                }
                @Override public void afterTextChanged(Editable s) {}
            });
        }
        if (btnSearchClear != null)
            btnSearchClear.setOnClickListener(x -> {
                if (etSearch != null && etSearch.length() > 0) { etSearch.setText(""); return; } // 1st tap: clear text
                // 2nd tap (already empty): close the field, bring back title + icon
                searchBox.setVisibility(View.GONE);
                if (btnSearchOpen != null) btnSearchOpen.setVisibility(View.VISIBLE);
                if (titleView != null) titleView.setVisibility(View.VISIBLE);
                if (etSearch != null) {
                    etSearch.clearFocus();
                    android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                            requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(etSearch.getWindowToken(), 0);
                }
            });
        return searchBox;
    }

    private void registerDirtyPrefs() {
        try {
            for (String name : DIRTY_PREFS)
                viewCtx.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
                       .registerOnSharedPreferenceChangeListener(prefsDirtyListener);
        } catch (Throwable ignored) { rebuildDirty = true; }
    }

    private void unregisterDirtyPrefs() {
        if (viewCtx == null) return;
        try {
            for (String name : DIRTY_PREFS)
                viewCtx.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
                       .unregisterOnSharedPreferenceChangeListener(prefsDirtyListener);
        } catch (Throwable ignored) {}
    }

    /** v952: allocation-free check — has any held status expired / been deleted since the last rebuild? */
    private boolean anyStatusExpired() {
        final long now = com.callx.app.utils.ServerClock.now();
        for (List<StatusItem> l : statusMap.values())
            for (StatusItem it : l)
                if (it.effectiveExpiry() <= now || Boolean.TRUE.equals(it.deleted)) return true;
        for (StatusItem it : myStatuses)
            if (it.effectiveExpiry() <= now || Boolean.TRUE.equals(it.deleted)) return true;
        return false;
    }

    /**
     * v952: first frame of a re-created tab = the exact lists the adapter last held (StatusTabState), handed over as one
     * adapter.update() — no per-contact rebuild loop, sorts or prefs reads before first paint. A debounced catch-up rebuild
     * (expiry / mute / hide / seen changes while the tab was gone) follows; identical content is skipped by lastBuildSig.
     */
    private boolean applyBuiltSnapshot() {
        if (statusAdapter == null || !searchQuery.isEmpty()) return false;
        final List<StatusListAdapter.Entry>[] b = StatusTabState.builtLists(myUid());
        if (b == null) return false;
        lastHiddenEntries = b[3];
        queueOwnerUids.clear(); queueOwnerNames.clear(); queueOwnerPhotos.clear();
        for (StatusListAdapter.Entry en : b[0]) { queueOwnerUids.add(en.ownerUid); queueOwnerNames.add(en.ownerName); queueOwnerPhotos.add(en.ownerPhoto == null ? "" : en.ownerPhoto); }
        for (StatusListAdapter.Entry en : b[1]) { queueOwnerUids.add(en.ownerUid); queueOwnerNames.add(en.ownerName); queueOwnerPhotos.add(en.ownerPhoto == null ? "" : en.ownerPhoto); }
        hasBuilt = true; lastBuildSig = StatusTabState.builtSig();
        statusAdapter.setSearchEmptyQuery(null);
        statusAdapter.update(b[0], b[1], b[2], b[3].size());
        return true;
    }

    @Override public void onStart() {
        super.onStart();
        com.callx.app.utils.StatusPerf.begin("StatusTab#start");
        try { onStartImpl(); } finally { com.callx.app.utils.StatusPerf.end(); }
    }

    private void onStartImpl() {
        final long nowMs = android.os.SystemClock.elapsedRealtime();
        statusExpirySweepHandler.removeCallbacks(detachRunnable);   // coming back inside the grace period keeps the live listeners
        if (mediaPreloader == null && getContext() != null)
            mediaPreloader = sharedPreloader(requireContext());
        if (getContext() != null && nowMs - sLastHousekeepMs > HOUSEKEEP_EVERY_MS) {
            sLastHousekeepMs = nowMs;
            com.callx.app.cache.StatusMediaManifest.sweepAsync(requireContext());          // expired status videos leave the player cache
            com.callx.app.services.StatusMediaPrefetchWorker.schedule(requireContext());   // hourly Wi-Fi background pre-download
        }

        // Channels: trigger Firebase → Room sync via ViewModel (throttled, not on every tab open)
        if (nowMs - lastChannelRefreshMs > FRESH_MS) {
            lastChannelRefreshMs = nowMs;
            channelViewModel.refresh();
        }
        if (isAuthenticated()) com.callx.app.utils.StatusFeedHub.refreshViewerFeed();

        // Status: legacy listeners (will move to StatusViewModel in next sprint)
        if (restoredFromState) {   // v731: first frame = last known cards (v952: straight from the saved built lists when we have them)
            restoredFromState = false;
            if (applyBuiltSnapshot()) { rebuildDirty = false; rebuildStatusAdapter(); }   // debounced catch-up, after first paint
            else rebuildStatusAdapterNow();
        }
        final boolean listenersLive = !statusListeners.isEmpty() && seenListener != null;
        if (listenersLive) {
            // Realtime listeners never stopped (grace period) -> maps are current. v952: rebuild only if something can have changed.
            if (rebuildDirty || !hasBuilt || System.currentTimeMillis() >= nextLabelChangeMs || anyStatusExpired())
                rebuildStatusAdapter();
        } else {
            // Only seed from cache/Room when there is nothing in memory yet.
            if (statusMap.isEmpty() && myStatuses.isEmpty()) {
                seedFromStatusCache();
                loadFromRoom();
            }
            lastLoadAtMs = nowMs;
            loadStatuses();
        }
        // v50 FIX: loadHighlights() intentionally not called — Highlights strip
        // removed from Status tab (see note in onCreateView above).

        com.callx.app.cache.StatusCacheManager.getInstance(requireContext())
            .addObserver(statusCacheObserver);

        // BUG FIX: start the expiry sweep the moment the tab becomes visible —
        // see field doc above. Cheap no-op pass if statusMap/myStatuses are
        // still empty (loadFromRoom/loadStatuses are async); it self-corrects
        // on its next reschedule once real data with real expiresAt values
        // lands via rebuildStatusAdapter()'s normal callers.
        statusExpirySweepHandler.post(statusExpirySweepRunnable);
    }

    @Override public void onStop() {
        if (statusAdapter != null && isAuthenticated())
            StatusTabState.save(myUid(), statusMap, myStatuses, seenMap, blockedUids, statusAdapter.captureCarouselScroll());
        if (statusAdapter != null && isAuthenticated()) {
            if (hasBuilt && searchQuery.isEmpty() && lbUnseen != null && (!statusMap.isEmpty() || !myStatuses.isEmpty()))
                StatusTabState.saveBuilt(lbUnseen, lbSeen, lbMuted, lbHidden, lastBuildSig);
            else if (!searchQuery.isEmpty()) StatusTabState.saveBuilt(null, null, null, null, 0L);   // filtered lists must never seed a fresh tab
        }
        // Keep realtime listeners for a short grace period (quick tab switches reuse them); onDestroy detaches for good.
        statusExpirySweepHandler.removeCallbacks(detachRunnable);
        statusExpirySweepHandler.postDelayed(detachRunnable, DETACH_GRACE_MS);
        statusExpirySweepHandler.removeCallbacks(statusExpirySweepRunnable);
        rebuildHandler.removeCallbacks(rebuildRunnable);
        if (getContext() != null)
            com.callx.app.cache.StatusCacheManager
                .getInstance(getContext()).removeObserver(statusCacheObserver);
        // mediaPreloader is the app-wide singleton: never shut down here (would reset its dedupe state every tab close).
        super.onStop();
    }

    @Override public void onDestroyView() {
        unregisterDirtyPrefs();
        final android.content.Context c = viewCtx;
        viewCtx = null;
        super.onDestroyView();
        // v952: this view's cards are gone — restock the pool so the NEXT re-creation of the tab finds them ready.
        if (c != null && !(c instanceof android.app.Activity && ((android.app.Activity) c).isFinishing()))
            StatusCardViewPool.warm(c, 7);
    }

    @Override public void onDestroy() {
        statusExpirySweepHandler.removeCallbacks(detachRunnable);
        if (isAuthenticated()) removeListeners();
        mediaPreloader = null;
        super.onDestroy();
    }

    // ── Channel adapter callbacks ─────────────────────────────────────────
    private void wireChannelAdapterCallbacks() {
        channelAdapter.onExploreClick = () -> {
            if (getContext() != null)
                startActivity(new Intent(requireContext(), ExploreChannelsActivity.class));
        };
        channelAdapter.onExploreMoreClick = channelAdapter.onExploreClick;
        channelAdapter.onChannelClick = ch -> {
            if (getContext() != null) {
                Intent i = new Intent(requireContext(), ChannelViewerActivity.class);
                i.putExtra(ChannelViewerActivity.EXTRA_CHANNEL_ID,       ch.id);
                i.putExtra(ChannelViewerActivity.EXTRA_CHANNEL_NAME,     ch.name);
                i.putExtra(ChannelViewerActivity.EXTRA_CHANNEL_ICON,     ch.iconUrl);
                i.putExtra(ChannelViewerActivity.EXTRA_CHANNEL_VERIFIED, ch.verified);
                i.putExtra(ChannelViewerActivity.EXTRA_CHANNEL_FOLLOWERS, ch.followers);
                startActivity(i);
            }
        };
        channelAdapter.onFollowClick    = ch -> channelViewModel.followChannel(ch);
        channelAdapter.onUnfollowClick  = ch -> channelViewModel.unfollowChannel(ch);
        channelAdapter.onDismissSuggested = ch -> {};
        channelAdapter.onCreateChannelClick = () -> {
            if (getContext() != null)
                new CreateChannelInfoSheet()
                    .show(getParentFragmentManager(), CreateChannelInfoSheet.TAG);
        };

        // ── Mute / Unmute / Notification Settings (long-press menu callbacks) ─
        channelAdapter.onMuteClick = ch -> {
            if (getContext() == null) return;
            String[] options = {"For 8 hours", "For 1 week", "Always"};
            AlertDialogStyler.showRounded(new androidx.appcompat.app.AlertDialog.Builder(requireContext())
                .setTitle("Mute " + (ch.name != null ? ch.name : "channel") + " notifications")
                .setItems(options, (d, which) -> {
                    long until;
                    if      (which == 0) until = System.currentTimeMillis() + 8L  * 3_600_000L;
                    else if (which == 1) until = System.currentTimeMillis() + 7L * 24L * 3_600_000L;
                    else                 until = 0L; // permanent
                    channelViewModel.muteChannel(ch, until);
                })
                .create());
        };

        channelAdapter.onUnmuteClick = ch -> {
            if (ch != null) channelViewModel.unmuteChannel(ch);
        };

        channelAdapter.onNotifSettingsClick = ch -> {
            if (getContext() != null && ch != null) {
                Intent i = new Intent(requireContext(),
                    com.callx.app.channel.ChannelNotificationSettingsActivity.class);
                i.putExtra(com.callx.app.channel.ChannelNotificationSettingsActivity.EXTRA_CHANNEL_ID,   ch.id);
                i.putExtra(com.callx.app.channel.ChannelNotificationSettingsActivity.EXTRA_CHANNEL_NAME, ch.name);
                startActivity(i);
            }
        };
    }

    // ── Status legacy section (unchanged — Firebase listeners) ────────────
    private final com.callx.app.cache.StatusCacheManager.StatusDataObserver statusCacheObserver =
        () -> { if (getActivity() != null) getActivity().runOnUiThread(this::seedFromStatusCache); };

    private void seedFromStatusCache() {
        if (!isAuthenticated() || getContext() == null) return;
        com.callx.app.cache.StatusCacheManager scm =
            com.callx.app.cache.StatusCacheManager.getInstance(getContext());
        rebuildDirty = true;   // v952: seenMap / statusMap may change below even when no rebuild is triggered
        // v731: seen state from the shared cache too (was: only from the Firebase statusSeen listener, so the first paint
        // treated every contact as unseen and then re-sorted the carousel when the listener answered).
        for (Map.Entry<String, Set<String>> se : scm.getSeenMap().entrySet())
            if (se.getKey() != null && se.getValue() != null && !seenMap.containsKey(se.getKey())) seenMap.put(se.getKey(), new HashSet<>(se.getValue()));
        Map<String, List<StatusItem>> cached = scm.getAllStatuses();
        if (cached.isEmpty()) return;
        for (Map.Entry<String, List<StatusItem>> e : cached.entrySet()) {
            String uid = e.getKey();
            List<StatusItem> items2 = e.getValue();
            if (myUid().equals(uid)) { if (myStatuses.isEmpty()) myStatuses.addAll(items2); }
            else if (!statusMap.containsKey(uid)) {
                List<StatusItem> visible = new ArrayList<>(items2);
                visible.removeIf(s -> !s.isVisibleTo(myUid()));
                if (!visible.isEmpty()) statusMap.put(uid, visible);
            }
        }
        rebuildStatusAdapterNow();
    }

    private void loadFromRoom() {
        if (getContext() == null || !isAuthenticated()) return;
        com.callx.app.db.AppDatabase db = com.callx.app.db.AppDatabase.getInstance(getContext());
        STATUS_IO.execute(() -> {
            long now = com.callx.app.utils.ServerClock.now();
            List<com.callx.app.db.entity.StatusEntity> cached =
                db.statusDao().getActiveStatuses(now);
            db.statusDao().pruneExpired(now);
            if (cached == null || cached.isEmpty()) return;
            Map<String, List<StatusItem>> roomMap = new LinkedHashMap<>();
            List<StatusItem> roomMine = new ArrayList<>();
            for (com.callx.app.db.entity.StatusEntity e : cached) {
                if (e == null || e.ownerUid == null || e.ownerUid.isEmpty()) continue; // v558: orphan Room row (null owner) crashed the rebuild
                StatusItem item = entityToItem(e);
                if (!item.isLive(now)) continue; // never seed an expired row into the carousel
                if (myUid().equals(e.ownerUid)) roomMine.add(item);
                else roomMap.computeIfAbsent(e.ownerUid, k -> new ArrayList<>()).add(item);
            }
            if (getActivity() != null) {
                getActivity().runOnUiThread(() -> {
                    // v554: Firebase now lands per contact, so seed per uid — only uids whose
                    // live snapshot hasn't arrived yet (never overwrite fresher data).
                    boolean changed = false;
                    for (Map.Entry<String, List<StatusItem>> re : roomMap.entrySet()) {
                        String u = re.getKey();
                        if (firstValueDelivered.contains(u) || blockedUids.contains(u) || statusMap.containsKey(u)) continue;
                        statusMap.put(u, re.getValue()); changed = true;
                    }
                    if (!roomMine.isEmpty() && myStatuses.isEmpty() && !firstValueDelivered.contains(myUid())) {
                        myStatuses.addAll(roomMine); changed = true;
                    }
                    if (changed) rebuildStatusAdapterNow();
                });
            }
        });
    }

    private void loadStatuses() {
        if (!isAuthenticated()) return;
        FirebaseUtils.getBlocksRef(myUid()).addListenerForSingleValueEvent(
            new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    blockedUids.clear();
                    for (DataSnapshot ds : snap.getChildren())
                        if (ds.getKey() != null) blockedUids.add(ds.getKey());
                    loadStatusContacts();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) { loadStatusContacts(); }
            });
    }

    private void loadStatusContacts() {
        FirebaseUtils.getContactsRef(myUid()).addListenerForSingleValueEvent(
            new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    statusContactUids.clear();
                    for (DataSnapshot c : snap.getChildren())
                        if (c.getKey() != null) statusContactUids.add(c.getKey());
                    ensureFeedListener();
                    checkWhoBlockedMe();
                    applyWatchedSet();
                    attachSeenListener();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {
                    attachStatusListener(Collections.singleton(myUid()));
                }
            });
    }

    /**
     * v554: one listener per watched uid on status/{uid} (Firebase multiplexes them on a single
     * connection) instead of one on the whole "status" root. Only the contact whose data changed is
     * downloaded and re-parsed; non-contacts' statuses are never fetched. Parse runs on STATUS_IO,
     * only the final per-uid result is applied on the main thread.
     */
    private void attachStatusListener(Set<String> watchedUids) {
        detachStatusListeners();
        final int gen = statusListenerGen; // detach bumped it
        final String me = myUid();
        // Drop cached/room-seeded uids that are no longer watched (unfollowed / blocked).
        for (Iterator<String> it = statusMap.keySet().iterator(); it.hasNext(); ) {
            String u = it.next();
            if (!watchedUids.contains(u) || blockedUids.contains(u)) it.remove();
        }
        firstValueDelivered.clear();
        pendingFirst.clear();
        wantedUids = watchedUids;
        for (String uid : watchedUids) {
            if (uid == null || uid.isEmpty()) continue;
            if (!uid.equals(me) && blockedUids.contains(uid)) continue;
            pendingFirst.add(uid);
        }
        attachInOrder(gen, new ArrayList<>(pendingFirst));
    }

    private static final int ATTACH_BATCH = 20;
    private static final long ATTACH_STEP_MS = 250L;   // longer than the rebuild debounce, so cards keep painting
    private Set<String> wantedUids = Collections.emptySet();
    private final Set<String> queuedUids = new LinkedHashSet<>();

    /** Me and contacts the feed says have a live status attach now; everyone else follows in small batches. */
    private void attachInOrder(final int gen, List<String> uids) {
        final String me = myUid();
        final Set<String> live = StatusFeedHub.owners().keySet();
        final boolean idle = queuedUids.isEmpty();
        for (String u : uids) {
            if (u.equals(me) || live.contains(u)) { queuedUids.remove(u); attachOneStatusListener(gen, u); }
            else queuedUids.add(u);
        }
        if (idle && !queuedUids.isEmpty()) postNextBatch(gen);
    }

    private void postNextBatch(final int gen) {
        rebuildHandler.postDelayed(() -> {
            if (gen != statusListenerGen) return;
            int n = 0;
            for (Iterator<String> it = queuedUids.iterator(); it.hasNext() && n < ATTACH_BATCH; ) {
                String u = it.next();
                it.remove();
                if (!wantedUids.contains(u) || statusListeners.containsKey(u)) continue;
                attachOneStatusListener(gen, u);
                n++;
            }
            if (!queuedUids.isEmpty()) postNextBatch(gen);
        }, ATTACH_STEP_MS);
    }

    /** One status/{uid} listener: parse on STATUS_IO, apply the per-uid result on the main thread. */
    private void attachOneStatusListener(final int gen, final String uid) {
        ValueEventListener l = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                STATUS_IO.execute(() -> {
                    if (gen != statusListenerGen) return;
                    final List<StatusItem> items2 = parseUserStatuses(snap);
                    final String me = myUid();
                    if (me != null && !uid.equals(me)) items2.removeIf(s -> !s.isVisibleTo(me));
                    rebuildHandler.post(() -> applyUserStatuses(gen, uid, items2));
                });
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {
                rebuildHandler.post(() -> applyUserStatuses(gen, uid, Collections.emptyList()));
            }
        };
        statusListeners.put(uid, l);
        FirebaseUtils.getStatusRef().child(uid).addValueEventListener(l);
    }

    private void ensureFeedListener() {
        if (statusFeedListener != null) return;
        statusFeedListener = (feedState, feedOwners) -> {
            if (getContext() == null) return;
            applyWatchedSet();
            rebuildStatusAdapter(); // paint feed summaries before status/{uid} answers
        };
        StatusFeedHub.attach(myUid(), statusFeedListener);
    }

    /**
     * v757: me + (feed owners | all contacts when the feed is unavailable). While the feed is still
     * PENDING only my own listener is added (no pruning), so cached cards never flicker out.
     */
    private void applyWatchedSet() {
        final String me = myUid();
        if (me == null || getContext() == null) return;
        final StatusFeedHub.State st = StatusFeedHub.state();
        final Set<String> watched = new HashSet<>();
        watched.add(me);
        // Every contact of mine, whether or not the server feed lists them: gating on the feed made cards
        // vanish on refresh / tab return. The feed is now only used for the early preview.
        for (String u : statusContactUids)
            if (!blockedMeUids.contains(u)) watched.add(u);
        if (statusListeners.isEmpty() && st != StatusFeedHub.State.PENDING) {
            attachStatusListener(watched); // first resolved attach = the original full path
            return;
        }
        syncWatchedIncremental(watched, st != StatusFeedHub.State.PENDING);
    }

    /**
     * statusMap plus lightweight stand-ins built from the feed for contacts whose status/{uid}
     * has not answered yet. Used only for drawing: never stored in statusMap, Room or tab state.
     */
    private Map<String, List<StatusItem>> withFeedPreview(long now) {
        if (StatusFeedHub.state() != StatusFeedHub.State.READY) return statusMap;
        Map<String, List<StatusItem>> out = new LinkedHashMap<>(statusMap);
        for (StatusFeedHub.Entry f : StatusFeedHub.owners().values()) {
            String u = f.ownerUid;
            if (out.containsKey(u) || firstValueDelivered.contains(u) || blockedUids.contains(u)
                    || !statusContactUids.contains(u) || blockedMeUids.contains(u) || f.exp <= now || f.ids.isEmpty()) continue;
            List<StatusItem> list = new ArrayList<>();
            for (String id : f.ids) {
                StatusItem s = new StatusItem();
                s.id = id; s.ownerUid = u; s.timestamp = f.ts; s.expiresAt = f.exp;
                s.type = f.type; s.thumbnailUrl = f.thumb; s.mediaUrl = f.media; s.text = f.text;
                if (id.equals(f.id)) list.add(s); else list.add(0, s); // newest last
            }
            out.put(u, list);
        }
        return out;
    }

    /** Contacts who blocked me (needs the blocks/{owner}/{me} read rule). Kept across refreshes. */
    private final Set<String> blockedMeUids = new HashSet<>();

    private static final long BLOCK_TTL_MS = 10 * 60_000L;
    private static final Map<String, Long> BLOCK_CHECKED = new HashMap<>();   // main thread only
    private static final Set<String> BLOCKED_PAIRS = new HashSet<>();

    private void checkWhoBlockedMe() {
        final String me = myUid();
        if (me == null) return;
        final long now = android.os.SystemClock.elapsedRealtime();
        for (final String u : new ArrayList<>(statusContactUids)) {
            if (StatusFeedHub.owners().containsKey(u)) { blockedMeUids.remove(u); continue; }
            final String key = me + "/" + u;
            final Long checkedAt = BLOCK_CHECKED.get(key);
            if (checkedAt != null && now - checkedAt < BLOCK_TTL_MS) {
                if (BLOCKED_PAIRS.contains(key)) blockedMeUids.add(u);
                continue;
            }
            FirebaseUtils.db().getReference("blocks").child(u).child(me)
                    .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    boolean blocked = Boolean.TRUE.equals(snap.getValue(Boolean.class));
                    BLOCK_CHECKED.put(key, android.os.SystemClock.elapsedRealtime());
                    if (blocked) BLOCKED_PAIRS.add(key); else BLOCKED_PAIRS.remove(key);
                    if (!(blocked ? blockedMeUids.add(u) : blockedMeUids.remove(u))) return;
                    if (blocked) statusMap.remove(u);
                    applyWatchedSet();
                    rebuildStatusAdapter();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {}
            });
        }
    }

    /** Adds listeners for newly watched uids and (when prune) drops the ones that left the set. */
    private void syncWatchedIncremental(Set<String> watched, boolean prune) {
        final int gen = statusListenerGen;
        final String me = myUid();
        boolean changed = false;
        wantedUids = watched;
        final List<String> toAttach = new ArrayList<>();
        if (prune) {
            pendingFirst.retainAll(watched);
            for (Iterator<Map.Entry<String, ValueEventListener>> it = statusListeners.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, ValueEventListener> e = it.next();
                if (watched.contains(e.getKey())) continue;
                FirebaseUtils.getStatusRef().child(e.getKey()).removeEventListener(e.getValue());
                it.remove();
                pendingFirst.remove(e.getKey());
                firstValueDelivered.remove(e.getKey());
                changed = true;
            }
            for (Iterator<String> it = statusMap.keySet().iterator(); it.hasNext(); ) {
                String u = it.next();
                if (!watched.contains(u) || blockedUids.contains(u)) { it.remove(); changed = true; }
            }
        }
        for (String uid : watched) {
            if (uid == null || uid.isEmpty() || statusListeners.containsKey(uid)) continue;
            if (!uid.equals(me) && blockedUids.contains(uid)) continue;
            pendingFirst.add(uid);
            toAttach.add(uid);
        }
        attachInOrder(gen, toAttach);
        if (changed) rebuildStatusAdapter();
    }

    /** Background thread: DataSnapshot -> filtered, time-sorted items of one user. */
    private static List<StatusItem> parseUserStatuses(DataSnapshot userSnap) {
        long now = com.callx.app.utils.ServerClock.now();
        List<StatusItem> items2 = new ArrayList<>();
        for (DataSnapshot stSnap : userSnap.getChildren()) {
            StatusItem item;
            try { item = stSnap.getValue(StatusItem.class); }
            catch (Exception parseErr) { continue; }
            if (item == null || (item.deleted != null && item.deleted)) continue;
            if (!item.isLive(now)) continue;
            items2.add(item);
        }
        items2.sort((a, b) -> Long.compare(
            a.timestamp == null ? 0 : a.timestamp,
            b.timestamp == null ? 0 : b.timestamp));
        return items2;
    }

    /** Main thread: merge one user's parsed result into the maps, then debounced rebuild (+ Room save once all first values are in). */
    private void applyUserStatuses(int gen, String uid, List<StatusItem> items2) {
        if (gen != statusListenerGen || getContext() == null) return;
        firstValueDelivered.add(uid);
        pendingFirst.remove(uid);
        if (uid.equals(myUid())) {
            myStatuses.clear();
            myStatuses.addAll(items2);
        } else if (items2.isEmpty() || blockedUids.contains(uid)) {
            statusMap.remove(uid);
        } else {
            statusMap.put(uid, items2);
        }
        rebuildStatusAdapter();
        // Room cleanup deletes rows missing from the maps — only safe once every uid reported once.
        if (pendingFirst.isEmpty()) scheduleSaveToRoom();
    }

    private void detachStatusListeners() {
        statusListenerGen++;
        queuedUids.clear();
        for (Map.Entry<String, ValueEventListener> e : statusListeners.entrySet())
            FirebaseUtils.getStatusRef().child(e.getKey()).removeEventListener(e.getValue());
        statusListeners.clear();
    }

    private void attachSeenListener() {
        if (seenListener != null) {   // pull-to-refresh re-runs this: never leave the previous listener attached
            FirebaseUtils.db().getReference("statusSeen").child(myUid()).removeEventListener(seenListener);
            seenListener = null;
        }
        seenListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                seenMap.clear();
                for (DataSnapshot ownerSnap : snap.getChildren()) {
                    String ownerUid = ownerSnap.getKey();
                    if (ownerUid == null) continue;
                    Set<String> seenIds = new HashSet<>();
                    for (DataSnapshot idSnap : ownerSnap.getChildren())
                        if (idSnap.getKey() != null) seenIds.add(idSnap.getKey());
                    seenMap.put(ownerUid, seenIds);
                }
                rebuildStatusAdapter();
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        FirebaseUtils.db().getReference("statusSeen").child(myUid())
            .addValueEventListener(seenListener);
    }

    private void loadHighlights() {
        // v49 FIX: this used to read a "title" field straight off
        // statusHighlights/{uid}/{albumId} — but albums only ever hold
        // {statusId: item} children there, so "title" was always null and
        // this strip silently stayed empty. Album name/cover/ring color live
        // in statusHighlightMeta/{uid}/{albumId} (name, coverUrl, ringColor,
        // ringMode) — read that instead, using statusHighlights only to know
        // which album IDs exist and to fall back to the first item's name/thumb
        // when no meta doc was written yet.
        highlightsListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot albumsSnap) {
                List<String> albumIds = new ArrayList<>();
                Map<String, String> fallbackName = new HashMap<>();
                Map<String, String> fallbackCover = new HashMap<>();
                for (DataSnapshot albumSnap : albumsSnap.getChildren()) {
                    String albumId = albumSnap.getKey();
                    if (albumId == null || albumSnap.getChildrenCount() == 0) continue;
                    albumIds.add(albumId);
                    DataSnapshot firstItem = albumSnap.getChildren().iterator().hasNext()
                            ? albumSnap.getChildren().iterator().next() : null;
                    if (firstItem != null) {
                        String n = firstItem.child("highlightAlbumName").getValue(String.class);
                        String tu = firstItem.child("thumbnailUrl").getValue(String.class);
                        String mu = firstItem.child("mediaUrl").getValue(String.class);
                        if (n != null) fallbackName.put(albumId, n);
                        fallbackCover.put(albumId, (tu != null && !tu.isEmpty()) ? tu : mu);
                    }
                }
                if (albumIds.isEmpty()) {
                    if (getActivity() != null)
                        getActivity().runOnUiThread(() -> statusAdapter.updateHighlights(new ArrayList<>()));
                    return;
                }
                FirebaseUtils.db().getReference("statusHighlightMeta").child(myUid())
                    .addListenerForSingleValueEvent(new ValueEventListener() {
                        @Override public void onDataChange(@NonNull DataSnapshot metaSnap) {
                            List<StatusListAdapter.HighlightAlbum> albums = new ArrayList<>();
                            for (String albumId : albumIds) {
                                DataSnapshot meta = metaSnap.child(albumId);
                                String name = meta.child("name").getValue(String.class);
                                if (name == null || name.isEmpty()) name = fallbackName.get(albumId);
                                if (name == null || name.isEmpty()) name = albumId;
                                String coverUrl = meta.child("coverUrl").getValue(String.class);
                                if (coverUrl == null || coverUrl.isEmpty()) coverUrl = fallbackCover.get(albumId);
                                String ringColor = meta.child("ringColor").getValue(String.class);
                                String ringMode  = meta.child("ringMode").getValue(String.class);
                                albums.add(new StatusListAdapter.HighlightAlbum(
                                        albumId, name, coverUrl, ringColor, ringMode));
                            }
                            if (getActivity() != null)
                                getActivity().runOnUiThread(() -> statusAdapter.updateHighlights(albums));
                        }
                        @Override public void onCancelled(@NonNull DatabaseError e) {}
                    });
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        FirebaseUtils.getStatusHighlightsRef(myUid()).addValueEventListener(highlightsListener);
    }

    private void removeListeners() {
        if (statusFeedListener != null) {
            StatusFeedHub.detach(statusFeedListener);
            statusFeedListener = null;
        }
        detachStatusListeners();
        if (seenListener != null) {
            FirebaseUtils.db().getReference("statusSeen").child(myUid())
                .removeEventListener(seenListener);
            seenListener = null;
        }
        if (highlightsListener != null) {
            FirebaseUtils.getStatusHighlightsRef(myUid()).removeEventListener(highlightsListener);
            highlightsListener = null;
        }
    }

    /**
     * BUG FIX (WhatsApp-level status expiry): removes any status whose own
     * expiresAt has passed from statusMap/myStatuses right now, rebuilds the
     * carousel only if something actually changed, then reschedules itself
     * to fire exactly when the NEXT entry is due to expire — capped to a
     * sane [5s, 60s] window so it neither busy-polls nor sleeps for hours.
     * See the field doc on statusExpirySweepHandler for why this is needed
     * at all (attachStatusListener's filter only re-runs on a real Firebase
     * write, never merely because time passed).
     */
    private void sweepExpiredStatuses() {
        statusExpirySweepHandler.removeCallbacks(statusExpirySweepRunnable);
        if (getContext() == null) return;
        long now = com.callx.app.utils.ServerClock.now();
        boolean changed = false;
        long nextExpiryDelta = Long.MAX_VALUE;

        for (Iterator<Map.Entry<String, List<StatusItem>>> it = statusMap.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, List<StatusItem>> e = it.next();
            List<StatusItem> items2 = e.getValue();
            for (Iterator<StatusItem> ii = items2.iterator(); ii.hasNext(); ) {
                StatusItem item = ii.next();
                long delta = item.effectiveExpiry() - now;
                if (delta <= 0 || Boolean.TRUE.equals(item.deleted)) { ii.remove(); changed = true; }
                else if (delta < nextExpiryDelta) nextExpiryDelta = delta;
            }
            if (items2.isEmpty()) it.remove();
        }
        for (Iterator<StatusItem> ii = myStatuses.iterator(); ii.hasNext(); ) {
            StatusItem item = ii.next();
            long delta = item.effectiveExpiry() - now;
            if (delta <= 0 || Boolean.TRUE.equals(item.deleted)) { ii.remove(); changed = true; }
            else if (delta < nextExpiryDelta) nextExpiryDelta = delta;
        }

        // v555: rebuild for time labels only when a visible label actually changes (minute / hour boundary).
        boolean hasData = !statusMap.isEmpty() || !myStatuses.isEmpty();
        if (changed || (hasData && now >= nextLabelChangeMs)) {
            lastTimeLabelRefreshMs = now;
            rebuildStatusAdapter();
        }
        final long labelDelta = nextLabelChangeMs == Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0L, nextLabelChangeMs - now);
        final long soonest = Math.min(nextExpiryDelta, labelDelta);

        long nextRun = soonest == Long.MAX_VALUE
                ? 60_000L
                : Math.max(5_000L, Math.min(60_000L, soonest + 1_000L));
        statusExpirySweepHandler.postDelayed(statusExpirySweepRunnable, nextRun);
    }

    // Perf: Firebase/Room/seen/sweep callbacks arrive in bursts and each used to run the full
    // map loop + sort + diff on the main thread. Coalesce them into one rebuild per ~80ms.
    private static final long REBUILD_DEBOUNCE_MS = 150L;   // v731: 80 -> 150 ms, fewer intermediate rebuilds while per-contact snapshots land
    private final android.os.Handler rebuildHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable rebuildRunnable = this::rebuildStatusAdapterNow;

    /** Debounced rebuild — for data callbacks (Firebase, seen map, expiry sweep). */
    private void rebuildStatusAdapter() {
        rebuildDirty = true;
        rebuildHandler.removeCallbacks(rebuildRunnable);
        rebuildHandler.postDelayed(rebuildRunnable, REBUILD_DEBOUNCE_MS);
    }

    private static final long SEARCH_REBUILD_DEBOUNCE_MS = 120L;

    /** Search typing: coalesce keystrokes into one rebuild. */
    private void scheduleSearchRebuild() {
        rebuildDirty = true;
        rebuildHandler.removeCallbacks(rebuildRunnable);
        rebuildHandler.postDelayed(rebuildRunnable, SEARCH_REBUILD_DEBOUNCE_MS);
    }

    /** Immediate rebuild — first paint (cache/Room seed), search typing and direct user actions (hide/mute/close-friend). */
    private void rebuildStatusAdapterNow() {
        rebuildDirty = true;
        com.callx.app.utils.StatusPerf.begin("StatusTab#rebuild");
        try { rebuildStatusAdapterNowImpl(); } finally { com.callx.app.utils.StatusPerf.end(); }
    }

    private void rebuildStatusAdapterNowImpl() {
        rebuildDirty = false;
        rebuildHandler.removeCallbacks(rebuildRunnable);
        if (getContext() == null) return;
        Set<String> mutedSet  = StatusMuteManager.getMutedSet(getContext());
        Set<String> hiddenSet = StatusHideManager.getHiddenSet(getContext()); // v236
        // Perf: isCloseFriend() copies the whole prefs set per call (O(n^2) here) — read it ONCE per rebuild.
        final Set<String> closeFriendSet = StatusCloseFriendsManager.getLocalList(getContext());
        List<StatusListAdapter.Entry> unseen = new ArrayList<>();
        List<StatusListAdapter.Entry> seen   = new ArrayList<>();
        List<StatusListAdapter.Entry> muted  = new ArrayList<>();
        List<StatusListAdapter.Entry> hidden = new ArrayList<>(); // v236
        final long rebuildNow = com.callx.app.utils.ServerClock.now();
        final com.callx.app.cache.UserProfileCache profileCache = com.callx.app.cache.UserProfileCache.getInstance();
        final Map<String, List<StatusItem>> source = withFeedPreview(rebuildNow);
        profileCache.resolveBatch(source.keySet(), this::rebuildStatusAdapter); // no-op for cached uids; re-renders once new photos land
        for (Map.Entry<String, List<StatusItem>> e : source.entrySet()) {
            String uid = e.getKey();
            // WhatsApp rule: card, ring segments and counts are derived ONLY from live items.
            // No live item -> no card at all (never an empty-avatar placeholder).
            List<StatusItem> items2 = new ArrayList<>(e.getValue().size());
            for (StatusItem si : e.getValue()) if (StatusItem.isLive(si, rebuildNow)) items2.add(si);
            if (items2.isEmpty()) continue;
            StatusItem latest = items2.get(items2.size() - 1);
            if (!searchQuery.isEmpty()) {
                String name = latest.ownerName != null ? latest.ownerName.toLowerCase() : "";
                if (!name.contains(searchQuery)) continue;
            }
            Set<String> seenIds = seenMap.getOrDefault(uid, Collections.emptySet());
            int unseenCount = 0;
            // v731: same rule as StatusCacheManager.hasUnseen (ring) — an item covered by the local "seen at" mark is seen, so the
            // card is already in the right section before Firebase confirms (no later jump from unseen to seen).
            final long locallySeenAt = com.callx.app.utils.StorySeenState.getSeenAt(getContext(), uid);
            for (StatusItem item : items2) {
                if (seenIds.contains(item.id)) continue;
                if (locallySeenAt > 0 && item.timestamp != null && item.timestamp <= locallySeenAt) continue;
                unseenCount++;
            }
            String latestReaction = null;
            if (latest.reactions != null && !latest.reactions.isEmpty())
                latestReaction = latest.reactions.values().iterator().next();
            boolean isMutedContact  = mutedSet.contains(uid);
            boolean isHiddenContact = hiddenSet.contains(uid); // v236
            boolean isCF = closeFriendSet.contains(uid);
            // Prefer the contact's CURRENT profile photo/name over the copy stored in the status item.
            String freshPhoto = profileCache.getPhoto(uid);
            String freshName  = profileCache.getName(uid);
            StatusListAdapter.Entry entry = new StatusListAdapter.Entry(
                uid, freshName != null ? freshName : latest.ownerName,
                freshPhoto != null ? freshPhoto : latest.ownerPhoto,
                latest.timestamp, items2.size(), unseenCount,
                latest, isMutedContact, latestReaction, isCF);
            // v236: hidden takes priority — a hidden contact never shows in the
            // main carousel or the Muted section, only inside "Hidden updates".
            if (isHiddenContact)      hidden.add(entry);
            else if (isMutedContact)  muted.add(entry);
            else if (unseenCount > 0) unseen.add(entry);
            else                      seen.add(entry);
        }
        Comparator<StatusListAdapter.Entry> byTime = (a, b) -> Long.compare(
            b.latestTimestamp == null ? 0 : b.latestTimestamp,
            a.latestTimestamp == null ? 0 : a.latestTimestamp);
        unseen.sort(byTime); seen.sort(byTime); muted.sort(byTime); hidden.sort(byTime);
        lastHiddenEntries = hidden; // v236 — kept for the Hidden updates screen
        lbUnseen = unseen; lbSeen = seen; lbMuted = muted; lbHidden = hidden;   // v952: saved to StatusTabState in onStop
        // Instagram-style continuous playback: remember the same order the
        // tray is actually rendered in (unseen first, then seen — muted/
        // hidden are deliberately excluded, same as they're tucked away in
        // their own separate sections instead of the main carousel) so that
        // opening any one contact's status can auto-advance into the next
        // contact in the tray once the current one finishes, instead of
        // just closing.
        queueOwnerUids.clear();
        queueOwnerNames.clear();
        queueOwnerPhotos.clear();
        for (StatusListAdapter.Entry en : unseen) { queueOwnerUids.add(en.ownerUid); queueOwnerNames.add(en.ownerName); queueOwnerPhotos.add(en.ownerPhoto == null ? "" : en.ownerPhoto); }
        for (StatusListAdapter.Entry en : seen)   { queueOwnerUids.add(en.ownerUid); queueOwnerNames.add(en.ownerName); queueOwnerPhotos.add(en.ownerPhoto == null ? "" : en.ownerPhoto); }
        // Search matched nothing anywhere (carousel, Muted section, Hidden): show a "no results" line.
        nextLabelChangeMs = computeNextLabelChangeMs(System.currentTimeMillis());
        // v731: identical content (typical for the burst of per-contact / seen / profile callbacks right after a restore) -> do not touch
        // the adapter at all. nextLabelChangeMs changes exactly when a "5m ago" style label does, so labels still refresh.
        final String emptyQ = !searchQuery.isEmpty() && unseen.isEmpty() && seen.isEmpty()
                && muted.isEmpty() && hidden.isEmpty() ? searchQuery : null;
        long bsig = 7;
        bsig = bsig * 31 + buildSig(unseen); bsig = bsig * 31 + buildSig(seen);
        bsig = bsig * 31 + buildSig(muted);  bsig = bsig * 31 + buildSig(hidden);
        bsig = bsig * 31 + java.util.Objects.hashCode(emptyQ);
        bsig = bsig * 31 + nextLabelChangeMs;
        bsig = bsig * 31 + myStatuses.size();
        if (!myStatuses.isEmpty()) {
            StatusItem ml = myStatuses.get(myStatuses.size() - 1);
            bsig = bsig * 31 + java.util.Objects.hash(ml.id, ml.timestamp, ml.ownerPhoto, ml.thumbnailUrl, ml.mediaUrl);
        }
        if (!hasBuilt || bsig != lastBuildSig) {
            hasBuilt = true; lastBuildSig = bsig;
            statusAdapter.setSearchEmptyQuery(emptyQ);
            statusAdapter.update(unseen, seen, muted, hidden.size());
        }
        if (mediaPreloader != null) {
            // Perf: skip the preload loop on time-only rebuilds (the once-a-minute label refresh) —
            // only re-run when the unseen contacts / their latest status actually changed, or the preloader is new.
            long sig = 17;
            for (StatusListAdapter.Entry en : unseen) {
                List<StatusItem> it = statusMap.get(en.ownerUid);
                if (it == null || it.isEmpty()) continue;
                StatusItem lastItem = it.get(it.size() - 1);
                sig = sig * 31 + java.util.Objects.hashCode(en.ownerUid);
                sig = sig * 31 + it.size();
                sig = sig * 31 + (lastItem.id != null ? lastItem.id.hashCode() : 0);
            }
            if (sig != lastPreloadSig || preloadedBy != mediaPreloader) {
                lastPreloadSig = sig;
                preloadedBy = mediaPreloader;
                for (StatusListAdapter.Entry en : unseen) {
                    List<StatusItem> it = statusMap.get(en.ownerUid);
                    if (it != null) mediaPreloader.preloadContactStatuses(it);
                }
            }
        }
    }

    private static long buildSig(List<StatusListAdapter.Entry> l) {
        long h = 11 + l.size();
        for (StatusListAdapter.Entry e : l) {
            StatusItem li = e.latestItem;
            h = h * 31 + java.util.Objects.hash(e.ownerUid, e.ownerName, e.ownerPhoto, e.latestTimestamp, e.totalCount, e.unseenCount,
                    e.isMuted, e.latestReaction, e.isCloseFriend, e.avatarVersion,
                    li != null ? li.id : null, li != null ? li.thumbnailUrl : null, li != null ? li.mediaUrl : null);
        }
        return h;
    }

    /** Earliest wall-clock time a card's time label changes: minute labels tick each minute (<1h), then each hour. Mirrors CardItem.timeKey. */
    private long computeNextLabelChangeMs(long now) {
        long next = Long.MAX_VALUE;
        for (List<StatusItem> l : statusMap.values()) next = Math.min(next, nextLabelChangeOf(l, now));
        next = Math.min(next, nextLabelChangeOf(myStatuses, now));
        return next;
    }

    private static long nextLabelChangeOf(List<StatusItem> items2, long now) {
        if (items2 == null || items2.isEmpty()) return Long.MAX_VALUE;
        StatusItem latest = items2.get(items2.size() - 1);
        Long t = latest.timestamp;
        if (t == null || t <= 0) return Long.MAX_VALUE;
        long mins = Math.max(0L, (now - t) / 60_000L);
        return mins < 60 ? t + (mins + 1) * 60_000L : t + ((mins / 60L) + 1) * 3_600_000L;
    }

    // ── v236: Hide status feature ───────────────────────────────────────────
    private List<StatusListAdapter.Entry> lastHiddenEntries = new ArrayList<>();

    private void openHiddenUpdates() {
        if (getContext() == null || lastHiddenEntries.isEmpty()) return;
        ArrayList<String> uids = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        ArrayList<String> photos = new ArrayList<>();
        long[] timestamps = new long[lastHiddenEntries.size()];
        for (int i = 0; i < lastHiddenEntries.size(); i++) {
            StatusListAdapter.Entry en = lastHiddenEntries.get(i);
            uids.add(en.ownerUid);
            names.add(en.ownerName != null ? en.ownerName : "");
            photos.add(en.ownerPhoto != null ? en.ownerPhoto : "");
            timestamps[i] = en.latestTimestamp != null ? en.latestTimestamp : 0L;
        }
        Intent i = new Intent(requireContext(),
            com.callx.app.hidden.StatusHiddenUpdatesActivity.class);
        i.putStringArrayListExtra(com.callx.app.hidden.StatusHiddenUpdatesActivity.EXTRA_UIDS, uids);
        i.putStringArrayListExtra(com.callx.app.hidden.StatusHiddenUpdatesActivity.EXTRA_NAMES, names);
        i.putStringArrayListExtra(com.callx.app.hidden.StatusHiddenUpdatesActivity.EXTRA_PHOTOS, photos);
        i.putExtra(com.callx.app.hidden.StatusHiddenUpdatesActivity.EXTRA_TIMESTAMPS, timestamps);
        startActivity(i);
    }

    /** v236: confirm dialog shown from the long-press menu's "Hide" option — matches
     *  the WhatsApp-style "Hide X's statuses?" alert. On confirm, the contact drops out
     *  of the main list/Muted section immediately and only appears under "Hidden updates". */
    private void confirmHideContact(String ownerUid, String ownerName) {
        if (getContext() == null) return;
        String name = ownerName != null && !ownerName.isEmpty() ? ownerName : "this contact";
        AlertDialogStyler.showReusableConfirm(requireContext(), "hide_status_confirm",
            AlertDialogStyler.DialogSize.WIDE,
            "Hide " + name + "'s statuses?",
            "New statuses from " + name + " won't appear under recent updates anymore.",
            "Hide", () -> {
                StatusHideManager.hide(getContext(), ownerUid);
                rebuildStatusAdapterNow();
            },
            null, null,
            "Cancel");
    }

    private void showContactContextMenu(String ownerUid, String ownerName, boolean isMuted) {
        if (getContext() == null) return;
        boolean isCF  = StatusCloseFriendsManager.isCloseFriend(getContext(), ownerUid);
        String muteLabel = isMuted ? "Unmute " + ownerName : "Mute " + ownerName;
        String cfLabel   = isCF   ? "Remove from Close Friends" : "Add to Close Friends ⭐";
        String hideLabel = "Hide " + ownerName; // v236
        String[] options = {muteLabel, cfLabel, hideLabel, "Cancel"};
        AlertDialogStyler.showRounded(new androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setItems(options, (d, which) -> {
                if (which == 0) {
                    StatusMuteManager.toggle(getContext(), ownerUid);
                    Toast.makeText(getContext(),
                        StatusMuteManager.isMuted(getContext(), ownerUid)
                            ? ownerName + " muted" : ownerName + " unmuted",
                        Toast.LENGTH_SHORT).show();
                    rebuildStatusAdapterNow();
                } else if (which == 1) {
                    StatusCloseFriendsManager.toggle(getContext(), myUid(), ownerUid);
                    Toast.makeText(getContext(),
                        StatusCloseFriendsManager.isCloseFriend(getContext(), ownerUid)
                            ? ownerName + " added to Close Friends ⭐"
                            : ownerName + " removed from Close Friends",
                        Toast.LENGTH_SHORT).show();
                    rebuildStatusAdapterNow();
                } else if (which == 2) {
                    confirmHideContact(ownerUid, ownerName); // v236
                }
            }).create());
    }

    private static final long SAVE_ROOM_DEBOUNCE_MS = 600L;
    private final Runnable saveToRoomRunnable = this::saveToRoom;
    /** Per-contact snapshots arrive in bursts — coalesce into one Room write. */
    private void scheduleSaveToRoom() {
        rebuildHandler.removeCallbacks(saveToRoomRunnable);
        rebuildHandler.postDelayed(saveToRoomRunnable, SAVE_ROOM_DEBOUNCE_MS);
    }

    private void saveToRoom() {
        if (getContext() == null) return;
        // Main thread only copies references; entity conversion + DB I/O run on STATUS_IO.
        final List<StatusItem> items = new ArrayList<>(myStatuses);
        for (List<StatusItem> items2 : statusMap.values()) items.addAll(items2);
        final com.callx.app.db.AppDatabase db =
            com.callx.app.db.AppDatabase.getInstance(getContext());
        STATUS_IO.execute(() -> {
            List<com.callx.app.db.entity.StatusEntity> toSave = new ArrayList<>(items.size());
            for (StatusItem si : items) toSave.add(itemToEntity(si));
            // Drop rows Firebase no longer has (deleted / expired) so a cold start can't resurrect them.
            Set<String> keep = new HashSet<>();
            for (com.callx.app.db.entity.StatusEntity e : toSave) keep.add(e.id);
            List<String> stale = new ArrayList<>();
            List<String> existing = db.statusDao().getAllPublishedIds();
            if (existing != null) for (String id : existing) if (!keep.contains(id)) stale.add(id);
            for (int i = 0; i < stale.size(); i += 500)
                db.statusDao().deleteByIds(stale.subList(i, Math.min(i + 500, stale.size())));
            if (!toSave.isEmpty()) db.statusDao().insertStatuses(toSave);
        });
    }

    // ── Converters ────────────────────────────────────────────────────────
    private com.callx.app.db.entity.StatusEntity itemToEntity(StatusItem si) {
        com.callx.app.db.entity.StatusEntity e = new com.callx.app.db.entity.StatusEntity();
        e.id = si.id != null ? si.id : "";
        e.ownerUid = si.ownerUid; e.ownerName = si.ownerName; e.ownerPhoto = si.ownerPhoto;
        e.type = si.type; e.text = si.text; e.mediaUrl = si.mediaUrl;
        e.thumbnailUrl = si.thumbnailUrl; e.bgColor = si.bgColor;
        e.fontStyle = si.fontStyle; e.textColor = si.textColor;
        e.timestamp = si.timestamp; e.expiresAt = si.expiresAt; e.deleted = si.deleted;
        return e;
    }

    private StatusItem entityToItem(com.callx.app.db.entity.StatusEntity e) {
        StatusItem item = new StatusItem();
        item.id = e.id; item.ownerUid = e.ownerUid; item.ownerName = e.ownerName;
        item.ownerPhoto = e.ownerPhoto; item.type = e.type; item.text = e.text;
        item.mediaUrl = e.mediaUrl; item.thumbnailUrl = e.thumbnailUrl;
        item.bgColor = e.bgColor; item.fontStyle = e.fontStyle; item.textColor = e.textColor;
        item.timestamp = e.timestamp; item.expiresAt = e.expiresAt;
        item.deleted = e.deleted != null && e.deleted;
        return item;
    }
}
