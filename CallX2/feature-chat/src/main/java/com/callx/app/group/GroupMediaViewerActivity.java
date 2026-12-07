package com.callx.app.group;

import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.chat.R;
import com.callx.app.media.GroupSharedMediaSource;
import com.callx.app.media.MediaThumbAdapter;
import com.callx.app.media.SharedMediaItem;
import com.google.android.material.tabs.TabLayout;

/**
 * GroupMediaViewerActivity — View all shared media (photos, videos, files) in a group.
 *
 * v2 (perf + correctness):
 *  - Data comes from {@link GroupSharedMediaSource}: instant Room paint, one-shot Firebase
 *    reconcile. Deleted / delete-for-me / view-once media never show.
 *  - No always-on Firebase listeners: the old code attached a NEW addValueEventListener on every
 *    tab switch and never removed any (removeEventListener was called on the wrong ref).
 *  - Files tab used to fetch the last 100 messages of ANY type and filter in Java (old files
 *    missed); it now queries file/document/pdf directly.
 *  - Shows all items (the shared adapter used to cap at 9) and a working empty state.
 *  - Taps open MediaViewerActivity with swipe-gallery (GroupMediaOpener).
 */
public class GroupMediaViewerActivity extends AppCompatActivity {

    public static final String EXTRA_GROUP_ID   = "groupId";
    public static final String EXTRA_GROUP_NAME = "groupName";

    private static final int MAX_ITEMS = 300;

    private Toolbar toolbar;
    private TextView tvTitle;
    private TabLayout tabMedia;
    private RecyclerView rvMedia;
    private ImageView ivNoMedia;
    private TextView tvNoMedia;
    private View emptyState;

    private String groupId, groupName;
    private int currentTab = GroupSharedMediaSource.TAB_PHOTOS;

    private MediaThumbAdapter mediaAdapter;
    private GroupSharedMediaSource mediaSource;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_group_media_viewer);

        groupId   = getIntent().getStringExtra(EXTRA_GROUP_ID);
        groupName = getIntent().getStringExtra(EXTRA_GROUP_NAME);

        if (groupId == null) {
            finish();
            return;
        }

        bindViews();
        setupToolbar();
        setupMediaRecycler();
        setupMediaTabs();

        mediaSource = new GroupSharedMediaSource(this, this, groupId, MAX_ITEMS, this::onItems);
        mediaSource.setTab(currentTab);
    }

    @Override
    protected void onDestroy() {
        if (mediaSource != null) mediaSource.destroy();
        super.onDestroy();
    }

    private void bindViews() {
        toolbar   = findViewById(R.id.toolbar);
        tvTitle   = findViewById(R.id.tv_title);
        tabMedia  = findViewById(R.id.tab_media);
        rvMedia   = findViewById(R.id.rv_media);
        ivNoMedia = findViewById(R.id.iv_no_media);
        tvNoMedia = findViewById(R.id.tv_no_media);
        // The empty-state container is the (initially gone) parent of the icon + text. The old code
        // toggled only the children, so the empty state could never appear.
        emptyState = (View) ivNoMedia.getParent();
    }

    private void setupToolbar() {
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle("");
        }
        tvTitle.setText("Shared Media");
        toolbar.setNavigationOnClickListener(v -> finish());
    }

    private void setupMediaTabs() {
        tabMedia.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) {
                currentTab = tab.getPosition();
                if (mediaSource != null) mediaSource.setTab(currentTab);
            }
            @Override public void onTabUnselected(TabLayout.Tab tab) {}
            @Override public void onTabReselected(TabLayout.Tab tab) {}
        });
    }

    private void setupMediaRecycler() {
        mediaAdapter = new MediaThumbAdapter(Integer.MAX_VALUE, this::openItem);
        GridLayoutManager glm = new GridLayoutManager(this, 3);
        rvMedia.setLayoutManager(glm);
        rvMedia.setHasFixedSize(true);
        rvMedia.setItemViewCacheSize(12);
        rvMedia.setItemAnimator(null);
        rvMedia.setAdapter(mediaAdapter);
    }

    private void onItems(java.util.List<SharedMediaItem> items) {
        mediaAdapter.submit(items);
        boolean empty = items.isEmpty();
        rvMedia.setVisibility(empty ? View.GONE : View.VISIBLE);
        emptyState.setVisibility(empty ? View.VISIBLE : View.GONE);
        ivNoMedia.setVisibility(empty ? View.VISIBLE : View.GONE);
        tvNoMedia.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            String what = currentTab == GroupSharedMediaSource.TAB_VIDEOS ? "videos"
                    : currentTab == GroupSharedMediaSource.TAB_FILES ? "files" : "photos";
            tvNoMedia.setText("No " + what + " shared yet");
        }
    }

    private void openItem(SharedMediaItem item) {
        com.callx.app.media.GroupMediaOpener.open(this, groupId, item);
    }
}
