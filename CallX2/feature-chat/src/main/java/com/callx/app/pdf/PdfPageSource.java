package com.callx.app.pdf;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;

/**
 * Ek PDF ka renderer + bitmap cache. PdfRenderer thread-safe nahi hai, isliye saare render
 * calls synchronized hain.
 *
 * Speed ke liye:
 *  - cache key ek primitive long (page | width | rotation) — har bind/peek par String nahi banti
 *  - LruCache bytes se bounded (heap ka 1/6)
 *  - POOLED mode (viewer): evict hue bitmaps wapas pool me jaate hain aur naye render me reuse hote hain
 *    (hi-res par ~26 MB ARGB_8888 har baar allocate nahi hota => GC pressure kam). Bitmap tab tak pool me
 *    nahi jata jab tak koi view use dikha raha ho (hold/release refcount) + 200ms quarantine taaki
 *    RenderThread ka in-flight frame use na padhe.
 *  - LAZY sizes (viewer): open par sirf page 0 ka size padha jaata hai, baaki sizes background me
 *    (scanSizesAsync). Pehla paint 500+ page PDF me bhi turant.
 *  - OOM par cache + pool khaali karke ek baar phir try
 *
 * Purana API (peek / render / thumb) bilkul waisa hi hai — page tool activities unchanged chalti hain
 * (wo non-pooled, eager-size mode me hain).
 */
public final class PdfPageSource implements AutoCloseable {

    public interface SizeListener {
        /** Main thread. [start, start+count) pages ke size badle — list heights dobara lagao. */
        void onSizesChanged(int start, int count);
    }

    private static final long QUARANTINE_MS = 200;

    private final ParcelFileDescriptor pfd;
    private final PdfRenderer renderer;
    private final int pageCount;
    private final float[] ratio;          // height / width per page
    private final float[] widthPt;
    private final float[] heightPt;
    private final LruCache<Long, Bitmap> cache;
    private final boolean pooled;
    private final boolean lazySizes;
    private volatile boolean closed;

    // ── pool / refcount (sab "refs" lock ke andar) ──────────────────────
    private final Object refs = new Object();
    private final IdentityHashMap<Bitmap, int[]> holds = new IdentityHashMap<>();
    private final Set<Bitmap> evictedInUse = Collections.newSetFromMap(new IdentityHashMap<Bitmap, Boolean>());
    private final ArrayDeque<Pooled> pool = new ArrayDeque<>();
    private final long poolMax;
    private long poolBytes;

    private static final class Pooled {
        final Bitmap bm; final long readyAt;
        Pooled(Bitmap b, long t) { bm = b; readyAt = t; }
    }

    public final File file;

    /** Eager sizes, non-pooled (purana behaviour). */
    public PdfPageSource(Context c, Uri uri) throws IOException { this(c, uri, false); }

    /**
     * @param fast true => lazy page sizes + bitmap pooling (viewer ke liye).
     * @throws IOException agar file khuli nahi / password protected (SecurityException → IOException)
     */
    public PdfPageSource(Context c, Uri uri, boolean fast) throws IOException {
        this.file = PdfUtils.toLocalFile(c, uri);
        this.pooled = fast;
        this.lazySizes = fast;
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
        int upto = lazySizes ? Math.min(1, pageCount) : pageCount;
        for (int i = 0; i < upto; i++) {
            PdfRenderer.Page pg = r.openPage(i);
            widthPt[i] = pg.getWidth();
            heightPt[i] = pg.getHeight();
            ratio[i] = pg.getHeight() / (float) Math.max(1, pg.getWidth());
            pg.close();
        }
        if (lazySizes) {                       // baaki pages: page 0 ka size estimate (scan sahi kar dega)
            for (int i = 1; i < pageCount; i++) {
                widthPt[i] = widthPt[0]; heightPt[i] = heightPt[0]; ratio[i] = ratio[0];
            }
        }
        long max = Runtime.getRuntime().maxMemory();
        int budget = (int) Math.min(Integer.MAX_VALUE, max / 6);
        poolMax = max / 16;
        cache = new LruCache<Long, Bitmap>(budget) {
            @Override protected int sizeOf(Long k, Bitmap b) { return b.getAllocationByteCount(); }
            @Override protected void entryRemoved(boolean evicted, Long k, Bitmap old, Bitmap nw) {
                if (pooled && old != nw) onEvicted(old);
            }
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

    // ── lazy size scan ───────────────────────────────────────────────────
    /**
     * Lazy mode me baaki pages ke asli size background me padhta hai. Har 64 pages ke chunk me
     * agar kuch badla ho to listener ko main thread par batata hai. Render ke saath lock share karta
     * hai (ek time par ek page), isliye render ko 1 page-open se zyada wait nahi karna padta.
     */
    public void scanSizesAsync(final SizeListener l) {
        if (!lazySizes || pageCount <= 1 || l == null) return;
        PdfExec.IO.execute(() -> {
            int chunkStart = 1;
            boolean dirty = false;
            for (int i = 1; i < pageCount; i++) {
                if (closed) return;
                float w, h;
                try {
                    synchronized (PdfPageSource.this) {
                        if (closed) return;
                        PdfRenderer.Page pg = renderer.openPage(i);
                        try { w = pg.getWidth(); h = pg.getHeight(); } finally { pg.close(); }
                    }
                } catch (Throwable t) {
                    return;
                }
                float nr = h / Math.max(1f, w);
                if (nr != ratio[i] || w != widthPt[i] || h != heightPt[i]) {
                    widthPt[i] = w; heightPt[i] = h; ratio[i] = nr;
                    dirty = true;
                }
                if (i - chunkStart + 1 >= 64 || i == pageCount - 1) {
                    if (dirty) {
                        final int s = chunkStart, n = i - chunkStart + 1;
                        PdfExec.postMain(() -> { if (!closed) l.onSizesChanged(s, n); });
                    }
                    chunkStart = i + 1;
                    dirty = false;
                    Thread.yield();
                }
            }
        });
    }

    // ── cache key: page | width | rotation, ek long ──────────────────────
    private static long key(int page, int width, int rot) {
        return ((long) page << 34) | ((long) (width & 0x3FFFFFFF) << 2) | ((rot / 90) & 3);
    }

    // ── purana API (non-pooled callers) ──────────────────────────────────
    public Bitmap peek(int page, int width, int rot) { return cache.get(key(page, width, rot)); }

    /** Blocking render (background thread se bulao). null agar band ho chuka ho ya fail. */
    public Bitmap render(int page, int width, int rotation) { return renderInternal(page, width, rotation, false); }

    /** Chhota thumbnail (grid ke liye) — cache me alag key. */
    public Bitmap thumb(int page, int width) { return render(page, width, 0); }

    // ── pooled API (viewer): hold/release ────────────────────────────────
    /** Cache se bitmap + 1 hold. Milne par caller ko release() zaroor karna hai. */
    public Bitmap peekHold(int page, int width, int rot) {
        long k = key(page, width, rot);
        if (!pooled) return cache.get(k);
        synchronized (refs) {
            Bitmap b = cache.get(k);
            if (b != null) hold(b);
            return b;
        }
    }

    /** true agar cache me hai (hold nahi leta; prefetch skip-check ke liye, LRU me bhi taaza rakhta hai). */
    public boolean isCached(int page, int width, int rot) {
        return cache.get(key(page, width, rot)) != null;
    }

    /** render() jaisa, par bitmap par 1 hold ke saath. Caller ko release() karna hai. */
    public Bitmap renderHold(int page, int width, int rotation) { return renderInternal(page, width, rotation, true); }

    public void release(Bitmap b) {
        if (b == null || !pooled) return;
        synchronized (refs) {
            int[] c = holds.get(b);
            if (c == null) return;
            if (--c[0] > 0) return;
            holds.remove(b);
            if (evictedInUse.remove(b)) toPool(b);
        }
    }

    private void hold(Bitmap b) {                 // refs lock ke andar
        int[] c = holds.get(b);
        if (c == null) holds.put(b, new int[]{1}); else c[0]++;
    }

    private void onEvicted(Bitmap b) {
        synchronized (refs) {
            int[] c = holds.get(b);
            if (c != null && c[0] > 0) evictedInUse.add(b);   // abhi koi view dikha raha hai
            else toPool(b);
        }
    }

    private void toPool(Bitmap b) {               // refs lock ke andar
        if (b.isRecycled()) return;
        long sz = b.getAllocationByteCount();
        if (poolBytes + sz > poolMax) { b.recycle(); return; }
        pool.addLast(new Pooled(b, SystemClock.uptimeMillis() + QUARANTINE_MS));
        poolBytes += sz;
    }

    private Bitmap obtain(int w, int h) {
        if (pooled) {
            long need = (long) w * h * 4;
            long now = SystemClock.uptimeMillis();
            Bitmap found = null;
            synchronized (refs) {
                Iterator<Pooled> it = pool.iterator();
                while (it.hasNext()) {
                    Pooled p = it.next();
                    if (p.bm.isRecycled()) { it.remove(); continue; }
                    if (p.readyAt <= now && p.bm.getAllocationByteCount() >= need && p.bm.isMutable()) {
                        it.remove();
                        poolBytes -= p.bm.getAllocationByteCount();
                        found = p.bm;
                        break;
                    }
                }
            }
            if (found != null) {
                try { found.reconfigure(w, h, Bitmap.Config.ARGB_8888); return found; }
                catch (Throwable ignored) { /* naya bana lo */ }
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    }

    private void clearPool() {
        synchronized (refs) {
            for (Pooled p : pool) if (!p.bm.isRecycled()) p.bm.recycle();
            pool.clear();
            poolBytes = 0;
        }
    }

    private Bitmap renderInternal(int page, int width, int rotation, boolean withHold) {
        if (closed || page < 0 || page >= pageCount || width <= 0) return null;
        final long k = key(page, width, rotation);
        if (withHold && pooled) {
            Bitmap hit = peekHold(page, width, rotation);
            if (hit != null) return hit;
        } else {
            Bitmap hit = cache.get(k);
            if (hit != null) return hit;
        }
        Bitmap bm = null;
        for (int attempt = 0; attempt < 2 && bm == null; attempt++) {
            try {
                synchronized (this) {
                    if (closed) return null;
                    PdfRenderer.Page pg = renderer.openPage(page);
                    try {
                        // asli size page se (lazy mode me ratio[] abhi estimate ho sakta hai)
                        int pw = pg.getWidth(), ph = pg.getHeight();
                        float rr = ph / (float) Math.max(1, pw);
                        ratio[page] = rr; widthPt[page] = pw; heightPt[page] = ph;
                        int w = width, h = Math.max(1, Math.round(width * rr));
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
                if (pooled) clearPool();
            } catch (Throwable t) {
                return null;
            }
        }
        if (bm == null) return null;
        int rot = ((rotation % 360) + 360) % 360;
        if (rot != 0) {
            try {
                int w = bm.getWidth(), h = bm.getHeight();
                boolean swap = rot == 90 || rot == 270;
                Bitmap dst = obtain(swap ? h : w, swap ? w : h);
                Matrix m = new Matrix();
                m.postRotate(rot);
                if (rot == 90) m.postTranslate(h, 0);
                else if (rot == 180) m.postTranslate(w, h);
                else m.postTranslate(0, w);
                new Canvas(dst).drawBitmap(bm, m, null);
                if (pooled) { synchronized (refs) { toPool(bm); } } else bm.recycle();
                bm = dst;
            } catch (OutOfMemoryError oom) {
                cache.evictAll();
                if (pooled) clearPool();
            }
        }
        if (pooled) {
            synchronized (refs) { if (withHold) hold(bm); }
        }
        cache.put(k, bm);
        return bm;
    }

    public void trim() {
        cache.evictAll();
        if (pooled) clearPool();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        cache.evictAll();
        if (pooled) clearPool();
        try { renderer.close(); } catch (Throwable ignored) {}
        try { pfd.close(); } catch (Throwable ignored) {}
    }
}
