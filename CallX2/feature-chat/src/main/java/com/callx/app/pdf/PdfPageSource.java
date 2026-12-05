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
import java.util.ArrayList;
import java.util.IdentityHashMap;

/**
 * Ek PDF ka renderer + bitmap cache. PdfRenderer thread-safe nahi hai, isliye saare render
 * calls synchronized hain aur PdfExec.RENDER (single thread) se chalte hain.
 *
 * Speed:
 *  - open par sirf page 0 ka size padha jaata hai (pehla paint turant); baaki sizes background me
 *  - LruCache long key se (koi String allocation nahi), heap ka 1/6 bytes tak
 *  - Evicted bitmaps ek chhote pool me jaate hain aur agle render me reuse hote hain (GC kam),
 *    lekin sirf tab jab koi ImageView unhe dikha na raha ho (acquire/release refcount)
 *  - OOM par cache khaali karke ek baar phir try
 */
public final class PdfPageSource implements AutoCloseable {

    private final ParcelFileDescriptor pfd;
    private final PdfRenderer renderer;
    private final int pageCount;
    private volatile float[] ratio;       // height / width per page
    private volatile float[] widthPt;
    private volatile float[] heightPt;
    private final LruCache<Long, Bitmap> cache;
    private volatile boolean closed;

    // ── bitmap pool ──
    private static final int POOL_MAX = 3;
    private final Object poolLock = new Object();
    private final ArrayList<Bitmap> pool = new ArrayList<>();
    private final IdentityHashMap<Bitmap, Integer> inUse = new IdentityHashMap<>();
    private final IdentityHashMap<Bitmap, Boolean> evicted = new IdentityHashMap<>();

    public final File file;

    /** @throws IOException agar file khuli nahi / password protected */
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
        float[] ra = new float[pageCount], w = new float[pageCount], h = new float[pageCount];
        float r0 = 1.4142f, w0 = 595f, h0 = 842f;
        if (pageCount > 0) {
            PdfRenderer.Page pg = r.openPage(0);
            w0 = pg.getWidth(); h0 = pg.getHeight();
            r0 = h0 / (float) Math.max(1, w0);
            pg.close();
        }
        for (int i = 0; i < pageCount; i++) { ra[i] = r0; w[i] = w0; h[i] = h0; }
        ratio = ra; widthPt = w; heightPt = h;
        int budget = (int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 6);
        cache = new LruCache<Long, Bitmap>(budget) {
            @Override protected int sizeOf(Long k, Bitmap b) { return b.getByteCount(); }
            @Override protected void entryRemoved(boolean ev, Long k, Bitmap oldV, Bitmap newV) {
                if (oldV != newV) onEvicted(oldV);
            }
        };
    }

    public static final class PasswordRequiredException extends IOException {
        public PasswordRequiredException() { super("password required"); }
    }

    /**
     * Baaki pages ke asli sizes (IO thread se bulao). Har page ke beech lock chhod deta hai taaki
     * render beech me chal sake. true = kuch page page-0 se alag size ke nikle (list heights badlengi).
     */
    public boolean loadSizes() {
        float[] ra = ratio.clone(), w = widthPt.clone(), h = heightPt.clone();
        boolean differs = false;
        for (int i = 1; i < pageCount && !closed; i++) {
            synchronized (this) {
                if (closed) return false;
                PdfRenderer.Page pg = renderer.openPage(i);
                try {
                    w[i] = pg.getWidth(); h[i] = pg.getHeight();
                    ra[i] = h[i] / (float) Math.max(1, w[i]);
                } finally { pg.close(); }
            }
            if (Math.abs(ra[i] - ra[0]) > 0.001f) differs = true;
        }
        if (closed) return false;
        ratio = ra; widthPt = w; heightPt = h;
        return differs;
    }

    public int getPageCount() { return pageCount; }

    /** height/width of page (rotation ke baad). */
    public float ratio(int page, int rotation) {
        float r = ratio[page];
        return (rotation % 180 == 0) ? r : 1f / r;
    }

    public float widthPt(int page)  { return widthPt[page]; }
    public float heightPt(int page) { return heightPt[page]; }

    private static long key(int page, int width, int rot) {
        return ((long) page << 40) | ((long) (width & 0xFFFFFFF) << 4) | ((rot / 90) & 3);
    }

    public Bitmap peek(int page, int width, int rot) { return cache.get(key(page, width, rot)); }

    // ── refcount (UI thread: ImageView ko bitmap dete/lete waqt) ──
    public void acquire(Bitmap b) {
        if (b == null) return;
        synchronized (poolLock) {
            Integer n = inUse.get(b);
            inUse.put(b, n == null ? 1 : n + 1);
        }
    }

    public void release(Bitmap b) {
        if (b == null) return;
        synchronized (poolLock) {
            Integer n = inUse.get(b);
            if (n == null) return;
            if (n <= 1) {
                inUse.remove(b);
                if (evicted.remove(b) != null) addToPool(b);
            } else inUse.put(b, n - 1);
        }
    }

    private void onEvicted(Bitmap b) {
        if (b == null || b.isRecycled() || !b.isMutable()) return;
        synchronized (poolLock) {
            if (inUse.containsKey(b)) evicted.put(b, Boolean.TRUE);   // abhi dikh raha hai — baad me
            else addToPool(b);
        }
    }

    private void addToPool(Bitmap b) {                                 // poolLock held
        if (closed) return;
        if (pool.size() >= POOL_MAX) pool.remove(0);
        pool.add(b);
    }

    private Bitmap obtain(int w, int h) {
        synchronized (poolLock) {
            for (int i = pool.size() - 1; i >= 0; i--) {
                Bitmap b = pool.get(i);
                if (b.getWidth() == w && b.getHeight() == h && !b.isRecycled()) {
                    pool.remove(i);
                    return b;
                }
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    }

    /** Blocking render (RENDER thread se bulao). null agar band ho chuka ho ya fail. */
    public Bitmap render(int page, int width, int rotation) {
        if (closed || page < 0 || page >= pageCount || width <= 0) return null;
        long k = key(page, width, rotation);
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
                        Bitmap raw = obtain(w, h);
                        raw.eraseColor(Color.WHITE);
                        pg.render(raw, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        bm = raw;
                    } finally {
                        pg.close();
                    }
                }
            } catch (OutOfMemoryError oom) {
                cache.evictAll();
                synchronized (poolLock) { pool.clear(); }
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
                if (rot != bm) onEvicted(bm);          // original wapas pool me
                bm = rot;
            } catch (OutOfMemoryError oom) {
                cache.evictAll();
            }
        }
        cache.put(k, bm);
        return bm;
    }

    /** Chhota thumbnail (grid ke liye). */
    public Bitmap thumb(int page, int width) { return render(page, width, 0); }

    public void trim() {
        cache.evictAll();
        synchronized (poolLock) { pool.clear(); }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        cache.evictAll();
        synchronized (poolLock) { pool.clear(); inUse.clear(); evicted.clear(); }
        try { renderer.close(); } catch (Throwable ignored) {}
        try { pfd.close(); } catch (Throwable ignored) {}
    }
}
