package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;

/**
 * Draws the audio row — play/pause circle button, waveform track
 * (idle-colored bars, with the played fraction re-drawn in the played
 * color, clipped to audioProgress), elapsed-time label, and finally the
 * normal text-bubble footer (time/tick) below the whole row, since an
 * audio bubble is never captioned.
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file
 * split, no behavior change) — bind/measure/touch logic for the audio
 * bubble stays on the host view; this class only owns the draw() call.
 *
 * PERF (shared grayscale-mask cache): the waveform bar SHAPE is baked
 * once into a colorless ALPHA_8 coverage mask and shared across every
 * holder that needs the same (seed, width, height) — see
 * MessageBubbleCanvasView#getOrBuildAudioWaveformMask() /
 * #sAudioWaveformMaskCache for the actual cache. The idle-color and
 * played-color draws below both reuse that SAME mask bitmap — no
 * separate idle/played bitmaps at all anymore — tinted differently each
 * time via a PorterDuffColorFilter(color, SRC_IN) on the drawing Paint,
 * the same recoloring technique Android uses for tinted icons. That
 * halves the bitmaps per cache entry (one instead of two) AND drops each
 * remaining bitmap from ARGB_8888 (4 bytes/pixel) to ALPHA_8 (1 byte/
 * pixel) — an ~8x memory drop per entry versus keeping two full-color
 * bitmaps. The two tinting Paints below are reused across draws; their
 * colorFilter is only rebuilt when the actual color changes (a rebind or
 * a theme change), never on every scroll/playback-tick frame.
 */
final class AudioRenderer {

    private final MessageBubbleCanvasView host;

    // ── Mask-tinting paints, reused across every draw() call. Rebuilding
    // a PorterDuffColorFilter is cheap but still an allocation — these
    // fields let it happen only when the color actually changed since the
    // last draw, not on every fling frame or 250ms playback tick. ──
    private final Paint idleMaskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playedMaskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean maskPaintsInited = false;
    // v979: last mask this renderer drew (see drawRow)
    private Bitmap memoMask;
    private final android.graphics.Rect playedSrc = new android.graphics.Rect();
    private final android.graphics.RectF playedDst = new android.graphics.RectF();
    private String memoSeed;
    private int memoW, memoH;
    private int lastIdleColor;
    private int lastPlayedColor;
    private android.graphics.Bitmap memoMic;                 // v1268: last mic disc this renderer drew
    private int memoMicSize, memoMicBg, memoMicIc;

    AudioRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    // v1268 PERF: process-wide PorterDuffColorFilter(SRC_IN) cache keyed by colour. A ColorFilter is immutable, so one instance can be
    // shared by every holder's idle/played paint. Before: every holder renderer allocated 2 filters on its first draw (holders x 2
    // allocations during chat open / theme change); now one per distinct colour (a handful) for the whole process. Bounded - cleared
    // if custom bubble colours ever make it grow past 32.
    private static final android.util.SparseArray<PorterDuffColorFilter> sTintFilters = new android.util.SparseArray<>();

    private static PorterDuffColorFilter tintFilter(int color) {
        synchronized (sTintFilters) {
            PorterDuffColorFilter f = sTintFilters.get(color);
            if (f == null) {
                if (sTintFilters.size() >= 32) sTintFilters.clear();
                f = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
                sTintFilters.put(color, f);
            }
            return f;
        }
    }

    /** Full audio bubble content (row + footer) — used when the bubble is idle / cached. */
    // v1238: playback-speed pill. Renderer-owned paints, colours follow the bubble's text colour; drawn only while playing.
    private final Paint pillBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float pillTextSizePx = -1f;
    private float pillTextDy;                      // v1262 PERF: centre->baseline offset, computed once per size (was 2 FontMetrics calls per draw)
    private int pillBase = 0;                      // v1262 PERF: colours only re-applied when the base colour actually changed

    // v1349: loop icon = the SAME vector data as res/drawable/ic_preview_loop.xml, parsed ONCE into a static Path (no new
    // drawable, no VectorDrawable inflate, no Bitmap). Draw = save/translate/scale/drawPath/restore, only while a song plays.
    private static final android.graphics.Path LOOP_PATH = buildLoopPath();
    private final Paint loopPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int loopColor = 0;   // v1349 PERF: setColor only when the effective colour changed
    private final Paint loopBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);   // v1503: disc behind the icon (on / pressed)

    // v1519: thin rounded line icon (stroke 1.35 of the 24-unit box, was a 2-unit filled shape). Still one static Path.
    private static android.graphics.Path buildLoopPath() {
        final android.graphics.Path p = new android.graphics.Path();
        p.moveTo(5f, 11f); p.lineTo(5f, 9.5f); p.cubicTo(5f, 7.57f, 6.57f, 6f, 8.5f, 6f); p.lineTo(19f, 6f);
        p.moveTo(16f, 3f); p.lineTo(19f, 6f); p.lineTo(16f, 9f);
        p.moveTo(19f, 11f); p.lineTo(19f, 12.5f); p.cubicTo(19f, 14.43f, 17.43f, 16f, 15.5f, 16f); p.lineTo(5f, 16f);
        p.moveTo(8f, 13f); p.lineTo(5f, 16f); p.lineTo(8f, 19f);
        return p;
    }

    {
        loopPaint.setStyle(Paint.Style.STROKE);
        loopPaint.setStrokeWidth(1.35f);   // artwork units: the canvas is scaled in drawLoopIcon
        loopPaint.setStrokeCap(Paint.Cap.ROUND);
        loopPaint.setStrokeJoin(Paint.Join.ROUND);
    }

    private void drawLoopIcon(Canvas canvas) {
        final android.graphics.RectF r = host.audioLoopRect;
        final boolean on = host.audioLoop;
        final int accent = host.audioWaveformPlayedPaint.getColor() | 0xFF000000;
        // v1503: on = the bubble's accent + a soft accent disc (clearly "active"); off = text colour at ~60% (was ~43%)
        final int c = on ? accent : ((host.audioDurPaint.getColor() & 0x00FFFFFF) | (153 << 24));
        if (on || host.audioLoopPressed) {
            loopBgPaint.setColor(on ? accent : (host.audioDurPaint.getColor() | 0xFF000000));
            loopBgPaint.setAlpha(on ? (host.audioLoopPressed ? 90 : 46) : 40);
            canvas.drawCircle(r.centerX(), r.centerY(), r.width() * 0.62f, loopBgPaint);
        }
        if (c != loopColor) { loopColor = c; loopPaint.setColor(c); }
        // v1503: the artwork spans 16 x 17 units of its 24-unit box (x 4..20, y 2.5..19.5, centre 12 / 11): scale by THAT, so
        // audioLoopRect's width is the real glyph width (was 16dp box -> ~11dp drawn).
        final float s = r.width() / 16f;
        final int save = canvas.save();
        canvas.translate(r.centerX() - 12f * s, r.centerY() - 11f * s);
        canvas.scale(s, s);
        canvas.drawPath(LOOP_PATH, loopPaint);
        canvas.restoreToCount(save);
    }

    private void drawSpeedPill(Canvas canvas) {
        final float d = host.density;
        if (pillTextSizePx != 10f * d) {
            pillTextSizePx = 10f * d;
            pillTextPaint.setTextSize(pillTextSizePx);
            pillTextPaint.setTextAlign(Paint.Align.CENTER);
            pillTextPaint.setFakeBoldText(true);
            pillTextDy = -(pillTextPaint.ascent() + pillTextPaint.descent()) / 2f;
        }
        final int base = host.audioDurPaint.getColor() | 0xFF000000;
        if (base != pillBase) {
            pillBase = base;
            pillBgPaint.setColor(base);
            pillBgPaint.setAlpha(46);
            pillTextPaint.setColor(base);
        }
        final android.graphics.RectF r = host.audioSpeedRect;
        final float rad = r.height() / 2f;
        canvas.drawRoundRect(r, rad, rad, pillBgPaint);
        canvas.drawText(host.audioSpeedLabel, r.centerX(), r.centerY() + pillTextDy, pillTextPaint);
    }

    // v1246: download glyph (arrow + tray), one reused Path -> no allocation per draw
    private final android.graphics.Path arrowPath = new android.graphics.Path();

    private void drawDownloadGlyph(Canvas c, float cx, float cy, float d, Paint p) {
        c.drawRoundRect(cx - 1.2f * d, cy - 7f * d, cx + 1.2f * d, cy + 1f * d, d, d, p);
        arrowPath.reset();
        arrowPath.moveTo(cx - 5f * d, cy - 1.5f * d);
        arrowPath.lineTo(cx + 5f * d, cy - 1.5f * d);
        arrowPath.lineTo(cx, cy + 4f * d);
        arrowPath.close();
        c.drawPath(arrowPath, p);
        c.drawRoundRect(cx - 6f * d, cy + 6f * d, cx + 6f * d, cy + 7.6f * d, 0.8f * d, 0.8f * d, p);
    }

    void draw(Canvas canvas, int hPad, int vPad) {
        drawRow(canvas, hPad, vPad);
        host.drawFooter(canvas, host.bubbleRect.bottom - vPad * 0.4f, host.bubbleRect.right - hPad);
    }

    /**
     * v828: the live part only (play/pause button, waveform + progress, elapsed label).
     * While a voice note plays, the host draws this in its dynamic overlay layer so the
     * rest of the bubble (background, reply preview, footer) stays in the cached RenderNode.
     */
    // ── v1251 MUSIC row (picked audio file): headphone tile + play glyph + thin seekbar + file name ──
    // v1256 PERF: the music-row paints / rects are STATIC - drawing is main-thread only, colours are set per draw, and the
    // fixed geometry (stroke widths, text size) only depends on density. Before: 7 Paints + 2 RectFs were allocated per
    // holder renderer on its first song draw (i.e. during chat open); now once per process.
    private static final Paint tilePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint phonePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint seekTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint seekFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint seekThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint tileTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final android.graphics.RectF arcOval = new android.graphics.RectF();
    private static final android.graphics.RectF cupRect = new android.graphics.RectF();
    private static float sMusicPaintDensity = -1f;

    // v1257 PERF: the tile (orange disc + headphones) never changes -> baked ONCE into a small bitmap and blitted with a
    // single drawBitmap instead of drawCircle + drawArc + 2x drawRoundRect on every scroll frame / playback repaint.
    private static volatile android.graphics.Bitmap sTileBmp;   // v1278: volatile - baked off-main, read on main
    private static volatile float sTileBmpDensity = -1f;
    private static volatile float sTileWarmQueuedDensity = -1f;
    private static final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final android.graphics.RectF ringOval = new android.graphics.RectF();
    // v1257 PERF: "NN%" strings pre-built lazily - no String concat per download-progress repaint.
    private static final String[] PCT_TEXT = new String[101];

    private static String pctText(int pct) {
        final int p = pct < 0 ? 0 : Math.min(100, pct);
        String s = PCT_TEXT[p];
        if (s == null) { s = p + "%"; PCT_TEXT[p] = s; }
        return s;
    }

    /** Disc + headphone arc + two cups. Leaves phonePaint in STROKE style (same as before). */
    private static void paintTile(Canvas c, float tcx, float tcy, float tr, float d) {
        c.drawCircle(tcx, tcy, tr, tilePaint);
        final float hr = 8.5f * d, hy = tcy - 5.5f * d;
        arcOval.set(tcx - hr, hy - hr, tcx + hr, hy + hr);
        phonePaint.setStyle(Paint.Style.STROKE);
        c.drawArc(arcOval, 180f, 180f, false, phonePaint);
        phonePaint.setStyle(Paint.Style.FILL);
        cupRect.set(tcx - hr - 2f * d, hy, tcx - hr + 2.6f * d, hy + 7f * d);
        c.drawRoundRect(cupRect, 1.8f * d, 1.8f * d, phonePaint);
        cupRect.set(tcx + hr - 2.6f * d, hy, tcx + hr + 2f * d, hy + 7f * d);
        c.drawRoundRect(cupRect, 1.8f * d, 1.8f * d, phonePaint);
        phonePaint.setStyle(Paint.Style.STROKE);
    }

    private static android.graphics.Bitmap tileBitmap(int size, float d) {
        final android.graphics.Bitmap _cur = sTileBmp;
        if (_cur != null && _cur.getWidth() == size && sTileBmpDensity == d) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TILE_HIT); return _cur; }
        final long _tb = com.callx.app.debug.BubblePerfStats.t();
        try {
            final android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            paintTile(new Canvas(b), size / 2f, size / 2f, size / 2f, d);
            sTileBmp = b; sTileBmpDensity = d;
            com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_TILE_BUILD, _tb);
            return b;
        } catch (Throwable oom) {
            return null;   // caller falls back to vector drawing
        }
    }

    /** v1266 (#9): called from bindAudio(music) on main - builds the tile bitmap once per density, before the first song draw. */
    static void prewarmMusicTile(float d) {
        if (sMusicPaintDensity != d) initMusicPaints(d);
        final int tsz = Math.round(MessageBubbleCanvasView.AUDIO_MUSIC_ROW_HEIGHT_DP * d);
        if (tsz > 0) tileBitmap(tsz, d);
    }

    /**
     * v1278 PERF (#5): bakes the song tile bitmap OFF the main thread with PRIVATE paints/rects (the shared static ones are
     * main-thread only). Called from bindAudio(music) and at process start; a draw that happens before the bake finishes
     * simply builds it itself exactly as before (tileBitmap), so nothing can show a missing tile.
     */
    static void prewarmMusicTileAsync(final float d) {
        final int tsz = Math.round(MessageBubbleCanvasView.AUDIO_MUSIC_ROW_HEIGHT_DP * d);
        if (tsz <= 0) return;
        final android.graphics.Bitmap cur = sTileBmp;
        if (cur != null && cur.getWidth() == tsz && sTileBmpDensity == d) return;   // already baked
        if (sTileWarmQueuedDensity == d) return;                                    // already queued for this density
        sTileWarmQueuedDensity = d;
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            final long _bk = com.callx.app.debug.BubblePerfStats.t();
            try {
                final android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(tsz, tsz, android.graphics.Bitmap.Config.ARGB_8888);
                final Canvas c = new Canvas(b);
                final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
                disc.setColor(MessageBubbleCanvasView.AUDIO_MUSIC_TILE_COLOR);
                final Paint ph = new Paint(Paint.ANTI_ALIAS_FLAG);
                ph.setColor(0xFFFFFFFF);
                ph.setStrokeCap(Paint.Cap.ROUND);
                ph.setStrokeWidth(2f * d);
                final float tcx = tsz / 2f, tcy = tsz / 2f, tr = tsz / 2f;
                final android.graphics.RectF oval = new android.graphics.RectF(), cup = new android.graphics.RectF();
                c.drawCircle(tcx, tcy, tr, disc);
                final float hr = 8.5f * d, hy = tcy - 5.5f * d;
                oval.set(tcx - hr, hy - hr, tcx + hr, hy + hr);
                ph.setStyle(Paint.Style.STROKE);
                c.drawArc(oval, 180f, 180f, false, ph);
                ph.setStyle(Paint.Style.FILL);
                cup.set(tcx - hr - 2f * d, hy, tcx - hr + 2.6f * d, hy + 7f * d);
                c.drawRoundRect(cup, 1.8f * d, 1.8f * d, ph);
                cup.set(tcx + hr - 2.6f * d, hy, tcx + hr + 2f * d, hy + 7f * d);
                c.drawRoundRect(cup, 1.8f * d, 1.8f * d, ph);
                final android.graphics.Bitmap exist = sTileBmp;
                if (exist == null || exist.getWidth() != tsz || sTileBmpDensity != d) {   // main may have built it meanwhile
                    sTileBmp = b; sTileBmpDensity = d;
                }
                com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_TILE_BAKE_BG, _bk);
            } catch (Throwable ignored) {
                sTileWarmQueuedDensity = -1f;
            }
        });
    }

    private static void initMusicPaints(final float d) {
        tilePaint.setColor(MessageBubbleCanvasView.AUDIO_MUSIC_TILE_COLOR);
        phonePaint.setColor(0xFFFFFFFF);
        phonePaint.setStyle(Paint.Style.STROKE);
        phonePaint.setStrokeCap(Paint.Cap.ROUND);
        phonePaint.setStrokeWidth(2f * d);
        seekTrackPaint.setStyle(Paint.Style.STROKE);
        seekTrackPaint.setStrokeCap(Paint.Cap.ROUND);
        seekTrackPaint.setStrokeWidth(2.5f * d);
        seekFillPaint.setStyle(Paint.Style.STROKE);
        seekFillPaint.setStrokeCap(Paint.Cap.ROUND);
        seekFillPaint.setStrokeWidth(2.5f * d);
        tileTextPaint.setColor(0xFFFFFFFF);
        tileTextPaint.setTextSize(10.5f * d);
        tileTextPaint.setTextAlign(Paint.Align.CENTER);
        sMusicPaintDensity = d;
    }

    private void drawMusicRow(Canvas canvas) {
        if (sMusicPaintDensity != host.density) initMusicPaints(host.density);
        final float d = host.density;
        final int ink = host.textPaint.getColor();

        // tile (orange disc, headphones, duration / elapsed under the icon)
        final android.graphics.RectF t = host.audioTileRect;
        final float tcx = t.centerX(), tcy = t.centerY(), tr = t.width() / 2f;
        final int tsz = Math.round(t.width());
        final android.graphics.Bitmap tb = tsz > 0 ? tileBitmap(tsz, d) : null;
        if (tb != null) canvas.drawBitmap(tb, t.left, t.top, null);
        else { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_TILE_VECTOR); paintTile(canvas, tcx, tcy, tr, d); }
        final String tl = host.audioElapsedText.isEmpty() ? host.audioDurText : host.audioElapsedText;
        if (!tl.isEmpty()) canvas.drawText(tl, tcx, tcy + 15.5f * d, tileTextPaint);   // v1260: tile 52->44dp

        // play / pause / download glyph (plain, in the bubble's text colour - readable on light and dark bubbles)
        glyphPaint.setColor(ink);
        final float px = host.audioBtnRect.centerX(), py = host.audioBtnRect.centerY();
        if (host.audioPlaying) {
            final float barW = 4.4f * d, barH = 19f * d, gap = 5f * d;
            canvas.drawRoundRect(px - gap / 2f - barW, py - barH / 2f, px - gap / 2f, py + barH / 2f, barW / 3f, barW / 3f, glyphPaint);
            canvas.drawRoundRect(px + gap / 2f, py - barH / 2f, px + gap / 2f + barW, py + barH / 2f, barW / 3f, barW / 3f, glyphPaint);
        } else if (host.audioNeedsDownload) {
            drawDownloadGlyph(canvas, px, py, d, glyphPaint);
        } else {
            PlayGlyph.draw(canvas, px, py, 22f * d, glyphPaint);   // v1349: 17->22dp
        }

        // v1257 UI: ring around the glyph - determinate while a tapped song downloads, spinning while the stream is
        // buffering (pause glyph is shown at tap time, sound follows later - the ring says "working on it").
        final int accentC = host.audioWaveformPlayedPaint.getColor();
        final boolean ringBuf = host.audioBuffering && host.audioPlaying;
        if (ringBuf || host.audioDlPct >= 0) {
            final float rr = 15f * d;
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeCap(Paint.Cap.ROUND);
            ringPaint.setStrokeWidth(2.2f * d);
            ringOval.set(px - rr, py - rr, px + rr, py + rr);
            ringPaint.setColor((ink & 0x00FFFFFF) | (50 << 24));
            canvas.drawOval(ringOval, ringPaint);
            ringPaint.setColor(accentC);
            if (host.audioDlPct >= 0 && !ringBuf) {
                canvas.drawArc(ringOval, -90f, 3.6f * host.audioDlPct, false, ringPaint);
            } else {
                final float ang = (android.os.SystemClock.uptimeMillis() % 900L) / 900f * 360f;
                canvas.drawArc(ringOval, ang, 100f, false, ringPaint);
                final float pad = 4f * d;
                host.postInvalidateOnAnimation((int) (ringOval.left - pad), (int) (ringOval.top - pad),
                        (int) Math.ceil(ringOval.right + pad), (int) Math.ceil(ringOval.bottom + pad));
            }
        }

        // seekbar: thin track + played fill + thumb dot
        final android.graphics.RectF s = host.audioWaveformRect;
        final float sl = s.left + 5f * d, sr = s.right - 5f * d, sy = s.centerY();
        seekTrackPaint.setColor((ink & 0x00FFFFFF) | (70 << 24));
        canvas.drawLine(sl, sy, sr, sy, seekTrackPaint);
        final float prog = host.audioProgress;
        final int accent = accentC;
        if (prog > 0f) {
            seekFillPaint.setColor(accent);
            canvas.drawLine(sl, sy, sl + (sr - sl) * prog, sy, seekFillPaint);
        }
        seekThumbPaint.setColor(accent);
        canvas.drawCircle(sl + (sr - sl) * prog, sy, (host.audioPlaying || prog > 0f ? 5.5f : 4.5f) * d, seekThumbPaint);

        // v1260: file name starts under the play button; time/tick (host footer) sit at the right end of the same line,
        // speed pill / size / % just left of them.
        final android.text.TextPaint tp = host.audioTitlePaint();
        tp.setColor(ink);
        tp.setAlpha(190);
        final float ty = host.audioLineBaseY;   // v1262 PERF: precomputed at layout
        final boolean showSize = host.audioNeedsDownload && host.audioSizeLabel != null;
        final boolean loopShown = host.audioDlPct < 0 && !host.audioLoopRect.isEmpty();   // v1503: loop icon exists in every state
        final boolean narrow = host.audioDlPct >= 0 || host.audioPlaying || showSize || loopShown;   // slot on the right is in use
        final String title = narrow ? host.audioTitleDrawNarrow : host.audioTitleDraw;
        if (!title.isEmpty()) canvas.drawText(title, host.audioBtnRect.left, ty, tp);
        final float slotR = host.audioSpeedRect.right;
        if (host.audioDlPct >= 0) {
            host.audioDurPaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(pctText(host.audioDlPct), slotR, ty, host.audioDurPaint);   // tapped song still downloading
        } else if (host.audioPlaying && !host.audioSpeedRect.isEmpty()) {
            drawSpeedPill(canvas);
        } else if (showSize) {
            host.audioDurPaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(host.audioSizeLabel, slotR, ty, host.audioDurPaint);
        }
        if (loopShown && host.loopVisible()) drawLoopIcon(canvas);   // v1518: only once this clip is played (slot stays reserved)
    }

    // ── v1267 VOICE NOTE: static mic disc (baked once per size+colours -> ONE drawBitmap, no vector inflate, no Path per draw) ──
    // v1268 PERF: lock-free HIT path. Entries are immutable and the table is copy-on-write behind a volatile reference, so the
    // main-thread draw/bind lookup never takes a monitor (before: every drawMicStatic + prewarm hit went through a `synchronized`
    // static, contended with the async prewarm thread). Only a MISS locks (build + publish). 16 slots instead of 6 so custom bubble
    // colour combos don't thrash; oldest slot is replaced round-robin. Each renderer also memoises its last mic (see drawMicStatic).
    private static final class MicEntry {
        final android.graphics.Bitmap bmp; final int size, bg, ic;
        MicEntry(android.graphics.Bitmap bmp, int size, int bg, int ic) { this.bmp = bmp; this.size = size; this.bg = bg; this.ic = ic; }
    }
    private static final int MIC_SLOTS = 16;
    private static final Object sMicLock = new Object();
    private static volatile MicEntry[] sMicTable = new MicEntry[MIC_SLOTS];
    private static int sMicNext = 0;   // guarded by sMicLock

    private static android.graphics.Bitmap micLookup(MicEntry[] t, int size, int bg, int ic) {
        for (int i = 0; i < t.length; i++) {
            final MicEntry e = t[i];
            if (e != null && e.size == size && e.bg == bg && e.ic == ic) return e.bmp;
        }
        return null;
    }

    private static android.graphics.Bitmap voiceMicBitmap(int size, int bg, int ic, float d) {
        android.graphics.Bitmap hit = micLookup(sMicTable, size, bg, ic);   // lock-free
        if (hit != null) { com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_MIC_HIT); return hit; }
        synchronized (sMicLock) {
            hit = micLookup(sMicTable, size, bg, ic);   // re-check: another thread may have just baked it
            if (hit != null) return hit;
            final long _mb = com.callx.app.debug.BubblePerfStats.t();
            final android.graphics.Bitmap b = bakeVoiceMic(size, bg, ic, d);
            com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_MIC_BUILD, _mb);
            if (b == null) return null;
            final MicEntry[] next = sMicTable.clone();   // copy-on-write: readers keep a consistent snapshot
            next[sMicNext] = new MicEntry(b, size, bg, ic);
            sMicNext = (sMicNext + 1) % MIC_SLOTS;
            sMicTable = next;
            return b;
        }
    }

    private static android.graphics.Bitmap bakeVoiceMic(int size, int bg, int ic, float d) {
        try {
            final android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            final Canvas c = new Canvas(b);
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(bg);
            c.drawCircle(size / 2f, size / 2f, size / 2f, p);
            // ic_mic outline (24x24 viewport) scaled to ~17dp, stroke 1.8 units
            final float s = (17f * d) / 24f;
            c.translate(size / 2f - 12f * s, size / 2f - 12f * s);
            c.scale(s, s);
            p.setColor(ic);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(1.8f);
            c.drawRoundRect(9f, 1f, 15f, 13f, 3f, 3f, p);
            final android.graphics.Path arc = new android.graphics.Path();
            arc.moveTo(19f, 10f); arc.lineTo(19f, 12f);
            arc.arcTo(new android.graphics.RectF(5f, 5f, 19f, 19f), 0f, 180f);
            arc.lineTo(5f, 10f);
            c.drawPath(arc, p);
            c.drawLine(12f, 19f, 12f, 23f, p);
            c.drawLine(8f, 23f, 16f, 23f, p);
            return b;
        } catch (Throwable oom) {
            return null;
        }
    }

    /** Called from the host's applyAudioAccent() (main, bind time) so the first draw never builds the bitmap. */
    static void prewarmVoiceMic(float d, int bg, int ic) {
        voiceMicBitmap(Math.round(MessageBubbleCanvasView.AUDIO_BTN_SIZE_DP * d), bg, ic, d);
    }

    /** v1267+: bake the default (sent / received) mic discs off the UI thread at process start so the first voice bubble is a cache hit. */
    static void prewarmVoiceMicAsync(final float d) {
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                for (int i = 0; i < 2; i++) {
                    final int gold = com.callx.app.utils.BubbleColorStore.goldAccent(i == 1, MessageBubbleCanvasView.AUDIO_BTN_BG_COLOR);
                    final int ic = gold == MessageBubbleCanvasView.AUDIO_BTN_BG_COLOR
                            ? MessageBubbleCanvasView.AUDIO_BTN_ICON_COLOR : com.callx.app.utils.BubbleColorStore.readableOn(gold);
                    prewarmVoiceMic(d, gold, ic);
                }
            } catch (Throwable ignored) {}
        });
    }

    /** Static part of the voice row: the mic disc. Drawn into the cached node (never in the live per-tick row). */
    void drawMicStatic(Canvas canvas) {
        if (host.audioMusic) return;   // v1488: the mic disc belongs to voice notes only (song bubbles use the headphone tile)
        final android.graphics.RectF r = host.audioMicRect;
        if (r.isEmpty()) return;
        final int bg = host.audioBtnBgPaint.getColor(), ic = host.audioBtnIconPaint.getColor();
        final int sz = Math.round(r.width());
        // v1268: per-renderer memo -> zero lookup (no table scan, no volatile read) on every redraw of the same bubble.
        // Safe to hold: bitmaps are never recycled, a cache eviction only drops the table's reference.
        android.graphics.Bitmap b;
        if (memoMic != null && memoMicSize == sz && memoMicBg == bg && memoMicIc == ic) {
            b = memoMic;
        } else {
            b = voiceMicBitmap(sz, bg, ic, host.density);
            memoMic = b; memoMicSize = sz; memoMicBg = bg; memoMicIc = ic;
        }
        if (b != null) canvas.drawBitmap(b, r.left, r.top, null);
        else canvas.drawCircle(r.centerX(), r.centerY(), r.width() / 2f, host.audioBtnBgPaint);
    }

    void drawRow(Canvas canvas, int hPad, int vPad) {   // v1278: counted + timed for the Bubble Perf report
        final long _t = com.callx.app.debug.BubblePerfStats.t();
        try { drawRowInner(canvas, hPad, vPad); }
        finally { com.callx.app.debug.BubblePerfStats.acT(host.audioMusic ? com.callx.app.debug.BubblePerfStats.A_DRAW_MUSIC : com.callx.app.debug.BubblePerfStats.A_DRAW_VOICE, _t); }
    }

    private void drawRowInner(Canvas canvas, int hPad, int vPad) {
        if (host.audioMusic) { drawMusicRow(canvas); return; }
        // ── v1267: mic disc (static; skipped while playing - already in the cached node) + plain play/pause glyph like the song row ──
        if (!host.audioPlaying) drawMicStatic(canvas);
        if (sMusicPaintDensity != host.density) initMusicPaints(host.density);
        final float d = host.density;
        glyphPaint.setColor(host.textPaint.getColor());
        final float cx = host.audioBtnRect.centerX(), cy = host.audioBtnRect.centerY();
        if (host.audioPlaying) {
            final float barW = 4.4f * d, barH = 19f * d, gap = 5f * d;
            canvas.drawRoundRect(cx - gap / 2f - barW, cy - barH / 2f, cx - gap / 2f, cy + barH / 2f, barW / 3f, barW / 3f, glyphPaint);
            canvas.drawRoundRect(cx + gap / 2f, cy - barH / 2f, cx + gap / 2f + barW, cy + barH / 2f, barW / 3f, barW / 3f, glyphPaint);
        } else if (host.audioNeedsDownload) {
            drawDownloadGlyph(canvas, cx, cy, d, glyphPaint);
        } else {
            PlayGlyph.draw(canvas, cx, cy, 22f * d, glyphPaint);   // v1349: 17->22dp, same as song bubble
        }

        // ── Waveform ── PERF: bar shape comes from the shared static
        // grayscale MASK cache (MessageBubbleCanvasView#getOrBuildAudioWaveformMask)
        // — the SAME mask bitmap is drawn twice below, tinted idle-color
        // then played-color via colorFilter, instead of two separate
        // pre-colored bitmaps. Not recomputed per onDraw. Every fling
        // frame / non-playing bubble now costs one cache lookup + two
        // drawBitmap() calls instead of AUDIO_BAR_COUNT drawRoundRect()
        // calls.
        int n = host.audioLevels.length;
        if (n > 0 && !host.audioWaveformRect.isEmpty()) {
            int w = Math.round(host.audioWaveformRect.width());
            int h = Math.round(host.audioWaveformRect.height());
            Bitmap mask = null;
            if (w > 0 && h > 0) {
                // v979: per-renderer last-mask memo -> zero allocation and zero synchronized map lookup per draw
                // (the shared-cache key was a seed+_+n+_+w+_+h String built on EVERY drawRow, incl. each
                // playback tick). Holding the Bitmap is safe: the cache never recycles, it only drops references.
                if (memoMask != null && memoW == w && memoH == h
                        && (host.audioSeed == memoSeed || host.audioSeed.equals(memoSeed))) {
                    mask = memoMask;
                } else {
                    mask = MessageBubbleCanvasView.getOrBuildAudioWaveformMask(
                            host.audioSeed, host.audioLevels, w, h);
                    memoMask = mask; memoSeed = host.audioSeed; memoW = w; memoH = h;
                }
            }
            float left = host.audioWaveformRect.left;
            float top = host.audioWaveformRect.top;
            if (mask != null) {
                int idleColor = host.audioWaveformIdlePaint.getColor();
                int playedColor = host.audioWaveformPlayedPaint.getColor();
                // Only rebuild a colorFilter when its color actually
                // changed since the last draw (rebind/theme change) —
                // never on a plain re-scroll or a playback progress tick,
                // both of which redraw this bubble without touching color.
                if (!maskPaintsInited || idleColor != lastIdleColor) {
                    idleMaskPaint.setColorFilter(tintFilter(idleColor));   // v1268: shared per-colour filter, no per-holder alloc
                    lastIdleColor = idleColor;
                }
                if (!maskPaintsInited || playedColor != lastPlayedColor) {
                    playedMaskPaint.setColorFilter(tintFilter(playedColor));
                    lastPlayedColor = playedColor;
                }
                maskPaintsInited = true;

                canvas.drawBitmap(mask, left, top, idleMaskPaint);
                if (host.audioProgress > 0f) {
                    // v1266 (#6): sub-rect blit instead of save()/clipRect()/restore() - no clip op in the recorded list
                    final int playedPx = Math.min(w, Math.round(w * host.audioProgress));
                    if (playedPx > 0) {
                        playedSrc.set(0, 0, playedPx, h);
                        playedDst.set(left, top, left + playedPx, top + h);
                        canvas.drawBitmap(mask, playedSrc, playedDst, playedMaskPaint);
                    }
                }
            } else {
                // OOM fallback for this one frame only — same math as
                // drawBars(), drawn straight to the visible canvas.
                float slot = host.audioWaveformRect.width() / n;
                float barWidth = slot * (1f - MessageBubbleCanvasView.AUDIO_BAR_GAP_RATIO);
                float radius = barWidth / 2f;
                float centerY = host.audioWaveformRect.centerY();
                float trackH = host.audioWaveformRect.height();
                float playedRightEdge = left + host.audioWaveformRect.width() * host.audioProgress;
                float x = left;
                for (float lvl : host.audioLevels) {
                    float barHeight = Math.max(barWidth, lvl * trackH);
                    boolean played = (x + barWidth / 2f) <= playedRightEdge;
                    canvas.drawRoundRect(x, centerY - barHeight / 2f, x + barWidth, centerY + barHeight / 2f,
                            radius, radius, played ? host.audioWaveformPlayedPaint : host.audioWaveformIdlePaint);
                    x += slot;
                }
            }
        }

        // ── Bottom-line label ── v1261: left-aligned under the waveform. Playing/paused -> elapsed m:ss; idle + not
        // downloaded yet -> file size; otherwise the total duration (when the message carries one).
        String label = host.audioElapsedText;
        if (label.isEmpty()) {
            label = host.audioNeedsDownload && host.audioSizeLabel != null ? host.audioSizeLabel : host.audioDurText;
        }
        if (label != null && !label.isEmpty()) {
            host.audioDurPaint.setTextAlign(Paint.Align.LEFT);
            canvas.drawText(label, host.audioWaveformRect.left, host.audioLineBaseY, host.audioDurPaint);   // v1262 PERF: baseline precomputed
        }
        if (host.audioPlaying && !host.audioSpeedRect.isEmpty()) drawSpeedPill(canvas);
        if (host.audioDlPct < 0 && !host.audioLoopRect.isEmpty() && host.loopVisible()) drawLoopIcon(canvas);   // v1518: only once played
    }
}
