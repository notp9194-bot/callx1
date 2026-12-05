package com.callx.app.pdf;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.DrawableRes;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Saari PDF tool screens ka common base: header, busy/progress, result sheet, chat hand-off. */
public abstract class PdfBaseActivity extends AppCompatActivity {

    protected boolean chatMode;
    protected View primaryBtn;
    protected ProgressBar progress;
    private boolean busy;

    /** setContentView ke baad bulao. */
    protected void initChrome(@StringRes int titleRes) {
        chatMode = getIntent().getBooleanExtra(PdfUtils.EXTRA_CHAT_MODE, false);
        TextView t = findViewById(R.id.pdf_title);
        if (t != null) t.setText(titleRes);
        View back = findViewById(R.id.pdf_back);
        if (back != null) back.setOnClickListener(v -> finish());
        primaryBtn = findViewById(R.id.pdf_primary_btn);
        progress = findViewById(R.id.pdf_progress);
    }

    protected final boolean isBusy() { return busy; }

    protected void setBusy(boolean b) {
        busy = b;
        if (progress != null) {
            progress.setVisibility(b ? View.VISIBLE : View.INVISIBLE);
            if (!b) { progress.setIndeterminate(false); progress.setProgress(0); }
            else { progress.setIndeterminate(true); }
        }
    }

    /** Worker thread se bhi bulao. */
    protected void postProgress(int done, int total) {
        PdfExec.postMain(() -> {
            if (progress == null || !busy || total <= 0) return;
            progress.setIndeterminate(false);
            progress.setMax(total);
            progress.setProgress(done);
        });
    }

    protected final void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    protected final void toast(@StringRes int s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    protected final Intent withChat(Intent i) {
        i.putExtra(PdfUtils.EXTRA_CHAT_MODE, chatMode);
        return i;
    }

    /** Chat me bhejne ke liye: result set karke band. */
    protected final void deliverToChat(List<Uri> uris) {
        Intent r = new Intent();
        r.putParcelableArrayListExtra(PdfUtils.EXTRA_URIS, new ArrayList<>(uris));
        setResult(Activity.RESULT_OK, r);
        finish();
    }

    protected final void bindFileCard(Uri uri) {
        TextView n = findViewById(R.id.pdf_file_name), m = findViewById(R.id.pdf_file_meta);
        if (n != null) n.setText(PdfUtils.name(this, uri));
        if (m != null) {
            long sz = PdfUtils.size(this, uri);
            m.setText(sz > 0 ? PdfUtils.human(sz) : "");
            // pages count background me
            PdfExec.IO.execute(() -> {
                int pc = PdfEngine.pageCount(getApplicationContext(), uri);
                if (pc > 0) PdfExec.postMain(() -> {
                    if (isFinishing()) return;
                    m.setText((sz > 0 ? PdfUtils.human(sz) + " • " : "") + getResources().getQuantityString(R.plurals.pdf_pages, pc, pc));
                });
            });
        }
        View pick = findViewById(R.id.pdf_pick_card), card = findViewById(R.id.pdf_file_card);
        if (pick != null) pick.setVisibility(View.GONE);
        if (card != null) card.setVisibility(View.VISIBLE);
    }

    // ═════════════════════════════════════════════════════════════════════
    // Result sheet: Open / Share / Save to Downloads / Send in chat
    // ═════════════════════════════════════════════════════════════════════
    protected final void showResult(final List<File> files) {
        final List<Uri> uris = new ArrayList<>();
        long total = 0;
        for (File f : files) {
            Uri u = PdfUtils.fileUri(this, f);
            uris.add(u);
            total += f.length();
            PdfUtils.addRecent(this, u, f.getName(), f.length());
        }
        final BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ContextCompat.getColor(this, R.color.surface_card));
        int pad = dp(20);
        root.setPadding(0, pad, 0, dp(12));

        ImageView ok = new ImageView(this);
        ok.setImageResource(R.drawable.ic_check_circle);
        ok.setColorFilter(ContextCompat.getColor(this, R.color.brand_primary));
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        okLp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        root.addView(ok, okLp);

        TextView title = text(getString(R.string.pdf_done), 18, true, R.color.text_primary);
        title.setGravity(android.view.Gravity.CENTER);
        title.setPadding(pad, dp(8), pad, 0);
        root.addView(title);

        String sub = files.size() == 1
                ? files.get(0).getName() + " • " + PdfUtils.human(total)
                : getResources().getQuantityString(R.plurals.pdf_files_created, files.size(), files.size()) + " • " + PdfUtils.human(total);
        TextView st = text(sub, 13, false, R.color.text_secondary);
        st.setGravity(android.view.Gravity.CENTER);
        st.setPadding(pad, dp(2), pad, dp(10));
        st.setMaxLines(2);
        root.addView(st);

        addRow(root, R.drawable.ic_eye, R.string.pdf_open, () -> {
            sheet.dismiss();
            PdfViewerActivity.start(this, uris.get(0), files.get(0).getName(), false, chatMode);
        });
        addRow(root, R.drawable.ic_share_reel, R.string.pdf_share, () -> {
            sheet.dismiss();
            startActivity(PdfUtils.shareIntent(this, uris));
        });
        addRow(root, R.drawable.ic_media_edit_download, R.string.pdf_save_downloads, () -> {
            sheet.dismiss();
            saveAllToDownloads(files);
        });
        if (chatMode) {
            addRow(root, R.drawable.ic_send, R.string.pdf_send_in_chat, () -> {
                sheet.dismiss();
                deliverToChat(uris);
            });
        }
        sheet.setContentView(root);
        sheet.show();
    }

    protected final void saveAllToDownloads(final List<File> files) {
        final android.content.Context app = getApplicationContext();
        PdfExec.IO.execute(() -> {
            int ok = 0;
            for (File f : files) {
                try { PdfUtils.saveToDownloads(app, f, f.getName()); ok++; } catch (Throwable ignored) {}
            }
            final int saved = ok;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                toast(saved == files.size() ? getString(R.string.pdf_saved_downloads) : getString(R.string.pdf_save_failed));
            });
        });
    }

    // ── small view helpers ───────────────────────────────────────────────
    protected final int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, int sp, boolean bold, int colorRes) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(ContextCompat.getColor(this, colorRes));
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    protected final void addRow(ViewGroup parent, @DrawableRes int icon, @StringRes int label, Runnable click) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_pdf_menu_row, parent, false);
        ((ImageView) row.findViewById(R.id.pdf_menu_icon)).setImageResource(icon);
        ((TextView) row.findViewById(R.id.pdf_menu_label)).setText(label);
        row.setOnClickListener(v -> click.run());
        parent.addView(row);
    }

    protected final void setSelectedLevel(int selected, View... segs) {
        for (int i = 0; i < segs.length; i++) {
            if (segs[i] instanceof android.widget.Checkable) ((android.widget.Checkable) segs[i]).setChecked(i == selected);
        }
    }

    /** Primary button on/off (alpha ke saath, kyunki gradient drawable me disabled state nahi hai). */
    protected final void setBtn(boolean enabled) {
        if (primaryBtn == null) return;
        primaryBtn.setEnabled(enabled);
        primaryBtn.setAlpha(enabled ? 1f : 0.45f);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
    }
}
