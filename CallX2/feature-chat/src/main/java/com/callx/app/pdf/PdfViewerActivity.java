package com.callx.app.pdf;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.MessageQueue;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintManager;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen PDF reader. PdfRenderer + pooled RecyclerView, GPU pinch-zoom (ZoomLayout),
 * page badge, zoom bar, action menu (share / download / print / compress / convert / merge /
 * rename / delete / properties).
 */
public class PdfViewerActivity extends PdfBaseActivity {

    private static final String EXTRA_URI = "pdf_uri";
    private static final String EXTRA_NAME = "pdf_name";
    private static final String EXTRA_RO = "pdf_read_only";

    public static void start(Context c, Uri uri, String name, boolean readOnly, boolean chatMode) {
        Intent i = new Intent(c, PdfViewerActivity.class);
        i.putExtra(EXTRA_URI, uri.toString());
        i.putExtra(EXTRA_NAME, name);
        i.putExtra(EXTRA_RO, readOnly);
        i.putExtra(PdfUtils.EXTRA_CHAT_MODE, chatMode);
        if (!(c instanceof android.app.Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(i);
    }

    private Uri uri;
    private String name;
    private boolean readOnly;
    private PdfPageSource src;
    private PdfPagesAdapter adapter;
    private RecyclerView rv;
    private ZoomLayout zoom;
    private LinearLayoutManager lm;
    private TextView badge, zoomPct, fileMeta, fileName;
    private View card, zoomBar;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean closed;

    // badge: scroll ke har pixel par kaam nahi — sirf page badalne par text; hide ke liye ek hi timer
    private static final long BADGE_HIDE_MS = 1400;
    private int lastBadgePos = -1;
    private long lastScrollMs;
    private boolean hideScheduled;
    private String pageSuffix = "";
    private final Runnable hideCheck = new Runnable() {
        @Override public void run() {
            hideScheduled = false;
            long idle = SystemClock.uptimeMillis() - lastScrollMs;
            if (idle >= BADGE_HIDE_MS) { if (badge != null) badge.setVisibility(View.GONE); }
            else { hideScheduled = true; ui.postDelayed(this, BADGE_HIDE_MS - idle); }
        }
    };

    // zoom % text sirf tab set ho jab percent badle
    private int lastPct = -1;

    // menu sheet ek baar bana ke reuse (tap par rows inflate nahi)
    private BottomSheetDialog menuSheet;
    private boolean menuSheetReadOnly;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_pdf_viewer);
        initChrome(R.string.pdf_viewer_title);
        uri = Uri.parse(getIntent().getStringExtra(EXTRA_URI));
        name = getIntent().getStringExtra(EXTRA_NAME);
        readOnly = getIntent().getBooleanExtra(EXTRA_RO, false);
        if (name == null || name.isEmpty()) name = PdfUtils.name(this, uri);

        rv = findViewById(R.id.pdf_pages);
        zoom = findViewById(R.id.pdf_zoom);
        badge = findViewById(R.id.pdf_page_badge);
        zoomPct = findViewById(R.id.pdf_zoom_pct);
        fileMeta = findViewById(R.id.pdf_file_meta);
        fileName = findViewById(R.id.pdf_file_name);
        card = findViewById(R.id.pdf_viewer_card);
        zoomBar = findViewById(R.id.pdf_zoom_bar);

        fileName.setText(name);
        long sz = PdfUtils.size(this, uri);
        fileMeta.setText(sz > 0 ? PdfUtils.human(sz) : "");

        ImageView more = findViewById(R.id.pdf_action);
        more.setImageResource(R.drawable.ic_more_vert);
        more.setVisibility(View.VISIBLE);
        more.setOnClickListener(v -> showMenu());
        findViewById(R.id.pdf_btn_download).setOnClickListener(v -> download());
        findViewById(R.id.pdf_btn_share).setOnClickListener(v -> share());
        findViewById(R.id.pdf_zoom_in).setOnClickListener(v -> zoom.zoomBy(1.25f));
        findViewById(R.id.pdf_zoom_out).setOnClickListener(v -> zoom.zoomBy(0.8f));
        zoomPct.setOnClickListener(v -> zoom.reset());
        findViewById(R.id.pdf_rotate_view).setOnClickListener(v -> {
            if (adapter != null) adapter.setRotation(adapter.getRotation() + 90);
        });
        findViewById(R.id.pdf_goto).setOnClickListener(v -> askGoTo());

        zoom.setListener(new ZoomLayout.Listener() {
            @Override public void onZoom(float scale, boolean settled) {
                int pct = Math.round(scale * 100);
                if (pct != lastPct) { lastPct = pct; zoomPct.setText(pct + "%"); }
                if (settled && adapter != null) adapter.setQuality(scale > 1.3f ? 2 : 1);
            }
            @Override public void onSingleTap() {
                boolean show = card.getVisibility() != View.VISIBLE;
                card.setVisibility(show ? View.VISIBLE : View.GONE);
                zoomBar.setVisibility(show ? View.VISIBLE : View.GONE);
            }
        });

        openSource(uri);
    }

    // ── open ─────────────────────────────────────────────────────────────
    private void openSource(final Uri target) {
        final Context app = getApplicationContext();
        findViewById(R.id.pdf_progress).setVisibility(View.VISIBLE);
        PdfExec.IO.execute(() -> {
            PdfPageSource s = null;
            Throwable err = null;
            try {
                s = new PdfPageSource(app, target, true);   // lazy sizes + bitmap pool
            } catch (Throwable t) {
                err = t;
            }
            final PdfPageSource ready = s;
            final Throwable failure = err;
            PdfExec.postMain(() -> {
                if (isFinishing() || isDestroyed()) { if (ready != null) ready.close(); return; }
                findViewById(R.id.pdf_progress).setVisibility(View.GONE);
                if (ready != null) { onOpened(ready); return; }
                if (failure instanceof PdfPageSource.PasswordRequiredException) askPassword(target, false);
                else { toast(R.string.pdf_open_failed); finish(); }
            });
        });
    }

    private void onOpened(PdfPageSource s) {
        if (adapter != null) adapter.destroy();
        if (src != null) { final PdfPageSource old = src; PdfExec.RENDER.execute(old::close); }
        src = s;
        lastBadgePos = -1;
        int w = Math.max(1, getResources().getDisplayMetrics().widthPixels);
        adapter = new PdfPagesAdapter(s, w);
        lm = new LinearLayoutManager(this);
        rv.setLayoutManager(lm);
        rv.setItemViewCacheSize(3);
        rv.getRecycledViewPool().setMaxRecycledViews(0, 6);
        rv.setHasFixedSize(true);
        rv.setItemAnimator(null);
        rv.setAdapter(adapter);
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(RecyclerView r, int dx, int dy) { updateBadge(); }
        });
        final PdfPagesAdapter ad = adapter;
        s.scanSizesAsync((start, count) -> { if (adapter == ad) ad.onSizesChanged(start, count); });

        final long sz = s.file.length();                    // local copy ka size = original ka size (stat, binder nahi)
        final int pc = s.getPageCount();
        pageSuffix = " / " + pc;
        fileMeta.setText((sz > 0 ? PdfUtils.human(sz) + " \u2022 " : "")
                + getResources().getQuantityString(R.plurals.pdf_pages, pc, pc));
        badge.setText("1" + pageSuffix);
        final Context app = getApplicationContext();
        final Uri ru = uri;
        final String rn = name;
        PdfExec.IO.execute(() -> PdfUtils.addRecent(app, ru, rn, sz));   // SharedPreferences main thread par nahi
        rv.post(this::updateBadge);
        // menu sheet idle me pehle se bana lo — tap par sirf show()
        Looper.myQueue().addIdleHandler(new MessageQueue.IdleHandler() {
            @Override public boolean queueIdle() {
                if (!isFinishing() && !isDestroyed() && src != null) ensureMenuSheet();
                return false;
            }
        });
    }

    private void updateBadge() {
        if (src == null || badge == null || lm == null) return;
        View c = rv.findChildViewUnder(rv.getWidth() / 2f, rv.getHeight() / 2f);
        int pos = c != null ? rv.getChildAdapterPosition(c) : lm.findFirstVisibleItemPosition();
        if (pos < 0) return;
        lastScrollMs = SystemClock.uptimeMillis();
        if (pos != lastBadgePos) {                          // page badla tabhi text / focus
            lastBadgePos = pos;
            adapter.setFocusPage(pos);
            badge.setText((pos + 1) + pageSuffix);
        }
        if (badge.getVisibility() != View.VISIBLE) badge.setVisibility(View.VISIBLE);
        if (!hideScheduled) { hideScheduled = true; ui.postDelayed(hideCheck, BADGE_HIDE_MS); }
    }

    private void askGoTo() {
        if (src == null) return;
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setHint("1 - " + src.getPageCount());
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(et);
        new AlertDialog.Builder(this).setTitle(R.string.pdf_go_to_page).setView(box)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        int p = Integer.parseInt(et.getText().toString().trim());
                        p = Math.max(1, Math.min(src.getPageCount(), p));
                        lm.scrollToPositionWithOffset(p - 1, 0);
                    } catch (NumberFormatException ignored) {}
                })
                .setNegativeButton(R.string.pdf_cancel, null).show();
    }

    // ── password ─────────────────────────────────────────────────────────
    private void askPassword(final Uri target, boolean wrong) {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        et.setHint(R.string.pdf_password);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(et);
        new AlertDialog.Builder(this)
                .setTitle(wrong ? R.string.pdf_wrong_password : R.string.pdf_password_required)
                .setView(box).setCancelable(false)
                .setPositiveButton(android.R.string.ok, (d, w) -> unlockAndOpen(target, et.getText().toString()))
                .setNegativeButton(R.string.pdf_cancel, (d, w) -> finish()).show();
    }

    private void unlockAndOpen(final Uri target, final String pw) {
        final Context app = getApplicationContext();
        findViewById(R.id.pdf_progress).setVisibility(View.VISIBLE);
        PdfExec.IO.execute(() -> {
            File f = null;
            boolean needPw = false;
            try { f = PdfEngine.unlock(app, target, pw); }
            catch (PdfEngine.PdfException e) { needPw = e.passwordNeeded; }
            final File out = f;
            final boolean again = needPw;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                findViewById(R.id.pdf_progress).setVisibility(View.GONE);
                if (out != null) { uri = PdfUtils.fileUri(this, out); readOnly = true; openSource(uri); }
                else if (again) askPassword(target, true);
                else { toast(R.string.pdf_open_failed); finish(); }
            });
        });
    }

    // ── actions ──────────────────────────────────────────────────────────
    private Uri shareUri() {
        if (src != null) {
            try { return PdfUtils.fileUri(this, src.file); } catch (IllegalArgumentException ignored) {}
        }
        return uri;
    }

    private void share() {
        List<Uri> l = new ArrayList<>();
        l.add(shareUri());
        startActivity(PdfUtils.shareIntent(this, l));
    }

    private void download() {
        if (src == null) return;
        final File f = src.file;
        final String n = name;
        final Context app = getApplicationContext();
        PdfExec.IO.execute(() -> {
            boolean ok;
            try { PdfUtils.saveToDownloads(app, f, n); ok = true; } catch (Throwable t) { ok = false; }
            final boolean res = ok;
            PdfExec.postMain(() -> { if (!isFinishing()) toast(res ? R.string.pdf_saved_downloads : R.string.pdf_save_failed); });
        });
    }

    private void print() {
        if (src == null) return;
        PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
        if (pm == null) return;
        pm.print(name, new FilePrintAdapter(src.file, name), new PrintAttributes.Builder().build());
    }

    private void showMenu() {
        if (src == null) return;
        ensureMenuSheet();
        menuSheet.show();
    }

    private void ensureMenuSheet() {
        if (menuSheet != null && menuSheetReadOnly == readOnly) return;
        if (menuSheet != null) menuSheet.dismiss();
        menuSheetReadOnly = readOnly;
        final BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ContextCompat.getColor(this, R.color.pdf_bg));
        root.setPadding(0, dp(8), 0, dp(12));

        addRow(root, R.drawable.ic_share_reel, R.string.pdf_share_pdf, () -> { sheet.dismiss(); share(); });
        addRow(root, R.drawable.ic_media_edit_download, R.string.pdf_download, () -> { sheet.dismiss(); download(); });
        addRow(root, R.drawable.ic_file, R.string.pdf_print, () -> { sheet.dismiss(); print(); });
        addRow(root, R.drawable.ic_media_edit_adjust, R.string.pdf_compress_pdf, () -> {
            sheet.dismiss();
            startActivity(withChat(new Intent(this, PdfCompressActivity.class)
                    .putExtra(PdfCompressActivity.EXTRA_INPUT, shareUri().toString())));
        });
        addRow(root, R.drawable.ic_gallery, R.string.pdf_convert_to_image, () -> { sheet.dismiss(); exportImages(); });
        addRow(root, R.drawable.ic_post_add, R.string.pdf_merge_pdf, () -> {
            sheet.dismiss();
            startActivity(withChat(new Intent(this, PdfMergeActivity.class)
                    .putExtra(PdfMergeActivity.EXTRA_INPUT, shareUri().toString())));
        });
        if (!readOnly) {
            addRow(root, R.drawable.ic_edit, R.string.pdf_rename, () -> { sheet.dismiss(); rename(); });
            addRow(root, R.drawable.ic_delete, R.string.pdf_delete, () -> { sheet.dismiss(); confirmDelete(); });
        }
        addRow(root, R.drawable.ic_info, R.string.pdf_properties, () -> { sheet.dismiss(); properties(); });

        TextView cancel = new TextView(this);
        cancel.setText(R.string.pdf_cancel);
        cancel.setGravity(android.view.Gravity.CENTER);
        cancel.setTextColor(ContextCompat.getColor(this, R.color.pdf_on_accent));
        cancel.setTextSize(16);
        cancel.setTypeface(cancel.getTypeface(), android.graphics.Typeface.BOLD);
        cancel.setBackgroundResource(R.drawable.bg_pdf_btn);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        lp.setMargins(dp(16), dp(10), dp(16), 0);
        cancel.setOnClickListener(v -> sheet.dismiss());
        root.addView(cancel, lp);

        sheet.setContentView(root);
        menuSheet = sheet;
    }

    private void exportImages() {
        if (src == null) return;
        final Uri target = Uri.fromFile(src.file);
        final Context app = getApplicationContext();
        toast(R.string.pdf_converting);
        PdfExec.IO.execute(() -> {
            int n = -1;
            try { n = PdfEngine.exportImages(app, target, null); } catch (PdfEngine.PdfException ignored) {}
            final int saved = n;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                if (saved > 0) toast(getString(R.string.pdf_images_saved, saved));
                else toast(R.string.pdf_save_failed);
            });
        });
    }

    private void rename() {
        final EditText et = new EditText(this);
        et.setText(PdfUtils.stripExt(name));
        et.selectAll();
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(et);
        new AlertDialog.Builder(this).setTitle(R.string.pdf_rename).setView(box)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String nn = PdfUtils.safeName(et.getText().toString()) + ".pdf";
                    doRename(nn);
                })
                .setNegativeButton(R.string.pdf_cancel, null).show();
    }

    private void doRename(String newName) {
        try {
            File local = PdfUtils.asLocalFile(this, uri);
            if (local != null && local.getParentFile() != null) {
                File dst = new File(local.getParentFile(), newName);
                if (dst.exists() || !local.renameTo(dst)) { toast(R.string.pdf_rename_failed); return; }
                uri = PdfUtils.fileUri(this, dst);
            } else if ("content".equals(uri.getScheme()) && DocumentsContract.isDocumentUri(this, uri)) {
                Uri nu = DocumentsContract.renameDocument(getContentResolver(), uri, newName);
                if (nu == null) { toast(R.string.pdf_rename_failed); return; }
                uri = nu;
            } else {
                android.content.ContentValues v = new android.content.ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, newName);
                if (getContentResolver().update(uri, v, null, null) <= 0) { toast(R.string.pdf_rename_failed); return; }
            }
            name = newName;
            fileName.setText(name);
            toast(R.string.pdf_renamed);
        } catch (Throwable t) {
            toast(R.string.pdf_rename_failed);
        }
    }

    private void confirmDelete() {
        new AlertDialog.Builder(this).setTitle(R.string.pdf_delete)
                .setMessage(getString(R.string.pdf_delete_confirm, name))
                .setPositiveButton(R.string.pdf_delete, (d, w) -> doDelete())
                .setNegativeButton(R.string.pdf_cancel, null).show();
    }

    private void doDelete() {
        boolean ok = false;
        try {
            File local = PdfUtils.asLocalFile(this, uri);
            if (local != null) ok = local.delete();
            else if ("content".equals(uri.getScheme()) && DocumentsContract.isDocumentUri(this, uri))
                ok = DocumentsContract.deleteDocument(getContentResolver(), uri);
            else ok = getContentResolver().delete(uri, null, null) > 0;
        } catch (Throwable ignored) {}
        if (ok) { toast(R.string.pdf_deleted); finish(); } else toast(R.string.pdf_delete_failed);
    }

    private void properties() {
        if (src == null) return;
        float w = src.widthPt(0) / 72f * 25.4f, h = src.heightPt(0) / 72f * 25.4f;
        long sz = PdfUtils.size(this, uri);
        String when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(new Date(src.file.lastModified()));
        String msg = getString(R.string.pdf_prop_name) + ": " + name + "\n"
                + getString(R.string.pdf_prop_size) + ": " + (sz > 0 ? PdfUtils.human(sz) : PdfUtils.human(src.file.length())) + "\n"
                + getString(R.string.pdf_prop_pages) + ": " + src.getPageCount() + "\n"
                + getString(R.string.pdf_prop_page_size) + ": " + pageSizeLabel(w, h) + "\n"
                + getString(R.string.pdf_prop_modified) + ": " + when;
        new AlertDialog.Builder(this).setTitle(R.string.pdf_properties).setMessage(msg)
                .setPositiveButton(android.R.string.ok, null).show();
    }

    private static String pageSizeLabel(float wmm, float hmm) {
        float a = Math.min(wmm, hmm), b = Math.max(wmm, hmm);
        String tag = "";
        if (Math.abs(a - 210) < 3 && Math.abs(b - 297) < 4) tag = "A4 ";
        else if (Math.abs(a - 148) < 3 && Math.abs(b - 210) < 3) tag = "A5 ";
        else if (Math.abs(a - 216) < 3 && Math.abs(b - 279) < 4) tag = "Letter ";
        return tag + String.format(Locale.US, "(%.0f × %.0f mm)", wmm, hmm);
    }

    // ── lifecycle ────────────────────────────────────────────────────────
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (src != null && level >= TRIM_MEMORY_RUNNING_LOW) src.trim();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        if (menuSheet != null) { menuSheet.dismiss(); menuSheet = null; }
        if (adapter != null) adapter.destroy();
        if (!closed && src != null) {
            closed = true;
            final PdfPageSource s = src;
            PdfExec.RENDER.execute(s::close);
        }
    }

    /** PrintManager ke liye seedha file copy karne wala adapter. */
    private static final class FilePrintAdapter extends PrintDocumentAdapter {
        private final File file;
        private final String name;
        FilePrintAdapter(File f, String n) { file = f; name = n; }

        @Override
        public void onLayout(PrintAttributes o, PrintAttributes n, CancellationSignal cs,
                             LayoutResultCallback cb, Bundle extras) {
            if (cs.isCanceled()) { cb.onLayoutCancelled(); return; }
            cb.onLayoutFinished(new PrintDocumentInfo.Builder(name)
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN).build(), true);
        }

        @Override
        public void onWrite(PageRange[] pages, ParcelFileDescriptor dest, CancellationSignal cs, WriteResultCallback cb) {
            PdfExec.IO.execute(() -> {
                try (FileInputStream in = new FileInputStream(file);
                     FileOutputStream out = new FileOutputStream(dest.getFileDescriptor())) {
                    PdfUtils.copy(in, out);
                    cb.onWriteFinished(new PageRange[]{PageRange.ALL_PAGES});
                } catch (Throwable t) {
                    cb.onWriteFailed(t.getMessage());
                }
            });
        }
    }
}
