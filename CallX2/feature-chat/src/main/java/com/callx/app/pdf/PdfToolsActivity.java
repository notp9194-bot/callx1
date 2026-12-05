package com.callx.app.pdf;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * PDF Tools home. Chat attach sheet ke "PDF" chip se (chatMode=true, result = ArrayList<Uri>)
 * ya standalone khulta hai.
 */
public class PdfToolsActivity extends PdfBaseActivity {

    private static final int T_VIEW = 1, T_SEND = 2, T_DOWNLOAD = 3, T_MERGE = 4, T_COMPRESS = 5, T_CONVERT = 6,
            T_SPLIT = 7, T_EXTRACT = 8, T_ROTATE = 9, T_REORDER = 10, T_WATERMARK = 11, T_PROTECT = 12,
            T_SCAN = 13, T_IMAGES = 14;

    private static final class Tool {
        final int id; @StringRes final int title, sub; @DrawableRes final int icon;
        Tool(int id, int title, int sub, int icon) { this.id = id; this.title = title; this.sub = sub; this.icon = icon; }
    }

    private static final Tool[] PRIMARY = {
            new Tool(T_VIEW,     R.string.pdf_tool_view,     R.string.pdf_tool_view_sub,     R.drawable.ic_eye),
            new Tool(T_SEND,     R.string.pdf_tool_send,     R.string.pdf_tool_send_sub,     R.drawable.ic_send),
            new Tool(T_DOWNLOAD, R.string.pdf_tool_download, R.string.pdf_tool_download_sub, R.drawable.ic_media_edit_download),
            new Tool(T_MERGE,    R.string.pdf_tool_merge,    R.string.pdf_tool_merge_sub,    R.drawable.ic_post_add),
            new Tool(T_COMPRESS, R.string.pdf_tool_compress, R.string.pdf_tool_compress_sub, R.drawable.ic_media_edit_adjust),
            new Tool(T_CONVERT,  R.string.pdf_tool_convert,  R.string.pdf_tool_convert_sub,  R.drawable.ic_photo_library),
    };
    private static final Tool[] MORE = {
            new Tool(T_SPLIT,     R.string.pdf_tool_split,     R.string.pdf_tool_split_sub,     R.drawable.ic_media_edit_crop),
            new Tool(T_EXTRACT,   R.string.pdf_tool_extract,   R.string.pdf_tool_extract_sub,   R.drawable.ic_document),
            new Tool(T_ROTATE,    R.string.pdf_tool_rotate,    R.string.pdf_tool_rotate_sub,    R.drawable.ic_media_edit_rotate),
            new Tool(T_REORDER,   R.string.pdf_tool_reorder,   R.string.pdf_tool_reorder_sub,   R.drawable.ic_more_apps_stack),
            new Tool(T_WATERMARK, R.string.pdf_tool_watermark, R.string.pdf_tool_watermark_sub, R.drawable.ic_media_edit_text),
            new Tool(T_PROTECT,   R.string.pdf_tool_protect,   R.string.pdf_tool_protect_sub,   R.drawable.ic_shield),
            new Tool(T_SCAN,      R.string.pdf_tool_scan,      R.string.pdf_tool_scan_sub,      R.drawable.ic_camera),
            new Tool(T_IMAGES,    R.string.pdf_tool_to_images, R.string.pdf_tool_to_images_sub, R.drawable.ic_gallery),
    };

    private static final int VT_HEADER = 0, VT_LABEL = 1, VT_TOOL = 2;

    /** Tool screens se aaya "chat me bhejo" result seedha chat tak pahuncha do. */
    private final ActivityResultLauncher<Intent> sub =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), r -> {
                if (r.getResultCode() == Activity.RESULT_OK && r.getData() != null) {
                    setResult(Activity.RESULT_OK, r.getData());
                    finish();
                }
            });

    private final ActivityResultLauncher<String[]> viewPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), u -> {
                if (u == null) return;
                try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (Throwable ignored) {}
                PdfViewerActivity.start(this, u, PdfUtils.name(this, u), true, chatMode);
            });

    private final ActivityResultLauncher<String[]> downloadFilePicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), u -> { if (u != null) saveLocal(u); });

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_pdf_tools);
        initChrome(R.string.pdf_tools_title);
        findViewById(R.id.pdf_cancel).setOnClickListener(v -> finish());
        PdfEngine.prewarm(this);                       // PDFBox background me garam

        RecyclerView rv = findViewById(R.id.pdf_tools_list);
        GridLayoutManager glm = new GridLayoutManager(this, 2);
        final int primaryEnd = 1 + PRIMARY.length;                // header + primary
        glm.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override public int getSpanSize(int pos) { return (pos == 0 || pos == primaryEnd) ? 2 : 1; }
        });
        rv.setLayoutManager(glm);
        rv.setHasFixedSize(true);
        rv.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @Override public int getItemViewType(int pos) { return pos == 0 ? VT_HEADER : pos == primaryEnd ? VT_LABEL : VT_TOOL; }
            @Override public int getItemCount() { return 1 + PRIMARY.length + 1 + MORE.length; }

            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup p, int t) {
                Context c = p.getContext();
                if (t == VT_HEADER) return new RecyclerView.ViewHolder(header(c)) {};
                if (t == VT_LABEL) {
                    TextView l = new TextView(c);
                    l.setText(R.string.pdf_more_tools);
                    l.setTextColor(ContextCompat.getColor(c, R.color.pdf_text));
                    l.setTextSize(17);
                    l.setTypeface(l.getTypeface(), android.graphics.Typeface.BOLD);
                    l.setPadding(dp(8), dp(14), dp(8), dp(2));
                    return new RecyclerView.ViewHolder(l) {};
                }
                return new ToolVH(LayoutInflater.from(c).inflate(R.layout.item_pdf_tool, p, false));
            }

            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
                if (!(h instanceof ToolVH)) return;
                final Tool t = pos < primaryEnd ? PRIMARY[pos - 1] : MORE[pos - primaryEnd - 1];
                ToolVH v = (ToolVH) h;
                v.icon.setImageResource(t.icon);
                v.title.setText(t.title);
                v.sub.setText(t.sub);
                v.itemView.setOnClickListener(x -> open(t.id));
            }
        });
    }

    private View header(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(0, dp(8), 0, dp(8));
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ImageView ic = new ImageView(c);
        ic.setImageResource(R.drawable.ic_pdf);
        ic.setBackgroundResource(R.drawable.bg_pdf_tile);
        ic.setPadding(dp(22), dp(22), dp(22), dp(22));
        box.addView(ic, new LinearLayout.LayoutParams(dp(92), dp(92)));
        TextView t = new TextView(c);
        t.setText(R.string.pdf_tools_heading);
        t.setTextColor(ContextCompat.getColor(c, R.color.pdf_text));
        t.setTextSize(22);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setPadding(0, dp(8), 0, 0);
        box.addView(t);
        TextView s = new TextView(c);
        s.setText(R.string.pdf_tools_sub);
        s.setTextColor(ContextCompat.getColor(c, R.color.pdf_text_dim));
        s.setTextSize(14);
        box.addView(s);
        return box;
    }

    private static final class ToolVH extends RecyclerView.ViewHolder {
        final ImageView icon; final TextView title, sub;
        ToolVH(View v) {
            super(v);
            icon = v.findViewById(R.id.pdf_tool_icon);
            title = v.findViewById(R.id.pdf_tool_title);
            sub = v.findViewById(R.id.pdf_tool_sub);
        }
    }

    // ── tool launch ──────────────────────────────────────────────────────
    private void launch(Class<?> cls, String mode) {
        Intent i = withChat(new Intent(this, cls));
        if (mode != null) i.putExtra(PdfPageToolActivity.EXTRA_MODE, mode);
        sub.launch(i);
    }

    private void open(int id) {
        switch (id) {
            case T_VIEW:      viewPicker.launch(new String[]{PdfUtils.MIME_PDF}); break;
            case T_SEND:      launch(PdfSendActivity.class, null); break;
            case T_DOWNLOAD:  askDownload(); break;
            case T_MERGE:     launch(PdfMergeActivity.class, null); break;
            case T_COMPRESS:  launch(PdfCompressActivity.class, null); break;
            case T_CONVERT:   launch(PdfConvertActivity.class, null); break;
            case T_SPLIT:     launch(PdfPageToolActivity.class, PdfPageToolActivity.SPLIT); break;
            case T_EXTRACT:   launch(PdfPageToolActivity.class, PdfPageToolActivity.EXTRACT); break;
            case T_ROTATE:    launch(PdfPageToolActivity.class, PdfPageToolActivity.ROTATE); break;
            case T_REORDER:   launch(PdfPageToolActivity.class, PdfPageToolActivity.REORDER); break;
            case T_WATERMARK: launch(PdfPageToolActivity.class, PdfPageToolActivity.WATERMARK); break;
            case T_PROTECT:   launch(PdfPageToolActivity.class, PdfPageToolActivity.PROTECT); break;
            case T_SCAN: {
                Intent i = withChat(new Intent(this, PdfConvertActivity.class));
                i.putExtra(PdfConvertActivity.EXTRA_AUTO, PdfConvertActivity.AUTO_SCAN);
                sub.launch(i);
                break;
            }
            case T_IMAGES:    viewPickerForImages(); break;
            default: break;
        }
    }

    private final ActivityResultLauncher<String[]> imagesPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), u -> { if (u != null) exportImages(u); });

    private void viewPickerForImages() { imagesPicker.launch(new String[]{PdfUtils.MIME_PDF}); }

    private void exportImages(final Uri u) {
        final Context app = getApplicationContext();
        toast(R.string.pdf_converting);
        setBusy(true);
        PdfExec.IO.execute(() -> {
            int n = -1;
            try { n = PdfEngine.exportImages(app, u, null); } catch (PdfEngine.PdfException ignored) {}
            final int saved = n;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                setBusy(false);
                toast(saved > 0 ? getString(R.string.pdf_images_saved, saved) : getString(R.string.pdf_save_failed));
            });
        });
    }

    // ── Download PDF (link ya file se Downloads me) ──────────────────────
    private void askDownload() {
        final EditText et = new EditText(this);
        et.setHint(R.string.pdf_download_hint);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.setSingleLine(true);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(et);
        new AlertDialog.Builder(this).setTitle(R.string.pdf_tool_download).setView(box)
                .setPositiveButton(R.string.pdf_download, (d, w) -> fetch(et.getText().toString().trim()))
                .setNeutralButton(R.string.pdf_from_file, (d, w) -> downloadFilePicker.launch(new String[]{PdfUtils.MIME_PDF}))
                .setNegativeButton(R.string.pdf_cancel, null).show();
    }

    private void saveLocal(final Uri u) {
        final Context app = getApplicationContext();
        setBusy(true);
        PdfExec.IO.execute(() -> {
            File out = null;
            try {
                File src = PdfUtils.toLocalFile(app, u);
                out = PdfUtils.newOut(app, PdfUtils.stripExt(PdfUtils.name(app, u)));
                PdfUtils.copyFile(src, out);
                PdfUtils.saveToDownloads(app, out, out.getName());
            } catch (Throwable t) { out = null; }
            final File res = out;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                setBusy(false);
                if (res == null) { toast(R.string.pdf_save_failed); return; }
                toast(R.string.pdf_saved_downloads);
            });
        });
    }

    private void fetch(final String url) {
        if (!url.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) { toast(R.string.pdf_https_only); return; }
        final Context app = getApplicationContext();
        setBusy(true);
        toast(R.string.pdf_downloading);
        PdfExec.IO.execute(() -> {
            File out = null;
            String err = null;
            HttpURLConnection con = null;
            try {
                con = (HttpURLConnection) new URL(url).openConnection();
                con.setConnectTimeout(15000);
                con.setReadTimeout(30000);
                con.setInstanceFollowRedirects(true);
                if (con.getResponseCode() / 100 != 2) throw new java.io.IOException("HTTP " + con.getResponseCode());
                String last = Uri.parse(url).getLastPathSegment();
                String base = last == null ? "download" : PdfUtils.stripExt(last);
                out = PdfUtils.newOut(app, base);
                long total = 0, max = 150L * 1024 * 1024;
                try (InputStream in = new BufferedInputStream(con.getInputStream());
                     OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                        total += n;
                        if (total > max) throw new java.io.IOException("too large");
                    }
                }
                if (!PdfUtils.looksLikePdf(app, PdfUtils.fileUri(app, out))) throw new java.io.IOException("not pdf");
                PdfUtils.saveToDownloads(app, out, out.getName());
            } catch (Throwable t) {
                if (out != null) //noinspection ResultOfMethodCallIgnored
                    out.delete();
                out = null;
                err = t.getMessage();
            } finally {
                if (con != null) con.disconnect();
            }
            final File res = out;
            PdfExec.postMain(() -> {
                if (isFinishing()) return;
                setBusy(false);
                if (res == null) { toast(R.string.pdf_download_failed); return; }
                toast(R.string.pdf_saved_downloads);
                List<File> l = new ArrayList<>();
                l.add(res);
                showResult(l);
            });
        });
    }
}
