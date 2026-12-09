package com.callx.app.conversation;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;
import com.callx.app.utils.AppBgExecutor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * In-app reader for .txt attachments, opened when a "send as .txt file"
 * message is tapped in chat.
 *
 * Before this existed, tapping a .txt bubble routed straight to
 * ACTION_VIEW against an external app (or silently did nothing when the
 * FileProvider authority didn't match the manifest — see the fix in
 * {@link MessagePagingAdapter#onFileOpenClick()}). WhatsApp-level means
 * the common case — "what did I paste?" — never has to leave the app:
 *
 *  - Reads the file off the main thread and shows a spinner while it does
 *  - Content is selectable/scrollable, with a char/line count subtitle
 *  - Very large files are safely truncated with a visible notice instead
 *    of freezing the UI or OOMing on a pathological paste
 *  - Toolbar overflow still offers Copy all / Share (the real file, via
 *    FileProvider) / Open with (external app), so nothing WhatsApp/
 *    Telegram-style users expect is missing
 */
public class TextFileViewerActivity extends AppCompatActivity {

    private static final String EXTRA_URI = "uri";
    private static final String EXTRA_FILE_NAME = "fileName";

    // Hard cap so a pathological multi-MB paste can't lock up the UI
    // thread rendering a single giant TextView.
    private static final int MAX_CHARS = 300_000;

    // One RecyclerView row holds at most this much, so only on-screen text is ever laid out.
    private static final int CHUNK_CHARS = 2000;
    private static final int CHUNK_LINES = 40;
    private static final int BATCH_CHUNKS = 24;

    private Toolbar toolbar;
    private View progress;
    private View layoutError;
    private TextView tvError;
    private RecyclerView listContent;
    private final ChunkAdapter adapter = new ChunkAdapter();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile int loadGeneration;   // bumped on retry / destroy: stops the old reader
    private TextView tvTruncatedNotice;

    private Uri fileUri;
    private String fileName;
    private String loadedText;

    public static void start(Context ctx, Uri fileUri, String fileName) {
        Intent i = new Intent(ctx, TextFileViewerActivity.class);
        i.putExtra(EXTRA_URI, fileUri);
        i.putExtra(EXTRA_FILE_NAME, fileName);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (!(ctx instanceof AppCompatActivity)) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        ctx.startActivity(i);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_text_file_viewer);

        fileUri = getIntent().getParcelableExtra(EXTRA_URI);
        fileName = getIntent().getStringExtra(EXTRA_FILE_NAME);
        if (fileName == null) fileName = "Text file";
        if (fileUri == null) { finish(); return; }

        toolbar = findViewById(R.id.toolbar);
        progress = findViewById(R.id.progress);
        layoutError = findViewById(R.id.layout_error);
        tvError = findViewById(R.id.tv_error);
        listContent = findViewById(R.id.list_content);
        listContent.setLayoutManager(new LinearLayoutManager(this));
        listContent.setItemAnimator(null);
        listContent.setHasFixedSize(true);
        listContent.setAdapter(adapter);
        tvTruncatedNotice = findViewById(R.id.tv_truncated_notice);

        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle(fileName);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        findViewById(R.id.btn_retry).setOnClickListener(v -> loadFile());

        loadFile();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_text_file_viewer, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_copy_all) {
            copyAll();
            return true;
        } else if (id == R.id.action_share) {
            shareFile();
            return true;
        } else if (id == R.id.action_open_with) {
            openWithExternalApp();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void loadFile() {
        final int gen = ++loadGeneration;
        loadedText = null;
        adapter.clear();
        progress.setVisibility(View.VISIBLE);
        layoutError.setVisibility(View.GONE);
        listContent.setVisibility(View.GONE);
        tvTruncatedNotice.setVisibility(View.GONE);

        final Uri uriToRead = fileUri;
        AppBgExecutor.execute(() -> readFile(uriToRead, gen));
    }

    /** Background thread: reads the file, posting rows as they are ready (first one immediately). */
    private void readFile(Uri uri, int gen) {
        final StringBuilder all = new StringBuilder();
        boolean truncated = false;
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) throw new IOException("Unable to open stream");
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(is, StandardCharsets.UTF_8))) {
                ArrayList<String> batch = new ArrayList<>();
                boolean first = true;
                int start = 0;   // first char not yet turned into a row
                final char[] buf = new char[8192];
                int read;
                while (!truncated && (read = reader.read(buf)) != -1) {
                    if (gen != loadGeneration) return;
                    final int room = MAX_CHARS - all.length();
                    if (read > room) { read = room; truncated = true; }
                    all.append(buf, 0, read);
                    while (all.length() - start > CHUNK_CHARS) {
                        start = addChunk(all, start, batch);
                        if (first || batch.size() >= BATCH_CHUNKS) {
                            postBatch(batch, gen);
                            batch = new ArrayList<>();
                            first = false;
                        }
                    }
                }
                while (start < all.length()) start = addChunk(all, start, batch);
                postBatch(batch, gen);
            }
        } catch (Exception e) {
            main.post(() -> { if (gen == loadGeneration) showError(); });
            return;
        }
        final String text = all.toString();
        int lines = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        if (!text.isEmpty() && !text.endsWith("\n")) lines++;
        final int lineCount = lines;
        final boolean cut = truncated;
        main.post(() -> { if (gen == loadGeneration) showDone(text, cut, lineCount); });
    }

    /**
     * Adds the row starting at {@code start} and returns where the next one begins. Breaks after CHUNK_LINES lines
     * or at the last newline within CHUNK_CHARS; a longer single line (minified js/json) is cut at CHUNK_CHARS.
     */
    private static int addChunk(StringBuilder text, int start, ArrayList<String> out) {
        final int limit = Math.min(text.length(), start + CHUNK_CHARS);
        int lastNewline = -1, lines = 0;
        for (int i = start; i < limit; i++) {
            if (text.charAt(i) != '\n') continue;
            lastNewline = i;
            if (++lines == CHUNK_LINES) break;
        }
        int end, next;
        if (lines == CHUNK_LINES || (lastNewline >= 0 && limit < text.length())) {
            end = lastNewline;
            next = lastNewline + 1;
        } else {
            end = limit;
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            next = end;
            if (end > start && text.charAt(end - 1) == '\n') end--;
        }
        out.add(text.substring(start, end));
        return next;
    }

    private void postBatch(ArrayList<String> batch, int gen) {
        if (batch.isEmpty()) return;
        main.post(() -> {
            if (gen != loadGeneration) return;
            progress.setVisibility(View.GONE);
            listContent.setVisibility(View.VISIBLE);
            adapter.append(batch);
        });
    }

    private void showDone(String text, boolean truncated, int lineCount) {
        loadedText = text;
        progress.setVisibility(View.GONE);
        listContent.setVisibility(View.VISIBLE);
        tvTruncatedNotice.setVisibility(truncated ? View.VISIBLE : View.GONE);

        if (getSupportActionBar() != null) {
            getSupportActionBar().setSubtitle(
                    formatCount(text.length()) + " characters · " + formatCount(lineCount) + " lines"
                            + (truncated ? " (partial)" : ""));
        }
    }

    private void showError() {
        progress.setVisibility(View.GONE);
        listContent.setVisibility(View.GONE);
        layoutError.setVisibility(View.VISIBLE);
        tvError.setText("Couldn't open this file.");
    }

    @Override
    protected void onDestroy() {
        loadGeneration++;
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private static final class ChunkHolder extends RecyclerView.ViewHolder {
        ChunkHolder(View v) { super(v); }
    }

    private static final class ChunkAdapter extends RecyclerView.Adapter<ChunkHolder> {
        private final ArrayList<String> rows = new ArrayList<>();

        void append(ArrayList<String> more) {
            final int from = rows.size();
            rows.addAll(more);
            notifyItemRangeInserted(from, more.size());
        }

        void clear() {
            rows.clear();
            notifyDataSetChanged();
        }

        @Override public ChunkHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new ChunkHolder(android.view.LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_text_chunk, parent, false));
        }

        @Override public void onBindViewHolder(ChunkHolder h, int position) {
            ((TextView) h.itemView).setText(rows.get(position));
        }

        @Override public void onViewAttachedToWindow(ChunkHolder h) {
            // recycled selectable TextViews lose long-press selection unless re-armed
            final TextView tv = (TextView) h.itemView;
            tv.setTextIsSelectable(false);
            tv.setTextIsSelectable(true);
        }

        @Override public int getItemCount() { return rows.size(); }
    }

    private String formatCount(int n) {
        return String.format(java.util.Locale.getDefault(), "%,d", n);
    }

    private void copyAll() {
        if (loadedText == null) {
            Toast.makeText(this, "Still loading…", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(fileName, loadedText));
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareFile() {
        try {
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("text/plain");
            share.putExtra(Intent.EXTRA_STREAM, fileUri);
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share, "Share " + fileName));
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't share this file", Toast.LENGTH_SHORT).show();
        }
    }

    private void openWithExternalApp() {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(fileUri, "text/plain");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "Open " + fileName + " with"));
        } catch (Exception e) {
            Toast.makeText(this, "No app found to open this file", Toast.LENGTH_SHORT).show();
        }
    }
}
