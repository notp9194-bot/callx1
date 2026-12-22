package com.callx.app.pdf;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Convert to PDF: Images / Text / HTML / Word(server needed) + Scan (camera). */
public class PdfConvertActivity extends PdfBaseActivity {

    public static final String EXTRA_AUTO = "pdf_auto";      // "scan" → seedha camera
    public static final String AUTO_SCAN = "scan";

    private static final int IMAGES = 0, WORD = 1, TEXT = 2, HTML = 3, SCAN = 4;
    private int lastOption = -1;

    private final List<Uri> scanned = new ArrayList<>();
    private File pendingShot;

    private final ActivityResultLauncher<String[]> imagesPicker =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris != null && !uris.isEmpty()) convertImages(uris);
            });
    private final ActivityResultLauncher<String[]> textPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), u -> { if (u != null) convertText(u, false); });
    private final ActivityResultLauncher<String[]> htmlPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), u -> { if (u != null) convertText(u, true); });
    private final ActivityResultLauncher<Uri> camera =
            registerForActivityResult(new ActivityResultContracts.TakePicture(), ok -> {
                if (Boolean.TRUE.equals(ok) && pendingShot != null && pendingShot.length() > 0) {
                    scanned.add(PdfUtils.fileUri(this, pendingShot));
                    askMorePages();
                } else if (!scanned.isEmpty()) {
                    askMorePages();
                }
            });
    private final ActivityResultLauncher<String> camPerm =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) shoot();
                else if (!com.callx.app.utils.PermissionSettingsDialog.showIfBlocked(
                        this, Manifest.permission.CAMERA, "Camera")) toast(R.string.pdf_camera_denied);
            });

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_pdf_convert);
        initChrome(R.string.pdf_convert_title);

        final int[] icons = {R.drawable.ic_gallery, R.drawable.ic_document, R.drawable.ic_edit, R.drawable.ic_file, R.drawable.ic_camera};
        final int[] labels = {R.string.pdf_images_to_pdf, R.string.pdf_word_to_pdf, R.string.pdf_text_to_pdf,
                R.string.pdf_html_to_pdf, R.string.pdf_scan_to_pdf};
        RecyclerView rv = findViewById(R.id.pdf_list);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup p, int t) {
                View v = LayoutInflater.from(p.getContext()).inflate(R.layout.item_pdf_menu_row, p, false);
                v.setBackgroundResource(R.drawable.bg_pdf_card);
                ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
                lp.bottomMargin = dp(8);
                v.setLayoutParams(lp);
                return new RecyclerView.ViewHolder(v) {};
            }
            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
                ImageView ic = h.itemView.findViewById(R.id.pdf_menu_icon);
                ic.setImageResource(icons[pos]);
                ic.setColorFilter(ContextCompat.getColor(PdfConvertActivity.this, R.color.pdf_accent));
                ((TextView) h.itemView.findViewById(R.id.pdf_menu_label)).setText(labels[pos]);
                h.itemView.setOnClickListener(v -> choose(pos));
            }
            @Override public int getItemCount() { return icons.length; }
        });
        primaryBtn.setOnClickListener(v -> { if (lastOption >= 0) choose(lastOption); else toast(R.string.pdf_pick_option); });
        primaryBtn.setEnabled(true);

        if (AUTO_SCAN.equals(getIntent().getStringExtra(EXTRA_AUTO))) rv.post(() -> choose(SCAN));
    }

    private void choose(int option) {
        if (isBusy()) return;
        lastOption = option;
        switch (option) {
            case IMAGES: imagesPicker.launch(new String[]{"image/*"}); break;
            case TEXT:   textPicker.launch(new String[]{"text/plain"}); break;
            case HTML:   htmlPicker.launch(new String[]{"text/html"}); break;
            case SCAN:   scanned.clear(); startScan(); break;
            case WORD:
            default:
                new AlertDialog.Builder(this).setTitle(R.string.pdf_word_to_pdf)
                        .setMessage(R.string.pdf_word_unsupported)
                        .setPositiveButton(android.R.string.ok, null).show();
        }
    }

    private String stamp(String prefix) {
        return prefix + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
    }

    private void convertImages(final List<Uri> uris) {
        runConvert(() -> PdfEngine.imagesToPdf(getApplicationContext(), uris, stamp("Images_"), this::postProgress));
    }

    private void convertText(final Uri u, final boolean html) {
        final String base = PdfUtils.stripExt(PdfUtils.name(this, u));
        runConvert(() -> html ? PdfEngine.htmlToPdf(getApplicationContext(), u, base)
                              : PdfEngine.textToPdf(getApplicationContext(), u, base));
    }

    private interface Job { File call() throws PdfEngine.PdfException; }

    private void runConvert(final Job job) {
        setBusy(true);
        primaryBtn.setEnabled(false);
        PdfExec.IO.execute(() -> {
            File out = null;
            String err = null;
            try { out = job.call(); } catch (PdfEngine.PdfException e) { err = e.getMessage(); }
            final File res = out;
            final String msg = err;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                setBusy(false);
                primaryBtn.setEnabled(true);
                if (res == null) { toast(msg != null ? msg : getString(R.string.pdf_op_failed)); return; }
                List<File> l = new ArrayList<>();
                l.add(res);
                showResult(l);
            });
        });
    }

    // ── scan (camera) ────────────────────────────────────────────────────
    private void startScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            camPerm.launch(Manifest.permission.CAMERA);
            return;
        }
        shoot();
    }

    private void shoot() {
        pendingShot = new File(PdfUtils.inDir(this), "scan_" + System.nanoTime() + ".jpg");
        camera.launch(PdfUtils.fileUri(this, pendingShot));
    }

    private void askMorePages() {
        new AlertDialog.Builder(this).setTitle(getResources().getQuantityString(R.plurals.pdf_scan_pages, scanned.size(), scanned.size()))
                .setCancelable(false)
                .setPositiveButton(R.string.pdf_add_page, (d, w) -> shoot())
                .setNegativeButton(R.string.pdf_create_pdf, (d, w) ->
                        runConvert(() -> PdfEngine.imagesToPdf(getApplicationContext(), new ArrayList<>(scanned),
                                stamp("Scan_"), this::postProgress)))
                .show();
    }
}
