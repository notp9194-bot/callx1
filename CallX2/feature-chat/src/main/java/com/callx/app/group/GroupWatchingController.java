package com.callx.app.group;

import android.app.Activity;
import android.view.HapticFeedbackConstants;
import android.view.View;

import androidx.annotation.NonNull;

import com.callx.app.chat.R;
import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.SecurityManager;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ChildEventListener;
import com.google.firebase.database.DatabaseReference;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Group-chat counterpart of {@code ChatPresenceController}'s "watching
 * banner". Multiple group members can have the chat screen open at once,
 * so instead of one fixed partner this watches the WHOLE
 * chatPresence/{groupId}/* node and renders however many people are
 * currently active:
 *
 *   1 watcher  → "Asha aapko dekh rha hai"               (1 avatar)
 *   2 watchers → "Asha, Ravi dekh rahe hain"              (2 overlapping avatars)
 *   3+ watchers→ "Asha, Ravi aur 2 others dekh rahe hain" (2 avatars + "+N" badge)
 *
 * Reuses the exact same chatPresence/{id}/{uid}=true node and banner view
 * (ll_watching_banner, a WatchingBannerCanvasView) as the 1:1 flow — {id}
 * is just the groupId here instead of a 1:1 chatId, and the two never
 * collide (see FirebaseUtils.getChatPresenceRef). The group-only content —
 * the secondary avatar and "+N" badge, driven via setSecondaryAvatarUrl()/
 * setBadgeText() — stays unset for 1:1 chats, so ChatPresenceController's
 * behaviour is completely unchanged.
 */
public class GroupWatchingController {

    private static final long PRESENCE_OFF_DEBOUNCE_MS = 1500;

    /** Delegate exposed by GroupChatActivity — kept minimal on purpose. */
    public interface Delegate {
        Activity getActivity();
        ActivityChatBinding getBinding();
        String getGroupId();
        String getCurrentUid();
        /** uid -> display name (populated by the group members listener). */
        Map<String, String> getMemberNames();
        /** uid -> photoUrl (populated alongside member last-seen lookups). */
        Map<String, String> getMemberPhotos();
        /** Adapter backing the message list — used to push per-message
         *  "currently being viewed" dots. */
        com.callx.app.conversation.MessagePagingAdapter getPagingAdapter();
        /** Scroll-and-highlight to the given messageId ("jump to their
         *  position"), loading it from local DB first if it's not in the
         *  currently-paged-in adapter window. No-op / toasts internally if
         *  the message can't be found at all. */
        void navigateToMessage(String messageId);
    }

    private final Delegate delegate;
    private ChildEventListener presenceListener;

    private final android.os.Handler presenceDebounceHandler =
            com.callx.app.conversation.controllers.ChatPresenceController.sharedMainHandler();
    private Runnable pendingOffWrite;

    public GroupWatchingController(Delegate delegate) {
        this.delegate = delegate;
    }

    public void init() {
        watchGroupPresence();
        watchGroupViewingMessages();
        setupBannerTap();
    }

    // ── Per-message viewing ("seen-this-bubble" dot), group version ────────
    // chatViewing/{groupId}/{uid} = messageId. Aggregated across every other
    // member so a bubble's dot lights up if ANY of them currently has it
    // scrolled into view.

    private ChildEventListener viewingListener;
    private final android.os.Handler viewingDebounceHandler =
            com.callx.app.conversation.controllers.ChatPresenceController.sharedMainHandler();
    private Runnable pendingViewingWrite;
    private static final long VIEWING_DEBOUNCE_MS = 400;
    private String lastPublishedViewingId;
    /** uid -> messageId, raw per-member snapshot (unlike the aggregated dot
     *  set pushed to the adapter). Lets a single watcher's avatar/row jump
     *  to exactly what THAT person is looking at, not just "someone is". */
    private final Map<String, String> lastViewingByUid = new java.util.HashMap<>();
    /** Watcher count from the previous banner render — lets us tell a
     *  genuinely NEW watcher joining (count went up) apart from a refresh
     *  of who's already there, so the join "pulse" + haptic only fires
     *  once per arrival instead of on every Firebase tick. */
    private int lastWatcherCount = 0;

    /** Call from the Activity's RecyclerView scroll-idle callback with the
     *  messageId of the topmost (or otherwise "focused") visible message. */
    public void publishViewingMessage(String messageId) {
        if (pendingViewingWrite != null) {
            viewingDebounceHandler.removeCallbacks(pendingViewingWrite);
            pendingViewingWrite = null;
        }
        if (messageId != null && messageId.equals(lastPublishedViewingId)) return;
        pendingViewingWrite = () -> {
            writeViewingMessage(messageId);
            pendingViewingWrite = null;
        };
        viewingDebounceHandler.postDelayed(pendingViewingWrite, VIEWING_DEBOUNCE_MS);
    }

    public void clearViewingMessage() {
        if (pendingViewingWrite != null) {
            viewingDebounceHandler.removeCallbacks(pendingViewingWrite);
            pendingViewingWrite = null;
        }
        writeViewingMessage(null);
    }

    private void writeViewingMessage(String messageId) {
        String groupId = delegate.getGroupId();
        String uid = delegate.getCurrentUid();
        if (groupId == null || uid == null) return;

        if (messageId != null && delegate.getActivity() != null) {
            SecurityManager secMgr = SecurityManager.get(delegate.getActivity());
            if (!secMgr.isWatchingPresenceEnabled()) messageId = null;
        }

        DatabaseReference ref = FirebaseUtils.getChatViewingRef(groupId).child(uid);
        lastPublishedViewingId = messageId;
        if (messageId == null) {
            ref.removeValue();
            ref.onDisconnect().cancel();
        } else {
            ref.setValue(messageId);
            ref.onDisconnect().removeValue();
        }
    }

    private void watchGroupViewingMessages() {
        String groupId = delegate.getGroupId();
        if (groupId == null) return;

        // v1132: ChildEventListener — a member scrolling used to re-deliver (and re-parse) the WHOLE chatViewing node
        // plus build a fresh HashSet on every tick of any member. Now one child arrives, the persistent uid->message
        // map is diffed in place, and the dot set is rebuilt once per main-loop turn, only if something really moved.
        viewingListener = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot c, String prev) { applyViewingChild(c); }
            @Override public void onChildChanged(@NonNull DataSnapshot c, String prev) { applyViewingChild(c); }
            @Override public void onChildRemoved(@NonNull DataSnapshot c) {
                final String uid = c.getKey();
                if (uid != null && lastViewingByUid.remove(uid) != null) scheduleViewingFlush();
            }
            @Override public void onChildMoved(@NonNull DataSnapshot c, String prev) {}
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        FirebaseUtils.getChatViewingRef(groupId).addChildEventListener(viewingListener);
    }

    private void applyViewingChild(@NonNull DataSnapshot c) {
        final String uid = c.getKey();
        if (uid == null || uid.equals(delegate.getCurrentUid())) return;
        final Object v = c.getValue();
        final String mid = v instanceof String ? (String) v : null;
        final String old = mid != null ? lastViewingByUid.put(uid, mid) : lastViewingByUid.remove(uid);
        if (!java.util.Objects.equals(old, mid)) scheduleViewingFlush();
    }

    private boolean viewingFlushQueued;
    private final Runnable viewingFlush = () -> {
        viewingFlushQueued = false;
        final com.callx.app.conversation.MessagePagingAdapter ad = currentPagingAdapter();
        if (ad == null) return;
        ad.setViewingMessageIds(new java.util.HashSet<>(lastViewingByUid.values()));
    };

    // v1138: field-initializer lambdas run before the constructor assigns the blank-final `delegate`, so javac
    // rejected the direct read ("variable delegate might not have been initialized"). Going through a method defers
    // the read to run-time (when delegate is always set).
    private com.callx.app.conversation.MessagePagingAdapter currentPagingAdapter() {
        return delegate.getPagingAdapter();
    }

    private void scheduleViewingFlush() {
        if (viewingFlushQueued) return;
        viewingFlushQueued = true;
        viewingDebounceHandler.post(viewingFlush);
    }

    // ── Tap banner → full watchers list bottom sheet ────────────────────────
    // Especially useful once 3+ members are watching at once and the strip
    // collapses to "Asha, Ravi aur 2 others" — tap to see everyone by name.

    private List<String> lastWatcherUids = new ArrayList<>();

    private void setupBannerTap() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null) return;
        binding.llWatchingBanner.setClickable(true);
        binding.llWatchingBanner.setFocusable(true);
        binding.llWatchingBanner.setOnClickListener(v -> showWatchersSheet());

        // Avatars/badge are hit-tested as their own sub-regions inside
        // WatchingBannerCanvasView's onTouchEvent() (consumed before falling
        // through to the whole-banner OnClickListener above), so tapping a
        // specific face jumps straight to THAT person's current position —
        // no need to open the sheet first. The "+N" badge still opens the
        // sheet since it represents multiple people at once.
        binding.llWatchingBanner.setOnAvatar1ClickListener(() -> jumpToWatcherAt(0));
        binding.llWatchingBanner.setOnAvatar2ClickListener(() -> jumpToWatcherAt(1));
        binding.llWatchingBanner.setOnBadgeClickListener(this::fanOutThenShowSheet);
    }

    // ── "+N" badge tap → quick fan-out flourish, then bottom sheet ─────────
    // Purely cosmetic pre-roll: the 3 overlapping avatar views nudge apart
    // (translate + slight rotate + scale) so the stack visibly "opens up"
    // right before the sheet slides in, instead of the sheet just appearing
    // out of nowhere. Views snap back to their resting (overlapped) position
    // once the sheet is showing, so the banner looks untouched if the user
    // dismisses the sheet and the banner stays/refreshes later.

    private static final long FAN_OUT_DURATION_MS = 170;
    private static final long FAN_OUT_SHEET_DELAY_MS = 130;
    private boolean fanOutInProgress = false;

    private void fanOutThenShowSheet() {
        if (fanOutInProgress) return; // guard against double-tap re-trigger

        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null || lastWatcherUids.isEmpty()) {
            showWatchersSheet();
            return;
        }

        fanOutInProgress = true;
        // Fan animation removed for performance — open sheet instantly.
        // (Previously staged per-avatar translate/scale on the individual
        // CircleImageView/TextView children; those no longer exist as
        // separate Views now that WatchingBannerCanvasView paints the
        // avatar stack + badge in one onDraw() pass, so there's nothing
        // left here to stage a fan-out against.)
        showWatchersSheet();
        fanOutInProgress = false;
    }

    /** Jump to whatever message the Nth currently-shown watcher avatar
     *  (0 = first/main avatar, 1 = second overlapping avatar) is looking
     *  at. Falls back to a toast if that person hasn't settled on a
     *  specific bubble yet. */
    private void jumpToWatcherAt(int index) {
        if (index < 0 || index >= lastWatcherUids.size()) return;
        jumpToWatcher(lastWatcherUids.get(index));
    }

    private void jumpToWatcher(String uid) {
        Activity activity = delegate.getActivity();
        String messageId = lastViewingByUid.get(uid);
        if (messageId == null || messageId.isEmpty()) {
            if (activity == null) return;
            String name = delegate.getMemberNames().getOrDefault(uid, "They");
            android.widget.Toast.makeText(activity,
                    name + " has the chat open but isn't on a specific message yet",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        delegate.navigateToMessage(messageId);
    }

    private void showWatchersSheet() {
        Activity activity = delegate.getActivity();
        if (activity == null || lastWatcherUids.isEmpty()) return;

        Map<String, String> names  = delegate.getMemberNames();
        Map<String, String> photos = delegate.getMemberPhotos();

        com.google.android.material.bottomsheet.BottomSheetDialog sheet =
                new com.google.android.material.bottomsheet.BottomSheetDialog(activity,
                        com.google.android.material.R.style.Theme_Material3_Light_BottomSheetDialog);

        android.widget.LinearLayout root = new android.widget.LinearLayout(activity);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        android.widget.TextView title = new android.widget.TextView(activity);
        title.setText("Currently viewing this chat");
        title.setTextSize(16);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setPadding(0, 0, 0, pad);
        root.addView(title);

        for (String uid : lastWatcherUids) {
            android.widget.LinearLayout row = new android.widget.LinearLayout(activity);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, pad / 2, 0, pad / 2);
            row.setClickable(true);
            row.setFocusable(true);
            android.util.TypedValue outValue = new android.util.TypedValue();
            activity.getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackground, outValue, true);
            row.setForeground(activity.getDrawable(outValue.resourceId));

            de.hdodenhof.circleimageview.CircleImageView avatar =
                    new de.hdodenhof.circleimageview.CircleImageView(activity);
            int size = (int) (40 * activity.getResources().getDisplayMetrics().density);
            android.widget.LinearLayout.LayoutParams avatarParams =
                    new android.widget.LinearLayout.LayoutParams(size, size);
            avatarParams.setMarginEnd(pad);
            avatar.setLayoutParams(avatarParams);
            loadAvatar(avatar, photos.get(uid));
            row.addView(avatar);

            android.widget.LinearLayout textCol = new android.widget.LinearLayout(activity);
            textCol.setOrientation(android.widget.LinearLayout.VERTICAL);

            android.widget.TextView name = new android.widget.TextView(activity);
            name.setText(names.getOrDefault(uid, "Member"));
            name.setTextSize(15);
            textCol.addView(name);

            boolean hasTarget = lastViewingByUid.get(uid) != null;
            android.widget.TextView subtitle = new android.widget.TextView(activity);
            subtitle.setText(hasTarget ? "Viewing a message \u00b7 tap to jump" : "Has the chat open");
            subtitle.setTextSize(12);
            subtitle.setAlpha(0.6f);
            textCol.addView(subtitle);

            row.addView(textCol);
            row.setOnClickListener(v -> { sheet.dismiss(); jumpToWatcher(uid); });

            root.addView(row);
        }

        sheet.setContentView(root);
        sheet.show();
    }

    /** Only used for the bottom sheet's per-watcher rows above — those are
     *  plain CircleImageViews built dynamically, unlike the banner's own
     *  avatar(s), which are painted directly by WatchingBannerCanvasView
     *  via setAvatarUrl()/setSecondaryAvatarUrl(). */
    private void loadAvatar(de.hdodenhof.circleimageview.CircleImageView iv, String photoUrl) {
        Activity activity = delegate.getActivity();
        if (activity == null) return;
        if (photoUrl != null && !photoUrl.isEmpty()) {
            // FIX (avatar optimization — reuse core pipeline): was a flat
            // hardcoded-720px Glide load — shares L2/L3 with the group
            // member list/chat list row for this exact member now,
            // instead of a fresh 720px decode every time someone opens
            // the group chat.
            com.callx.app.cache.ChatAvatarBinder.bind(activity, iv, photoUrl, 0L, R.drawable.ic_person);
        } else {
            iv.setImageResource(R.drawable.ic_person);
        }
    }

    // ── Publish our own in-chat-screen presence ─────────────────────────────
    // Identical debounce behaviour to the 1:1 controller: quick away-and-back
    // navigation (rotation, brief app-switch) won't flicker the banner for
    // other members.

    public void setOurInChatScreen(boolean active) {
        if (pendingOffWrite != null) {
            presenceDebounceHandler.removeCallbacks(pendingOffWrite);
            pendingOffWrite = null;
        }
        if (active) {
            writePresence(true);
        } else {
            pendingOffWrite = () -> {
                writePresence(false);
                pendingOffWrite = null;
            };
            presenceDebounceHandler.postDelayed(pendingOffWrite, PRESENCE_OFF_DEBOUNCE_MS);
        }
    }

    private void writePresence(boolean active) {
        String groupId = delegate.getGroupId();
        String uid = delegate.getCurrentUid();
        if (groupId == null || uid == null) return;

        // Respect the same "Chat Activity Status" privacy toggle used for 1:1 chats.
        if (active && delegate.getActivity() != null) {
            SecurityManager secMgr = SecurityManager.get(delegate.getActivity());
            if (!secMgr.isWatchingPresenceEnabled()) active = false;
        }

        DatabaseReference ref = FirebaseUtils.getChatPresenceRef(groupId).child(uid);
        ref.setValue(active);
        if (active) {
            // Safety net: app/connection dies without onPause firing.
            ref.onDisconnect().setValue(false);
        } else {
            ref.onDisconnect().cancel();
        }
    }

    // ── Watch everyone else's presence on this group ────────────────────────

    private void watchGroupPresence() {
        String groupId = delegate.getGroupId();
        if (groupId == null) return;

        // v1132: ChildEventListener + a persistent sorted watcher set (key order == the old snapshot order). The
        // banner is re-rendered once per main-loop turn and only when the SET of active watchers changed — a
        // false->false write or another member's unrelated flip no longer rebuilds the list / banner.
        presenceListener = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot c, String prev) { applyPresenceChild(c); }
            @Override public void onChildChanged(@NonNull DataSnapshot c, String prev) { applyPresenceChild(c); }
            @Override public void onChildRemoved(@NonNull DataSnapshot c) {
                final String uid = c.getKey();
                if (uid != null && activeWatchers.remove(uid)) schedulePresenceRender();
            }
            @Override public void onChildMoved(@NonNull DataSnapshot c, String prev) {}
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        FirebaseUtils.getChatPresenceRef(groupId).addChildEventListener(presenceListener);
    }

    private final java.util.TreeSet<String> activeWatchers = new java.util.TreeSet<>();
    private boolean presenceRenderQueued;
    private final Runnable presenceRender = () -> {
        presenceRenderQueued = false;
        final List<String> watcherUids = new ArrayList<>(activeWatchers);
        lastWatcherUids = watcherUids;
        if (watcherUids.isEmpty()) beginJustLeftWindow();
        else { cancelJustLeftWindow(); lastSeenActiveAt = System.currentTimeMillis(); showWatchingBanner(watcherUids); }
    };

    private void applyPresenceChild(@NonNull DataSnapshot c) {
        final String uid = c.getKey();
        if (uid == null || uid.equals(delegate.getCurrentUid())) return;
        final boolean active = Boolean.TRUE.equals(c.getValue());
        final boolean changed = active ? activeWatchers.add(uid) : activeWatchers.remove(uid);
        if (changed) schedulePresenceRender();
    }

    private void schedulePresenceRender() {
        if (presenceRenderQueued) return;
        presenceRenderQueued = true;
        presenceDebounceHandler.post(presenceRender);
    }

    // ── "Active Xm ago" grace window — last watcher(s) just left ───────────

    private static final long JUST_LEFT_GRACE_MS = 90_000;
    private long lastSeenActiveAt = 0L;
    private final android.os.Handler justLeftTickHandler =
            com.callx.app.conversation.controllers.ChatPresenceController.sharedMainHandler();
    private Runnable justLeftTickRunnable;

    private void beginJustLeftWindow() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null) return;
        if (binding.llWatchingBanner.getVisibility() != View.VISIBLE) return;

        cancelJustLeftWindow();
        final long leftAt = lastSeenActiveAt > 0 ? lastSeenActiveAt : System.currentTimeMillis();
        binding.llWatchingBanner.setAlpha(0.6f);

        justLeftTickRunnable = new Runnable() {
            @Override public void run() {
                long elapsed = System.currentTimeMillis() - leftAt;
                if (elapsed >= JUST_LEFT_GRACE_MS) { hideWatchingBanner(); return; }
                ActivityChatBinding b = delegate.getBinding();
                if (b.llWatchingBanner == null || b.llWatchingBanner.getVisibility() != View.VISIBLE) return;
                long mins = elapsed / 60_000L;
                b.llWatchingBanner.setName(mins < 1 ? "abhi tak active tha" : ("active " + mins + "m pehle"));
                justLeftTickHandler.postDelayed(this, 20_000);
            }
        };
        justLeftTickHandler.post(justLeftTickRunnable);
    }

    private void cancelJustLeftWindow() {
        if (justLeftTickRunnable != null) {
            justLeftTickHandler.removeCallbacks(justLeftTickRunnable);
            justLeftTickRunnable = null;
        }
    }

    // ── UI ───────────────────────────────────────────────────────────────

    private void showWatchingBanner(List<String> watcherUids) {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding.llWatchingBanner == null) return;

        Map<String, String> names  = delegate.getMemberNames();
        Map<String, String> photos = delegate.getMemberPhotos();
        int total = watcherUids.size();
        boolean alreadyShowing = binding.llWatchingBanner.getVisibility() == View.VISIBLE;
        if (!alreadyShowing) {
            // Fresh pop-in only — if already showing, leave whatever
            // alpha/scale BannerPriorityCoordinator currently has it at.
            binding.llWatchingBanner.setAlpha(1f);
            binding.llWatchingBanner.setScaleX(1f);
            binding.llWatchingBanner.setScaleY(1f);
        }

        String name1 = names.getOrDefault(watcherUids.get(0), "Member");
        // FIX (avatar optimization — reuse core pipeline): setAvatarUrl()/
        // setSecondaryAvatarUrl() route through ChatAvatarBinder.bindBitmap()
        // internally — shares L2/L3 with the group member list/chat list
        // row for this exact member, instead of a fresh decode every time
        // someone opens the group chat.
        binding.llWatchingBanner.setAvatarUrl(photos.get(watcherUids.get(0)));

        String label;
        if (total == 1) {
            label = name1 + " aapko dekh rha hai";
            binding.llWatchingBanner.setSecondaryAvatarUrl(null);
            binding.llWatchingBanner.setBadgeText(null);
        } else {
            String name2 = names.getOrDefault(watcherUids.get(1), "Member");
            binding.llWatchingBanner.setSecondaryAvatarUrl(photos.get(watcherUids.get(1)));

            if (total == 2) {
                label = name1 + ", " + name2 + " dekh rahe hain";
                binding.llWatchingBanner.setBadgeText(null);
            } else {
                int more = total - 2;
                label = name1 + ", " + name2 + " aur " + more + " others dekh rahe hain";
                binding.llWatchingBanner.setBadgeText("+" + more);
            }
        }
        binding.llWatchingBanner.setName(label);

        boolean isNewJoin = total > lastWatcherCount;
        lastWatcherCount = total;

        if (binding.llWatchingBanner.getVisibility() == View.VISIBLE) {
            // Already showing — content/avatars above are refreshed in place.
            // If headcount went UP (someone new joined mid-session) give a
            // quick pulse + haptic tick so it doesn't pass unnoticed; if it's
            // just a refresh of the same people, stay silent.
            if (isNewJoin) {
                binding.llWatchingBanner.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                // Pulse animation removed for performance
            }
            return;
        }

        binding.llWatchingBanner.setVisibility(View.VISIBLE);

        // New arrival — immediately yield to typing if it's already showing,
        // instead of waiting for the next typing Firebase tick.
        com.callx.app.chat.ui.BannerPriorityCoordinator.applyCurrentPriority(
                binding.llWatchingBanner, binding.llTypingStrip);
    }

    private void hideWatchingBanner() {
        cancelJustLeftWindow();
        ActivityChatBinding binding = delegate.getBinding();
        lastWatcherCount = 0;
        if (binding.llWatchingBanner == null) return;
        if (binding.llWatchingBanner.getVisibility() != View.VISIBLE) return;

        binding.llWatchingBanner.setVisibility(View.GONE);
        binding.llWatchingBanner.setAlpha(1f);
    }

    // ── Cleanup ─────────────────────────────────────────────────────────────

    public void release() {
        String groupId = delegate.getGroupId();
        if (presenceListener != null && groupId != null) {
            FirebaseUtils.getChatPresenceRef(groupId).removeEventListener(presenceListener);
        }
        if (viewingListener != null && groupId != null) {
            FirebaseUtils.getChatViewingRef(groupId).removeEventListener(viewingListener);
        }
        viewingDebounceHandler.removeCallbacks(viewingFlush);
        presenceDebounceHandler.removeCallbacks(presenceRender);
        viewingFlushQueued = false;
        presenceRenderQueued = false;
        activeWatchers.clear();
        cancelJustLeftWindow();
        if (pendingOffWrite != null) {
            presenceDebounceHandler.removeCallbacks(pendingOffWrite);
            pendingOffWrite = null;
        }
        ActivityChatBinding binding = delegate.getBinding();
        if (binding != null && binding.llWatchingBanner != null) {
            binding.llWatchingBanner.removeCallbacks(null); // cancels pending fan-out → sheet delay
        }
        fanOutInProgress = false;
        lastViewingByUid.clear();
        lastWatcherCount = 0;
        clearViewingMessage();
        writePresence(false);
    }
}
