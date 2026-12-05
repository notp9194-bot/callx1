package com.callx.app.pdf;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.List;

/**
 * Viewer ke vertical page list. Heights pehle se pata hain; bitmap background me aate hain.
 *
 * Fast-path:
 *  - zoom-quality / page-size badalne par notifyDataSetChanged() nahi: sirf payload ke saath range-change,
 *    purana bitmap tab tak dikhta rehta hai jab tak naya aa na jaye (flicker / full re-render nahi)
 *  - rotation par cache evict nahi hota (key me rotation hai)
 *  - bitmap ke peeche alag white background nahi (overdraw 2x -> 1x); placeholder white drawable image
 *    ki tarah lagta hai, bitmap aate hi replace
 *  - render tasks PdfRenderQueue me: visible page pehle, recycle hue holder ke task cancel
 *  - bitmap hold/release (pool safe)
 */
public final class PdfPagesAdapter extends RecyclerView.Adapter<PdfPagesAdapter.VH> {

    private static final Integer P_SIZE = 1;       // sirf height badli
    private static final Integer P_QUALITY = 2;    // width*quality badla: height + bitmap (purana bitmap rakho)

    private final PdfPageSource src;
    private final PdfRenderQueue queue = new PdfRenderQueue();
    private RecyclerView rv;
    private int widthPx;
    private int quality = 1;          // 1 normal, 2 zoomed-in (sharp)
    private int rotation;
    private volatile boolean stopped;

    public PdfPagesAdapter(PdfPageSource src, int widthPx) {
        this.src = src;
        this.widthPx = widthPx;
        setHasStableIds(true);
    }

    public void setWidth(int w) { if (w > 0 && w != widthPx) { widthPx = w; dispatchChanged(P_QUALITY); } }
    public int getRotation() { return rotation; }
    public void setRotation(int deg) { rotation = ((deg % 360) + 360) % 360; dispatchChanged(null); }
    public void setQuality(int q) { if (q != quality) { quality = q; dispatchChanged(P_QUALITY); } }
    public int getQuality() { return quality; }
    public void setFocusPage(int p) { queue.setFocus(p); }

    /** Lazy size scan ne [start, start+count) ke sizes badle. */
    public void onSizesChanged(final int start, final int count) {
        if (stopped || count <= 0) return;
        if (rv != null && rv.isComputingLayout()) { rv.post(() -> onSizesChanged(start, count)); return; }
        notifyItemRangeChanged(start, count, P_SIZE);
    }

    /** Activity onDestroy me (source close hone se pehle). */
    public void destroy() {
        stopped = true;
        queue.stop();
    }

    private void dispatchChanged(final Object payload) {
        if (stopped) return;
        if (rv != null && (rv.isComputingLayout())) {
            rv.post(() -> dispatchChanged(payload));
            return;
        }
        notifyItemRangeChanged(0, getItemCount(), payload);
    }

    @Override public void onAttachedToRecyclerView(@NonNull RecyclerView r) { rv = r; }
    @Override public void onDetachedFromRecyclerView(@NonNull RecyclerView r) { if (rv == r) rv = null; }

    @Override public long getItemId(int position) { return position; }
    @Override public int getItemCount() { return src.getPageCount(); }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ImageView iv = new ImageView(parent.getContext());
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100);
        int m = Math.round(parent.getResources().getDisplayMetrics().density * 4);
        lp.setMargins(0, m, 0, m);
        iv.setLayoutParams(lp);
        VH h = new VH(iv);
        h.clear(src);                                  // white placeholder
        return h;
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position, @NonNull List<Object> payloads) {
        if (!payloads.isEmpty()) {
            boolean onlySize = true, onlyQuality = true;
            for (Object o : payloads) {
                if (!P_SIZE.equals(o)) onlySize = false;
                if (!P_QUALITY.equals(o)) onlyQuality = false;
            }
            if (onlySize) { applyHeight(h, position); return; }
            if (onlyQuality) { applyHeight(h, position); bindBitmap(h, position, true); return; }
        }
        onBindViewHolder(h, position);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        applyHeight(h, position);
        bindBitmap(h, position, false);
    }

    private void applyHeight(VH h, int position) {
        int w = Math.max(1, widthPx);
        int hgt = Math.round(w * src.ratio(position, rotation));
        ViewGroup.LayoutParams lp = h.iv.getLayoutParams();
        if (lp.height != hgt) { lp.height = hgt; h.iv.setLayoutParams(lp); }
    }

    /** @param keepOld true => naya bitmap aane tak purana (kam-res) bitmap dikhta rahe. */
    private void bindBitmap(final VH h, final int position, boolean keepOld) {
        final int renderW = Math.max(1, widthPx * quality);
        final int rot = rotation;
        h.token++;
        final int myToken = h.token;

        Bitmap hit = src.peekHold(position, renderW, rot);
        if (hit != null) { h.setBitmap(hit, src); return; }          // hold VH ko mil gaya

        if (!keepOld || h.cur == null) h.clear(src);

        queue.submit(new PdfRenderQueue.Task(taskKey(position, renderW, rot), position) {
            @Override boolean isCancelled() { return stopped || h.token != myToken; }
            @Override void run() {
                final Bitmap bm = src.renderHold(position, renderW, rot);
                if (bm == null) return;
                bm.prepareToDraw();                                   // GPU texture upload UI thread se hata ke
                PdfExec.postMain(() -> {
                    if (!stopped && h.token == myToken) h.setBitmap(bm, src);
                    else src.release(bm);
                });
            }
        });
        // agle/pichhle page ko garam rakho (low priority: visible ke baad hi chalte hain)
        prefetch(position + 1, renderW, rot);
        prefetch(position - 1, renderW, rot);
    }

    private void prefetch(final int page, final int renderW, final int rot) {
        if (page < 0 || page >= src.getPageCount()) return;
        if (src.isCached(page, renderW, rot)) return;
        queue.submitIfAbsent(new PdfRenderQueue.Task(taskKey(page, renderW, rot), page) {
            @Override boolean isCancelled() {
                return stopped || Math.abs(page - queue.getFocus()) > 2 || rot != rotation
                        || renderW != Math.max(1, widthPx * quality);
            }
            @Override void run() {
                Bitmap bm = src.renderHold(page, renderW, rot);
                if (bm != null) src.release(bm);                      // cache me rahega, view ko nahi chahiye
            }
        });
    }

    private static long taskKey(int page, int w, int rot) {
        return ((long) page << 34) | ((long) (w & 0x3FFFFFFF) << 2) | ((rot / 90) & 3);
    }

    @Override
    public void onViewRecycled(@NonNull VH h) {
        h.token++;                    // pending task cancel
        h.clear(src);
    }

    static final class VH extends RecyclerView.ViewHolder {
        final ImageView iv;
        final ColorDrawable white = new ColorDrawable(Color.WHITE);
        volatile int token;
        Bitmap cur;                   // jo bitmap iv me hai aur jis par hamara hold hai
        VH(ImageView v) { super(v); iv = v; }

        void setBitmap(Bitmap b, PdfPageSource s) {
            Bitmap prev = cur;
            cur = b;
            iv.setImageBitmap(b);
            if (prev != null && prev != b) s.release(prev);
            else if (prev == b) s.release(b);     // extra hold (same bitmap dobara)
        }

        void clear(PdfPageSource s) {
            Bitmap prev = cur;
            cur = null;
            iv.setImageDrawable(white);
            if (prev != null) s.release(prev);
        }
    }
}
