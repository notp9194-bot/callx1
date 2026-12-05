package com.callx.app.pdf;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

/**
 * Viewer ke vertical page list. Heights pehle se pata hain; bitmap background me aate hain.
 *  - quality badalne par sirf visible pages hi-res par rebind hote hain (purana bitmap tab tak dikhta hai)
 *  - recycled/stale holders ke render tasks shuru hote hi skip ho jaate hain (token check)
 *  - bitmap aane ke baad white background hat jaata hai (overdraw kam)
 */
public final class PdfPagesAdapter extends RecyclerView.Adapter<PdfPagesAdapter.VH> {

    private final PdfPageSource src;
    private int widthPx;
    private volatile int quality = 1;     // 1 normal, 2 zoomed-in (sharp)
    private volatile int rotation;
    private volatile int focusPage;       // jo page abhi dikh raha hai
    private RecyclerView attached;

    public PdfPagesAdapter(PdfPageSource src, int widthPx) {
        this.src = src;
        this.widthPx = widthPx;
        setHasStableIds(true);
    }

    public int getRotation() { return rotation; }
    public int getQuality() { return quality; }
    public void setFocusPage(int p) { focusPage = p; }

    public void setRotation(int deg) {
        rotation = ((deg % 360) + 360) % 360;
        notifyDataSetChanged();                       // heights badalti hain
    }

    /** Sirf visible pages ko naye quality par laao; baaki agle bind par. Purana bitmap dikhta rehta hai. */
    public void setQuality(int q) {
        if (q == quality) return;
        quality = q;
        if (attached == null) return;
        for (int i = 0; i < attached.getChildCount(); i++) {
            RecyclerView.ViewHolder vh = attached.getChildViewHolder(attached.getChildAt(i));
            int pos = vh.getBindingAdapterPosition();
            if (vh instanceof VH && pos >= 0) load((VH) vh, pos, true);
        }
    }

    @Override public void onAttachedToRecyclerView(@NonNull RecyclerView rv) { attached = rv; }
    @Override public void onDetachedFromRecyclerView(@NonNull RecyclerView rv) { if (attached == rv) attached = null; }
    @Override public long getItemId(int position) { return position; }
    @Override public int getItemCount() { return src.getPageCount(); }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ImageView iv = new ImageView(parent.getContext());
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        iv.setBackgroundColor(Color.WHITE);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100);
        int m = Math.round(parent.getResources().getDisplayMetrics().density * 4);
        lp.setMargins(0, m, 0, m);
        iv.setLayoutParams(lp);
        return new VH(iv);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        ViewGroup.LayoutParams lp = h.iv.getLayoutParams();
        int hgt = Math.round(Math.max(1, widthPx) * src.ratio(position, rotation));
        if (lp.height != hgt) { lp.height = hgt; h.iv.setLayoutParams(lp); }
        load(h, position, false);
    }

    private void show(VH h, Bitmap bm) {
        if (h.shown == bm) return;
        Bitmap old = h.shown;
        h.shown = bm;
        src.acquire(bm);
        h.iv.setImageBitmap(bm);
        if (bm != null) h.iv.setBackground(null); else h.iv.setBackgroundColor(Color.WHITE);
        src.release(old);
    }

    private void load(final VH h, final int position, boolean keepCurrent) {
        final int renderW = Math.max(1, widthPx * quality);
        final int rot = rotation;
        final int myToken = ++h.token;
        Bitmap hit = src.peek(position, renderW, rot);
        if (hit != null) { show(h, hit); return; }
        if (!keepCurrent) {
            // koi kam-quality bitmap cache me ho to wahi dikha do jab tak sharp wala aaye
            Bitmap low = quality > 1 ? src.peek(position, Math.max(1, widthPx), rot) : null;
            show(h, low);
        }
        PdfExec.RENDER.execute(() -> {
            if (h.token != myToken || Math.abs(position - focusPage) > 4) return;   // stale / bahut door
            final Bitmap bm = src.render(position, renderW, rot);
            if (bm == null) return;
            PdfExec.postMain(() -> { if (h.token == myToken) show(h, bm); });
            // agle/pichhle page ko garam rakho — sirf tab jab abhi bhi paas ho
            int next = Math.min(src.getPageCount() - 1, position + 1);
            if (h.token == myToken && Math.abs(next - focusPage) <= 2) src.render(next, renderW, rot);
            if (position > 0 && h.token == myToken && Math.abs(position - 1 - focusPage) <= 2) src.render(position - 1, renderW, rot);
        });
    }

    @Override
    public void onViewRecycled(@NonNull VH h) {
        h.token++;
        show(h, null);
    }

    static final class VH extends RecyclerView.ViewHolder {
        final ImageView iv;
        volatile int token;
        Bitmap shown;
        VH(ImageView v) { super(v); iv = v; }
    }
}
