package com.callx.app.chatlist;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.chat.R;
import com.callx.app.chatlist.ChatListAdapter;
import com.callx.app.cache.ChatAvatarBinder;
import com.callx.app.cache.AvatarVersionSyncManager;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.ChatEntity;
import com.callx.app.db.entity.ChatFolderEntity;
import com.callx.app.models.User;
import com.callx.app.utils.ChatListPreviewUtil;
import com.callx.app.utils.FirebaseUtils;
import com.bumptech.glide.Glide;
import com.bumptech.glide.request.RequestOptions;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import de.hdodenhof.circleimageview.CircleImageView;
import androidx.lifecycle.ViewModelProvider;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import com.callx.app.conversation.ChatActivity;
import com.callx.app.utils.AppBgExecutor;
import com.callx.app.utils.UiCriticalReadExecutor;
import com.callx.app.utils.AppThermalManager;
import com.callx.app.repository.ChatRepository;

/**
 * ChatsFragment v21 — Delete / Delete-All System
 *
 * CHANGES v21:
 *  1. Long-press on chat item → selection mode starts immediately.
 *     PrivacyDirectDialog ab REMOVED from long-press.
 *     (Privacy actions are now accessible via avatar long-press zoom dialog
 *      or a future context menu; this avoids conflicting with selection.)
 *  2. Selection bar: ✕ cancel | count | All | 🗑️ delete icon
 *  3. Delete Selected: Firebase contacts node se remove + Room DB cleanup
 *  4. Delete All: confirm dialog → clear everything → Firebase + Room
 *  5. adapter.setOnLongPressListener() NOT set anymore.
 */
public class ChatsFragment extends Fragment implements ChatListAdapter.SelectionListener {

    private final List<User> contacts = new ArrayList<>();

    // ── Unified Chats list: groups live here now (the Groups tab is gone) ──
    // `contacts` stays 1:1-only so Room/delta-sync/pagination are untouched;
    // group rows are merged in at display time (see buildDisplayList()).
    private final List<User> groupRows = new ArrayList<>();
    private GroupChatListSource groupSource;
    private boolean holdGroupRefresh;   // main thread only; see deleteSelected()
    static final int FILTER_ALL = 0, FILTER_UNREAD = 1,
            FILTER_GROUPS = 2, FILTER_ARCHIVED = 3;
    private int chatFilterMode = FILTER_ALL;
    private LinearLayout llChatFilters;
    private ChatListAdapter adapter;
    // v95: background pre-inflation pool for item_chat rows — see ChatRowPrewarmPool.
    private final ChatRowPrewarmPool prewarmPool = new ChatRowPrewarmPool();
    // Ultra optimization: pre-inflates the avatar-tap contact bottom sheet on a
    // background thread so opening it never pays synchronous inflate cost — see
    // ContactSheetPrewarmPool for details.
    private final ContactSheetPrewarmPool contactSheetPool = new ContactSheetPrewarmPool();
    private View emptyState;
    private TextView searchEmptyState;
    private EditText etChatSearch;
    private ImageButton btnChatSearchClear;
    private android.view.ViewStub vsChatSearchClear;   // default theme: X button inflated on first keystroke
    private String chatSearchQuery = "";
    private static final long CHAT_SEARCH_DEBOUNCE_MS = 120L;
    private Runnable pendingChatSearch;
    private long chatSearchDataVersion = 0L;
    private long lastAppliedSearchDataVersion = -1L;
    private String lastAppliedSearchQuery;
    private final Map<String, SearchIndexEntry> chatSearchIndex = new HashMap<>();

    private static final class SearchIndexEntry {
        final String signature;
        final String normalizedText;

        SearchIndexEntry(String signature, String normalizedText) {
            this.signature = signature;
            this.normalizedText = normalizedText;
        }
    }

    private LinearLayout llSelectionBar;
    private TextView tvSelectedCount;

    // PERF FIX: now read from a background thread inside
    // processContactsSnapshot()'s sort comparator while loadSpecialRequests()
    // still writes it on the main thread — plain HashSet isn't safe across
    // that, so this is a thread-safe set now (ConcurrentHashMap#newKeySet).
    private final Set<String> specialRequestUids = ConcurrentHashMap.newKeySet();

    // WhatsApp-level pin-to-top for the Chats tab — mirrors GroupsFragment's
    // localPinned/KEY_PINNED pattern. Local-only (SharedPreferences), same as
    // the group list's pin state; not synced through Firebase.
    private static final String CHAT_LIST_PREFS = "chat_list_settings";
    private static final String KEY_PINNED_CHATS = "pinned_chats";
    private static final String KEY_ARCHIVED_CHATS = "archived_chats";
    /** Max pinned conversations (1:1 + groups combined), WhatsApp-style. */
    private static final int MAX_PINNED = 3;
    private final Set<String> archivedChatUids = ConcurrentHashMap.newKeySet();
    private SharedPreferences chatListPrefs;
    private boolean listPrefsLoaded;   // v1227
    private final Set<String> pinnedChatUids = ConcurrentHashMap.newKeySet();

    // PERF FIX: AppBgExecutor is a 3-thread pool, so if onDataChange() fires
    // twice in quick succession (two Firebase updates close together) the two
    // background jobs it spawns can finish OUT OF ORDER — without this guard
    // an older snapshot's result could land on the UI after a newer one and
    // briefly show stale data. Each dispatch stamps a ticket; only the result
    // matching the latest ticket is applied, older ones are dropped silently.
    private final AtomicLong contactsSyncSeq = new AtomicLong(0);

    // Feature 1: Chat Folders
    private HorizontalScrollView hsvFolders;
    private LinearLayout         llFolderTabs;
    private int                  selectedFolderId = -1; // -1 = All Chats
    private ChatListViewModel    viewModel;

    // FIX #MEM-3C: Listener references store karo taaki onDestroyView mein detach kar sakein.
    // v92: Query, not DatabaseReference — the live listener is now bounded to
    // the most recent LIVE_SYNC_WINDOW chats (see loadContacts()); older chats
    // are paged in on demand via loadMoreOlderContacts() as the user scrolls.
    private Query contactsRef;
    // WhatsApp-style delta sync: ChildEventListener instead of ValueEventListener.
    // Firebase now delivers ONE child snapshot per change (the row that actually
    // changed) instead of re-sending the entire LIVE_SYNC_WINDOW on every tick
    // flip / new message anywhere in the window. See loadContacts() +
    // processContactsDelta() for the accumulate → debounce → background-process
    // → main-thread-merge pipeline this replaces the old full-snapshot path with.
    private ChildEventListener contactsListener;
    private DatabaseReference specialRequestsRef;
    private ValueEventListener specialRequestsListener;
    // Move animations stay off for the first moments after the view is created
    // (instant snapshot → Room → Firebase replay re-sorts the list a few times).
    private static final long CHAT_ANIMATOR_ARM_DELAY_MS = 1500L;
    private Runnable armAnimatorRunnable;
    // Muted chats: ONE listener on muted/{myUid} (same path ChatActivity/UserProfileActivity
    // write to) feeds the adapter's mute icon — no per-row Firebase reads.
    private final Set<String> mutedChatUids = ConcurrentHashMap.newKeySet();
    private DatabaseReference mutedRef;
    private ValueEventListener mutedListener;
    // v387: true once loadContacts()/loadSpecialRequests() have been
    // attached for this Fragment INSTANCE — see ensureLiveListenersAttached().
    private boolean liveListenersAttached = false;
    // v388: scroll-position preservation across View recreation — see
    // onDestroyView()/restoreScrollPositionIfPending() doc.
    private RecyclerView rvChats;
    private int pendingScrollPosition = RecyclerView.NO_POSITION;
    private int pendingScrollOffset = 0;

    // v94: pending delta accumulator for the debounce window. Written only on
    // the main thread (inside the Firebase child callbacks, which always fire
    // on main), read/cleared only inside pendingContactsWork right before the
    // background hop — so no locking needed despite being "shared" state.
    // Keyed by child key (partner uid) so a rapid burst of changes to the same
    // row (e.g. sent→delivered→read ticks arriving within CONTACTS_DEBOUNCE_MS)
    // coalesces to just the latest snapshot for that row, exactly once.
    private final LinkedHashMap<String, DataSnapshot> pendingChildUpserts = new LinkedHashMap<>();
    private final Set<String> pendingChildRemovals = new LinkedHashSet<>();

    // ── v92: WhatsApp-style chat-list pagination ────────────────────────────
    // Room mirrors everything ever synced from Firebase (see processContactsSnapshot
    // / processOlderPageSnapshot), so it's the offline-first source for instant
    // first paint; Firebase stays the source of truth and is queried directly,
    // page by page, for anything beyond what's cached.
    private static final int PAGE_SIZE        = 30; // chats fetched per "load more"
    // v243: adaptive live-sync payload trim. Every child event inside this
    // window costs a snapshot deserialize + delta-merge pass (see
    // processContactsDelta()) even when the row never scrolls into view —
    // the window is a live-listener cost, not a memory cost. On a low-RAM
    // device (same isLowRamDevice() signal CallxGlideModule already uses to
    // scale its caches) a smaller live window cuts that background work
    // proportionally; older chats are still fully reachable via
    // loadMoreOlderContacts(), this only shrinks what stays PUSH-synced.
    private static final int LIVE_SYNC_WINDOW_NORMAL  = 60;
    private static final int LIVE_SYNC_WINDOW_LOW_RAM = 30;
    // Not resolved at field-init time — getContext() is null until the
    // fragment is attached, so this is lazily computed + cached on first use
    // (see getLiveSyncWindow()), by which point onAttach has already run.
    private int cachedLiveSyncWindow = -1;

    private static int sLowEnd = -1;

    /** Same low-RAM signal as getLiveSyncWindow(): smaller view cache / prefetch on weak devices. */
    private static boolean isLowEndDevice(Context ctx) {
        if (sLowEnd < 0) {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            sLowEnd = (am != null && (am.isLowRamDevice() || am.getMemoryClass() < 128)) ? 1 : 0;
        }
        return sLowEnd == 1;
    }

    private int getLiveSyncWindow() {
        if (cachedLiveSyncWindow > 0) return cachedLiveSyncWindow;
        Context ctx = getContext();
        if (ctx == null) return LIVE_SYNC_WINDOW_NORMAL; // not yet attached; don't cache
        android.app.ActivityManager am =
                (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        boolean lowRam = am != null && (am.isLowRamDevice() || am.getMemoryClass() < 128);
        cachedLiveSyncWindow = lowRam ? LIVE_SYNC_WINDOW_LOW_RAM : LIVE_SYNC_WINDOW_NORMAL;
        return cachedLiveSyncWindow;
    }

    private boolean isLoadingMoreChats = false;
    private boolean hasMoreOlderChats  = true;
    // Cursor: oldest lastMessageAt/lastSeen currently loaded into `contacts`.
    // Next "load more" page fetches everything strictly older than this
    // (used only by the Firebase network backfill path — see
    // fetchOlderPageFromFirebase()).
    private Long oldestLoadedTimestamp = null;
    // v206 — EDGE-CASE FIX: was `int roomPageOffset`, advanced by PAGE_SIZE
    // each call and fed into a LIMIT/OFFSET Room query. Plain OFFSET
    // pagination breaks under concurrent writes (see ChatDao.getChatsPagedSync
    // doc) — a row can permanently skip past the offset boundary and never
    // get fetched. Replaced with a keyset cursor: the (lastMessageAt,
    // chatId) of the LAST row actually rendered from Room, which is stable
    // regardless of how many rows above it get inserted/reordered meanwhile.
    // null == no page fetched from Room yet (first "load more" call).
    private Long roomCursorTimestamp = null;
    private String roomCursorChatId = null;
    private ProgressBar pbLoadingMoreChats;
    // v949: lazily-inflated header pieces (ViewStubs) + memo state for the chip rows
    private android.view.ViewStub vsSelectionBar, vsLoadingMore;
    private long chipsDataVersion = -1L;
    private LinearLayout chipsViewRef;
    private boolean chipHasArchived;
    private long chipArchivedUnread;
    private String chipArchivedLabel;
    private String lastFoldersSig;
    private LinearLayout foldersBuiltFor;
    private final View.OnClickListener chatFilterClick = v -> {
        if (v instanceof ChatFilterChipView) onChatFilterTapped(((ChatFilterChipView) v).mode);   // v1099: field, no tag unboxing
    };
    // v1099: what the chip row currently shows -> refreshChatFilterChips() returns early when nothing changed
    private LinearLayout chipsAppliedRef;
    private int chipsAppliedMode = -1;
    private boolean chipsAppliedArchived;
    private String chipsAppliedLabel;
    // v210: true while `contacts` holds ONLY the instant-snapshot placeholder
    // (see ChatSnapshotCache) and no real Room/Firebase data has landed yet.
    // loadFromRoom()'s "only render if contacts.isEmpty()" guard exists to
    // avoid clobbering already-live data with a stale async Room read — but
    // with the instant snapshot pre-filling `contacts`, that guard would
    // never fire and real data would never replace the placeholder. This
    // flag lets loadFromRoom() tell "genuinely empty OR still just the
    // placeholder" apart from "real data already showing", without changing
    // that guard's original intent.
    private boolean showingInstantSnapshotOnly = false;

    // v93: scroll-ahead avatar preloading — warms Glide's disk cache for rows
    // just below the visible window so avatars are already cached by the
    // time the user scrolls to them. WhatsApp/Telegram-style smooth scroll.
    // FIX (velocity-based prefetch): the flat "always 12 rows ahead" depth
    // this constant used to drive is now ChatAvatarBinder's velocity-scaled
    // depth (DEPTH_SLOW/DEPTH_DEFAULT/DEPTH_FAST) — see the scroll listener
    // in onCreateView and ChatAvatarBinder.prefetch()'s doc.

    // v93: debounce bursty Firebase snapshots (e.g. multiple tick flips /
    // typing updates arriving within milliseconds of each other during an
    // active group conversation). Without this, EVERY onDataChange() spawns
    // its own full background reprocess-and-diff pass even though only the
    // LAST one in a burst ever reaches the screen (contactsSyncSeq already
    // drops stale UI applies — but the redundant CPU work upstream of that
    // still happened). Coalescing to one pass per short window is exactly
    // how WhatsApp avoids re-rendering the chat list on every micro-update.
    private static final long CONTACTS_DEBOUNCE_MS = 120;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingContactsWork;
    // v1145: leading-edge dispatch. First event after idle is processed immediately (an incoming message used to
    // wait the full CONTACTS_DEBOUNCE_MS); events inside the window still coalesce, capped by a max-wait so a
    // continuous burst can never starve the UI. Not primed until the first (initial-burst) pass has been dispatched
    // so the 60-row onChildAdded replay stays ONE pass. All main-thread state.
    private boolean contactsPrimed;
    private boolean contactsWorkQueued;
    private long contactsLastDispatchMs;
    private long contactsBurstStartMs;
    private static final long CONTACTS_MAX_WAIT_MS = 300;
    // v1145: passes run on ONE serial thread so they finish (Room write + main merge) in dispatch order. With
    // leading-edge dispatch two passes can overlap on a pool; the old "drop if ticket != latest" rule would then
    // lose the older pass's rows from the UI.
    private static final java.util.concurrent.Executor CONTACTS_DELTA_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "ChatContactsDelta");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                t.setDaemon(true);
                return t;
            });
    private long contactsAppliedTicket;
    /** v1145: signature of the last row merged into the UI per partner uid; unchanged row = whole pass skipped. */
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> rowSigByUid =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Hash over every field User can carry. Raw contact keys with no User field (typing, mutedBy ...) never count. */
    private static int userRowSig(User u) {
        int h = 17;
        h = h * 31 + java.util.Objects.hashCode(u.name);
        h = h * 31 + java.util.Objects.hashCode(u.photoUrl);
        h = h * 31 + java.util.Objects.hashCode(u.thumbUrl);
        h = h * 31 + Long.hashCode(u.avatarVersion);
        h = h * 31 + java.util.Objects.hashCode(u.lastMessage);
        h = h * 31 + java.util.Objects.hashCode(u.lastMessageAt);
        h = h * 31 + java.util.Objects.hashCode(u.unread);
        h = h * 31 + java.util.Objects.hashCode(u.lastMessageType);
        h = h * 31 + java.util.Objects.hashCode(u.lastMessageStatus);
        h = h * 31 + java.util.Objects.hashCode(u.lastMessageSenderUid);
        h = h * 31 + java.util.Objects.hashCode(u.lastMessageId);
        h = h * 31 + java.util.Objects.hashCode(u.reactionPreview);
        h = h * 31 + java.util.Objects.hashCode(u.reactionAt);
        h = h * 31 + java.util.Objects.hashCode(u.lastSeen);
        h = h * 31 + java.util.Objects.hashCode(u.email);
        h = h * 31 + java.util.Objects.hashCode(u.emoji);
        h = h * 31 + java.util.Objects.hashCode(u.callxId);
        h = h * 31 + java.util.Objects.hashCode(u.username);
        h = h * 31 + java.util.Objects.hashCode(u.about);
        h = h * 31 + java.util.Objects.hashCode(u.bio);
        h = h * 31 + java.util.Objects.hashCode(u.phone);
        h = h * 31 + java.util.Objects.hashCode(u.whatsapp);
        h = h * 31 + java.util.Objects.hashCode(u.instagram);
        h = h * 31 + java.util.Objects.hashCode(u.youtube);
        h = h * 31 + java.util.Objects.hashCode(u.otherLink);
        return h;
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup parent, Bundle s) {
        com.callx.app.debug.TabOpenPerfLog.mark("ChatsFragment.onCreateView start");
        View v = inflater.inflate(com.callx.app.ui.NeonTheme.ON ? R.layout.fragment_chats_neon : R.layout.fragment_chats, parent, false);
        if (com.callx.app.ui.NeonTheme.ON) {
            v.findViewById(R.id.btn_chat_filter).setOnClickListener(this::showFilterMenu);
            v.findViewById(R.id.chat_search_container).setBackground(com.callx.app.ui.NeonDrawables.search(v.getContext()));
        } else {
            v.findViewById(R.id.chat_search_container).setBackground(
                    com.callx.app.ui.DefaultDrawables.res(v.getContext(), com.callx.app.core.R.drawable.bg_search_field));
            final android.widget.ImageView searchIcon = v.findViewById(R.id.iv_chat_search_icon);
            if (searchIcon != null) {
                final android.content.Context sc = v.getContext();
                final int spx = Math.round(20f * sc.getResources().getDisplayMetrics().density);
                final android.graphics.Bitmap sb = com.callx.app.ui.NeonIconCache.get(sc, com.callx.app.core.R.drawable.ic_search, spx,
                        androidx.core.content.ContextCompat.getColor(sc, com.callx.app.core.R.color.text_secondary));
                if (sb != null) searchIcon.setImageBitmap(sb);
                else searchIcon.setImageResource(com.callx.app.core.R.drawable.ic_search);
            }
        }
        com.callx.app.debug.TabOpenPerfLog.mark("fragment_chats inflated");
        RecyclerView rv  = v.findViewById(R.id.rv_chats);
        rvChats = rv;
        emptyState       = v.findViewById(R.id.empty_state);
        searchEmptyState = v.findViewById(R.id.tv_chat_search_empty);
        etChatSearch     = v.findViewById(R.id.et_chat_search);
        btnChatSearchClear = v.findViewById(R.id.btn_chat_search_clear);   // null in the default layout until the stub inflates
        vsChatSearchClear  = v.findViewById(R.id.vs_chat_search_clear);
        // v949: selection bar + "loading more" spinner are ViewStubs now (inflated on first use).
        vsSelectionBar   = v.findViewById(R.id.vs_selection_bar);
        preinflateSelectionBarWhenIdle();
        vsLoadingMore    = v.findViewById(R.id.vs_loading_more_chats);
        llSelectionBar   = null;
        tvSelectedCount  = null;
        pbLoadingMoreChats = null;

        // v943: an adapter that survived the previous view already shows the current list — keep the
        // "last applied" markers so applyChatSearch() below is a no-op (no sort, no diff, no precompute)
        // instead of re-submitting the whole list on every tab open. A typed query is cleared with the
        // old view, so that case still re-applies.
        final boolean reuseAdapter = adapter != null;
        final boolean hadQuery = chatSearchQuery != null && !chatSearchQuery.isEmpty();
        chatSearchQuery = "";
        if (!reuseAdapter || hadQuery) {
            lastAppliedSearchQuery = null;
            lastAppliedSearchDataVersion = -1L;
        }
        setupChatSearch();

        // v1227: pinned/archived sets live on the Fragment instance and are the only writer of this prefs file
        // (pin/archive update the sets in place, then persist) — so after the first load a view re-create has nothing to re-read/copy.
        if (chatListPrefs == null) chatListPrefs = requireContext().getSharedPreferences(CHAT_LIST_PREFS, Context.MODE_PRIVATE);
        if (!listPrefsLoaded) {
            pinnedChatUids.clear();
            pinnedChatUids.addAll(chatListPrefs.getStringSet(KEY_PINNED_CHATS, Collections.emptySet()));
            archivedChatUids.clear();
            archivedChatUids.addAll(chatListPrefs.getStringSet(KEY_ARCHIVED_CHATS, Collections.emptySet()));
            listPrefsLoaded = true;
        }

        com.callx.app.debug.TabOpenPerfLog.mark("pinned/archived prefs read");
        // v949: dead banner_requests layout (never shown) removed from fragment_chats.xml.

        // v251: Quick-access card header removed (Add Story / My Status /
        // Games) — X / YouTube / Games moved to the 3-dot overflow menu in
        // MainActivity instead. See setupQuickAccessHeader() removal below.

        // v88: ChatListLayoutManager (custom LLM)
        //  • supportsPredictiveItemAnimations=false → single layout pass per update
        //  • getExtraLayoutSpace=screenHeight → rows pre-laid out before scroll
        //  • isMeasurementCacheEnabled=true → no re-measure for fixed-height rows
        ChatListLayoutManager llm = new ChatListLayoutManager(requireContext());
        final boolean lowEndRv = isLowEndDevice(requireContext());
        llm.setInitialPrefetchItemCount(lowEndRv ? 4 : 8);
        rv.setLayoutManager(llm);

        // Reused from FastFlingRecyclerView's v4 chat-bubble fix (see core's
        // RecyclerViewFrictionTuner javadoc) — the chat LIST is a plain
        // single-column text+avatar list same as comments, so the same
        // lower-friction long-glide feel applies cleanly. Only watch-out:
        // GlideScrollListener below pauses avatar loads while scrolling and
        // resumes on IDLE, so a longer glide means avatars pop in a bit
        // later after the list settles — expected, not a bug.
        com.callx.app.utils.RecyclerViewFrictionTuner.applyReducedFriction(rv);

        // v388 WHATSAPP-LEVEL FIX (scroll position across View recreation):
        // the RecyclerView/LayoutManager are genuinely destroyed and rebuilt
        // every onCreateView (a real Android View, unlike `contacts` which is
        // a Fragment-instance field) — so without this, every tab switch
        // silently reset the chat list back to the TOP, even though the data
        // itself repaints instantly (v386) and the listener never dropped
        // (v387). WhatsApp keeps you exactly where you left the chat list
        // when you switch tabs and come back. `scrollToPositionWithOffset()`
        // queues a pending scroll that LinearLayoutManager applies on its
        // next real layout pass, so calling it now — before the adapter has
        // even been attached below — is the standard way to have it take
        // effect once the (async, DiffUtil-driven) list actually lands.
        // NOT YET VERIFIED ON A REAL DEVICE — the async submitList() timing
        // interacting with a pending LayoutManager scroll request is the one
        // part of this fix worth an explicit on-device check before trusting
        // it fully.
        if (pendingScrollPosition != RecyclerView.NO_POSITION) {
            llm.scrollToPositionWithOffset(pendingScrollPosition, pendingScrollOffset);
        }

        // v943: the Activity-scoped ViewHolder pool (filled by recycleChildrenOnDetach on the previous
        // view) is what makes a reopen cheap — look it up first, it decides whether prewarm is needed.
        final RecyclerViewPoolViewModel poolVm =
                new androidx.lifecycle.ViewModelProvider(requireActivity())
                        .get(RecyclerViewPoolViewModel.class);
        final boolean poolWarm = poolVm.getChatsPool().getRecycledViewCount(0) >= 6;

        // v83: constructor no longer takes a list — submitList() is the write path
        // v943: ONE adapter per Fragment instance (was: a new adapter + empty differ on every
        // onCreateView, so every reopen re-diffed, re-precomputed and re-bound from nothing).
        if (adapter == null) {
            adapter = new ChatListAdapter(this);
        } else if (adapter.isSelecting()) {
            adapter.clearSelection();   // selection bar of the old view is gone
        }
        // View may have been recreated while the live listener survived — re-seed.
        adapter.setMutedUids(mutedChatUids);
        rv.setAdapter(adapter);

        // v95: kick off background XML pre-inflation immediately so, by the
        // time the user's finger actually starts scrolling, onCreateViewHolder
        // is just draining an already-filled queue instead of paying real
        // LayoutInflater cost on the main thread. `rv` is passed only so the
        // background inflate generates the correct RecyclerView.LayoutParams
        // subtype — it is never touched/mutated off the main thread.
        // v943: only a cold pool needs background pre-inflation. A warm pool (reopen) already holds
        // built rows, so the HandlerThread + 14 throw-away row inflations per tab open are skipped.
        if (!poolWarm) prewarmPool.start(requireContext().getApplicationContext(), rv);
        adapter.setPrewarmPool(prewarmPool);
        contactSheetPool.start(requireContext().getApplicationContext());   // idempotent; stopped in onDestroy

        // PERF: while the chat list is idle, pre-draw the chat input-bar icon
        // bitmaps on a background thread (once per process) so the first chat
        // open doesn't render six vector icons on the main thread.
        {
            final android.content.Context warmCtx = requireActivity();
            android.os.Looper.myQueue().addIdleHandler(() -> {
                AppBgExecutor.execute(() ->
                        com.callx.app.chat.ui.IconTintCache.prewarmChatInput(warmCtx));
                return false;
            });
        }

        // Fixed-size rows: tell RV it never needs to re-measure the whole list
        // when an item changes — saves a full layout pass on every Firebase update.
        rv.setHasFixedSize(true);

        // Keep 20 off-screen VHs alive (was 12). On a 50-contact list this
        // virtually eliminates VH destruction/recreation during a scroll and
        // avoids re-attaching typing listeners + reloading Glide on every bind.
        rv.setItemViewCacheSize(lowEndRv ? 10 : 20);

        // v87: Activity-scoped pool — survives Fragment View destruction on tab switches.
        // Pool is owned by RecyclerViewPoolViewModel (Activity lifecycle), so the 25 cached
        // ChatListAdapter.VHs are never thrown away when the user visits a distant tab.
        // NEVER pass this pool to GroupsFragment — VH layouts are incompatible.
        rv.setRecycledViewPool(poolVm.getChatsPool());

        // Pause Glide bitmap decoding during fast flings (resume on idle/drag).
        rv.addOnScrollListener(new GlideScrollListener(requireContext()));

        // v92: WhatsApp-style "load more" — fetch the next older page once the
        // user scrolls near the bottom of the currently-loaded chats. Skipped
        // while a folder filter is active (selectedFolderId != -1) since the
        // visible list there is a filtered subset, not the full paginated set.
        //
        // v93: also preloads avatars for the next screenful of rows just below
        // the visible window — by the time the user scrolls to them, Glide's
        // disk cache already has the exact (tier+version+circleCrop) resource
        // ready, so the avatar appears instantly instead of popping in after a
        // network fetch. Same technique WhatsApp/Telegram use for smooth scroll.
        //
        // FIX (velocity-based prefetch): was a flat "always AVATAR_PRELOAD_AHEAD
        // (12) rows ahead" window regardless of scroll speed — wasted work
        // during a fast fling (rows the thumb blows straight past before the
        // avatar even finishes its disk fetch) and left free bandwidth on the
        // table during a slow, deliberate scroll. Now routed through
        // ChatAvatarBinder.prefetch() — same velocity measurement + depth
        // thresholds as AvatarPrefetcher (reels) / FollowAvatarBinder (follow
        // lists): fast fling skips prefetch entirely, slow scroll warms
        // several rows ahead, using DiskCacheStrategy.DATA (bytes only, no
        // speculative decode) until a row actually becomes visible.
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            private long lastTimeMs = 0L;
            // v943: onScrolled fires every frame — rebuilding the warm-id list (ArrayList + chat-id
            // string concat per row) and re-running the prefetchers when the visible window hasn't
            // moved is pure per-frame garbage. Only act when the first/last visible row changed.
            private int lastFirstSeen = -2, lastLastSeen = -2, lastTotalSeen = -1;
            private int accDy = 0;   // |dy| accumulated across skipped frames, so velocity stays correct

            @Override public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                LinearLayoutManager lm = (LinearLayoutManager) recyclerView.getLayoutManager();
                if (lm == null || adapter == null) return;
                int lastVisible = lm.findLastVisibleItemPosition();
                int total = adapter.getItemCount();
                if (lastVisible < 0 || total == 0) return;

                if (dy > 0 && selectedFolderId == -1
                        && chatFilterMode != FILTER_GROUPS && chatFilterMode != FILTER_ARCHIVED
                        && lastVisible >= total - 5) {
                    loadMoreOlderContacts();
                }

                accDy += Math.abs(dy);
                final int firstVisible = lm.findFirstVisibleItemPosition();
                if (firstVisible == lastFirstSeen && lastVisible == lastLastSeen && total == lastTotalSeen) {
                    return;
                }
                lastFirstSeen = firstVisible; lastLastSeen = lastVisible; lastTotalSeen = total;

                long now = android.os.SystemClock.elapsedRealtime();
                long dt = lastTimeMs == 0L ? 0L : (now - lastTimeMs);
                float velocity = (dt > 0) ? accDy / (float) dt : 0f;
                accDy = 0;
                lastTimeMs = now;

                ChatAvatarBinder.prefetch(requireContext(), chatAvatarSource(), lastVisible + 1, velocity);

                // WhatsApp-style message prefetch: while rows are visible,
                // warm their last-message snapshots (and a small look-ahead)
                // so tapping a just-seen chat after process death still has
                // a local first frame. This is separate from avatar prefetch.
                int firstWarm = Math.max(0, lm.findFirstVisibleItemPosition());
                int lastWarm = Math.min(total - 1, lastVisible + 8);
                List<String> warmChatIds = new ArrayList<>();
                String myUid = FirebaseUtils.getCurrentUid();
                if (myUid != null && !myUid.isEmpty()) {
                    for (int p = firstWarm; p <= lastWarm; p++) {
                        User u = adapter.getCurrentList().get(p);
                        if (u != null && u.isGroup && u.groupId != null) {
                            warmChatIds.add(u.groupId);
                        } else if (u != null && u.uid != null) {
                            warmChatIds.add(FirebaseUtils.getChatId(myUid, u.uid));
                        }
                    }
                }
                ChatRepository.getInstance(requireContext()).warmLastMessagesCaches(warmChatIds);

                // v1242: also warm the HEADER avatar (ChatActivity toolbar key - the row warm above uses a different
                // url) of the next few 1:1 rows below the viewport, LOW priority, slow scroll only (a fast fling
                // skips it like the row prefetch does). Scroll-ahead dedupes per url inside ChatAvatarBinder.
                if (velocity < 1.0f) {
                    final int hEnd = Math.min(total - 1, lastVisible + 3);
                    final java.util.ArrayList<String[]> hdr = new java.util.ArrayList<>(5);
                    for (int p = Math.max(0, lastVisible - 1); p <= hEnd; p++) {
                        User hu = adapter.getCurrentList().get(p);
                        if (hu != null && !hu.isGroup && hu.uid != null) hdr.add(new String[]{hu.thumbUrl, hu.photoUrl});
                    }
                    if (!hdr.isEmpty()) {
                        // v1242: url build + cache peek + Glide request all on the bg pool - zero extra main-thread work per scroll step.
                        final Context hApp = requireContext().getApplicationContext();
                        com.callx.app.utils.AppBgExecutor.execute(() -> {
                            for (String[] h : hdr) ChatAvatarBinder.warmHeader(hApp, h[0], h[1], /*high=*/false);
                        });
                    }
                }
            }
        });

        // v85+: was a null ItemAnimator (zero animation overhead) — but pin /
        // new-message reorders then made rows JUMP. ChatListItemAnimator is
        // move-only (add/remove/change stay instant), so overhead stays ~zero
        // while reorders slide smoothly. Armed after the cold-start load
        // settles so opening the tab never looks like the list is shuffling.
        final ChatListItemAnimator chatAnimator = new ChatListItemAnimator();
        rv.setItemAnimator(chatAnimator);
        armAnimatorRunnable = () -> chatAnimator.setArmed(true);
        rv.postDelayed(armAnimatorRunnable, CHAT_ANIMATOR_ARM_DELAY_MS);

        // v240: match Calls tab feel — rubber-band edge instead of flat glow.
        // Reuses the same factory already proven in ChatActivity/GroupChatActivity.
        rv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        rv.setEdgeEffectFactory(new com.callx.app.chat.performance.RubberBandEdgeEffectFactory());
        rv.setNestedScrollingEnabled(false);

        // v88: fine-tune touch slop — default gives precise single-tap detection
        // while still recognising flings cleanly
        rv.setScrollingTouchSlop(RecyclerView.TOUCH_SLOP_DEFAULT);

        // v88: Glide safety net — clear any in-flight request the moment a VH
        // is returned to the pool, before the next bind can fire with a stale URL
        rv.setRecyclerListener(holder -> {
            if (holder instanceof ChatListAdapter.VH) {
                ChatListAdapter.VH vh = (ChatListAdapter.VH) holder;
                // v947: avatar is a canvas view now (no Glide target) — just stop an in-flight bitmap load.
                if (vh.avatarView != null) vh.avatarView.cancelLoad();
            }
        });

        // Reduce clipping work on every scroll frame
        rv.setClipToPadding(false);
        rv.setClipChildren(false);

        // ULTRA DIAGNOSTICS: register the live RecyclerView so the
        // "🔬 Ultra Advanced Diagnostics" screen can inspect real,
        // currently-attached RV state (child count, pool occupancy,
        // cache size) instead of guessing from config alone. WeakReference
        // inside PerformanceMonitor — never keeps this fragment's view alive.
        com.callx.app.perf.PerformanceMonitor.get().attachChatListRecyclerView(rv);

        // Avatar click → contact bottom sheet (same as Calls tab)
        adapter.setOnAvatarClickListener(u -> showContactBottomSheet(u));

        // v21: longPressListener NOT set → long-press now starts selection mode directly.

        // Feature 1: Chat Folders — setup folder chip row
        hsvFolders   = v.findViewById(R.id.hsv_folders);
        llFolderTabs = v.findViewById(R.id.ll_folder_tabs);

        // Unified list: filter chips + group-aware selection actions
        setupChatFilterChips(v);
        viewModel    = new ViewModelProvider(requireActivity()).get(ChatListViewModel.class);
        viewModel.folders.observe(getViewLifecycleOwner(), folders -> setupFolderTabs(folders));

        // PERF MONITOR: marks the start of this screen's data-load window —
        // feeds the "Performance" report (3-dot menu). Ended in
        // diffUpdateContacts() the first time real data actually lands.
        com.callx.app.perf.PerformanceMonitor.get().markChatListLoadStart();

        // v210 — PERF FIX (cold start): render the instant snapshot BEFORE
        // loadFromRoom() even dispatches. This is a synchronous read of a
        // tiny, un-encrypted SharedPreferences file — costs low-single-digit
        // ms even on a stone-cold process, vs. the SQLCipher DB open that
        // loadFromRoom() is about to wait on (500ms-3sec on a genuinely
        // cold process — see ChatSnapshotCache's class doc for the full
        // root-cause explanation). If we have anything, show it NOW; Room's
        // real data (a few hundred ms later) replaces it via the normal
        // diffUpdateContacts() path exactly like a live/delta update would.
        if (contacts.isEmpty()) {
            // v1004: groups are owned by GroupChatListSource, which only starts after the first frame (+ Room query +
            // debounce) — so the first paint had NO group rows and they popped in later on every open. Paint the
            // last snapshot's group rows together with the 1:1 rows; the live source replaces them in place.
            seedGroupRowsFromSnapshot();
            // v390 WHATSAPP-LEVEL FIX: check the requireActivity()-scoped
            // ViewModel cache FIRST — see ChatListViewModel#cachedContacts
            // doc for the full root-cause explanation. This is what
            // actually fires when the Chats tab's Fragment INSTANCE itself
            // was destroyed (2+ tabs away, per MainActivity's
            // offscreenPageLimit(1)) and a brand-new ChatsFragment was just
            // created — as opposed to the v386 warm-repaint case (Fragment
            // instance survived, only its View got recreated), which is
            // still handled entirely by the `else` branch below and never
            // reaches here. Real in-memory User objects, so this is even
            // cheaper than the SharedPreferences snapshot it takes priority
            // over — no JSON parse, no disk I/O.
            List<User> warmCache = viewModel != null ? viewModel.getCachedContacts() : null;
            if (warmCache != null && !warmCache.isEmpty()) {
                List<User> copy = new ArrayList<>(warmCache);
                sortContactsList(copy, specialRequestUids, pinnedChatUids);
                diffUpdateContacts(copy);
                showingInstantSnapshotOnly = false;
                if (emptyState != null) emptyState.setVisibility(View.GONE);
            } else {
                List<User> instant = ChatSnapshotCache.loadInstantSnapshot(requireContext());
                if (!instant.isEmpty()) {
                    sortContactsList(instant, specialRequestUids, pinnedChatUids);
                    diffUpdateContacts(instant);
                    showingInstantSnapshotOnly = true;
                    if (emptyState != null) emptyState.setVisibility(View.GONE);
                }
            }
            // v15 FIX 1: Pehle Room se load karo (offline ke liye instant
            // display) — only needed on a genuine cold view: the warm-repaint
            // branch below already has the real data in `contacts`, and
            // loadFromRoom()'s own callback no-ops in that case anyway (see
            // its `contacts.isEmpty() || showingInstantSnapshotOnly` guard),
            // so calling it there was a wasted Room query on every tab switch.
            loadFromRoom();
        } else {
            // v386 WHATSAPP-LEVEL FIX (warm tab-switch repaint): `contacts`
            // is a Fragment-instance field, not a View field — it survives
            // onDestroyView/onCreateView when this Fragment's own instance
            // is kept alive across a tab switch (ViewPager2 offscreenPageLimit
            // window). The fresh `adapter` created a few lines above always
            // started BLANK in that case: loadFromRoom()'s callback
            // deliberately no-ops here (see its `contacts.isEmpty() ||
            // showingInstantSnapshotOnly` guard — both false), and
            // loadContacts()'s freshly-reattached ChildEventListener only
            // fills the list back in once Firebase replays onChildAdded for
            // the live window, which is neither instant nor free (real
            // network wait). Net effect before this fix: every switch back
            // to the Chats tab visibly flashed an empty list before
            // refilling — a screen WhatsApp itself never blanks. Painting
            // the already-known in-memory list on the new adapter right now
            // is a synchronous submitList() over data already in RAM: zero
            // disk read, zero network call, zero wait.
            applyChatSearch();
            // v943: applyChatSearch() is skipped when nothing changed, so seed the (new) view's
            // filter-empty state here.
            if (reuseAdapter) updateChatSearchEmptyState(chatFilterMode != FILTER_ALL && adapter.getItemCount() == 0);
            if (emptyState != null) emptyState.setVisibility(View.GONE);
        }

        // v387 WHATSAPP-LEVEL FIX (listener survives tab switches): Firebase
        // listener attach/detach moved OUT of onCreateView/onDestroyView and
        // into onCreate()/onDestroy() (see those overrides below) — WhatsApp
        // never re-subscribes its chat-list sync just because you switched
        // tabs and came back; only a genuine screen exit tears it down. See
        // ensureLiveListenersAttached()'s doc for the full before/after.
        // Groups arrived while the View was gone (or before first paint) —
        // make sure the fresh adapter shows them.
        if (!groupRows.isEmpty()) applyChatSearch();
        com.callx.app.debug.TabOpenPerfLog.mark("snapshot/list seeded");
        // v843: Firebase listeners (contacts / special requests / muted / groups) go AFTER the first
        // frame when a list is already on screen (snapshot / in-memory). Only a genuinely empty
        // first-ever open attaches right now, since there is nothing to show without data.
        if (!contacts.isEmpty() || showingInstantSnapshotOnly) {
            final View root = v;
            root.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override public boolean onPreDraw() {
                            if (root.getViewTreeObserver().isAlive()) {
                                root.getViewTreeObserver().removeOnPreDrawListener(this);
                            }
                            com.callx.app.debug.TabOpenPerfLog.markOnce("chats first frame (pre-draw)");
                            mainHandler.post(() -> {
                                if (getContext() == null) return;
                                ensureLiveListenersAttached();
                                com.callx.app.debug.TabOpenPerfLog.markOnce("live listeners attached");
                            });
                            return true;
                        }
                    });
            // Safety net: if no frame is ever drawn (view not visible), still attach soon.
            mainHandler.postDelayed(() -> {
                if (getContext() != null) ensureLiveListenersAttached();
            }, 1500);
        } else {
            ensureLiveListenersAttached();
            com.callx.app.debug.TabOpenPerfLog.markOnce("live listeners attached");
        }
        v.post(() -> com.google.firebase.messaging.FirebaseMessaging.getInstance()
                .subscribeToTopic(com.callx.app.official.OfficialAccount.TOPIC));
        com.callx.app.debug.TabOpenPerfLog.mark("ChatsFragment.onCreateView end");
        return v;
    }

    /**
     * Chat-tab search reuses the Status tab's premium pill field. Filtering is
     * display-only: the complete contacts list remains intact so Firebase
     * updates, Room hydration, pagination, and folder switching keep working
     * while a query is active.
     */
    /** Default theme: inflates the clear (X) button the first time it is needed (it used to be built on every Chats open). */
    @Nullable
    private ImageButton ensureChatSearchClear() {
        if (btnChatSearchClear != null) return btnChatSearchClear;
        if (vsChatSearchClear == null) return null;
        final View inflated = vsChatSearchClear.inflate();
        vsChatSearchClear = null;
        if (!(inflated instanceof ImageButton)) return null;
        btnChatSearchClear = (ImageButton) inflated;
        btnChatSearchClear.setBackground(com.callx.app.ui.DefaultDrawables.borderless(btnChatSearchClear.getContext()));
        final android.content.Context cc = btnChatSearchClear.getContext();
        final int px = Math.round(20f * cc.getResources().getDisplayMetrics().density);
        final android.graphics.Bitmap xb = com.callx.app.ui.NeonIconCache.get(cc, com.callx.app.core.R.drawable.ic_close, px,
                androidx.core.content.ContextCompat.getColor(cc, com.callx.app.core.R.color.text_secondary));
        if (xb != null) btnChatSearchClear.setImageBitmap(xb);
        bindChatSearchClear(btnChatSearchClear);
        return btnChatSearchClear;
    }

    private void bindChatSearchClear(ImageButton btn) {
        btn.setOnClickListener(view -> {
            etChatSearch.setText("");
            etChatSearch.requestFocus();
            etChatSearch.post(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                requireContext().getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(etChatSearch,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            });
        });
    }

    private void setupChatSearch() {
        if (etChatSearch == null) return;

        etChatSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                chatSearchQuery = s == null ? "" : s.toString().trim();
                if (chatSearchQuery.isEmpty()) {
                    if (btnChatSearchClear != null) btnChatSearchClear.setVisibility(View.GONE);
                } else {
                    final ImageButton clearBtn = ensureChatSearchClear();
                    if (clearBtn != null) clearBtn.setVisibility(View.VISIBLE);
                }
                if (pendingChatSearch != null) {
                    mainHandler.removeCallbacks(pendingChatSearch);
                }
                if (chatSearchQuery.isEmpty()) {
                    pendingChatSearch = null;
                    applyChatSearch();
                } else {
                    pendingChatSearch = () -> {
                        pendingChatSearch = null;
                        applyChatSearch();
                    };
                    mainHandler.postDelayed(pendingChatSearch, CHAT_SEARCH_DEBOUNCE_MS);
                }
            }

            @Override public void afterTextChanged(Editable s) {}
        });

        if (btnChatSearchClear != null) bindChatSearchClear(btnChatSearchClear);
    }

    /**
     * If the list is currently resting at the very top (first row fully visible, nothing scrolled
     * past), returns a commit callback that re-pins it to position 0 after the diff lands; otherwise
     * null so a user who scrolled down is never yanked back.
     */
    @Nullable
    private Runnable topPinnedCommit() {
        final RecyclerView rv = rvChats;
        if (rv == null || !(rv.getLayoutManager() instanceof LinearLayoutManager)) return null;
        LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
        if (lm.findFirstCompletelyVisibleItemPosition() != 0) return null;
        return () -> { if (rvChats == rv) rv.scrollToPosition(0); };
    }

    /** Applies the current query without changing the source contacts list. */
    private void applyChatSearch() {
        if (adapter == null) return;
        if (chatSearchDataVersion == lastAppliedSearchDataVersion
                && chatSearchQuery.equals(lastAppliedSearchQuery)) {
            return;
        }

        List<User> base = buildDisplayList();
        final boolean narrowed = chatFilterMode != FILTER_ALL;

        // v825: keep a list that is parked at the very top pinned there when the diff moves a row
        // to position 0. The LayoutManager anchors on the OLD first row, so without this a received
        // message's row moved above the viewport and the list looked unchanged (sending worked only
        // because the list was off-screen under the chat).
        final Runnable keepTop = topPinnedCommit();

        if (chatSearchQuery.isEmpty()) {
            adapter.submitList(base, keepTop);
            updateChatSearchEmptyState(narrowed && base.isEmpty());
            lastAppliedSearchQuery = chatSearchQuery;
            lastAppliedSearchDataVersion = chatSearchDataVersion;
            return;
        }

        String query = chatSearchQuery.toLowerCase(Locale.ROOT);
        List<User> filtered = new ArrayList<>();
        for (User user : base) {
            if (matchesChatSearch(user, query)) filtered.add(user);
        }
        adapter.submitList(filtered, keepTop);
        updateChatSearchEmptyState(filtered.isEmpty());
        lastAppliedSearchQuery = chatSearchQuery;
        lastAppliedSearchDataVersion = chatSearchDataVersion;
    }

    /** True when there is anything at all to show (1:1 chats or groups). */
    private boolean hasAnyRows() {
        return !contacts.isEmpty() || !groupRows.isEmpty();
    }

    /**
     * Merges 1:1 chats and group rows according to the active filter chip.
     * Display-only: neither source list is mutated, so pagination, delta sync
     * and Room hydration of `contacts` keep working exactly as before.
     * Pin tier → special requests → latest activity, same ordering rules the
     * separate lists used.
     */
    private List<User> buildDisplayList() {
        List<User> out = new ArrayList<>(contacts.size() + groupRows.size());
        final boolean folderActive = selectedFolderId != -1;
        switch (chatFilterMode) {
            case FILTER_GROUPS:
                addGroupRows(out, false, false);
                break;
            case FILTER_ARCHIVED:
                for (User u : contacts) if (isChatArchived(u)) out.add(u);
                addGroupRows(out, true, false);
                break;
            case FILTER_UNREAD:
                for (User u : contacts) {
                    if (!isChatArchived(u) && u.unread != null && u.unread > 0) out.add(u);
                }
                if (!folderActive) addGroupRows(out, false, true);
                break;
            default:
                for (User u : contacts) if (!isChatArchived(u)) out.add(u);
                // A folder holds 1:1 chats only — hide groups while one is open.
                if (!folderActive) addGroupRows(out, false, false);
                break;
        }
        if (!groupRows.isEmpty() || !archivedChatUids.isEmpty()) sortMergedRows(out);
        return out;
    }

    private boolean isChatArchived(User u) {
        return u != null && !u.isGroup && u.uid != null && archivedChatUids.contains(u.uid);
    }

    private int archivedChatCount() {
        int n = 0;
        for (User u : contacts) if (isChatArchived(u)) n++;
        return n;
    }

    private long archivedUnreadTotal() {
        long n = groupSource == null ? 0L : groupSource.archivedUnreadCount();
        for (User u : contacts) {
            if (isChatArchived(u) && u.unread != null && u.unread > 0
                    && !mutedChatUids.contains(u.uid)) n += u.unread;
        }
        return n;
    }

    private void addGroupRows(List<User> out, boolean archivedOnly, boolean unreadOnly) {
        for (User g : groupRows) {
            boolean archived = groupSource != null && groupSource.isArchived(g.groupId);
            if (archived != archivedOnly) continue;
            if (unreadOnly && (g.unread == null || g.unread <= 0)) continue;
            out.add(g);
        }
    }

    /** Same tiers as sortContactsList() but trusts each row's own localPinned
     *  (contacts: set by sortContactsList; groups: set by GroupChatListSource). */
    private void sortMergedRows(List<User> list) {
        Collections.sort(list, (a, b) -> {
            if (a.localPinned != b.localPinned) return a.localPinned ? -1 : 1;
            boolean aS = !a.isGroup && a.uid != null && specialRequestUids.contains(a.uid);
            boolean bS = !b.isGroup && b.uid != null && specialRequestUids.contains(b.uid);
            if (aS != bS) return aS ? -1 : 1;
            int time = Long.compare(effTs(b), effTs(a));
            if (time != 0) return time;
            String an = a.name == null ? "" : a.name;
            String bn = b.name == null ? "" : b.name;
            return an.compareToIgnoreCase(bn);
        });
    }

    // ── Filter chips (All / Unread / Groups / Archived) ───────────────────

    private void setupChatFilterChips(View root) {
        llChatFilters = root.findViewById(R.id.ll_chat_filters);
        if (llChatFilters == null) return;
        llChatFilters.removeAllViews();
        chipsAppliedRef = null;   // v1099: fresh chips -> first refresh must apply
        addChatFilterChip("All", FILTER_ALL);
        addChatFilterChip("Unread", FILTER_UNREAD);
        addChatFilterChip("Groups", FILTER_GROUPS);
        addChatFilterChip("Archived", FILTER_ARCHIVED);
        refreshChatFilterChips();
    }

    /** Sliders button in the search bar: same filters as the chips. */
    private void showFilterMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(anchor.getContext(), anchor);
        menu.getMenu().add(0, FILTER_ALL, 0, "All");
        menu.getMenu().add(0, FILTER_UNREAD, 1, "Unread");
        menu.getMenu().add(0, FILTER_GROUPS, 2, "Groups");
        if (chipHasArchived) menu.getMenu().add(0, FILTER_ARCHIVED, 3, "Archived");
        menu.setOnMenuItemClickListener(item -> { onChatFilterTapped(item.getItemId()); return true; });
        menu.show();
    }

    private void addChatFilterChip(String label, int mode) {
        // v949: ONE TextView per chip (was a 4-view item_folder_tab) + one shared click listener.
        // v1099: built in code (plain TextView, no XML inflate / AppCompat helpers) — see ChatFilterChipView.
        final ChatFilterChipView chip = new ChatFilterChipView(requireContext(), mode, label);
        chip.setOnClickListener(chatFilterClick);
        llChatFilters.addView(chip);
    }

    /** v1156: bottom-nav Chats tab re-tap — jump near the top, then glide the last few rows. */
    public void scrollToTop() {
        RecyclerView rv = rvChats;
        if (rv == null) return;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof LinearLayoutManager
                && ((LinearLayoutManager) lm).findFirstVisibleItemPosition() > 8) {
            rv.scrollToPosition(8);
        }
        rv.smoothScrollToPosition(0);
    }

    private void onChatFilterTapped(int mode) {
        if (mode == chatFilterMode) return;
        chatFilterMode = mode;
        chatSearchDataVersion++;
        refreshChatFilterChips();
        applyChatSearch();
        if (rvChats != null) rvChats.scrollToPosition(0);
    }

    /**
     * Selected-state styling + "Archived" chip only exists while something is archived.
     * v949: the two O(n) archived scans are memoised per chatSearchDataVersion (bumped on every contacts / group /
     * archive change), selection is View.setSelected() (state-list bg + text colour: no drawable/colour churn, no-op
     * when unchanged) and the archived label is only re-set when its text really changes (a text change re-layouts
     * the header and with it the RecyclerView below).
     */
    private void refreshChatFilterChips() {
        if (llChatFilters == null) return;
        if (chipsDataVersion != chatSearchDataVersion || chipsViewRef != llChatFilters) {
            chipHasArchived = (groupSource != null && groupSource.archivedCount() > 0)
                    || archivedChatCount() > 0;
            chipArchivedUnread = chipHasArchived ? archivedUnreadTotal() : 0L;
            chipArchivedLabel = chipArchivedUnread > 0
                    ? getString(R.string.chat_filter_archived_unread,
                            chipArchivedUnread > 99 ? "99+" : String.valueOf(chipArchivedUnread))
                    : getString(R.string.chat_filter_archived);
            chipsDataVersion = chatSearchDataVersion;
            chipsViewRef = llChatFilters;
        }
        final boolean hasArchived = chipHasArchived;
        if (!hasArchived && chatFilterMode == FILTER_ARCHIVED) {
            chatFilterMode = FILTER_ALL;
            chatSearchDataVersion++;
            chipsDataVersion = chatSearchDataVersion;
        }
        // v1099: nothing the row shows has changed (same views, mode, archived visibility + label) -> skip the child loop.
        // This runs on every group-row / archive / contacts change, almost always with an identical result.
        if (chipsAppliedRef == llChatFilters && chipsAppliedMode == chatFilterMode
                && chipsAppliedArchived == hasArchived
                && (chipsAppliedLabel == chipArchivedLabel
                    || (chipsAppliedLabel != null && chipsAppliedLabel.equals(chipArchivedLabel)))) {
            return;
        }
        for (int i = 0, n = llChatFilters.getChildCount(); i < n; i++) {
            final View child = llChatFilters.getChildAt(i);
            if (!(child instanceof ChatFilterChipView)) continue;
            final int mode = ((ChatFilterChipView) child).mode;
            if (mode == FILTER_ARCHIVED) {
                final int vis = hasArchived ? View.VISIBLE : View.GONE;
                if (child.getVisibility() != vis) child.setVisibility(vis);
                final TextView tv = (TextView) child;
                if (!chipArchivedLabel.contentEquals(tv.getText())) tv.setText(chipArchivedLabel);
            }
            child.setSelected(mode == chatFilterMode);
        }
        chipsAppliedRef = llChatFilters;
        chipsAppliedMode = chatFilterMode;
        chipsAppliedArchived = hasArchived;
        chipsAppliedLabel = chipArchivedLabel;
    }

    /** Called (main thread) by GroupChatListSource whenever any group row changes. */
    private void onGroupRowsChanged(@NonNull List<User> rows) {
        groupRows.clear();
        groupRows.addAll(rows);
        chatSearchDataVersion++;
        if (isAdded() && llChatFilters != null) refreshChatFilterChips();
        if (adapter != null && !holdGroupRefresh) applyChatSearch();
        saveSnapshotWithGroups();
    }

    /** v1004: fill groupRows from the persisted snapshot (first frame) when nothing live has arrived yet. */
    private void seedGroupRowsFromSnapshot() {
        if (!groupRows.isEmpty() || getContext() == null) return;
        final List<User> g = ChatSnapshotCache.loadInstantGroups(requireContext());
        if (g.isEmpty()) return;
        groupRows.addAll(g);
        chatSearchDataVersion++;
    }

    /** v1004: persist 1:1 + (non-archived) group rows together; no-op until the 1:1 list exists. */
    private void saveSnapshotWithGroups() {
        if (contacts.isEmpty() || getContext() == null) return;
        ChatSnapshotCache.saveSnapshotAsync(getContext(), contacts, shownGroupRows());
    }

    private List<User> shownGroupRows() {
        final List<User> out = new ArrayList<>(groupRows.size());
        for (User g : groupRows) {
            if (groupSource != null && groupSource.isArchived(g.groupId)) continue;
            out.add(g);
        }
        return out;
    }

    private boolean matchesChatSearch(User user, String query) {
        if (user == null) return false;
        return getSearchIndexText(user).contains(query);
    }

    /**
     * Builds each row's searchable text once per data version. The signature
     * detects in-place Firebase updates to an existing User object, while the
     * normalized cache avoids four lowercase allocations on every keystroke.
     */
    private String getSearchIndexText(User user) {
        String key = user.uid != null
                ? user.uid
                : "anonymous:" + System.identityHashCode(user);
        String typeLabel = ChatListPreviewUtil.labelForType(user.lastMessageType);
        String signature = safeSearchValue(user.name) + '\u0001'
                + safeSearchValue(user.username) + '\u0001'
                + safeSearchValue(user.callxId) + '\u0001'
                + safeSearchValue(user.lastMessage) + '\u0001'
                + safeSearchValue(typeLabel);
        SearchIndexEntry cached = chatSearchIndex.get(key);
        if (cached != null && cached.signature.equals(signature)) {
            return cached.normalizedText;
        }

        String normalized = (safeSearchValue(user.name) + " "
                + safeSearchValue(user.username) + " "
                + safeSearchValue(user.callxId) + " "
                + safeSearchValue(user.lastMessage) + " "
                + safeSearchValue(typeLabel)).toLowerCase(Locale.ROOT);
        chatSearchIndex.put(key, new SearchIndexEntry(signature, normalized));
        return normalized;
    }

    private static String safeSearchValue(String value) {
        return value == null ? "" : value;
    }

    private void updateChatSearchEmptyState(boolean show) {
        if (searchEmptyState != null) {
            boolean searching = chatSearchQuery != null && !chatSearchQuery.isEmpty();
            int msg = R.string.chat_search_empty;
            boolean createGroupCta = false;
            if (!searching) {
                switch (chatFilterMode) {
                    case FILTER_GROUPS:
                        msg = R.string.chat_empty_groups;
                        createGroupCta = true;
                        break;
                    case FILTER_UNREAD:   msg = R.string.chat_empty_unread; break;
                    case FILTER_ARCHIVED: msg = R.string.chat_empty_archived; break;
                    default: break;
                }
            }
            searchEmptyState.setText(msg);
            if (createGroupCta && show) {
                searchEmptyState.setOnClickListener(x -> startActivity(new Intent(
                        requireContext(), com.callx.app.group.NewGroupActivity.class)));
            } else {
                searchEmptyState.setOnClickListener(null);
                searchEmptyState.setClickable(false);
            }
            searchEmptyState.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        if (emptyState != null) {
            emptyState.setVisibility(show ? View.GONE
                    : (!hasAnyRows() ? View.VISIBLE : View.GONE));
        }
    }


    // ─── Chat Folders ─────────────────────────────────────────────────────────

    /**
     * Rebuild the folder chip row whenever the folders LiveData emits.
     * "All Chats" chip is always first; each folder gets one chip.
     * A "+" chip at the end opens FolderEditActivity to create a new folder.
     * Selected chip turns brand_primary; others stay grey.
     */
    private void setupFolderTabs(List<ChatFolderEntity> folders) {
        if (llFolderTabs == null || hsvFolders == null) return;

        // v949: LiveData re-delivers the same list on every new view (tab return) and on any unrelated Room
        // write — rebuilding (N+2 inflates + listeners) for an identical list is pure waste. Same list + same
        // view = only the (cheap, no-op-when-unchanged) selection pass.
        final boolean hasFolders = folders != null && !folders.isEmpty();
        final StringBuilder sig = new StringBuilder();
        if (hasFolders) {
            for (ChatFolderEntity f : folders) {
                sig.append(f.id).append('\u0001').append(f.emoji).append('\u0001').append(f.name).append('\u0002');
            }
        }
        final String sigStr = sig.toString();
        if (foldersBuiltFor == llFolderTabs && sigStr.equals(lastFoldersSig)) {
            int vis = hasFolders ? View.VISIBLE : View.GONE;
            if (hsvFolders.getVisibility() != vis) hsvFolders.setVisibility(vis);
            if (hasFolders) updateFolderChipSelection(selectedFolderId);
            return;
        }
        lastFoldersSig = sigStr;
        foldersBuiltFor = llFolderTabs;

        llFolderTabs.removeAllViews();

        // Show/hide the whole row
        hsvFolders.setVisibility(hasFolders ? View.VISIBLE : View.GONE);

        if (!hasFolders) return;

        // "All Chats" chip (always first)
        addFolderChip("🗂", "All", -1);

        // One chip per folder
        for (ChatFolderEntity f : folders) {
            addFolderChip(f.emoji != null ? f.emoji : "📁", f.name, f.id);
        }

        // "+" chip to create a new folder
        android.content.Context ctx = requireContext();
        TextView plus = new TextView(ctx);
        plus.setText("＋");
        plus.setTextSize(18f);
        plus.setGravity(android.view.Gravity.CENTER);
        float dp = ctx.getResources().getDisplayMetrics().density;
        int pad = (int)(14 * dp); int vpad = (int)(4 * dp); int margin = (int)(6 * dp);
        plus.setPadding(pad, vpad, pad, vpad);
        android.widget.LinearLayout.LayoutParams lp =
            new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                (int)(36 * dp));
        lp.setMargins(margin, 0, margin, 0);
        plus.setLayoutParams(lp);
        plus.setBackground(com.callx.app.ui.DefaultDrawables.res(ctx, R.drawable.bg_folder_tab_unselected));
        plus.setTextColor(ctx.getResources().getColor(R.color.brand_primary));
        plus.setClickable(true); plus.setFocusable(true);
        plus.setOnClickListener(v -> startActivity(
            new android.content.Intent(ctx, FolderEditActivity.class)));
        llFolderTabs.addView(plus);

        // Apply selection state
        updateFolderChipSelection(selectedFolderId);
    }

    private void addFolderChip(String emoji, String name, int folderId) {
        android.content.Context ctx = requireContext();
        View chip = android.view.LayoutInflater.from(ctx)
            .inflate(R.layout.item_folder_tab, llFolderTabs, false);
        ((TextView) chip.findViewById(R.id.tv_folder_emoji)).setText(emoji);
        ((TextView) chip.findViewById(R.id.tv_folder_name)).setText(name);
        chip.setTag(folderId);
        // v1213: backgrounds come from shared ConstantStates (XML removed from item_folder_tab).
        chip.setBackground(com.callx.app.ui.DefaultDrawables.res(ctx, R.drawable.bg_chat_chip));
        View fb = chip.findViewById(R.id.tv_folder_unread);
        if (fb != null) {
            fb.setBackground(com.callx.app.ui.NeonTheme.ON
                ? com.callx.app.ui.NeonDrawables.badge(fb.getContext())
                : com.callx.app.ui.DefaultDrawables.res(fb.getContext(), R.drawable.bg_unread_badge));
        }
        chip.setOnClickListener(v -> onFolderChipTapped(folderId));
        // Long-press on an existing folder → open edit activity
        if (folderId >= 0) {
            chip.setOnLongClickListener(v -> {
                android.content.Intent intent =
                    new android.content.Intent(ctx, FolderEditActivity.class);
                intent.putExtra(FolderEditActivity.EXTRA_FOLDER_ID, folderId);
                startActivity(intent);
                return true;
            });
        }
        llFolderTabs.addView(chip);
    }

    private void onFolderChipTapped(int folderId) {
        selectedFolderId = folderId;
        updateFolderChipSelection(folderId);
        // Filter the contacts list to only show chats in the selected folder
        // (Simple implementation: filter by folderId on the User objects)
        // The full Room-backed LiveData approach would require a separate
        // observer per folder; this in-memory filter covers 99% of use cases.
        // Users who open a folder will see only chats matching the folder's rules.
        // For now we filter contacts by their chatEntity.folderId, loaded from Room.
        if (folderId == -1) {
            // All Chats — show everything (reset filter)
            diffUpdateContacts(new ArrayList<>(contacts));
            return;
        }
        // Filter by folderId in background via Room, then update UI
        AppBgExecutor.execute(() -> {
            if (getContext() == null) return;
            List<ChatEntity> folderChats = AppDatabase.getInstance(requireContext())
                .chatDao().getChatsForFolder(folderId).getValue();
            if (folderChats == null) return;
            Set<String> partnerUids = new HashSet<>();
            for (ChatEntity e : folderChats) if (e.partnerUid != null) partnerUids.add(e.partnerUid);
            List<User> filtered = new ArrayList<>();
            for (User u : contacts) if (u.uid != null && partnerUids.contains(u.uid)) filtered.add(u);
            if (getActivity() != null)
                getActivity().runOnUiThread(() -> diffUpdateContacts(filtered));
        });
    }

    private void updateFolderChipSelection(int selectedId) {
        if (llFolderTabs == null) return;
        // v949: state-list bg/text colour driven by View.setSelected() (no-op when unchanged; propagates to the
        // chip's TextViews) — was setBackgroundResource + 2x getColor + setTextColor on EVERY chip, every call.
        for (int i = 0; i < llFolderTabs.getChildCount(); i++) {
            View child = llFolderTabs.getChildAt(i);
            Object tag = child.getTag();
            child.setSelected((tag instanceof Integer) && ((Integer) tag) == selectedId);
        }
    }

    /**
     * v208 — PERF FIX: batch-warm Glide's memory+disk cache for a whole page
     * of avatars in one go, on the background thread that already loaded
     * this page from Room — BEFORE the RecyclerView ever binds a single row.
     *
     * Previously the ONLY warming was preloadAdjacentAvatar() (v85), which
     * fires per-row, one-ahead, from a 180ms-deferred runnable AFTER that
     * row has already bound and rendered. That's fine for steady scrolling,
     * but it means: first paint (loadFromRoom's initial PAGE_SIZE page) and
     * every "load more" page's FIRST few visible rows always pay a real
     * decode on first bind — the one-ahead preload literally cannot warm a
     * row before it's shown, only the ones after it.
     *
     * Fix: as soon as a page of ChatEntity rows comes back from Room (still
     * on the background thread — UiCriticalReadExecutor/AppBgExecutor, never
     * the calling thread's problem), fire a Glide .preload() for every
     * avatar in that page at once. By the time diffUpdateContacts() actually
     * creates/binds the ViewHolders a few ms later (after the main-thread
     * hop + AsyncListDiffer), most/all of these are already sitting in
     * Glide's memory cache — onBindViewHolderTimed()'s .into() call becomes
     * a cache hit instead of a decode. Uses the exact same URL resolution
     * (resolveListAvatarUrl — thumb-only), size, format, and transform as
     * the real bind, via ChatListAdapter's shared static helpers, so the
     * cache key matches exactly and this warming isn't wasted.
     *
     * Safe to call off any background thread — Glide's .preload() does not
     * touch a target View or need the main thread.
     */
    private void preloadAvatarsForPage(Context appCtx, List<User> page) {
        if (page.isEmpty()) return;
        // Thermal guard: this fires a Glide request per row in the page —
        // fine normally, but on a hot/low-battery device it's exactly the
        // kind of non-essential background decode work Reels already skips
        // (see AppThermalManager / ReelThermalManager). Real bind-time
        // loading in onBindViewHolderTimed() still happens either way —
        // this only skips the AHEAD-of-time warming.
        if (!AppThermalManager.get(appCtx).canBackgroundPreload()) return;
        for (User u : page) {
            // FIX: was ChatListAdapter.resolveListAvatarUrl() + a flat raw-dp
            // override() — now ChatAvatarBinder.url(), the SAME tiered +
            // density-bucketed + WebP/AVIF + ?v=<avatarVersion> URL
            // ChatAvatarBinder.bind() resolves at real bind time, so this
            // warming produces the exact cache key the row bind will look
            // for instead of a near-miss.
            //
            // FIX (avatar delta-sync consistency): was raw u.avatarVersion —
            // now falls back through AvatarVersionSyncManager.getCachedVersion()
            // same as ChatListAdapter#resolveAvatarVersion/chatAvatarSource().
            // Without this, a row with avatarVersion==0 whose fresh version was
            // ALREADY observed elsewhere would preload one cache key here and
            // then bind() a DIFFERENT (versioned) key at real bind time — a
            // guaranteed miss on the very warm-up this method exists to avoid.
            long version = u.avatarVersion > 0 ? u.avatarVersion
                    : (u.uid != null && !u.uid.isEmpty()
                        ? AvatarVersionSyncManager.getInstance(appCtx).getCachedVersion(u.uid) : 0L);
            // Same pipeline / url / size / caches as the row bind (hot LRU + L2), so the row's synchronous
            // peek hits. The old Glide preload() used a different cache key (no override) and never matched.
            ChatAvatarBinder.warmRow(appCtx, u.thumbUrl, version);
        }
    }

    // ─────────────────────────────────────────────────────────────
    // Room se offline-first load
    // ─────────────────────────────────────────────────────────────

    private void loadFromRoom() {
        if (getContext() == null) return;
        // PERF FIX v237: AppDatabase.getInstance() moved off the caller
        // (main) thread and into the background task below, and routed
        // through UiCriticalReadExecutor instead of the shared AppBgExecutor
        // — see that class's doc. This is the Chat List's very first-paint
        // read; it must never wait behind an unrelated queued write (folder
        // assignment, chat delete, message-send insert) on a shared pool,
        // and it must never risk touching AppDatabase.getInstance()'s cold
        // path on the main thread.
        android.content.Context appCtx = getContext().getApplicationContext();

        UiCriticalReadExecutor.execute(() -> {
            AppDatabase db = AppDatabase.getInstance(appCtx);
            // v92: only the first page — instant first paint, not the whole table.
            // Older cached chats page in the same way as fresh-from-network ones,
            // via loadMoreOlderContacts() as the user scrolls.
            List<com.callx.app.db.entity.ChatListRow> cached = db.chatDao().getChatListRowsSync(PAGE_SIZE);
            if (cached == null || cached.isEmpty()) {
                // BUG FIX: previously this returned WITHOUT clearing
                // showingInstantSnapshotOnly when Room's first page came
                // back empty (fresh install / just-logged-in / not synced
                // yet). That left the flag stuck true forever, since
                // loadFromRoom() only ever runs once — so the fragment had
                // no way left to tell "still just the placeholder" apart
                // from "real data showing", and the screen could be left
                // relying solely on whatever Firebase deltas happened to
                // arrive on top of stale snapshot rows. Clear it here too,
                // on the main thread, so downstream code (and any future
                // guard that checks this flag) always sees an accurate
                // state even when Room genuinely has nothing yet.
                if (getActivity() != null) {
                    getActivity().runOnUiThread(() -> showingInstantSnapshotOnly = false);
                }
                return;
            }

            List<User> roomUsers = new ArrayList<>();
            for (com.callx.app.db.entity.ChatListRow e : cached) {
                User u = rowToUser(e);
                if (u != null) roomUsers.add(u);
            }
            // v208: warm the avatar cache for this whole page BEFORE the
            // main-thread hop — see preloadAvatarsForPage() doc.
            preloadAvatarsForPage(appCtx, roomUsers);
            // v206: seed the keyset cursor from the LAST row of this first
            // page — loadMoreOlderContacts()'s first call reads from here.
            com.callx.app.db.entity.ChatListRow lastRow = cached.get(cached.size() - 1);

            if (getActivity() != null) {
                getActivity().runOnUiThread(() -> {
                    if (contacts.isEmpty() || showingInstantSnapshotOnly) {
                        // FIX #5: Room first-load — contacts list is empty so diffUpdate
                        // is equivalent to notifyItemRangeInserted but cleaner via diff
                        sortByLatestMessage();
                        diffUpdateContacts(roomUsers);
                        showingInstantSnapshotOnly = false;
                        if (emptyState != null)
                            emptyState.setVisibility(!hasAnyRows() ? View.VISIBLE : View.GONE);
                        // Only adopt this cursor if "load more" hasn't already
                        // advanced it (e.g. a fast scroll during this async load).
                        if (roomCursorTimestamp == null) {
                            roomCursorTimestamp = lastRow.lastMessageAt;
                            roomCursorChatId = lastRow.chatId;
                        }
                    }
                });
            }
        });
    }

    /** AvatarSource view over `contacts` for ChatAvatarBinder.prefetch() — mirrors FollowersListActivity#followAvatarSource().
     *  FIX (avatar delta-sync wiring): avatarVersion(index) now falls back through
     *  AvatarVersionSyncManager.getCachedVersion() when this contact's own snapshot
     *  hasn't resolved a version yet — same reasoning as ChatListAdapter#resolveAvatarVersion,
     *  so a prefetched row's cache key matches whatever bind() will actually key on. */
    private ChatAvatarBinder.AvatarSource chatAvatarSource() {
        // v1004: indices passed to prefetch() are ADAPTER positions (lastVisible + 1). This used `contacts`, which
        // excludes the group rows merged into the displayed list, so with groups present the look-ahead warmed the
        // wrong rows. The displayed (merged, filtered, sorted) list is the one the RecyclerView actually binds.
        final List<com.callx.app.models.User> shown =
                adapter != null ? adapter.getCurrentList() : contacts;
        final Context vctx = requireContext().getApplicationContext();
        return new ChatAvatarBinder.AvatarSource() {
            @Override public String photo(int index) {
                com.callx.app.models.User c = shown.get(index);
                return c.isGroup ? c.photoUrl : c.thumbUrl;   // same rule as ChatListAdapter's row bind
            }
            @Override public long avatarVersion(int index) {
                com.callx.app.models.User c = shown.get(index);
                if (c.isGroup) return ChatAvatarBinder.GROUP_ROW_VERSION;
                if (c.avatarVersion > 0) return c.avatarVersion;
                if (c.uid == null || c.uid.isEmpty()) return 0L;
                return AvatarVersionSyncManager.getInstance(vctx).getCachedVersion(c.uid);
            }
            @Override public int size() { return shown.size(); }
        };
    }

    // ─────────────────────────────────────────────────────────────
    // Firebase listener — online sync + Room save
    // ─────────────────────────────────────────────────────────────

    /**
     * v92: bounded live sync. Previously this listened to the ENTIRE
     * "contacts" node — every tick flip, every new message anywhere in a
     * user's chat history re-downloaded and re-processed the WHOLE list,
     * no matter how large it grew. Real-time sync now only covers the
     * LIVE_SYNC_WINDOW most-recently-active chats (exactly what WhatsApp
     * keeps "hot"); anything older is fetched on demand as the user scrolls
     * — see loadMoreOlderContacts() — and merged in without disturbing the
     * live window. This bounds both bandwidth and onDataChange() CPU cost
     * regardless of total chat count.
     *
     * NOTE: for best server-side query performance, add an index on
     * "lastMessageAt" under /contacts/$uid in the Firebase console rules
     * (`.indexOn: ["lastMessageAt"]`) — the query still works without it,
     * just with a "no index" warning in logcat.
     */
    private void loadContacts() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        String uid = FirebaseUtils.getCurrentUid();

        // v94: WhatsApp-level delta sync. A ValueEventListener on a
        // limitToLast() query re-sends the ENTIRE window on every single
        // change under it — one tick flip anywhere in the last 60 chats used
        // to mean re-downloading and re-deserializing all 60 rows. A
        // ChildEventListener on the exact same query gets Firebase to do the
        // diffing server-side instead: onChildChanged fires with just the ONE
        // row that changed, onChildAdded with just the new row, onChildRemoved
        // with just the row that fell out of the window. This is exactly how
        // WhatsApp's own sync layer only pushes the delta, never the whole list.
        //
        // Each callback only ACCUMULATES the raw DataSnapshot into
        // pendingChildUpserts/pendingChildRemovals (cheap, main-thread, no
        // deserialization) and (re)schedules the same debounce window used
        // before — so a burst of several child events within
        // CONTACTS_DEBOUNCE_MS still collapses into a single background pass,
        // but that pass now only touches the handful of rows that actually
        // changed instead of the whole live window.
        contactsListener = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot snap, String prevKey) {
                if (snap.getKey() == null) return;
                pendingChildRemovals.remove(snap.getKey());
                pendingChildUpserts.put(snap.getKey(), snap);
                scheduleContactsDelta(uid);
            }
            @Override public void onChildChanged(@NonNull DataSnapshot snap, String prevKey) {
                if (snap.getKey() == null) return;
                pendingChildRemovals.remove(snap.getKey());
                pendingChildUpserts.put(snap.getKey(), snap);
                scheduleContactsDelta(uid);
            }
            @Override public void onChildRemoved(@NonNull DataSnapshot snap) {
                if (snap.getKey() == null) return;
                pendingChildUpserts.remove(snap.getKey());
                pendingChildRemovals.add(snap.getKey());
                scheduleContactsDelta(uid);
            }
            @Override public void onChildMoved(@NonNull DataSnapshot snap, String prevKey) {
                // Ordering is decided by our own sortContactsList() (special
                // requests float to top, then most-recent), not Firebase's
                // orderByChild position — nothing to do here.
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        contactsRef = FirebaseUtils.getContactsRef(uid)
                .orderByChild("lastMessageAt")
                .limitToLast(getLiveSyncWindow());
        contactsRef.addChildEventListener(contactsListener);
    }

    /**
     * Coalesce a burst of child events into a single background delta pass.
     * v1145: leading edge once primed (idle -> process now), trailing debounce inside the window, max-wait cap.
     */
    private void scheduleContactsDelta(String uid) {
        final long now = android.os.SystemClock.uptimeMillis();
        if (!contactsWorkQueued && contactsPrimed
                && now - contactsLastDispatchMs >= CONTACTS_DEBOUNCE_MS) {
            runContactsDelta(uid);              // idle -> apply this change immediately
            return;
        }
        long delay;
        if (!contactsWorkQueued) {
            contactsBurstStartMs = now;
            delay = contactsPrimed
                    ? Math.max(0L, contactsLastDispatchMs + CONTACTS_DEBOUNCE_MS - now)
                    : CONTACTS_DEBOUNCE_MS;
        } else {
            delay = Math.max(0L, Math.min(CONTACTS_DEBOUNCE_MS,
                    contactsBurstStartMs + CONTACTS_MAX_WAIT_MS - now));
        }
        if (pendingContactsWork != null) mainHandler.removeCallbacks(pendingContactsWork);
        contactsWorkQueued = true;
        pendingContactsWork = () -> {
            contactsWorkQueued = false;
            runContactsDelta(uid);
        };
        mainHandler.postDelayed(pendingContactsWork, delay);
    }

    private void runContactsDelta(String uid) {
        // Snapshot + clear the accumulators here, on the main thread,
        // right before handing off — anything arriving after this point
        // starts a fresh accumulation window rather than racing the
        // background pass that's about to read them.
        List<DataSnapshot> upserts = new ArrayList<>(pendingChildUpserts.values());
        List<String> removals = new ArrayList<>(pendingChildRemovals);
        pendingChildUpserts.clear();
        pendingChildRemovals.clear();
        if (upserts.isEmpty() && removals.isEmpty()) return;

        contactsPrimed = true;
        contactsLastDispatchMs = android.os.SystemClock.uptimeMillis();
        long ticket = contactsSyncSeq.incrementAndGet();
        CONTACTS_DELTA_EXEC.execute(() -> processContactsDelta(upserts, removals, uid, ticket));
    }

    /**
     * PERF FIX — ROOT CAUSE of most of the reported "main-thread lag = 154ms"
     * and a chunk of the janky-frame rate:
     *
     * Firebase's ValueEventListener ALWAYS calls onDataChange() on the main
     * thread. This method used to run entirely inside that callback:
     *   • c.getValue(User.class) — reflection-based deserialization, once
     *     per contact in the snapshot
     *   • building a full List<ChatEntity> for the Room save
     *   • Collections.sort() over the ENTIRE contact list
     *
     * None of that touches a View — it's pure CPU/object-allocation work —
     * but because it ran inside the main-thread callback, it blocked the UI
     * thread for however long that took. And this callback doesn't fire
     * once: it fires on every single change anywhere under this user's
     * "contacts" node (a tick flipping sent→delivered, one new message,
     * anything), so the stall could land at any moment — including mid-
     * fling, where it shows up as a dropped/janky frame, and the in-app
     * Performance report's main-thread responsiveness probe (a Handler.post
     * round-trip) is delayed by exactly this amount whenever it happens to
     * be scheduled behind this work.
     *
     * Fix: run all of it here, on AppBgExecutor's background thread. Only
     * the final step — diffUpdateContacts(), which touches the adapter/
     * RecyclerView — hops back to the main thread, and even that is cheap:
     * AsyncListDiffer computes the actual diff on its own background
     * executor, so the main-thread hop is just handing off a List reference.
     *
     * v92: this snapshot now only ever contains the LIVE_SYNC_WINDOW most
     * recent chats (see loadContacts()), so the result is MERGED into the
     * existing `contacts` list (replacing anything inside the live window,
     * preserving anything older that was paged in separately) rather than
     * replacing it outright — otherwise every real-time update would wipe
     * out whatever the user had already scrolled/paged into.
     */
    /**
     * v94: WhatsApp-level delta processing — the background-thread twin of
     * scheduleContactsDelta(). Unlike the old processContactsSnapshot(), the
     * `upserts` list here is only the handful of rows that actually changed
     * (typically 1, rarely more than a few even in a burst), not the whole
     * LIVE_SYNC_WINDOW. Same CPU-off-main-thread discipline as before:
     * deserialization, Room writes, and any enrichment lookups all happen
     * here; only the final small merge + diff hops back to main.
     */
    private void processContactsDelta(List<DataSnapshot> upserts, List<String> removals,
                                        String uid, long ticket) {
        List<User> changedUsers = new ArrayList<>();
        List<ChatEntity> toSave = new ArrayList<>();
        // v1145: rows whose parsed content equals what is already merged are dropped here (no enrichment, no Room
        // write, no merge/sort/diff). Signatures are committed below on this SAME serial thread, right after the Room
        // write, so the next pass always compares against the previous pass (an A->B->A flip-flop can't be skipped).
        List<String> sigUids = new ArrayList<>();
        List<Integer> sigVals = new ArrayList<>();

        for (DataSnapshot c : upserts) {
            User u = c.getValue(User.class);
            if (u == null) continue;
            if (u.uid == null) u.uid = c.getKey();
            // A reaction on a chat this user deleted must not bring it back as an empty row.
            if (u.lastMessageAt == null && u.lastMessage == null && u.reactionAt != null) continue;
            if (u.uid != null) {
                final int sig = userRowSig(u);
                final Integer prev = rowSigByUid.get(u.uid);
                if (prev != null && prev == sig) continue;       // visible content unchanged
                sigUids.add(u.uid);
                sigVals.add(sig);
            }
            if ((u.name == null || u.name.isEmpty()
                    || u.photoUrl == null) && u.uid != null) {
                enrichContactFromUsers(u, uid);
            }
            changedUsers.add(u);
            toSave.add(buildChatEntity(u, uid));
        }

        if (changedUsers.isEmpty() && removals.isEmpty()) return;   // v1145: pure no-op delta, never touch main

        if (getContext() != null && !toSave.isEmpty()) {
            // Already running on a background thread (AppBgExecutor) —
            // no need to hop to yet another executor for this.
            AppDatabase.getInstance(getContext()).chatDao().insertChats(toSave);
        }
        if (getContext() != null && !removals.isEmpty()) {
            AppDatabase db = AppDatabase.getInstance(getContext());
            for (String removedUid : removals) db.chatDao().deleteByPartnerUid(removedUid);
        }

        for (String ru : removals) rowSigByUid.remove(ru);
        for (int i = 0; i < sigUids.size(); i++) rowSigByUid.put(sigUids.get(i), sigVals.get(i));

        if (getActivity() == null) return;
        getActivity().runOnUiThread(() -> {
            // v1145: passes are serial (CONTACTS_DELTA_EXEC) so they arrive in order; the guard only rejects a
            // result older than one already applied. (Was "ticket != latest", which dropped real rows.)
            if (ticket < contactsAppliedTicket) return;
            contactsAppliedTicket = ticket;
            mergeContactsDelta(changedUsers, removals);
            if (emptyState != null)
                emptyState.setVisibility(contacts.isEmpty() ? View.VISIBLE : View.GONE);
        });
    }

    /**
     * v94: applies a small delta (a few changed/added rows + a few removed
     * uids) onto `contacts` in place — O(window + delta), never rebuilds the
     * list from a full snapshot. Must be called on the main thread (contacts
     * is main-thread-owned).
     */
    /**
     * v95: ultra-optimized delta merge. The previous version scanned the
     * whole `contacts` window once per changed user (O(delta × window)) —
     * fine for a single tick flip, wasteful for a burst of several rows
     * changing inside one debounce cycle. This builds one uid→index map
     * over the current window ONCE (O(window)), then applies every upsert/
     * removal against it in O(1) each — O(window + delta) total, the same
     * complexity WhatsApp's own local-DB merge step runs at.
     */
    private void mergeContactsDelta(List<User> changedUsers, List<String> removals) {
        Map<String, Integer> indexByUid = new HashMap<>(contacts.size() * 2);
        for (int i = 0; i < contacts.size(); i++) {
            User u = contacts.get(i);
            if (u.uid != null) indexByUid.put(u.uid, i);
        }

        if (!removals.isEmpty()) {
            Set<String> removedSet = new HashSet<>(removals);
            contacts.removeIf(u -> u.uid != null && removedSet.contains(u.uid));
            // Removal shifts every index after the removed slot(s) — cheaper
            // to just rebuild the map than track shifts, and it's still O(window).
            if (!changedUsers.isEmpty()) {
                indexByUid.clear();
                for (int i = 0; i < contacts.size(); i++) {
                    User u = contacts.get(i);
                    if (u.uid != null) indexByUid.put(u.uid, i);
                }
            }
        }

        for (User changed : changedUsers) {
            if (changed.uid == null) continue;
            Integer idx = indexByUid.get(changed.uid);
            if (idx != null && idx < contacts.size()) {
                contacts.set(idx, changed);
            } else {
                indexByUid.put(changed.uid, contacts.size());
                contacts.add(changed);
            }
        }
        sortContactsList(contacts, specialRequestUids, pinnedChatUids);
        // NOTE: diffUpdateContacts() does contacts.clear()+addAll(newList) —
        // passing `contacts` itself here would wipe it before the addAll can
        // read it back. Must pass a distinct list.
        diffUpdateContacts(new ArrayList<>(contacts));
    }

    // ── v96: Room-first "load more" — pages in chats older than what's currently loaded ──

    /**
     * v96 — WhatsApp-level pagination: Room is now checked FIRST, exactly
     * like WhatsApp's local-DB-first list. If the next page is already
     * cached in Room (from an earlier session, or a prior Firebase fetch),
     * it renders INSTANTLY — no network wait, works offline. Firebase is
     * only used as: (a) a silent background backfill to keep Room warm and
     * discover rows Room doesn't have yet, or (b) the actual blocking source
     * when Room has a true cache miss (nothing cached at this offset yet).
     * Guarded by isLoadingMoreChats / hasMoreOlderChats so a fast scroll
     * can't fire overlapping requests.
     */
    private void loadMoreOlderContacts() {
        if (isLoadingMoreChats || !hasMoreOlderChats) return;
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        if (getContext() == null) return;

        isLoadingMoreChats = true;
        showLoadingMoreIndicator(true);
        String uid = FirebaseUtils.getCurrentUid();
        android.content.Context appCtx = getContext().getApplicationContext();
        // v206: snapshot the keyset cursor (last row actually rendered),
        // not a numeric offset — see ChatDao.getChatsPagedSync doc.
        Long cursorTs = roomCursorTimestamp;
        String cursorChatId = roomCursorChatId;

        UiCriticalReadExecutor.execute(() -> {
            AppDatabase db = AppDatabase.getInstance(appCtx);
            List<ChatEntity> cached = (cursorTs != null && cursorChatId != null)
                    ? db.chatDao().getChatsPagedSync(cursorTs, cursorChatId, PAGE_SIZE)
                    : db.chatDao().getChatsPagedSync(PAGE_SIZE);
            List<User> roomPage = new ArrayList<>();
            for (ChatEntity e : cached) {
                User u = entityToUser(e);
                if (u != null) roomPage.add(u);
            }
            // v208: warm the avatar cache for this page before the main-thread
            // hop — same as loadFromRoom(), so "load more" scrolling gets the
            // same instant-avatar benefit as first paint.
            preloadAvatarsForPage(appCtx, roomPage);

            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                boolean roomWasCacheMiss = roomPage.isEmpty();
                if (!roomWasCacheMiss) {
                    // Room served the page instantly — done, no network wait.
                    // Advance the cursor to THIS page's last row (not a count),
                    // so the next call is immune to any reordering above it.
                    ChatEntity lastRow = cached.get(cached.size() - 1);
                    roomCursorTimestamp = lastRow.lastMessageAt;
                    roomCursorChatId = lastRow.chatId;
                    mergeOlderPage(roomPage);
                    isLoadingMoreChats = false;
                    showLoadingMoreIndicator(false);
                }
                // Either way, kick Firebase in the background: silent refill
                // when Room already served the page (keeps Room warm for the
                // NEXT scroll + surfaces anything Room is missing), or as the
                // actual blocking fetch when Room had nothing cached here.
                fetchOlderPageFromFirebase(uid, roomWasCacheMiss);
            });
        });
    }

    /**
     * v96: Firebase backfill/fallback. Same single-value query as before —
     * only difference is it no longer drives the loading spinner unless
     * Room genuinely had nothing for this page (roomWasCacheMiss). When
     * Room already rendered the page, this runs silently after the fact
     * purely to keep Room's cache warm and to catch new/older rows.
     */
    private void fetchOlderPageFromFirebase(String uid, boolean roomWasCacheMiss) {
        if (oldestLoadedTimestamp == null) {
            if (roomWasCacheMiss) { isLoadingMoreChats = false; showLoadingMoreIndicator(false); }
            return;
        }
        if (roomWasCacheMiss) {
            isLoadingMoreChats = true;
            showLoadingMoreIndicator(true);
        }
        long cursor = oldestLoadedTimestamp;

        FirebaseUtils.getContactsRef(uid)
                .orderByChild("lastMessageAt")
                .endAt(cursor - 1)
                .limitToLast(PAGE_SIZE)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot snap) {
                        AppBgExecutor.execute(() -> processOlderPageSnapshot(snap, uid, roomWasCacheMiss));
                    }
                    @Override public void onCancelled(DatabaseError e) {
                        if (roomWasCacheMiss) {
                            isLoadingMoreChats = false;
                            if (getActivity() != null)
                                getActivity().runOnUiThread(() -> showLoadingMoreIndicator(false));
                        }
                    }
                });
    }

    /**
     * Background-thread processing for one older Firebase page. `wasBlocking`
     * is true only when this was the actual source (Room cache miss) — in
     * that case it owns the loading spinner and the hasMoreOlderChats flag.
     * When false (silent backfill after Room already rendered), it only
     * writes to Room + quietly merges anything new, without touching the
     * loading UI or the "no more chats" flag.
     */
    private void processOlderPageSnapshot(DataSnapshot snap, String uid, boolean wasBlocking) {
        List<User> olderPage = new ArrayList<>();
        List<ChatEntity> toSave = new ArrayList<>();

        for (DataSnapshot c : snap.getChildren()) {
            User u = c.getValue(User.class);
            if (u == null) continue;
            if (u.uid == null) u.uid = c.getKey();
            if (u.lastMessageAt == null && u.lastMessage == null && u.reactionAt != null) continue;
            olderPage.add(u);
            toSave.add(buildChatEntity(u, uid));
        }

        if (getContext() != null && !toSave.isEmpty()) {
            AppDatabase.getInstance(getContext()).chatDao().insertChats(toSave);
        }

        boolean pageWasFull = olderPage.size() >= PAGE_SIZE;

        if (getActivity() == null) return;
        getActivity().runOnUiThread(() -> {
            if (wasBlocking) {
                isLoadingMoreChats = false;
                showLoadingMoreIndicator(false);
                if (olderPage.isEmpty()) {
                    hasMoreOlderChats = false;
                    return;
                }
                if (!pageWasFull) hasMoreOlderChats = false;
            }
            if (!olderPage.isEmpty()) mergeOlderPage(olderPage);
        });
    }

    /** Dedupe-append an older page into `contacts`, re-sort, and diff it in. */
    private void mergeOlderPage(List<User> page) {
        Set<String> existingUids = new HashSet<>();
        for (User u : contacts) if (u.uid != null) existingUids.add(u.uid);
        boolean addedAny = false;
        for (User u : page) {
            if (u.uid == null || !existingUids.contains(u.uid)) {
                contacts.add(u);
                addedAny = true;
            }
        }
        if (!addedAny) return;
        sortContactsList(contacts, specialRequestUids, pinnedChatUids);
        diffUpdateContacts(new ArrayList<>(contacts));
    }

    /**
     * PERF: the selection bar (7 views + 6 listeners) used to inflate inside the FIRST long-press, i.e. on the exact
     * frame the user is waiting for the selection to appear. Inflate it once, when the main looper is idle, instead.
     * ensureSelectionBar() is idempotent, so a long-press that beats the idle handler still works as before.
     */
    private void preinflateSelectionBarWhenIdle() {
        final android.view.ViewStub stub = vsSelectionBar;
        if (stub == null) return;
        android.os.Looper.myQueue().addIdleHandler(() -> {
            if (isAdded() && getView() != null && vsSelectionBar == stub) ensureSelectionBar();
            return false;   // one-shot
        });
    }

    /** v949: inflates the selection bar on first use and wires its buttons (was 7 views + 6 listeners per tab open). */
    private void ensureSelectionBar() {
        if (llSelectionBar != null || vsSelectionBar == null || vsSelectionBar.getParent() == null) return;
        final View bar = vsSelectionBar.inflate();
        llSelectionBar  = (LinearLayout) bar;
        tvSelectedCount = bar.findViewById(R.id.tv_selected_count);
        bar.findViewById(R.id.btn_cancel_selection_chats).setOnClickListener(x -> {
            adapter.clearSelection();
            llSelectionBar.setVisibility(View.GONE);
        });
        bar.findViewById(R.id.btn_select_all_chats).setOnClickListener(x -> {
            adapter.selectAll();
            updateSelectionCount();
        });
        // Heart (header avatar) only exists in the neon header, so it is hidden in the default theme.
        final View heart = bar.findViewById(R.id.btn_heart_selected_chats);
        if (com.callx.app.ui.NeonTheme.ON) heart.setOnClickListener(x -> heartSelected());
        else heart.setVisibility(View.GONE);
        bar.findViewById(R.id.btn_delete_selected_chats).setOnClickListener(x -> confirmDeleteSelected());
        bar.findViewById(R.id.btn_pin_selected_chats).setOnClickListener(x -> togglePinnedSelected());
        bar.findViewById(R.id.btn_mute_selected_chats).setOnClickListener(x -> muteSelectedGroups());
        bar.findViewById(R.id.btn_archive_selected_chats).setOnClickListener(x -> archiveSelectedGroups());
    }

    private void showLoadingMoreIndicator(boolean show) {
        if (show && pbLoadingMoreChats == null && vsLoadingMore != null && vsLoadingMore.getParent() != null) {
            pbLoadingMoreChats = (ProgressBar) vsLoadingMore.inflate();   // v949: lazy
        }
        if (pbLoadingMoreChats != null) {
            pbLoadingMoreChats.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    // ── Shared helpers ───────────────────────────────────────────────────────

    /** Same field mapping used everywhere a Firebase User → local ChatEntity is saved. */
    private static ChatEntity buildChatEntity(User u, String myUid) {
        ChatEntity entity = new ChatEntity();
        entity.chatId       = myUid + "_contact_" + (u.uid != null ? u.uid : "");
        entity.type         = "private";
        entity.partnerUid   = u.uid;
        entity.partnerName  = u.name;
        entity.partnerPhoto = u.photoUrl;
        entity.partnerThumb = u.thumbUrl;
        entity.partnerAvatarVersion = u.avatarVersion;
        entity.lastMessage  = u.lastMessage;
        entity.lastMessageAt = u.lastMessageAt;
        entity.unread       = u.unread;
        entity.lastMessageType      = u.lastMessageType;
        entity.lastMessageStatus    = u.lastMessageStatus;
        entity.lastMessageSenderUid = u.lastMessageSenderUid;
        entity.lastMessageId        = u.lastMessageId;
        entity.syncedAt     = System.currentTimeMillis();
        return entity;
    }

    /** Same field mapping used to hydrate a Room-cached row back into a display User. */
    /** v969: same mapping as entityToUser for the slim first-page projection. */
    private static User rowToUser(com.callx.app.db.entity.ChatListRow e) {
        if (e.partnerUid == null || e.partnerUid.isEmpty()) return null;
        User u = new User();
        u.uid      = e.partnerUid;
        u.name     = e.partnerName;
        u.photoUrl = e.partnerPhoto;
        u.thumbUrl = e.partnerThumb;
        u.avatarVersion = e.partnerAvatarVersion;
        u.lastMessageAt = e.lastMessageAt;
        u.unread   = e.unread;
        u.lastMessage           = e.lastMessage;
        u.lastMessageType       = e.lastMessageType;
        u.lastMessageStatus     = e.lastMessageStatus;
        u.lastMessageSenderUid  = e.lastMessageSenderUid;
        u.lastMessageId         = e.lastMessageId;
        return u;
    }

    private static User entityToUser(ChatEntity e) {
        if (e.partnerUid == null || e.partnerUid.isEmpty()) return null;
        User u = new User();
        u.uid      = e.partnerUid;
        u.name     = e.partnerName;
        u.photoUrl = e.partnerPhoto;
        u.thumbUrl = e.partnerThumb;
        u.avatarVersion = e.partnerAvatarVersion;
        u.lastMessageAt = e.lastMessageAt;
        u.unread   = e.unread;
        u.lastMessage           = e.lastMessage;
        u.lastMessageType       = e.lastMessageType;
        u.lastMessageStatus     = e.lastMessageStatus;
        u.lastMessageSenderUid  = e.lastMessageSenderUid;
        u.lastMessageId         = e.lastMessageId;
        return u;
    }

    /** Effective sort timestamp — lastMessageAt, falling back to lastSeen. */
    private static long effTs(User u) {
        if (u.lastMessageAt != null) return u.lastMessageAt;
        if (u.lastSeen != null) return u.lastSeen;
        return 0L;
    }

    /**
     * WhatsApp-level ordering: pinned chats always float to the very top
     * (mirrors GroupsFragment.sortGroups' localPinned tier), then
     * special-request senders, then everything else by most-recent
     * activity, with a name tiebreak when timestamps match.
     */
    private static void sortContactsList(List<User> list, Set<String> specialUids, Set<String> pinnedUids) {
        for (User u : list) u.localPinned = u.uid != null && pinnedUids.contains(u.uid);
        Collections.sort(list, (a, b) -> {
            if (a.localPinned != b.localPinned) return a.localPinned ? -1 : 1;
            boolean aS = a.uid != null && specialUids.contains(a.uid);
            boolean bS = b.uid != null && specialUids.contains(b.uid);
            if (aS != bS) return aS ? -1 : 1;
            int time = Long.compare(effTs(b), effTs(a));
            if (time != 0) return time;
            String an = a.name == null ? "" : a.name;
            String bn = b.name == null ? "" : b.name;
            return an.compareToIgnoreCase(bn);
        });
    }

    /**
     * v1144: uids whose users/{uid} enrichment was already attempted this process. A photo-less user
     * (photoUrl stays null forever) used to re-trigger a users/{uid} read on EVERY row update of that
     * contact; now each (me, partner) pair is tried once per session (negative cache). Cleared per pair
     * only when the read is cancelled, so a failed attempt can retry on the next delta.
     */
    private static final java.util.Set<String> ENRICH_TRIED = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private void enrichContactFromUsers(User u, String myUid) {
        if (u.uid == null) return;
        final String tryKey = myUid + "/" + u.uid;
        if (!ENRICH_TRIED.add(tryKey)) return;          // already tried this session

        // v1144: read only the 3 keys we use (name / photoUrl / thumbUrl) instead of the whole
        // users/{uid} node. The three reads run in parallel on one connection; the result is applied
        // once, when the last of them lands (callbacks are all delivered on the main thread).
        final com.google.firebase.database.DatabaseReference ur = FirebaseUtils.getUserRef(u.uid);
        final String[] v = new String[3];
        final int[] pending = {3};
        final boolean[] failed = {false};
        final Runnable finish = () -> {
            if (--pending[0] > 0) return;
            if (failed[0]) { ENRICH_TRIED.remove(tryKey); return; }
            String name = v[0], photo = v[1], thumb = v[2];
            boolean changed = false;
            if (name != null && !name.isEmpty() && (u.name == null || u.name.isEmpty())) {
                u.name = name; changed = true;
                FirebaseUtils.getContactsRef(myUid)
                    .child(u.uid).child("name").setValue(name);
            }
            if (photo != null && !photo.isEmpty() && u.photoUrl == null) {
                u.photoUrl = photo; changed = true;
                FirebaseUtils.getContactsRef(myUid)
                    .child(u.uid).child("photoUrl").setValue(photo);
            }
            if (thumb != null && !thumb.isEmpty() && u.thumbUrl == null) {
                u.thumbUrl = thumb; changed = true;
                FirebaseUtils.getContactsRef(myUid)
                    .child(u.uid).child("thumbUrl").setValue(thumb);
            }
            if (changed && adapter != null) {
                // FIX #5: Find the specific position of this user and only rebind that row
                for (int i = 0; i < contacts.size(); i++) {
                    if (u.uid != null && u.uid.equals(contacts.get(i).uid)) {
                        adapter.notifyItemChanged(i);
                        break;
                    }
                }
            }
        };
        final String[] keys = {"name", "photoUrl", "thumbUrl"};
        for (int k = 0; k < 3; k++) {
            final int idx = k;
            ur.child(keys[k]).addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(DataSnapshot snap) {
                    v[idx] = snap.getValue(String.class);
                    finish.run();
                }
                @Override public void onCancelled(DatabaseError e) {
                    failed[0] = true;
                    finish.run();
                }
            });
        }
    }

    private void loadMutedChats() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        String uid = FirebaseUtils.getCurrentUid();
        if (uid == null || uid.isEmpty()) return;

        mutedListener = new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                mutedChatUids.clear();
                for (DataSnapshot c : snap.getChildren()) {
                    if (c.getKey() != null && Boolean.TRUE.equals(c.getValue(Boolean.class))) {
                        mutedChatUids.add(c.getKey());
                    }
                }
                // Precompute first so any fallback/cache lookups see the new widths.
                com.callx.app.chatlist.ChatListTextPrecompute.setMutedUids(mutedChatUids);
                if (adapter != null) adapter.setMutedUids(mutedChatUids);
            }
            @Override public void onCancelled(DatabaseError e) {}
        };
        mutedRef = FirebaseUtils.db().getReference("muted").child(uid);
        mutedRef.addValueEventListener(mutedListener);
    }

    private void loadSpecialRequests() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        String uid = FirebaseUtils.getCurrentUid();

        specialRequestsListener = new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                java.util.Set<String> next = new java.util.HashSet<>();
                for (DataSnapshot c : snap.getChildren())
                    if (c.getKey() != null) next.add(c.getKey());
                if (next.equals(specialRequestUids)) return;   // same senders: no re-sort, no diff
                specialRequestUids.clear();
                specialRequestUids.addAll(next);
                if (adapter != null) {
                    adapter.setSpecialRequestSenders(specialRequestUids);
                    sortByLatestMessage();
                    // FIX #5: diffUpdate instead of notifyDataSetChanged
                    diffUpdateContacts(new ArrayList<>(contacts));
                }
            }
            @Override public void onCancelled(DatabaseError e) {}
        };
        specialRequestsRef = FirebaseUtils.db().getReference("specialRequests").child(uid);
        specialRequestsRef.addValueEventListener(specialRequestsListener);
    }

    // PERF MONITOR: real android.view.FrameMetrics tracking only while this
    // tab is actually the one on screen (API 24+; older devices simply won't
    // populate the frame-jank section of the report — never faked).
    @Override
    public void onStart() {
        super.onStart();
        if (adapter != null) adapter.resumePresence();
    }

    @Override
    public void onStop() {
        if (adapter != null) adapter.pausePresence();
        super.onStop();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (adapter != null) adapter.refreshDrafts();   // draft typed/cleared in a chat just closed
        ChatSnapshotCache.warmAvatarHost(getContext());   // v1118: CallxApp evicts the connection pool on UI_HIDDEN
        // v954 safety net (O(1)): tab return with data present but an empty, not-pending layout = the
        // blank-list state (see ChatListLayoutManager.onAttachedToWindow) — kick one layout pass.
        final RecyclerView rvNow = rvChats;
        if (rvNow != null && adapter != null && rvNow.getChildCount() == 0
                && adapter.getItemCount() > 0 && !rvNow.isLayoutRequested()) {
            rvNow.requestLayout();
        }
        if (android.os.Build.VERSION.SDK_INT >= 24 && getActivity() != null) {
            com.callx.app.perf.PerformanceMonitor.get().attachFrameTracking(getActivity());
        }
    }

    @Override
    public void onPause() {
        if (android.os.Build.VERSION.SDK_INT >= 24 && getActivity() != null) {
            com.callx.app.perf.PerformanceMonitor.get().detachFrameTracking(getActivity());
        }
        ChatSnapshotCache.flushAvatarsNow(getContext());   // v1168: persist freshly landed avatars before a possible kill
        super.onPause();
    }

    /**
     * v387 WHATSAPP-LEVEL FIX: attach the Firebase chat-list listeners ONCE
     * per Fragment instance, not once per View. Before this, loadContacts()/
     * loadSpecialRequests() were called from onCreateView() and torn down in
     * onDestroyView() — so any tab switch back to Chats (the common case:
     * the Fragment instance itself survives inside ViewPager2's
     * offscreenPageLimit window; only its View gets destroyed/recreated)
     * paid for a full listener re-attach. Firebase replays onChildAdded for
     * every row in the live-sync window on a fresh attach (see loadContacts()
     * doc) — a real network round trip and a full delta-merge pass, just to
     * re-arrive at data already sitting in `contacts`. WhatsApp's own sync
     * layer stays subscribed for as long as the chat-list screen exists in
     * the task, not just while its View happens to be on screen; this is
     * that same behavior. Guarded by liveListenersAttached so it's a safe
     * no-op if called more than once (onCreate() is the primary call site;
     * onCreateView() also calls this as a safety net in case onCreate() ran
     * before FirebaseAuth had a signed-in user yet).
     */
    private void ensureLiveListenersAttached() {
        if (liveListenersAttached) return;
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        loadContacts();
        loadSpecialRequests();
        loadMutedChats();
        if (groupSource == null) {
            groupSource = new GroupChatListSource(
                    requireContext().getApplicationContext(), this::onGroupRowsChanged);
        }
        groupSource.start();
        liveListenersAttached = true;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // v843: listeners are attached from onCreateView after the first frame (see there).
    }

    @Override
    public void onDestroyView() {
        if (adapter != null) adapter.destroyPresence();
        // v388: capture the exact scroll position BEFORE the RecyclerView is
        // torn down, so the next onCreateView (see the pendingScrollPosition
        // block there) can restore it. Must happen first, before anything
        // below touches rvChats.
        if (rvChats != null && rvChats.getLayoutManager() instanceof LinearLayoutManager) {
            LinearLayoutManager lm = (LinearLayoutManager) rvChats.getLayoutManager();
            // v943: the layout is already emptied (children recycled into the shared pool on window
            // detach), so prefer the anchor ChatListLayoutManager captured just before that.
            if (lm instanceof ChatListLayoutManager
                    && ((ChatListLayoutManager) lm).getDetachAnchorPos() != RecyclerView.NO_POSITION) {
                pendingScrollPosition = ((ChatListLayoutManager) lm).getDetachAnchorPos();
                pendingScrollOffset = ((ChatListLayoutManager) lm).getDetachAnchorOffset();
            } else {
                int firstPos = lm.findFirstVisibleItemPosition();
                if (firstPos != RecyclerView.NO_POSITION) {
                    View firstChild = lm.findViewByPosition(firstPos);
                    pendingScrollPosition = firstPos;
                    pendingScrollOffset = firstChild != null ? firstChild.getTop() : 0;
                }
            }
        }
        // v943: the adapter now outlives the view — unhook it from this RecyclerView so the dead RV
        // (and its whole view tree) is not kept alive by the adapter's observer list. The shared pool
        // is detached FIRST: RecycledViewPool.onAdapterChanged() clears a pool whose attach-count hits 0.
        if (rvChats != null) {
            rvChats.setRecycledViewPool(null);
            rvChats.setAdapter(null);
        }
        if (rvChats != null && armAnimatorRunnable != null) {
            rvChats.removeCallbacks(armAnimatorRunnable);
        }
        armAnimatorRunnable = null;
        rvChats = null;
        llChatFilters = null;

        // v387: Firebase listener detach + pending-delta cleanup MOVED to
        // onDestroy() below — a tab switch only tears down the View, not
        // this Fragment instance, so the live listener and any in-flight
        // debounced delta need to keep running across it (see
        // ensureLiveListenersAttached()'s doc). Killing them here on every
        // single tab switch — the old behavior — is exactly what forced a
        // full onChildAdded replay every time the user came back to Chats.
        //
        // v92: in case a loadMoreOlderContacts() request is still in flight when
        // the view is torn down (its single-value callback bails out early via
        // the getActivity()==null guard and never resets this) — don't leave
        // pagination stuck "loading" forever if the fragment's view is recreated.
        isLoadingMoreChats = false;
        pbLoadingMoreChats = null;
        llSelectionBar = null; tvSelectedCount = null; vsSelectionBar = null; vsLoadingMore = null;
        lastShownSelCount = -1; lastShownSelTotal = -1;
        chipsViewRef = null; chipsAppliedRef = null; foldersBuiltFor = null;
        if (pendingChatSearch != null) {
            mainHandler.removeCallbacks(pendingChatSearch);
            pendingChatSearch = null;
        }
        chatSearchIndex.clear();
        // v95: stop background prewarm thread — any views already sitting in
        // its queue are just plain Views with no listeners attached, safe to
        // drop; the pool itself is thrown away, a fresh one won't be created
        // until onCreateView runs again.
        prewarmPool.stop();
        // v943: contactSheetPool keeps its 2 pre-inflated sheets across tab switches; stopped in onDestroy.
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        // v387: this is the real "screen is gone" point now — Fragment
        // instance itself is being destroyed (tab closed permanently, app
        // task killed, etc.), not just its View. Live listeners and any
        // pending debounced delta work are torn down here instead of
        // onDestroyView() so a routine tab switch no longer pays this cost.
        if (contactsRef != null && contactsListener != null) {
            contactsRef.removeEventListener(contactsListener);
            contactsRef = null; contactsListener = null;
        }
        if (specialRequestsRef != null && specialRequestsListener != null) {
            specialRequestsRef.removeEventListener(specialRequestsListener);
            specialRequestsRef = null; specialRequestsListener = null;
        }
        if (mutedRef != null && mutedListener != null) {
            mutedRef.removeEventListener(mutedListener);
            mutedRef = null; mutedListener = null;
        }
        if (pendingContactsWork != null) {
            mainHandler.removeCallbacks(pendingContactsWork);
            pendingContactsWork = null;
        }
        contactsWorkQueued = false;
        contactsPrimed = false;
        rowSigByUid.clear();
        pendingChildUpserts.clear();
        pendingChildRemovals.clear();
        if (groupSource != null) { groupSource.stop(); groupSource = null; }
        groupRows.clear();
        liveListenersAttached = false;
        contactSheetPool.stop();
        super.onDestroy();
    }

    private void sortByLatestMessage() {
        sortContactsList(contacts, specialRequestUids, pinnedChatUids);
    }

    /**
     * v83: DiffUtil logic moved into ChatListAdapter.DIFF_CALLBACK + AsyncListDiffer.
     * The diff now runs on a background thread (AsyncListDiffer default executor)
     * so the main thread never blocks on calculateDiff(), no matter how large the
     * list grows. This method keeps its signature so all existing call-sites
     * compile without change — it just updates the local working copy and hands
     * the new list to the adapter's differ.
     *
     * v92: also refreshes oldestLoadedTimestamp — the pagination cursor used by
     * loadMoreOlderContacts() — from whatever is now in `contacts`, so "load
     * more" always continues from wherever the currently-displayed list ends,
     * regardless of whether it came from Room, the live window, or a page load.
     */
    private void diffUpdateContacts(List<User> newList) {
        if (!newList.isEmpty()) com.callx.app.debug.TabOpenPerfLog.markOnce("first data applied (diffUpdateContacts)");
        contacts.clear();
        contacts.addAll(newList);
        chatSearchDataVersion++;
        syncHeartedPhoto(newList);

        Long oldest = null;
        for (User u : contacts) {
            long t = effTs(u);
            if (oldest == null || t < oldest) oldest = t;
        }
        oldestLoadedTimestamp = oldest;

        if (adapter != null) {
            applyChatSearch();
        } else {
            updateChatSearchEmptyState(false);
        }
        // v210: opportunistically refresh the instant-snapshot cache used
        // for next cold start — fire-and-forget, background thread, cheap
        // (top 15 only). See ChatSnapshotCache class doc.
        if (!contacts.isEmpty() && getContext() != null) {
            ChatSnapshotCache.saveSnapshotAsync(getContext(), contacts, shownGroupRows());
            // v390 WHATSAPP-LEVEL FIX: mirror into the activity-scoped
            // ViewModel too — see ChatListViewModel#cachedContacts doc.
            // Cheap (reference copy of a short-lived ArrayList), and it's
            // what lets the NEXT ChatsFragment instance repaint instantly
            // if this one gets destroyed outright by ViewPager2 rather than
            // just having its View recreated.
            if (viewModel != null) {
                viewModel.setCachedContacts(new ArrayList<>(contacts));
            }
        }
        // PERF MONITOR: no-op after the first call each load-cycle (guarded
        // internally via loadStartNanos == 0 check) — closes the load-time
        // window opened in onCreateView.
        com.callx.app.perf.PerformanceMonitor.get().markChatListLoadEnd();
    }

    // ── SelectionListener callbacks ─────────────────────────────────────────

    @Override public void onSelectionStarted() {
        ensureSelectionBar();
        if (llSelectionBar != null) llSelectionBar.setVisibility(View.VISIBLE);
        updateSelectionCount();
    }
    @Override public void onSelectionChanged() { updateSelectionCount(); }
    @Override public void onSelectionCleared() {
        if (llSelectionBar != null) llSelectionBar.setVisibility(View.GONE);
    }

    private int lastShownSelCount = -1, lastShownSelTotal = -1;

    private void updateSelectionCount() {
        int count = adapter == null ? 0 : adapter.getSelectedCount();
        int total = adapter == null ? contacts.size() : adapter.getItemCount();
        // PERF: no string concat + TextView relayout when nothing changed (e.g. ensureSelectionBar re-run)
        if (tvSelectedCount != null && (count != lastShownSelCount || total != lastShownSelTotal)) {
            lastShownSelCount = count; lastShownSelTotal = total;
            tvSelectedCount.setText(count + " / " + total + " selected");
        }
    }

    // ── WhatsApp-level PIN SELECTED ─────────────────────────────────────────
    // Same local-pref pin pattern as GroupsFragment.togglePinnedSelected():
    // toggles each selected uid in/out of pinnedChatUids, persists, then
    // re-sorts + re-renders so pinned chats float to the top immediately.

    private void togglePinnedSelected() {
        if (adapter == null) return;
        List<User> selected = adapter.getSelectedItems();
        if (selected.isEmpty()) {
            Toast.makeText(getContext(), "Koi bhi select nahi kiya", Toast.LENGTH_SHORT).show();
            return;
        }
        // If everything selected is already pinned, this pass unpins all of
        // them; otherwise it pins every selected chat (matches WhatsApp's
        // "pin all / unpin all" toggle behavior for a mixed selection).
        boolean allPinned = true;
        for (User u : selected) {
            boolean pinnedNow = u.isGroup ? u.localPinned
                    : (u.uid != null && pinnedChatUids.contains(u.uid));
            if (!pinnedNow) { allPinned = false; break; }
        }
        if (!allPinned) {
            int already = groupSource == null ? 0 : groupSource.pinnedCount();
            already += pinnedChatUids.size();
            int adding = 0;
            for (User u : selected) {
                boolean pinnedNow = u.isGroup ? u.localPinned
                        : (u.uid != null && pinnedChatUids.contains(u.uid));
                if (!pinnedNow) adding++;
            }
            if (already + adding > MAX_PINNED && adding > 0) {
                Toast.makeText(getContext(),
                        getString(R.string.chat_pin_limit, MAX_PINNED), Toast.LENGTH_SHORT).show();
                return;
            }
        }
        List<String> groupIds = new ArrayList<>();
        for (User u : selected) {
            if (u.isGroup) { if (u.groupId != null) groupIds.add(u.groupId); continue; }
            if (u.uid == null) continue;
            if (allPinned) pinnedChatUids.remove(u.uid);
            else pinnedChatUids.add(u.uid);
        }
        if (groupSource != null) groupSource.setPinned(groupIds, !allPinned);
        if (chatListPrefs != null) {
            chatListPrefs.edit().putStringSet(KEY_PINNED_CHATS, new HashSet<>(pinnedChatUids)).apply();
        }
        adapter.clearSelection();
        if (llSelectionBar != null) llSelectionBar.setVisibility(View.GONE);
        sortContactsList(contacts, specialRequestUids, pinnedChatUids);
        commitReorder();
    }

    /**
     * PERF: pin/unpin only changes ORDER. diffUpdateContacts() would also copy the whole list into itself, re-sync the
     * hearted photo and rescan every row for the oldest timestamp - none of which can change here. This does just
     * what an order change needs: re-filter + submit (the diff runs off-thread), and refresh the cold-start caches.
     */
    private void commitReorder() {
        chatSearchDataVersion++;
        if (adapter != null) applyChatSearch(); else updateChatSearchEmptyState(false);
        if (!contacts.isEmpty() && getContext() != null) {
            ChatSnapshotCache.saveSnapshotAsync(getContext(), contacts, shownGroupRows());
            if (viewModel != null) viewModel.setCachedContacts(new ArrayList<>(contacts));
        }
    }

    // ── HEART → header avatar ───────────────────────────────────────────────
    // Exactly ONE 1:1 contact must be selected. Tapping heart stores it in HeaderFavStore (local prefs);
    // MainActivity listens to that prefs file and swaps the header avatar instantly. Tapping heart on the
    // already-hearted contact removes it (header goes back to my own avatar). No network / DB work here.
    private void heartSelected() {
        if (adapter == null || getContext() == null) return;
        List<User> selected = adapter.getSelectedItems();
        User target = selected.size() == 1 ? selected.get(0) : null;
        if (target == null || target.isGroup || target.uid == null) {
            Toast.makeText(getContext(), "Heart ke liye sirf ek contact select karo", Toast.LENGTH_SHORT).show();
            return;
        }
        final android.content.Context ctx = requireContext().getApplicationContext();
        final String myUid = FirebaseUtils.getCurrentUid();
        if (com.callx.app.utils.HeaderFavStore.isFavorite(ctx, myUid, target.uid)) {
            com.callx.app.utils.HeaderFavStore.clear(ctx);
            Toast.makeText(getContext(), "Header se heart hata diya", Toast.LENGTH_SHORT).show();
        } else {
            // photo = full URL (only handed to ChatActivity); avatar = the row-tier URL the list already loaded,
            // so the header gets a small decode + disk-cache hit instead of a full-size download.
            String photo = (target.photoUrl != null && !target.photoUrl.isEmpty()) ? target.photoUrl : target.thumbUrl;
            com.callx.app.utils.HeaderFavStore.set(ctx, myUid, target.uid, target.name, photo, heartAvatarUrl(ctx, target));
            Toast.makeText(getContext(), "Header avatar me lag gaya", Toast.LENGTH_SHORT).show();
        }
        adapter.clearSelection();
        if (llSelectionBar != null) llSelectionBar.setVisibility(View.GONE);
    }

    /** Same URL the chat-list row binds (thumb + resolved version), so the header reuses the cached image. */
    private static String heartAvatarUrl(android.content.Context ctx, User u) {
        String src = (u.thumbUrl != null && !u.thumbUrl.isEmpty()) ? u.thumbUrl : u.photoUrl;
        if (src == null || src.isEmpty()) return "";
        long ver = u.avatarVersion > 0 ? u.avatarVersion
                : (u.uid == null ? 0L : AvatarVersionSyncManager.getInstance(ctx).getCachedVersion(u.uid));
        String url = ChatAvatarBinder.rowUrl(ctx, src, ver);
        return url == null ? "" : url;
    }

    /** Stale-photo fix: if the hearted contact is in this refresh and its photo changed, update the store. */
    private void syncHeartedPhoto(List<User> list) {
        final android.content.Context c = getContext();
        if (c == null) return;
        final android.content.Context app = c.getApplicationContext();
        final String myUid = FirebaseUtils.getCurrentUid();
        com.callx.app.utils.HeaderFavStore.Fav f = com.callx.app.utils.HeaderFavStore.get(app, myUid);
        if (f == null) return;   // no heart -> nothing to do (single in-memory prefs read)
        for (User u : list) {
            if (u == null || u.isGroup || !f.uid.equals(u.uid)) continue;
            String photo = (u.photoUrl != null && !u.photoUrl.isEmpty()) ? u.photoUrl : u.thumbUrl;
            com.callx.app.utils.HeaderFavStore.refreshIfChanged(app, myUid, u.uid, photo, heartAvatarUrl(app, u));
            return;
        }
    }

    // ── v21 DELETE SELECTED ────────────────────────────────────────────────

    private void confirmDeleteSelected() {
        int count = adapter == null ? 0 : adapter.getSelectedCount();
        if (count == 0) {
            Toast.makeText(getContext(), "Koi bhi select nahi kiya", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean hasGroup = false;
        for (User u : adapter.getSelectedItems()) if (u.isGroup) { hasGroup = true; break; }
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(requireContext(),
                hasGroup ? "delete_selected_chats_with_groups" : "delete_selected_chats",
                com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Delete " + count + " chat" + (count > 1 ? "s" : "") + "?",
                hasGroup
                        ? "Selected conversations list se remove ho jayenge. Naya message aane par wapas dikhenge. Group chhodne ke liye Group Info me Leave Group use karein."
                        : "Selected conversations aapki chat list se remove ho jayenge.",
                "Delete", this::deleteSelected,
                null, null,
                "Cancel");
    }

    private void deleteSelected() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        String myUid = FirebaseUtils.getCurrentUid();
        List<User> selected = adapter.getSelectedItems();
        if (selected.isEmpty()) return;

        // Groups are only hidden (membership stays, a new message brings the row back); only 1:1 rows touch contacts/Room.
        List<String> groupIds = new ArrayList<>();
        for (User u : selected) if (u.isGroup && u.groupId != null) groupIds.add(u.groupId);

        // Firebase se remove — PERF: one multi-path write instead of one removeValue() per chat.
        final java.util.Map<String, Object> contactsRemoval = new java.util.HashMap<>();
        final List<String> removedUids = new ArrayList<>();
        for (User u : selected) {
            if (u.uid != null && !u.isGroup) {
                contactsRemoval.put(u.uid, null);
                removedUids.add(u.uid);
                // Deleted chat can't stay as the header heart (local prefs only, no call).
                if (getContext() != null) com.callx.app.utils.HeaderFavStore.clearIfUid(getContext(), u.uid);
            }
        }
        if (!contactsRemoval.isEmpty()) FirebaseUtils.getContactsRef(myUid).updateChildren(contactsRemoval);

        // Room DB se remove (background thread) — PERF: chunked IN(...) deletes instead of one statement per chat.
        if (getContext() != null && !removedUids.isEmpty()) {
            AppDatabase db = AppDatabase.getInstance(getContext());
            AppBgExecutor.execute(() -> {
                final int CHUNK = 500;   // stays well under SQLite's bound-variable limit
                for (int i = 0; i < removedUids.size(); i += CHUNK) {
                    db.chatDao().deleteByPartnerUids(removedUids.subList(i, Math.min(removedUids.size(), i + CHUNK)));
                }
            });
        }

        // Local list update — PERF: hashed removeAll (was O(n*m) ArrayList.contains per element)
        contacts.removeAll(new HashSet<>(selected));
        // Hide groups after the 1:1 removal and hold their refresh: diffUpdateContacts() below draws both once.
        if (groupSource != null && !groupIds.isEmpty()) {
            holdGroupRefresh = true;
            try { groupSource.hide(groupIds); }
            finally { holdGroupRefresh = false; }
        }
        adapter.clearSelection();
        // FIX #5: diffUpdate animates the removed rows instead of blinking the full list
        diffUpdateContacts(new ArrayList<>(contacts));

        if (llSelectionBar != null) llSelectionBar.setVisibility(View.GONE);
        if (emptyState != null)
            emptyState.setVisibility(!hasAnyRows() ? View.VISIBLE : View.GONE);

        int cnt = selected.size();
        Toast.makeText(getContext(),
            cnt + " chat" + (cnt > 1 ? "s" : "") + " delete ho gaye",
            Toast.LENGTH_SHORT).show();
    }

    // ── Group-only selection actions (mute / archive) ──────────────────────

    private List<String> selectedGroupIds() {
        return adapter == null ? new ArrayList<>() : selectedGroupIds(adapter.getSelectedItems());
    }

    /** PERF: reuse the already-fetched selection instead of re-scanning the adapter list a second time. */
    private static List<String> selectedGroupIds(List<User> selected) {
        List<String> ids = new ArrayList<>();
        for (User u : selected) {
            if (u.isGroup && u.groupId != null) ids.add(u.groupId);
        }
        return ids;
    }

    private void finishSelectionAction() {
        if (adapter != null) adapter.clearSelection();
        if (llSelectionBar != null) llSelectionBar.setVisibility(View.GONE);
    }

    /** Mute/unmute everything selected — groups (mutedBy) and 1:1 chats (muted/{me}). */
    private void muteSelectedGroups() {
        if (adapter == null) return;
        List<User> selected = adapter.getSelectedItems();
        String me = FirebaseUtils.getCurrentUid();
        if (selected.isEmpty() || me == null) {
            Toast.makeText(getContext(), R.string.chat_nothing_selected, Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> groupIds = selectedGroupIds(selected);
        boolean mute = false;
        for (User u : selected) {
            boolean muted = u.isGroup ? u.localMuted
                    : (u.uid != null && mutedChatUids.contains(u.uid));
            if (!muted) { mute = true; break; }
        }
        if (!groupIds.isEmpty() && groupSource != null) {
            // Group source toggles by its own state; force the shared decision.
            boolean groupMuteNow = groupSource.toggleMuted(groupIds);
            if (groupMuteNow != mute) groupSource.toggleMuted(groupIds);
        }
        // PERF: ONE multi-path write (one round trip, one local listener event) instead of one write per chat.
        final java.util.Map<String, Object> muteUpdate = new java.util.HashMap<>();
        for (User u : selected) {
            if (u.isGroup || u.uid == null) continue;
            muteUpdate.put(u.uid, mute ? (Object) Boolean.TRUE : null);   // null value = delete the child
        }
        if (!muteUpdate.isEmpty()) {
            FirebaseUtils.db().getReference("muted").child(me).updateChildren(muteUpdate);
        }
        finishSelectionAction();
        Toast.makeText(getContext(),
                mute ? R.string.chat_muted : R.string.chat_unmuted, Toast.LENGTH_SHORT).show();
    }

    /** Archive/unarchive everything selected — groups and 1:1 chats. */
    private void archiveSelectedGroups() {
        if (adapter == null) return;
        List<User> selected = adapter.getSelectedItems();
        if (selected.isEmpty()) {
            Toast.makeText(getContext(), R.string.chat_nothing_selected, Toast.LENGTH_SHORT).show();
            return;
        }
        boolean archive = false;
        for (User u : selected) {
            boolean archivedNow = u.isGroup
                    ? (groupSource != null && groupSource.isArchived(u.groupId))
                    : (u.uid != null && archivedChatUids.contains(u.uid));
            if (!archivedNow) { archive = true; break; }
        }
        List<String> groupIds = selectedGroupIds(selected);
        if (!groupIds.isEmpty() && groupSource != null) {
            boolean groupArchiveNow = groupSource.toggleArchived(groupIds);
            if (groupArchiveNow != archive) groupSource.toggleArchived(groupIds);
        }
        for (User u : selected) {
            if (u.isGroup || u.uid == null) continue;
            if (archive) archivedChatUids.add(u.uid); else archivedChatUids.remove(u.uid);
        }
        if (chatListPrefs != null) {
            chatListPrefs.edit().putStringSet(KEY_ARCHIVED_CHATS, new HashSet<>(archivedChatUids)).apply();
        }
        chatSearchDataVersion++;
        refreshChatFilterChips();
        finishSelectionAction();
        applyChatSearch();
        Toast.makeText(getContext(),
                archive ? R.string.chat_archived : R.string.chat_unarchived, Toast.LENGTH_SHORT).show();
    }

    // ── v21 DELETE ALL ─────────────────────────────────────────────────────

    /**
     * Delete All chats — accessible via 3-dot overflow menu in MainActivity/toolbar.
     * ChatsFragment exposes this as a public method so parent can call it.
     */
    public void confirmDeleteAll() {
        if (contacts.isEmpty()) {
            Toast.makeText(getContext(), "Koi chat nahi hai", Toast.LENGTH_SHORT).show();
            return;
        }
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(requireContext(),
                "delete_all_chats", com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Delete All Chats?",
                "Aapki saari " + contacts.size() + " conversations chat list se remove ho jayengi (groups safe rahenge).\n\nYe action undo nahi ho sakti.",
                "Delete All", this::deleteAllChats,
                null, null,
                "Cancel");
    }

    private void deleteAllChats() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        String myUid = FirebaseUtils.getCurrentUid();

        // Firebase contacts node clear karo
        FirebaseUtils.getContactsRef(myUid).removeValue();

        // Room DB completely clear karo
        if (getContext() != null) {
            AppDatabase db = AppDatabase.getInstance(getContext());
            AppBgExecutor.execute(() ->
                db.chatDao().deleteAllChats());
        }

        // Local list clear karo
        List<User> empty = Collections.emptyList();
        adapter.clearSelection();
        // FIX #5: diffUpdate dispatches removeItem animations for each deleted row
        diffUpdateContacts(empty);

        if (llSelectionBar != null) llSelectionBar.setVisibility(View.GONE);
        if (emptyState != null) emptyState.setVisibility(View.VISIBLE);

        Toast.makeText(getContext(), "Saare chats delete ho gaye", Toast.LENGTH_SHORT).show();
    }

    // ── Contact Bottom Sheet ─────────────────────────────────────────────────

    private void showContactBottomSheet(User user) {
        if (getContext() == null || user == null) return;

        BottomSheetDialog sheet = new BottomSheetDialog(getContext(),
            com.google.android.material.R.style.Theme_Material3_Light_BottomSheetDialog);
        // Ultra optimization: take an already-inflated view from the background
        // prewarm pool (instant, O(1)) instead of paying LayoutInflater cost on
        // this tap frame. Falls back to a normal synchronous inflate only if the
        // pool hasn't produced a spare yet (e.g. a very fast repeat tap).
        View sv = contactSheetPool.poll();
        if (sv == null) {
            sv = LayoutInflater.from(getContext())
                .inflate(R.layout.bottom_sheet_contact_call, null);
        }
        sheet.setContentView(sv);

        CircleImageView ivAvatar = sv.findViewById(R.id.iv_avatar_sheet);
        TextView tvName          = sv.findViewById(R.id.tv_name_sheet);
        TextView tvStatus        = sv.findViewById(R.id.tv_status_sheet);
        View onlineDot           = sv.findViewById(R.id.view_online_dot_sheet);
        View btnMessage          = sv.findViewById(R.id.btn_message_sheet);
        View btnVoice            = sv.findViewById(R.id.btn_voice_call_sheet);
        View btnVideo            = sv.findViewById(R.id.btn_video_call_sheet);
        View btnHistory          = sv.findViewById(R.id.btn_call_history_sheet);

        // Social platform buttons
        View btnXSheet            = sv.findViewById(R.id.btn_x_sheet);
        View btnReelsSheet        = sv.findViewById(R.id.btn_reels_sheet);
        View btnYoutubeSheet      = sv.findViewById(R.id.btn_youtube_sheet);

        View layoutXRow      = sv.findViewById(R.id.layout_x_follow_row);
        View layoutReelsRow  = sv.findViewById(R.id.layout_reels_follow_row);
        View layoutYtRow     = sv.findViewById(R.id.layout_youtube_subscribe_row);
        TextView tvXCount    = sv.findViewById(R.id.tv_x_followers_count);
        TextView tvReelsCount= sv.findViewById(R.id.tv_reels_followers_count);
        TextView tvYtCount   = sv.findViewById(R.id.tv_youtube_subs_count);
        Button btnXFollow    = sv.findViewById(R.id.btn_x_follow_action);
        Button btnReelsFollow= sv.findViewById(R.id.btn_reels_follow_action);
        Button btnYtSub      = sv.findViewById(R.id.btn_youtube_subscribe_action);

        tvName.setText(user.name != null ? user.name : "User");

        String avatarUrl = (user.thumbUrl != null && !user.thumbUrl.isEmpty())
            ? user.thumbUrl : user.photoUrl;
        if (avatarUrl != null && !avatarUrl.isEmpty() && ivAvatar != null) {
            ChatAvatarBinder.bind(getContext(), ivAvatar, avatarUrl, user.avatarVersion,
                    R.drawable.ic_person, CONTACT_SHEET_AVATAR_TIER);
        }

        // Presence-only read: the avatar we just bound from `user` (list data,
        // already fresh from the adapter) is reused as-is — no second network
        // round trip + Glide decode for the same image on every single open.
        // Only the (cheap) online/offline text needs a live read, and only the
        // image is re-fetched if the server actually reports a *different* url.
        // Online state and photo are kept for a short while, so reopening a sheet costs no read.
        final ContactPeek peek = user.uid != null ? CONTACT_PEEKS.get(user.uid) : null;
        final boolean fresh = peek != null
                && android.os.SystemClock.elapsedRealtime() - peek.at < CONTACT_PEEK_TTL_MS;
        if (fresh) {
            showPresence(peek.online, onlineDot, tvStatus);
            if (peek.thumbOrPhoto != null && !peek.thumbOrPhoto.equals(avatarUrl) && ivAvatar != null) {
                ChatAvatarBinder.bind(getContext(), ivAvatar, peek.thumbOrPhoto, peek.version,
                        R.drawable.ic_person, CONTACT_SHEET_AVATAR_TIER);
            }
        } else if (user.uid != null) {
            FirebaseUtils.getUserRef(user.uid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot snap) {
                        final ContactPeek p = new ContactPeek();
                        p.at = android.os.SystemClock.elapsedRealtime();
                        p.online = Boolean.TRUE.equals(snap.child("online").getValue(Boolean.class));
                        p.photo = snap.child("photoUrl").getValue(String.class);
                        final String thumb = snap.child("thumbUrl").getValue(String.class);
                        p.thumbOrPhoto = (thumb != null && !thumb.isEmpty()) ? thumb : p.photo;
                        final Long version = snap.child("avatarVersion").getValue(Long.class);
                        p.version = version != null ? version : user.avatarVersion;
                        CONTACT_PEEKS.put(user.uid, p);
                        if (getContext() == null) return;
                        showPresence(p.online, onlineDot, tvStatus);
                        if (p.thumbOrPhoto != null && !p.thumbOrPhoto.isEmpty()
                                && !p.thumbOrPhoto.equals(avatarUrl) && ivAvatar != null) {
                            ChatAvatarBinder.bind(getContext(), ivAvatar, p.thumbOrPhoto, p.version,
                                    R.drawable.ic_person, CONTACT_SHEET_AVATAR_TIER);
                        }
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });
        }

        if (ivAvatar != null) {
            ivAvatar.setOnClickListener(x -> {
                if (user.uid == null || getContext() == null) return;
                final ContactPeek known = CONTACT_PEEKS.get(user.uid);
                final String full = known != null ? known.photo : user.photoUrl;
                showChatAvatarZoom(ivAvatar, (full != null && !full.isEmpty()) ? full : avatarUrl);
            });
        }

        if (btnMessage != null) {
            btnMessage.setOnClickListener(x -> {
                sheet.dismiss();
                if (user.uid == null || getContext() == null) return;
                final Context appCtx = getContext().getApplicationContext();
                String myUid = FirebaseUtils.getCurrentUid();
                String chatId = myUid != null ? FirebaseUtils.getChatId(myUid, user.uid) : null;

                Runnable navigate = () -> {
                    if (getContext() == null) return;
                    Intent i = new Intent().setClassName(getContext().getPackageName(),
                        "com.callx.app.conversation.ChatActivity");
                    i.putExtra("partnerUid",   user.uid);
                    i.putExtra("partnerName",  user.name != null ? user.name : "");
                    i.putExtra("partnerPhoto", user.photoUrl != null ? user.photoUrl : "");
                    i.putExtra("partnerThumb", user.thumbUrl != null ? user.thumbUrl : "");
                    i.putExtra("unreadHint", user.unread == null ? 0L : Math.max(0L, user.unread)); // v1146
                    // Same WhatsApp-style push transition as the chat-list row tap.
                    androidx.core.app.ActivityOptionsCompat opts =
                        androidx.core.app.ActivityOptionsCompat.makeCustomAnimation(
                            getContext(), R.anim.chat_slide_in_right, R.anim.chat_slide_out_left);
                    startActivity(i, opts.toBundle());
                };

                if (chatId == null) { navigate.run(); return; }

                // v1146: prime in parallel (repository executor, deduped), navigate immediately - no 150ms wait.
                // v1242: same prefetch as the row tap (snapshot + hidden ids + header avatar).
                com.callx.app.conversation.ChatOpenPrefetch.start(appCtx, chatId, user.thumbUrl, user.photoUrl);
                navigate.run();
            });
        }

        if (btnVoice != null) {
            btnVoice.setOnClickListener(x -> {
                sheet.dismiss();
                if (user.uid == null || getContext() == null) return;
                Intent i = new Intent().setClassName(getContext().getPackageName(),
                    "com.callx.app.call.CallActivity");
                i.putExtra("partnerUid",  user.uid);
                i.putExtra("partnerName", user.name != null ? user.name : "");
                i.putExtra("isCaller", true);
                i.putExtra("video", false);
                startActivity(i);
            });
        }

        if (btnVideo != null) {
            btnVideo.setOnClickListener(x -> {
                sheet.dismiss();
                if (user.uid == null || getContext() == null) return;
                Intent i = new Intent().setClassName(getContext().getPackageName(),
                    "com.callx.app.call.CallActivity");
                i.putExtra("partnerUid",  user.uid);
                i.putExtra("partnerName", user.name != null ? user.name : "");
                i.putExtra("isCaller", true);
                i.putExtra("video", true);
                startActivity(i);
            });
        }

        if (btnHistory != null) {
            btnHistory.setOnClickListener(x -> {
                sheet.dismiss();
                showChatCallHistorySheet(user);
            });
        }

        if (user.uid != null) {

            final View root = sv;
            root.post(() -> {                        // after the sheet's first frame
                if (!sheet.isShowing() || getContext() == null) return;
                loadChatSocialButtons(user.uid, root,
                    btnXSheet, btnReelsSheet, btnYoutubeSheet,
                    layoutXRow, layoutReelsRow, layoutYtRow,
                    tvXCount, tvReelsCount, tvYtCount,
                    btnXFollow, btnReelsFollow, btnYtSub,
                    sheet);
            });

        }

        sheet.show();
    }

    private static final class ContactPeek {
        long at, version;
        boolean online;
        String photo, thumbOrPhoto;
    }

    private static final long CONTACT_PEEK_TTL_MS = 30_000L;
    private static final java.util.Map<String, ContactPeek> CONTACT_PEEKS = new java.util.HashMap<>();

    private void showPresence(boolean online, View dot, TextView status) {
        if (dot != null) dot.setVisibility(online ? View.VISIBLE : View.GONE);
        if (status != null) {
            status.setText(online ? "Online" : "Offline");
            status.setTextColor(getResources().getColor(
                    online ? R.color.brand_accent : R.color.text_muted, null));
        }
    }

    /** Contact-sheet social snapshot (X/Reels/YouTube presence + counts +
     *  follow state) for one contact, cached in-memory so reopening the same
     *  contact's sheet again soon after paints instantly with zero network
     *  round trips instead of re-firing 3-6 Firebase reads every single tap. */
    private static final class SocialSnapshot {
        long timestamp;
        boolean hasX, hasReels, hasYt;
        String xPhoto, reelsPhoto, ytPhoto;
        long xCount, reelsCount, ytCount;
        boolean xFollowing, reelsFollowing, ytSubscribed;
    }

    private static final long SOCIAL_CACHE_TTL_MS = 3 * 60 * 1000L; // 3 min — long enough for repeat taps in one session, short enough to stay fresh
    private static String socialCacheKey(String uid) { return "contact_sheet_social:" + uid; }

    // FIX (avatar optimization — reuse core pipeline): the X/Reels/YouTube
    // "avatar peek" badges (iv_anim_x_sheet/iv_anim_reel_sheet/
    // iv_anim_youtube_sheet, all 48dp in bottom_sheet_contact_call.xml)
    // were 6 flat, un-tiered Glide loads (3 on the cache-hit path, 3 on the
    // fresh-fetch path below) — these photos are CallX's own hosted
    // per-platform avatars (x/users, reels/users, youtube/channels — read
    // straight from those modules' well-known Firebase paths), so they're eligible for
    // the same AvatarUrlBuilder-responsive/L2/L3 pipeline as every other
    // in-app avatar, just bucketed at their own 48dp tier.
    private static final com.callx.app.utils.AvatarSizeTier SOCIAL_BADGE_TIER =
            com.callx.app.utils.AvatarSizeTier.forViewSizeDp(48);

    // FIX (avatar-optimization, remaining ChatsFragment gaps): the contact
    // sheet's MAIN avatar (iv_avatar_sheet, 88dp in bottom_sheet_contact_call.xml)
    // and the call-history sheet's own avatar (iv_history_avatar, 42dp in
    // bottom_sheet_call_history.xml) were still flat Glide.load().override(96,96)
    // loads — un-tiered, un-versioned, and decoding a SECOND separate copy of
    // the exact same partner photo the chat list row (ChatAvatarBinder's own
    // 50dp/MEDIUM tier) already decoded and cached. Routed through
    // ChatAvatarBinder.bind() at their own tiers below so both share
    // ChatAvatarL2Cache/L3 + CDN analytics with every other avatar surface.
    private static final com.callx.app.utils.AvatarSizeTier CONTACT_SHEET_AVATAR_TIER =
            com.callx.app.utils.AvatarSizeTier.forViewSizeDp(88);
    private static final com.callx.app.utils.AvatarSizeTier CALL_HISTORY_SHEET_AVATAR_TIER =
            com.callx.app.utils.AvatarSizeTier.forViewSizeDp(42);

    private void loadChatSocialButtons(
            String partnerUid, View sv,
            View btnXSheet, View btnReelsSheet, View btnYoutubeSheet,
            View layoutXRow, View layoutReelsRow, View layoutYtRow,
            TextView tvXCount, TextView tvReelsCount, TextView tvYtCount,
            Button btnXFollow, Button btnReelsFollow, Button btnYtSub,
            BottomSheetDialog sheet) {

        if (getContext() == null) return;

        // ── Instant path: fresh cache hit → paint immediately, skip Firebase entirely ──
        Object cachedObj = com.callx.app.cache.MemoryCache.getInstance().get(socialCacheKey(partnerUid));
        if (cachedObj instanceof SocialSnapshot) {
            SocialSnapshot c = (SocialSnapshot) cachedObj;
            if (System.currentTimeMillis() - c.timestamp < SOCIAL_CACHE_TTL_MS) {
                if (c.hasX && tvXCount != null) tvXCount.setText(formatCount(c.xCount) + " Followers");
                if (c.hasX && layoutXRow != null) layoutXRow.setVisibility(View.VISIBLE);
                if (c.hasX && btnXFollow != null) updateXBtn(btnXFollow, c.xFollowing);

                if (c.hasReels && tvReelsCount != null) tvReelsCount.setText(formatCount(c.reelsCount) + " Followers");
                if (c.hasReels && layoutReelsRow != null) layoutReelsRow.setVisibility(View.VISIBLE);
                if (c.hasReels && btnReelsFollow != null) updateReelsBtn(btnReelsFollow, c.reelsFollowing);

                if (c.hasYt && tvYtCount != null) tvYtCount.setText(formatCount(c.ytCount) + " Subscribers");
                if (c.hasYt && layoutYtRow != null) layoutYtRow.setVisibility(View.VISIBLE);
                if (c.hasYt && btnYtSub != null) updateYtBtn(btnYtSub, c.ytSubscribed);


                // Click-throughs (X/Reels/YouTube profile) and follow-toggle buttons still
                // need real listeners wired even on the cached instant-paint path.
                wireSocialClickThroughs(partnerUid, sheet, btnXSheet, btnReelsSheet, btnYoutubeSheet);
                wireFollowToggles(partnerUid, c, btnXFollow, btnReelsFollow, btnYtSub, tvXCount, tvReelsCount, tvYtCount);
                return; // no network reads on the cache-hit path
            }
        }

        final String DB = "https://sathix-97a76-default-rtdb.asia-southeast1.firebasedatabase.app";
        final FirebaseDatabase db = FirebaseDatabase.getInstance(DB);
        String myUid = FirebaseAuth.getInstance().getCurrentUser() != null
            ? FirebaseUtils.getCurrentUid() : null;
        final SocialSnapshot snap0 = new SocialSnapshot();
        snap0.timestamp = System.currentTimeMillis();

        // ── X ──
        db.getReference("x/users").child(partnerUid)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(DataSnapshot snap) {
                    if (getContext() == null || !snap.exists()) return;
                    String xPhoto = snap.child("photoUrl").getValue(String.class);

                    Long xF = snap.child("followerCount").getValue(Long.class);
                    long xFCount = xF != null ? xF : 0;
                    if (tvXCount != null) tvXCount.setText(formatCount(xFCount) + " Followers");
                    if (layoutXRow != null) layoutXRow.setVisibility(View.VISIBLE);
                    snap0.hasX = true; snap0.xPhoto = xPhoto; snap0.xCount = xFCount;
                    com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), snap0);

                    if (myUid != null && btnXFollow != null) {
                        db.getReference("x/followers").child(partnerUid).child(myUid)
                            .addListenerForSingleValueEvent(new ValueEventListener() {
                                @Override public void onDataChange(DataSnapshot ds) {
                                    boolean[] isF = {ds.exists() && Boolean.TRUE.equals(ds.getValue(Boolean.class))};
                                    updateXBtn(btnXFollow, isF[0]);
                                    snap0.xFollowing = isF[0];
                                    btnXFollow.setOnClickListener(v -> {
                                        isF[0] = !isF[0]; updateXBtn(btnXFollow, isF[0]);
                                        snap0.xFollowing = isF[0];
                                        if (isF[0]) {
                                            db.getReference("x/followers").child(partnerUid).child(myUid).setValue(true);
                                            db.getReference("x/following").child(myUid).child(partnerUid).setValue(true);
                                            if (tvXCount != null) bumpCount(tvXCount, 1, "Followers");
                                            snap0.xCount++;
                                        } else {
                                            db.getReference("x/followers").child(partnerUid).child(myUid).removeValue();
                                            db.getReference("x/following").child(myUid).child(partnerUid).removeValue();
                                            if (tvXCount != null) bumpCount(tvXCount, -1, "Followers");
                                            snap0.xCount--;
                                        }
                                        com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), snap0);
                                    });
                                }
                                @Override public void onCancelled(DatabaseError e) {}
                            });
                    }

                    if (btnXSheet != null) {
                        btnXSheet.setOnClickListener(v -> {
                            sheet.dismiss();
                            try {
                                Class<?> cls = Class.forName("com.callx.app.profile.XProfileSheet");
                                java.lang.reflect.Method m = cls.getMethod("showProfile",
                                    androidx.fragment.app.FragmentManager.class, String.class);
                                m.invoke(null, getParentFragmentManager(), partnerUid);
                            } catch (Exception ex) {
                                if (getContext() != null)
                                    Toast.makeText(getContext(), "X profile not available", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }
                @Override public void onCancelled(DatabaseError e) {}
            });

        // ── Reels ──
        db.getReference("reels/users").child(partnerUid)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(DataSnapshot snap) {
                    if (getContext() == null || !snap.exists()) return;
                    String thumb = snap.child("thumbUrl").getValue(String.class);
                    String photo = snap.child("photoUrl").getValue(String.class);
                    String rp    = (thumb != null && !thumb.isEmpty()) ? thumb : photo;
                    snap0.hasReels = true; snap0.reelsPhoto = rp;

                    db.getReference("reels/followers").child(partnerUid)
                        .addListenerForSingleValueEvent(new ValueEventListener() {
                            @Override public void onDataChange(DataSnapshot fSnap) {
                                long cnt = fSnap.getChildrenCount();
                                if (tvReelsCount != null) tvReelsCount.setText(formatCount(cnt) + " Followers");
                                if (layoutReelsRow != null) layoutReelsRow.setVisibility(View.VISIBLE);
                                snap0.reelsCount = cnt;
                                if (myUid != null && btnReelsFollow != null) {
                                    boolean[] isF = {fSnap.hasChild(myUid)};
                                    updateReelsBtn(btnReelsFollow, isF[0]);
                                    snap0.reelsFollowing = isF[0];
                                    btnReelsFollow.setOnClickListener(v -> {
                                        isF[0] = !isF[0]; updateReelsBtn(btnReelsFollow, isF[0]);
                                        snap0.reelsFollowing = isF[0];
                                        if (isF[0]) {
                                            db.getReference("reels/followers").child(partnerUid).child(myUid).setValue(true);
                                            db.getReference("reels/following").child(myUid).child(partnerUid).setValue(true);
                                            if (tvReelsCount != null) bumpCount(tvReelsCount, 1, "Followers");
                                            snap0.reelsCount++;
                                        } else {
                                            db.getReference("reels/followers").child(partnerUid).child(myUid).removeValue();
                                            db.getReference("reels/following").child(myUid).child(partnerUid).removeValue();
                                            if (tvReelsCount != null) bumpCount(tvReelsCount, -1, "Followers");
                                            snap0.reelsCount--;
                                        }
                                        com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), snap0);
                                    });
                                }
                                com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), snap0);
                            }
                            @Override public void onCancelled(DatabaseError e) {}
                        });

                    if (btnReelsSheet != null) {
                        btnReelsSheet.setOnClickListener(v -> {
                            sheet.dismiss();
                            if (getContext() == null) return;
                            try {
                                Class<?> cls = Class.forName("com.callx.app.profile.UserReelsActivity");
                                Intent i = new Intent(getContext(), cls);
                                i.putExtra("uid", partnerUid);
                                startActivity(i);
                            } catch (ClassNotFoundException ex) {
                                Toast.makeText(getContext(), "Reels not available", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }
                @Override public void onCancelled(DatabaseError e) {}
            });

        // ── YouTube ──
        db.getReference("youtube/channels").child(partnerUid)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(DataSnapshot snap) {
                    if (getContext() == null || !snap.exists()) return;
                    String yt = snap.child("thumbUrl").getValue(String.class);
                    String yp = snap.child("photoUrl").getValue(String.class);
                    String ya = (yt != null && !yt.isEmpty()) ? yt : yp;

                    Long subC = snap.child("subscriberCount").getValue(Long.class);
                    long subs = subC != null ? subC : 0;
                    if (tvYtCount != null) tvYtCount.setText(formatCount(subs) + " Subscribers");
                    if (layoutYtRow != null) layoutYtRow.setVisibility(View.VISIBLE);
                    snap0.hasYt = true; snap0.ytPhoto = ya; snap0.ytCount = subs;
                    com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), snap0);

                    if (myUid != null && btnYtSub != null) {
                        db.getReference("youtube/subscribers").child(partnerUid).child(myUid)
                            .addListenerForSingleValueEvent(new ValueEventListener() {
                                @Override public void onDataChange(DataSnapshot ds) {
                                    boolean[] isS = {ds.exists() && Boolean.TRUE.equals(ds.getValue(Boolean.class))};
                                    updateYtBtn(btnYtSub, isS[0]);
                                    snap0.ytSubscribed = isS[0];
                                    btnYtSub.setOnClickListener(v -> {
                                        isS[0] = !isS[0]; updateYtBtn(btnYtSub, isS[0]);
                                        snap0.ytSubscribed = isS[0];
                                        if (isS[0]) {
                                            db.getReference("youtube/subscribers").child(partnerUid).child(myUid).setValue(true);
                                            if (tvYtCount != null) bumpCount(tvYtCount, 1, "Subscribers");
                                            snap0.ytCount++;
                                        } else {
                                            db.getReference("youtube/subscribers").child(partnerUid).child(myUid).removeValue();
                                            if (tvYtCount != null) bumpCount(tvYtCount, -1, "Subscribers");
                                            snap0.ytCount--;
                                        }
                                        com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), snap0);
                                    });
                                }
                                @Override public void onCancelled(DatabaseError e) {}
                            });
                    }

                    if (btnYoutubeSheet != null) {
                        btnYoutubeSheet.setOnClickListener(v -> {
                            sheet.dismiss();
                            if (getContext() == null) return;
                            try {
                                Class<?> cls = Class.forName("com.callx.app.channel.YouTubeChannelActivity");
                                Intent i = new Intent(getContext(), cls);
                                i.putExtra("uid", partnerUid);
                                startActivity(i);
                            } catch (ClassNotFoundException ex) {
                                Toast.makeText(getContext(), "YouTube not available", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }
                @Override public void onCancelled(DatabaseError e) {}
            });
    }

    /** Profile click-throughs (X/Reels/YouTube) — same navigation used by the
     *  live-fetch path, extracted so the cache-hit instant-paint path in
     *  {@link #loadChatSocialButtons} can wire them without waiting on network. */
    private void wireSocialClickThroughs(String partnerUid, BottomSheetDialog sheet,
            View btnXSheet, View btnReelsSheet, View btnYoutubeSheet) {
        if (btnXSheet != null) {
            btnXSheet.setOnClickListener(v -> {
                sheet.dismiss();
                try {
                    Class<?> cls = Class.forName("com.callx.app.profile.XProfileSheet");
                    java.lang.reflect.Method m = cls.getMethod("showProfile",
                        androidx.fragment.app.FragmentManager.class, String.class);
                    m.invoke(null, getParentFragmentManager(), partnerUid);
                } catch (Exception ex) {
                    if (getContext() != null)
                        Toast.makeText(getContext(), "X profile not available", Toast.LENGTH_SHORT).show();
                }
            });
        }
        if (btnReelsSheet != null) {
            btnReelsSheet.setOnClickListener(v -> {
                sheet.dismiss();
                if (getContext() == null) return;
                try {
                    Class<?> cls = Class.forName("com.callx.app.profile.UserReelsActivity");
                    Intent i = new Intent(getContext(), cls);
                    i.putExtra("uid", partnerUid);
                    startActivity(i);
                } catch (ClassNotFoundException ex) {
                    Toast.makeText(getContext(), "Reels not available", Toast.LENGTH_SHORT).show();
                }
            });
        }
        if (btnYoutubeSheet != null) {
            btnYoutubeSheet.setOnClickListener(v -> {
                sheet.dismiss();
                if (getContext() == null) return;
                try {
                    Class<?> cls = Class.forName("com.callx.app.channel.YouTubeChannelActivity");
                    Intent i = new Intent(getContext(), cls);
                    i.putExtra("uid", partnerUid);
                    startActivity(i);
                } catch (ClassNotFoundException ex) {
                    Toast.makeText(getContext(), "YouTube not available", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    /** Follow/subscribe toggle wiring for the cache-hit instant-paint path —
     *  starts from the cached follow state so the button paints correctly
     *  immediately, and still writes through to Firebase + keeps the cached
     *  {@link SocialSnapshot} in sync on every tap. */
    private void wireFollowToggles(String partnerUid, SocialSnapshot c,
            Button btnXFollow, Button btnReelsFollow, Button btnYtSub,
            TextView tvXCount, TextView tvReelsCount, TextView tvYtCount) {
        if (getContext() == null) return;
        final String DB = "https://sathix-97a76-default-rtdb.asia-southeast1.firebasedatabase.app";
        final FirebaseDatabase db = FirebaseDatabase.getInstance(DB);
        String myUid = FirebaseAuth.getInstance().getCurrentUser() != null
            ? FirebaseUtils.getCurrentUid() : null;
        if (myUid == null) return;

        if (c.hasX && btnXFollow != null) {
            btnXFollow.setOnClickListener(v -> {
                c.xFollowing = !c.xFollowing; updateXBtn(btnXFollow, c.xFollowing);
                if (c.xFollowing) {
                    db.getReference("x/followers").child(partnerUid).child(myUid).setValue(true);
                    db.getReference("x/following").child(myUid).child(partnerUid).setValue(true);
                    if (tvXCount != null) bumpCount(tvXCount, 1, "Followers");
                    c.xCount++;
                } else {
                    db.getReference("x/followers").child(partnerUid).child(myUid).removeValue();
                    db.getReference("x/following").child(myUid).child(partnerUid).removeValue();
                    if (tvXCount != null) bumpCount(tvXCount, -1, "Followers");
                    c.xCount--;
                }
                com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), c);
            });
        }
        if (c.hasReels && btnReelsFollow != null) {
            btnReelsFollow.setOnClickListener(v -> {
                c.reelsFollowing = !c.reelsFollowing; updateReelsBtn(btnReelsFollow, c.reelsFollowing);
                if (c.reelsFollowing) {
                    db.getReference("reels/followers").child(partnerUid).child(myUid).setValue(true);
                    db.getReference("reels/following").child(myUid).child(partnerUid).setValue(true);
                    if (tvReelsCount != null) bumpCount(tvReelsCount, 1, "Followers");
                    c.reelsCount++;
                } else {
                    db.getReference("reels/followers").child(partnerUid).child(myUid).removeValue();
                    db.getReference("reels/following").child(myUid).child(partnerUid).removeValue();
                    if (tvReelsCount != null) bumpCount(tvReelsCount, -1, "Followers");
                    c.reelsCount--;
                }
                com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), c);
            });
        }
        if (c.hasYt && btnYtSub != null) {
            btnYtSub.setOnClickListener(v -> {
                c.ytSubscribed = !c.ytSubscribed; updateYtBtn(btnYtSub, c.ytSubscribed);
                if (c.ytSubscribed) {
                    db.getReference("youtube/subscribers").child(partnerUid).child(myUid).setValue(true);
                    if (tvYtCount != null) bumpCount(tvYtCount, 1, "Subscribers");
                    c.ytCount++;
                } else {
                    db.getReference("youtube/subscribers").child(partnerUid).child(myUid).removeValue();
                    if (tvYtCount != null) bumpCount(tvYtCount, -1, "Subscribers");
                    c.ytCount--;
                }
                com.callx.app.cache.MemoryCache.getInstance().put(socialCacheKey(partnerUid), c);
            });
        }
    }


    // ── Button state helpers ───────────────────────────────────────────────
    private void updateXBtn(Button btn, boolean following) {
        if (btn == null) return;
        btn.setText(following ? "Following" : "Follow");
        if (following) {
            btn.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF333333));
        } else {
            com.callx.app.utils.FollowButtonStyler.applyPrimaryTint(btn);
            btn.setTextColor(com.callx.app.utils.FollowButtonStyler.textColor(btn.getContext()));
        }
    }
    private void updateReelsBtn(Button btn, boolean following) {
        if (btn == null) return;
        btn.setText(following ? "Following" : "Follow");
        if (following) {
            btn.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF555555));
        } else {
            com.callx.app.utils.FollowButtonStyler.applyPrimaryTint(btn);
            btn.setTextColor(com.callx.app.utils.FollowButtonStyler.textColor(btn.getContext()));
        }
    }
    private void updateYtBtn(Button btn, boolean subscribed) {
        if (btn == null) return;
        btn.setText(subscribed ? "Subscribed" : "Subscribe");
        btn.setBackgroundTintList(android.content.res.ColorStateList.valueOf(subscribed ? 0xFF333333 : 0xFFFF0000));
    }
    private void bumpCount(TextView tv, int delta, String label) {
        try {
            String text = tv.getText().toString().split(" ")[0].replace("K","000").replace("M","000000");
            long cur = Long.parseLong(text);
            tv.setText(formatCount(Math.max(0, cur + delta)) + " " + label);
        } catch (Exception ignored) {}
    }
    private String formatCount(long n) {
        if (n >= 1_000_000) return String.format("%.1fM", n / 1_000_000.0);
        if (n >= 1_000)     return String.format("%.1fK", n / 1_000.0);
        return String.valueOf(n);
    }

    // ── Call History Sheet ──────────────────────────────────────────────────
    private void showChatCallHistorySheet(User user) {
        if (getContext() == null || user.uid == null) return;

        BottomSheetDialog histSheet = new BottomSheetDialog(getContext(),
            com.google.android.material.R.style.Theme_Material3_Light_BottomSheetDialog);
        View sv = LayoutInflater.from(getContext())
            .inflate(R.layout.bottom_sheet_call_history, null);
        histSheet.setContentView(sv);

        CircleImageView ivAvatar = sv.findViewById(R.id.iv_history_avatar);
        TextView tvName          = sv.findViewById(R.id.tv_history_name);
        TextView tvCount         = sv.findViewById(R.id.tv_history_count);
        View btnClose            = sv.findViewById(R.id.btn_close_history);
        androidx.recyclerview.widget.RecyclerView rv = sv.findViewById(R.id.rv_call_history_sheet);
        View llEmpty             = sv.findViewById(R.id.ll_history_empty);

        tvName.setText(user.name != null ? user.name : "User");
        tvCount.setText("Loading...");

        String avatarUrl = (user.thumbUrl != null && !user.thumbUrl.isEmpty())
            ? user.thumbUrl : user.photoUrl;
        if (avatarUrl != null && !avatarUrl.isEmpty() && ivAvatar != null) {
            ChatAvatarBinder.bind(getContext(), ivAvatar, avatarUrl, user.avatarVersion,
                    R.drawable.ic_person, CALL_HISTORY_SHEET_AVATAR_TIER);
        }

        if (ivAvatar != null) {
            ivAvatar.setOnClickListener(x -> showChatAvatarZoom(ivAvatar, avatarUrl));
        }
        if (btnClose != null) {
            btnClose.setOnClickListener(x -> histSheet.dismiss());
        }

        String myUid = FirebaseAuth.getInstance().getCurrentUser() != null
            ? FirebaseUtils.getCurrentUid() : null;
        if (myUid == null) {
            tvCount.setText("0 calls");
            if (llEmpty != null) llEmpty.setVisibility(View.VISIBLE);
            histSheet.show();
            return;
        }

        // Calls saved on this phone show at once; the server answer replaces them.
        final boolean[] serverShown = {false};
        final android.content.Context app = getContext().getApplicationContext();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            final List<com.callx.app.models.CallLog> local = new ArrayList<>();
            for (com.callx.app.db.entity.CallLogEntity e : com.callx.app.db.AppDatabase.getInstance(app)
                    .callLogDao().getRecentForPartner(user.uid, CALL_PAGE)) {
                final com.callx.app.models.CallLog l = new com.callx.app.models.CallLog();
                l.id = e.id; l.partnerUid = e.partnerUid; l.partnerName = e.partnerName;
                l.partnerPhoto = e.partnerPhoto; l.direction = e.direction; l.mediaType = e.mediaType;
                l.timestamp = e.timestamp; l.duration = e.duration;
                local.add(l);
            }
            rv.post(() -> {
                if (!serverShown[0] && !local.isEmpty() && getContext() != null)
                    showCallLogs(local, false, rv, tvCount, llEmpty);
            });
        });
        loadCallHistory(myUid, user.uid, CALL_PAGE, serverShown, histSheet, rv, tvCount, llEmpty);

        histSheet.show();
    }

    private static final int CALL_PAGE = 30;

    /** limit 0 = everything; asked for only when the person scrolls past the first page. */
    private void loadCallHistory(String myUid, String partnerUid, int limit, boolean[] serverShown,
            BottomSheetDialog sheet, androidx.recyclerview.widget.RecyclerView rv,
            TextView tvCount, View llEmpty) {
        com.google.firebase.database.Query query =
                FirebaseUtils.getCallsRef(myUid).orderByChild("partnerUid").equalTo(partnerUid);
        if (limit > 0) query = query.limitToLast(limit);
        query.addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                com.callx.app.utils.AppBgExecutor.execute(() -> {   // parse and sort off the main thread
                    final List<com.callx.app.models.CallLog> logs = new ArrayList<>();
                    for (DataSnapshot c : snap.getChildren()) {
                        final com.callx.app.models.CallLog l = c.getValue(com.callx.app.models.CallLog.class);
                        if (l == null) continue;
                        if (l.id == null) l.id = c.getKey();
                        logs.add(l);
                    }
                    logs.sort((a, b) -> Long.compare(b.timestamp != null ? b.timestamp : 0,
                            a.timestamp != null ? a.timestamp : 0));
                    rv.post(() -> {
                        if (getContext() == null || !sheet.isShowing()) return;
                        serverShown[0] = true;
                        final boolean more = limit > 0 && snap.getChildrenCount() >= limit;
                        showCallLogs(logs, more, rv, tvCount, llEmpty);
                        if (!more) return;
                        rv.addOnScrollListener(new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                            @Override public void onScrolled(
                                    @androidx.annotation.NonNull androidx.recyclerview.widget.RecyclerView v,
                                    int dx, int dy) {
                                if (dy <= 0 || v.canScrollVertically(1)) return;
                                v.removeOnScrollListener(this);
                                loadCallHistory(myUid, partnerUid, 0, serverShown, sheet, rv, tvCount, llEmpty);
                            }
                        });
                    });
                });
            }
            @Override public void onCancelled(DatabaseError e) {
                if (!serverShown[0] && rv.getAdapter() == null) {
                    tvCount.setText("0 calls");
                    if (llEmpty != null) llEmpty.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    /** Same calls as far as a row shows them (ids differ between phone and server copies). */
    private static boolean sameRows(List<com.callx.app.models.CallLog> a, List<com.callx.app.models.CallLog> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            final com.callx.app.models.CallLog x = a.get(i), y = b.get(i);
            if (!java.util.Objects.equals(x.timestamp, y.timestamp)
                    || !java.util.Objects.equals(x.duration, y.duration)
                    || !java.util.Objects.equals(x.direction, y.direction)
                    || !java.util.Objects.equals(x.mediaType, y.mediaType)
                    || !java.util.Objects.equals(x.partnerUid, y.partnerUid)) return false;
        }
        return true;
    }

    private void showCallLogs(List<com.callx.app.models.CallLog> logs, boolean more,
            androidx.recyclerview.widget.RecyclerView rv, TextView tvCount, View llEmpty) {
        final int total = logs.size();
        tvCount.setText(total + (more ? "+" : "") + " call" + (total != 1 ? "s" : ""));
        rv.setVisibility(total == 0 ? View.GONE : View.VISIBLE);
        if (llEmpty != null) llEmpty.setVisibility(total == 0 ? View.VISIBLE : View.GONE);
        if (rv.getLayoutManager() == null) rv.setLayoutManager(new LinearLayoutManager(getContext()));
        if (rv.getAdapter() instanceof ChatCallHistoryAdapter
                && sameRows(((ChatCallHistoryAdapter) rv.getAdapter()).logs, logs)) return;   // nothing to redraw
        // Keep the scroll position when the full list replaces the first page.
        final android.os.Parcelable at = rv.getLayoutManager().onSaveInstanceState();
        rv.setAdapter(new ChatCallHistoryAdapter(logs));
        rv.getLayoutManager().onRestoreInstanceState(at);
    }

    // ── Inline adapter for call history sheet ──────────────────────────────
    private class ChatCallHistoryAdapter
            extends androidx.recyclerview.widget.RecyclerView.Adapter<ChatCallHistoryAdapter.VH> {

        private final List<com.callx.app.models.CallLog> logs;
        private final java.text.SimpleDateFormat fmt =
            new java.text.SimpleDateFormat("dd MMM, hh:mm a", java.util.Locale.getDefault());

        ChatCallHistoryAdapter(List<com.callx.app.models.CallLog> logs) { this.logs = logs; }

        @androidx.annotation.NonNull
        @Override
        public VH onCreateViewHolder(@androidx.annotation.NonNull android.view.ViewGroup parent, int viewType) {
            android.view.View v = android.view.LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_call_history_sheet, parent, false);
            return new VH(v);
        }

        // v1227: static tables / constants (was parseColor x2-3, toLowerCase and a new listener on EVERY bind).
        private final int C_MISSED   = 0xFFEF4444;
        private final int C_INCOMING = 0xFF22C55E;
        private final int C_OUTGOING = 0xFF5B5BF6;
        private final String[] LABEL_VOICE = {"Missed Voice", "Incoming Voice", "Outgoing Voice"};
        private final String[] LABEL_VIDEO = {"Missed Video", "Incoming Video", "Outgoing Video"};

        /** 0 = missed, 1 = incoming, 2 = outgoing — same rules as before (contains "missed" / "incoming" / "in"), no toLowerCase() alloc. */
        private int kindOf(String dir) {
            if (dir == null) return 2;
            if (containsIc(dir, "missed")) return 0;
            if (containsIc(dir, "incoming") || containsIc(dir, "in")) return 1;
            return 2;
        }

        private boolean containsIc(String s, String sub) {
            final int n = s.length() - sub.length();
            for (int i = 0; i <= n; i++) if (s.regionMatches(true, i, sub, 0, sub.length())) return true;
            return false;
        }

        @Override
        public void onBindViewHolder(@androidx.annotation.NonNull VH h, int pos) {
            final com.callx.app.models.CallLog l = logs.get(pos);
            final boolean isVideo = "video".equals(l.mediaType);
            final int kind = kindOf(l.direction);
            final int style = kind * 2 + (isVideo ? 1 : 0);

            // label / icon / tint only when the row's style actually changes
            if (style != h.style) {
                h.style = style;
                final int color = kind == 0 ? C_MISSED : kind == 1 ? C_INCOMING : C_OUTGOING;
                h.tvLabel.setText(isVideo ? LABEL_VIDEO[kind] : LABEL_VOICE[kind]);
                h.tvLabel.setTextColor(color);
                h.ivIcon.setImageResource(isVideo ? R.drawable.ic_video_call : R.drawable.ic_phone);
                h.ivIcon.setColorFilter(color);
                h.ivQuickCall.setImageResource(isVideo ? R.drawable.ic_video_call : R.drawable.ic_phone);
            }

            final Long ts = l.timestamp;
            if (ts == null || !ts.equals(h.ts)) {
                h.ts = ts;
                h.tvTime.setText(ts != null ? fmt.format(new java.util.Date(ts)) : "—");
            }

            final long dur = (l.duration != null) ? l.duration : 0L;
            if (dur != h.dur) {
                h.dur = dur;
                if (dur > 0) {
                    h.tvDuration.setText(dur >= 60 ? (dur / 60) + "m " + (dur % 60) + "s" : dur + "s");
                    h.tvDuration.setVisibility(android.view.View.VISIBLE);
                } else {
                    h.tvDuration.setVisibility(android.view.View.GONE);
                }
            }
        }

        @Override public int getItemCount() { return logs.size(); }

        class VH extends androidx.recyclerview.widget.RecyclerView.ViewHolder {
            android.widget.ImageView ivIcon, ivQuickCall;
            android.widget.TextView tvLabel, tvTime, tvDuration;
            int style = -1;
            Long ts;
            long dur = -1;
            VH(android.view.View v) {
                super(v);
                ivIcon      = v.findViewById(R.id.iv_call_type_icon);
                tvLabel     = v.findViewById(R.id.tv_call_type_label);
                tvTime      = v.findViewById(R.id.tv_call_time);
                tvDuration  = v.findViewById(R.id.tv_call_duration);
                ivQuickCall = v.findViewById(R.id.iv_quick_call);
                ivQuickCall.setColorFilter(C_OUTGOING);   // once per holder
                // listener ONCE per holder; the row is resolved by position at click time
                ivQuickCall.setOnClickListener(x -> {
                    final int p = getAdapterPosition();
                    if (p == androidx.recyclerview.widget.RecyclerView.NO_POSITION || p >= logs.size()) return;
                    final com.callx.app.models.CallLog l = logs.get(p);
                    if (l.partnerUid == null) return;
                    final android.content.Context ctx = x.getContext();
                    android.content.Intent i = new android.content.Intent()
                        .setClassName(ctx.getPackageName(), "com.callx.app.call.CallActivity");
                    i.putExtra("partnerUid",  l.partnerUid);
                    i.putExtra("partnerName", l.partnerName != null ? l.partnerName : "");
                    i.putExtra("isCaller", true);
                    i.putExtra("video", "video".equals(l.mediaType));
                    ctx.startActivity(i);
                });
            }
        }
    }

    // ── Avatar Zoom ────────────────────────────────────────────────────────
    private void showChatAvatarZoom(android.view.View sourceView, String photoUrl) {
        if (getContext() == null) return;
        com.callx.app.utils.DialogFullscreenHelper.showAvatarZoom(
            getContext(), sourceView, photoUrl, R.drawable.ic_person, R.drawable.ic_close);
    }
}
