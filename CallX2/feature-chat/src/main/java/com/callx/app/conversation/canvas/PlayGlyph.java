package com.callx.app.conversation.canvas;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

/**
 * One shared rounded "play" triangle for every chat bubble (single video, album cell, audio button,
 * reply thumb, reel share, seen-reel). It is the exact outline of {@code ic_play_rounded} — the play
 * button used on the UserReelsActivity grid — built ONCE as a static unit-space {@link Path}.
 *
 * Draw cost per call: save + translate + scale + drawPath + restore. No Path is rebuilt per draw / per
 * layout pass, no font-glyph lookup and no text {@code setShadowLayer} blur (the old reel-share/seen
 * "▶" text glyphs paid for both).
 */
final class PlayGlyph {
    private PlayGlyph() {}

    // ic_play_rounded: viewport 24x24, glyph spans x 5..18.2, y ~4.5..19.6
    private static final float VIEWPORT      = 24f;
    private static final float GLYPH_H       = 15.2f;   // glyph height inside the viewport
    private static final float GLYPH_CX      = 11.6f;   // glyph bbox centre x inside the viewport
    private static final float GLYPH_CY      = 12.05f;  // glyph bbox centre y
    private static final float OPTICAL_NUDGE = 0.05f;   // * glyphHeight: a triangle looks centred a bit right of its bbox

    private static final Path PATH = build();
    private static final Paint SHADOW = new Paint(Paint.ANTI_ALIAS_FLAG);
    static { SHADOW.setColor(0x59000000); }

    private static Path build() {
        Path p = new Path();
        p.moveTo(7.1f, 4.7f);
        p.cubicTo(6.2f, 4.1f, 5f, 4.8f, 5f, 5.9f);
        p.lineTo(5f, 18.1f);
        p.cubicTo(5f, 19.2f, 6.2f, 19.9f, 7.1f, 19.3f);
        p.lineTo(17.3f, 13.2f);
        p.cubicTo(18.2f, 12.7f, 18.2f, 11.4f, 17.3f, 10.8f);
        p.close();
        return p;
    }

    /** Draws the glyph centred on (cx, cy) with the given visual height in px, using {@code fill}. */
    static void draw(Canvas canvas, float cx, float cy, float heightPx, Paint fill) {
        final float s = heightPx / GLYPH_H;
        final int save = canvas.save();
        canvas.translate(cx + OPTICAL_NUDGE * heightPx - GLYPH_CX * s, cy - GLYPH_CY * s);
        canvas.scale(s, s);
        canvas.drawPath(PATH, fill);
        canvas.restoreToCount(save);
    }

    /** Same, with a cheap offset dark copy underneath instead of a blur shadow (for glyphs sitting directly on a thumbnail). */
    static void drawShadowed(Canvas canvas, float cx, float cy, float heightPx, Paint fill, float shadowDyPx) {
        draw(canvas, cx, cy + shadowDyPx, heightPx, SHADOW);
        draw(canvas, cx, cy, heightPx, fill);
    }
}
