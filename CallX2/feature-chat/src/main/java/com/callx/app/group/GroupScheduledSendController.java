package com.callx.app.group;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.callx.app.chat.databinding.ActivityGroupChatBinding;
import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.conversation.workers.ChatScheduledMessageWorker;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.ScheduledMessageEntity;
import com.callx.app.models.Message;
import com.callx.app.models.ScheduledMessage;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.db.dao.ScheduledMessageDao;
import com.callx.app.conversation.controllers.SchedulePickerHelper;
import com.callx.app.conversation.controllers.ScheduledPendingIndex;
import com.callx.app.chat.databinding.LayoutScheduledBannerBinding;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executor;

import androidx.annotation.NonNull;

/**
 * Schedules a group chat message to auto-send at a future time via WorkManager.
 * Group-specific equivalent of ChatScheduledSendController — uses its own Delegate
 * interface so GroupChatActivity does not need to implement ChatActivityDelegate.
 *
 * Flow:
 *  1. showSchedulePicker(text, onSent) — DatePickerDialog → TimePickerDialog chain,
 *     then schedule(text, sendAt).
 *  2. schedule(text, sendAt) — writes ScheduledMessage to
 *     scheduledMessages/{groupId}/{id} in Firebase + Room cache, enqueues
 *     ChatScheduledMessageWorker for the target time.
 *  3. ChatScheduledMessageWorker fires (even after app kill), publishes the message
 *     to groupMessages/{groupId}, and removes the scheduled entry.
 */
public class GroupScheduledSendController {

    private static final long STALE_MS = 24L * 60 * 60 * 1000;

    // ── Delegate ──────────────────────────────────────────────────────────

    public interface Delegate {
        Activity                 getActivity();
        String                   getGroupId();
        String                   getCurrentUid();
        String                   getCurrentName();
        AppDatabase              getDb();
        Executor                 getIoExecutor();
        ActivityChatBinding getBinding();
        void                     showToast(String msg);
        /** Called (on the main thread) immediately after a message is scheduled. */
        void                     onMessageScheduled();
        /** Returns the Message currently being replied to, or null. */
        Message                  getReplyingTo();
    }

    // ── Fields ────────────────────────────────────────────────────────────

    private final Delegate delegate;
    /** Main-thread only — rebuilt from Room (v1369), never from a network listener. */
    private final List<ScheduledMessage> pending = new ArrayList<>();
    private volatile boolean released;
    private SimpleDateFormat fmt;   // lazy, main-thread only
    private LayoutScheduledBannerBinding bannerBinding;

    // ── Constructor ───────────────────────────────────────────────────────

    public GroupScheduledSendController(Delegate delegate) {
        this.delegate = delegate;
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────

    /** v1369: loads the banner from Room — no Firebase listener. The activity only builds
     *  this controller when a pending row exists (or on first schedule). */
    public void init() {
        reloadFromRoom();
    }

    public void release() {
        released = true;
    }

    // ── Public API ────────────────────────────────────────────────────────

    /**
     * One-tap presets (in 1 hour / tonight / tomorrow 9 AM) or a custom date+time,
     * then schedule {@code text}.
     *
     * @param text   The message text to schedule (must not be empty).
     * @param onSent Optional Runnable called on the UI thread after scheduling (clears input).
     */
    public void showSchedulePicker(String text, Runnable onSent) {
        if (text == null || text.trim().isEmpty()) {
            delegate.showToast("Type a message before scheduling");
            return;
        }
        Activity activity = delegate.getActivity();
        if (activity == null || activity.isFinishing()) return;

        final String clean = text.trim();
        SchedulePickerHelper.show(activity, sendAt -> {
            schedule(clean, sendAt);
            delegate.onMessageScheduled();
            if (onSent != null) activity.runOnUiThread(onSent);
        });
        // Pre-inflate the hidden banner stub while the picker is on screen.
        ActivityChatBinding b = delegate.getBinding();
        if (b != null && bannerBinding == null) {
            b.getRoot().post(() -> {
                ActivityChatBinding bb = delegate.getBinding();
                if (!released && bb != null) banner(bb);
            });
        }
    }

    // ── Banner (Room-driven) ──────────────────────────────────────────────

    private void reloadFromRoom() {
        final String groupId = delegate.getGroupId();
        final String uid = delegate.getCurrentUid();
        if (groupId == null || groupId.isEmpty() || uid == null) return;
        final ScheduledMessageDao dao = delegate.getDb().scheduledMessageDao();
        delegate.getIoExecutor().execute(() -> loadAndPost(dao, groupId, uid));
    }

    private void loadAndPost(ScheduledMessageDao dao, String groupId, String uid) {
        dao.deleteStale(groupId, System.currentTimeMillis() - STALE_MS);
        List<ScheduledMessageEntity> rows = dao.getPendingSync(groupId, uid);
        final List<ScheduledMessage> list = new ArrayList<>(rows.size());
        for (ScheduledMessageEntity e : rows) {
            ScheduledMessage sm = new ScheduledMessage();
            sm.id = e.id;
            sm.chatId = e.chatId;
            sm.senderId = e.senderId;
            sm.senderName = e.senderName;
            sm.text = e.text;
            sm.type = e.type;
            sm.sendAt = e.sendAt;
            sm.createdAt = e.createdAt;
            list.add(sm);
        }
        ScheduledPendingIndex.put(groupId, !list.isEmpty());   // keep the open-path index current
        Activity a = delegate.getActivity();
        if (a == null || released) return;
        a.runOnUiThread(() -> {
            if (released) return;
            pending.clear();
            pending.addAll(list);
            updateBanner();
        });
    }

    /** Lazily inflates the banner ViewStub (it is a stub in activity_chat.xml, so
     *  findViewById(ll_scheduled_banner) is null until inflated — the old lookup never matched). */
    private LayoutScheduledBannerBinding banner(ActivityChatBinding binding) {
        if (bannerBinding == null) {
            View inflated = binding.stubScheduledBanner.inflate();
            inflated.setVisibility(View.GONE);
            bannerBinding = LayoutScheduledBannerBinding.bind(inflated);
        }
        return bannerBinding;
    }

    private SimpleDateFormat fmt() {
        if (fmt == null) fmt = new SimpleDateFormat("MMM d, h:mm a", Locale.getDefault());
        return fmt;
    }

    private void updateBanner() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding == null) return;

        if (pending.isEmpty()) {
            if (bannerBinding != null) {
                bannerBinding.getRoot().setVisibility(View.GONE);
                bannerBinding.getRoot().setOnClickListener(null);
            }
            return;
        }

        ScheduledMessage soonest = pending.get(0);
        String when = fmt().format(new Date(soonest.sendAt));
        String preview = pending.size() == 1
                ? when + "  ·  " + truncate(soonest.text)
                : pending.size() + " scheduled  ·  next " + when;

        LayoutScheduledBannerBinding sb = banner(binding);
        sb.tvScheduledPreview.setText(preview);
        sb.getRoot().setVisibility(View.VISIBLE);
        sb.getRoot().setOnClickListener(v -> showManageDialog());
    }

    // ── Private: write + enqueue ──────────────────────────────────────────

    private void schedule(String text, long sendAt) {
        String groupId = delegate.getGroupId();
        if (groupId == null) return;

        String id = UUID.randomUUID().toString();

        ScheduledMessage sm = new ScheduledMessage();
        sm.id         = id;
        sm.chatId     = groupId;
        sm.senderId   = delegate.getCurrentUid();
        sm.senderName = delegate.getCurrentName();
        sm.text       = text;
        sm.type       = "text";
        sm.sendAt     = sendAt;
        sm.createdAt  = System.currentTimeMillis();

        // Preserve reply-to linkage so the scheduled message, when it fires,
        // still appears as a reply to the original message.
        Message replyingTo = delegate.getReplyingTo();
        if (replyingTo != null) {
            sm.replyToId   = replyingTo.id;
            sm.replyToText = replyingTo.text;
        }

        // Firebase: the Worker picks this up when it fires.
        FirebaseUtils.getScheduledMessagesRef(groupId).child(id).setValue(sm);

        // Room: source of truth for the banner (v1369), then refresh it.
        ScheduledMessageEntity entity = new ScheduledMessageEntity();
        entity.id         = id;
        entity.chatId     = groupId;
        entity.senderId   = sm.senderId;
        entity.senderName = sm.senderName;
        entity.text       = text;
        entity.type       = "text";
        entity.sendAt     = sendAt;
        entity.createdAt  = sm.createdAt;
        final ScheduledMessageDao dao = delegate.getDb().scheduledMessageDao();
        final String uid = sm.senderId;
        delegate.getIoExecutor().execute(() -> {
            dao.insert(entity);
            loadAndPost(dao, groupId, uid);
        });

        // WorkManager: fires at sendAt even if the app is killed.
        // v1370: args were swapped (id, groupId) vs. the worker signature; isGroup=true routes to groupMessages + group E2EE.
        ChatScheduledMessageWorker.schedule(delegate.getActivity(), groupId, id, sendAt, true);

        delegate.showToast("⏱ Scheduled for " + fmt().format(new Date(sendAt)));
    }

    // ── Manage dialog ─────────────────────────────────────────────────────

    private void showManageDialog() {
        Activity activity = delegate.getActivity();
        if (activity == null || activity.isFinishing() || pending.isEmpty()) return;

        SimpleDateFormat f = fmt();

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int padPx = dpToPx(activity, 16);
        container.setPadding(padPx, padPx / 2, padPx, padPx / 2);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(container);

        for (ScheduledMessage sm : new ArrayList<>(pending)) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dpToPx(activity, 8), 0, dpToPx(activity, 8));

            TextView tv = new TextView(activity);
            tv.setText(f.format(new Date(sm.sendAt)) + "\n" + truncate(sm.text));
            tv.setTextSize(14);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tv.setLayoutParams(lp);
            row.addView(tv);

            Button cancelBtn = new Button(activity);
            cancelBtn.setText("Cancel");
            cancelBtn.setOnClickListener(v -> {
                cancelScheduled(sm);
                container.removeView(row);
            });
            row.addView(cancelBtn);
            container.addView(row);
        }

        new AlertDialog.Builder(activity)
                .setTitle("Scheduled messages")
                .setView(scroll)
                .setPositiveButton("Done", null)
                .show();
    }

    private void cancelScheduled(ScheduledMessage sm) {
        if (sm.id == null) return;
        String groupId = delegate.getGroupId();
        if (groupId != null) {
            FirebaseUtils.getScheduledMessagesRef(groupId).child(sm.id).removeValue();
        }
        final String uid = delegate.getCurrentUid();
        delegate.getIoExecutor().execute(() -> {
            ScheduledMessageDao dao = delegate.getDb().scheduledMessageDao();
            dao.deleteById(sm.id);
            if (groupId != null && uid != null)
                ScheduledPendingIndex.put(groupId, dao.countPending(groupId, uid) > 0);
        });
        ChatScheduledMessageWorker.cancel(delegate.getActivity(), delegate.getGroupId(), sm.id);
        pending.remove(sm);
        updateBanner();
        delegate.showToast("Scheduled message cancelled");
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private static String truncate(String text) {
        if (text == null) return "";
        return text.length() > 60 ? text.substring(0, 57) + "…" : text;
    }

    private static int dpToPx(Activity activity, int dp) {
        return (int) (dp * activity.getResources().getDisplayMetrics().density);
    }
}
