package com.callx.app.pdf;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import com.callx.app.chat.R;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Compress PDF: Low / Medium / High, estimated size, real image recompress (pdfbox). */
public class PdfCompressActivity extends PdfBaseActivity {

    public static final String EXTRA_INPUT = "pdf_input";

    private Uri input;
    private long inputSize;
    private int level = 1;
    private PdfEngine.ImageScan scan;
    private TextView estimate, note;
    private View[] segs;

    private final ActivityResultLauncher<String[]> picker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), u -> { if (u != null) setInput(u); });

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_pdf_compress);
        initChrome(R.string.pdf_compress_title);
        estimate = findViewById(R.id.pdf_estimate);
        note = findViewById(R.id.pdf_compress_note);
        segs = new View[]{findViewById(R.id.pdf_lvl_low), findViewById(R.id.pdf_lvl_med), findViewById(R.id.pdf_lvl_high)};
        for (int i = 0; i < segs.length; i++) {
            final int lv = i;
            segs[i].setOnClickListener(v -> { level = lv; setSelectedLevel(lv, segs); updateEstimate(); });
        }
        setSelectedLevel(level, segs);
        View.OnClickListener pick = v -> picker.launch(new String[]{PdfUtils.MIME_PDF});
        findViewById(R.id.pdf_pick_card).setOnClickListener(pick);
        findViewById(R.id.pdf_file_change).setOnClickListener(pick);
        primaryBtn.setOnClickListener(v -> run());

        String in = getIntent().getStringExtra(EXTRA_INPUT);
        if (in != null) setInput(Uri.parse(in));
    }

    private void setInput(final Uri u) {
        input = u;
        inputSize = PdfUtils.size(this, u);
        bindFileCard(u);
        scan = null;
        estimate.setText(R.string.pdf_dash);
        note.setText("");
        primaryBtn.setEnabled(false);
        final Context app = getApplicationContext();
        PdfExec.IO.execute(() -> {
            final PdfEngine.ImageScan s = PdfEngine.scanImages(app, u);
            PdfExec.postMain(() -> {
                if (isFinishing() || u != input) return;
                scan = s;
                primaryBtn.setEnabled(true);
                updateEstimate();
            });
        });
    }

    private void updateEstimate() {
        if (input == null || scan == null) return;
        if (scan.imageCount == 0) {
            estimate.setText(PdfUtils.human(inputSize));
            note.setText(R.string.pdf_no_images_note);
            return;
        }
        long est = PdfEngine.estimateCompressed(inputSize, scan, level);
        int pct = inputSize > 0 ? Math.max(0, Math.round((1f - est / (float) inputSize) * 100f)) : 0;
        estimate.setText(String.format(Locale.US, "≈ %s (↓ %d%%)", PdfUtils.human(est), pct));
        note.setText(getResources().getQuantityString(R.plurals.pdf_compress_scan, scan.imageCount, scan.imageCount));
    }

    private void run() {
        if (input == null || isBusy()) return;
        final Context app = getApplicationContext();
        final Uri in = input;
        final int lv = level;
        setBusy(true);
        primaryBtn.setEnabled(false);
        PdfExec.IO.execute(() -> {
            File out = null;
            String err = null;
            try { out = PdfEngine.compress(app, in, lv, this::postProgress); }
            catch (PdfEngine.PdfException e) { err = e.getMessage(); }
            final File res = out;
            final String msg = err;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                setBusy(false);
                primaryBtn.setEnabled(true);
                if (res == null) { toast(msg != null ? msg : getString(R.string.pdf_op_failed)); return; }
                if (inputSize > 0 && res.length() >= inputSize) {
                    //noinspection ResultOfMethodCallIgnored
                    res.delete();
                    toast(R.string.pdf_no_reduction);
                    return;
                }
                List<File> l = new ArrayList<>();
                l.add(res);
                showResult(l);
            });
        });
    }
}
