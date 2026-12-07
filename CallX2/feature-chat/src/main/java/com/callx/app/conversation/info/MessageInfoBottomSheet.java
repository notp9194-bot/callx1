package com.callx.app.conversation.info;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ProgressBar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MessageInfoBottomSheet — replaces MessageInfoActivity.
 *
 * The old screen was a separate full-screen Activity launched with
 * startActivity() every time a user tapped "Info" on a single selected
 * message. That meant a whole extra Window + theme/toolbar inflate +
 * Activity lifecycle stacked on top of an already-heavy ChatActivity, and
 * the same teardown again on the way back (ChatActivity's own message
 * RecyclerView has to reattach/redraw on resume) — a visible hitch right
 * when the chat is mid-interaction. A BottomSheetDialogFragment reuses the
 * host Activity's window; ChatActivity/GroupChatActivity and their message
 * lists just sit underneath, untouched, while this shows/dismisses.
 *
 * The row list itself also moved off the old ScrollView + manual addView()
 * loop (which eagerly inflated every row — and fired a Glide load for every
 * group-member avatar — synchronously on open) onto a real RecyclerView
 * (MessageInfoAdapter), so opening this no longer does work proportional to
 * how many members are in the group.
 *
 * MessageInfoRowBuilder.build() is now also run off the main thread
 * (ROW_BUILD_EXECUTOR). It's cheap for a 1:1 chat (3 rows) but for a large
 * group's read/delivered/pending breakdown it's real list work — running it
 * on the sheet's opening frame was one more thing competing with the sheet's
 * own expand animation for main-thread time. A brief indeterminate spinner
 * covers the (usually sub-frame) gap; the RecyclerView only appears once
 * rows are ready to bind.
 */
public class MessageInfoBottomSheet extends BottomSheetDialogFragment {

    public static final String TAG = "MessageInfoBottomSheet";

    /**
     * Implemented by ChatActivity/GroupChatActivity. While this sheet is open
     * it fully covers the host's own message RecyclerView — nothing the user
     * does can scroll it — so there's no reason for it to keep doing scroll
     * bookkeeping (preload-ahead, read-receipt-on-scroll checks, etc.) at the
     * same time this sheet's own RecyclerView is laying out/animating open.
     * Two RecyclerViews doing layout/scroll work in the same frame is exactly
     * the kind of double-compute that causes a hitch; pausing the hidden one
     * removes it from the frame budget entirely until the sheet closes.
     */
    public interface HostRecyclerPauseListener {
        void onMessageInfoOpened();
        void onMessageInfoClosed();
    }

    private HostRecyclerPauseListener hostListener;

    @Override
    public void onAttach(@NonNull android.content.Context context) {
        super.onAttach(context);
        if (context instanceof HostRecyclerPauseListener) {
            hostListener = (HostRecyclerPauseListener) context;
        }
    }

    private static final ExecutorService ROW_BUILD_EXECUTOR = Executors.newSingleThreadExecutor();

    /** v1128: content view that belongs to the prebuilt dialog (null when the sheet builds its own). */
    @Nullable private View prebuiltContent;

    @NonNull
    @Override
    public android.app.Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        if (getActivity() instanceof SheetPoolHost) {
            final Shell shell = ((SheetPoolHost) getActivity()).takePrebuiltInfoShell();
            if (shell != null) {
                prebuiltContent = shell.content;
                return shell.dialog;
            }
        }
        return super.onCreateDialog(savedInstanceState);
    }

    /**
     * v1126: implemented by GroupChatActivity. The sheet's member/header/preview rows come from a pool the HOST
     * owns and pre-inflates at idle on chat open (prewarmPool), so the first Info tap no longer inflates ~14 rows
     * during the sheet's expand animation.
     *
     * Replaces the v1124 process-wide static pool, which (a) held views inflated with an old Activity's context
     * after that chat closed, and (b) never actually kept anything: RecyclerView.setAdapter() on a fresh sheet
     * with no other adapter attached calls RecycledViewPool.clear() (onAdapterChanged, attachCount == 0), and so
     * did onDestroyView's setAdapter(null). The sheet now uses swapAdapter(), which does not clear the pool.
     * The pool is NOT shared with the chat's message list (viewType ints collide, different holder classes).
     */
    public interface SheetPoolHost {
        @NonNull RecyclerView.RecycledViewPool getMessageInfoViewPool();

        /**
         * v1128: hands over (and forgets) the dialog + content view the host pre-built at idle (see
         * {@link #prewarmShell}). null = none ready -> the sheet builds its own, exactly as before. One-shot: a
         * Dialog can be shown once, so the host re-runs prewarmShell() after the sheet closes.
         */
        @Nullable default Shell takePrebuiltInfoShell() { return null; }
    }

    /** v1128: a never-shown BottomSheetDialog (Window + decor + bottom-sheet container already installed) and the
     *  sheet's content layout, both inflated with the dialog's own themed context. */
    public static final class Shell {
        final BottomSheetDialog dialog;
        final View content;
        Shell(BottomSheetDialog dialog, View content) { this.dialog = dialog; this.content = content; }
    }

    /** Receives the finished shell on the main thread. */
    public interface ShellReady { void onShell(@NonNull Shell shell); }

    /**
     * v1128: builds the sheet's own shell at idle time (like prewarmPool does for the rows). Before this every Info
     * tap paid, inside the sheet's open animation: BottomSheetDialog + PhoneWindow creation, the
     * design_bottom_sheet_dialog inflate (CoordinatorLayout + behavior) and the bottom_sheet_message_info inflate.
     * Two idle passes (window shell, then content) so no single slice is long. {@code ready} is invoked at most once;
     * nothing is delivered when the host is finishing.
     */
    public static void prewarmShell(@NonNull final android.app.Activity host, @NonNull final ShellReady ready) {
        Looper.myQueue().addIdleHandler(new android.os.MessageQueue.IdleHandler() {
            private BottomSheetDialog dialog;
            @Override public boolean queueIdle() {
                if (host.isFinishing() || host.isDestroyed()) return false;
                android.os.Trace.beginSection("MessageInfo#prewarmShell");
                try {
                    if (dialog == null) {
                        // Same constructor BottomSheetDialogFragment.onCreateDialog() uses (theme 0 -> the
                        // bottomSheetDialogTheme of the host context).
                        dialog = new BottomSheetDialog(host, 0);
                        // Installs decor + CoordinatorLayout + bottom-sheet container now. The placeholder is
                        // replaced (removeAllViews + addView) when DialogFragment calls setContentView(content).
                        dialog.setContentView(new FrameLayout(host));
                        return true;   // content inflate in the next idle pass
                    }
                    final View content = LayoutInflater.from(dialog.getContext())
                            .inflate(R.layout.bottom_sheet_message_info, null, false);
                    ready.onShell(new Shell(dialog, content));
                    dialog = null;
                    return false;
                } catch (Throwable t) {
                    dialog = null;
                    return false;   // best effort: the sheet falls back to building its own
                } finally {
                    android.os.Trace.endSection();
                }
            }
        });
    }

    /** Member rows kept warm: one sheet screen (60% height) is ~10 rows; 20 leaves room for a scroll. */
    private static final int POOL_MEMBER_MAX = 20;
    /** What prewarmPool() inflates: preview + status + 3 section headers + one screen of member rows. */
    private static final int[] PREWARM_PLAN = {
            MessageInfoAdapter.VT_PREVIEW, MessageInfoAdapter.VT_HEADER, MessageInfoAdapter.VT_HEADER,
            MessageInfoAdapter.VT_HEADER, MessageInfoAdapter.VT_STATUS,
            MessageInfoAdapter.VT_MEMBER, MessageInfoAdapter.VT_MEMBER, MessageInfoAdapter.VT_MEMBER,
            MessageInfoAdapter.VT_MEMBER, MessageInfoAdapter.VT_MEMBER, MessageInfoAdapter.VT_MEMBER,
            MessageInfoAdapter.VT_MEMBER, MessageInfoAdapter.VT_MEMBER, MessageInfoAdapter.VT_MEMBER,
            MessageInfoAdapter.VT_MEMBER };
    /** Holders inflated per idle pass — keeps each idle slice well under a frame. */
    private static final int PREWARM_PER_IDLE = 2;

    @NonNull
    public static RecyclerView.RecycledViewPool newSheetPool() {
        RecyclerView.RecycledViewPool pool = new RecyclerView.RecycledViewPool();
        pool.setMaxRecycledViews(MessageInfoAdapter.VT_MEMBER, POOL_MEMBER_MAX);
        return pool;
    }

    /**
     * Idle-time pre-inflate of the sheet's rows into {@code pool} (like the attach-sheet prewarm). Runs a couple
     * of holders per main-thread idle pass and stops on its own once done or when {@code host} is finishing.
     * Types already present in the pool are not inflated again, so calling it twice is harmless.
     */
    public static void prewarmPool(@NonNull final android.app.Activity host,
                                   @NonNull final RecyclerView.RecycledViewPool pool) {
        final int[] need = new int[MessageInfoAdapter.VT_EMPTY + 1];
        for (int vt : PREWARM_PLAN) need[vt]++;
        for (int vt = 0; vt < need.length; vt++) need[vt] = Math.max(0, need[vt] - pool.getRecycledViewCount(vt));
        Looper.myQueue().addIdleHandler(new android.os.MessageQueue.IdleHandler() {
            private MessageInfoAdapter factory;
            private RecyclerView parent;   // only supplies RecyclerView.LayoutParams to inflate(); never shown
            private int i;
            @Override public boolean queueIdle() {
                if (host.isFinishing() || host.isDestroyed()) return false;
                if (factory == null) {
                    factory = new MessageInfoAdapter();
                    parent = new RecyclerView(host);
                    parent.setLayoutManager(new LinearLayoutManager(host)); // generateLayoutParams needs one
                }
                int done = 0;
                android.os.Trace.beginSection("MessageInfo#prewarm");
                try {
                    while (i < PREWARM_PLAN.length && done < PREWARM_PER_IDLE) {
                        final int vt = PREWARM_PLAN[i++];
                        if (need[vt] <= 0) continue;
                        need[vt]--;
                        pool.putRecycledView(factory.createViewHolder(parent, vt)); // sets the holder's viewType
                        done++;
                    }
                } finally {
                    android.os.Trace.endSection();
                }
                if (i < PREWARM_PLAN.length) return true;
                factory = null; parent = null;
                return false;
            }
        });
    }

    public static MessageInfoBottomSheet newInstance() {
        return new MessageInfoBottomSheet();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private MaxHeightRecyclerView rv;
    private ProgressBar progressBar;
    private MessageInfoAdapter adapter;
    /** v1128: previous member rows, reused on live updates. Touched only on ROW_BUILD_EXECUTOR's single thread. */
    private final MessageInfoRowBuilder.RowCache rowCache = new MessageInfoRowBuilder.RowCache();
    /** v1128: the list the adapter shows, published for the background diff (written on main, read on the executor). */
    private volatile List<MessageInfoRow> shownRows = java.util.Collections.emptyList();
    /** Last complete render state. Live group receipt callbacks often send
     * only the three receipt buckets; retaining the base metadata prevents
     * those updates from collapsing the sheet back to a blank "Sent" row. */
    private MessageInfoData currentData;
    private long renderVersion;
    /** The id of the message currently rendered — set once from the bridged
     *  data, then used by updateGroupData() to reject a stray refresh meant
     *  for a different message (e.g. a slow single-value read that resolves
     *  after the user has already closed this sheet and opened another). */
    private String shownMessageId;

    @Override
    public void onStart() {
        super.onStart();
        if (hostListener != null) hostListener.onMessageInfoOpened();
        if (!(getDialog() instanceof BottomSheetDialog)) return;
        BottomSheetDialog d = (BottomSheetDialog) getDialog();
        FrameLayout bs = d.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (bs == null) return;
        BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(bs);
        behavior.setHideable(true);
        behavior.setSkipCollapsed(true);
        behavior.setFitToContents(true);
        behavior.setDraggable(true);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                              @Nullable Bundle savedInstanceState) {
        final View pre = prebuiltContent;
        if (pre != null) {
            prebuiltContent = null;
            if (pre.getParent() == null) return pre;
        }
        return inflater.inflate(R.layout.bottom_sheet_message_info, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);

        // One-shot handoff, same as the old Activity — MessageInfoBridge.set()
        // is called right before this sheet is shown. Nothing there means
        // there's nothing to show; bail with no half-drawn sheet flash.
        MessageInfoData data = MessageInfoBridge.take();
        if (data == null) {
            dismissAllowingStateLoss();
            return;
        }
        currentData = data;   // v1125: the bridge hands over ownership (take()) — no defensive copies
        shownMessageId = currentData.messageId;
        final MessageInfoData initialRenderData = currentData;
        final long initialVersion = renderVersion;

        rv = v.findViewById(R.id.rv_message_info);
        progressBar = v.findViewById(R.id.progress_message_info);
        rv.setMaxHeightPx((int) (getResources().getDisplayMetrics().heightPixels * 0.6f));
        rv.setLayoutManager(new LinearLayoutManager(requireContext()));
        rv.setItemViewCacheSize(8);
        rv.setItemAnimator(null);
        if (getActivity() instanceof SheetPoolHost) {
            rv.setRecycledViewPool(((SheetPoolHost) getActivity()).getMessageInfoViewPool());
        }
        adapter = new MessageInfoAdapter();
        // v1126: swapAdapter, not setAdapter — setAdapter() clears a shared pool that has no other adapter
        // attached (RecycledViewPool.onAdapterChanged), which threw the prewarmed/reused rows away every open.
        rv.swapAdapter(adapter, false);

        v.findViewById(R.id.iv_sheet_close).setOnClickListener(x -> dismiss());

        final android.content.Context appCtx = requireContext().getApplicationContext();
        ROW_BUILD_EXECUTOR.execute(() -> {
            List<MessageInfoRow> rows = MessageInfoRowBuilder.build(appCtx, initialRenderData, rowCache);
            mainHandler.post(() -> {
                // Fragment may have been dismissed while rows were building
                // on the background thread — view's gone, nothing to bind.
                if (!isAdded() || getView() == null || adapter == null) return;
                // NOTE: intentionally NOT gated on `initialVersion != renderVersion`
                // for the visibility flip below. GroupChatActivity's live receipt
                // correction (fresh Firebase read + GroupMessageReadObserver) can
                // call updateGroupData() and bump renderVersion before this,
                // this sheet's OWN first build, finishes — if the row *content*
                // is skipped in favor of the fresher one, that's correct, but the
                // ProgressBar→RecyclerView swap must still happen here since
                // updateGroupData()'s own callback never touches those views.
                // Skipping it left the spinner spinning forever even though rows
                // had already been submitted underneath it.
                if (initialVersion == renderVersion) { adapter.submitList(rows); shownRows = adapter.currentRows(); }
                progressBar.setVisibility(View.GONE);
                rv.setVisibility(View.VISIBLE);
            });
        });
    }

    /**
     * Re-renders this sheet from fresher data — the group-chat WhatsApp-level
     * fix. Message Info used to be a single-shot render off whatever
     * m.readBy/deliveredBy happened to hold at the instant it was opened,
     * which could show every member as "Pending" even seconds after someone
     * genuinely opened the chat and read it, if the sender's local copy of
     * the message hadn't caught the Firebase update yet. Callers (currently
     * GroupChatActivity, both for its initial fresh-Firebase-read correction
     * and for every subsequent live receipt it observes) call this any
     * number of times after the sheet is already showing; each call rebuilds
     * the row list off the same background executor the initial build uses,
     * so a long member list never costs a main-thread rebuild.
     *
     * A no-op if the sheet has since been dismissed, or if newData belongs to
     * a different message than the one currently shown (defensive — avoids a
     * slow-to-resolve read from clobbering a sheet the user has since
     * navigated away from and reopened for another message).
     */
    public void updateGroupData(@NonNull MessageInfoData newData) {
        if (!isAdded() || adapter == null) return;
        if (shownMessageId != null && newData.messageId != null
                && !shownMessageId.equals(newData.messageId)) return;
        if (currentData == null) return;

        // v1125: live callbacks (fresh read + observer ticks) often re-deliver the same receipts — nothing to rebuild.
        if (currentData.isGroup && newData.isGroup && sameReceipts(currentData, newData)
                && (newData.totalOthers <= 0 || newData.totalOthers == currentData.totalOthers)) return;

        // GroupChatActivity deliberately sends a lightweight receipt delta.
        // Merge it with the original preview/sent metadata before rebuilding.
        MessageInfoData snapshot = copyData(currentData);
        if (snapshot.isGroup && newData.isGroup) {
            snapshot.messageId = newData.messageId != null
                    ? newData.messageId : snapshot.messageId;
            if (newData.totalOthers > 0) snapshot.totalOthers = newData.totalOthers;
            snapshot.readBy.clear();
            snapshot.readBy.addAll(newData.readBy);
            snapshot.deliveredOnly.clear();
            snapshot.deliveredOnly.addAll(newData.deliveredOnly);
            snapshot.pending.clear();
            snapshot.pending.addAll(newData.pending);
        } else {
            snapshot = copyData(newData);
        }
        currentData = snapshot;
        final MessageInfoData renderData = copyData(snapshot);
        final long version = ++renderVersion;
        final android.content.Context appCtx = requireContext().getApplicationContext();
        ROW_BUILD_EXECUTOR.execute(() -> {
            List<MessageInfoRow> rows = MessageInfoRowBuilder.build(appCtx, renderData, rowCache);
            // v1128: the DiffUtil pass (O(members)) used to run inside submitList() on the main thread, on every
            // receipt tick. It now runs here, against the snapshot the adapter is showing; main only dispatches.
            final List<MessageInfoRow> base = shownRows;
            final androidx.recyclerview.widget.DiffUtil.DiffResult diff =
                    base.isEmpty() ? null : MessageInfoAdapter.diff(base, rows);
            mainHandler.post(() -> {
                if (!isAdded() || getView() == null || adapter == null
                        || version != renderVersion) return;
                if (diff == null) adapter.submitList(rows); else adapter.applyDiff(base, rows, diff);
                shownRows = adapter.currentRows();
                // Same spinner-stuck fix as the initial build: if a live
                // receipt correction resolves before this sheet's own
                // first build finished, that first build's post gets
                // skipped by the version check above — so this callback
                // must also be able to reveal the list itself.
                if (progressBar != null) progressBar.setVisibility(View.GONE);
                if (rv != null) rv.setVisibility(View.VISIBLE);
            });
        });
    }

    @Override
    public void onDetach() {
        hostListener = null;
        super.onDetach();
    }

    @Override
    public void onDismiss(@NonNull android.content.DialogInterface dialog) {
        super.onDismiss(dialog);
        if (hostListener != null) hostListener.onMessageInfoClosed();
    }

    @Override
    public void onDestroyView() {
        mainHandler.removeCallbacksAndMessages(null);
        // v1126: swapAdapter(null, true) recycles the rows into the host's pool WITHOUT the clear() that
        // setAdapter(null) triggers — so the next Info / Seen-by open binds them instead of inflating.
        if (rv != null) rv.swapAdapter(null, true);
        rv = null;
        progressBar = null;
        adapter = null;
        shownRows = java.util.Collections.emptyList();
        currentData = null;
        super.onDestroyView();
    }

    private static boolean sameReceipts(MessageInfoData a, MessageInfoData b) {
        return sameList(a.readBy, b.readBy) && sameList(a.deliveredOnly, b.deliveredOnly)
                && sameList(a.pending, b.pending);
    }

    private static boolean sameList(List<MessageInfoData.MemberReceipt> x, List<MessageInfoData.MemberReceipt> y) {
        if (x.size() != y.size()) return false;
        for (int i = 0; i < x.size(); i++) {
            final MessageInfoData.MemberReceipt p = x.get(i), q = y.get(i);
            if (p == q) continue;
            if (!java.util.Objects.equals(p.uid, q.uid) || !java.util.Objects.equals(p.name, q.name)
                    || !java.util.Objects.equals(p.photoUrl, q.photoUrl)
                    || !java.util.Objects.equals(p.timestamp, q.timestamp)
                    || p.avatarVersion != q.avatarVersion) return false;
        }
        return true;
    }

    private static MessageInfoData copyData(MessageInfoData source) {
        MessageInfoData copy = new MessageInfoData();
        copy.messageId = source.messageId;
        copy.previewLabel = source.previewLabel;
        copy.messageType = source.messageType;
        copy.isGroup = source.isGroup;
        copy.isOutgoing = source.isOutgoing;
        copy.sentAt = source.sentAt;
        copy.deliveredAt = source.deliveredAt;
        copy.readAt = source.readAt;
        copy.incomingStatus = source.incomingStatus;
        copy.totalOthers = source.totalOthers;
        // v1125: MemberReceipt is immutable (all final fields) — share the instances, copy only the lists.
        copy.readBy.addAll(source.readBy);
        copy.deliveredOnly.addAll(source.deliveredOnly);
        copy.pending.addAll(source.pending);
        return copy;
    }
}
