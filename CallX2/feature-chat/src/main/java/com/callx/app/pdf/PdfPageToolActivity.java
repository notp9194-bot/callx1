package com.callx.app.pdf;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

import java.io.File;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Ek screen, 6 tools: Split / Extract pages / Rotate / Reorder pages / Watermark / Password.
 * Page-based tools (extract/rotate/reorder) ke liye thumbnail grid; baaki ke liye chhota form.
 */
public class PdfPageToolActivity extends PdfBaseActivity {

    public static final String EXTRA_MODE = "pdf_mode";
    public static final String SPLIT = "split", EXTRACT = "extract", ROTATE = "rotate",
            REORDER = "reorder", WATERMARK = "watermark", PROTECT = "protect";

    private static final int THUMB_W = 240;

    private String mode;
    private Uri input;
    private PdfPageSource src;
    private ThumbAdapter thumbs;
    private RecyclerView grid;
    private View form, rotateRow;
    private EditText in1, in2;
    private TextView hint;
    private int degrees = 90;

    private final ActivityResultLauncher<String[]> picker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), u -> { if (u != null) setInput(u); });

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_pdf_page_tool);
        mode = getIntent().getStringExtra(EXTRA_MODE);
        if (mode == null) mode = SPLIT;
        initChrome(titleFor(mode));

        grid = findViewById(R.id.pdf_grid);
        form = findViewById(R.id.pdf_form);
        rotateRow = findViewById(R.id.pdf_rotate_row);
        in1 = findViewById(R.id.pdf_input1);
        in2 = findViewById(R.id.pdf_input2);
        hint = findViewById(R.id.pdf_tool_hint);
        hint.setText(hintFor(mode));

        View.OnClickListener pick = v -> picker.launch(new String[]{PdfUtils.MIME_PDF});
        findViewById(R.id.pdf_pick_card).setOnClickListener(pick);
        findViewById(R.id.pdf_file_change).setOnClickListener(pick);

        TextView btn = (TextView) primaryBtn;
        btn.setText(buttonFor(mode));
        btn.setOnClickListener(v -> run());

        switch (mode) {
            case SPLIT:
                form.setVisibility(View.VISIBLE);
                in1.setHint(R.string.pdf_pages_per_file);
                in1.setInputType(InputType.TYPE_CLASS_NUMBER);
                in1.setText("1");
                break;
            case WATERMARK:
                form.setVisibility(View.VISIBLE);
                in1.setHint(R.string.pdf_watermark_text);
                break;
            case PROTECT:
                form.setVisibility(View.VISIBLE);
                in1.setHint(R.string.pdf_set_password);
                in1.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                in2.setVisibility(View.VISIBLE);
                in2.setHint(R.string.pdf_confirm_password);
                in2.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                break;
            case ROTATE:
                rotateRow.setVisibility(View.VISIBLE);
                final View[] segs = {findViewById(R.id.pdf_rot_90), findViewById(R.id.pdf_rot_180), findViewById(R.id.pdf_rot_270)};
                final int[] deg = {90, 180, 270};
                for (int i = 0; i < segs.length; i++) {
                    final int k = i;
                    segs[i].setOnClickListener(v -> { degrees = deg[k]; setSelectedLevel(k, segs); });
                }
                setSelectedLevel(0, segs);
                break;
            default: break;
        }
        setBtn(false);
    }

    private boolean gridMode() { return EXTRACT.equals(mode) || ROTATE.equals(mode) || REORDER.equals(mode); }

    private void setInput(final Uri u) {
        input = u;
        bindFileCard(u);
        PdfUtils.addRecent(this, u, PdfUtils.name(this, u), PdfUtils.size(this, u));
        if (!gridMode()) { setBtn(true); return; }
        setBtn(false);
        final Context app = getApplicationContext();
        PdfExec.IO.execute(() -> {
            PdfPageSource s = null;
            try { s = new PdfPageSource(app, u); } catch (Throwable ignored) {}
            final PdfPageSource ready = s;
            PdfExec.postMain(() -> {
                if (isFinishing() || isDestroyed() || u != input) { if (ready != null) PdfExec.RENDER.execute(ready::close); return; }
                if (ready == null) { toast(R.string.pdf_open_failed); return; }
                if (src != null) { final PdfPageSource old = src; PdfExec.RENDER.execute(old::close); }
                src = ready;
                showGrid();
            });
        });
    }

    private void showGrid() {
        int span = 3;
        grid.setVisibility(View.VISIBLE);
        grid.setLayoutManager(new GridLayoutManager(this, span));
        grid.setHasFixedSize(true);
        grid.setItemAnimator(null);
        thumbs = new ThumbAdapter(src.getPageCount(), !REORDER.equals(mode));
        grid.setAdapter(thumbs);
        if (REORDER.equals(mode)) {
            new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(
                    ItemTouchHelper.UP | ItemTouchHelper.DOWN | ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT, 0) {
                @Override public boolean onMove(@NonNull RecyclerView r, @NonNull RecyclerView.ViewHolder f,
                                                @NonNull RecyclerView.ViewHolder t) {
                    int a = f.getBindingAdapterPosition(), c = t.getBindingAdapterPosition();
                    if (a < 0 || c < 0) return false;
                    Collections.swap(thumbs.order, a, c);
                    thumbs.notifyItemMoved(a, c);
                    return true;
                }
                @Override public void onSwiped(@NonNull RecyclerView.ViewHolder vh, int d) {}
            }).attachToRecyclerView(grid);
        }
        setBtn(true);
    }

    // ── run ──────────────────────────────────────────────────────────────
    private interface Job { List<File> call() throws PdfEngine.PdfException; }

    private void run() {
        if (input == null || isBusy()) return;
        final Context app = getApplicationContext();
        final Uri u = input;
        Job job;
        switch (mode) {
            case SPLIT: {
                int n = 1;
                try { n = Integer.parseInt(in1.getText().toString().trim()); } catch (NumberFormatException ignored) {}
                final int per = Math.max(1, n);
                job = () -> PdfEngine.split(app, u, per, this::postProgress);
                break;
            }
            case EXTRACT: {
                final List<Integer> pages = new ArrayList<>();
                for (int p : thumbs.order) if (thumbs.sel.get(p)) pages.add(p);
                if (pages.isEmpty()) { toast(R.string.pdf_select_pages); return; }
                job = () -> single(PdfEngine.pick(app, u, pages, "_extract"));
                break;
            }
            case REORDER: {
                final List<Integer> order = new ArrayList<>(thumbs.order);
                job = () -> single(PdfEngine.pick(app, u, order, "_reordered"));
                break;
            }
            case ROTATE: {
                final Set<Integer> pages = new HashSet<>();
                for (int p = 0; p < thumbs.getItemCount(); p++) if (thumbs.sel.get(p)) pages.add(p);
                final int deg = degrees;
                job = () -> single(PdfEngine.rotate(app, u, pages, deg));
                break;
            }
            case WATERMARK: {
                final String text = in1.getText().toString().trim();
                if (text.isEmpty()) { toast(R.string.pdf_watermark_text); return; }
                job = () -> single(PdfEngine.watermark(app, u, text, this::postProgress));
                break;
            }
            default: { // PROTECT
                final String p1 = in1.getText().toString(), p2 = in2.getText().toString();
                if (p1.length() < 4) { toast(R.string.pdf_password_short); return; }
                if (!p1.equals(p2)) { toast(R.string.pdf_password_mismatch); return; }
                job = () -> single(PdfEngine.protect(app, u, p1));
            }
        }
        final Job fjob = job;
        setBusy(true);
        setBtn(false);
        PdfExec.IO.execute(() -> {
            List<File> out = null;
            String err = null;
            try { out = fjob.call(); } catch (PdfEngine.PdfException e) { err = e.getMessage(); }
            final List<File> res = out;
            final String msg = err;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                setBusy(false);
                setBtn(true);
                if (res == null || res.isEmpty()) { toast(msg != null ? msg : getString(R.string.pdf_op_failed)); return; }
                showResult(res);
            });
        });
    }

    private static List<File> single(File f) {
        List<File> l = new ArrayList<>();
        l.add(f);
        return l;
    }

    // ── strings per mode ─────────────────────────────────────────────────
    @StringRes private static int titleFor(String m) {
        switch (m) {
            case EXTRACT:   return R.string.pdf_extract_title;
            case ROTATE:    return R.string.pdf_rotate_title;
            case REORDER:   return R.string.pdf_reorder_title;
            case WATERMARK: return R.string.pdf_watermark_title;
            case PROTECT:   return R.string.pdf_protect_title;
            default:        return R.string.pdf_split_title;
        }
    }

    @StringRes private static int hintFor(String m) {
        switch (m) {
            case EXTRACT:   return R.string.pdf_extract_hint;
            case ROTATE:    return R.string.pdf_rotate_hint;
            case REORDER:   return R.string.pdf_reorder_hint;
            case WATERMARK: return R.string.pdf_watermark_hint;
            case PROTECT:   return R.string.pdf_protect_hint;
            default:        return R.string.pdf_split_hint;
        }
    }

    @StringRes private static int buttonFor(String m) {
        switch (m) {
            case EXTRACT:   return R.string.pdf_extract_btn;
            case ROTATE:    return R.string.pdf_rotate_btn;
            case REORDER:   return R.string.pdf_reorder_btn;
            case WATERMARK: return R.string.pdf_watermark_btn;
            case PROTECT:   return R.string.pdf_protect_btn;
            default:        return R.string.pdf_split_btn;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (src != null) { final PdfPageSource s = src; src = null; PdfExec.RENDER.execute(s::close); }
    }

    // ── thumbnail grid ───────────────────────────────────────────────────
    private final class ThumbAdapter extends RecyclerView.Adapter<ThumbAdapter.VH> {
        final List<Integer> order = new ArrayList<>();
        final BitSet sel = new BitSet();
        final boolean selectable;

        ThumbAdapter(int n, boolean selectable) {
            this.selectable = selectable;
            for (int i = 0; i < n; i++) order.add(i);
            setHasStableIds(true);
        }

        @Override public long getItemId(int pos) { return order.get(pos); }
        @Override public int getItemCount() { return order.size(); }

        @NonNull @Override public VH onCreateViewHolder(@NonNull ViewGroup p, int t) {
            return new VH(LayoutInflater.from(p.getContext()).inflate(R.layout.item_pdf_page_thumb, p, false));
        }

        @Override public void onBindViewHolder(@NonNull VH h, int pos) {
            final int page = order.get(pos);
            h.num.setText(String.valueOf(pos + 1));
            h.img.setBackgroundResource(selectable && sel.get(page) ? R.drawable.bg_media_edit_thumb_selected : R.drawable.bg_trim_subcard);
            h.token++;
            final int tk = h.token;
            Bitmap hit = src != null ? src.peek(page, THUMB_W, 0) : null;
            if (hit != null) h.setBmp(src, hit);
            else {
                h.setBmp(src, null);
                final PdfPageSource s = src;
                PdfExec.RENDER.execute(() -> {
                    if (s == null) return;
                    final Bitmap bm = s.thumb(page, THUMB_W);
                    if (bm != null) PdfExec.postMain(() -> { if (h.token == tk) h.setBmp(s, bm); });
                });
            }
            h.itemView.setOnClickListener(v -> {
                if (!selectable) return;
                int p = h.getBindingAdapterPosition();
                if (p < 0) return;
                int pg = order.get(p);
                sel.flip(pg);
                notifyItemChanged(p);
            });
        }

        @Override public void onViewRecycled(@NonNull VH h) { h.token++; h.setBmp(src, null); }

        final class VH extends RecyclerView.ViewHolder {
            final ImageView img;
            final TextView num;
            int token;
            Bitmap shown;
            void setBmp(PdfPageSource s, Bitmap b) {
                if (s == null || shown == b) { if (shown == b) return; }
                Bitmap old = shown;
                shown = b;
                if (s != null) s.acquire(b);
                img.setImageBitmap(b);
                if (s != null) s.release(old);
            }
            VH(View v) {
                super(v);
                img = v.findViewById(R.id.pdf_thumb_img);
                num = v.findViewById(R.id.pdf_thumb_num);
            }
        }
    }
}
