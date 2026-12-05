package com.callx.app.pdf;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;

/**
 * Ek PDF ka renderer + bitmap cache. PdfRenderer thread-safe nahi hai, isliye saare render
 * calls synchronized hain aur PdfExec.RENDER (single thread) se chalte hain.
 *
 * Speed ke liye:
 *  - page sizes ek baar open par padh liye jaate hain (list ki heights turant sahi)
 *  - LruCache bytes se bounded (heap ka 1/6) — page dobara aate hi bina render ke dikhta hai
 *  - OOM par cache khaali karke ek baar phir try
 */
public final class PdfPageSource implements AutoCloseable {

    private final ParcelFileDescriptor pfd;
    private final PdfRenderer renderer;
    private final int pageCount;
    private final float[] ratio;          // height / width per page
    private final float[] widthPt;
    private final float[] heightPt;
    private final LruCache<String, Bitmap> cache;
    private volatile boolean closed;

    public final File file;

    /** @throws IOException agar file khuli nahi / password protected (SecurityException → IOException) */
    public PdfPageSource(Context c, Uri uri) throws IOException {
        this.file = PdfUtils.toLocalFile(c, uri);
        ParcelFileDescriptor p = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        PdfRenderer r;
        try {
            r = new PdfRenderer(p);
        } catch (SecurityException se) {
            p.close();
            throw new PasswordRequiredException();
        } catch (IOException | RuntimeException e) {
            p.close();
            throw (e instanceof IOException) ? (IOException) e : new IOException(e);
        }
        pfd = p;
        renderer = r;
        pageCount = r.getPageCount();
        ratio = new float[pageCount];
        widthPt = new float[pageCount];
        heightPt = new float[pageCount];
        for (int i = 0; i < pageCount; i++) {
            PdfRenderer.Page pg = r.openPage(i);
            widthPt[i] = pg.getWidth();
            heightPt[i] = pg.getHeight();
            ratio[i] = pg.getHeight() / (float) Math.max(1, pg.getWidth());
            pg.close();
        }
        int budget = (int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 6);
        cache = new LruCache<String, Bitmap>(budget) {
            @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
        };
    }

    public static final class PasswordRequiredException extends IOException {
        public PasswordRequiredException() { super("password required"); }
    }

    public int getPageCount() { return pageCount; }

    /** height/width of page (rotation ke baad). */
    public float ratio(int page, int rotation) {
        float r = ratio[page];
        return (rotation % 180 == 0) ? r : 1f / r;
    }

    public float widthPt(int page)  { return widthPt[page]; }
    public float heightPt(int page) { return heightPt[page]; }

    private static String key(int page, int width, int rot) { return page + ":" + width + ":" + rot; }

    public Bitmap peek(int page, int width, int rot) { return cache.get(key(page, width, rot)); }

    /** Blocking render (RENDER thread se bulao). null agar band ho chuka ho ya fail. */
    public Bitmap render(int page, int width, int rotation) {
        if (closed || page < 0 || page >= pageCount || width <= 0) return null;
        String k = key(page, width, rotation);
        Bitmap hit = cache.get(k);
        if (hit != null) return hit;
        Bitmap bm = null;
        for (int attempt = 0; attempt < 2 && bm == null; attempt++) {
            try {
                synchronized (this) {
                    if (closed) return null;
                    PdfRenderer.Page pg = renderer.openPage(page);
                    try {
                        int w = width, h = Math.max(1, Math.round(width * ratio[page]));
                        Bitmap raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        raw.eraseColor(Color.WHITE);
                        pg.render(raw, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        bm = raw;
                    } finally {
                        pg.close();
                    }
                }
            } catch (OutOfMemoryError oom) {
                cache.evictAll();
            } catch (Throwable t) {
                return null;
            }
        }
        if (bm == null) return null;
        if (rotation % 360 != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotation);
            try {
                Bitmap rot = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
                if (rot != bm) bm.recycle();
                bm = rot;
            } catch (OutOfMemoryError oom) {
                cache.evictAll();
            }
        }
        cache.put(k, bm);
        return bm;
    }

    /** Chhota thumbnail (grid ke liye) — cache me alag key. */
    public Bitmap thumb(int page, int width) { return render(page, width, 0); }

    public void trim() { cache.evictAll(); }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        cache.evictAll();
        try { renderer.close(); } catch (Throwable ignored) {}
        try { pfd.close(); } catch (Throwable ignored) {}
    }
}
