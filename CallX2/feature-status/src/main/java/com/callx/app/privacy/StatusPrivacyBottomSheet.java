package com.callx.app.privacy;
import android.content.Context;
import android.graphics.Color;
import android.view.*;
import android.widget.*;
import com.bumptech.glide.Glide;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.StatusCloseFriendsManager;
import com.callx.app.utils.StatusPrivacyManager;
import com.google.firebase.database.*;
import java.util.*;
/**
 * StatusPrivacyBottomSheet v25 — Full privacy selector.
 * FIX: "Except/Only" modes now open contact multi-selection UI.
 * NEW: Close Friends mode with its own managed list.
 * Persists selection to StatusPrivacyManager + FirebaseUtils.
 */
public class StatusPrivacyBottomSheet {
    public interface OnPrivacySelected {
        void onSelected(String mode, Set<String> selectedUids);
    }
    public static void show(Context ctx, String myUid, OnPrivacySelected cb) {
        BottomSheetDialog sheet = new BottomSheetDialog(ctx);
        LinearLayout root = buildRootView(ctx);
        String[] modes   = {
            StatusPrivacyManager.PRIVACY_EVERYONE,
            StatusPrivacyManager.PRIVACY_CONTACTS,
            "close_friends",
            StatusPrivacyManager.PRIVACY_EXCEPT,
            StatusPrivacyManager.PRIVACY_ONLY
        };
        String[] labels  = {"Everyone", "My contacts", "Close friends ⭐", "Contacts except…", "Only share with…"};
        String[] descs   = {
            "Anyone can see your status",
            "Only your contacts can see",
            "Only your close friends",
            "All contacts except selected",
            "Only selected contacts"
        };
        String current = StatusPrivacyManager.getPrivacyMode(ctx);
        TextView title = makeTv(ctx, "Who can see your status?", 18, true);
        title.setPadding(0, dp(ctx,4), 0, dp(ctx,16));
        root.addView(title);
        for (int i = 0; i < modes.length; i++) {
            final String mode = modes[i];
            boolean selected  = mode.equals(current);
            LinearLayout row  = buildRow(ctx, labels[i], descs[i], selected);
            row.setOnClickListener(v -> {
                if (mode.equals(StatusPrivacyManager.PRIVACY_EXCEPT)
                        || mode.equals(StatusPrivacyManager.PRIVACY_ONLY)
                        || mode.equals("close_friends")) {
                    sheet.dismiss();
                    showContactPicker(ctx, myUid, mode, cb);
                } else {
                    StatusPrivacyManager.setPrivacyMode(ctx, mode);
                    if (cb != null) cb.onSelected(mode, Collections.emptySet());
                    sheet.dismiss();
                }
            });
            root.addView(row);
        }
        // ── Status media (cache) controls ──
        TextView mediaTitle = makeTv(ctx, "Status media", 16, true);
        mediaTitle.setPadding(0, dp(ctx, 20), 0, dp(ctx, 6));
        root.addView(mediaTitle);
        android.widget.Switch autoSw = new android.widget.Switch(ctx);
        autoSw.setText("Auto-download statuses on Wi-Fi");
        autoSw.setChecked(com.callx.app.cache.StatusCachePrefs.isAutoDownloadOnWifi(ctx));
        autoSw.setPadding(0, dp(ctx, 8), 0, dp(ctx, 8));
        autoSw.setOnCheckedChangeListener((b, on) -> com.callx.app.cache.StatusCachePrefs.setAutoDownloadOnWifi(ctx, on));
        root.addView(autoSw);
        final TextView clearTv = makeTv(ctx, "Clear status cache", 15, false);
        com.callx.app.utils.AppBgExecutor.execute(() -> {   // size is read off the main thread
            final long usedMb = com.callx.app.cache.StatusMediaManifest.totalBytes(ctx) / (1024L * 1024L);
            clearTv.post(() -> clearTv.setText("Clear status cache (" + usedMb + " MB)"));
        });
        clearTv.setPadding(0, dp(ctx, 12), 0, dp(ctx, 12));
        clearTv.setOnClickListener(v -> com.callx.app.cache.StatusCacheController.clearMedia(ctx, () -> {
            clearTv.setText("Clear status cache (0 MB)");
            android.widget.Toast.makeText(ctx, "Status cache cleared", android.widget.Toast.LENGTH_SHORT).show();
        }));
        root.addView(clearTv);
        sheet.setContentView(new ScrollView(ctx) {{ addView(root); }});
        sheet.show();
    }
    private static void showContactPicker(Context ctx, String myUid,
                                           String mode, OnPrivacySelected cb) {
        BottomSheetDialog picker = new BottomSheetDialog(ctx);
        LinearLayout root = buildRootView(ctx);
        String label = mode.equals(StatusPrivacyManager.PRIVACY_EXCEPT)
                ? "Exclude these contacts" : mode.equals("close_friends")
                ? "Select close friends ⭐" : "Share only with";
        root.addView(makeTv(ctx, label, 17, true));
        Set<String> initial = mode.equals(StatusPrivacyManager.PRIVACY_EXCEPT)
                ? StatusPrivacyManager.getExceptList(ctx)
                : mode.equals(StatusPrivacyManager.PRIVACY_ONLY)
                ? StatusPrivacyManager.getOnlyList(ctx)
                : StatusCloseFriendsManager.getLocalList(ctx);
        final Set<String> before = new HashSet<>(initial);
        final Set<String> selected = new HashSet<>(initial);

        Button done = new Button(ctx);
        done.setText("Done (" + selected.size() + " selected)");

        // Only visible rows are built; the list takes the free height so Done always stays on screen.
        final ContactAdapter adapter = new ContactAdapter(selected,
                () -> done.setText("Done (" + selected.size() + " selected)"));
        adapter.submit(CONTACT_CACHE.get(myUid));   // last list at once, refreshed below
        androidx.recyclerview.widget.RecyclerView list = new androidx.recyclerview.widget.RecyclerView(ctx);
        list.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(ctx));
        list.setHasFixedSize(true);
        list.setItemAnimator(null);
        list.setAdapter(adapter);

        FirebaseUtils.getContactsRef(myUid).get().addOnSuccessListener(snap -> {
            List<String[]> rows = new ArrayList<>();
            for (DataSnapshot c : snap.getChildren()) {
                String uid = c.getKey();
                if (uid == null) continue;
                String name = c.child("name").getValue(String.class);
                rows.add(new String[]{uid, name != null ? name : uid,
                        c.child("photoUrl").getValue(String.class)});
            }
            CONTACT_CACHE.put(myUid, rows);
            adapter.submit(rows);
        });

        done.setOnClickListener(v -> {
            if (mode.equals(StatusPrivacyManager.PRIVACY_EXCEPT)) {
                StatusPrivacyManager.setExceptList(ctx, selected);
            } else if (mode.equals(StatusPrivacyManager.PRIVACY_ONLY)) {
                StatusPrivacyManager.setOnlyList(ctx, selected);
            } else if (mode.equals("close_friends")) {
                for (String uid : selected)
                    if (!before.contains(uid)) StatusCloseFriendsManager.addCloseFriend(ctx, myUid, uid);
                for (String uid : before)   // unticked: really remove, or they keep seeing private statuses
                    if (!selected.contains(uid)) StatusCloseFriendsManager.removeCloseFriend(ctx, myUid, uid);
            }
            StatusPrivacyManager.setPrivacyMode(ctx, mode);
            if (cb != null) cb.onSelected(mode, selected);
            picker.dismiss();
        });

        final int height = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.85f);
        root.addView(list, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(done, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.setPadding(dp(ctx,20), dp(ctx,12), dp(ctx,20), dp(ctx,12));
        picker.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height));
        picker.getBehavior().setSkipCollapsed(true);
        picker.getBehavior().setState(
                com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
        picker.show();
    }

    /** Last contacts per account, so the picker opens filled. */
    private static final Map<String, List<String[]>> CONTACT_CACHE = new HashMap<>();

    private static final class ContactHolder extends androidx.recyclerview.widget.RecyclerView.ViewHolder {
        final CheckBox check;
        final de.hdodenhof.circleimageview.CircleImageView avatar;
        final TextView name;

        ContactHolder(Context ctx) {
            super(new LinearLayout(ctx));
            LinearLayout row = (LinearLayout) itemView;
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(ctx,10), 0, dp(ctx,10));
            row.setLayoutParams(new androidx.recyclerview.widget.RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            check = new CheckBox(ctx);
            check.setClickable(false);    // the whole row toggles
            check.setFocusable(false);
            avatar = new de.hdodenhof.circleimageview.CircleImageView(ctx);
            avatar.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx,40), dp(ctx,40)));
            name = new TextView(ctx);
            name.setTextSize(15);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMarginStart(dp(ctx,12));
            name.setLayoutParams(lp);
            row.addView(check); row.addView(avatar); row.addView(name);
        }
    }

    private static final class ContactAdapter
            extends androidx.recyclerview.widget.RecyclerView.Adapter<ContactHolder> {
        private final List<String[]> rows = new ArrayList<>();   // {uid, name, photoUrl}
        private final Set<String> selected;
        private final Runnable onChange;

        ContactAdapter(Set<String> selected, Runnable onChange) {
            this.selected = selected;
            this.onChange = onChange;
        }

        void submit(List<String[]> next) {
            if (next == null) return;
            rows.clear();
            rows.addAll(next);
            notifyDataSetChanged();
        }

        @Override public int getItemCount() { return rows.size(); }

        @Override public ContactHolder onCreateViewHolder(ViewGroup parent, int type) {
            return new ContactHolder(parent.getContext());
        }

        @Override public void onBindViewHolder(ContactHolder h, int position) {
            final String[] c = rows.get(position);
            h.name.setText(c[1]);
            h.check.setChecked(selected.contains(c[0]));
            h.check.jumpDrawablesToCurrentState();
            Glide.with(h.avatar).load(c[2]).override(120, 120).centerCrop().dontAnimate()
                    .placeholder(android.R.drawable.ic_menu_my_calendar)
                    .fallback(android.R.drawable.ic_menu_my_calendar)
                    .into(h.avatar);
            h.itemView.setOnClickListener(v -> {
                if (!selected.remove(c[0])) selected.add(c[0]);
                h.check.setChecked(selected.contains(c[0]));
                onChange.run();
            });
        }
    }

    private static LinearLayout buildRootView(Context ctx) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(dp(ctx,20), dp(ctx,12), dp(ctx,20), dp(ctx,32));
        return r;
    }
    private static LinearLayout buildRow(Context ctx, String label, String desc, boolean selected) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(ctx,16), dp(ctx,14), dp(ctx,16), dp(ctx,14));
        if (selected) {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(Color.parseColor("#1A6200EE"));
            bg.setCornerRadius(dp(ctx,12));
            row.setBackground(bg);
        }
        TextView lv = new TextView(ctx);
        lv.setText(selected ? "✓  " + label : "    " + label);
        lv.setTextSize(15);
        lv.setTypeface(null, android.graphics.Typeface.BOLD);
        if (selected) lv.setTextColor(Color.parseColor("#6200EE"));
        TextView dv = new TextView(ctx);
        dv.setText(desc);
        dv.setTextSize(12);
        dv.setTextColor(Color.GRAY);
        dv.setPadding(dp(ctx,28), 0, 0, 0);
        row.addView(lv); row.addView(dv);
        return row;
    }
    private static TextView makeTv(Context ctx, String text, int size, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text); tv.setTextSize(size);
        if (bold) tv.setTypeface(null, android.graphics.Typeface.BOLD);
        return tv;
    }
    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}