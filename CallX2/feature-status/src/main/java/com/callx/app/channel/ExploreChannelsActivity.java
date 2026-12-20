package com.callx.app.channel;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.db.entity.ChannelEntity;
import com.callx.app.status.R;
import com.callx.app.viewmodel.ChannelViewModel;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.slider.RangeSlider;
import com.google.android.material.textfield.TextInputEditText;
import de.hdodenhof.circleimageview.CircleImageView;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ExploreChannelsActivity — WhatsApp-level channel discovery screen (v5).
 *
 * v5 additions:
 *   ✓ NEW: Verified filter chip — show only verified channels (has verified badge)
 *   ✓ NEW: Follower-range filter — RangeSlider to filter by min–max follower count
 *   ✓ NEW: Near Me / Local filter chip — shows channels tagged with user's region
 *   ✓ Existing: Category chips, search by name, trending, new channels
 *   ✓ Follow / Unfollow in-list button
 *   ✓ Tapping a row opens ChannelViewerActivity
 *   ✓ Follower count formatted with K/M shorthand
 *   ✓ Verified badge icon shown on verified channels
 */
public class ExploreChannelsActivity extends AppCompatActivity {

    private static final long SEARCH_DEBOUNCE_MS = 250L;

    private ChannelViewModel viewModel;
    private ExploreAdapter   adapter;
    private final List<ChannelEntity> allChannels   = new ArrayList<>();
    private final List<ChannelEntity> searchResults = new ArrayList<>();
    /** Optimistic Follow/Following state until Room re-emits the real value. */
    private final Map<String, Boolean> followOverride = new HashMap<>();

    // v1475: filtering runs off the main thread; stale results are dropped via generation counter.
    private final ExecutorService filterExec = Executors.newSingleThreadExecutor();
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private int  filterGen = 0;
    private long lastListSignature = Long.MIN_VALUE;
    private Runnable searchRunnable;

    // Active filters
    private String  activeCategory  = "All";
    private String  searchQuery     = "";
    private boolean filterVerified  = false;
    private long    minFollowers    = 0;
    private long    maxFollowers    = Long.MAX_VALUE;
    private boolean filterLocal     = false;

    // UI
    private TextInputEditText etSearch;
    private RangeSlider       rangeFollowers;
    private TextView          tvFollowerRange;
    private Chip              chipVerified, chipLocal;
    private View              layoutAdvancedFilters;
    private View              emptyState;
    private View              btnToggleFilters;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_explore_channels);

        viewModel = new ViewModelProvider(this).get(ChannelViewModel.class);
        searchRunnable = () -> {
            applyFilters();
            if (!searchQuery.isEmpty()) viewModel.searchChannels(searchQuery);
        };

        Toolbar toolbar = findViewById(R.id.toolbar_explore);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle("Explore channels");
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        etSearch              = findViewById(R.id.et_explore_search);
        rangeFollowers        = findViewById(R.id.range_follower_count);
        tvFollowerRange       = findViewById(R.id.tv_follower_range_label);
        chipVerified          = findViewById(R.id.chip_verified_only);
        chipLocal             = findViewById(R.id.chip_local);
        layoutAdvancedFilters = findViewById(R.id.layout_advanced_filters);
        btnToggleFilters      = findViewById(R.id.btn_toggle_filters);

        // Category chips
        ChipGroup cgCategories = findViewById(R.id.chip_group_categories);
        String[] categories = {"All","News","Entertainment","Sports","Tech","Education",
                               "Music","Art","Health","Food","Travel","Business","Gaming","Local"};
        if (cgCategories != null) {
            for (String cat : categories) {
                Chip chip = new Chip(this);
                chip.setText(cat);
                chip.setCheckable(true);
                chip.setChecked("All".equals(cat));
                chip.setOnCheckedChangeListener((btn, checked) -> {
                    if (checked) { activeCategory = cat; applyFilters(); }
                });
                cgCategories.addView(chip);
            }
        }

        if (chipVerified != null) {
            chipVerified.setOnCheckedChangeListener((btn, checked) -> { filterVerified = checked; applyFilters(); });
        }
        if (chipLocal != null) {
            chipLocal.setOnCheckedChangeListener((btn, checked) -> { filterLocal = checked; applyFilters(); });
        }

        // Follower range slider: label updates live, list filters only when the finger lifts.
        if (rangeFollowers != null) {
            rangeFollowers.setValueFrom(0f);
            rangeFollowers.setValueTo(1_000_000f);
            rangeFollowers.setValues(0f, 1_000_000f);
            rangeFollowers.addOnChangeListener((slider, value, fromUser) -> {
                readSliderValues(slider);
                updateFollowerRangeLabel();
                if (!fromUser) applyFilters();
            });
            rangeFollowers.addOnSliderTouchListener(new RangeSlider.OnSliderTouchListener() {
                @Override public void onStartTrackingTouch(@NonNull RangeSlider slider) {}
                @Override public void onStopTrackingTouch(@NonNull RangeSlider slider) {
                    readSliderValues(slider);
                    applyFilters();
                }
            });
        }

        if (btnToggleFilters != null) {
            btnToggleFilters.setOnClickListener(v -> {
                if (layoutAdvancedFilters != null) {
                    boolean visible = layoutAdvancedFilters.getVisibility() == View.VISIBLE;
                    layoutAdvancedFilters.setVisibility(visible ? View.GONE : View.VISIBLE);
                }
            });
        }

        // Search (debounced)
        if (etSearch != null) {
            etSearch.setOnEditorActionListener((tv, actionId, ev) -> {
                android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                    getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(tv.getWindowToken(), 0);
                return true;
            });
            etSearch.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                    searchQuery = s.toString().trim().toLowerCase();
                    uiHandler.removeCallbacks(searchRunnable);
                    uiHandler.postDelayed(searchRunnable, SEARCH_DEBOUNCE_MS);
                }
            });
        }

        View fab = findViewById(R.id.fab_create_channel);
        if (fab != null) fab.setOnClickListener(v ->
            startActivity(new Intent(this, CreateChannelActivity.class)));
        emptyState = findViewById(R.id.layout_explore_empty);

        RecyclerView rv = findViewById(R.id.rv_explore_channels);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setHasFixedSize(true);
        rv.setItemViewCacheSize(12);
        adapter = new ExploreAdapter();
        rv.setAdapter(adapter);

        viewModel.refreshExplore();   // throttled (5 min) inside the ViewModel
        viewModel.exploreChannels.observe(this, channels -> {
            long sig = signatureOf(channels);
            if (sig == lastListSignature) return;      // table touched, nothing Explore shows changed
            lastListSignature = sig;
            allChannels.clear();
            if (channels != null) allChannels.addAll(channels);
            followOverride.clear();                    // Room now holds the real follow state
            applyFilters();
        });

        viewModel.channelSearchResults.observe(this, channels -> {
            searchResults.clear();
            if (channels != null) searchResults.addAll(channels);
            if (!searchQuery.isEmpty()) applyFilters();
        });

        viewModel.toastMessage.observe(this, msg -> {
            if (msg != null && !msg.isEmpty()) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        });
    }

    @Override protected void onDestroy() {
        uiHandler.removeCallbacksAndMessages(null);
        filterExec.shutdownNow();
        super.onDestroy();
    }

    private void readSliderValues(RangeSlider slider) {
        List<Float> vals = slider.getValues();
        minFollowers = vals.get(0).longValue();
        float hi = vals.get(1);
        maxFollowers = hi >= slider.getValueTo() ? Long.MAX_VALUE : (long) hi;
    }

    /** Cheap hash of only what a row displays, so unrelated table writes don't re-filter / rebind. */
    private static long signatureOf(List<ChannelEntity> list) {
        if (list == null) return 0L;
        long h = 1125899906842597L;
        for (ChannelEntity c : list) {
            h = 31 * h + (c.id != null ? c.id.hashCode() : 0);
            h = 31 * h + (c.name != null ? c.name.hashCode() : 0);
            h = 31 * h + (c.description != null ? c.description.hashCode() : 0);
            h = 31 * h + (c.iconUrl != null ? c.iconUrl.hashCode() : 0);
            h = 31 * h + (c.category != null ? c.category.hashCode() : 0);
            h = 31 * h + c.followers;
            h = 31 * h + ((c.isFollowed ? 1 : 0) | (c.verified || c.isVerified ? 2 : 0) | (c.isPrivate ? 4 : 0));
        }
        return h;
    }

    private void applyFilters() {
        final boolean useSearchRows = !searchQuery.isEmpty() && !searchResults.isEmpty();
        final List<ChannelEntity> base = new ArrayList<>(useSearchRows ? searchResults : allChannels);
        final String  cat = activeCategory, q = searchQuery;
        final boolean ver = filterVerified, loc = filterLocal;
        final long    mn  = minFollowers,   mx = maxFollowers;
        final int     gen = ++filterGen;
        try {
            filterExec.execute(() -> {
                List<ChannelEntity> out = new ArrayList<>(base.size());
                for (ChannelEntity ch : base) {
                    if (ch.isPrivate) continue;   // invite-only: never listed in Explore
                    if (!"All".equals(cat) && !cat.equals(ch.category)) continue;
                    if (!q.isEmpty() && (ch.name == null || !ch.name.toLowerCase().contains(q))) continue;
                    if (ver && !(ch.verified || ch.isVerified)) continue;
                    if (ch.followers < mn || ch.followers > mx) continue;
                    if (loc && !"Local".equalsIgnoreCase(ch.category)) continue;
                    out.add(ch);
                }
                runOnUiThread(() -> {
                    if (gen != filterGen || isFinishing() || isDestroyed()) return;
                    adapter.submitList(out);
                    if (emptyState != null) emptyState.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { /* activity destroyed */ }
    }

    private void updateFollowerRangeLabel() {
        if (tvFollowerRange == null) return;
        tvFollowerRange.setText("Followers: " + formatCompact(minFollowers)
            + " – " + (maxFollowers == Long.MAX_VALUE ? "1M+" : formatCompact(maxFollowers)));
    }

    private String formatCompact(long n) {
        if (n >= 1_000_000L) return String.format("%.0fM", n / 1_000_000.0);
        if (n >= 1_000L)     return String.format("%.0fK", n / 1_000.0);
        return String.valueOf(n);
    }

    // ── ExploreAdapter (ListAdapter + DiffUtil: only changed rows rebind) ──

    private static final DiffUtil.ItemCallback<ChannelEntity> DIFF = new DiffUtil.ItemCallback<ChannelEntity>() {
        @Override public boolean areItemsTheSame(@NonNull ChannelEntity a, @NonNull ChannelEntity b) {
            return a.id.equals(b.id);
        }
        @Override public boolean areContentsTheSame(@NonNull ChannelEntity a, @NonNull ChannelEntity b) {
            return a.followers == b.followers && a.isFollowed == b.isFollowed
                && (a.verified || a.isVerified) == (b.verified || b.isVerified)
                && Objects.equals(a.name, b.name) && Objects.equals(a.description, b.description)
                && Objects.equals(a.iconUrl, b.iconUrl) && Objects.equals(a.category, b.category);
        }
    };

    class ExploreAdapter extends ListAdapter<ChannelEntity, ExploreAdapter.VH> {
        ExploreAdapter() { super(DIFF); setHasStableIds(true); }

        @Override public long getItemId(int position) { return getItem(position).id.hashCode(); }

        @NonNull @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new VH(LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_explore_channel, parent, false));
        }

        @Override public void onBindViewHolder(@NonNull VH h, int pos) {
            ChannelEntity ch = getItem(pos);
            if (h.tvName     != null) h.tvName.setText(ch.name != null ? ch.name : "");
            if (h.tvDesc     != null) h.tvDesc.setText(ch.description != null ? ch.description : "");
            if (h.tvFollowers!= null) h.tvFollowers.setText(formatCompact(ch.followers) + " followers");
            if (h.tvCategory != null) h.tvCategory.setText(ch.category != null ? ch.category : "");
            if (h.ivVerified != null) h.ivVerified.setVisibility((ch.verified || ch.isVerified) ? View.VISIBLE : View.GONE);
            if (h.ivIcon != null && ch.iconUrl != null && !ch.iconUrl.isEmpty())
                com.callx.app.cache.ChannelAvatarBinder.bind(h.ivIcon.getContext(), h.ivIcon, ch.iconUrl,
                        com.callx.app.cache.ChannelAvatarBinder.TIER_EXPLORE_ROW, R.drawable.bg_channel_avatar_default);

            if (h.btnFollow != null) {
                Boolean ov = followOverride.get(ch.id);
                boolean following = ov != null ? ov : ch.isFollowed;
                h.btnFollow.setText(following ? "Following" : "Follow");
                h.btnFollow.setOnClickListener(v -> {
                    Boolean cur = followOverride.get(ch.id);
                    boolean nowFollowing = cur != null ? cur : ch.isFollowed;
                    if (nowFollowing) viewModel.unfollowChannel(ch);
                    else              viewModel.followChannel(ch);
                    followOverride.put(ch.id, !nowFollowing);   // optimistic; cleared when Room re-emits
                    int p = h.getBindingAdapterPosition();
                    if (p != RecyclerView.NO_POSITION) notifyItemChanged(p);
                });
            }

            h.itemView.setOnClickListener(v -> {
                Intent i = new Intent(ExploreChannelsActivity.this, ChannelViewerActivity.class);
                i.putExtra(ChannelViewerActivity.EXTRA_CHANNEL_ID,   ch.id);
                i.putExtra(ChannelViewerActivity.EXTRA_CHANNEL_NAME, ch.name);
                startActivity(i);
            });
        }

        @Override public void onViewRecycled(@NonNull VH h) {
            super.onViewRecycled(h);
            if (h.ivIcon != null) com.callx.app.cache.ChannelAvatarBinder.cancel(h.ivIcon.getContext(), h.ivIcon);
        }

        class VH extends RecyclerView.ViewHolder {
            CircleImageView ivIcon;
            ImageView       ivVerified;
            TextView        tvName, tvDesc, tvFollowers, tvCategory;
            com.google.android.material.button.MaterialButton btnFollow;
            VH(View v) {
                super(v);
                ivIcon      = v.findViewById(R.id.iv_explore_channel_icon);
                ivVerified  = v.findViewById(R.id.iv_explore_verified);
                tvName      = v.findViewById(R.id.tv_explore_channel_name);
                tvDesc      = v.findViewById(R.id.tv_explore_channel_desc);
                tvFollowers = v.findViewById(R.id.tv_explore_channel_followers);
                tvCategory  = v.findViewById(R.id.tv_explore_channel_category);
                btnFollow   = v.findViewById(R.id.btn_explore_follow);
            }
        }
    }
}
