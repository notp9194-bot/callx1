package com.callx.app.conversation.controllers;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.chat.databinding.LayoutScheduledBannerBinding;
import com.callx.app.conversation.workers.ChatScheduledMessageWorker;
import com.callx.app.db.entity.ScheduledMessageEntity;
import com.callx.app.models.ScheduledMessage;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.db.dao.ScheduledMessageDao;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Handles scheduling a chat message to auto-send at a future time via
 * WorkManager — text-only, modeled directly on the X module's
 * XScheduledPostWorker / showSchedulePicker flow (see XComposeActivity).
 *
 * Flow:
 *   1. showSchedulePicker()  — date+time picker (same DatePickerDialog →
 *      TimePickerDialog chain as XComposeActivity), then schedule(text, at).
 *   2. schedule(text, at)    — writes a ScheduledMessage to
 *      scheduledMessages/{chatId}/{id} in Firebase + a local Room cache
 *      row, then enqueues ChatScheduledMessageWorker for that time.
 *   3. ChatScheduledMessageWorker fires later (even if the app is killed),
 *      publishes the message into the live messages/{chatId} node, and
 *      removes the scheduled entry.
 *
 * The "⏱ Scheduled" banner (ViewStub stub_scheduled_banner in activity_chat.xml)
 * is driven from the local Room cache (v1368) — no Firebase listener, so
 * opening a chat that has nothing scheduled costs one COUNT query.
 */
public class ChatScheduledSendController {

    /** Rows this far past their sendAt are assumed fired elsewhere and purged. */
    private static final long STALE_MS = 24L * 60 * 60 * 1000;

    private final ChatActivityDelegate delegate;
    /** Pending scheduled messages for this chat (this sender only), soonest first.
     *  Main-thread only — rebuilt from Room, never from a network listener. */
    private final List<ScheduledMessage> pending = new ArrayList<>();
    private volatile boolean released;
    // Lazy: built only when a banner / dialog is actually shown.
    private SimpleDateFormat bannerFmt, dialogFmt, toastFmt;

    public ChatScheduledSendController(ChatActivityDelegate delegate) {
        this.delegate = delegate;
    }

    // ── Init / cleanup ────────────────────────────────────────────────────

    /** v1368: no Firebase listener any more. Room is the source of truth
     *  (written on schedule, deleted on cancel and by the worker on fire),
     *  so the banner costs one local query and zero network on open. The
     *  caller only builds this controller when a pending row exists. */
    public void init() {
        reloadFromRoom();
    }

    public void release() {
        released = true;
    }

    // ── Banner ────────────────────────────────────────────────────────────

    private void reloadFromRoom() {
        final String chatId = delegate.getChatId();
        final String uid = delegate.getCurrentUid();
        if (chatId == null || chatId.isEmpty() || uid == null) return;
        final ScheduledMessageDao dao = delegate.getDb().scheduledMessageDao();
        delegate.getIoExecutor().execute(() -> loadAndPost(dao, chatId, uid));
    }

    /** IO thread: query Room, then publish the list to the UI thread. */
    private void loadAndPost(ScheduledMessageDao dao, String chatId, String uid) {
        dao.deleteStale(chatId, System.currentTimeMillis() - STALE_MS);
        List<ScheduledMessageEntity> rows = dao.getPendingSync(chatId, uid);
        final List<ScheduledMessage> list = new ArrayList<>(rows.size());
        for (ScheduledMessageEntity e : rows) {
            ScheduledMessage sm = new ScheduledMessage();
            sm.id = e.id;
            sm.chatId = e.chatId;
            sm.senderId = e.senderId;
            sm.senderName = e.senderName;
            sm.partnerUid = e.partnerUid;
            sm.text = e.text;
            sm.type = e.type;
            sm.fontStyle = e.fontStyle;
            sm.sendAt = e.sendAt;
            sm.createdAt = e.createdAt;
            list.add(sm);
        }
        ScheduledPendingIndex.put(chatId, !list.isEmpty());   // keep the open-path index current
        Activity a = delegate.getActivity();
        if (a == null || released) return;
        a.runOnUiThread(() -> {
            if (released) return;
            pending.clear();
            pending.addAll(list);
            updateBanner();
        });
    }

    // PERF: ll_scheduled_banner is behind a ViewStub in activity_chat.xml
    // (see layout_scheduled_banner.xml) — only inflated the first time a
    // message is actually scheduled in this chat, instead of on every
    // chat screen open (most chats never use scheduled send). Cached here
    // once inflated; use scheduledBanner(binding) to get it, never
    // reference the field directly.
    private LayoutScheduledBannerBinding scheduledBannerBinding;

    /** Lazily inflates the scheduled-banner ViewStub on first use. Safe to
     *  call repeatedly — only actually inflates once per activity lifetime. */
    private LayoutScheduledBannerBinding scheduledBanner(ActivityChatBinding binding) {
        if (scheduledBannerBinding == null) {
            View inflated = binding.stubScheduledBanner.inflate();
            inflated.setVisibility(View.GONE);   // v1369: pre-inflated banner stays hidden until updateBanner()
            scheduledBannerBinding = LayoutScheduledBannerBinding.bind(inflated);
        }
        return scheduledBannerBinding;
    }

    private void updateBanner() {
        ActivityChatBinding binding = delegate.getBinding();
        if (binding == null) return;

        if (pending.isEmpty()) {
            // Don't force-inflate just to hide it — if it was never shown
            // yet, it's already gone.
            if (scheduledBannerBinding != null) {
                scheduledBannerBinding.getRoot().setVisibility(View.GONE);
                scheduledBannerBinding.getRoot().setOnClickListener(null);
            }
            return;
        }

        ScheduledMessage soonest = pending.get(0);
        if (bannerFmt == null) bannerFmt = new SimpleDateFormat("MMM d, h:mm a", Locale.getDefault());
        String when = bannerFmt.format(new Date(soonest.sendAt));
        String preview = pending.size() == 1
                ? when + "  ·  " + truncate(soonest.text)
                : pending.size() + " messages queued  ·  next " + when;

        // PERF: only inflates the banner the first time this chat actually
        // has a scheduled message pending.
        LayoutScheduledBannerBinding sb = scheduledBanner(binding);
        sb.tvScheduledPreview.setText(preview);
        sb.getRoot().setVisibility(View.VISIBLE);
        sb.getRoot().setOnClickListener(v -> showManageDialog());
    }

    private String truncate(String text) {
        if (text == null) return "";
        return text.length() > 40 ? text.substring(0, 40) + "…" : text;
    }

    // ── Schedule picker (date + time) ────────────────────────────────────

    /** Opens the same DatePickerDialog → TimePickerDialog chain as
     *  XComposeActivity#showSchedulePicker, then queues the given text.
     *  onScheduled fires only after a successful schedule (lets the caller
     *  clear the input box etc. — mirrors how sendTextMessage clears it). */
    public void showSchedulePicker(String text, Runnable onScheduled) {
        if (text == null || text.trim().isEmpty()) {
            delegate.showToast("Type a message first, then long-press send to schedule it");
            return;
        }
        Context ctx = delegate.getActivity();
        if (ctx == null) return;

        // v1369: one-tap presets (in 1 hour / tonight / tomorrow 9 AM) + custom fallback.
        SchedulePickerHelper.show(delegate.getActivity(), sendAt -> {
            scheduleMessage(text, sendAt);
            if (onScheduled != null) onScheduled.run();
        });
        // v1369: pre-inflate the (hidden) banner stub while the picker is on screen so the
        // first schedule doesn't pay the inflate on the confirm frame.
        ActivityChatBinding b = delegate.getBinding();
        if (b != null && scheduledBannerBinding == null) {
            b.getRoot().post(() -> {
                ActivityChatBinding bb = delegate.getBinding();
                if (!released && bb != null) scheduledBanner(bb);
            });
        }
    }

    private void scheduleMessage(String text, long sendAt) {
        String chatId = delegate.getChatId();
        if (chatId == null) return;

        String scheduleId = FirebaseUtils.getScheduledMessagesRef(chatId).push().getKey();
        if (scheduleId == null) return;

        ScheduledMessage sm = new ScheduledMessage();
        sm.id          = scheduleId;
        sm.chatId      = chatId;
        sm.senderId    = delegate.getCurrentUid();
        sm.senderName  = delegate.getCurrentName();
        sm.partnerUid  = delegate.getPartnerUid();
        sm.text        = text;
        sm.type        = "text";
        sm.sendAt      = sendAt;
        sm.createdAt   = System.currentTimeMillis();

        // Firebase — single write (the worker reads it at fire time). The banner
        // no longer listens to it; Room below refreshes the banner instead.
        FirebaseUtils.getScheduledMessagesRef(chatId).child(scheduleId).setValue(sm);

        // Room — local cache so the manage-list/banner survive offline.
        delegate.getIoExecutor().execute(() -> {
            ScheduledMessageEntity e = new ScheduledMessageEntity();
            e.id         = scheduleId;
            e.chatId     = chatId;
            e.senderId   = sm.senderId;
            e.senderName = sm.senderName;
            e.partnerUid = sm.partnerUid;
            e.text       = sm.text;
            e.type       = sm.type;
            e.sendAt     = sm.sendAt;
            e.createdAt  = sm.createdAt;
            ScheduledMessageDao dao = delegate.getDb().scheduledMessageDao();
            dao.insert(e);
            loadAndPost(dao, chatId, sm.senderId);
        });

        // WorkManager — fires sendAt even if the app is killed in the meantime.
        ChatScheduledMessageWorker.schedule(delegate.getActivity(), chatId, scheduleId, sendAt);

        if (toastFmt == null) toastFmt = new SimpleDateFormat("MMM d 'at' h:mm a", Locale.getDefault());
        delegate.showToast("Message scheduled for " + toastFmt.format(new Date(sendAt)));
    }

    // ── Cancel ────────────────────────────────────────────────────────────

    private void cancelScheduled(ScheduledMessage sm) {
        String chatId = delegate.getChatId();
        if (chatId == null || sm.id == null) return;
        ChatScheduledMessageWorker.cancel(delegate.getActivity(), chatId, sm.id);
        // v1368: also drop the Firebase queue entry (was left behind before — the worker
        // would find it, and the old listener-driven banner kept showing it).
        FirebaseUtils.getScheduledMessagesRef(chatId).child(sm.id).removeValue();
        pending.remove(sm);
        updateBanner();
        final String uid = delegate.getCurrentUid();
        delegate.getIoExecutor().execute(() -> {
            ScheduledMessageDao dao = delegate.getDb().scheduledMessageDao();
            dao.deleteById(sm.id);
            if (uid != null) ScheduledPendingIndex.put(chatId, dao.countPending(chatId, uid) > 0);
        });
        delegate.showToast("Scheduled message cancelled");
    }

    // ── Manage dialog (tap the banner) ───────────────────────────────────

    private void showManageDialog() {
        Context ctx = delegate.getActivity();
        if (ctx == null || pending.isEmpty()) return;

        ScrollView scroll = new ScrollView(ctx);
        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(ctx, 20);
        container.setPadding(pad, dp(ctx, 8), pad, dp(ctx, 8));
        scroll.addView(container);

        if (dialogFmt == null) dialogFmt = new SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault());
        SimpleDateFormat fmt = dialogFmt;

        // Snapshot the list so a cancel mid-dialog can't shift indices under us.
        List<ScheduledMessage> rows = new ArrayList<>(pending);
        for (ScheduledMessage sm : rows) {
            container.addView(buildManageRow(ctx, sm, fmt));
        }

        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(ctx)
                .setTitle("Scheduled messages")
                .setView(scroll)
                .setPositiveButton("Close", null)
        .create(), com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE);
    }

    private View buildManageRow(Context ctx, ScheduledMessage sm, SimpleDateFormat fmt) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(ctx, 10), 0, dp(ctx, 10));

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textCol.setLayoutParams(colLp);

        TextView tvWhen = new TextView(ctx);
        tvWhen.setText(fmt.format(new Date(sm.sendAt)));
        tvWhen.setTextSize(11);
        tvWhen.setTypeface(tvWhen.getTypeface(), android.graphics.Typeface.BOLD);
        tvWhen.setTextColor(themeColor(ctx, android.R.attr.colorAccent, 0xFF1565C0));
        textCol.addView(tvWhen);

        TextView tvText = new TextView(ctx);
        tvText.setText(sm.text != null ? sm.text : "");
        tvText.setTextSize(15);
        tvText.setTextColor(themeColor(ctx, android.R.attr.textColorPrimary, 0xFF222222));
        tvText.setMaxLines(3);
        tvText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        textCol.addView(tvText);

        row.addView(textCol);

        ImageButton btnCancel = new ImageButton(ctx);
        btnCancel.setImageResource(com.callx.app.chat.R.drawable.ic_close);
        btnCancel.setBackgroundResource(themeRes(ctx, android.R.attr.selectableItemBackgroundBorderless));
        btnCancel.setContentDescription("Cancel");
        int btnSize = dp(ctx, 36);
        btnCancel.setLayoutParams(new LinearLayout.LayoutParams(btnSize, btnSize));
        btnCancel.setOnClickListener(v -> {
            cancelScheduled(sm);
            row.setVisibility(View.GONE);
        });
        row.addView(btnCancel);

        return row;
    }

    /** v1369: theme-aware colour (dark mode) instead of hardcoded hex. */
    private static int themeColor(Context ctx, int attr, int fallback) {
        android.util.TypedValue tv = new android.util.TypedValue();
        if (!ctx.getTheme().resolveAttribute(attr, tv, true)) return fallback;
        if (tv.resourceId != 0) {
            try { return androidx.core.content.ContextCompat.getColor(ctx, tv.resourceId); }
            catch (Exception ignored) { return fallback; }
        }
        return tv.data;
    }

    private static int themeRes(Context ctx, int attr) {
        android.util.TypedValue tv = new android.util.TypedValue();
        return ctx.getTheme().resolveAttribute(attr, tv, true) ? tv.resourceId : 0;
    }

    private int dp(Context ctx, int value) {
        return (int) (value * ctx.getResources().getDisplayMetrics().density);
    }
}
