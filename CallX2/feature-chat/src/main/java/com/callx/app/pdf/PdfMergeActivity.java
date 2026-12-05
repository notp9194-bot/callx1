package com.callx.app.pdf;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Merge PDF: multiple files add, drag se order, ek PDF me merge. */
public class PdfMergeActivity extends PdfBaseActivity {

    public static final String EXTRA_INPUT = "pdf_input";

    private PdfFilesAdapter adapter;
    private View note;

    private final ActivityResultLauncher<String[]> picker =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris == null) return;
                for (Uri u : uris) addUri(u);
            });

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_pdf_merge);
        initChrome(R.string.pdf_merge_title);
        note = findViewById(R.id.pdf_merge_note);

        RecyclerView rv = findViewById(R.id.pdf_list);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setHasFixedSize(true);
        adapter = new PdfFilesAdapter(true, new PdfFilesAdapter.Listener() {
            @Override public void onClick(PdfItem item, int position) {}
            @Override public void onLongClick(PdfItem item, int position) {}
            @Override public void onRemove(int position) { adapter.remove(position); refresh(); }
        });
        rv.setAdapter(adapter);
        new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
            @Override public boolean onMove(@NonNull RecyclerView r, @NonNull RecyclerView.ViewHolder from,
                                            @NonNull RecyclerView.ViewHolder to) {
                int a = from.getBindingAdapterPosition(), c = to.getBindingAdapterPosition();
                if (a < 0 || c < 0) return false;
                adapter.move(a, c);
                return true;
            }
            @Override public void onSwiped(@NonNull RecyclerView.ViewHolder vh, int dir) {}
        }).attachToRecyclerView(rv);

        findViewById(R.id.pdf_add_files).setOnClickListener(v -> picker.launch(new String[]{PdfUtils.MIME_PDF}));
        primaryBtn.setOnClickListener(v -> run());

        String in = getIntent().getStringExtra(EXTRA_INPUT);
        if (in != null) addUri(Uri.parse(in));
        refresh();
    }

    private void addUri(Uri u) {
        try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (Throwable ignored) {}
        adapter.add(new PdfItem(u, PdfUtils.name(this, u), PdfUtils.size(this, u), 0));
        refresh();
    }

    private void refresh() {
        int n = adapter.getItemCount();
        primaryBtn.setEnabled(n >= 2 && !isBusy());
        note.setVisibility(n >= 2 ? View.VISIBLE : View.GONE);
    }

    private void run() {
        if (adapter.getItemCount() < 2 || isBusy()) return;
        final List<Uri> uris = new ArrayList<>();
        for (PdfItem it : adapter.items()) uris.add(it.uri);
        final Context app = getApplicationContext();
        final String name = "Merged_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
        setBusy(true);
        primaryBtn.setEnabled(false);
        PdfExec.IO.execute(() -> {
            File out = null;
            String err = null;
            try { out = PdfEngine.merge(app, uris, name, this::postProgress); }
            catch (PdfEngine.PdfException e) { err = e.getMessage(); }
            final File res = out;
            final String msg = err;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                setBusy(false);
                refresh();
                if (res == null) { toast(msg != null ? msg : getString(R.string.pdf_op_failed)); return; }
                List<File> l = new ArrayList<>();
                l.add(res);
                showResult(l);
            });
        });
    }
}
