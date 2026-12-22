package com.callx.app.conversation.controllers;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.app.ActivityCompat;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;
import com.callx.app.chat.ui.ViewOnceIconView;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * WhatsApp-style attach-sheet media: a 4-column "Recents" grid — camera
 * tile at position 0 (see RecentMediaGridAdapter) followed by recent
 * gallery thumbnails — that sits right after the Poll/Payment/Event/AI
 * images icon grid. The grid's first ~1.5 rows are already visible at the
 * collapsed peek height (see the peekHeight computation below); dragging
 * the sheet up reveals the rest.
 *
 * Tapping a thumbnail toggles a numbered multi-select (MediaSelectionState),
 * same as WhatsApp/Telegram. A tap no longer forces the sheet open: the
 * caption/send bar (selection_bar) is pinned to the visible bottom edge
 * even while the sheet is collapsed, and the sheet only expands when the
 * user drags it or scrolls the grid. Once expanded, a strip of everything
 * picked (across folders) shows above the caption field; long-pressing a
 * thumbnail opens a larger preview; the grid has a fast-scroller and a
 * floating month chip while scrolling. The bar fires Callbacks#onMediaSend
 * with the full ordered selection.
 *
 * Both ChatMediaController (1-1 chat) and GroupChatActivity (group chat)
 * inflate the same bottom_sheet_attach.xml, so this is a single shared
 * binder instead of two copies of the same wiring drifting apart.
 */
public final class AttachSheetRecentMediaBinder {

    /** Max images pre-compressed in the background per selection (same as ImageCompressor's own cap). */
    private static final int PRECOMPRESS_MAX = 8;

    private AttachSheetRecentMediaBinder() {}

    private static final int RECENT_MEDIA_LIMIT = 60;
    private static final int GRID_PAGE_SIZE = 120;
    // v963: after the first page lands, keep pulling pages in the background until this many items are loaded
    // (then paging continues on scroll). The grid used to stop at 60 items until the user scrolled it.
    private static final int PREFETCH_TARGET = 240;
    private static final int PREFETCH_TARGET_LOW_END = 120;
    /** Heavy background work (folder scan, paging cascade) waits until the open animation has settled. */
    private static final long OPEN_SETTLE_MS = 320L;
    /** Pause between background paging-cascade pages (keeps scroll / decode smooth while the library fills in). */
    private static final long CASCADE_GAP_MS = 120L;
    // v963: start the next page this many rows BEFORE the end of what is loaded (was 2).
    private static final int PAGE_AHEAD_ROWS = 6;
    // Sheet sizing now lives in Layouter (grid height = real available height,
    // not a fixed 560dp); this is only the pre-layout fallback.
    // Fraction of the sheet's collapsed→expanded drag distance over which the
    // icon grid fades out and the "Recents" header fades in. Kept short
    // (first 35% of the drag) so the crossfade finishes well before the user
    // reaches full expansion, matching the reference screenshots.
    private static final float FADE_FRACTION = 0.35f;
    // How much of the Recents grid to reveal below the collapsed icon grid —
    // one full row (1.0) plus half of the next row peeking out, matching the
    // reference screenshot exactly.
    private static final float PEEK_GRID_ROWS = 1.5f;
    private static final int GRID_TOP_MARGIN_DP = 14; // recents_grid's layout_marginTop
    private static final int SHEET_BOTTOM_PADDING_DP = 12; // sheet_scroll_content's paddingBottom

    /**
     * Owns every size-related decision for the sheet so they can't drift apart:
     *
     *  - FILL mode (enough media to fill the screen): the grid is sized to the
     *    REAL available height (screen ceiling − fixed top area), not a
     *    hardcoded 560dp. While dragging up, the icon grid / "Recents" header
     *    only crossfade (alpha, never GONE — see top_swap in the layout), and
     *    the grid slides up by the height the icon grid frees, so the sheet's
     *    layout height never changes mid-drag (the old GONE toggle made the
     *    whole content jump). At STATE_EXPANDED the grid's bottom lands exactly
     *    on the sheet's bottom.
     *  - NON-FILL mode (few items): no crossfade, no slide — the sheet is just
     *    as tall as its content, like before.
     *  - Bottom padding on the grid = nav-bar/keyboard inset (+ the floating
     *    selection bar's height while something is selected) so the last row
     *    is never hidden behind either.
     *  - The selection bar's bottom margin follows the nav-bar / keyboard
     *    inset, so the caption field is never covered by the IME.
     */
    private static final class Layouter {
        final AppCompatActivity activity;
        final BottomSheetDialog sheet;
        final BottomSheetBehavior<android.widget.FrameLayout> behavior;
        final View topContent, iconGrid, header, selectionBar;
        final View[] belowGrid; // recents_empty / allow button — shifted together with the grid
        final RecyclerView grid;
        int cellPx;
        int cols = 4;
        GridLayoutManager gridLm;
        int[] preloadSize;
        View sheetRoot, dateChip;
        RecyclerView strip;
        SelectedPreviewStripAdapter stripAdapter;
        boolean collapsed = true;
        int lastStripCount;
        int chipFirstPos = -2;
        String chipLabel = "";
        final Runnable hideChip = new Runnable() {
            @Override public void run() {
                if (dateChip == null) return;
                dateChip.animate().alpha(0f).setDuration(220).withEndAction(() -> {
                    if (dateChip.getAlpha() <= 0.01f) dateChip.setVisibility(View.INVISIBLE);
                }).start();
            }
        };
        RecentMediaGridAdapter adapter;
        MediaSelectionState selection;
        int navInset, imeInset;
        boolean fill;
        float lastSlide;
        private final android.view.animation.Interpolator fadeEasing =
                new android.view.animation.DecelerateInterpolator(1.6f);

        Layouter(AppCompatActivity activity, BottomSheetDialog sheet,
                 BottomSheetBehavior<android.widget.FrameLayout> behavior, View topContent,
                 View iconGrid, View header, View selectionBar, RecyclerView grid,
                 int cellPx, View... belowGrid) {
            this.activity = activity; this.sheet = sheet; this.behavior = behavior;
            this.topContent = topContent; this.iconGrid = iconGrid; this.header = header;
            this.selectionBar = selectionBar; this.grid = grid; this.cellPx = cellPx;
            this.belowGrid = belowGrid;
        }

        /**
         * Columns follow the real grid width (rotation, tablets, split-screen) instead of a fixed
         * 4: ~90dp per cell, never fewer than 4. Cell = usable width / columns, so the grid always
         * fills edge to edge. No-op when nothing changed, so the layout-change hook can't loop.
         */
        void applyColumns(int usableWidthPx) {
            if (usableWidthPx <= 0) return;
            int c = Math.max(4, usableWidthPx / dp(90));
            int cell = usableWidthPx / c;
            if (c == cols && cell == cellPx) return;
            cols = c;
            cellPx = cell;
            if (gridLm != null) gridLm.setSpanCount(c);
            if (adapter != null) adapter.setCellSize(cell);
            if (preloadSize != null) { preloadSize[0] = cell; preloadSize[1] = cell; }
            update();
        }

        /** Bar height incl. the preview strip when it is (about to be) shown. */
        private int barHeight() {
            int h = selectionBar != null ? selectionBar.getHeight() : 0;
            if (h > 0) return h;
            return dp(66) + (strip != null && strip.getVisibility() == View.VISIBLE ? dp(60) : 0);
        }

        /**
         * Keeps the caption/send bar on the VISIBLE bottom edge. The bar is laid out at the
         * sheet's bottom, which is off-screen while the sheet is collapsed; translation (no
         * relayout) lifts it by exactly the hidden part, so a tap can select without expanding.
         */
        boolean barHosted;

        /**
         * v963 FIX (caption bar missing while the sheet is collapsed): the bar used to live INSIDE the sheet
         * and was lifted by translationY to the visible edge, which depends on the sheet's laid-out geometry
         * and failed to show it in the peek state. Now the bar is re-parented once into the dialog's own
         * full-window FrameLayout (above the sheet), anchored to the window bottom — always on screen,
         * in collapsed / dragging / expanded alike, independent of the sheet's size.
         */
        void hostBarInWindow() {
            if (barHosted || selectionBar == null || sheetRoot == null) return;
            android.view.ViewParent sheetContainer = sheetRoot.getParent();          // design_bottom_sheet
            android.view.ViewParent coordinator = sheetContainer != null ? sheetContainer.getParent() : null;
            android.view.ViewParent host = coordinator != null ? coordinator.getParent() : null;
            if (!(host instanceof android.widget.FrameLayout)) return;              // unknown structure: keep pinBar()
            if (!(selectionBar.getParent() instanceof ViewGroup)) return;
            ViewGroup.LayoutParams old = selectionBar.getLayoutParams();
            int ms = 0, me = 0, mt = 0;
            if (old instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) old;
                ms = m.leftMargin; me = m.rightMargin; mt = m.topMargin;
            }
            int w = sheetRoot.getWidth() > 0 ? sheetRoot.getWidth() - ms - me : ViewGroup.LayoutParams.MATCH_PARENT;
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    w, ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
            lp.leftMargin = ms; lp.rightMargin = me; lp.topMargin = mt;
            lp.bottomMargin = dp(10) + bottomInset();
            ((ViewGroup) selectionBar.getParent()).removeView(selectionBar);
            ((android.widget.FrameLayout) host).addView(selectionBar, lp);
            selectionBar.setTranslationY(0f);
            selectionBar.bringToFront();
            barHosted = true;
            selectionBar.post(this::update);
        }

        void pinBar() {
            if (selectionBar == null || sheetRoot == null) return;
            if (barHosted) { if (selectionBar.getTranslationY() != 0f) selectionBar.setTranslationY(0f); return; }
            View container = (View) sheetRoot.getParent();
            if (container == null || !(container.getParent() instanceof View)) return;
            int parentH = ((View) container.getParent()).getHeight();
            if (parentH <= 0) return;
            int sheetBottom = container.getTop() + sheetRoot.getBottom();
            selectionBar.setTranslationY(Math.min(0, parentH - sheetBottom));
        }

        /** Preview strip shows only outside the collapsed peek (it would cover the grid there). */
        void refreshStrip() {
            if (strip == null || stripAdapter == null || selection == null) return;
            boolean want = !selection.isEmpty() && !collapsed;
            int vis = want ? View.VISIBLE : View.GONE;
            boolean flipped = strip.getVisibility() != vis;
            if (flipped) strip.setVisibility(vis);
            if (want) {
                java.util.List<RecentMediaLoader.Item> now = selection.items();
                stripAdapter.submit(now);
                if (now.size() > lastStripCount) strip.scrollToPosition(now.size() - 1);
                lastStripCount = now.size();
            } else if (selection.isEmpty()) {
                lastStripCount = 0;
            }
            if (flipped && selectionBar != null) selectionBar.post(this::update); // bar height changed
        }

        void onStateChanged(int newState) {
            boolean nowCollapsed = newState == BottomSheetBehavior.STATE_COLLAPSED;
            if (nowCollapsed == collapsed) return;
            collapsed = nowCollapsed;
            refreshStrip();
            pinBar();
        }

        /** Floating month label while the grid scrolls (first visible media item's month). */
        void onGridScrolled(RecyclerView rv, int dy) {
            if (dateChip == null || adapter == null || dy == 0) return;
            GridLayoutManager lm = (GridLayoutManager) rv.getLayoutManager();
            if (lm == null) return;
            int first = lm.findFirstVisibleItemPosition();
            if (first == RecyclerView.NO_POSITION) return;
            if (first != chipFirstPos) {
                chipFirstPos = first;
                RecentMediaLoader.Item it = adapter.itemAt(first);
                if (it == null) it = adapter.itemAt(first + 1); // position 0 is the camera tile
                if (it != null && it.dateAddedSec > 0) {
                    String label = monthFormat().format(new java.util.Date(it.dateAddedSec * 1000L));
                    if (!label.equals(chipLabel)) {
                        chipLabel = label;
                        ((android.widget.TextView) dateChip).setText(label);
                    }
                }
            }
            if (chipLabel.isEmpty()) return;
            dateChip.setTranslationY(grid.getTop() + grid.getTranslationY() + dp(8));
            dateChip.removeCallbacks(hideChip);
            if (dateChip.getVisibility() != View.VISIBLE) dateChip.setVisibility(View.VISIBLE);
            if (dateChip.getAlpha() < 1f) dateChip.animate().alpha(1f).setDuration(120).withEndAction(null).start();
            dateChip.postDelayed(hideChip, 900);
        }

        private static java.text.SimpleDateFormat sMonthFmt;
        private static java.util.Locale sMonthLoc;
        /** Built on first scroll (not per open) and shared per locale; main-thread only. */
        private static java.text.SimpleDateFormat monthFormat() {
            java.util.Locale loc = java.util.Locale.getDefault();
            if (sMonthFmt == null || !loc.equals(sMonthLoc)) {
                sMonthFmt = new java.text.SimpleDateFormat(
                        android.text.format.DateFormat.getBestDateTimePattern(loc, "MMMM yyyy"), loc);
                sMonthLoc = loc;
            }
            return sMonthFmt;
        }

        int dp(float v) { return Math.round(dpToPx(activity, v)); }

        int bottomInset() { return Math.max(navInset, imeInset); }

        /** Height the icon grid frees up when it crossfades to the (shorter) header. */
        int delta() {
            if (iconGrid == null || header == null) return 0;
            return Math.max(0, iconGrid.getHeight() - header.getHeight());
        }

        int gridPadBottom() {
            int pad = bottomInset();
            if (selection != null && !selection.isEmpty() && selectionBar != null) {
                pad += barHeight() + dp(20); // bar + its top/bottom margins
            }
            return pad;
        }

        void setInsets(int nav, int ime) {
            if (nav == navInset && ime == imeInset) return;
            navInset = nav; imeInset = ime;
            update();
        }

        private boolean updatePending;
        private int lastMaxH = -1, lastPeekH = -1;
        private final Runnable updateRunnable = () -> { updatePending = false; doUpdate(); };

        /** Coalesced: any number of calls within a frame collapse into ONE layout pass. */
        void update() {
            if (updatePending) return;
            updatePending = true;
            grid.postOnAnimation(updateRunnable);
        }

        /** Immediate variant for the few places that need sizes settled before the next statement. */
        void updateNow() {
            if (updatePending) { grid.removeCallbacks(updateRunnable); updatePending = false; }
            doUpdate();
        }

        private void doUpdate() {
            android.os.Trace.beginSection("AttachSheet#layoutUpdate");
            try { doUpdateImpl(); } finally { android.os.Trace.endSection(); }
        }

        private void doUpdateImpl() {
            // Selection bar rides above the nav bar / keyboard.
            if (selectionBar != null && selectionBar.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) selectionBar.getLayoutParams();
                int want = dp(10) + bottomInset();
                if (mlp.bottomMargin != want) { mlp.bottomMargin = want; selectionBar.setLayoutParams(mlp); }
            }
            int padB = gridPadBottom();
            if (grid.getPaddingBottom() != padB) {
                grid.setPadding(grid.getPaddingLeft(), grid.getPaddingTop(), grid.getPaddingRight(), padB);
            }

            int count = adapter != null ? adapter.getItemCount() : 1;
            int rows = Math.max(1, (count + cols - 1) / cols);
            int needed = rows * cellPx + padB;
            int ceiling = computeMaxSheetHeightPx(activity, sheet);
            int top = topContent.getHeight();
            if (top <= 0) { // not laid out yet — first real update comes from the layout listener
                setGridHeight(Math.min(needed, dp(560)));
                if (ceiling > 0) { behavior.setMaxHeight(ceiling); lastMaxH = -1; }
                return;
            }

            int d = delta();
            int spacing = dp(GRID_TOP_MARGIN_DP + SHEET_BOTTOM_PADDING_DP);
            int maxG = ceiling > 0 ? Math.max(cellPx, ceiling + d - top - spacing) : dp(560);
            fill = d > 0 && ceiling > 0 && needed >= maxG;
            int g = Math.min(maxG, needed);
            setGridHeight(g);

            // FILL: expanded sheet == ceiling (grid slid up by d). NON-FILL: sheet == its content.
            int expandedH = fill ? ceiling : top + spacing + g;
            if (ceiling > 0) expandedH = Math.min(ceiling, expandedH);
            // Only touch the behavior when a value really changed: each call is a requestLayout().
            if (expandedH != lastMaxH) { behavior.setMaxHeight(expandedH); lastMaxH = expandedH; }
            final int peek = Math.min(top + Math.round(cellPx * PEEK_GRID_ROWS), expandedH);
            if (peek != lastPeekH) { behavior.setPeekHeight(peek); lastPeekH = peek; }
            onSlide(lastSlide); // re-apply visuals if fill/non-fill just flipped
            pinBar();
        }

        private void setGridHeight(int px) {
            ViewGroup.LayoutParams lp = grid.getLayoutParams();
            if (lp.height != px) { lp.height = px; grid.setLayoutParams(lp); }
        }

        /** Drag progress 0 (peek) … 1 (expanded). Alpha/translation only — never touches layout. */
        void onSlide(float slideOffset) {
            lastSlide = slideOffset;
            float t = fill ? Math.max(0f, Math.min(1f, slideOffset)) / FADE_FRACTION : 0f;
            t = Math.max(0f, Math.min(1f, t));
            float eased = fadeEasing.getInterpolation(t);
            float drift = dpToPx(activity, 14f);

            if (iconGrid != null) {
                iconGrid.setAlpha(1f - eased);
                iconGrid.setTranslationY(-drift * eased);
                float scale = 1f - 0.04f * eased;
                iconGrid.setScaleX(scale);
                iconGrid.setScaleY(scale);
                // INVISIBLE (not GONE): keeps top_swap's height constant; still blocks taps.
                iconGrid.setVisibility(1f - eased <= 0.02f ? View.INVISIBLE : View.VISIBLE);
            }
            if (header != null) {
                header.setAlpha(eased);
                header.setTranslationY(drift * (1f - eased));
                header.setVisibility(eased <= 0.02f ? View.INVISIBLE : View.VISIBLE);
            }
            // Grid slides up into the space the icon grid freed, only once the icons are mostly gone (no overlap).
            float shiftT = fill ? Math.max(0f, Math.min(1f, (eased - 0.4f) / 0.6f)) : 0f;
            float shift = delta() * shiftT;
            grid.setTranslationY(-shift);
            for (View v : belowGrid) if (v != null) v.setTranslationY(-shift);
            pinBar();
        }
    }

    public interface Callbacks {
        void onCameraTapped();
        /**
         * "More apps" row in the Recents ▾ dropdown was tapped — hand off to
         * whatever the surface's own document/file chooser is (ChatMediaController
         * and GroupChatActivity both already wire opt_document to this same
         * system content-chooser flow; reuse it here instead of duplicating it).
         */
        void onMoreAppsRequested();
        /**
         * "See more" row in the Recents ▾ dropdown was tapped — hand off to the
         * surface's system Photos picker, i.e. the exact same flow opt_gallery
         * already triggers.
         */
        void onSeeMoreRequested();
        /**
         * Fired when the user taps Send on the selection bar with 1+ items picked.
         * @param isHD whether the WhatsApp-style HD toggle (top-right of the
         *             expanded "Recents" header) was ON at send time — true
         *             means images should be compressed at the higher HD cap
         *             instead of the default/Standard cap.
         * @param isViewOnce whether the view-once toggle (selection bar,
         *             next to the caption field) was ON at send time — true
         *             means the resulting message should be tagged view-once
         *             (single flag for the whole batch, same as WhatsApp).
         */
        void onMediaSend(List<RecentMediaLoader.Item> items, String caption, boolean isHD, boolean isViewOnce);
        /**
         * "Edit" (pencil) was tapped in the selection bar with 1+ items
         * picked — hand the ordered selection off to MediaEditActivity
         * instead of sending straight away. Same isHD/caption plumbing as
         * onMediaSend so the editor can seed its HD toggle/caption field
         * and hand both back once the user hits Send there.
         */
        void onMediaEdit(List<RecentMediaLoader.Item> items, String caption, boolean isHD);
    }

    /**
     * Per-screen knobs, so a surface configures the shared sheet instead of
     * reaching into its views after inflate (Status used to hide 7 chip ids by
     * hand and still showed a dead Audio chip + HD toggle).
     * Defaults = the full chat sheet.
     */
    public static final class Config {
        int[] hiddenViewIds = new int[0];
        int maxSelection = MediaSelectionState.MAX_SELECTION;
        boolean supportsViewOnce = true;
        boolean showHdToggle = true;
        int mediaTypes = RecentMediaLoader.MEDIA_ALL;
        String draftKey = null;
        boolean precompress = false;

        /** true = start compressing selected images in the background so Send skips that wait. */
        public Config precompress(boolean enabled) { this.precompress = enabled; return this; }

        /**
         * Key under which the unsent selection/caption draft is kept (rotation / accidental
         * dismiss). Default = host Activity class + its String intent extras (so each chat/group
         * gets its own draft). Pass an explicit key if the surface knows a better id.
         */
        public Config draftKey(String key) { this.draftKey = key; return this; }

        /** Views (icon-grid chips, toggles, …) to hide for this surface. */
        public Config hide(int... viewIds) { this.hiddenViewIds = viewIds; return this; }
        /** Max items one send/post may carry (toast shown past it). */
        public Config maxSelection(int max) { this.maxSelection = max; return this; }
        /** false = hide the view-once toggle (surface has no view-once pipeline). */
        public Config viewOnce(boolean enabled) { this.supportsViewOnce = enabled; return this; }
        /** false = hide the HD toggle (surface ignores isHD). */
        public Config hdToggle(boolean visible) { this.showHdToggle = visible; return this; }
        /** RecentMediaLoader.MEDIA_ALL / MEDIA_IMAGES / MEDIA_VIDEOS. */
        public Config mediaTypes(int types) { this.mediaTypes = types; return this; }
    }

    public static void bind(AppCompatActivity activity, BottomSheetDialog sheet, View sheetRoot,
                             ExecutorService mediaQueryExecutor, Callbacks callbacks) {
        bind(activity, sheet, sheetRoot, mediaQueryExecutor, new Config(), callbacks);
    }

    /**
     * Back-compat overload.
     * @param supportsViewOnce whether this surface has a view-once pipeline
     *        wired up on the sending side (currently 1-1 chat only — group
     *        chat has no ChatViewOnceController equivalent yet). When false,
     *        the toggle button is hidden entirely instead of sitting there
     *        as a dead/misleading control.
     */
    public static void bind(AppCompatActivity activity, BottomSheetDialog sheet, View sheetRoot,
                             ExecutorService mediaQueryExecutor, boolean supportsViewOnce, Callbacks callbacks) {
        bind(activity, sheet, sheetRoot, mediaQueryExecutor, new Config().viewOnce(supportsViewOnce), callbacks);
    }

    /** One-shot: prebind + open in one go (legacy call sites, e.g. Status, that do not prebuild). */
    public static void bind(AppCompatActivity activity, BottomSheetDialog sheet, View sheetRoot,
                             ExecutorService mediaQueryExecutor, Config config, Callbacks callbacks) {
        prebind(activity, sheet, sheetRoot, mediaQueryExecutor, config, callbacks).open();
    }

    /**
     * A sheet whose structural wiring (view lookups, adapters, layout manager, Glide preloader, scroll /
     * layout / insets listeners, click listeners, behavior callback) is already done. Everything that
     * depends on "the user just tapped Attach" (draft restore, permission re-check, cache paint, first-page
     * load, paging cascade) runs in {@link #open()}. A Bound belongs to ONE dialog and is single-use, so
     * there is no per-open state to reset: selection / HD / view-once all start fresh with the dialog.
     */
    public static final class Bound {
        private Runnable opener;
        private Runnable late;
        private Bound(Runnable opener, Runnable late) { this.opener = opener; this.late = late; }

        /** Main thread. Optional second idle slot of the prebind (Glide preloader etc.). Idempotent; open() calls it if still pending. */
        public void finishPrebind() {
            final Runnable l = late;
            late = null;
            if (l == null) return;
            android.os.Trace.beginSection("AttachSheet#prebindLate");
            try { l.run(); } finally { android.os.Trace.endSection(); }
        }

        /** Main thread, right before {@code sheet.show()}. Idempotent. */
        public void open() {
            finishPrebind();
            final Runnable r = opener;
            opener = null;
            if (r == null) return;
            android.os.Trace.beginSection("AttachSheet#bind");   // macrobenchmark: AttachSheetBenchmark (now tap-time only)
            try { r.run(); } finally { android.os.Trace.endSection(); }
        }
    }

    /**
     * Does all tap-independent wiring (safe to run at idle, long before the user taps Attach).
     * {@code callbacks} must be stable for the lifetime of the sheet (a host-scoped object).
     */
    public static Bound prebind(AppCompatActivity activity, BottomSheetDialog sheet, View sheetRoot,
                             ExecutorService mediaQueryExecutor, Config config, Callbacks callbacks) {
        android.os.Trace.beginSection("AttachSheet#prebind");
        try {
            return prebindImpl(activity, sheet, sheetRoot, mediaQueryExecutor, config, callbacks);
        } finally {
            android.os.Trace.endSection();
        }
    }

    private static Bound prebindImpl(AppCompatActivity activity, BottomSheetDialog sheet, View sheetRoot,
                             ExecutorService mediaQueryExecutor, Config config, Callbacks callbacks) {
        final Config cfg = config != null ? config : new Config();
        for (int id : cfg.hiddenViewIds) {
            View hidden = sheetRoot.findViewById(id);
            if (hidden != null) hidden.setVisibility(View.GONE);
        }
        RecyclerView grid       = sheetRoot.findViewById(R.id.recents_grid);
        View recentsEmpty       = sheetRoot.findViewById(R.id.recents_empty);
        View topContent         = sheetRoot.findViewById(R.id.top_content);
        View iconGridSection    = sheetRoot.findViewById(R.id.icon_grid_section);
        View expandedHeader     = sheetRoot.findViewById(R.id.expanded_header);
        View closeBtn           = sheetRoot.findViewById(R.id.btn_close_sheet);
        View selectionBar       = sheetRoot.findViewById(R.id.selection_bar);
        EditText captionInput   = sheetRoot.findViewById(R.id.selection_caption_input);
        View sendBtn            = sheetRoot.findViewById(R.id.btn_selection_send);
        TextView sendCount      = sheetRoot.findViewById(R.id.selection_send_count);
        View editBtn            = sheetRoot.findViewById(R.id.btn_selection_edit);
        RecyclerView selectionStrip = sheetRoot.findViewById(R.id.selection_strip);
        View dateChip           = sheetRoot.findViewById(R.id.recents_date_chip);
        if (grid == null || topContent == null) return new Bound(null, null); // older/replaced layout — skip silently

        View hdToggle           = sheetRoot.findViewById(R.id.btn_hd_toggle);
        View viewOnceToggle     = sheetRoot.findViewById(R.id.btn_selection_view_once);
        View recentsDropdownRow = sheetRoot.findViewById(R.id.recents_dropdown_row);
        TextView recentsTitle   = sheetRoot.findViewById(R.id.recents_title);
        if (closeBtn != null) closeBtn.setOnClickListener(x -> sheet.dismiss());

        // View-once toggle — OFF by default, one flag for the whole selection
        // (same UX as WhatsApp: you can't mix normal + view-once in one send).
        // Mirrors ChatActivity#setViewOnceMode's tint swap exactly so the
        // control reads identically whether it's the input-bar button or
        // this one — active = purple, idle = grey.
        final boolean[] viewOnceEnabled = {false};
        // Draft saver (assigned once the caption field / selection exist, see "Draft" below).
        final Runnable[] saveDraftRef = {null};
        // Pre-compress sync (assigned once selection exists); null-safe so the HD toggle can call it early.
        final Runnable[] syncPrecompressRef = {null};
        final boolean[] sendInFlight = {false};
        if (viewOnceToggle instanceof ViewOnceIconView) {
            if (!cfg.supportsViewOnce) {
                viewOnceToggle.setVisibility(View.GONE);
            } else {
                updateViewOnceToggleVisual((ViewOnceIconView) viewOnceToggle, false);
                viewOnceToggle.setOnClickListener(x -> {
                    viewOnceEnabled[0] = !viewOnceEnabled[0];
                    updateViewOnceToggleVisual((ViewOnceIconView) viewOnceToggle, viewOnceEnabled[0]);
                    if (saveDraftRef[0] != null) saveDraftRef[0].run();
                });
            }
        }

        BottomSheetBehavior<android.widget.FrameLayout> behavior = sheet.getBehavior();

        // Root-cause fix for the "sheet bottom floats above the nav bar on
        // first expand" bug: every maxHeight ceiling below this used to be
        // computed off the HOST ACTIVITY's window/decorView. But
        // BottomSheetDialog opens its OWN separate Window — on an
        // edge-to-edge activity that dialog window doesn't automatically
        // inherit the activity's edge-to-edge state or inset dispatch, so
        // measuring against the activity window could disagree with what
        // CoordinatorLayout inside the DIALOG's window actually gets,
        // especially on the very first frame before the dialog's own
        // WindowInsets have been dispatched. Force this dialog's window to
        // edge-to-edge explicitly so it draws full-bleed behind the nav bar
        // exactly like the rest of the chat screen, and do all ceiling
        // math (below) off THIS window's decorView/insets instead of the
        // activity's.
        if (sheet.getWindow() != null) {
            WindowCompat.setDecorFitsSystemWindows(sheet.getWindow(), false);
        }

        MediaSelectionState selection = new MediaSelectionState(cfg.maxSelection);

        // WhatsApp-style HD toggle — OFF by default (Standard/compressed
        // send), tapping flips it ON for this sheet session so the next
        // Send uses ImageCompressor's higher HD cap instead. Purely a
        // per-open-sheet UI flag; not persisted, same as WhatsApp resets
        // it back to Standard the next time you open the attach sheet.
        final boolean[] hdEnabled = {false};
        if (hdToggle != null && !cfg.showHdToggle) {
            hdToggle.setVisibility(View.GONE);
        } else if (hdToggle instanceof TextView) {
            updateHdToggleVisual((TextView) hdToggle, false);
            // Debounced: rapid HD flips must not restart compression of every selected image each time.
            final Runnable hdResync = () -> { if (syncPrecompressRef[0] != null) syncPrecompressRef[0].run(); };
            hdToggle.setOnClickListener(x -> {
                hdEnabled[0] = !hdEnabled[0];
                updateHdToggleVisual((TextView) hdToggle, hdEnabled[0]);
                hdToggle.removeCallbacks(hdResync);
                hdToggle.postDelayed(hdResync, 300);
                if (saveDraftRef[0] != null) saveDraftRef[0].run();
            });
        }

        // ---- Draft (rotation / swipe-dismiss) ------------------------------------------------
        // Selection + caption + HD/view-once are mirrored into an in-memory AttachSheetDraft on
        // every change and restored the next time this surface opens the sheet. Cleared on
        // send/edit. `draftSuppressed` stops send/restore from re-saving a half-state.
        final String draftKey = draftKey(activity, cfg);
        final boolean[] draftSuppressed = {false};
        final EditText draftCaption = sheetRoot.findViewById(R.id.selection_caption_input);
        saveDraftRef[0] = () -> {
            if (draftSuppressed[0]) return;
            AttachSheetDraft.save(draftKey, selection.items(),
                    draftCaption != null ? draftCaption.getText().toString() : "",
                    hdEnabled[0], viewOnceEnabled[0]);
        };

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int cellPx = dm.widthPixels / 4;

        // ★ ROOT-CAUSE FIX: Material's internal container one level up
        // (design_bottom_sheet — the actual view BottomSheetBehavior
        // measures/drags, one level above our own inflated sheetRoot) was
        // sizing itself LARGER than sheetRoot's real measured content —
        // confirmed by testing: a big blank gap appears between the last
        // grid row and the screen edge, with the chat visible below THAT.
        // Forcing this container's own layout height to WRAP_CONTENT here
        // makes BottomSheetBehavior's onMeasureChild measure it with
        // AT_MOST(maxHeight) instead of stretching it to fill maxHeight
        // regardless of content — so its final height can never exceed
        // what sheetRoot actually needs. Also re-painting the same rounded
        // card background on it (belt-and-suspenders): even if some future
        // timing edge case still over-allocates by a frame, the leftover
        // reads as card, never as the chat screen behind it.
        final Runnable fixOuterContainer = () -> {
            Object outerContainerObj = sheetRoot.getParent();
            if (outerContainerObj instanceof View) {
                View outerContainer = (View) outerContainerObj;
                outerContainer.setBackgroundResource(R.drawable.bg_bottom_sheet_round);
                ViewGroup.LayoutParams outerLp = outerContainer.getLayoutParams();
                if (outerLp != null && outerLp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    outerLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    outerContainer.setLayoutParams(outerLp);
                }
            }
        };
        // PERF: prebuilt dialog -> the container already exists, so fix it now (no post + extra relayout after show()).
        if (sheetRoot.getParent() instanceof View) fixOuterContainer.run(); else sheetRoot.post(fixOuterContainer);

        // --- Overshoot fix -------------------------------------------------
        // Root cause: this sheet's content (top_content + the 560dp Recents
        // grid) is taller than the screen on most phones, and nothing was
        // telling BottomSheetBehavior the ceiling for STATE_EXPANDED. With
        // no maxHeight set, Behavior derives the expanded offset purely from
        // measured content height, which can push the sheet's top past y=0
        // — i.e. dragging up sends it climbing above the visible screen
        // (under the status bar). It only *looked* like it "snapped back
        // correct" when scrolling the grid because a nested-scroll pass
        // forces CoordinatorLayout to re-settle the sheet against its real,
        // parent-clamped bounds. Giving it that ceiling up front makes drag
        // and scroll agree from the start.
        //
        // v154 computed this ceiling from raw DisplayMetrics (dm.heightPixels)
        // and it could *still* overshoot. Reason: DisplayMetrics reports the
        // physical screen size, not the actual height the CoordinatorLayout
        // inside this dialog gets — those differ whenever the dialog window
        // isn't perfectly edge-to-edge (theme insets, multi-window/split
        // screen, a resized window while the caption EditText has IME
        // focus, etc). If our ceiling ends up LARGER than that real parent
        // height, BottomSheetBehavior's `expandedOffset = parentHeight -
        // maxHeight` goes NEGATIVE — the sheet's top gets pushed above y=0,
        // i.e. exactly this bug.
        //
        // Fix: derive the ceiling from real WindowInsetsCompat on the decor
        // view (correctly accounts for the status bar / display cutouts)
        // instead of the legacy "status_bar_height" dimen lookup, and
        // re-apply it a second time once the dialog window has actually
        // settled (see the topContent layout listener below) so a
        // too-early first measurement can't leave a stale value behind.
        int maxSheetHeightPx = computeMaxSheetHeightPx(activity, sheet);
        if (maxSheetHeightPx > 0) behavior.setMaxHeight(maxSheetHeightPx);

        // Authoritative recompute: WindowInsetsCompat delivered to the
        // DIALOG's own root view is the actual moment this window knows
        // its real status-bar/nav-bar bounds — more reliable than the
        // "topContent measured > 0" heuristic below, which only proves the
        // sheet's CONTENT has a size, not that the window's insets have
        // settled. Re-applying maxHeight/peekHeight right here means the
        // very first STATE_EXPANDED (including the tap-while-collapsed
        // case a few lines down) already uses the correct ceiling instead
        // of a stale/estimated one.
        final Layouter[] layouterHolder = new Layouter[1];
        // Keyboard: lets the dialog window receive IME insets (edge-to-edge dialog → no automatic resize).
        if (sheet.getWindow() != null) {
            sheet.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        ViewCompat.setOnApplyWindowInsetsListener(sheetRoot, (view, windowInsets) -> {
            Layouter l = layouterHolder[0];
            if (l != null) {
                l.setInsets(windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
                        windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom);
                l.update();
            } else {
                int refreshedMaxHeightPx = computeMaxSheetHeightPx(activity, sheet);
                if (refreshedMaxHeightPx > 0) behavior.setMaxHeight(refreshedMaxHeightPx);
            }
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(sheetRoot);
        // --------------------------------------------------------------------
        RecentMediaGridAdapter.Listener gridListener = item -> {
            // No auto-expand: the selection bar is pinned to the visible bottom
            // (Layouter#pinBar), so the sheet stays where the user left it and only
            // opens on drag / grid scroll.
            toggleWithLimit(activity, selection, item, grid);
        };
        RecentMediaGridAdapter.CameraListener cameraListener = callbacks::onCameraTapped;
        RecentMediaGridAdapter gridAdapter = new RecentMediaGridAdapter(
                activity, gridListener, cameraListener, selection, cellPx);
        final GridLayoutManager gridLm = new GridLayoutManager(activity, 4);
        grid.setLayoutManager(gridLm);
        grid.setAdapter(gridAdapter);
        // ★ FIX: clamp immediately off the adapter's initial state too —
        // covers the no-media-permission case (grid never gets a submit()
        // call at all, so without this it would sit at the old hardcoded
        // 560dp showing just a camera tile in a sea of empty space) and
        // avoids a brief 560dp→shrink flash before the async first page
        // load above returns.
        final Layouter layouter = new Layouter(activity, sheet, behavior, topContent, iconGridSection,
                expandedHeader, selectionBar, grid, cellPx, recentsEmpty,
                sheetRoot.findViewById(R.id.btn_recents_allow));
        layouter.adapter = gridAdapter;
        layouter.selection = selection;
        layouter.sheetRoot = sheetRoot;
        layouter.gridLm = gridLm;
        layouter.dateChip = dateChip instanceof TextView ? dateChip : null;
        if (selectionStrip != null) {
            SelectedPreviewStripAdapter stripAdapter = new SelectedPreviewStripAdapter(
                    layouter.dp(52), item -> selection.toggle(item));
            selectionStrip.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(
                    activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false));
            selectionStrip.setAdapter(stripAdapter);
            selectionStrip.setItemAnimator(null);
            layouter.strip = selectionStrip;
            layouter.stripAdapter = stripAdapter;
        }
        // Keeps the bar on the visible edge when the sheet is re-laid out (peek/max height changes).
        sheetRoot.addOnLayoutChangeListener((view0, l0, t0, r0, b0, ol0, ot0, or0, ob0) -> layouter.pinBar());
        gridAdapter.setLongPressListener(item -> {
            grid.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            showMediaPreview(activity, selection, item);
        });
        grid.addOnLayoutChangeListener((view1, l1, t1, r1, b1, ol1, ot1, or1, ob1) -> {
            final int usable = grid.getWidth() - grid.getPaddingLeft() - grid.getPaddingRight();
            if (usable > 0 && (r1 - l1 != or1 - ol1)) grid.post(() -> layouter.applyColumns(usable));
        });
        // The partial-access banner (and anything else in top_content) changes its height:
        // re-derive peek/grid sizes once that layout has settled.
        topContent.addOnLayoutChangeListener((view2, l2, t2, r2, b2, ol2, ot2, or2, ob2) -> {
            if ((b2 - t2) != (ob2 - ot2) && (ob2 - ot2) > 0) topContent.post(layouter::update);
        });
        layouterHolder[0] = layouter;
        // PERF: the selection bar is only re-parented into the dialog window once something is selected
        // (first tap / restored draft), not on every open — most opens never select anything.
        sheetRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                if (selectionBar != null && !selection.isEmpty()) sheetRoot.post(layouter::hostBarInWindow);
            }
            @Override public void onViewDetachedFromWindow(View v) { }
        });
        layouter.updateNow();
        grid.setHasFixedSize(true);
        final boolean lowEnd = RecentMediaCache.lowEnd(activity);
        grid.setItemViewCacheSize(lowEnd ? 8 : 16);
        if (grid.getItemAnimator() instanceof androidx.recyclerview.widget.SimpleItemAnimator) {
            ((androidx.recyclerview.widget.SimpleItemAnimator) grid.getItemAnimator())
                    .setSupportsChangeAnimations(false);
        }
        grid.getRecycledViewPool().setMaxRecycledViews(0, lowEnd ? 16 : 32);

        // Warms the next ~12 thumbnails below the fold via Glide's
        // RecyclerViewPreloader so they're already decoded/cached by
        // the time the grid scrolls to them — same idea as the
        // Glide preloading already used for the chat list.
        //
        // NOTE: Glide's recyclerview-integration artifact does NOT ship
        // a ready-made "FixedPreloadSizeProvider" class — only
        // ViewPreloadSizeProvider (which measures an actual target
        // view). Since we always want a fixed cell size here, we
        // implement PreloadSizeProvider ourselves — same fix already
        // applied in core/ChatMediaPreloader.java.
        // Stage 2 of prebind (Glide preloader + fling pause + scroll listeners): none of it can matter before the first
        // scroll, so the pool runs it in its OWN idle slot (Bound#finishPrebind); open() runs it first if it never got a slot.
        final Runnable lateStage = () -> {
        final int[] preloadCellSize = new int[]{cellPx, cellPx};
        layouter.preloadSize = preloadCellSize;
        com.bumptech.glide.ListPreloader.PreloadSizeProvider<android.net.Uri> preloadSizeProvider =
                (item, adapterPosition, perItemPosition) -> preloadCellSize;
        com.bumptech.glide.integration.recyclerview.RecyclerViewPreloader<android.net.Uri> preloader =
                new com.bumptech.glide.integration.recyclerview.RecyclerViewPreloader<>(
                        com.bumptech.glide.Glide.with(activity),
                        gridAdapter,
                        preloadSizeProvider,
                        lowEnd ? 6 : 12);
        grid.addOnScrollListener(preloader);
        grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@androidx.annotation.NonNull RecyclerView rv, int dx, int dy) {
                layouter.onGridScrolled(rv, dy);
            }
        });
        // Fast fling: cells whizz past faster than thumbnails can decode, so pause Glide (no decode/IO
        // queued for cells that are already gone) and resume when the fling slows, is touched or stops.
        final boolean[] glidePaused = {false};
        final int flingPauseDy = Math.max(1, cellPx / 2);   // px per frame (~half a cell/frame = a real fling); resume below 1/3 of it
        final Runnable resumeGlide = () -> {
            if (!glidePaused[0]) return;
            glidePaused[0] = false;
            try { com.bumptech.glide.Glide.with(activity).resumeRequests(); } catch (Throwable ignored) { }
        };
        grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(@androidx.annotation.NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE || newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    resumeGlide.run();
                }
            }
            @Override public void onScrolled(@androidx.annotation.NonNull RecyclerView rv, int dx, int dy) {
                if (rv.getScrollState() != RecyclerView.SCROLL_STATE_SETTLING) return;
                int ady = Math.abs(dy);
                if (!glidePaused[0]) {
                    if (ady >= flingPauseDy) {
                        glidePaused[0] = true;
                        try { com.bumptech.glide.Glide.with(activity).pauseRequests(); } catch (Throwable ignored) { glidePaused[0] = false; }
                    }
                } else if (ady < flingPauseDy / 3) {
                    resumeGlide.run(); // fling has slowed to a crawl: load what's on screen now
                }
            }
        });
        // Dismissed mid-fling: never leave the activity's Glide paused.
        grid.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { }
            @Override public void onViewDetachedFromWindow(View v) { resumeGlide.run(); }
        });
        };
        RecentMediaGridAdapter finalGridAdapter = gridAdapter;

        // Grid keeps itself in sync via MediaSelectionState.ToggleListener
        // (targeted notifyItemChanged, registered inside the adapter's
        // constructor) — this listener only has to drive the floating
        // caption/send bar, which is a cheap alpha/visibility flip, not a
        // RecyclerView rebind.
        // Pre-compress: images are compressed in the background as they are picked, so Send only
        // has to upload. Keyed by (uri, HD tier); ImageCompressor.compressSync() takes the result.
        final java.util.Set<Uri> precompressedUris = new java.util.HashSet<>();
        final boolean[] precompressHd = {false};
        syncPrecompressRef[0] = () -> {
            if (!cfg.precompress || sendInFlight[0]) return; // after Send the compressor owns the entries
            final android.content.Context app = activity.getApplicationContext();
            final boolean hd = hdEnabled[0];
            if (precompressHd[0] != hd) { // tier flipped: what was built for the old tier is useless
                for (Uri u : precompressedUris) com.callx.app.utils.ImageCompressor.discardPrecompressed(u, precompressHd[0]);
                precompressedUris.clear();
                precompressHd[0] = hd;
            }
            final java.util.Set<Uri> want = new java.util.HashSet<>();
            for (RecentMediaLoader.Item it : selection.items()) if (!it.isVideo) want.add(it.uri);
            java.util.Iterator<Uri> have = precompressedUris.iterator();
            while (have.hasNext()) {
                Uri u = have.next();
                if (!want.contains(u)) {
                    com.callx.app.utils.ImageCompressor.discardPrecompressed(u, hd);
                    have.remove();
                }
            }
            // Selection order, capped: only the first PRECOMPRESS_MAX picks are pre-compressed (matches
            // ImageCompressor's own cap), so a big multi-select never builds a long single-thread queue;
            // the rest are compressed at Send. (A HashSet iteration used to pick an arbitrary subset.)
            int budget = PRECOMPRESS_MAX - precompressedUris.size();
            for (RecentMediaLoader.Item it : selection.items()) {
                if (budget <= 0) break;
                if (it.isVideo || precompressedUris.contains(it.uri)) continue;
                precompressedUris.add(it.uri);
                budget--;
                com.callx.app.utils.ImageCompressor.precompress(app, it.uri, hd);
            }
        };

        // Sheet dismissed WITHOUT sending: free the pre-compressed files now (a restored draft re-queues them).
        sheetRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { }
            @Override public void onViewDetachedFromWindow(View v) {
                if (sendInFlight[0]) return; // Send: ImageCompressor.compressSync() takes them
                for (Uri u : precompressedUris) {
                    com.callx.app.utils.ImageCompressor.discardPrecompressed(u, precompressHd[0]);
                }
                precompressedUris.clear();
            }
        });

        selection.addListener(() -> {
            if (syncPrecompressRef[0] != null) syncPrecompressRef[0].run();
            if (selectionBar != null && !selection.isEmpty()) layouter.hostBarInWindow(); // no-op after the first time
            updateSelectionBar(activity, selection, selectionBar, sendCount);
            layouter.refreshStrip();
            layouter.update(); // grid bottom padding follows the bar
            if (saveDraftRef[0] != null) saveDraftRef[0].run();
        });

        if (sendBtn != null) {
            sendBtn.setOnClickListener(x -> {
                if (selection.isEmpty()) return;
                List<RecentMediaLoader.Item> items = selection.items();
                String caption = captionInput != null ? captionInput.getText().toString().trim() : "";
                draftSuppressed[0] = true;
                sendInFlight[0] = true; // keep the pre-compressed files for the send that follows
                AttachSheetDraft.clear(draftKey);
                sheet.dismiss();
                callbacks.onMediaSend(items, caption, hdEnabled[0], viewOnceEnabled[0]);
                selection.clear();
            });
        }

        if (editBtn instanceof ImageView) {
            ((ImageView) editBtn).setColorFilter(ContextCompat.getColor(activity, R.color.attach_icon_idle));
            editBtn.setOnClickListener(x -> {
                if (selection.isEmpty()) return;
                List<RecentMediaLoader.Item> items = selection.items();
                String caption = captionInput != null ? captionInput.getText().toString().trim() : "";
                draftSuppressed[0] = true;
                AttachSheetDraft.clear(draftKey);
                sheet.dismiss();
                callbacks.onMediaEdit(items, caption, hdEnabled[0]);
                selection.clear();
            });
        }

        // Caption field: tapping it while the sheet is collapsed expands the sheet first, so the
        // keyboard + caption bar + preview strip settle in the full layout instead of fighting the peek.
        if (captionInput != null) {
            final Runnable expandForCaption = () -> {
                if (layouter.collapsed) behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
            };
            captionInput.setOnFocusChangeListener((v3, hasFocus) -> { if (hasFocus) expandForCaption.run(); });
            captionInput.setOnClickListener(v3 -> expandForCaption.run()); // already focused, still collapsed
            captionInput.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
                @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
                @Override public void afterTextChanged(android.text.Editable e) {
                    if (saveDraftRef[0] != null) saveDraftRef[0].run();
                }
            });
        }

        // Restore an unsent draft (rotation / dismissed without sending). Runs at open(), not at prebind.
        final Runnable restoreDraft = () -> {
        final AttachSheetDraft.Draft draft = AttachSheetDraft.peek(draftKey);
        if (draft != null) {
            draftSuppressed[0] = true;
            for (RecentMediaLoader.Item it : draft.items) {
                if (selection.isFull()) break;
                if (!selection.isSelected(it.uri)) selection.toggle(it);
            }
            if (captionInput != null && !draft.caption.isEmpty()) {
                captionInput.setText(draft.caption);
                captionInput.setSelection(captionInput.getText().length());
            }
            if (draft.hd && cfg.showHdToggle && hdToggle instanceof TextView) {
                hdEnabled[0] = true;
                updateHdToggleVisual((TextView) hdToggle, true);
            }
            if (draft.viewOnce && cfg.supportsViewOnce && viewOnceToggle instanceof ViewOnceIconView) {
                viewOnceEnabled[0] = true;
                updateViewOnceToggleVisual((ViewOnceIconView) viewOnceToggle, true);
            }
            draftSuppressed[0] = false;
            saveDraftRef[0].run();
            if (syncPrecompressRef[0] != null) syncPrecompressRef[0].run();
        }
        };

        // Permission can be granted LATER from the empty state's "Allow access"
        // button, so access is a mutable flag and everything below (first-page
        // load, infinite scroll, folder dropdown) checks it at run time instead
        // of being wired only if the permission happened to exist at bind().
        final boolean[] hasAccess = {hasMediaAccess(activity)};
        View allowBtn = sheetRoot.findViewById(R.id.btn_recents_allow);
        // Android 14 "selected photos only": show a banner that re-opens the system picker.
        final View partialBanner = sheetRoot.findViewById(R.id.recents_partial_banner);
        final Runnable refreshPartialBanner = () -> {
            if (partialBanner != null) {
                partialBanner.setVisibility(hasAccess[0] && isPartialAccess(activity) ? View.VISIBLE : View.GONE);
            }
        };
        // Folder list: warmed in the background after the first page, cached, and invalidated
        // by a MediaStore observer — opening "Recents ▾" no longer rescans the whole library.
        RecentMediaCache.ensureObserver(activity); // sets the app context the disk snapshot needs, BEFORE the first cache read
        final long[] openedAtMs = {android.os.SystemClock.uptimeMillis()}; // reset in open()
        final int prefetchTarget = lowEnd ? PREFETCH_TARGET_LOW_END : PREFETCH_TARGET;
        // Runs r now if the open animation is over, else right after it (keeps the first ~300ms jank-free).
        final java.util.function.Consumer<Runnable> afterOpenSettle = r -> {
            final long wait = OPEN_SETTLE_MS - (android.os.SystemClock.uptimeMillis() - openedAtMs[0]);
            if (wait <= 0) { r.run(); return; }
            grid.postDelayed(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) r.run();
            }, wait);
        };
        final java.util.concurrent.atomic.AtomicReference<List<RecentMediaLoader.Folder>> folderCache =
                new java.util.concurrent.atomic.AtomicReference<>(RecentMediaCache.folders(cfg.mediaTypes));
        final java.util.concurrent.atomic.AtomicBoolean folderDirty =
                new java.util.concurrent.atomic.AtomicBoolean(false); // permission / partial-access changes
        // Stale = locally dirtied OR MediaStore changed since the shared cache entry was built.
        final java.util.function.BooleanSupplier folderStale =
                () -> folderDirty.get() || !RecentMediaCache.foldersFresh(cfg.mediaTypes);
        final Runnable warmFolders = () -> {
            if (!hasAccess[0]) return;
            mediaQueryExecutor.execute(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                folderDirty.set(false); // cleared BEFORE loading: a change during the load re-dirties it
                final long v = RecentMediaCache.version();
                List<RecentMediaLoader.Folder> fresh = RecentMediaLoader.loadFolders(activity, cfg.mediaTypes);
                folderCache.set(fresh);
                RecentMediaCache.putFolders(cfg.mediaTypes, fresh, v);
            });
        };
        // One app-lifetime ContentObserver (RecentMediaCache) replaces the old per-open register/unregister.
        RecentMediaCache.ensureObserver(activity);
        // Guards against firing two overlapping "load next page" queries off
        // one fast fling, and against paging forever once MediaStore is dry.
        final boolean[] loadingMore = {false};
        final boolean[] noMorePages = {false};
        // Which folder the grid is currently showing — null/FILTER_ALL means
        // "Recents" (everything). Swapped by the "Recents ▾" dropdown (see
        // AttachSheetFolderPicker wiring below); reset() re-runs the first
        // page against whatever this currently holds.
        final String[] currentFilter = {RecentMediaLoader.FILTER_ALL};

        Runnable[] loadFirstPageHolder = new Runnable[1];
        final Runnable[] loadMoreHolder = new Runnable[1];   // v963: next-page loader (scroll / prefetch / cascade)
        final int[] pageGen = {0};                           // v963: bumps on every first-page (re)load; drops stale next-page results
        // De-dupe: track URI strings already submitted to the grid adapter so a
        // MediaStore update mid-session can't introduce duplicate items on re-load.
        final java.util.Set<String> submittedUriStrings = new java.util.LinkedHashSet<>();

        {
            // Paints a first page into the grid. `revalidate` = this page replaces a cache-painted one
            // (keep the user's scroll position; the caller already skipped identical pages).
            final class FirstPagePainter {
                void paint(List<RecentMediaLoader.Item> items, String filterAtRequestTime, boolean revalidate, boolean fromCache) {
                    android.os.Trace.beginSection(fromCache ? "AttachSheet#paintCached" : "AttachSheet#paintFresh");
                    try { paintImpl(items, filterAtRequestTime, revalidate, fromCache); }
                    finally { android.os.Trace.endSection(); }
                }

                private void paintImpl(List<RecentMediaLoader.Item> items, String filterAtRequestTime, boolean revalidate, boolean fromCache) {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    if (!java.util.Objects.equals(filterAtRequestTime, currentFilter[0])) return; // stale
                    // New filter = new page = reset de-dupe tracking
                    submittedUriStrings.clear();
                    List<RecentMediaLoader.Item> deduped = new java.util.ArrayList<>();
                    for (RecentMediaLoader.Item item : items) {
                        if (submittedUriStrings.add(item.uri.toString())) deduped.add(item);
                    }
                    finalGridAdapter.submit(deduped);
                    layouter.chipFirstPos = -2; // force the month chip to re-read after a swap
                    // clamp grid height to what this page's item count actually needs
                    layouter.update();
                    if (!revalidate) grid.scrollToPosition(0);
                    // Folder switch: fade the new page in (it was faded out when picked).
                    if (grid.getAlpha() < 1f) grid.animate().alpha(1f).setDuration(180).start();
                    showEmptyState(recentsEmpty, allowBtn, deduped.isEmpty(), false, filterAtRequestTime != null);
                    if (items.size() < RECENT_MEDIA_LIMIT) noMorePages[0] = true;
                    if (fromCache && RecentMediaCache.exhausted(cfg.mediaTypes)) noMorePages[0] = true;
                    refreshPartialBanner.run();
                    if (folderCache.get() == null || folderStale.getAsBoolean()) afterOpenSettle.accept(warmFolders);
                    // v963: don't wait for a scroll — keep loading the library in the background.
                    if (!noMorePages[0] && loadMoreHolder[0] != null) afterOpenSettle.accept(() -> { if (loadMoreHolder[0] != null) loadMoreHolder[0].run(); });
                }
            }
            final FirstPagePainter firstPagePainter = new FirstPagePainter();

            loadFirstPageHolder[0] = () -> {
                if (!hasAccess[0]) {
                    grid.setAlpha(1f);
                    showEmptyState(recentsEmpty, allowBtn, false, true);
                    return;
                }
                loadingMore[0] = false;
                noMorePages[0] = false;
                pageGen[0]++;
                final String filterAtRequestTime = currentFilter[0];
                // PERF: "Recents" (no folder filter) is served from the process-level cache first
                // (stale-while-revalidate) so the grid is populated before the sheet is even shown.
                final boolean cacheable = filterAtRequestTime == null;
                final List<RecentMediaLoader.Item> cached =
                        cacheable ? RecentMediaCache.firstPage(cfg.mediaTypes) : null;
                final boolean paintedFromCache = cached != null && !cached.isEmpty();
                if (paintedFromCache) {
                    firstPagePainter.paint(cached, filterAtRequestTime, false, true);
                    if (RecentMediaCache.firstPageFresh(cfg.mediaTypes)) return; // nothing changed since the cache was built
                }
                AttachMediaExecutors.priority().execute(() -> {
                    final long versionAtLoad = RecentMediaCache.version();
                    List<RecentMediaLoader.Item> firstPage;
                    boolean ok = true;
                    try {
                        firstPage = RecentMediaLoader.loadPageAfter(activity, null, RECENT_MEDIA_LIMIT, filterAtRequestTime, cfg.mediaTypes);
                    } catch (Throwable t) { // odd OEM provider failure: show what we have (nothing) instead of crashing
                        firstPage = new java.util.ArrayList<>();
                        ok = false;
                    }
                    final List<RecentMediaLoader.Item> items = firstPage;
                    if (cacheable && ok) RecentMediaCache.putFirstPage(cfg.mediaTypes, items, versionAtLoad);
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    activity.runOnUiThread(() -> {
                        if (paintedFromCache && samePrefix(cached, items)) return; // identical: keep grid, scroll and paging untouched
                        if (paintedFromCache) { // library changed: full reset like a first load
                            loadingMore[0] = false;
                            noMorePages[0] = false;
                            pageGen[0]++;
                        }
                        firstPagePainter.paint(items, filterAtRequestTime, paintedFromCache, false);
                    });
                });
            };

            // v963: paging, robust + eager.
            //  - loadMoreHolder loads ONE next page (keyset cursor) and is safe against provider errors (a failed
            //    page no longer leaves loadingMore stuck true, which used to freeze the grid at its last page).
            //  - It cascades: while fewer than PREFETCH_TARGET items are loaded it immediately asks for the next
            //    page (grid fills up on its own); beyond that it only continues when the user nears the end.
            //  - Trigger distance is PAGE_AHEAD_ROWS rows from the end (was 2), so fast flings never hit the end.
            loadMoreHolder[0] = () -> {
                if (!hasAccess[0] || loadingMore[0] || noMorePages[0]) return;
                loadingMore[0] = true;
                final RecentMediaLoader.Item lastLoaded = finalGridAdapter.getLastItem();
                final String filterAtRequestTime = currentFilter[0];
                final int genAtRequest = pageGen[0];
                final long cacheVersionAtRequest = RecentMediaCache.version();
                mediaQueryExecutor.execute(() -> {
                    List<RecentMediaLoader.Item> loaded;
                    try {
                        loaded = RecentMediaLoader.loadPageAfter(activity, lastLoaded, GRID_PAGE_SIZE, filterAtRequestTime, cfg.mediaTypes);
                    } catch (Throwable t) {
                        loaded = null; // transient failure -> retry on the next scroll, don't declare "no more"
                    }
                    final List<RecentMediaLoader.Item> more = loaded;
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        if (genAtRequest != pageGen[0]) return; // stale: the grid was reloaded (folder switch / permission)
                        if (!java.util.Objects.equals(filterAtRequestTime, currentFilter[0])) return; // stale (folder switched)
                        loadingMore[0] = false;
                        if (more == null) return;
                        if (more.isEmpty()) { noMorePages[0] = true; return; }
                        List<RecentMediaLoader.Item> deduped = new java.util.ArrayList<>();
                        for (RecentMediaLoader.Item item : more) {
                            if (submittedUriStrings.add(item.uri.toString())) deduped.add(item);
                        }
                        if (!deduped.isEmpty()) finalGridAdapter.append(deduped);
                        // Share the page with the next open (keeps the cascade from re-querying MediaStore).
                        if (filterAtRequestTime == null) {
                            RecentMediaCache.appendPage(cfg.mediaTypes, more, lastLoaded,
                                    more.size() < GRID_PAGE_SIZE, cacheVersionAtRequest);
                        }
                        layouter.update();
                        if (more.size() < GRID_PAGE_SIZE) { noMorePages[0] = true; return; }
                        // Cascade: keep filling in the background, then fall back to scroll-driven paging.
                        if (finalGridAdapter.getLoadedCount() < prefetchTarget) {
                            // breathe between pages so the cascade never starves the UI thread / thumbnail decodes
                            grid.postDelayed(() -> { if (loadMoreHolder[0] != null) loadMoreHolder[0].run(); }, CASCADE_GAP_MS);
                        } else {
                            grid.post(() -> maybeLoadMoreNearEnd(grid, finalGridAdapter, layouter, loadMoreHolder[0]));
                        }
                    });
                });
            };

            // (first-page load is kicked off from open(), AFTER loadMoreHolder exists: a cache-painted
            // first page starts the paging cascade synchronously.)

            grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override public void onScrolled(@androidx.annotation.NonNull RecyclerView rv, int dx, int dy) {
                    if (dy <= 0 || !hasAccess[0] || loadingMore[0] || noMorePages[0]) return;
                    maybeLoadMoreNearEnd(rv, finalGridAdapter, layouter, loadMoreHolder[0]);
                }
            });
        }

        // "Recents ▾" dropdown — opens AttachSheetFolderPicker's popup listing
        // every on-device folder; picking one swaps the grid's filter, clears
        // the current page, and re-runs the first-page load above against the
        // new folder (see loadFirstPageHolder). Any selection made in the old
        // folder is intentionally left as-is — WhatsApp/Telegram both keep a
        // cross-folder selection alive the same way.
        // v1520: one place to refresh after access changes (button, auto prompt, or back from Settings)
        final Runnable onAccessChanged = () -> {
            hasAccess[0] = hasMediaAccess(activity);
            refreshPartialBanner.run();
            folderDirty.set(true);
            RecentMediaCache.invalidate();
            if (hasAccess[0] && loadFirstPageHolder[0] != null) loadFirstPageHolder[0].run();
        };
        if (allowBtn != null) {
            allowBtn.setOnClickListener(x -> requestMediaAccess(activity, () -> {
                onAccessChanged.run();
                if (!hasAccess[0]) {
                    Toast.makeText(activity, R.string.attach_permission_denied, Toast.LENGTH_LONG).show();
                    // "Don't ask again" (or denied twice): the system dialog won't
                    // show any more — send them to the app's Settings page instead.
                    if (!shouldShowRationale(activity)) openAppSettings(activity);
                }
            }));
        }
        // v1520: user allowed it in Settings and came back while the sheet is open (checked only while access is missing)
        final android.view.ViewTreeObserver.OnWindowFocusChangeListener focusCheck = focused -> {
            if (focused && !hasAccess[0] && hasMediaAccess(activity)) onAccessChanged.run();
        };
        sheetRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { v.getViewTreeObserver().addOnWindowFocusChangeListener(focusCheck); }
            @Override public void onViewDetachedFromWindow(View v) { v.getViewTreeObserver().removeOnWindowFocusChangeListener(focusCheck); }
        });
        if (sheetRoot.isAttachedToWindow()) sheetRoot.getViewTreeObserver().addOnWindowFocusChangeListener(focusCheck);
        if (partialBanner != null) {
            refreshPartialBanner.run();
            partialBanner.setOnClickListener(x -> requestMediaAccess(activity, () -> {
                hasAccess[0] = hasMediaAccess(activity);
                refreshPartialBanner.run();
                folderDirty.set(true);
                RecentMediaCache.invalidate();
                if (hasAccess[0] && loadFirstPageHolder[0] != null) loadFirstPageHolder[0].run();
            }));
        }
        if (recentsDropdownRow != null) {
            final AttachSheetFolderPicker.OnFolderSelected folderPicked = folder -> {
                if (RecentMediaLoader.ACTION_MORE_APPS.equals(folder.filterKey)) {
                    sheet.dismiss();
                    callbacks.onMoreAppsRequested();
                    return;
                }
                if (RecentMediaLoader.ACTION_SEE_MORE.equals(folder.filterKey)) {
                    sheet.dismiss();
                    callbacks.onSeeMoreRequested();
                    return;
                }
                if (java.util.Objects.equals(folder.filterKey, currentFilter[0])) return; // same folder
                currentFilter[0] = folder.filterKey;
                if (recentsTitle != null) recentsTitle.setText(folder.name);
                // Fade the old folder out, new page fades back in (see first-page load).
                // Selection stays across folders and is visible in the selection bar's strip.
                grid.animate().alpha(0.15f).setDuration(90).start();
                // Safety net: never leave the grid faded if the page load never lands.
                grid.postDelayed(() -> { if (grid.getAlpha() < 1f) grid.animate().alpha(1f).setDuration(150).start(); }, 2000);
                if (loadFirstPageHolder[0] != null) loadFirstPageHolder[0].run();
            };
            recentsDropdownRow.setOnClickListener(x -> {
                if (!hasAccess[0]) return;
                List<RecentMediaLoader.Folder> cached = folderCache.get();
                if (cached != null && !folderStale.getAsBoolean()) {
                    AttachSheetFolderPicker.showLoaded(activity, recentsDropdownRow, sheetRoot,
                            cached, currentFilter[0], folderPicked);
                    return;
                }
                AttachMediaExecutors.priority().execute(() -> { // user is waiting on this dropdown
                    folderDirty.set(false);
                    final long v = RecentMediaCache.version();
                    List<RecentMediaLoader.Folder> fresh = RecentMediaLoader.loadFolders(activity, cfg.mediaTypes);
                    folderCache.set(fresh);
                    RecentMediaCache.putFolders(cfg.mediaTypes, fresh, v);
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        AttachSheetFolderPicker.showLoaded(activity, recentsDropdownRow, sheetRoot,
                                fresh, currentFilter[0], folderPicked);
                    });
                });
            });
        }

        // Peek height = top_content (drag handle + icon grid) PLUS
        // PEEK_GRID_ROWS worth of the Recents grid sitting right below it —
        // so the collapsed sheet always shows the icon grid, the camera
        // tile, and one full row of recent thumbnails with the next row
        // peeking out half-cut, matching the reference screenshot. Dragging
        // up past that reveals the rest of the grid (and pages in more).
        topContent.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (topContent.getHeight() > 0) {
                    topContent.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                    // Fast-fling overshoot fix: calling behavior.setMaxHeight()
                    // (which internally calls requestLayout()) from inside this
                    // callback fires WHILE CoordinatorLayout is still mid layout
                    // traversal, so the corrected re-measure can get deferred a
                    // frame later instead of landing immediately. A quick upward
                    // fling released in that gap still gets settled against the
                    // earlier, less-precise ceiling — that's what sent the sheet
                    // climbing past y=0 specifically on fast drags while a slow
                    // drag (which naturally waits out that gap) landed correctly.
                    // Posting this instead lets the current traversal finish
                    // first, so the refined ceiling is fully committed as its
                    // own clean frame before the sheet can respond to a gesture.
                    topContent.post(() -> {
                        layouter.updateNow(); // maxHeight + peek from the real measured sizes
                        behavior.setSkipCollapsed(false);
                        behavior.setState(BottomSheetBehavior.STATE_COLLAPSED);
                    });
                }
            }
        });

        // Crossfade: icon grid fades OUT / collapses, "Recents" header
        // fades IN, over the first FADE_FRACTION of the collapsed→expanded
        // drag — instead of the icon grid just sitting there and the grid
        // growing in underneath it. slideOffset is 0 at peek (COLLAPSED) and
        // 1 at STATE_EXPANDED, same reference BottomSheetBehavior uses for
        // its own drag physics, so this rides the same gesture 1:1 — including
        // when the transition is driven programmatically (behavior.setState()
        // from a grid tap above), since Material's BottomSheetBehavior
        // animates setState() the same way it animates a released drag.
        //
        // Plain linear alpha read as flat/mechanical, so this also eases the
        // progress through a decelerate curve and adds a small translateY +
        // scale on both layers (icon grid drifts up/shrinks slightly as it
        // leaves, header settles down/in as it arrives) — same idea as
        // Telegram's attach-sheet header swap, not just an opacity dissolve.
        behavior.addBottomSheetCallback(new BottomSheetBehavior.BottomSheetCallback() {
            @Override public void onStateChanged(@androidx.annotation.NonNull View bs, int newState) {
                layouter.onStateChanged(newState);
            }

            @Override public void onSlide(@androidx.annotation.NonNull View bs, float slideOffset) {
                layouter.onSlide(slideOffset);
            }
        });

        // ---- Tap-time part: the only work left on the Attach tap path ------------------------------
        return new Bound(() -> {
            openedAtMs[0] = android.os.SystemClock.uptimeMillis();
            restoreDraft.run();
            hasAccess[0] = hasMediaAccess(activity);   // permission may have changed since prebind
            if (folderCache.get() == null) folderCache.set(RecentMediaCache.folders(cfg.mediaTypes)); // warmed after prebind
            refreshPartialBanner.run();
            loadFirstPageHolder[0].run();
            // v1520: ask once, after the open animation. Later opens keep the "Allow access" button only.
            if (!hasAccess[0]) afterOpenSettle.accept(() -> {
                final android.content.SharedPreferences attachPrefs = activity.getSharedPreferences("attach_perm", android.content.Context.MODE_PRIVATE);
                if (hasAccess[0] || attachPrefs.getBoolean("media_asked", false) || !grid.isAttachedToWindow()) return;
                attachPrefs.edit().putBoolean("media_asked", true).apply();
                requestMediaAccess(activity, onAccessChanged);
            });
        }, lateStage);
    }

    /** Fresh first page vs the (possibly longer) cached list: equal when the cached list starts with it. */
    private static boolean samePrefix(List<RecentMediaLoader.Item> cached, List<RecentMediaLoader.Item> fresh) {
        if (cached == fresh) return true;
        if (cached == null || fresh == null) return false;
        if (fresh.size() < RECENT_MEDIA_LIMIT) return sameUris(cached, fresh); // small library: must match exactly
        if (cached.size() < fresh.size()) return false;
        for (int i = 0; i < fresh.size(); i++) if (!cached.get(i).uri.equals(fresh.get(i).uri)) return false;
        return true;
    }

    private static boolean sameUris(List<RecentMediaLoader.Item> a, List<RecentMediaLoader.Item> b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).uri.equals(b.get(i).uri)) return false;
        return true;
    }

    /** Toggle with the per-surface cap (chat + status both post one message/status per item). */
    private static void toggleWithLimit(AppCompatActivity activity, MediaSelectionState selection,
                                        RecentMediaLoader.Item item, View hapticView) {
        if (!selection.isSelected(item.uri) && selection.isFull()) {
            Toast.makeText(activity, activity.getString(R.string.attach_selection_limit,
                    selection.maxSelection()), Toast.LENGTH_SHORT).show();
            return;
        }
        selection.toggle(item);
        // Light tick on every successful select/deselect (respects the system touch-feedback setting).
        if (hapticView != null) hapticView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
    }

    /** Draft key: explicit Config key, else host Activity class + its String intent extras (per chat/group). */
    private static String draftKey(AppCompatActivity activity, Config cfg) {
        if (cfg.draftKey != null) return cfg.draftKey;
        StringBuilder sb = new StringBuilder(activity.getClass().getName());
        try {
            android.os.Bundle ex = activity.getIntent() != null ? activity.getIntent().getExtras() : null;
            if (ex != null) {
                for (String k : new java.util.TreeSet<>(ex.keySet())) {
                    Object v = ex.get(k);
                    if (v instanceof String) sb.append('|').append(k).append('=').append(v);
                }
            }
        } catch (Exception ignored) { /* odd extras — class name alone is still a valid key */ }
        return sb.toString();
    }

    /**
     * Long-press preview: the item big on a dim scrim with a Select/Deselect pill.
     * Photos pinch-zoom / double-tap-zoom (PhotoView); videos show their frame with a play button
     * and actually play in place (tap toggles pause). Tapping the scrim (photo at 1x) closes it.
     */
    private static void showMediaPreview(AppCompatActivity activity, MediaSelectionState selection,
                                         RecentMediaLoader.Item item) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        final android.app.Dialog d = new android.app.Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar);
        android.widget.FrameLayout root = new android.widget.FrameLayout(activity);
        root.setBackgroundColor(0xE6000000);
        root.setOnClickListener(x -> d.dismiss());
        root.setContentDescription(activity.getString(R.string.attach_preview_close));

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int pad = Math.round(dpToPx(activity, 16f));

        final com.github.chrisbanes.photoview.PhotoView img = new com.github.chrisbanes.photoview.PhotoView(activity);
        img.setMaximumScale(6f);
        img.setMediumScale(2.5f);
        img.setZoomable(!item.isVideo); // a video frame isn't worth zooming; the video itself plays
        img.setOnViewTapListener((v, x, y) -> {
            if (img.getScale() <= img.getMinimumScale() * 1.02f) d.dismiss(); // don't close mid-zoom
        });
        android.widget.FrameLayout.LayoutParams ilp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        ilp.setMargins(pad, pad * 3, pad, pad * 5);
        root.addView(img, ilp);
        RecentMediaGridAdapter.previewRequest(com.bumptech.glide.Glide.with(activity), item.uri,
                dm.widthPixels, dm.heightPixels).into(img);

        if (item.isVideo) {
            TextView dur = new TextView(activity);
            long sec = item.durationMs / 1000;
            dur.setText(String.format(java.util.Locale.US, "\u25B6  %d:%02d", sec / 60, sec % 60));
            dur.setTextColor(0xFFFFFFFF);
            dur.setTextSize(13f);
            dur.setBackgroundResource(R.drawable.bg_video_duration_pill);
            dur.setPadding(pad / 2, pad / 4, pad / 2, pad / 4);
            android.widget.FrameLayout.LayoutParams dlp = new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
            dlp.topMargin = pad * 2;
            root.addView(dur, dlp);

            // In-place playback: VideoView sits above the frame; the frame hides once the first
            // video frame renders (no black flash). Play button doubles as the paused indicator.
            final android.widget.VideoView vv = new android.widget.VideoView(activity);
            vv.setZOrderMediaOverlay(true);
            vv.setVisibility(View.INVISIBLE);
            android.widget.FrameLayout.LayoutParams vlp = new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            vlp.setMargins(pad, pad * 3, pad, pad * 5);
            root.addView(vv, vlp);

            final ImageView play = new ImageView(activity);
            int playSize = Math.round(dpToPx(activity, 64f));
            int playPad = Math.round(dpToPx(activity, 14f));
            android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
            circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            circle.setColor(0x80000000);
            play.setBackground(circle);
            play.setImageResource(R.drawable.ic_play_rounded);
            play.setPadding(playPad, playPad, playPad, playPad);
            play.setContentDescription(activity.getString(R.string.attach_preview_play));
            android.widget.FrameLayout.LayoutParams plyLp = new android.widget.FrameLayout.LayoutParams(
                    playSize, playSize, android.view.Gravity.CENTER);
            root.addView(play, plyLp);

            final boolean[] started = {false};
            final Runnable startPlayback = () -> {
                play.setVisibility(View.GONE);
                vv.setVisibility(View.VISIBLE);
                if (!started[0]) {
                    started[0] = true;
                    vv.setVideoURI(item.uri);
                }
                vv.seekTo(vv.getCurrentPosition() >= vv.getDuration() - 50 ? 0 : vv.getCurrentPosition());
                vv.start();
            };
            vv.setOnInfoListener((mp, what, extra) -> {
                if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) img.setVisibility(View.INVISIBLE);
                return false;
            });
            vv.setOnCompletionListener(mp -> play.setVisibility(View.VISIBLE));
            vv.setOnErrorListener((mp, what, extra) -> {
                // Can't play this file: fall back to the still frame + play button, never crash/stall.
                started[0] = false;
                vv.setVisibility(View.INVISIBLE);
                img.setVisibility(View.VISIBLE);
                play.setVisibility(View.VISIBLE);
                return true;
            });
            play.setOnClickListener(x -> startPlayback.run());
            vv.setOnClickListener(x -> {
                if (vv.isPlaying()) { vv.pause(); play.setVisibility(View.VISIBLE); }
                else startPlayback.run();
            });
            d.setOnDismissListener(x -> { try { vv.stopPlayback(); } catch (Exception ignored) { } });
        }

        TextView pick = new TextView(activity);
        pick.setText(selection.isSelected(item.uri) ? R.string.attach_preview_deselect : R.string.attach_preview_select);
        pick.setTextColor(0xFFFFFFFF);
        pick.setTextSize(15f);
        pick.setTypeface(pick.getTypeface(), android.graphics.Typeface.BOLD);
        pick.setBackgroundResource(R.drawable.bg_hd_toggle_active);
        pick.setPadding(pad * 2, pad / 2 + 2, pad * 2, pad / 2 + 2);
        pick.setOnClickListener(x -> { toggleWithLimit(activity, selection, item, pick); d.dismiss(); });
        android.widget.FrameLayout.LayoutParams plp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
        plp.bottomMargin = pad * 2;
        root.addView(pick, plp);

        d.setContentView(root);
        d.show();
    }

    /** v963: starts the next page when the last visible cell is within PAGE_AHEAD_ROWS rows of the loaded end. */
    private static void maybeLoadMoreNearEnd(RecyclerView rv, RecentMediaGridAdapter adapter,
                                             Layouter layouter, Runnable loadMore) {
        if (loadMore == null) return;
        GridLayoutManager lm = rv.getLayoutManager() instanceof GridLayoutManager
                ? (GridLayoutManager) rv.getLayoutManager() : null;
        if (lm == null) return;
        int lastVisible = lm.findLastVisibleItemPosition();
        int total = adapter.getLoadedCount();
        if (lastVisible == RecyclerView.NO_POSITION || lastVisible >= total - layouter.cols * PAGE_AHEAD_ROWS) {
            loadMore.run();
        }
    }

    /** Fades the floating caption+send bar in when 1+ items are picked, out when none are.
     *  Alpha only: translationY belongs to Layouter#pinBar (keeps the bar on the visible edge). */
    private static void updateSelectionBar(AppCompatActivity activity, MediaSelectionState selection,
                                            View selectionBar, TextView sendCount) {
        if (selectionBar == null) return;
        if (sendCount != null) sendCount.setText(String.valueOf(Math.max(1, selection.size())));

        boolean shouldShow = !selection.isEmpty();
        boolean currentlyShown = selectionBar.getVisibility() == View.VISIBLE && selectionBar.getAlpha() > 0.5f;
        if (shouldShow == currentlyShown) return;

        if (shouldShow) {
            selectionBar.setVisibility(View.VISIBLE);
            selectionBar.animate().alpha(1f).setDuration(180)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                    .withEndAction(null).start();
        } else {
            selectionBar.animate().alpha(0f).setDuration(150)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator())
                    .withEndAction(() -> { if (selectionBar.getAlpha() <= 0.01f) selectionBar.setVisibility(View.GONE); })
                    .start();
        }
    }

    private static float dpToPx(AppCompatActivity activity, float dp) {
        return dp * activity.getResources().getDisplayMetrics().density;
    }

    /**
     * Real ceiling for BottomSheetBehavior#setMaxHeight — see the
     * "Overshoot fix" comment in bind() for why this can't just be
     * `DisplayMetrics.heightPixels - status_bar_height dimen`.
     *
     * IMPORTANT: measures off the BottomSheetDialog's OWN window, not the
     * host activity's. BottomSheetDialog opens a separate Window from the
     * activity, and on an edge-to-edge screen that dialog window has its
     * own independent WindowInsets dispatch/timing — reading the
     * activity's decorView/insets here was the actual root cause of the
     * sheet landing short of the screen edge (floating above the nav bar)
     * specifically on the very first expand, before anything had forced
     * the two windows' measurements back into agreement. Falls back to the
     * activity's window only if the dialog's own window isn't available
     * yet (called from bind(), before sheet.show()).
     */
    private static int computeMaxSheetHeightPx(AppCompatActivity activity, BottomSheetDialog sheet) {
        android.view.Window dialogWindow = sheet.getWindow();
        View decorView = dialogWindow != null ? dialogWindow.getDecorView()
                                               : activity.getWindow().getDecorView();
        int windowHeightPx = decorView.getHeight();
        int statusBarInsetPx = 0;
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(decorView);
        if (insets == null) {
            // Dialog window insets not dispatched yet — the activity's are
            // the closest available approximation for this early call.
            insets = ViewCompat.getRootWindowInsets(activity.getWindow().getDecorView());
        }
        if (insets != null) {
            statusBarInsetPx = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
        }
        if (statusBarInsetPx <= 0) {
            // Fallback for the pre-layout call: legacy dimen lookup.
            int statusBarResId = activity.getResources().getIdentifier(
                    "status_bar_height", "dimen", "android");
            if (statusBarResId > 0) {
                statusBarInsetPx = activity.getResources().getDimensionPixelSize(statusBarResId);
            }
        }
        if (windowHeightPx <= 0) {
            // Decor view not laid out yet — best available estimate.
            windowHeightPx = activity.getResources().getDisplayMetrics().heightPixels;
        }
        int topGapPx = Math.round(dpToPx(activity, 24f)); // sliver of chat stays visible, like the reference

        // Never trust the decorView-based measurement in isolation — right
        // after the dialog window attaches it can briefly read taller than
        // the real screen (that gap is exactly what let a fast fling,
        // released before the corrected re-measure lands, settle with the
        // sheet's top above y=0). Clamping against the plain DisplayMetrics
        // screen height too means the very first value handed to
        // setMaxHeight() is always the more conservative of the two, so it
        // can never be too tall — the later refresh can only tighten it
        // further, never loosen it past a safe bound.
        //
        // DisplayMetrics#heightPixels excludes the navigation bar, while the
        // dialog's decorView is edge-to-edge (now explicitly forced so via
        // WindowCompat.setDecorFitsSystemWindows in bind()) and genuinely
        // extends behind it. Clamping straight against heightPixels
        // therefore shrank the ceiling by the navigation bar's height, so
        // on the very first STATE_EXPANDED layout the bottom selection bar
        // landed short of the screen edge — floating above the nav bar with
        // a gap instead of sitting right above it. Add the nav bar inset
        // back in so the clamp matches the decorView's true edge-to-edge
        // height.
        int navBarInsetPx = 0;
        if (insets != null) {
            navBarInsetPx = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
        }
        int rawScreenHeightPx = activity.getResources().getDisplayMetrics().heightPixels + navBarInsetPx;
        windowHeightPx = Math.min(windowHeightPx, rawScreenHeightPx);

        return windowHeightPx - statusBarInsetPx - topGapPx;
    }

    /** Swaps the HD chip between its filled-green (ON) and outline (OFF) look. */
    private static void updateHdToggleVisual(TextView hdToggle, boolean enabled) {
        hdToggle.setBackgroundResource(enabled ? R.drawable.bg_hd_toggle_active : R.drawable.bg_hd_toggle_inactive);
        hdToggle.setTextColor(enabled ? 0xFFFFFFFF : ContextCompat.getColor(hdToggle.getContext(), R.color.text_secondary));
    }

    /**
     * Swaps the view-once icon between idle-grey and active-purple — same
     * two colors ChatActivity#setViewOnceMode uses for the input-bar
     * btn_view_once toggle, so the feature reads identically from either
     * entry point.
     */
    private static void updateViewOnceToggleVisual(ViewOnceIconView viewOnceToggle, boolean enabled) {
        // v1373: shared IconTintCache bitmap (24dp = 40dp - 2*8dp old padding); setImageBitmap is a no-op when unchanged.
        viewOnceToggle.setImageBitmap(com.callx.app.chat.ui.IconTintCache.get(viewOnceToggle.getContext(),
                R.drawable.ic_view_once, R.color.chat_input_text,
                Math.round(24f * viewOnceToggle.getResources().getDisplayMetrics().density)));
        viewOnceToggle.setColorFilter(ContextCompat.getColor(viewOnceToggle.getContext(),
                enabled ? R.color.attach_view_once_active   // active tint
                        : R.color.attach_icon_idle));       // idle/grey tint
    }

    /** Permissions that unlock the Recents grid on this Android version. */
    private static String[] mediaPermissions() {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            return new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"};
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            return new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO};
        }
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    /**
     * True if ANY media access is granted — images, videos, or Android 14's
     * "selected photos" (READ_MEDIA_VISUAL_USER_SELECTED, where MediaStore
     * returns just the items the user picked). Images and videos are queried
     * from separate tables, so one granted type is enough to show something;
     * the denied table just throws SecurityException which the loader catches.
     */
    static boolean hasMediaAccess(AppCompatActivity activity) {
        for (String perm : mediaPermissions()) {
            if (ContextCompat.checkSelfPermission(activity, perm) == PackageManager.PERMISSION_GRANTED) {
                return true;
            }
        }
        return false;
    }

    /**
     * Android 14+: the user granted only "selected photos" (VISUAL_USER_SELECTED) — MediaStore then
     * returns just those items. Re-requesting the media permissions shows the system dialog again so
     * they can pick more or allow everything.
     */
    private static boolean isPartialAccess(AppCompatActivity activity) {
        if (android.os.Build.VERSION.SDK_INT < 34) return false;
        return isGranted(activity, "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                && !isGranted(activity, Manifest.permission.READ_MEDIA_IMAGES)
                && !isGranted(activity, Manifest.permission.READ_MEDIA_VIDEO);
    }

    private static boolean isGranted(AppCompatActivity activity, String perm) {
        return ContextCompat.checkSelfPermission(activity, perm) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean shouldShowRationale(AppCompatActivity activity) {
        for (String perm : mediaPermissions()) {
            if (ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)) return true;
        }
        return false;
    }

    private static void openAppSettings(AppCompatActivity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", activity.getPackageName(), null)));
        } catch (Exception ignored) { /* no settings activity — toast already explains */ }
    }

    /**
     * Asks for the media permissions from inside an already-open sheet.
     * registerForActivityResult() must normally run before the Activity is
     * STARTED, which is long past by the time a sheet opens, so this goes
     * through the registry directly (and unregisters itself after one result).
     */
    private static void requestMediaAccess(AppCompatActivity activity, Runnable onResult) {
        final String key = "attach_sheet_media_perm_" + System.nanoTime();
        final ActivityResultLauncher<String[]>[] holder = new ActivityResultLauncher[1];
        holder[0] = activity.getActivityResultRegistry().register(key,
                new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                    if (holder[0] != null) holder[0].unregister();
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    onResult.run();
                });
        holder[0].launch(mediaPermissions());
    }

    /**
     * Empty-state text + "Allow access" button.
     * @param noMedia  access is fine but this folder/device has nothing to show
     * @param noAccess permission missing — show the permission message + button
     */
    private static void showEmptyState(View emptyView, View allowBtn, boolean noMedia, boolean noAccess) {
        showEmptyState(emptyView, allowBtn, noMedia, noAccess, false);
    }

    private static void showEmptyState(View emptyView, View allowBtn, boolean noMedia, boolean noAccess, boolean inFolder) {
        if (emptyView instanceof TextView) {
            ((TextView) emptyView).setText(noAccess ? R.string.attach_empty_no_permission
                    : (inFolder ? R.string.attach_empty_folder : R.string.attach_empty_no_media));
        }
        if (emptyView != null) emptyView.setVisibility(noMedia || noAccess ? View.VISIBLE : View.GONE);
        if (allowBtn != null) allowBtn.setVisibility(noAccess ? View.VISIBLE : View.GONE);
    }
}
