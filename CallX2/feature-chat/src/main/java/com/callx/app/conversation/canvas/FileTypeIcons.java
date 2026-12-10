package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

import androidx.annotation.Nullable;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * v1283: per-extension file icons for the document bubble.
 *
 * - {@link #kindOf} resolves the extension ONCE, at bind time (never in draw).
 * - Each kind's coloured icon is baked ONCE per density into an ARGB bitmap; drawing a file row's icon is then a single
 *   drawBitmap. The download / open / stop action glyphs are baked as ALPHA_8 masks, so they are tinted by the Paint colour
 *   (text colour of the bubble) with one drawBitmap each, no Path work per record.
 * - Baking happens off the main thread ({@link #prewarmAsync}) with PRIVATE paints (nothing shared, nothing to lock). A draw
 *   that beats the bake builds just its own kind on main; an OOM returns null and the caller draws a flat fallback.
 */
final class FileTypeIcons {
    private FileTypeIcons() {}

    static final int K_OTHER = 0, K_PDF = 1, K_ZIP = 2, K_APK = 3, K_DOC = 4, K_XLS = 5, K_PPT = 6,
            K_CODE = 7, K_IMAGE = 8, K_VIDEO = 9, K_AUDIO = 10, K_TXT = 11, KINDS = 12;

    static final int M_DOWNLOAD = 0, M_OPEN = 1, M_STOP = 2, M_TRACK = 3, MASKS = 4;   // v1296: STOP = bare X, TRACK = the ring (dimmed under the live progress arc)

    private static final int[] COLORS = {
            0xFF607D8B, 0xFFE53935, 0xFF3B82F6, 0xFF66BB6A, 0xFF6B7BA8, 0xFF2E9F5B,
            0xFFF4802A, 0xFF5C6F8F, 0xFF2BC4D9, 0xFF8E44E0, 0xFFFB8C00, 0xFF78909C };
    private static final String[] LABELS = {
            "File", "PDF", "ZIP", "APK", "Document", "Sheet", "Slides", "Code", "Image", "Video", "Audio", "Text" };

    private static final AtomicReferenceArray<Bitmap> ICONS = new AtomicReferenceArray<>(KINDS);
    private static final AtomicReferenceArray<Bitmap> MASK_BMPS = new AtomicReferenceArray<>(MASKS);
    private static volatile float sIconDensity;
    private static volatile int sMaskSize;
    private static volatile float sQueuedDensity;
    // v1294: only the kinds that show up in nearly every chat are baked at start-up; the rest are baked per kind, off-main,
    // the first time a name of that kind is warmed/bound (ensureKindAsync) instead of 12 bitmaps (~700 KB) up front.
    private static final int[] COMMON_KINDS = { K_OTHER, K_PDF, K_ZIP, K_DOC, K_XLS, K_PPT };
    private static final AtomicInteger sQueuedKinds = new AtomicInteger();   // v1346: was a plain int |= from main + bg threads
    private static volatile float sQueuedKindsD;

    /** Off-main bake of ONE kind (no-op when baked / queued). Called from bindFile() and the IO-thread name warm-up. */
    static void ensureKindAsync(final int kind, final float d) {
        if (sIconDensity == d && ICONS.get(kind) != null) return;
        if (sQueuedKindsD != d) { sQueuedKinds.set(0); sQueuedKindsD = d; }
        final int bit = 1 << kind;
        for (;;) {   // v1346: atomic test-and-set
            final int cur = sQueuedKinds.get();
            if ((cur & bit) != 0) return;
            if (sQueuedKinds.compareAndSet(cur, cur | bit)) break;
        }
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                if (sIconDensity != d) { for (int i = 0; i < KINDS; i++) ICONS.set(i, null); sIconDensity = d; }
                if (ICONS.get(kind) == null) {
                    final Bitmap b = toHw(bakeIcon(kind, d));   // v1297
                    // v1346: density changed while baking -> this bitmap is the wrong size, drop it
                    if (sIconDensity == d) ICONS.compareAndSet(kind, null, b);
                }
            } catch (Throwable ignored) {
                int cur; do { cur = sQueuedKinds.get(); } while (!sQueuedKinds.compareAndSet(cur, cur & ~bit));
            }
        });
    }

    static int color(int kind) { return COLORS[kind]; }
    static String label(int kind) { return LABELS[kind]; }
    static int iconW(float d) { return Math.round(MessageBubbleCanvasView.FILE_ICON_COL_DP * d); }   // tile, 38 x 44 dp
    static int iconH(float d) { return Math.round(MessageBubbleCanvasView.AUDIO_MUSIC_ROW_HEIGHT_DP * d); }   // = song tile height

    // ── extension -> kind (bind time only) ──────────────────────────────────────────────────────────────────────────
    private static final android.util.LruCache<String, Integer> NAME_KIND = new android.util.LruCache<>(256);

    /** v1294: name -> kind is memoised (the extension split + toLowerCase allocated on every non-skipped bind). */
    static int kindOf(@Nullable String name, @Nullable String mime) {
        if (mime != null || name == null) return resolveKind(name, mime);
        final Integer hit = NAME_KIND.get(name);
        if (hit != null) return hit;
        final int k = resolveKind(name, null);
        NAME_KIND.put(name, k);
        return k;
    }

    private static int resolveKind(@Nullable String name, @Nullable String mime) {
        if (name != null) {
            final int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot < name.length() - 1) {
                final String e = name.substring(dot + 1).toLowerCase(Locale.ROOT);
                switch (e) {
                    case "pdf": return K_PDF;
                    case "zip": case "rar": case "7z": case "tar": case "gz": case "tgz": case "bz2": case "xz": return K_ZIP;
                    case "apk": case "xapk": case "apks": case "aab": return K_APK;
                    case "doc": case "docx": case "odt": case "rtf": case "dot": case "dotx": return K_DOC;
                    case "xls": case "xlsx": case "csv": case "ods": case "xlsm": return K_XLS;
                    case "ppt": case "pptx": case "odp": case "key": case "pps": case "ppsx": return K_PPT;
                    case "kt": case "java": case "js": case "ts": case "py": case "c": case "cpp": case "h": case "cs":
                    case "go": case "rs": case "php": case "html": case "htm": case "css": case "xml": case "json":
                    case "yml": case "yaml": case "sh": case "sql": case "swift": case "dart": case "gradle": case "rb":
                        return K_CODE;
                    case "jpg": case "jpeg": case "png": case "gif": case "webp": case "bmp": case "heic": case "svg": case "sticker": return K_IMAGE;
                    case "mp4": case "mkv": case "avi": case "mov": case "webm": case "3gp": case "flv": return K_VIDEO;
                    case "mp3": case "m4a": case "wav": case "ogg": case "aac": case "flac": case "opus": case "amr": return K_AUDIO;
                    case "txt": case "md": case "log": return K_TXT;
                    default: break;
                }
            }
        }
        if (mime != null) {
            if (mime.equals("application/pdf")) return K_PDF;
            if (mime.startsWith("audio/")) return K_AUDIO;
            if (mime.startsWith("video/")) return K_VIDEO;
            if (mime.startsWith("image/")) return K_IMAGE;
            if (mime.contains("zip") || mime.contains("rar") || mime.contains("7z") || mime.contains("tar")) return K_ZIP;
            if (mime.contains("wordprocessing") || mime.contains("msword")) return K_DOC;
            if (mime.contains("spreadsheet") || mime.contains("excel")) return K_XLS;
            if (mime.contains("presentation") || mime.contains("powerpoint")) return K_PPT;
            if (mime.startsWith("text/")) return K_TXT;
        }
        return K_OTHER;
    }

    // ── cache access (draw path) ────────────────────────────────────────────────────────────────────────────────────
    @Nullable
    static Bitmap icon(int kind, float d) {
        if (sIconDensity != d) { for (int i = 0; i < KINDS; i++) ICONS.set(i, null); sIconDensity = d; }
        final Bitmap cur = ICONS.get(kind);
        if (cur != null) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_ICON_HIT); return cur; }
        final long t0 = com.callx.app.debug.BubblePerfStats.t();
        try {
            final Bitmap b = bakeIcon(kind, d);
            if (!ICONS.compareAndSet(kind, null, b)) return ICONS.get(kind);
            com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_FILE_ICON_BUILD, t0);
            return b;
        } catch (Throwable oom) {
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_ICON_FALLBACK);
            return null;
        }
    }

    private static final AtomicReferenceArray<Bitmap> SOFT_ICONS = new AtomicReferenceArray<>(KINDS);
    private static volatile float sSoftDensity;

    /** v1346: software copy of an icon, only built when a HARDWARE icon meets a software canvas (was: glyph-less flat tile). */
    @Nullable
    static Bitmap softIcon(int kind, float d) {
        if (sSoftDensity != d) { for (int i = 0; i < KINDS; i++) SOFT_ICONS.set(i, null); sSoftDensity = d; }
        final Bitmap cur = SOFT_ICONS.get(kind);
        if (cur != null) return cur;
        try {
            final Bitmap b = bakeIcon(kind, d);
            return SOFT_ICONS.compareAndSet(kind, null, b) ? b : SOFT_ICONS.get(kind);
        } catch (Throwable oom) { return null; }
    }

    @Nullable
    static Bitmap mask(int which, int size) {
        if (sMaskSize != size) { for (int i = 0; i < MASKS; i++) MASK_BMPS.set(i, null); sMaskSize = size; }
        final Bitmap cur = MASK_BMPS.get(which);
        if (cur != null) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_MASK_HIT); return cur; }
        try {
            final Bitmap b = bakeMask(which, size);
            if (!MASK_BMPS.compareAndSet(which, null, b)) return MASK_BMPS.get(which);
            return b;
        } catch (Throwable oom) { return null; }
    }

    /** Off-main bake of the common icons + every action mask for this density. Idempotent per density. */
    static void prewarmAsync(final float d, final int maskSize) {
        if (sQueuedDensity == d) return;
        sQueuedDensity = d;
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                final long t0 = com.callx.app.debug.BubblePerfStats.t();
                if (sIconDensity != d) { for (int i = 0; i < KINDS; i++) ICONS.set(i, null); sIconDensity = d; }
                for (int k : COMMON_KINDS) if (ICONS.get(k) == null) {   // v1294: common kinds only, the rest lazily
                    final Bitmap b = toHw(bakeIcon(k, d));   // v1297: GPU-resident (API 29+); older: software + v1287 prepareToDraw below
                    if (!isHw(b)) b.prepareToDraw();   // v1287: GPU upload ahead of the first draw
                    if (sIconDensity == d) ICONS.compareAndSet(k, null, b);   // v1346: stale density -> drop
                }
                if (sMaskSize != maskSize) { for (int i = 0; i < MASKS; i++) MASK_BMPS.set(i, null); sMaskSize = maskSize; }
                for (int m = 0; m < MASKS; m++) if (MASK_BMPS.get(m) == null) {
                    final Bitmap b = bakeMask(m, maskSize);
                    b.prepareToDraw();
                    MASK_BMPS.compareAndSet(m, null, b);
                }
                com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_FILE_ICON_BAKE_BG, t0);
            } catch (Throwable ignored) { sQueuedDensity = 0f; }
        });
    }

    // ── baking (private paints; safe on any thread) ─────────────────────────────────────────────────────────────────
    private static Bitmap bakeIcon(int kind, float d) {
        final int w = iconW(d), h = iconH(d);
        final Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final Canvas c = new Canvas(b);
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(COLORS[kind]);
        c.drawRoundRect(new RectF(0, 0, w, h), 9f * d, 9f * d, p);
        // soft top sheen so the tile is not flat
        p.setColor(0x1FFFFFFF);
        c.save(); c.clipRect(0, 0, w, h * 0.42f);
        c.drawRoundRect(new RectF(0, 0, w, h), 9f * d, 9f * d, p);
        c.restore();
        p.setColor(0xFFFFFFFF);

        final float cx = w / 2f;
        final boolean labelled = kind == K_PDF || kind == K_ZIP || kind == K_APK || kind == K_XLS || kind == K_PPT || kind == K_TXT;
        final float cy = labelled ? h * 0.38f : h * 0.50f;
        final float g = w * 0.42f;
        p.setColor(0xFFFFFFFF);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.2f * d);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        final Path path = new Path();
        switch (kind) {
            case K_PDF:
                path.moveTo(cx - g * 0.55f, cy + g * 0.55f); path.lineTo(cx, cy - g * 0.6f); path.lineTo(cx + g * 0.55f, cy + g * 0.55f);
                path.moveTo(cx - g * 0.28f, cy + g * 0.12f); path.quadTo(cx, cy + g * 0.45f, cx + g * 0.45f, cy + g * 0.1f);
                c.drawPath(path, p);
                break;
            case K_ZIP:
                p.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 5; i++) {
                    final float ty = cy - g * 0.6f + i * g * 0.3f;
                    final float tx = (i % 2 == 0) ? cx - g * 0.22f : cx + g * 0.02f;
                    c.drawRect(tx, ty, tx + g * 0.2f, ty + g * 0.2f, p);
                }
                p.setStyle(Paint.Style.STROKE);
                c.drawCircle(cx, cy + g * 0.78f, g * 0.2f, p);
                break;
            case K_APK:
                p.setStyle(Paint.Style.FILL);
                c.drawArc(new RectF(cx - g * 0.6f, cy - g * 0.35f, cx + g * 0.6f, cy + g * 0.85f), 180f, 180f, true, p);
                p.setColor(COLORS[kind]);
                c.drawCircle(cx - g * 0.25f, cy + g * 0.12f, g * 0.07f, p);
                c.drawCircle(cx + g * 0.25f, cy + g * 0.12f, g * 0.07f, p);
                p.setColor(0xFFFFFFFF); p.setStyle(Paint.Style.STROKE);
                c.drawLine(cx - g * 0.35f, cy - g * 0.05f, cx - g * 0.52f, cy - g * 0.4f, p);
                c.drawLine(cx + g * 0.35f, cy - g * 0.05f, cx + g * 0.52f, cy - g * 0.4f, p);
                break;
            case K_DOC:
                c.drawLine(cx - g * 0.6f, cy - g * 0.45f, cx + g * 0.6f, cy - g * 0.45f, p);
                c.drawLine(cx - g * 0.6f, cy, cx + g * 0.6f, cy, p);
                c.drawLine(cx - g * 0.6f, cy + g * 0.45f, cx + g * 0.15f, cy + g * 0.45f, p);
                break;
            case K_XLS:
                c.drawRoundRect(new RectF(cx - g * 0.6f, cy - g * 0.55f, cx + g * 0.6f, cy + g * 0.55f), 2f * d, 2f * d, p);
                c.drawLine(cx - g * 0.6f, cy, cx + g * 0.6f, cy, p);
                c.drawLine(cx, cy - g * 0.55f, cx, cy + g * 0.55f, p);
                break;
            case K_PPT:
                c.drawCircle(cx, cy, g * 0.58f, p);
                p.setStyle(Paint.Style.FILL);
                c.drawArc(new RectF(cx - g * 0.58f, cy - g * 0.58f, cx + g * 0.58f, cy + g * 0.58f), -90f, 100f, true, p);
                break;
            case K_CODE:
                path.moveTo(cx - g * 0.25f, cy - g * 0.5f); path.lineTo(cx - g * 0.7f, cy); path.lineTo(cx - g * 0.25f, cy + g * 0.5f);
                path.moveTo(cx + g * 0.25f, cy - g * 0.5f); path.lineTo(cx + g * 0.7f, cy); path.lineTo(cx + g * 0.25f, cy + g * 0.5f);
                path.moveTo(cx + g * 0.08f, cy - g * 0.55f); path.lineTo(cx - g * 0.08f, cy + g * 0.55f);
                c.drawPath(path, p);
                break;
            case K_IMAGE:
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx + g * 0.35f, cy - g * 0.35f, g * 0.17f, p);
                path.moveTo(cx - g * 0.7f, cy + g * 0.6f); path.lineTo(cx - g * 0.15f, cy - g * 0.1f);
                path.lineTo(cx + g * 0.15f, cy + g * 0.3f); path.lineTo(cx + g * 0.3f, cy + g * 0.1f);
                path.lineTo(cx + g * 0.7f, cy + g * 0.6f); path.close();
                c.drawPath(path, p);
                break;
            case K_VIDEO:
                p.setStyle(Paint.Style.FILL);
                path.moveTo(cx - g * 0.32f, cy - g * 0.55f); path.lineTo(cx + g * 0.62f, cy); path.lineTo(cx - g * 0.32f, cy + g * 0.55f); path.close();
                c.drawPath(path, p);
                break;
            case K_AUDIO:
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx - g * 0.28f, cy + g * 0.45f, g * 0.24f, p);
                p.setStyle(Paint.Style.STROKE);
                c.drawLine(cx - g * 0.05f, cy + g * 0.45f, cx - g * 0.05f, cy - g * 0.6f, p);
                c.drawLine(cx - g * 0.05f, cy - g * 0.6f, cx + g * 0.5f, cy - g * 0.3f, p);
                break;
            case K_TXT:
                c.drawLine(cx - g * 0.55f, cy - g * 0.4f, cx + g * 0.55f, cy - g * 0.4f, p);
                c.drawLine(cx - g * 0.55f, cy, cx + g * 0.55f, cy, p);
                c.drawLine(cx - g * 0.55f, cy + g * 0.4f, cx + g * 0.2f, cy + g * 0.4f, p);
                break;
            default:   // folded page outline
                path.moveTo(cx - g * 0.45f, cy - g * 0.6f); path.lineTo(cx + g * 0.1f, cy - g * 0.6f);
                path.lineTo(cx + g * 0.45f, cy - g * 0.25f); path.lineTo(cx + g * 0.45f, cy + g * 0.6f);
                path.lineTo(cx - g * 0.45f, cy + g * 0.6f); path.close();
                path.moveTo(cx + g * 0.1f, cy - g * 0.6f); path.lineTo(cx + g * 0.1f, cy - g * 0.25f); path.lineTo(cx + g * 0.45f, cy - g * 0.25f);
                c.drawPath(path, p);
                break;
        }
        if (labelled) {
            final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
            tp.setColor(0xFFFFFFFF);
            tp.setTypeface(Typeface.DEFAULT_BOLD);
            tp.setTextAlign(Paint.Align.CENTER);
            tp.setTextSize(w * 0.21f);
            final String l = kind == K_PDF ? "PDF" : kind == K_ZIP ? "ZIP" : kind == K_APK ? "APK"
                    : kind == K_XLS ? "XLS" : kind == K_PPT ? "PPT" : "TXT";
            c.drawText(l, cx, h * 0.88f, tp);
        }
        return b;
    }

    /** v1294: Open = a baked "Open" text pill (outline + label in ONE ALPHA_8 bitmap), not a play-like chevron ring.
     *  Drawn exactly like the other masks: one drawBitmap tinted by the bubble text colour, zero measureText per draw. */
    private static Bitmap bakeOpenPill(int size) {
        final int w = Math.round(size * PILL_W), h = Math.round(size * PILL_H);
        final Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8);
        final Canvas c = new Canvas(b);
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFFFFFFF);
        final float sw = Math.max(1.5f, size * 0.055f);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(sw);
        final float rr = h / 2f - sw / 2f;
        c.drawRoundRect(new RectF(sw / 2f, sw / 2f, w - sw / 2f, h - sw / 2f), rr, rr, p);
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        p.setTextAlign(Paint.Align.CENTER);
        float ts = h * 0.46f;
        p.setTextSize(ts);
        final float maxW = w - h * 0.5f;   // keep clear of the rounded ends (localised / wide fonts shrink to fit)
        final float tw = p.measureText(OPEN_LABEL);
        if (tw > maxW) { ts *= maxW / tw; p.setTextSize(ts); }
        final Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(OPEN_LABEL, w / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, p);
        return b;
    }

    private static final String OPEN_LABEL = "Open";

    /**
     * v1297: off-main only. Moves a baked ARGB icon to a GPU-resident HARDWARE bitmap (API 29+, where every bubble is recorded
     * into a RenderNode): no Java-heap copy, no texture upload at first draw. Any failure keeps the software bitmap.
     * A HARDWARE bitmap cannot be drawn on a software canvas, so the renderer checks {@link #usableOn}.
     */
    private static Bitmap toHw(Bitmap b) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return b;
        try {
            final Bitmap h = b.copy(Bitmap.Config.HARDWARE, false);
            if (h != null) { b.recycle(); return h; }
        } catch (Throwable ignored) { }
        return b;
    }

    private static boolean isHw(Bitmap b) {   // Config.HARDWARE only exists from API 26: never touch it below that
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && b.getConfig() == Bitmap.Config.HARDWARE;
    }

    /** False only for a HARDWARE icon meeting a software canvas (Picture / bitmap-backed fallbacks) -> caller draws the flat tile. */
    static boolean usableOn(Bitmap b, Canvas c) {
        return !isHw(b) || c.isHardwareAccelerated();
    }
    /** v1296: Open pill proportions vs the action mask size (one place; the tap rect is read from the baked bitmap). */
    static final float PILL_W = 1.28f, PILL_H = 0.72f;
    /** v1296: ring stroke of the action masks; the live progress arc is drawn at the same radius/stroke. */
    static float ringStroke(int size) { return Math.max(1.5f, size * 0.055f); }

    private static Bitmap bakeMask(int which, int size) {
        if (which == M_OPEN) return bakeOpenPill(size);
        final Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8);
        final Canvas c = new Canvas(b);
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFFFFFFF);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        final float r = size / 2f;
        final float sw = ringStroke(size);
        p.setStrokeWidth(sw);
        if (which != M_STOP) c.drawCircle(r, r, r - sw, p);   // ring (Stop = bare X over the TRACK ring)
        if (which == M_TRACK) return b;
        p.setStrokeWidth(Math.max(2f, size * 0.07f));
        final float a = r * 0.42f;
        final Path path = new Path();
        if (which == M_STOP) {   // M_OPEN is the text pill (bakeOpenPill), returned above
            path.moveTo(r - a * 0.7f, r - a * 0.7f); path.lineTo(r + a * 0.7f, r + a * 0.7f);
            path.moveTo(r + a * 0.7f, r - a * 0.7f); path.lineTo(r - a * 0.7f, r + a * 0.7f);
        } else {
            path.moveTo(r, r - a); path.lineTo(r, r + a * 0.55f);
            path.moveTo(r - a * 0.7f, r + a * 0.2f); path.lineTo(r, r + a * 0.9f); path.lineTo(r + a * 0.7f, r + a * 0.2f);
        }
        c.drawPath(path, p);
        return b;
    }
}
