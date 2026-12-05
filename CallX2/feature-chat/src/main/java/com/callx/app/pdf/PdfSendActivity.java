package com.callx.app.pdf;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Send PDF: recent files + system picker, multi-select, chat me bhejo (ya share). */
public class PdfSendActivity extends PdfBaseActivity {

    private PdfFilesAdapter adapter;
    private final List<PdfItem> all = new ArrayList<>();
    private String query = "";
    private TextView btn, empty;

    private final ActivityResultLauncher<String[]> picker =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris == null || uris.isEmpty()) return;
                for (Uri u : uris) {
                    try {
                        getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignored) {}
                    String n = PdfUtils.name(this, u);
                    long sz = PdfUtils.size(this, u);
                    PdfUtils.addRecent(this, u, n, sz);
                    PdfItem it = new PdfItem(u, n, sz, System.currentTimeMillis());
                    it.selected = true;
                    all.add(0, it);
                }
                applyFilter();
                updateButton();
            });

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_pdf_send);
        initChrome(R.string.pdf_send_title);
        btn = findViewById(R.id.pdf_primary_btn);
        empty = findViewById(R.id.pdf_empty);

        ImageView search = findViewById(R.id.pdf_action);
        search.setImageResource(R.drawable.ic_search);
        search.setVisibility(View.VISIBLE);
        search.setOnClickListener(v -> askQuery());

        findViewById(R.id.pdf_pick_card).setOnClickListener(v -> picker.launch(new String[]{PdfUtils.MIME_PDF}));

        RecyclerView rv = findViewById(R.id.pdf_list);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setHasFixedSize(true);
        rv.setItemAnimator(null);
        adapter = new PdfFilesAdapter(false, new PdfFilesAdapter.Listener() {
            @Override public void onClick(PdfItem item, int position) {
                item.selected = !item.selected;
                adapter.notifyItemChanged(position);
                updateButton();
            }
            @Override public void onLongClick(PdfItem item, int position) {
                PdfViewerActivity.start(PdfSendActivity.this, item.uri, item.name, true, false);
            }
            @Override public void onRemove(int position) {}
        });
        rv.setAdapter(adapter);

        btn.setOnClickListener(v -> sendSelected());
        updateButton();

        final Context app = getApplicationContext();
        PdfExec.IO.execute(() -> {
            final List<PdfItem> l = PdfUtils.loadRecents(app, 80);
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                // user ne is bich me kuch pick kar liya ho to wo upar rahe
                all.addAll(l);
                applyFilter();
            });
        });
    }

    private void applyFilter() {
        List<PdfItem> shown = new ArrayList<>();
        String q = query.toLowerCase(Locale.ROOT);
        for (PdfItem it : all) if (q.isEmpty() || it.name.toLowerCase(Locale.ROOT).contains(q)) shown.add(it);
        adapter.setAll(shown);
        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void askQuery() {
        final EditText et = new EditText(this);
        et.setText(query);
        et.setHint(R.string.pdf_search_files);
        et.setSingleLine(true);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(et);
        new AlertDialog.Builder(this).setTitle(R.string.pdf_search_files).setView(box)
                .setPositiveButton(android.R.string.ok, (d, w) -> { query = et.getText().toString().trim(); applyFilter(); })
                .setNeutralButton(R.string.pdf_clear, (d, w) -> { query = ""; applyFilter(); })
                .setNegativeButton(R.string.pdf_cancel, null).show();
    }

    private List<Uri> selectedUris() {
        List<Uri> out = new ArrayList<>();
        for (PdfItem it : all) if (it.selected) out.add(it.uri);
        return out;
    }

    private void updateButton() {
        int n = selectedUris().size();
        btn.setEnabled(n > 0);
        btn.setText(getString(chatMode ? R.string.pdf_send_n : R.string.pdf_share_n, n));
    }

    private void sendSelected() {
        final List<Uri> sel = selectedUris();
        if (sel.isEmpty()) return;
        if (chatMode) { deliverToChat(sel); return; }
        startActivity(PdfUtils.shareIntent(this, sel));
    }
}
