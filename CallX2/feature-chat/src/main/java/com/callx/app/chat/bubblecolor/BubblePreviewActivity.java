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

    private static final ExecutorService WP_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wallpaper-bake");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private boolean wpMode, wpIsColor, scopeThisChat = true, applying;
    private volatile boolean baking;
    private int wpColor;
    private String chatId;
    private WallpaperCropView crop;
    private ProgressBar loading;
    private TextView applyBtn, scopeThis, scopeAll, tabWp, tabSend, tabRecv;
    private View paneWp, paneSend, paneRecv;
    private BubbleSwatchGridView sendGrid, recvGrid;
    private BubbleHsvPickerView sendHsv, recvHsv;
    private int themeSent, themeRecv;

    private BubbleUi ui;
    private BubblePreviewCanvasView preview;
    private TextView undoBtn, redoBtn;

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
        body.addView(preview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
            BubbleColorStore.apply(getApplicationContext(), BubbleColorDraft.sent, BubbleColorDraft.recv);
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

        FrameLayout fl = new FrameLayout(this);
        fl.setBackgroundColor(0xFF000000);

        crop = new WallpaperCropView(this);
        if (wpIsColor) crop.setSolidColor(wpColor);
        fl.addView(crop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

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
        content.addView(buildWallpaperPanel());
        fl.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        loading = new ProgressBar(this);
        loading.setVisibility(wpIsColor ? View.GONE : View.VISIBLE);
        fl.addView(loading, new FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.CENTER));

        setContentView(fl);
        showPane(0);
        refreshHistoryButtons();

        if (!wpIsColor) decodeImageAsync(image);
    }

    private void decodeImageAsync(Uri image) {
        final android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        // ~1.3x the screen's long side is plenty to frame + zoom; bigger only wastes memory
        final int maxDim = Math.min(2560, Math.round(Math.max(dm.widthPixels, dm.heightPixels) * 1.3f));
        final Context app = getApplicationContext();
        WP_EXEC.execute(() -> {
            final Bitmap b = WallpaperBitmapUtil.decode(app, image, maxDim);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) { if (b != null) b.recycle(); return; }
                loading.setVisibility(View.GONE);
                if (b == null) {
                    Toast.makeText(this, "Couldn't open this image", Toast.LENGTH_SHORT).show();
                    finish();
                    return;
                }
                crop.setBitmap(b);
            });
        });
    }

    private View buildWallpaperPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);      // swallow touches so panel gestures never move the wallpaper
        panel.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4));
        final int panelBg = (ui.bg & 0x00FFFFFF) | 0xF2000000;
        android.graphics.drawable.GradientDrawable g = ui.round(panelBg, 26f, ui.stroke);
        g.setCornerRadii(new float[]{ui.dp(26), ui.dp(26), ui.dp(26), ui.dp(26), 0, 0, 0, 0});
        panel.setBackground(g);

        // tabs: Wallpaper | Send | Receive
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabWp = ui.pillButton(this, wpIsColor ? "Colour" : "Wallpaper", true);
        tabSend = ui.pillButton(this, "Send bubble", false);
        tabRecv = ui.pillButton(this, "Receive bubble", false);
        for (TextView t : new TextView[]{tabWp, tabSend, tabRecv}) {
            t.setTextSize(13f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(40), 1f);
            lp.leftMargin = ui.dp(3);
            lp.rightMargin = ui.dp(3);
            tabs.addView(t, lp);
        }
        tabWp.setOnClickListener(v -> showPane(0));
        tabSend.setOnClickListener(v -> showPane(1));
        tabRecv.setOnClickListener(v -> showPane(2));
        panel.addView(tabs, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        paneWp = buildWpPane();
        paneSend = buildColorPane(true);
        paneRecv = buildColorPane(false);
        panel.addView(paneWp);
        panel.addView(paneSend);
        panel.addView(paneRecv);

        applyBtn = ui.pillButton(this, "Apply", true);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(52));
        ap.setMargins(0, ui.dp(10), 0, ui.dp(10));
        applyBtn.setOnClickListener(v -> applyWallpaperMode());
        panel.addView(applyBtn, ap);
        return panel;
    }

    private View buildWpPane() {
        LinearLayout pane = new LinearLayout(this);
        pane.setOrientation(LinearLayout.VERTICAL);
        pane.setMinimumHeight(ui.dp(150));
        TextView lbl = ui.label(this, "Apply to", 14f, ui.sub, true);
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ll.topMargin = ui.dp(14);
        ll.bottomMargin = ui.dp(8);
        pane.addView(lbl, ll);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        scopeThis = ui.pillButton(this, "This chat", true);
        scopeAll = ui.pillButton(this, "All chats", false);
        scopeThis.setTextSize(14f);
        scopeAll.setTextSize(14f);
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, ui.dp(42), 1f);
        a.rightMargin = ui.dp(6);
        LinearLayout.LayoutParams c = new LinearLayout.LayoutParams(0, ui.dp(42), 1f);
        c.leftMargin = ui.dp(6);
        chips.addView(scopeThis, a);
        chips.addView(scopeAll, c);
        scopeThis.setOnClickListener(v -> { scopeThisChat = true; styleScope(); });
        scopeAll.setOnClickListener(v -> { scopeThisChat = false; styleScope(); });
        pane.addView(chips);
        if (chatId == null) { scopeThisChat = false; scopeThis.setVisibility(View.GONE); styleScope(); }

        if (!wpIsColor) {
            TextView hint = ui.label(this, "Drag to move  \u2022  Pinch to zoom  \u2022  Double-tap to reset",
                    12.5f, ui.sub, false);
            hint.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hl.topMargin = ui.dp(14);
            pane.addView(hint, hl);
            TextView reset = ui.label(this, "Reset position", 13.5f, BubbleUi.ACCENT, true);
            reset.setGravity(Gravity.CENTER);
            reset.setPadding(0, ui.dp(8), 0, ui.dp(8));
            reset.setClickable(true);
            reset.setOnClickListener(v -> crop.resetFit());
            pane.addView(reset, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        styleScope();
        return pane;
    }

    private void styleScope() {
        scopeThis.setTextColor(scopeThisChat ? 0xFFFFFFFF : ui.sub);
        scopeThis.setBackground(ui.round(scopeThisChat ? BubbleUi.ACCENT : ui.card, 28f, scopeThisChat ? 0 : ui.stroke));
        scopeAll.setTextColor(!scopeThisChat ? 0xFFFFFFFF : ui.sub);
        scopeAll.setBackground(ui.round(!scopeThisChat ? BubbleUi.ACCENT : ui.card, 28f, !scopeThisChat ? 0 : ui.stroke));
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

        TextView more = ui.label(this, "Custom colour  \u25BE", 13.5f, BubbleUi.ACCENT, true);
        more.setGravity(Gravity.CENTER);
        more.setPadding(0, ui.dp(8), 0, ui.dp(4));
        more.setClickable(true);
        more.setOnClickListener(v -> {
            final boolean show = hsv.getVisibility() != View.VISIBLE;
            hsv.setVisibility(show ? View.VISIBLE : View.GONE);
            more.setText(show ? "Custom colour  \u25B4" : "Custom colour  \u25BE");
            if (show) {
                final int cur = send ? BubbleColorDraft.sent : BubbleColorDraft.recv;
                hsv.setColor(cur != 0 ? cur : theme);
            }
        });
        pane.addView(more, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pane.addView(hsv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return pane;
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

    private void syncSelections() {
        if (sendGrid != null) sendGrid.setSelected(indexOf(BubbleColorStore.SEND_PRESETS, BubbleColorDraft.sent));
        if (recvGrid != null) recvGrid.setSelected(indexOf(BubbleColorStore.RECV_PRESETS, BubbleColorDraft.recv));
    }

    private static int indexOf(int[] presets, int value) {
        for (int i = 0; i < presets.length; i++) if (presets[i] == value) return i;
        return -1;
    }

    private void showPane(int which) {
        paneWp.setVisibility(which == 0 ? View.VISIBLE : View.GONE);
        paneSend.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
        paneRecv.setVisibility(which == 2 ? View.VISIBLE : View.GONE);
        styleTab(tabWp, which == 0);
        styleTab(tabSend, which == 1);
        styleTab(tabRecv, which == 2);
        if (which != 0) syncSelections();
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
    private void applyWallpaperMode() {
        if (applying) return;
        if (!wpIsColor && !crop.hasBitmap()) {
            Toast.makeText(this, "Image is still loading", Toast.LENGTH_SHORT).show();
            return;
        }
        applying = true;
        applyBtn.setText("Applying\u2026");
        applyBtn.setAlpha(0.7f);
        if (wpIsColor) { finishWallpaperApply(null); return; }

        final Context app = getApplicationContext();
        final Bitmap src = crop.bitmap();
        final Matrix snap = crop.matrixSnapshot();
        final int vw = crop.getWidth(), vh = crop.getHeight();
        final int outW = WallpaperApplier.width(app);
        final int outH = Math.max(1, Math.round(outW * (vh / (float) vw)));
        baking = true;
        WP_EXEC.execute(() -> {
            Bitmap out = null;
            File f = null;
            try {
                out = WallpaperCropView.bake(src, snap, vw, outW, outH);
                if (out != null) f = WallpaperBitmapUtil.saveJpeg(app, out, 88);
            } catch (Throwable ignored) {
                f = null;
            } finally {
                if (out != null) out.recycle();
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

    private void finishWallpaperApply(Uri baked) {
        final Context app = getApplicationContext();
        final ChatWallpaperManager wm = ChatWallpaperManager.get(app);
        final boolean thisChat = scopeThisChat && chatId != null;
        if (wpIsColor) {
            if (thisChat) wm.setWallpaperColor(chatId, wpColor);
            else { wm.setGlobalWallpaperColor(wpColor); if (chatId != null) wm.clearWallpaper(chatId); }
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
                || BubbleColorDraft.recv != BubbleColorStore.savedRecv()) {
            BubbleColorStore.apply(app, BubbleColorDraft.sent, BubbleColorDraft.recv);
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
        TextView title = ui.label(this, wpMode ? "Wallpaper preview" : "Preview", 20f, ui.text, true);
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
            refreshHistoryButtons();
            syncPanels();
        });
        redoBtn = actionBtn("\u21B7", "Redo", () -> {          // ↷
            BubbleColorDraft.redo();
            preview.setColors(BubbleColorDraft.sent, BubbleColorDraft.recv);
            refreshHistoryButtons();
            syncPanels();
        });
        TextView reset = actionBtn("\u21BA", "Reset to default", () -> {   // ↺ (now undoable)
            BubbleColorDraft.sent = 0;
            BubbleColorDraft.recv = 0;
            BubbleColorDraft.commit();
            preview.setColors(0, 0);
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
