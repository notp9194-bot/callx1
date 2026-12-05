package com.callx.app.pdf;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

/** Viewer ke vertical page list. Heights pehle se pata hain; bitmap background me aate hain. */
public final class PdfPagesAdapter extends RecyclerView.Adapter<PdfPagesAdapter.VH> {

    private final PdfPageSource src;
    private int widthPx;
    private int quality = 1;          // 1 normal, 2 zoomed-in (sharp)
    private int rotation;
    private volatile int focusPage;   // jo page abhi dikh raha hai — door ke prefetch skip

    public PdfPagesAdapter(PdfPageSource src, int widthPx) {
        this.src = src;
        this.widthPx = widthPx;
        setHasStableIds(true);
    }

    public void setWidth(int w) { if (w > 0 && w != widthPx) { widthPx = w; notifyDataSetChanged(); } }
    public int getRotation() { return rotation; }
    public void setRotation(int deg) { rotation = ((deg % 360) + 360) % 360; src.trim(); notifyDataSetChanged(); }
    public void setQuality(int q) { if (q != quality) { quality = q; notifyDataSetChanged(); } }
    public int getQuality() { return quality; }
    public void setFocusPage(int p) { focusPage = p; }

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
        iv.setTag(new int[]{-1});
        return new VH(iv);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        final ImageView iv = h.iv;
        int w = Math.max(1, widthPx);
        ViewGroup.LayoutParams lp = iv.getLayoutParams();
        int hgt = Math.round(w * src.ratio(position, rotation));
        if (lp.height != hgt) { lp.height = hgt; iv.setLayoutParams(lp); }

        final int renderW = Math.max(1, widthPx * quality);
        final int rot = rotation;
        h.token++;
        final int myToken = h.token;
        Bitmap hit = src.peek(position, renderW, rot);
        if (hit != null) { iv.setImageBitmap(hit); return; }
        iv.setImageDrawable(null);
        PdfExec.RENDER.execute(() -> {
            if (Math.abs(position - focusPage) > 4) return;                 // bahut door — skip
            final Bitmap bm = src.render(position, renderW, rot);
            if (bm == null) return;
            PdfExec.postMain(() -> { if (h.token == myToken) iv.setImageBitmap(bm); });
            // agle/pichhle page ko garam rakho (bind ke baad wale ko pehle)
            src.render(Math.min(src.getPageCount() - 1, position + 1), renderW, rot);
            if (position > 0) src.render(position - 1, renderW, rot);
        });
    }

    @Override
    public void onViewRecycled(@NonNull VH h) {
        h.token++;
        h.iv.setImageDrawable(null);
    }

    static final class VH extends RecyclerView.ViewHolder {
        final ImageView iv;
        int token;
        VH(ImageView v) { super(v); iv = v; }
    }
}
