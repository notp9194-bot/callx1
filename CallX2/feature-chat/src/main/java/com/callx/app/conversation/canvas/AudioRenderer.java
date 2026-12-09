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
    private String memoSeed;
    private int memoW, memoH;
    private int lastIdleColor;
    private int lastPlayedColor;

    AudioRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    /** Full audio bubble content (row + footer) — used when the bubble is idle / cached. */
    // v1238: playback-speed pill. Renderer-owned paints, colours follow the bubble's text colour; drawn only while playing.
    private final Paint pillBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float pillTextSizePx = -1f;

    private void drawSpeedPill(Canvas canvas) {
        final float d = host.density;
        if (pillTextSizePx != 10f * d) {
            pillTextSizePx = 10f * d;
            pillTextPaint.setTextSize(pillTextSizePx);
            pillTextPaint.setTextAlign(Paint.Align.CENTER);
            pillTextPaint.setFakeBoldText(true);
        }
        final int base = host.audioDurPaint.getColor() | 0xFF000000;
        pillBgPaint.setColor(base);
        pillBgPaint.setAlpha(46);
        pillTextPaint.setColor(base);
        final android.graphics.RectF r = host.audioSpeedRect;
        final float rad = r.height() / 2f;
        canvas.drawRoundRect(r, rad, rad, pillBgPaint);
        canvas.drawText(host.audioSpeedLabel, r.centerX(),
                r.centerY() - (pillTextPaint.ascent() + pillTextPaint.descent()) / 2f, pillTextPaint);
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
    private static android.graphics.Bitmap sTileBmp;
    private static float sTileBmpDensity = -1f;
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
        if (sTileBmp != null && sTileBmp.getWidth() == size && sTileBmpDensity == d) return sTileBmp;
        try {
            final android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            paintTile(new Canvas(b), size / 2f, size / 2f, size / 2f, d);
            sTileBmp = b; sTileBmpDensity = d;
            return b;
        } catch (Throwable oom) {
            return null;   // caller falls back to vector drawing
        }
    }

    private void initMusicPaints() {
        final float d = host.density;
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
        if (sMusicPaintDensity != host.density) initMusicPaints();
        final float d = host.density;
        final int ink = host.textPaint.getColor();

        // tile (orange disc, headphones, duration / elapsed under the icon)
        final android.graphics.RectF t = host.audioTileRect;
        final float tcx = t.centerX(), tcy = t.centerY(), tr = t.width() / 2f;
        final int tsz = Math.round(t.width());
        final android.graphics.Bitmap tb = tsz > 0 ? tileBitmap(tsz, d) : null;
        if (tb != null) canvas.drawBitmap(tb, t.left, t.top, null);
        else paintTile(canvas, tcx, tcy, tr, d);
        final String tl = host.audioElapsedText.isEmpty() ? host.audioDurText : host.audioElapsedText;
        if (!tl.isEmpty()) canvas.drawText(tl, tcx, tcy + 15.5f * d, tileTextPaint);   // v1260: tile 52->44dp

        // play / pause / download glyph (plain, in the bubble's text colour - readable on light and dark bubbles)
        glyphPaint.setColor(ink);
        final float px = host.audioBtnRect.centerX(), py = host.audioBtnRect.centerY();
        if (host.audioPlaying) {
            final float barW = 3.6f * d, barH = 15f * d, gap = 4f * d;
            canvas.drawRoundRect(px - gap / 2f - barW, py - barH / 2f, px - gap / 2f, py + barH / 2f, barW / 3f, barW / 3f, glyphPaint);
            canvas.drawRoundRect(px + gap / 2f, py - barH / 2f, px + gap / 2f + barW, py + barH / 2f, barW / 3f, barW / 3f, glyphPaint);
        } else if (host.audioNeedsDownload) {
            drawDownloadGlyph(canvas, px, py, d, glyphPaint);
        } else {
            PlayGlyph.draw(canvas, px, py, 17f * d, glyphPaint);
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
        final float ty = host.audioSpeedRect.centerY() - (tp.ascent() + tp.descent()) / 2f;
        final boolean showSize = host.audioNeedsDownload && host.audioSizeLabel != null;
        final boolean narrow = host.audioDlPct >= 0 || host.audioPlaying || showSize;   // slot on the right is in use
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
    }

    void drawRow(Canvas canvas, int hPad, int vPad) {
        if (host.audioMusic) { drawMusicRow(canvas); return; }
        // ── Play/pause button ──
        canvas.drawCircle(host.audioBtnRect.centerX(), host.audioBtnRect.centerY(),
                host.audioBtnRect.width() / 2f, host.audioBtnBgPaint);
        float cx = host.audioBtnRect.centerX(), cy = host.audioBtnRect.centerY();
        if (host.audioPlaying) {
            float barW = MessageBubbleCanvasView.AUDIO_PAUSE_BAR_W_DP * host.density;
            float barH = MessageBubbleCanvasView.AUDIO_PAUSE_BAR_H_DP * host.density;
            float gap = MessageBubbleCanvasView.AUDIO_PAUSE_BAR_GAP_DP * host.density;
            canvas.drawRoundRect(cx - gap / 2f - barW, cy - barH / 2f, cx - gap / 2f, cy + barH / 2f,
                    barW / 3f, barW / 3f, host.audioBtnIconPaint);
            canvas.drawRoundRect(cx + gap / 2f, cy - barH / 2f, cx + gap / 2f + barW, cy + barH / 2f,
                    barW / 3f, barW / 3f, host.audioBtnIconPaint);
        } else if (host.audioNeedsDownload) {
            drawDownloadGlyph(canvas, cx, cy, host.density, host.audioBtnIconPaint);
        } else {
            // v1237: shared rounded play glyph; nothing to build per layout pass any more
            PlayGlyph.draw(canvas, cx, cy, (MessageBubbleCanvasView.AUDIO_PLAY_TRIANGLE_DP * host.density) * 0.85f, host.audioBtnIconPaint);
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
                if (memoMask != null && memoW == w && memoH == h && host.audioSeed.equals(memoSeed)) {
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
                    idleMaskPaint.setColorFilter(new PorterDuffColorFilter(idleColor, PorterDuff.Mode.SRC_IN));
                    lastIdleColor = idleColor;
                }
                if (!maskPaintsInited || playedColor != lastPlayedColor) {
                    playedMaskPaint.setColorFilter(new PorterDuffColorFilter(playedColor, PorterDuff.Mode.SRC_IN));
                    lastPlayedColor = playedColor;
                }
                maskPaintsInited = true;

                canvas.drawBitmap(mask, left, top, idleMaskPaint);
                if (host.audioProgress > 0f) {
                    float playedWidth = w * host.audioProgress;
                    canvas.save();
                    canvas.clipRect(left, top, left + playedWidth, top + h);
                    canvas.drawBitmap(mask, left, top, playedMaskPaint);
                    canvas.restore();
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
            final float baselineY = host.audioSpeedRect.centerY()
                    - (host.audioDurPaint.ascent() + host.audioDurPaint.descent()) / 2f;
            canvas.drawText(label, host.audioWaveformRect.left, baselineY, host.audioDurPaint);
        }
        if (host.audioPlaying && !host.audioSpeedRect.isEmpty()) drawSpeedPill(canvas);
    }
}
