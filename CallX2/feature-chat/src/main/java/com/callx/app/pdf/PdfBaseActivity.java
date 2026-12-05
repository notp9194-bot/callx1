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
        root.setBackgroundColor(ContextCompat.getColor(this, R.color.pdf_bg));
        int pad = dp(20);
        root.setPadding(0, pad, 0, dp(12));

        ImageView ok = new ImageView(this);
        ok.setImageResource(R.drawable.ic_check_circle);
        ok.setColorFilter(ContextCompat.getColor(this, R.color.pdf_accent));
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        okLp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        root.addView(ok, okLp);

        TextView title = text(getString(R.string.pdf_done), 18, true, R.color.pdf_text);
        title.setGravity(android.view.Gravity.CENTER);
        title.setPadding(pad, dp(8), pad, 0);
        root.addView(title);

        String sub = files.size() == 1
                ? files.get(0).getName() + " • " + PdfUtils.human(total)
                : getResources().getQuantityString(R.plurals.pdf_files_created, files.size(), files.size()) + " • " + PdfUtils.human(total);
        TextView st = text(sub, 13, false, R.color.pdf_text_dim);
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

    private int rowBgRes = -1;
    private int rowTextColor;

    /**
     * Menu / result sheet ki row. XML inflate nahi — seedha views (9 rows ka parse+inflate bach jaata hai),
     * ripple background ek baar resolve karke reuse.
     */
    protected final void addRow(ViewGroup parent, @DrawableRes int icon, @StringRes int label, Runnable click) {
        if (rowBgRes == -1) {
            android.util.TypedValue tv = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
            rowBgRes = tv.resourceId;
            rowTextColor = ContextCompat.getColor(this, R.color.pdf_text);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), 0, dp(20), 0);
        if (rowBgRes != 0) row.setBackgroundResource(rowBgRes);

        ImageView ic = new ImageView(this);
        ic.setImageResource(icon);
        ic.setColorFilter(rowTextColor);
        row.addView(ic, new LinearLayout.LayoutParams(dp(22), dp(22)));

        TextView tx = new TextView(this);
        tx.setText(label);
        tx.setTextColor(rowTextColor);
        tx.setTextSize(16);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(18));
        row.addView(tx, tlp);

        row.setOnClickListener(v -> click.run());
        parent.addView(row, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
    }

    protected final void setSelectedLevel(int selected, View... segs) {
        for (int i = 0; i < segs.length; i++) segs[i].setSelected(i == selected);
        for (int i = 0; i < segs.length; i++) {
            if (segs[i] instanceof TextView) {
                ((TextView) segs[i]).setTextColor(ContextCompat.getColor(this,
                        i == selected ? R.color.pdf_on_accent : R.color.pdf_text));
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
    }
}
