package com.callx.app.conversation.canvas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.Nullable;

import com.callx.app.utils.ChatThemeManager;

/**
 * DateSeparatorCanvasView — Canvas-rendered replacement for
 * item_date_separator.xml (FrameLayout > TextView chip with bg_date_chip
 * background). Last remaining View-inflated row in the message list
 * (TYPE_DATE_SEPARATOR) — every other bubble/system row already renders
 * through MessageBubbleCanvasView. Low-frequency (once per day change),
 * so this is a cleanup/consistency pass rather than a scroll-jank fix,
 * but it removes the last per-item inflate() + findViewById() pair from
 * onCreateViewHolder/onBindViewHolder and lets this row recycle as a
 * plain View like every other holder in the list.
 *
 * Visuals match bg_date_chip.xml exactly: solid #3A3A4A fill, 8dp corner
 * radius (v1331: WhatsApp-style, all chips), white medium-weight centered text, 12dp/3dp chip padding, 10dp/10dp
 * outer top/bottom padding — all baked in as constants below since the
 * chip's look never varies at runtime (only the label text changes).
 *
 * Long labels wrap onto multiple centered lines (chip max ~85% of the row
 * width) and the chip follows the light/dark theme, like WhatsApp.
 *
 * Feature 8: this row is also reused (via MessagePagingAdapter's
 * TYPE_DATE_SEPARATOR routing for every "system" row) to show a
 * small circular avatar to the left of the text — e.g. "🖼 Priya joined
 * the group". Purely additive: {@link #setAvatar(Bitmap)} is null for
 * every plain date/security-event chip, which draws exactly as before.
 */
public class DateSeparatorCanvasView extends View {

    private static final float OUTER_PAD_V_DP = 10f;
    /** v1330: event chips (join/leave/settings/admin — no side rules) sit closer so consecutive events read as one group. */
    private static final float OUTER_PAD_V_COMPACT_DP = 2f;   // v31: was 4dp
    /** v31: event chip next to a bubble; date/unread rows keep OUTER_PAD_V_DP. */
    private static final float OUTER_PAD_V_EVENT_DP = 6f;
    private static final float CHIP_PAD_H_DP = 10f;
    private static final float CHIP_PAD_V_DP = 2f;
    private static final float CHIP_RADIUS_DP = 8f;   // v1331: WhatsApp-style 8dp rounded-rect (was 10dp ~pill)
    private static final float TEXT_SP = 12.5f;
    // v31: system/security event chips use regular-weight 12sp text (light 11.5sp looked too thin).
    private static final float EVENT_TEXT_SP = 12f;
    // Dark theme: solid #3A3A4A + white text (unchanged). Light theme: soft
    // white pill + muted slate text, like WhatsApp's light system chips.
    private static final int CHIP_COLOR_DARK = 0xFF3A3A4A;
    private static final int TEXT_COLOR_DARK = Color.WHITE;
    // Light theme: the old near-white fill vanished on a white/light wallpaper. v1331: a slightly deeper
    // slate tint carries the chip on its own (no hairline border -> one draw call less per row).
    private static final int CHIP_COLOR_LIGHT = 0xFFD9E1E6;
    private static final int TEXT_COLOR_LIGHT = 0xFF37474F;
    // Long system lines wrap onto extra lines; the chip never grows wider than this share of the row.
    private static final float MAX_CHIP_WIDTH_FRACTION = 0.85f;
    private static final float AVATAR_DIAMETER_DP = 14f;
    private static final float AVATAR_GAP_DP = 4f;
    // Date rows ("Today"): fully-rounded pill with a hairline rule on each side.
    private static final float RULE_PAD_H_DP = 14f;
    private static final float RULE_PAD_V_DP = 5f;
    private static final float RULE_STROKE_DP = 1f;
    private static final float RULE_EDGE_INSET_DP = 12f;
    private static final float RULE_GAP_DP = 10f;
    private static final int RULE_ALPHA = 0x55;

    // ── Process-wide shared state ────────────────────────────────────────────
    // Every separator row looks identical apart from its label, so the Paints, px constants, font
    // metrics and measured/wrapped text are shared by ALL instances (UI-thread only). Opening a chat
    // therefore allocates nothing per row except the View itself, and a repeated label ("Today",
    // "Yesterday", "Nov 18") is measured/wrapped once for the whole process.
    private static final TextPaint TEXT = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private static final TextPaint EVENT_TEXT = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint CHIP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint RULE = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint AVATAR = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final RectF SCRATCH = new RectF();
    private static final Paint.FontMetrics FM = new Paint.FontMetrics();
    private static final Matrix SHADER_MATRIX = new Matrix();
    // v1332: one position-independent BitmapShader per avatar bitmap, shared by every row (scale/crop baked in, drawn via
    // translate) -> no per-row/per-attach shader allocation, no per-geometry re-matrix. Tiny LRU: 24dp-tier bitmaps only.
    private static final LruCache<Bitmap, BitmapShader> AVATAR_SHADERS = new LruCache<>(12);
    private static BitmapShader sAvatarShaderSet;   // shader currently set on AVATAR (skip the redundant native setShader)
    private static final LruCache<String, Float> LABEL_WIDTH = new LruCache<>(64);
    // v32: event chips use another paint, so they get their own width cache (no per-lookup key concat).
    private static final LruCache<String, Float> EVENT_LABEL_WIDTH = new LruCache<>(64);
    private static final LruCache<String, Wrapped> WRAPPED = new LruCache<>(24);
    private static float sMetricsKey = -1f;
    private static int sOuterPadV, sOuterPadVEvent, sOuterPadVCompact, sPadH, sPadV, sRadius, sAvatarD, sAvatarGap;
    private static int sRulePadH, sRulePadV, sRuleInset, sRuleGap;
    private static float sLineHeight, sAscent, sEventLineHeight, sEventAscent;
    private static boolean sThemeApplied = false, sThemeDark = true;

    private static final class Wrapped {
        final StaticLayout layout; final float widest; final float height;
        Wrapped(StaticLayout l, float w, float h) { layout = l; widest = w; height = h; }
    }

    /** Recomputes px constants/text metrics only when density or font scale actually changed. */
    private static void ensureStatics(Context c) {
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        float key = dm.density * 1000f + c.getResources().getConfiguration().fontScale;
        if (key == sMetricsKey) return;
        sMetricsKey = key;
        float d = dm.density;
        sOuterPadV = (int) (OUTER_PAD_V_DP * d);
        sOuterPadVEvent = (int) (OUTER_PAD_V_EVENT_DP * d);
        sOuterPadVCompact = (int) (OUTER_PAD_V_COMPACT_DP * d);
        sPadH = (int) (CHIP_PAD_H_DP * d);
        sPadV = (int) (CHIP_PAD_V_DP * d);
        sRadius = (int) (CHIP_RADIUS_DP * d);
        sAvatarD = Math.round(AVATAR_DIAMETER_DP * d);
        sAvatarGap = Math.round(AVATAR_GAP_DP * d);
        sRulePadH = Math.round(RULE_PAD_H_DP * d);
        sRulePadV = Math.round(RULE_PAD_V_DP * d);
        sRuleInset = Math.round(RULE_EDGE_INSET_DP * d);
        sRuleGap = Math.round(RULE_GAP_DP * d);
        CHIP.setStyle(Paint.Style.FILL);
        AVATAR.setStyle(Paint.Style.FILL);
        RULE.setStyle(Paint.Style.STROKE);
        RULE.setStrokeWidth(Math.max(1f, RULE_STROKE_DP * d));
        RULE.setStrokeCap(Paint.Cap.ROUND);
        // v1331: real medium weight instead of fake-bold (fake bold = extra stroke pass + heavier than WhatsApp).
        TEXT.setFakeBoldText(false);
        TEXT.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        TEXT.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TEXT_SP, dm));
        TEXT.getFontMetrics(FM);
        sAscent = FM.ascent;
        sLineHeight = (float) Math.ceil(FM.descent - FM.ascent);
        EVENT_TEXT.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        EVENT_TEXT.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, EVENT_TEXT_SP, dm));
        EVENT_TEXT.getFontMetrics(FM);
        sEventAscent = FM.ascent;
        sEventLineHeight = (float) Math.ceil(FM.descent - FM.ascent);
        AVATAR_SHADERS.evictAll();   // crop matrix depends on the avatar px size
        sAvatarShaderSet = null;
        AVATAR.setShader(null);
        LABEL_WIDTH.evictAll();   // widths depend on the text size
        EVENT_LABEL_WIDTH.evictAll();
        WRAPPED.evictAll();
    }

    /** Applies chip/text/rule colours to the shared paints (all rows agree on the theme). */
    private static void applyThemeStatics(Context c, boolean force) {
        boolean dark = ChatThemeManager.isDarkMode(c);
        if (!force && sThemeApplied && dark == sThemeDark) return;
        sThemeApplied = true;
        sThemeDark = dark;
        int text = dark ? TEXT_COLOR_DARK : TEXT_COLOR_LIGHT;
        CHIP.setColor(dark ? CHIP_COLOR_DARK : CHIP_COLOR_LIGHT);
        TEXT.setColor(text);
        EVENT_TEXT.setColor(text);
        RULE.setColor((text & 0x00FFFFFF) | (RULE_ALPHA << 24));
    }

    // ── Per-instance state (kept to the bare minimum) ────────────────────────
    private String label = "";
    private boolean showRules = false;
    // v1331: event chips sit compact next to other chips, but get full spacing next to real message bubbles.
    private boolean gapTop = false, gapBottom = false;
    @Nullable private Bitmap avatarBitmap;

    // Content (depends on label / avatar / rules / width) — rebuilt only when one of those changes.
    private boolean contentValid = false;
    private int contentWidth = -1;
    @Nullable private Wrapped wrapped;   // null → single-line fast path (no StaticLayout at all)
    private float textW, textH, chipH;
    private int wrapMaxW;

    // Geometry (depends on content) — computed once, then onDraw is just a handful of draw calls.
    private boolean geomValid = false;
    private float chipL, chipT, chipR, chipB, chipRadius;
    private float textX, textBaseline;           // single-line
    private float wrapX, wrapY;                  // wrapped layout origin
    private float ruleY, ruleLeftX1, ruleLeftX2, ruleRightX1, ruleRightX2;
    private boolean drawRuleLeft, drawRuleRight;
    private float avL, avT;

    public DateSeparatorCanvasView(Context context) { super(context); init(); }
    public DateSeparatorCanvasView(Context context, @Nullable AttributeSet attrs) { super(context, attrs); init(); }
    public DateSeparatorCanvasView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) { super(context, attrs, defStyleAttr); init(); }

    private void init() {
        ensureStatics(getContext());
        applyThemeStatics(getContext(), false);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setSaveEnabled(false);
    }

    private void invalidateContent() {
        contentValid = false;
        geomValid = false;
    }

    /**
     * Content changed (label / avatar / rules). Rebuilds content for the current width (all text
     * widths are LRU-cached) and, when the chip height is unchanged — the normal case, e.g.
     * "Today" -> "5 Mar" — only invalidates: no requestLayout, so the next measure pass is served
     * from View's measure cache. onDraw() re-runs ensureContent() itself, so this is always safe.
     */
    private void onContentChanged() {
        invalidateContent();
        final int w = getMeasuredWidth();
        final int h = getMeasuredHeight();
        if (w > 0 && h > 0) {
            ensureContent(w);
            if (outerPadTop() + outerPadBottom() + Math.round(chipH) == h) {
                invalidate();
                return;
            }
        }
        requestLayout();
        invalidate();
    }

    /** @param text e.g. "Today", "Yesterday", or "MMM d". No-op (no relayout, no redraw) when unchanged. */
    public void setLabel(@Nullable String text) {
        String next = text != null ? text : "";
        if (next.equals(label)) return;
        label = next;
        onContentChanged();
    }

    /** Join/leave member avatar drawn left of the label; null hides it. No-op when unchanged. */
    public void setAvatar(@Nullable Bitmap bitmap) {
        Bitmap next = (bitmap != null && !bitmap.isRecycled()) ? bitmap : null;
        if (next == avatarBitmap) return;
        avatarBitmap = next;
        if (next != null) shaderFor(next);   // v1333: warm at bind, not in onDraw
        onContentChanged();
    }

    /**
     * v1332: one-shot bind for event chips (security / system rows): label + avatar + gaps in a single content
     * invalidation instead of 3-4 setter round-trips per bind. Zero-allocation; no-op when nothing changed.
     */
    public void bindEvent(@Nullable String text, @Nullable Bitmap bitmap, boolean top, boolean bottom) {
        final String nextLabel = text != null ? text : "";
        final Bitmap nextAvatar = (bitmap != null && !bitmap.isRecycled()) ? bitmap : null;
        if (!showRules && nextAvatar == avatarBitmap && top == gapTop && bottom == gapBottom
                && nextLabel.equals(label)) return;
        showRules = false;
        label = nextLabel;
        avatarBitmap = nextAvatar;
        if (nextAvatar != null) shaderFor(nextAvatar);   // v1333: warm at bind, not in onDraw
        gapTop = top;
        gapBottom = bottom;
        onContentChanged();
    }

    /** Event chips only: true = full outer spacing on that side (neighbour is a bubble). No-op when unchanged. */
    public void setGaps(boolean top, boolean bottom) {
        if (top == gapTop && bottom == gapBottom) return;
        gapTop = top;
        gapBottom = bottom;
        onContentChanged();
    }

    /** Date rows only: pill + side rules. Must be set on every bind (rows are recycled); no-op when unchanged. */
    public void setShowRules(boolean show) {
        if (show == showRules) return;
        showRules = show;
        onContentChanged();
    }

    @Override
    protected void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        ensureStatics(getContext());
        applyThemeStatics(getContext(), true);
        invalidateContent();
        requestLayout();
        invalidate();
    }

    private TextPaint textPaint() { return showRules ? TEXT : EVENT_TEXT; }
    private int outerPadTop() { return showRules ? sOuterPadV : gapTop ? sOuterPadVEvent : sOuterPadVCompact; }
    private int outerPadBottom() { return showRules ? sOuterPadV : gapBottom ? sOuterPadVEvent : sOuterPadVCompact; }
    private int padH() { return showRules ? sRulePadH : sPadH; }
    private int padV() { return showRules ? sRulePadV : sPadV; }

    /** Builds text metrics for {@code viewWidth}. Single-line labels never touch StaticLayout. */
    private void ensureContent(int viewWidth) {
        if (contentValid && contentWidth == viewWidth) return;
        contentValid = true;
        contentWidth = viewWidth;
        geomValid = false;
        wrapped = null;
        float avatarSpace = avatarBitmap != null ? sAvatarD + sAvatarGap : 0f;
        wrapMaxW = Math.max(Math.round(viewWidth * MAX_CHIP_WIDTH_FRACTION - padH() * 2f - avatarSpace), 1);
        if (label.isEmpty()) {
            textW = 0f; textH = 0f;
        } else {
            final TextPaint paint = textPaint();
            final LruCache<String, Float> widths = showRules ? LABEL_WIDTH : EVENT_LABEL_WIDTH;
            Float cachedW = widths.get(label);
            float w;
            if (cachedW != null) w = cachedW;
            else { w = paint.measureText(label); widths.put(label, w); }
            if (w <= wrapMaxW && label.indexOf('\n') < 0) {
                textW = w;
                textH = showRules ? sLineHeight : sEventLineHeight;
            } else {
                // Rare path (long labels only). The flag keeps date and event layouts apart.
                final String key = label + '\u0001' + showRules + wrapMaxW;
                Wrapped wr = WRAPPED.get(key);
                if (wr == null) {
                    StaticLayout l = StaticLayout.Builder.obtain(label, 0, label.length(), paint, wrapMaxW)
                            .setAlignment(Layout.Alignment.ALIGN_CENTER)
                            .setIncludePad(false)
                            .build();
                    float widest = 0f;
                    for (int i = 0; i < l.getLineCount(); i++) widest = Math.max(widest, l.getLineWidth(i));
                    wr = new Wrapped(l, widest, l.getHeight());
                    WRAPPED.put(key, wr);
                }
                wrapped = wr;
                textW = wr.widest;
                textH = wr.height;
            }
        }
        float textBlock = (float) Math.ceil(textH) + padV() * 2f;
        float avatarBlock = avatarBitmap != null ? sAvatarD + padV() * 2f : 0f;
        chipH = Math.max(textBlock, avatarBlock);
    }

    /** Pre-computes every coordinate onDraw needs. Runs once per content/size change. */
    private void ensureGeometry(int viewWidth) {
        if (geomValid) return;
        geomValid = true;
        boolean hasAvatar = avatarBitmap != null;
        float avatarSpace = hasAvatar ? sAvatarD + sAvatarGap : 0f;
        float chipW = textW + padH() * 2f + avatarSpace;
        chipL = (viewWidth - chipW) / 2f;
        chipT = outerPadTop();
        chipR = chipL + chipW;
        chipB = chipT + chipH;
        chipRadius = sRadius;
        if (hasAvatar) {
            avL = chipL + padH();
            avT = chipT + (chipH - sAvatarD) / 2f;
        }
        float textAreaLeft = chipL + padH() + avatarSpace;
        if (wrapped == null) {
            textX = textAreaLeft;
            // Single line is vertically centred in the chip: baseline = top + (chipH - lineH)/2 - ascent.
            textBaseline = chipT + (chipH - textH) / 2f - (showRules ? sAscent : sEventAscent);
        } else {
            wrapX = textAreaLeft + (textW - wrapMaxW) / 2f;
            wrapY = chipT + (chipH - textH) / 2f;
        }
        if (showRules) {
            ruleY = (chipT + chipB) / 2f;
            // Each side rule keeps only the half nearest the pill: the outer half
            // (left rule: midpoint -> left edge, right rule: midpoint -> right edge) is removed.
            float leftFull1 = sRuleInset;
            float leftFull2 = chipL - sRuleGap;
            float rightFull1 = chipR + sRuleGap;
            float rightFull2 = viewWidth - sRuleInset;
            ruleLeftX1 = (leftFull1 + leftFull2) / 2f;
            ruleLeftX2 = leftFull2;
            ruleRightX1 = rightFull1;
            ruleRightX2 = (rightFull1 + rightFull2) / 2f;
            drawRuleLeft = ruleLeftX2 > ruleLeftX1;
            drawRuleRight = ruleRightX2 > ruleRightX1;
        } else {
            drawRuleLeft = drawRuleRight = false;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = View.MeasureSpec.getSize(widthMeasureSpec);
        ensureContent(width);
        int height = outerPadTop() + outerPadBottom() + Math.round(chipH);
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (label.isEmpty()) return;
        final int w = getWidth();
        ensureContent(w);
        ensureGeometry(w);

        if (drawRuleLeft) canvas.drawLine(ruleLeftX1, ruleY, ruleLeftX2, ruleY, RULE);
        if (drawRuleRight) canvas.drawLine(ruleRightX1, ruleY, ruleRightX2, ruleY, RULE);

        SCRATCH.set(chipL, chipT, chipR, chipB);
        canvas.drawRoundRect(SCRATCH, chipRadius, chipRadius, CHIP);

        if (avatarBitmap != null) drawAvatar(canvas);

        if (wrapped == null) {
            canvas.drawText(label, textX, textBaseline, textPaint());
        } else {
            int save = canvas.save();
            canvas.translate(wrapX, wrapY);
            wrapped.layout.draw(canvas);
            canvas.restoreToCount(save);
        }
    }

    /** v1333: shared per-bitmap shader (scale/crop only). Called at bind time so the first onDraw never allocates. */
    private static BitmapShader shaderFor(Bitmap bmp) {
        BitmapShader sh = AVATAR_SHADERS.get(bmp);
        if (sh == null) {
            sh = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            final float scale = Math.max(sAvatarD / (float) bmp.getWidth(), sAvatarD / (float) bmp.getHeight());
            SHADER_MATRIX.setScale(scale, scale);
            SHADER_MATRIX.postTranslate(-(bmp.getWidth() * scale - sAvatarD) / 2f,
                                        -(bmp.getHeight() * scale - sAvatarD) / 2f);
            sh.setLocalMatrix(SHADER_MATRIX);
            AVATAR_SHADERS.put(bmp, sh);
        }
        return sh;
    }

    /**
     * Center-cropped circular blit. v1332: the shader is shared per bitmap (see AVATAR_SHADERS) and carries only the
     * scale/crop, so the row's position is applied with a translate pair — nothing is allocated or re-matrixed per draw.
     */
    private void drawAvatar(Canvas canvas) {
        final Bitmap bmp = avatarBitmap;
        if (bmp == null || bmp.isRecycled()) return;
        final BitmapShader sh = shaderFor(bmp);   // already warmed at bind time -> plain cache hit, no allocation in onDraw
        if (sAvatarShaderSet != sh) { AVATAR.setShader(sh); sAvatarShaderSet = sh; }
        SCRATCH.set(0f, 0f, sAvatarD, sAvatarD);
        canvas.translate(avL, avT);
        canvas.drawOval(SCRATCH, AVATAR);
        canvas.translate(-avL, -avT);
    }
}
