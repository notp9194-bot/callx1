package com.callx.app.chat.bubblecolor;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.callx.app.conversation.controllers.ChatStickerPickerActivity;
import com.callx.app.conversation.controllers.DrawOverlayView;
import com.callx.app.conversation.controllers.TeardropWidthSlider;

import java.util.ArrayList;
import java.util.List;

/**
 * Wallpaper editing layer for {@link BubblePreviewActivity} (text, emoji, freehand draw).
 *
 * Nothing new is invented here — it reuses the chat media editor's building blocks:
 *  - text / emoji  -> {@link ChatStickerPickerActivity} (same picker, same result keys as MediaEditActivity)
 *  - drawing       -> {@link DrawOverlayView} + {@link TeardropWidthSlider} + RainbowStrip colour sheet
 *  - baking        -> {@link DrawOverlayView#drawStrokes} + the same text painting rules as MediaEditActivity
 *
 * Both layers are full-bleed and sit in the same coordinate space as the wallpaper crop view, so what the
 * user sees on the preview is exactly what {@link Snapshot#paint} burns into the baked wallpaper file.
 */
final class WallpaperEditor {

    /** One text / emoji sticker. Same fields as MediaEditActivity.OverlayItem. */
    static final class Item {
        String text;
        boolean isEmoji;
        int color = Color.WHITE;
        float xFrac = 0.5f, yFrac = 0.45f, scale = 1f, rotationDeg = 0f, textSizeSp = 30f;
        String fontFamily = "default";
        boolean isBold, isItalic, hasBg;
        String textAlign = "center";

        Item copy() {
            Item c = new Item();
            c.text = text; c.isEmoji = isEmoji; c.color = color;
            c.xFrac = xFrac; c.yFrac = yFrac; c.scale = scale; c.rotationDeg = rotationDeg;
            c.textSizeSp = textSizeSp; c.fontFamily = fontFamily; c.isBold = isBold;
            c.isItalic = isItalic; c.hasBg = hasBg; c.textAlign = textAlign;
            return c;
        }
    }

    /** Immutable copy of the edits, safe to paint on a background thread. */
    static final class Snapshot {
        private final List<Item> items;
        private final List<DrawOverlayView.Stroke> strokes;
        private final float density;

        Snapshot(List<Item> items, List<DrawOverlayView.Stroke> strokes, float density) {
            this.items = items; this.strokes = strokes; this.density = density;
        }

        /** Paints onto the baked wallpaper bitmap ({@code outW x outH}); the on-screen view was {@code vw x vh}. */
        void paint(Canvas canvas, int vw, int vh, int outW) {
            final float k = outW / (float) vw;                 // view px -> baked px
            final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);  // one Paint for all items (was one per item)
            final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(0xCC000000);
            final java.util.HashMap<String, Typeface> faces = new java.util.HashMap<>(4);
            for (Item ov : items) {
                tp.setColor(ov.color);
                final int st = (ov.isBold && ov.isItalic) ? Typeface.BOLD_ITALIC
                        : ov.isBold ? Typeface.BOLD : ov.isItalic ? Typeface.ITALIC : Typeface.NORMAL;
                final String fam = ov.fontFamily == null ? "default" : ov.fontFamily;
                final String key = fam + "/" + st;
                Typeface tf = faces.get(key);
                if (tf == null) {
                    try { tf = Typeface.create(fam, st); } catch (Exception e) { tf = Typeface.DEFAULT; }
                    faces.put(key, tf);
                }
                tp.setTypeface(tf);
                final float ts = ov.textSizeSp * density * ov.scale * k;
                tp.setTextSize(ts);
                final float x = ov.xFrac * vw * k, y = ov.yFrac * vh * k;
                final String[] lines = ov.text.split("\n", -1);
                final float lineH = ts * 1.2f, blockH = lineH * lines.length;
                float maxW = 0f;
                for (String l : lines) maxW = Math.max(maxW, tp.measureText(l));

                if (ov.hasBg) {
                    final float px = 6f * density * k, py = 4f * density * k, r = 8f * density * k;
                    canvas.save();
                    canvas.translate(x, y);
                    canvas.rotate(ov.rotationDeg);
                    canvas.drawRoundRect(-maxW / 2 - px, -blockH / 2 - py, maxW / 2 + px, blockH / 2 + py, r, r, bg);
                    canvas.restore();
                }
                canvas.save();
                canvas.translate(x, y);
                canvas.rotate(ov.rotationDeg);
                float lineY = -blockH / 2f + ts * 0.85f;
                for (String l : lines) {
                    final float lw = tp.measureText(l);
                    final float lx = "left".equals(ov.textAlign) ? -maxW / 2f
                            : "right".equals(ov.textAlign) ? maxW / 2f - lw : -lw / 2f;
                    canvas.drawText(l, lx, lineY, tp);
                    lineY += lineH;
                }
                canvas.restore();
            }
            // strokes are stored normalised (0..1) against the view; fitScale = view px per baked px
            DrawOverlayView.drawStrokes(canvas, strokes, outW, canvas.getHeight(),
                    vw, vh, 0f, 0f, 1f / k, density, null);
        }
    }

    // ── state ────────────────────────────────────────────────────────────────
    private final AppCompatActivity act;
    private final BubbleUi ui;
    private final float density;
    private final ActivityResultLauncher<Intent> launcher;

    final FrameLayout stickerLayer;
    /** Created on the first Draw tap: a full-screen software-layer view costs a screen-sized buffer, so chats
     *  that never draw never pay for it. */
    private DrawOverlayView drawView;
    private FrameLayout host;
    private final List<Item> items = new ArrayList<>();
    private final List<DrawOverlayView.Stroke> strokes = new ArrayList<>();
    private Item editing;
    private boolean drawMode;
    private int drawColor = Color.WHITE;
    private float drawWidthDp = 8f;
    private boolean eraser;
    private Runnable onHistoryChanged;
    private final List<TextView> toolChips = new ArrayList<>();
    private final List<int[]> toolChipKind = new ArrayList<>();   // {isShape(0/1), type}
    private TextView eraserChip, undoBtn, redoBtn;
    private View colorDot;

    WallpaperEditor(AppCompatActivity act, BubbleUi ui) {
        this.act = act;
        this.ui = ui;
        this.density = act.getResources().getDisplayMetrics().density;
        this.launcher = act.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), this::onPickerResult);

        stickerLayer = new FrameLayout(act);
        stickerLayer.setClipChildren(false);

    }

    /** Adds the (cheap) sticker layer to {@code fl}; the draw view is inserted right above it on demand. */
    void attachTo(FrameLayout fl) {
        host = fl;
        fl.addView(stickerLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private DrawOverlayView ensureDrawView() {
        if (drawView != null) return drawView;
        final DrawOverlayView v = new DrawOverlayView(act);
        v.bindStrokes(strokes);
        v.setActiveColor(drawColor);
        v.setActiveWidthDp(drawWidthDp);
        v.setEraserMode(eraser);
        v.setOnStrokeChangeListener(this::refreshHistory);
        host.addView(v, host.indexOfChild(stickerLayer) + 1, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        drawView = v;
        refreshHistory();
        return v;
    }

    /** Frees the buffers promptly when the screen closes. */
    void release() {
        stickerLayer.removeAllViews();
        if (drawView != null) { drawView.setDrawingEnabled(false); drawView.bindStrokes(null); }
    }

    boolean hasEdits() { return !items.isEmpty() || !strokes.isEmpty(); }

    boolean isDrawMode() { return drawMode; }

    Snapshot snapshot() {
        final List<Item> copy = new ArrayList<>(items.size());
        for (Item i : items) copy.add(i.copy());
        return new Snapshot(copy, new ArrayList<>(strokes), density);
    }

    // ── text / emoji ──────────────────────────────────────────────────────────

    void addText()  { launchPicker(true, null); }
    void addEmoji() { launchPicker(false, null); }

    private void launchPicker(boolean text, Item existing) {
        editing = existing;
        final Intent i = new Intent(act, ChatStickerPickerActivity.class);
        i.putExtra(ChatStickerPickerActivity.EXTRA_TEXT_MODE, text);
        if (existing != null && !existing.isEmoji) {
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_TEXT, existing.text);
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_COLOR, existing.color);
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_FONT, existing.fontFamily);
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_SIZE, existing.textSizeSp);
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_BOLD, existing.isBold);
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_ITALIC, existing.isItalic);
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_ALIGN, existing.textAlign);
            i.putExtra(ChatStickerPickerActivity.EXTRA_PREFILL_HAS_BG, existing.hasBg);
        }
        launcher.launch(i);
    }

    private void onPickerResult(ActivityResult r) {
        final Item target = editing;
        editing = null;
        final Intent d = r.getData();
        if (r.getResultCode() != Activity.RESULT_OK || d == null) return;
        final String value = d.getStringExtra(ChatStickerPickerActivity.RESULT_VALUE);
        if (value == null || value.isEmpty()) return;
        final String type = d.getStringExtra(ChatStickerPickerActivity.RESULT_TYPE);

        final boolean inPlace = target != null;
        final Item ov = inPlace ? target : new Item();
        ov.text = value;
        ov.isEmoji = "emoji".equals(type);
        ov.color = d.getIntExtra(ChatStickerPickerActivity.RESULT_COLOR, Color.WHITE);
        if (!ov.isEmoji) {
            final String font = d.getStringExtra(ChatStickerPickerActivity.RESULT_FONT);
            ov.fontFamily = font != null ? font : "default";
            ov.textSizeSp = d.getFloatExtra(ChatStickerPickerActivity.RESULT_SIZE, 30f);
            ov.isBold = d.getBooleanExtra(ChatStickerPickerActivity.RESULT_BOLD, false);
            ov.isItalic = d.getBooleanExtra(ChatStickerPickerActivity.RESULT_ITALIC, false);
            ov.hasBg = d.getBooleanExtra(ChatStickerPickerActivity.RESULT_HAS_BG, false);
            final String align = d.getStringExtra(ChatStickerPickerActivity.RESULT_ALIGN);
            ov.textAlign = align != null ? align : "center";
        }
        if (inPlace) {
            final View old = findView(ov);
            if (old != null) stickerLayer.removeView(old);
        } else {
            items.add(ov);
        }
        render(ov);
    }

    private View findView(Item ov) {
        for (int i = 0; i < stickerLayer.getChildCount(); i++) {
            final View v = stickerLayer.getChildAt(i);
            if (v.getTag() == ov) return v;
        }
        return null;
    }

    private void render(Item ov) {
        final TextView tv = new TextView(act);
        tv.setText(ov.text);
        tv.setTextColor(ov.color);
        tv.setTextSize(ov.textSizeSp);
        final int style = (ov.isBold && ov.isItalic) ? Typeface.BOLD_ITALIC
                : ov.isBold ? Typeface.BOLD : ov.isItalic ? Typeface.ITALIC : Typeface.NORMAL;
        try {
            if (ov.fontFamily != null && !"default".equals(ov.fontFamily)) {
                tv.setTypeface(Typeface.create(ov.fontFamily, style));
            } else {
                tv.setTypeface(null, style);
            }
        } catch (Exception ignored) { }
        if (ov.hasBg) {
            tv.setBackgroundColor(0xCC000000);
            tv.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        } else {
            tv.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        }
        tv.setGravity("left".equals(ov.textAlign) ? Gravity.START
                : "right".equals(ov.textAlign) ? Gravity.END : Gravity.CENTER);
        tv.setTag(ov);
        stickerLayer.addView(tv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        tv.post(() -> position(tv, ov));
        attachGestures(tv, ov);
    }

    private void position(View v, Item ov) {
        final int pw = stickerLayer.getWidth(), ph = stickerLayer.getHeight();
        if (pw == 0 || ph == 0) return;
        v.setX(ov.xFrac * pw - v.getWidth() / 2f);
        v.setY(ov.yFrac * ph - v.getHeight() / 2f);
        v.setScaleX(ov.scale);
        v.setScaleY(ov.scale);
        v.setRotation(ov.rotationDeg);
    }

    /** Drag = move, two fingers = scale + rotate, tap on text = edit, long-press = delete (same as the media editor). */
    private void attachGestures(View v, Item ov) {
        final float[] last = new float[2];
        final float[] startDist = {0f}, startScale = {ov.scale}, startAngle = {0f}, startRot = {ov.rotationDeg};
        final GestureDetector tap = new GestureDetector(act, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (!ov.isEmoji) launchPicker(true, ov);
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                items.remove(ov);
                stickerLayer.removeView(v);
                Toast.makeText(act, ov.isEmoji ? "Sticker removed" : "Text removed", Toast.LENGTH_SHORT).show();
            }
        });
        v.setOnTouchListener((view, e) -> {
            tap.onTouchEvent(e);
            final int pw = stickerLayer.getWidth(), ph = stickerLayer.getHeight();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    last[0] = e.getRawX();
                    last[1] = e.getRawY();
                    view.setLayerType(View.LAYER_TYPE_HARDWARE, null);   // move/rotate = GPU transform, no re-raster
                    view.bringToFront();
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (e.getPointerCount() == 2) {
                        startDist[0] = dist(e);
                        startAngle[0] = angle(e);
                        startScale[0] = ov.scale;
                        startRot[0] = ov.rotationDeg;
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (e.getPointerCount() == 2 && startDist[0] > 0) {
                        ov.scale = Math.max(0.3f, Math.min(startScale[0] * (dist(e) / startDist[0]), 4f));
                        ov.rotationDeg = startRot[0] + (angle(e) - startAngle[0]);
                        view.setScaleX(ov.scale);
                        view.setScaleY(ov.scale);
                        view.setRotation(ov.rotationDeg);
                    } else if (e.getPointerCount() == 1) {
                        view.setX(view.getX() + (e.getRawX() - last[0]));
                        view.setY(view.getY() + (e.getRawY() - last[1]));
                        last[0] = e.getRawX();
                        last[1] = e.getRawY();
                        if (pw > 0 && ph > 0) {
                            ov.xFrac = (view.getX() + view.getWidth() / 2f) / pw;
                            ov.yFrac = (view.getY() + view.getHeight() / 2f) / ph;
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    view.setLayerType(View.LAYER_TYPE_NONE, null);
                    if (pw > 0 && ph > 0) {
                        ov.xFrac = (view.getX() + view.getWidth() / 2f) / pw;
                        ov.yFrac = (view.getY() + view.getHeight() / 2f) / ph;
                    }
                    return true;
                default:
                    return false;
            }
        });
    }

    private static float dist(MotionEvent e) {
        final float dx = e.getX(0) - e.getX(1), dy = e.getY(0) - e.getY(1);
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private static float angle(MotionEvent e) {
        return (float) Math.toDegrees(Math.atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0)));
    }

    // ── draw ─────────────────────────────────────────────────────────────────

    void setDrawMode(boolean on) {
        drawMode = on;
        if (on) ensureDrawView();
        if (drawView != null) drawView.setDrawingEnabled(on);
        // text/emoji must not steal touches while drawing
        stickerLayer.setEnabled(!on);
        for (int i = 0; i < stickerLayer.getChildCount(); i++) stickerLayer.getChildAt(i).setEnabled(!on);
    }

    void setOnHistoryChanged(Runnable r) { onHistoryChanged = r; }

    private void refreshHistory() {
        if (drawView == null) return;
        if (undoBtn != null) { final boolean u = drawView.canUndo(); undoBtn.setEnabled(u); undoBtn.setAlpha(u ? 1f : 0.35f); }
        if (redoBtn != null) { final boolean r = drawView.canRedo(); redoBtn.setEnabled(r); redoBtn.setAlpha(r ? 1f : 0.35f); }
        if (onHistoryChanged != null) onHistoryChanged.run();
    }

    /** Draw toolbar: brushes + shapes (scrolling row), colour, width, eraser, undo/redo/clear, Done. */
    View buildDrawPanel(Runnable onDone) {
        final LinearLayout panel = new LinearLayout(act);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);                 // never let panel touches reach the wallpaper / draw layer
        panel.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        panel.setBackground(ui.round(0xCC000000, 22f, 0));

        // row 1 — brushes + shapes
        final HorizontalScrollView hs = new HorizontalScrollView(act);
        hs.setHorizontalScrollBarEnabled(false);
        final LinearLayout chips = new LinearLayout(act);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        hs.addView(chips);
        addChip(chips, "Pen", 0, DrawOverlayView.BRUSH_PEN);
        addChip(chips, "Marker", 0, DrawOverlayView.BRUSH_MARKER);
        addChip(chips, "Highlighter", 0, DrawOverlayView.BRUSH_HIGHLIGHTER);
        addChip(chips, "Neon", 0, DrawOverlayView.BRUSH_NEON);
        addChip(chips, "Ink", 0, DrawOverlayView.BRUSH_INK);
        addChip(chips, "Crayon", 0, DrawOverlayView.BRUSH_CRAYON);
        addChip(chips, "Line", 1, DrawOverlayView.SHAPE_LINE);
        addChip(chips, "Arrow", 1, DrawOverlayView.SHAPE_ARROW);
        addChip(chips, "Rect", 1, DrawOverlayView.SHAPE_RECT);
        addChip(chips, "Oval", 1, DrawOverlayView.SHAPE_OVAL);
        panel.addView(hs, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        styleChips();

        // row 2 — colour, width, eraser, undo, redo, clear
        final LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = ui.dp(10);

        colorDot = new View(act);
        colorDot.setBackground(ui.round(drawColor, 16f, 0xFFFFFFFF));
        colorDot.setOnClickListener(v -> com.callx.app.utils.RainbowStripColorPickerBottomSheet.show(
                act, "Draw color", String.format("#%06X", 0xFFFFFF & drawColor), false, hex -> {
                    if (hex == null) return;
                    try { setColor(Color.parseColor(hex)); } catch (Exception ignored) { }
                }));
        row.addView(colorDot, new LinearLayout.LayoutParams(ui.dp(32), ui.dp(32)));

        final TeardropWidthSlider slider = new TeardropWidthSlider(act);
        slider.setWidthDp(drawWidthDp);
        slider.setAccentColor(drawColor);
        slider.setOnWidthChangeListener(w -> { drawWidthDp = w; ensureDrawView().setActiveWidthDp(w); });
        final LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, ui.dp(40), 1f);
        sl.leftMargin = ui.dp(12);
        sl.rightMargin = ui.dp(8);
        row.addView(slider, sl);
        sliderRef = slider;

        eraserChip = toolText("Eraser");
        eraserChip.setOnClickListener(v -> {
            eraser = !eraser;
            ensureDrawView().setEraserMode(eraser);
            styleChips();
        });
        row.addView(eraserChip, toolLp());
        undoBtn = toolText("↶");
        undoBtn.setOnClickListener(v -> ensureDrawView().undoLastStroke());
        row.addView(undoBtn, toolLp());
        redoBtn = toolText("↷");
        redoBtn.setOnClickListener(v -> ensureDrawView().redoLastStroke());
        row.addView(redoBtn, toolLp());
        final TextView clear = toolText("Clear");
        clear.setOnClickListener(v -> ensureDrawView().clearStrokes());
        row.addView(clear, toolLp());
        panel.addView(row, rowLp);

        final TextView done = ui.pillButton(act, "Done", true);
        done.setOnClickListener(v -> onDone.run());
        final LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(44));
        dl.topMargin = ui.dp(10);
        panel.addView(done, dl);

        refreshHistory();
        return panel;
    }

    private TeardropWidthSlider sliderRef;

    private void setColor(int c) {
        drawColor = c;
        eraser = false;
        final DrawOverlayView dv = ensureDrawView();
        dv.setEraserMode(false);
        dv.setActiveColor(c);
        if (colorDot != null) colorDot.setBackground(ui.round(c, 16f, 0xFFFFFFFF));
        if (sliderRef != null) sliderRef.setAccentColor(c);
        styleChips();
    }

    private void addChip(LinearLayout parent, String label, int isShape, int type) {
        final TextView t = toolText(label);
        t.setOnClickListener(v -> {
            eraser = false;
            final DrawOverlayView dv = ensureDrawView();
            dv.setEraserMode(false);
            if (isShape == 1) {
                dv.setActiveShapeType(type);
            } else {
                dv.setActiveShapeType(DrawOverlayView.SHAPE_FREEHAND);
                dv.setActiveBrushType(type);
            }
            styleChips();
        });
        toolChips.add(t);
        toolChipKind.add(new int[]{isShape, type});
        parent.addView(t, toolLp());
    }

    private void styleChips() {
        final int shape = drawView != null ? drawView.getActiveShapeType() : DrawOverlayView.SHAPE_FREEHAND;
        final int brush = drawView != null ? drawView.getActiveBrushType() : DrawOverlayView.BRUSH_PEN;
        for (int i = 0; i < toolChips.size(); i++) {
            final int[] k = toolChipKind.get(i);
            final boolean on = !eraser && (k[0] == 1 ? shape == k[1]
                    : (shape == DrawOverlayView.SHAPE_FREEHAND && brush == k[1]));
            styleOn(toolChips.get(i), on);
        }
        if (eraserChip != null) styleOn(eraserChip, eraser);
    }

    private void styleOn(TextView t, boolean on) {
        t.setTextColor(0xFFFFFFFF);
        t.setBackground(ui.round(on ? BubbleUi.ACCENT : 0x33FFFFFF, 18f, 0));
    }

    private TextView toolText(String s) {
        final TextView t = ui.label(act, s, 13f, 0xFFFFFFFF, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        t.setMinHeight(ui.dp(36));
        t.setClickable(true);
        t.setFocusable(true);
        t.setBackground(ui.round(0x33FFFFFF, 18f, 0));
        return t;
    }

    private LinearLayout.LayoutParams toolLp() {
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(36));
        lp.rightMargin = ui.dp(6);
        return lp;
    }
}
