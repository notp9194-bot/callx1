package com.callx.app.official;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;
import com.bumptech.glide.Glide;
import com.callx.app.lock.ChatLockGate;
import java.util.*;

/** Read-only chat: only the server can post here. */
public class OfficialChatActivity extends AppCompatActivity {
    public static final String EXTRA_SEARCH = "search";
    private final List<OfficialStore.Msg> all = new ArrayList<>();
    private final OfficialStore.Listener listener = this::onMessages;
    private String newestId = "";
    private FrameLayout frame;
    private boolean gated;   // lock overlay is up
    private final Adapter adapter = new Adapter();
    private OfficialStore store;
    private RecyclerView list;
    private EditText search;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getSupportActionBar() != null) getSupportActionBar().hide();
        int p = OfficialUi.dp(this, 12);
        frame = new FrameLayout(this);
        frame.setFitsSystemWindows(true);
        frame.setBackgroundColor(OfficialUi.color(this, android.R.attr.colorBackground));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(p, p, p, p);
        TextView back = OfficialUi.text(this, "←", 24, false);
        back.setPadding(0, 0, p, 0);
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        bar.addView(OfficialUi.avatar(this, 40), OfficialUi.dp(this, 40), OfficialUi.dp(this, 40));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(p, 0, 0, 0);
        names.addView(OfficialUi.text(this, OfficialStore.NAME + " ✔", 17, false));
        names.addView(OfficialUi.text(this, "Official CallX Account", 13, true));
        names.setOnClickListener(v -> startActivity(new Intent(this, OfficialInfoActivity.class)));
        bar.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(bar);

        search = new EditText(this);
        search.setHint("Search messages");
        search.setSingleLine(true);
        search.setVisibility(getIntent().getBooleanExtra(EXTRA_SEARCH, false) ? View.VISIBLE : View.GONE);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                if (s.length() > 0 && store != null) store.loadForSearch();
                filter(false);
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        root.addView(search);

        list = new RecyclerView(this);
        LinearLayoutManager lm = new LinearLayoutManager(this);
        lm.setStackFromEnd(true);
        list.setLayoutManager(lm);
        list.setAdapter(adapter);
        list.setItemAnimator(null);
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (dy < 0 && store != null && store.hasMore() && lm.findFirstVisibleItemPosition() <= 2) {
                    store.loadOlder();
                }
            }
        });
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

        TextView footer = OfficialUi.text(this, "Only CallX can send messages", 14, true);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(p, p, p, p);
        root.addView(footer);

        frame.addView(root);
        setContentView(frame);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!gated) {   // before subscribe, which may deliver at once
            gated = ChatLockGate.attachIfLocked(this, frame, OfficialStore.CHAT_ID, OfficialStore.NAME,
                    new ChatLockGate.UnlockCallback() {
                        @Override public void onUnlocked() { gated = false; markRead(); }
                        @Override public void onCancelled() { finish(); }
                    });
        }
        store = OfficialStore.get();
        store.subscribe(listener);
        if (search.getVisibility() == View.VISIBLE) store.loadForSearch();
    }

    @Override protected void onStop() {
        store.unsubscribe(listener);
        store.resetLimit();
        if (!isChangingConfigurations()) ChatLockGate.onHostStopped(OfficialStore.CHAT_ID);
        super.onStop();
    }

    private void onMessages(List<OfficialStore.Msg> messages) {
        all.clear();
        all.addAll(messages);
        OfficialStore.Msg last = all.isEmpty() ? null : all.get(all.size() - 1);
        // Jump down only for a new message, not when older pages arrive.
        boolean newest = last != null && !last.id.equals(newestId);
        if (last != null) {
            newestId = last.id;
        }
        markRead();
        filter(newest);
    }

    private void markRead() {
        if (gated || all.isEmpty()) return;
        OfficialStore.prefs(this).edit().putLong("lastRead", all.get(all.size() - 1).createdAt).apply();
    }

    private void filter(boolean toBottom) {
        String q = search.getText().toString().trim().toLowerCase(Locale.getDefault());
        java.text.DateFormat format = DateFormat.getMediumDateFormat(this);
        List<Row> rows = new ArrayList<>();
        String previous = "";
        for (OfficialStore.Msg m : all) {
            if (!q.isEmpty() && !(m.title + " " + m.body).toLowerCase(Locale.getDefault()).contains(q)) continue;
            String day = format.format(new Date(m.createdAt));
            rows.add(new Row(m, day, !day.equals(previous)));
            previous = day;
        }
        adapter.submitList(rows, () -> {
            if (toBottom && !rows.isEmpty()) list.scrollToPosition(rows.size() - 1);
        });
    }

    /** Date header is part of the item, so DiffUtil rebinds it when older messages arrive. */
    private static final class Row {
        final OfficialStore.Msg msg;
        final String day;
        final boolean newDay;

        Row(OfficialStore.Msg msg, String day, boolean newDay) {
            this.msg = msg;
            this.day = day;
            this.newDay = newDay;
        }
    }

    private static final DiffUtil.ItemCallback<Row> DIFF = new DiffUtil.ItemCallback<Row>() {
        @Override public boolean areItemsTheSame(@NonNull Row a, @NonNull Row b) {
            return a.msg.id.equals(b.msg.id);
        }
        @Override public boolean areContentsTheSame(@NonNull Row a, @NonNull Row b) {
            return a.newDay == b.newDay && a.day.equals(b.day) && a.msg.sameAs(b.msg);
        }
    };

    private void open(String url) {
        String scheme = Uri.parse(url).getScheme();
        if (!"https".equalsIgnoreCase(scheme)) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show();
        }
    }

    private static final class Holder extends RecyclerView.ViewHolder {
        TextView day, title, body, meta, button;
        FrameLayout media;
        ImageView image;
        TextView play;
        Holder(View v) { super(v); }
    }

    private final class Adapter extends ListAdapter<Row, Holder> {
        Adapter() { super(DIFF); }

        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            android.content.Context c = parent.getContext();
            int p = OfficialUi.dp(c, 10);
            LinearLayout outer = new LinearLayout(c);
            outer.setOrientation(LinearLayout.VERTICAL);
            outer.setPadding(p, p / 2, OfficialUi.dp(c, 48), p / 2);
            outer.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            Holder h = new Holder(outer);
            h.day = OfficialUi.text(c, "", 12, true);
            h.day.setGravity(Gravity.CENTER);
            h.day.setPadding(0, p, 0, p);
            outer.addView(h.day, -1, -2);
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(p, p, p, p);
            card.setBackground(OfficialUi.round(0x22808080, OfficialUi.dp(c, 14)));
            h.media = new FrameLayout(c);
            h.image = new ImageView(c);
            h.image.setBackgroundColor(0x22808080);
            h.image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            h.media.addView(h.image, -1, -1);
            h.play = OfficialUi.text(c, "▶", 40, false);
            h.play.setTextColor(0xFFFFFFFF);
            h.play.setShadowLayer(8, 0, 0, 0xFF000000);
            h.media.addView(h.play, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
            card.addView(h.media, -1, OfficialUi.dp(c, 220));
            h.title = OfficialUi.text(c, "", 16, false);
            h.title.setTypeface(null, android.graphics.Typeface.BOLD);
            h.title.setPadding(0, p / 2, 0, p / 2);
            h.body = OfficialUi.text(c, "", 15, false);
            h.meta = OfficialUi.text(c, "", 12, true);
            h.meta.setGravity(Gravity.END);
            h.button = OfficialUi.text(c, "", 15, false);
            h.button.setTextColor(OfficialUi.BRAND);
            h.button.setGravity(Gravity.CENTER);
            h.button.setPadding(p, p, p, p);
            card.addView(h.title);
            card.addView(h.body);
            card.addView(h.meta, -1, -2);
            card.addView(h.button, -1, -2);
            outer.addView(card, -1, -2);
            return h;
        }

        @Override public void onBindViewHolder(@NonNull Holder h, int position) {
            Row row = getItem(position);
            OfficialStore.Msg m = row.msg;
            android.content.Context c = h.itemView.getContext();
            h.day.setText(row.day);
            h.day.setVisibility(row.newDay ? View.VISIBLE : View.GONE);
            h.title.setText(m.title);
            h.body.setText(m.body);
            String clock = DateFormat.getTimeFormat(c).format(new Date(m.createdAt));
            h.meta.setText(m.duration > 0 ? DateUtils.formatElapsedTime(m.duration) + "  •  " + clock : clock);
            boolean video = "video".equals(m.mediaType);
            h.media.setVisibility(m.mediaUrl.isEmpty() ? View.GONE : View.VISIBLE);
            h.play.setVisibility(video ? View.VISIBLE : View.GONE);
            if (m.mediaUrl.isEmpty()) {
                Glide.with(h.image).clear(h.image);
            } else {
                Glide.with(h.image).load(OfficialUi.sized(m.mediaUrl, video)).into(h.image);
            }
            h.media.setOnClickListener(v -> open(m.mediaUrl));
            h.button.setText(m.buttonText);
            h.button.setVisibility(m.buttonText.isEmpty() || m.buttonLink.isEmpty() ? View.GONE : View.VISIBLE);
            h.button.setOnClickListener(v -> open(m.buttonLink));
        }
    }
}
