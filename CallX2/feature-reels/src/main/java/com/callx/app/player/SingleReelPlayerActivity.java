package com.callx.app.player;

import com.callx.app.feed.ReelsFragment;
import com.callx.app.profile.UserReelsActivity;
import com.callx.app.library.SavedReelsActivity;
import com.callx.app.camera.ReelCameraActivity;
import com.callx.app.upload.ReelUploadActivity;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;
import androidx.viewpager2.widget.ViewPager2;

import com.callx.app.reels.R;
import com.callx.app.feed.ReelsAdapter;
import com.callx.app.feed.ReelPlayerFragment;
import com.callx.app.models.ReelModel;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * SingleReelPlayerActivity — Grid se kisi specific reel ko play karna.
 *
 * Grid (UserReelsActivity, SavedReelsActivity, SearchActivity) mein
 * thumbnail tap karne par yeh activity open hoti hai.
 * User us position se scroll kar sakta hai.
 *
 * Usage (uid ke saare reels):
 *   Intent i = new Intent(context, SingleReelPlayerActivity.class);
 *   i.putExtra(EXTRA_UID, "uid123");
 *   i.putExtra(EXTRA_START_POSITION, 3);
 *   i.putExtra(EXTRA_TITLE, "John's Reels");
 *   startActivity(i);
 *
 * Usage (specific reel IDs ki list):
 *   i.putStringArrayListExtra(EXTRA_REEL_IDS, reelIdList);
 *   i.putExtra(EXTRA_START_POSITION, position);
 *   startActivity(i);
 *
 * Usage (from SoundDetailActivity's "reels using this sound" grid — shows the
 * Instagram-style "Use in Camera / Use in Video" pill at the bottom):
 *   i.putExtra(EXTRA_SHOW_SOUND_ACTIONS, true);
 *   i.putExtra(EXTRA_SOUND_ID,    soundId);
 *   i.putExtra(EXTRA_SOUND_TITLE, soundTitle);
 *   i.putExtra(EXTRA_SOUND_URL,   soundUrl);
 *
 * Features:
 *  ✅ Full-screen vertical ViewPager2 — bilkul ReelsFragment jaisa
 *  ✅ Starting position pe seedha jump karta hai
 *  ✅ Back button
 *  ✅ offscreenPageLimit=1 + ReelVideoPreloader byte-preload (same as ReelsFragment)
 *  ✅ NEW: "Use in Camera / Use in Video" pill — sirf tab dikhta hai jab yeh
 *     screen SoundDetailActivity ke reel-grid se khuli ho (Instagram jaisa
 *     "Use audio" bar), profile grid / saved / chat-bubble se nahi.
 */
public class SingleReelPlayerActivity extends AppCompatActivity {

    public static final String EXTRA_UID            = "uid";
    public static final String EXTRA_REEL_IDS       = "reel_ids";
    public static final String EXTRA_REEL_ID        = "reelId";   // single reelId (chat bubble se)
    public static final String EXTRA_START_POSITION = "start_position";
    public static final String EXTRA_TITLE          = "title";

    // ✅ NEW: only set when launched from SoundDetailActivity's reel grid
    public static final String EXTRA_SHOW_SOUND_ACTIONS = "show_sound_actions";
    public static final String EXTRA_SOUND_ID           = "sound_id";
    public static final String EXTRA_SOUND_TITLE        = "sound_title";
    public static final String EXTRA_SOUND_URL          = "sound_url";

    private ViewPager2   vpReels;
    private ReelsAdapter adapter;
    private ProgressBar  progressBar;
    // PERF: same pattern as ReelsFragment — offscreenPageLimit=1 keeps only
    // the current + next Fragment/View tree alive, but that alone would
    // silently lose the "next reel starts instantly" preload ExoPlayer used
    // to get for free from a kept-alive N+2 fragment. This preloader
    // byte-range-fetches the next videos into the shared cache instead, so
    // playback still starts instantly without keeping full Fragment trees around.
    private com.callx.app.cache.ReelVideoPreloader videoPreloader;

    private final List<ReelModel> reels = new ArrayList<>();
    private ValueEventListener    reelsListener;
    private int                   startPosition = 0;

    // ✅ NEW: sound-action bar state
    private boolean showSoundActions;
    private String  soundId, soundTitle, soundUrl;

    /**
     * Mirrors the grid's scale-up "pinch zoom" open animation (see
     * UserReelsActivity#openPlayerAt) on the way back out — a quick
     * shrink+fade instead of the default flat activity swap, so entering
     * and leaving the player feel like one continuous zoom gesture.
     */
    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(R.anim.reel_player_fade_in_fast, R.anim.reel_player_exit_scale_down);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // PERF: overdraw fix — the decor window has an opaque default
        // background (theme windowBackground) that GPU still draws behind
        // the entire PlayerView/photo hierarchy every frame, even though
        // it's never visible (root FrameLayout + PlayerView already cover
        // 100% of the screen). Killing it removes one full-screen overdraw
        // layer for free. Safe here since our own views paint the whole
        // window (root background is #000000, see fragment_reel_player.xml).
        getWindow().setBackgroundDrawable(null);
        setContentView(R.layout.activity_single_reel_player);

        vpReels     = findViewById(R.id.vp_reels);
        progressBar = findViewById(R.id.progress_bar);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        startPosition = getIntent().getIntExtra(EXTRA_START_POSITION, 0);
        String uid      = getIntent().getStringExtra(EXTRA_UID);
        ArrayList<String> reelIds = getIntent().getStringArrayListExtra(EXTRA_REEL_IDS);
        String singleReelId = getIntent().getStringExtra(EXTRA_REEL_ID);

        // ✅ NEW: sound-action bar — only present when SoundDetailActivity sent us here
        showSoundActions = getIntent().getBooleanExtra(EXTRA_SHOW_SOUND_ACTIONS, false);
        soundId    = getIntent().getStringExtra(EXTRA_SOUND_ID);
        soundTitle = getIntent().getStringExtra(EXTRA_SOUND_TITLE);
        soundUrl   = getIntent().getStringExtra(EXTRA_SOUND_URL);
        if (showSoundActions && soundId != null && !soundId.isEmpty()) {
            setupSoundActionBar();
        }

        ReelsAdapter.disableStateSaving(vpReels, getSupportFragmentManager());
        adapter = new ReelsAdapter(this);
        vpReels.setAdapter(adapter);
        // PERF: 2 → 1. offscreenPageLimit=2 kept 2 full next Fragment+View
        // trees (PlayerView, ExoPlayer, all the click listeners/Glide
        // targets) alive at all times just for this grid/single-reel
        // viewer — same fix already applied in ReelsFragment (main feed).
        // ReelVideoPreloader below replaces the byte-preload side effect
        // that offscreenPageLimit=2 used to give for free.
        vpReels.setOffscreenPageLimit(1);
        videoPreloader = new com.callx.app.cache.ReelVideoPreloader(this);

        vpReels.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int position) {
                controlPlayback(position);
            }
        });

        if (reelIds != null && !reelIds.isEmpty()) {
            // Load specific reel IDs list
            loadByReelIds(reelIds);
        } else if (singleReelId != null && !singleReelId.isEmpty()) {
            // Single reelId — chat bubble se aaya (ACTION_OPEN_REEL)
            ArrayList<String> single = new ArrayList<>();
            single.add(singleReelId);
            loadByReelIds(single);
        } else if (uid != null && !uid.isEmpty()) {
            // Load all reels by this user
            loadByUid(uid);
        } else {
            Toast.makeText(this, "No reels to show", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private void loadByUid(String uid) {
        progressBar.setVisibility(View.VISIBLE);
        reelsListener = new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot snap) {
                reels.clear();
                for (DataSnapshot s : snap.getChildren()) {
                    ReelModel reel = s.getValue(ReelModel.class);
                    if (reel == null) continue;
                    if (reel.reelId == null) reel.reelId = s.getKey();
                    reels.add(reel);
                }
                // Latest reel pehle — timestamp descending sort
                reels.sort((a, b) -> Long.compare(b.timestamp, a.timestamp));
                onReelsLoaded();
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {
                progressBar.setVisibility(View.GONE);
            }
        };
        FirebaseUtils.getReelsRef()
            .orderByChild("uid").equalTo(uid)
            .addListenerForSingleValueEvent(reelsListener);
    }

    /**
     * PERF (Instagram-style instant open): resolves every reelId against the
     * shared {@link com.callx.app.cache.ReelModelCache} FIRST — HomeFragment
     * primes that cache with the exact objects backing whatever row/feed the
     * user tapped from (see {@code openReelWithContext()}), so in the common
     * case ("tap a reel I'm already looking at in a feed") every single id
     * is a cache hit and this method never touches the network at all: no
     * spinner, no round-trip, {@link #onReelsLoaded()} runs on the very next
     * frame. Only ids that genuinely miss the cache (deep links, cold start,
     * a reel that scrolled out of the feed's own trim window — see
     * ReelModelCache's size cap) fall back to a Firebase read, and those are
     * fired in "closest-to-start-position-first" order so if the user is
     * impatient and the miss count is small, the reel they're about to look
     * at resolves before the ones at the far edges of the list.
     */
    private void loadByReelIds(List<String> reelIds) {
        final int total = reelIds.size();
        final ReelModel[] tempReels = new ReelModel[total];
        com.callx.app.cache.ReelModelCache modelCache =
            com.callx.app.cache.ReelModelCache.getInstance();

        List<Integer> missIndices = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            ReelModel cached = modelCache.get(reelIds.get(i));
            if (cached != null) {
                tempReels[i] = cached;
            } else {
                missIndices.add(i);
            }
        }

        if (missIndices.isEmpty()) {
            // 100% cache hit — no network, no spinner. Instant.
            reels.clear();
            for (ReelModel r : tempReels) if (r != null) reels.add(r);
            onReelsLoaded();
            return;
        }

        // Partial/no hit — fetch only the misses, closest to startPosition first.
        progressBar.setVisibility(View.VISIBLE);
        Collections.sort(missIndices, (a, b) ->
            Integer.compare(Math.abs(a - startPosition), Math.abs(b - startPosition)));

        final int missTotal = missIndices.size();
        final int[] loaded = {0};
        for (int idx : missIndices) {
            String reelId = reelIds.get(idx);
            FirebaseUtils.getReelsRef().child(reelId)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(@NonNull DataSnapshot snap) {
                        if (isFinishing() || isDestroyed()) return;
                        ReelModel reel = snap.getValue(ReelModel.class);
                        if (reel != null) {
                            if (reel.reelId == null) reel.reelId = snap.getKey();
                            tempReels[idx] = reel;
                            modelCache.put(reel); // ✅ fill the cache so next time this is a hit too
                        }
                        loaded[0]++;
                        if (loaded[0] >= missTotal) {
                            reels.clear();
                            for (ReelModel r : tempReels) {
                                if (r != null) reels.add(r);
                            }
                            onReelsLoaded();
                        }
                    }
                    @Override public void onCancelled(@NonNull DatabaseError e) {
                        loaded[0]++;
                        if (loaded[0] >= missTotal) {
                            reels.clear();
                            for (ReelModel r : tempReels) {
                                if (r != null) reels.add(r);
                            }
                            onReelsLoaded();
                        }
                    }
                });
        }
    }

    private void onReelsLoaded() {
        if (isFinishing() || isDestroyed()) return;
        progressBar.setVisibility(View.GONE);
        if (reels.isEmpty()) { finish(); return; }

        adapter.setReels(reels);

        // Jump to start position
        int safePos = Math.min(startPosition, reels.size() - 1);
        if (safePos > 0) {
            vpReels.setCurrentItem(safePos, false);
        }
        // ROOT FIX: calling controlPlayback() synchronously right here was too
        // early — adapter.setReels() only *schedules* fragment creation via
        // notifyDataSetChanged(); the FragmentStateAdapter hasn't actually
        // attached the ReelPlayerFragment to the FragmentManager yet, so
        // findFragmentByTag() returned null and setUserVisibleHint(true) never
        // ran, which meant ExoPlayer was prepared but player.play() never got
        // called — the reel sat there paused. Posting defers this one frame,
        // after layout/attach has happened, so the fragment actually exists.
        vpReels.post(() -> {
            if (!isFinishing() && !isDestroyed()) controlPlayback(safePos);
        });
    }

    private void controlPlayback(int activePos) {
        for (int i = 0; i < adapter.getItemCount(); i++) {
            Fragment f = getSupportFragmentManager()
                .findFragmentByTag("f" + adapter.getItemId(i));
            if (f instanceof ReelPlayerFragment) {
                ((ReelPlayerFragment) f).setUserVisibleHint(i == activePos);
            }
        }
        // PERF: kicks off byte-range preload of the next reels (see field
        // comment) — replaces the preload effect lost when offscreenPageLimit
        // dropped from 2 to 1.
        if (videoPreloader != null) videoPreloader.preloadFrom(reels, activePos);
    }

    /** Called by ReelPlayerFragment when video ends */
    public void advanceToNext() {
        if (vpReels == null) return;
        int next = vpReels.getCurrentItem() + 1;
        if (next < adapter.getItemCount()) vpReels.setCurrentItem(next, true);
    }

    @Override
    protected void onPause() {
        for (int i = 0; i < adapter.getItemCount(); i++) {
            Fragment f = getSupportFragmentManager()
                .findFragmentByTag("f" + adapter.getItemId(i));
            if (f instanceof ReelPlayerFragment) {
                ((ReelPlayerFragment) f).setUserVisibleHint(false);
            }
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (vpReels != null) controlPlayback(vpReels.getCurrentItem());
    }

    @Override
    protected void onDestroy() {
        if (reelsListener != null) FirebaseUtils.getReelsRef().removeEventListener(reelsListener);
        if (videoPreloader != null) videoPreloader.cancelAll(); // stop in-flight next-reel preloads
        super.onDestroy();
    }

    // ── ✅ NEW: "Use in Camera / Use in Video" pill ─────────────────────────
    // Instagram jaisa "Use audio" bar — yahan ek pill ke andar do overlapping
    // action zones hain (thin divider se split), taaki chota footprint rahe.
    // Sirf tab dikhta hai jab is screen ko SoundDetailActivity ke reel-grid
    // se kholaa gaya ho (EXTRA_SHOW_SOUND_ACTIONS), profile/saved/chat-bubble
    // grids se nahi — waisa hi jaisa Instagram sirf sound page ke andar se
    // reel play karne par dikhata hai.
    private void setupSoundActionBar() {
        View root = vpReels != null ? (View) vpReels.getParent() : null;
        if (!(root instanceof FrameLayout)) return;
        FrameLayout container = (FrameLayout) root;
        float dp = getResources().getDisplayMetrics().density;

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);

        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Color.WHITE);
        pillBg.setCornerRadius(999f * dp);
        pill.setBackground(pillBg);
        pill.setElevation(6f * dp);

        TextView tvCamera = mkSoundActionHalf("Use in Camera");
        TextView tvVideo  = mkSoundActionHalf("Use in Video");

        View divider = new View(this);
        LinearLayout.LayoutParams divLp =
            new LinearLayout.LayoutParams((int)(1*dp), (int)(24*dp));
        divider.setBackgroundColor(0x33000000);

        tvCamera.setOnClickListener(v -> {
            Intent i = new Intent(SingleReelPlayerActivity.this, ReelCameraActivity.class);
            i.putExtra("selected_sound_id",       soundId);
            i.putExtra("selected_sound_title",     soundTitle);
            i.putExtra("selected_sound_url",       soundUrl);
            i.putExtra("replace_audio_with_sound", true);
            startActivity(i);
        });
        tvVideo.setOnClickListener(v -> {
            Intent i = new Intent(SingleReelPlayerActivity.this, ReelUploadActivity.class);
            i.putExtra("selected_sound_id",    soundId);
            i.putExtra("selected_sound_title", soundTitle);
            i.putExtra("selected_sound_url",   soundUrl);
            startActivity(i);
        });

        pill.addView(tvCamera);
        pill.addView(divider, divLp);
        pill.addView(tvVideo);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = (int) (28 * dp);
        container.addView(pill, lp);
    }

    private TextView mkSoundActionHalf(String label) {
        float dp = getResources().getDisplayMetrics().density;
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(13f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding((int)(18*dp), (int)(12*dp), (int)(18*dp), (int)(12*dp));
        tv.setBackground(androidx.core.content.ContextCompat.getDrawable(this, resolveRippleRes()));
        return tv;
    }

    /** Resolves the theme's borderless ripple drawable resource id. */
    private int resolveRippleRes() {
        android.util.TypedValue outValue = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outValue, true);
        return outValue.resourceId;
    }
}
