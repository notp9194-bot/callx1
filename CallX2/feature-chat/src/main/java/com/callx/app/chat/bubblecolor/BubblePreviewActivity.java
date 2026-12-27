package com.callx.app.chat.bubblecolor;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.net.Uri;
import android.widget.ProgressBar;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.callx.app.conversation.canvas.BubblePreviewCanvasView;
import com.callx.app.chat.ui.WallpaperApplier;
import com.callx.app.utils.BubbleColorStore;
import com.callx.app.utils.ChatWallpaperManager;
import com.callx.app.utils.WallpaperBitmapUtil;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Screen 2 — live preview + Apply. The whole sample chat is ONE canvas view
 * ({@link BubblePreviewCanvasView}) painted with the real bubble drawable, so it is both faithful
 * and nearly free. Apply writes through {@link BubbleColorStore} (one async prefs write + one
 * version bump); open chats repaint only their visible rows on resume.
 */
public class BubblePreviewActivity extends AppCompatActivity {

    // ── v1072: wallpaper mode ────────────────────────────────────────────────
    // The SAME preview screen is reused when the user sets a chat wallpaper: the picked image (or solid
    // colour) is shown full-bleed behind the sample chat, can be dragged / pinch-zoomed to choose the
    // crop, bubble colours can be changed live below, and ONE Apply saves wallpaper + bubble colours.
    static final String EXTRA_WP_COLOR = "wp_color";
    static final String EXTRA_WP_IS_COLOR = "wp_is_color";
    static final String EXTRA_CHAT_ID = "wp_chat_id";

    /** Intent for the wallpaper preview with a gallery image (permission granted to this activity). */
    public static Intent wallpaperImageIntent(Context c, Uri image, String chatId) {
        Intent i = new Intent(c, BubblePreviewActivity.class);
        i.setData(image);
        i.setClipData(ClipData.newRawUri("wallpaper", image));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.putExtra(EXTRA_CHAT_ID, chatId);
        return i;
    }

    /** Intent for the wallpaper preview with a solid colour. */
    public static Intent wallpaperColorIntent(Context c, int color, String chatId) {
        Intent i = new Intent(c, BubblePreviewActivity.class);
        i.putExtra(EXTRA_WP_IS_COLOR, true);
        i.putExtra(EXTRA_WP_COLOR, color);
        i.putExtra(EXTRA_CHAT_ID, chatId);
        return i;
    }

    static final String EXTRA_WP_EDIT = "wp_edit";
    static final String EXTRA_SCOPE_ALL = "wp_scope_all";
    static final String EXTRA_WP_DIM = "wp_dim";          // saved brightness level (1 = original)
    static final String EXTRA_WP_CUR = "wp_current";      // value currently saved (reused when nothing changed)

    /**
     * "Edit wallpaper": opens this same preview with the wallpaper the chat currently shows (baked file or
     * solid colour), so it can be re-framed / dimmed / re-coloured and text, emoji or drawings added.
     * Returns null when the chat has no wallpaper (nothing to edit).
     */
    public static Intent editWallpaperIntent(Context c, String chatId) {
        final ChatWallpaperManager wm = ChatWallpaperManager.get(c);
        final String value = wm.getEffectiveWallpaper(chatId);
        if (value == null) return null;
        final Intent i;
        if (ChatWallpaperManager.isColorValue(value)) {
            // open on the ORIGINAL colour with the saved brightness, not the already-dimmed one
            i = wallpaperColorIntent(c, ChatWallpaperManager.parseBaseColor(value), chatId);
            i.putExtra(EXTRA_WP_DIM, ChatWallpaperManager.parseDim(value));
        } else {
            Uri data = Uri.parse(value);
            float dim = 1f;
            if (wm.isOwnedFile(value)) {
                final File baked = new File(data.getPath());
                final File base = ChatWallpaperManager.baseFileFor(baked);
                if (base.exists()) {            // un-dimmed twin: slider returns to the saved level, brightening works
                    data = Uri.fromFile(base);
                    dim = wm.getDim(baked);
                }
            }
            i = wallpaperImageIntent(c, data, chatId);
            i.putExtra(EXTRA_WP_DIM, dim);
            i.putExtra(EXTRA_WP_CUR, value);
        }
        i.putExtra(EXTRA_WP_EDIT, true);
        // only a global wallpaper is showing -> editing it should stay global ("All chats")
        i.putExtra(EXTRA_SCOPE_ALL, chatId == null || !wm.hasPerChatWallpaper(chatId));
        return i;
    }

    private static final ExecutorService WP_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wallpaper-bake");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private boolean wpMode, wpIsColor, wpEdit, scopeThisChat = true, applying;
    private WallpaperEditor editor;
    private View bottomBar, drawPanel;
    private volatile boolean baking;
    private int wpColor;
    private String chatId;
    private WallpaperCropView crop;
    private ProgressBar loading;
    private TextView applyBtn, scopeThis, scopeAll, tabSend, tabRecv;
    private View paneSend, paneRecv;
    // v1074: bubble-colour sheet (hidden until the bottom-left button is tapped) + brightness slider
    private View sheet, scrim, dimOverlay;
    private WallpaperDimSlider dimSlider;
    private boolean sheetOpen;
    private FrameLayout rootFrame;
    private volatile int decodeSeq;      // v1076: newest decode request wins; stale ones are dropped
    private androidx.activity.result.ActivityResultLauncher<String> pickLauncher;
    private float dimLevel = 1f;           // 1 = original, 0 = darkest
    private float initialDim = 1f;         // level the opened wallpaper was saved with
    private static final float MAX_DIM = 0.85f;
    private BubbleSwatchGridView sendGrid, recvGrid;
    private BubbleHsvPickerView sendHsv, recvHsv;
    private int themeSent, themeRecv;

    private BubbleUi ui;
    private BubblePreviewCanvasView preview;
    private TextView undoBtn, redoBtn;
    private SeekBar insetBar;      // v1426
    private TextView insetLabel;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new BubbleUi(this);
        BubbleColorDraft.ensureInit(this);   // v928: never start from an empty draft after process death

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(ui.bg);
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView())
                .setAppearanceLightStatusBars(!ui.dark);

        final Intent in = getIntent();
        wpIsColor = in.getBooleanExtra(EXTRA_WP_IS_COLOR, false);
        wpColor = in.getIntExtra(EXTRA_WP_COLOR, 0xFF111B21);
        chatId = in.getStringExtra(EXTRA_CHAT_ID);
        wpMode = wpIsColor || in.getData() != null;
        wpEdit = in.getBooleanExtra(EXTRA_WP_EDIT, false);
        scopeThisChat = !in.getBooleanExtra(EXTRA_SCOPE_ALL, false);
        initialDim = Math.max(0f, Math.min(1f, in.getFloatExtra(EXTRA_WP_DIM, 1f)));
        dimLevel = initialDim;
        if (wpMode) {
            // the baked wallpaper is screen-aspect portrait; keep the framing screen portrait too
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            // a fresh open edits the SAVED colours, not a draft abandoned by an earlier visit
            if (b == null) BubbleColorDraft.loadFromStore(this);
            buildWallpaperScreen(in.getData());
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            androidx.core.graphics.Insets s = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(0, s.top, 0, s.bottom);
            return insets;
        });

        root.addView(buildTopBar());

        ScrollView scroll = new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(12));
        body.addView(buildInfoCard());

        preview = new BubblePreviewCanvasView(this);
        preview.setAvatarColors(BubbleUi.ACCENT, ui.dark ? 0xFF5A5470 : 0xFFB9B1D6);
        preview.setColors(BubbleColorDraft.sent, BubbleColorDraft.recv);
        preview.setMediaInset(BubbleColorDraft.inset);
        body.addView(preview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(buildInsetCard());
        body.addView(buildInputBarMock());
        scroll.addView(body, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView apply = ui.pillButton(this, "Apply", true);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(54));
        ap.setMargins(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(14));
        apply.setOnClickListener(v -> {
            BubbleColorStore.apply(getApplicationContext(), BubbleColorDraft.sent, BubbleColorDraft.recv, BubbleColorDraft.inset);
            // v930: build the new tick bitmaps / accent memo off-thread so the first chat frame has no hitch
            com.callx.app.conversation.canvas.MessageBubbleCanvasView.prewarmBubbleColors(getApplicationContext());
            // v931: shared bubble drawable pool rebuilt now (main thread, 4 tiny objects) instead of in the first bind
            com.callx.app.conversation.canvas.MessageBubbleCanvasView.prewarmBubblePool(this);
            Toast.makeText(this, "Bubble colour applied", Toast.LENGTH_SHORT).show();
            setResult(RESULT_OK);
            finish();
        });
        root.addView(apply, ap);

        setContentView(root);
    }

    // ═════════════════════════ v1072 wallpaper mode ═════════════════════════

    private void buildWallpaperScreen(Uri image) {
        themeSent = androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.bubble_sent);
        themeRecv = androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.bubble_received);
        // white status icons: the wallpaper (not the theme) is behind the bar now
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView())
                .setAppearanceLightStatusBars(false);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        // v1074: swap the photo without leaving the preview (framing resets, dim + bubble colours are kept)
        pickLauncher = registerForActivityResult(
                new androidx.activity.result.contract.ActivityResultContracts.GetContent(), uri -> {
                    if (uri == null || applying) return;
                    loading.setVisibility(View.VISIBLE);
                    photoLoading = true;              // no Apply until the new photo is on screen
                    if (applyBtn != null) applyBtn.setAlpha(0.5f);
                    decodeImageAsync(uri);
                });

        FrameLayout fl = new FrameLayout(this);
        rootFrame = fl;
        fl.setBackgroundColor(0xFF000000);

        crop = new WallpaperCropView(this);
        if (wpIsColor) crop.setSolidColor(wpColor);
        fl.addView(crop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // v1074: dim layer between wallpaper and sample chat. Plain black view; the slider only changes its
        // alpha (a RenderNode property: no re-record, no relayout). Touches fall through to the crop view.
        // hasOverlappingRendering=false: a solid rect needs no offscreen layer for alpha, so dragging the slider
        // is a pure RenderNode alpha change (no saveLayer, no re-record, no relayout)
        dimOverlay = new View(this) {
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        dimOverlay.setBackgroundColor(0xFF000000);
        dimOverlay.setAlpha((1f - dimLevel) * MAX_DIM);   // restores the saved brightness when editing
        dimOverlay.setClickable(false);
        fl.addView(dimOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // text / emoji + drawing layers: above the dim, below the sample chat + bars. Same size as the crop view,
        // so view-space == baked-space (see WallpaperEditor.Snapshot#paint). Empty areas let touches fall through.
        editor = new WallpaperEditor(this, ui);
        editor.attachTo(fl);          // draw view + draw panel are built lazily on the first Draw tap

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            androidx.core.graphics.Insets s = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(0, s.top, 0, s.bottom);
            return insets;
        });
        content.addView(buildTopBar());

        // Sample chat on top of the wallpaper. Non-clickable on purpose: touches fall through to the
        // crop view underneath, so dragging anywhere over the bubbles still moves the wallpaper.
        FrameLayout previewHolder = new FrameLayout(this);
        preview = new BubblePreviewCanvasView(this);
        preview.setCompact(true);
        preview.setAvatarColors(BubbleUi.ACCENT, ui.dark ? 0xFF5A5470 : 0xFFB9B1D6);
        preview.setColors(BubbleColorDraft.sent, BubbleColorDraft.recv);
        previewHolder.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        content.addView(previewHolder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        bottomBar = buildBottomBar();
        content.addView(bottomBar);
        fl.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));


        // brightness / dimming pill, right edge, vertically centred
        dimSlider = new WallpaperDimSlider(this);
        dimSlider.setLevel(dimLevel);
        dimSlider.setListener((level, fromUser) -> {
            dimLevel = level;
            dimOverlay.setAlpha((1f - level) * MAX_DIM);
        });
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
                WallpaperDimSlider.desiredWidthPx(this), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        sp.rightMargin = ui.dp(12);
        fl.addView(dimSlider, sp);

        // scrim + bubble colour sheet (above everything except the loader)
        scrim = new View(this);
        scrim.setBackgroundColor(0x33000000);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> closeSheet());
        fl.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loading = new ProgressBar(this);
        loading.setVisibility(wpIsColor ? View.GONE : View.VISIBLE);
        fl.addView(loading, new FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.CENTER));

        setContentView(fl);
        refreshHistoryButtons();
        // v1076: the colour sheet (2 swatch grids + 2 pickers) is NOT built with the screen: it is built once,
        // when the main thread first goes idle after the first frame (or on the first tap, whichever is first).
        fl.post(() -> android.os.Looper.myQueue().addIdleHandler(() -> {
            if (!isFinishing() && !isDestroyed()) ensureSheet();
            return false;
        }));

        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (sheetOpen) { closeSheet(); return; }
                if (editor != null && editor.isDrawMode()) { setDrawMode(false); return; }
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
            }
        });

        if (!wpIsColor) decodeImageAsync(image);
    }

    private void decodeImageAsync(Uri image) {
        final android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        // v1076: ~1.1x the screen's long side (the baked file is only <=1080 px wide anyway) -> ~15% less
        // memory and faster decode + bake than 1.3x; bigger only wastes memory
        final int maxDim = Math.min(2560, Math.round(Math.max(dm.widthPixels, dm.heightPixels) * 1.1f));
        final Context app = getApplicationContext();
        final int seq = ++decodeSeq;
        WP_EXEC.execute(() -> {
            if (seq != decodeSeq) return;                  // superseded while queued: skip the decode entirely
            final Bitmap b = WallpaperBitmapUtil.decode(app, image, maxDim);
            if (b != null) b.prepareToDraw();   // v1078: GPU texture upload starts now (this thread), not inside the first frame
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || seq != decodeSeq) {   // destroyed or a newer pick won
                    if (b != null) b.recycle();
                    return;
                }
                loading.setVisibility(View.GONE);
                final boolean wasSwap = photoLoading;
                photoLoading = false;
                if (applyBtn != null) applyBtn.setAlpha(1f);
                if (b == null) {
                    Toast.makeText(this, "Couldn't open this image", Toast.LENGTH_SHORT).show();
                    if (!crop.hasBitmap()) finish();       // a failed SWAP keeps the current photo
                    return;
                }
                final Bitmap old = crop.bitmap();
                if (wasSwap) photoChanged = true;     // the saved file no longer matches the preview
                crop.setBitmap(b);
                if (old != null && old != b && !baking && !old.isRecycled()) old.recycle();
            });
        });
    }

    /** Always-visible slim bar. Row 1: scope toggle. Row 2: bubble colour (left) | change wallpaper (centre) | Apply (right). */
    private View buildBottomBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setGravity(Gravity.CENTER_HORIZONTAL);
        bar.setClickable(true);       // swallow touches so the bar never moves the wallpaper
        bar.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12));

        // edit tools: text / emoji / draw (all reuse the chat media editor's pickers + draw view)
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        tools.setBackground(ui.round(0x99000000, 26f, 0));
        tools.addView(toolChip("Aa  Text", () -> editor.addText()),
                new LinearLayout.LayoutParams(ui.dp(92), ui.dp(40)));
        tools.addView(toolChip("\uD83D\uDE0A  Emoji", () -> editor.addEmoji()),
                new LinearLayout.LayoutParams(ui.dp(92), ui.dp(40)));
        tools.addView(toolChip("\u270F  Draw", () -> setDrawMode(true)),
                new LinearLayout.LayoutParams(ui.dp(92), ui.dp(40)));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = ui.dp(10);
        bar.addView(tools, tlp);

        // scope toggle (one translucent pill, two chips)
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        chips.setBackground(ui.round(0x99000000, 26f, 0));
        scopeThis = ui.pillButton(this, "This chat", true);
        scopeAll = ui.pillButton(this, "All chats", false);
        scopeThis.setTextSize(13f);
        scopeAll.setTextSize(13f);
        chips.addView(scopeThis, new LinearLayout.LayoutParams(ui.dp(112), ui.dp(40)));
        chips.addView(scopeAll, new LinearLayout.LayoutParams(ui.dp(112), ui.dp(40)));
        scopeThis.setOnClickListener(v -> { scopeThisChat = true; styleScope(); });
        scopeAll.setOnClickListener(v -> { scopeThisChat = false; styleScope(); });
        if (chatId == null) { scopeThisChat = false; scopeThis.setVisibility(View.GONE); }
        styleScope();
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.bottomMargin = ui.dp(10);
        bar.addView(chips, cp);

        FrameLayout row = new FrameLayout(this);

        ImageView bubbleBtn = roundIconButton(com.callx.app.chat.R.drawable.ic_wp_palette, "Bubble colour");
        bubbleBtn.setOnClickListener(v -> openSheet());
        row.addView(bubbleBtn, new FrameLayout.LayoutParams(ui.dp(52), ui.dp(52), Gravity.START | Gravity.CENTER_VERTICAL));

        if (!wpIsColor) {   // a solid colour has no photo to swap
            ImageView changeBtn = roundIconButton(com.callx.app.chat.R.drawable.ic_wp_gallery, "Change wallpaper");
            changeBtn.setOnClickListener(v -> { if (!applying) pickLauncher.launch("image/*"); });
            row.addView(changeBtn, new FrameLayout.LayoutParams(ui.dp(52), ui.dp(52), Gravity.CENTER));
        }

        applyBtn = ui.pillButton(this, "Apply", true);
        applyBtn.setOnClickListener(v -> applyWallpaperMode());
        row.addView(applyBtn, new FrameLayout.LayoutParams(ui.dp(92), ui.dp(52), Gravity.END | Gravity.CENTER_VERTICAL));

        bar.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    private TextView toolChip(String label, Runnable r) {
        TextView t = ui.pillButton(this, label, false);
        t.setTextSize(13f);
        t.setTextColor(0xFFFFFFFF);
        t.setBackground(null);
        t.setOnClickListener(v -> { if (!applying) r.run(); });
        return t;
    }

    private void setDrawMode(boolean on) {
        if (editor == null) return;
        if (on && drawPanel == null) {   // first Draw tap: build the toolbar once (above bars, below the colour sheet)
            drawPanel = editor.buildDrawPanel(() -> setDrawMode(false));
            final FrameLayout.LayoutParams dpl = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
            dpl.setMargins(ui.dp(10), 0, ui.dp(10), ui.dp(10));
            rootFrame.addView(drawPanel, dpl);
        }
        editor.setDrawMode(on);
        if (drawPanel != null) drawPanel.setVisibility(on ? View.VISIBLE : View.GONE);
        bottomBar.setVisibility(on ? View.GONE : View.VISIBLE);
        if (dimSlider != null) dimSlider.setVisibility(on ? View.GONE : View.VISIBLE);
    }

    private ImageView roundIconButton(int res, String desc) {
        ImageView b = new ImageView(this);
        b.setImageResource(res);
        b.setColorFilter(0xFF111111);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setPadding(ui.dp(13), ui.dp(13), ui.dp(13), ui.dp(13));
        b.setBackground(ui.round(0xFFFFFFFF, 26f, 0));
        b.setContentDescription(desc);
        return b;
    }

    private void styleScope() {
        scopeThis.setTextColor(scopeThisChat ? 0xFFFFFFFF : 0xFFE0E0E0);
        scopeThis.setBackground(scopeThisChat ? ui.round(BubbleUi.ACCENT, 22f, 0) : null);
        scopeAll.setTextColor(!scopeThisChat ? 0xFFFFFFFF : 0xFFE0E0E0);
        scopeAll.setBackground(!scopeThisChat ? ui.round(BubbleUi.ACCENT, 22f, 0) : null);
    }

    /** Bottom sheet: Send | Receive tabs, swatches, optional custom picker, Done. Hidden until opened. */
    private View buildColorSheet() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);
        panel.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(4));
        final int panelBg = (ui.bg & 0x00FFFFFF) | 0xFA000000;
        android.graphics.drawable.GradientDrawable g = ui.round(panelBg, 26f, ui.stroke);
        g.setCornerRadii(new float[]{ui.dp(26), ui.dp(26), ui.dp(26), ui.dp(26), 0, 0, 0, 0});
        panel.setBackground(g);
        ViewCompat.setOnApplyWindowInsetsListener(panel, (v, insets) -> {
            androidx.core.graphics.Insets s = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(4) + s.bottom);
            return insets;
        });

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabSend = ui.pillButton(this, "Send bubble", true);
        tabRecv = ui.pillButton(this, "Receive bubble", false);
        for (TextView t : new TextView[]{tabSend, tabRecv}) {
            t.setTextSize(13f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(40), 1f);
            lp.leftMargin = ui.dp(3);
            lp.rightMargin = ui.dp(3);
            tabs.addView(t, lp);
        }
        tabSend.setOnClickListener(v -> showPane(1));
        tabRecv.setOnClickListener(v -> showPane(2));
        panel.addView(tabs, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        paneSend = buildColorPane(true);
        paneRecv = buildColorPane(false);
        // scroll so the custom picker never pushes the sheet off small screens
        android.widget.ScrollView sv = new android.widget.ScrollView(this) {
            @Override protected void onMeasure(int w, int h) {
                final int max = Math.round(getResources().getDisplayMetrics().heightPixels * 0.5f);
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
            }
        };
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout panes = new LinearLayout(this);
        panes.setOrientation(LinearLayout.VERTICAL);
        panes.addView(paneSend);
        panes.addView(paneRecv);
        sv.addView(panes);
        panel.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView done = ui.pillButton(this, "Done", true);
        done.setOnClickListener(v -> closeSheet());
        LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(48));
        dp.setMargins(0, ui.dp(8), 0, ui.dp(10));
        panel.addView(done, dp);
        return panel;
    }

    private void hideNavBar() {
        final androidx.core.view.WindowInsetsControllerCompat c =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.setSystemBarsBehavior(androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsetsCompat.Type.navigationBars());
    }

    /** The system re-shows the bar after the gallery picker / dialogs: hide it again when focus returns. */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && wpMode) hideNavBar();
    }

    private void ensureSheet() {
        if (sheet != null) return;
        sheet = buildColorSheet();
        sheet.setVisibility(View.INVISIBLE);
        rootFrame.addView(sheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        showPane(1);
    }

    private void openSheet() {
        if (sheetOpen) return;
        ensureSheet();
        sheetOpen = true;
        syncSelections();
        scrim.setAlpha(0f);
        scrim.setVisibility(View.VISIBLE);
        scrim.animate().alpha(1f).setDuration(180).start();
        sheet.setVisibility(View.VISIBLE);
        sheet.setTranslationY(ui.dp(600));       // off-screen until measured
        sheet.post(() -> {
            if (!sheetOpen) return;
            sheet.setTranslationY(sheet.getHeight());
            sheet.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            sheet.animate().translationY(0f).setDuration(220)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                    .withEndAction(() -> sheet.setLayerType(View.LAYER_TYPE_NONE, null)).start();
        });
    }

    private void closeSheet() {
        if (!sheetOpen) return;
        sheetOpen = false;
        scrim.animate().alpha(0f).setDuration(160).withEndAction(() -> scrim.setVisibility(View.GONE)).start();
        sheet.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        sheet.animate().translationY(sheet.getHeight()).setDuration(180)
                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction(() -> {
                    sheet.setLayerType(View.LAYER_TYPE_NONE, null);
                    if (!sheetOpen) sheet.setVisibility(View.INVISIBLE);
                }).start();
    }

    /** Swatch presets (same grids as the Bubble Colour screen) + an inline custom picker toggle. */
    private View buildColorPane(boolean send) {
        LinearLayout pane = new LinearLayout(this);
        pane.setOrientation(LinearLayout.VERTICAL);
        pane.setMinimumHeight(ui.dp(150));
        final int[] presets = send ? BubbleColorStore.SEND_PRESETS : BubbleColorStore.RECV_PRESETS;
        final int theme = send ? themeSent : themeRecv;
        final int[] resolved = new int[presets.length];
        for (int i = 0; i < resolved.length; i++) resolved[i] = presets[i] != 0 ? presets[i] : theme;

        BubbleSwatchGridView grid = new BubbleSwatchGridView(this, BubbleUi.ACCENT);
        grid.setColors(resolved);
        grid.setDescription(send ? "Send bubble colour" : "Receive bubble colour",
                send ? BubbleColorStore.SEND_NAMES : BubbleColorStore.RECV_NAMES);
        grid.setOnPick(i -> {
            if (send) BubbleColorDraft.sent = presets[i]; else BubbleColorDraft.recv = presets[i];
            onDraftChanged();
            if (wpMode && sheet != null) sheet.postDelayed(this::closeSheet, 140);   // v1074: pick -> sheet hides
        });
        if (send) sendGrid = grid; else recvGrid = grid;
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gp.topMargin = ui.dp(8);
        pane.addView(grid, gp);

        final BubbleHsvPickerView hsv = new BubbleHsvPickerView(this);
        hsv.setVisibility(View.GONE);
        hsv.setOnColor(color -> {
            if (send) BubbleColorDraft.sent = color; else BubbleColorDraft.recv = color;
            onDraftChanged();
        });
        if (send) sendHsv = hsv; else recvHsv = hsv;

        // Chosen colour as #RRGGBB; tap to type an exact one.
        final TextView code = ui.label(this, "", 13.5f, ui.text, true);
        code.setGravity(Gravity.CENTER);
        code.setPadding(0, ui.dp(6), 0, ui.dp(8));
        code.setVisibility(View.GONE);
        code.setOnClickListener(v -> askHex(send));
        if (send) sendCode = code; else recvCode = code;

        TextView more = ui.label(this, "Custom colour  \u25BE", 13.5f, BubbleUi.ACCENT, true);
        more.setGravity(Gravity.CENTER);
        more.setPadding(0, ui.dp(8), 0, ui.dp(4));
        more.setClickable(true);
        more.setOnClickListener(v -> {
            final boolean show = hsv.getVisibility() != View.VISIBLE;
            hsv.setVisibility(show ? View.VISIBLE : View.GONE);
            code.setVisibility(show ? View.VISIBLE : View.GONE);
            // The swatches make room, so the whole picker (rainbow strip included) is on screen.
            grid.setVisibility(show ? View.GONE : View.VISIBLE);
            more.setText(show ? "Custom colour  \u25B4" : "Custom colour  \u25BE");
            if (show) {
                final int cur = send ? BubbleColorDraft.sent : BubbleColorDraft.recv;
                hsv.setColor(cur != 0 ? cur : theme);
            }
        });
        pane.addView(more, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pane.addView(code, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pane.addView(hsv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return pane;
    }

    /** v1426: "Photo gap" slider (0..8 dp) — gap between photo/video/album and the bubble edge. Draft only until Apply. */
    private View buildInsetCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(8));
        card.setBackground(ui.round(ui.card, 18f, ui.stroke));
        insetLabel = ui.label(this, "", 14.5f, ui.text, true);
        card.addView(insetLabel);
        insetBar = new SeekBar(this);
        insetBar.setMax(BubbleColorStore.MEDIA_INSET_MAX_DP);
        insetBar.setProgress(BubbleColorDraft.inset);
        insetBar.setContentDescription("Photo and video gap inside the bubble");
        insetBar.setProgressTintList(android.content.res.ColorStateList.valueOf(BubbleUi.ACCENT));
        insetBar.setThumbTintList(android.content.res.ColorStateList.valueOf(BubbleUi.ACCENT));
        insetBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (!fromUser || p == BubbleColorDraft.inset) return;
                BubbleColorDraft.inset = p;
                BubbleColorDraft.commit();
                preview.setMediaInset(p);      // draw-only
                setInsetLabel(p);
                refreshHistoryButtons();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) { }
        });
        card.addView(insetBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setInsetLabel(BubbleColorDraft.inset);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(10);
        lp.bottomMargin = ui.dp(4);
        card.setLayoutParams(lp);
        return card;
    }

    private void setInsetLabel(int dp) {
        if (insetLabel != null) insetLabel.setText("Photo gap  \u00B7  " + dp + " dp");
    }

    /** Undo / redo / reset changed the draft: bring the slider + sample back in line. */
    private void syncInsetUi() {
        if (preview != null) preview.setMediaInset(BubbleColorDraft.inset);
        if (insetBar != null && insetBar.getProgress() != BubbleColorDraft.inset) insetBar.setProgress(BubbleColorDraft.inset);
        setInsetLabel(BubbleColorDraft.inset);
    }

    /** A swatch / picker changed the draft: record undo step, repaint the sample chat only. */
    private void onDraftChanged() {
        BubbleColorDraft.commit();
        preview.setColors(BubbleColorDraft.sent, BubbleColorDraft.recv);
        refreshHistoryButtons();
        syncSelections();
    }

    /** Undo / redo / reset changed the draft from outside the panel: bring the panel back in line. */
    private void syncPanels() {
        if (!wpMode) return;
        syncSelections();
        if (sendHsv != null && sendHsv.getVisibility() == View.VISIBLE)
            sendHsv.setColor(BubbleColorDraft.sent != 0 ? BubbleColorDraft.sent : themeSent);
        if (recvHsv != null && recvHsv.getVisibility() == View.VISIBLE)
            recvHsv.setColor(BubbleColorDraft.recv != 0 ? BubbleColorDraft.recv : themeRecv);
    }

    private TextView sendCode, recvCode;

    private String hexOf(boolean send) {
        final int c = send ? (BubbleColorDraft.sent != 0 ? BubbleColorDraft.sent : themeSent)
                : (BubbleColorDraft.recv != 0 ? BubbleColorDraft.recv : themeRecv);
        return String.format(java.util.Locale.US, "#%06X", 0xFFFFFF & c);
    }

    private void askHex(boolean send) {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setText(hexOf(send));
        input.setSelectAllOnFocus(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(7)});
        new android.app.AlertDialog.Builder(this)
                .setTitle("Colour code")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("OK", (dialog, which) -> {
                    String t = input.getText().toString().trim();
                    if (t.startsWith("#")) t = t.substring(1);
                    if (!t.matches("[0-9a-fA-F]{6}")) {
                        Toast.makeText(this, "Enter 6 characters, like #3A7BFF", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    final int colour = 0xFF000000 | Integer.parseInt(t, 16);
                    if (send) BubbleColorDraft.sent = colour; else BubbleColorDraft.recv = colour;
                    onDraftChanged();
                    final BubbleHsvPickerView picker = send ? sendHsv : recvHsv;
                    if (picker != null) picker.setColor(colour);
                })
                .show();
    }

    private void syncSelections() {
        if (sendCode != null) sendCode.setText(hexOf(true) + "  \u270E");
        if (recvCode != null) recvCode.setText(hexOf(false) + "  \u270E");
        if (sendGrid != null) sendGrid.setSelected(indexOf(BubbleColorStore.SEND_PRESETS, BubbleColorDraft.sent));
        if (recvGrid != null) recvGrid.setSelected(indexOf(BubbleColorStore.RECV_PRESETS, BubbleColorDraft.recv));
    }

    private static int indexOf(int[] presets, int value) {
        for (int i = 0; i < presets.length; i++) if (presets[i] == value) return i;
        return -1;
    }

    /** which: 1 = send, 2 = receive. */
    private void showPane(int which) {
        paneSend.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
        paneRecv.setVisibility(which == 2 ? View.VISIBLE : View.GONE);
        styleTab(tabSend, which == 1);
        styleTab(tabRecv, which == 2);
        syncSelections();
    }

    private void styleTab(TextView t, boolean on) {
        t.setTextColor(on ? 0xFFFFFFFF : ui.sub);
        t.setBackground(ui.round(on ? BubbleUi.ACCENT : ui.card, 28f, on ? 0 : ui.stroke));
    }

    /**
     * ONE Apply for wallpaper + bubble colours. The framed region is rendered once, off the main thread,
     * into a screen-aspect JPEG in app storage (so the chat later only decodes a small local file), then
     * the wallpaper + (changed) bubble colours are saved in one go.
     */
    private boolean photoLoading, photoChanged;

    private void applyWallpaperMode() {
        if (applying || photoLoading) return;
        if (!wpIsColor && !crop.hasBitmap()) {
            Toast.makeText(this, "Image is still loading", Toast.LENGTH_SHORT).show();
            return;
        }
        applying = true;
        applyBtn.setText("Applying\u2026");
        applyBtn.setAlpha(0.7f);
        final boolean hasEdits = editor != null && editor.hasEdits();
        // Edit Wallpaper opened and nothing changed (framing, dim, text/emoji/draw): reuse the saved file as-is —
        // no decode-sized bake, no JPEG re-encode (which would also lose quality), no new file.
        final String cur = getIntent().getStringExtra(EXTRA_WP_CUR);
        if (wpEdit && !wpIsColor && !photoChanged && !hasEdits && dimLevel == initialDim && crop.isAtFit()
                && cur != null && cur.startsWith("file:")) {
            finishWallpaperApply(Uri.parse(cur));
            return;
        }
        // a plain solid colour needs no file; with text / emoji / drawing it is baked like a photo
        if (wpIsColor && !hasEdits) { finishWallpaperApply(null); return; }

        final Context app = getApplicationContext();
        final Bitmap src = wpIsColor ? null : crop.bitmap();
        final Matrix snap = wpIsColor ? null : crop.matrixSnapshot();
        final WallpaperEditor.Snapshot edits = hasEdits ? editor.snapshot() : null;
        final int solid = wpIsColor ? dimColor(wpColor, (1f - dimLevel) * MAX_DIM) : 0;
        final int vw = crop.getWidth(), vh = crop.getHeight();
        final int outW = WallpaperApplier.width(app);
        final int outH = Math.max(1, Math.round(outW * (vh / (float) vw)));
        final int dimAlpha = Math.round((1f - dimLevel) * MAX_DIM * 255f);
        baking = true;
        WP_EXEC.execute(() -> {
            Bitmap w = null, d = null;
            File f = null;
            try {
                // ONE wallpaper bake (framing / scaling = the expensive draw), un-dimmed and without edits.
                w = renderVariant(src, snap, vw, vh, outW, outH, 0, wpIsColor ? wpColor : 0, null);
                if (w != null) {
                    f = new File(ChatWallpaperManager.wallpaperDir(app), "wp_" + System.currentTimeMillis() + ".jpg");
                    if (dimAlpha > 0) {
                        // dimmed copy = memcpy of w + one black fill; edits go on top of it, never dimmed
                        d = w.copy(Bitmap.Config.ARGB_8888, true);
                        new android.graphics.Canvas(d).drawColor(dimAlpha << 24);
                        if (edits != null) {
                            edits.paint(new android.graphics.Canvas(d), vw, vh, outW);
                            edits.paint(new android.graphics.Canvas(w), vw, vh, outW);
                        }
                        // un-dimmed twin (restores / raises brightness in "Edit wallpaper") encodes in parallel
                        final File base = ChatWallpaperManager.baseFileFor(f);
                        final Bitmap wf = w;
                        final boolean[] baseOk = {false};
                        final Thread t = new Thread(() ->
                                baseOk[0] = WallpaperBitmapUtil.saveJpegTo(base, wf, 88), "wallpaper-base-encode");
                        t.start();
                        final boolean mainOk = WallpaperBitmapUtil.saveJpegTo(f, d, 88);
                        t.join();
                        if (!mainOk) f = null;
                        else if (baseOk[0]) ChatWallpaperManager.get(app).setDim(f, dimLevel);
                        else //noinspection ResultOfMethodCallIgnored
                            base.delete();
                    } else {
                        if (edits != null) edits.paint(new android.graphics.Canvas(w), vw, vh, outW);
                        if (!WallpaperBitmapUtil.saveJpegTo(f, w, 88)) f = null;
                    }
                }
            } catch (Throwable ignored) {
                f = null;
            } finally {
                if (w != null) w.recycle();
                if (d != null) d.recycle();
                baking = false;
            }
            final File ff = f;
            runOnUiThread(() -> {
                if (ff == null) {
                    applying = false;
                    applyBtn.setText("Apply");
                    applyBtn.setAlpha(1f);
                    Toast.makeText(this, "Couldn't save wallpaper", Toast.LENGTH_SHORT).show();
                    return;
                }
                finishWallpaperApply(Uri.fromFile(ff));
            });
        });
    }

    /** One baked frame: framed photo (or solid colour) + brightness, with text / emoji / strokes on top (never dimmed). */
    private Bitmap renderVariant(Bitmap src, Matrix snap, int vw, int vh, int outW, int outH,
                                 int dimAlpha, int solidColor, WallpaperEditor.Snapshot edits) {
        final Bitmap out;
        if (wpIsColor) {
            out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            out.eraseColor(solidColor);
        } else {
            out = WallpaperCropView.bake(src, snap, vw, outW, outH, dimAlpha);
        }
        if (out != null && edits != null) edits.paint(new android.graphics.Canvas(out), vw, vh, outW);
        return out;
    }

    private static int dimColor(int c, float a) {
        final float k = 1f - a;
        return 0xFF000000 | (Math.round(Color.red(c) * k) << 16) | (Math.round(Color.green(c) * k) << 8) | Math.round(Color.blue(c) * k);
    }

    private void finishWallpaperApply(Uri baked) {
        final Context app = getApplicationContext();
        final ChatWallpaperManager wm = ChatWallpaperManager.get(app);
        final boolean thisChat = scopeThisChat && chatId != null;
        if (wpIsColor && baked == null) {
            final int col = dimColor(wpColor, (1f - dimLevel) * MAX_DIM);   // dim baked into the colour: free at runtime
            if (thisChat) wm.setWallpaperColor(chatId, col, wpColor, dimLevel);
            else { wm.setGlobalWallpaperColor(col, wpColor, dimLevel); if (chatId != null) wm.clearWallpaper(chatId); }
        } else {
            if (thisChat) wm.setWallpaper(chatId, baked);
            else {
                wm.setGlobalWallpaper(baked);
                // "All chats" must also show in THIS chat right away, so drop its own override
                if (chatId != null) wm.clearWallpaper(chatId);
            }
            WallpaperApplier.preload(app, baked.toString());
        }
        // bubble colours: only touch the store (and bump the repaint version) if the draft really changed
        if (BubbleColorDraft.sent != BubbleColorStore.savedSent()
                || BubbleColorDraft.recv != BubbleColorStore.savedRecv()
                || BubbleColorDraft.inset != BubbleColorStore.savedMediaInset()) {
            BubbleColorStore.apply(app, BubbleColorDraft.sent, BubbleColorDraft.recv, BubbleColorDraft.inset);
            com.callx.app.conversation.canvas.MessageBubbleCanvasView.prewarmBubbleColors(app);
            com.callx.app.conversation.canvas.MessageBubbleCanvasView.prewarmBubblePool(this);
        }
        Toast.makeText(this, "Wallpaper applied", Toast.LENGTH_SHORT).show();
        setResult(RESULT_OK);
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // free the (large) decoded bitmap promptly unless a bake is still reading it
        if (editor != null && isFinishing()) editor.release();
        if (wpMode && crop != null && !baking && isFinishing()) {
            final Bitmap b = crop.bitmap();
            crop.setSolidColor(0);
            if (b != null && !b.isRecycled()) b.recycle();
        }
    }

    private View buildTopBar() {
        FrameLayout bar = new FrameLayout(this);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(56)));
        ImageView back = new ImageView(this);
        back.setImageResource(com.callx.app.core.R.drawable.ic_back);
        back.setColorFilter(ui.text);
        back.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        back.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        back.setBackground(ui.round(ui.card, 20f, ui.stroke));
        back.setContentDescription("Back");
        back.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(ui.dp(40), ui.dp(40));
        bp.gravity = Gravity.CENTER_VERTICAL | Gravity.START;
        bp.leftMargin = ui.dp(16);
        bar.addView(back, bp);
        TextView title = ui.label(this, wpMode ? (wpEdit ? "Edit wallpaper" : "Wallpaper preview") : "Preview", 20f, ui.text, true);
        if (wpMode) {   // readable on any wallpaper
            title.setTextSize(16f);
            title.setTextColor(0xFFFFFFFF);
            title.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
            title.setBackground(ui.round(0x99000000, 16f, 0));
        }
        bar.addView(title, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        // v941: top-right action group — undo, redo, reset (all act on the draft only)
        final int sz = 36, gap = 6, edge = 12;
        undoBtn = actionBtn("\u21B6", "Undo", () -> {          // ↶
            BubbleColorDraft.undo();
            preview.setColors(BubbleColorDraft.sent, BubbleColorDraft.recv);
            syncInsetUi();
            refreshHistoryButtons();
            syncPanels();
        });
        redoBtn = actionBtn("\u21B7", "Redo", () -> {          // ↷
            BubbleColorDraft.redo();
            preview.setColors(BubbleColorDraft.sent, BubbleColorDraft.recv);
            syncInsetUi();
            refreshHistoryButtons();
            syncPanels();
        });
        TextView reset = actionBtn("\u21BA", "Reset to default", () -> {   // ↺ (now undoable)
            BubbleColorDraft.sent = 0;
            BubbleColorDraft.recv = 0;
            BubbleColorDraft.inset = BubbleColorStore.MEDIA_INSET_DEFAULT_DP;
            BubbleColorDraft.commit();
            preview.setColors(0, 0);
            syncInsetUi();
            refreshHistoryButtons();
            syncPanels();
        });
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(ui.dp(sz), ui.dp(sz));
        rp.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
        rp.rightMargin = ui.dp(edge);
        bar.addView(reset, rp);
        FrameLayout.LayoutParams dp2 = new FrameLayout.LayoutParams(ui.dp(sz), ui.dp(sz));
        dp2.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
        dp2.rightMargin = ui.dp(edge + (sz + gap));
        bar.addView(redoBtn, dp2);
        FrameLayout.LayoutParams up = new FrameLayout.LayoutParams(ui.dp(sz), ui.dp(sz));
        up.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
        up.rightMargin = ui.dp(edge + 2 * (sz + gap));
        bar.addView(undoBtn, up);
        refreshHistoryButtons();
        return bar;
    }

    private TextView actionBtn(String glyph, String desc, Runnable r) {
        TextView t = ui.label(this, glyph, 20f, BubbleUi.ACCENT, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(ui.round(ui.card, 18f, ui.stroke));
        t.setContentDescription(desc);
        t.setClickable(true);
        t.setOnClickListener(v -> r.run());
        return t;
    }

    /** Dim + disable undo/redo when there is nothing to undo/redo. */
    private void refreshHistoryButtons() {
        if (undoBtn != null) {
            final boolean u = BubbleColorDraft.canUndo();
            undoBtn.setEnabled(u);
            undoBtn.setAlpha(u ? 1f : 0.35f);
        }
        if (redoBtn != null) {
            final boolean r = BubbleColorDraft.canRedo();
            redoBtn.setEnabled(r);
            redoBtn.setAlpha(r ? 1f : 0.35f);
        }
    }

    private View buildInfoCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        card.setBackground(ui.round(ui.card, 22f, ui.stroke));
        ImageView eye = new ImageView(this);
        eye.setImageResource(com.callx.app.chat.R.drawable.ic_eye);
        eye.setColorFilter(BubbleUi.ACCENT);
        card.addView(eye, new LinearLayout.LayoutParams(ui.dp(26), ui.dp(26)));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(ui.dp(14), 0, 0, 0);
        col.addView(ui.label(this, "This is how your chat will look", 15f, ui.text, true));
        TextView sub = ui.label(this, "Both send and receive bubbles", 13f, ui.sub, false);
        sub.setPadding(0, ui.dp(3), 0, 0);
        col.addView(sub);
        card.addView(col);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(4);
        card.setLayoutParams(lp);
        return card;
    }

    /** Static, non-interactive input-bar mock at the end of the sample chat. */
    private View buildInputBarMock() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(14), ui.dp(6), ui.dp(6), ui.dp(6));
        bar.setBackground(ui.round(ui.card, 28f, ui.stroke));
        bar.addView(ui.label(this, "😊", 20f, ui.text, false));
        TextView hint = ui.label(this, "Type a message…", 15f, ui.sub, false);
        hint.setPadding(ui.dp(10), 0, 0, 0);
        bar.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(icon(com.callx.app.core.R.drawable.ic_attach, ui.sub, 22, 6));
        bar.addView(icon(com.callx.app.core.R.drawable.ic_camera, ui.sub, 22, 6));
        ImageView send = icon(com.callx.app.core.R.drawable.ic_send, 0xFFFFFFFF, 44, 11);
        send.setBackground(ui.round(BubbleUi.ACCENT, 22f, 0));
        bar.addView(send);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(4);
        bar.setLayoutParams(lp);
        return bar;
    }

    private ImageView icon(int res, int tint, int sizeDp, int padDp) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setColorFilter(tint);
        v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        v.setPadding(ui.dp(padDp), ui.dp(padDp), ui.dp(padDp), ui.dp(padDp));
        v.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(sizeDp + padDp), ui.dp(sizeDp + padDp)));
        return v;
    }
}
