package com.callx.app.pdf;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfDocument;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.text.Html;
import android.text.Layout;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.cos.COSBase;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.PDResources;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font;
import com.tom_roush.pdfbox.pdmodel.graphics.PDXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Saare PDF operations. Sab blocking hain — PdfExec.IO se bulao, kabhi main thread se nahi.
 *
 * Phase 1 (built-in): PdfRenderer / PdfDocument — view, text/html to pdf, page -> image.
 * Phase 2 (pdfbox-android, pure Java, koi .so nahi): merge, split, extract, reorder, rotate,
 *                       watermark, password protect/unlock, real image-recompress, images to pdf.
 */
public final class PdfEngine {
    private PdfEngine() {}

    public interface Progress { void onProgress(int done, int total); }

    /** User ko dikhane layak error message ke saath. */
    public static final class PdfException extends Exception {
        public final boolean passwordNeeded;
        public PdfException(String msg, Throwable cause) { this(msg, cause, false); }
        public PdfException(String msg, Throwable cause, boolean pw) { super(msg, cause); passwordNeeded = pw; }
    }

    private static volatile boolean inited;

    private static void init(Context c) {
        if (inited) return;
        synchronized (PdfEngine.class) {
            if (inited) return;
            Context app = c.getApplicationContext();
            PDFBoxResourceLoader.init(app);
            System.setProperty("java.io.tmpdir", PdfUtils.tmpDir(app).getAbsolutePath());
            inited = true;
        }
    }

    /**
     * PDFBox ka pehla init (glyph list / resources) bhaari hai. Tools screen khulte hi background me
     * garam kar do taaki merge/split/etc. ka pehla tap late na ho. Dobara bulana free hai.
     */
    public static void prewarm(Context c) {
        if (inited) return;
        final Context app = c.getApplicationContext();
        PdfExec.IO.execute(() -> { try { init(app); } catch (Throwable ignored) { } });
    }

    private static PdfException wrap(Throwable t, String what) {
        if (t instanceof PdfException) return (PdfException) t;
        if (t instanceof InvalidPasswordException)
            return new PdfException("PDF password protected hai", t, true);
        if (t instanceof OutOfMemoryError)
            return new PdfException("Memory kam pad gayi — chhoti file try karo", t);
        String m = t.getMessage();
        return new PdfException(what + (m == null ? "" : ": " + m), t);
    }

    private static PDDocument load(Context c, Uri uri, String password) throws IOException {
        File f = PdfUtils.toLocalFile(c, uri);
        return password == null ? PDDocument.load(f) : PDDocument.load(f, password);
    }

    private static MemoryUsageSetting mem() { return MemoryUsageSetting.setupMixed(32L * 1024 * 1024); }

    // ═════════════════════════════════════════════════════════════════════
    // Page info (PdfRenderer, pdfbox load nahi hota → fast)
    // ═════════════════════════════════════════════════════════════════════
    public static int pageCount(Context c, Uri uri) {
        try {
            File f = PdfUtils.toLocalFile(c, uri);
            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                 PdfRenderer r = new PdfRenderer(pfd)) {
                return r.getPageCount();
            }
        } catch (Throwable t) {
            return -1;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // MERGE
    // ═════════════════════════════════════════════════════════════════════
    public static File merge(Context c, List<Uri> uris, String outName, Progress p) throws PdfException {
        init(c);
        File out = PdfUtils.newOut(c, outName);
        PDDocument dest = null;
        List<PDDocument> open = new ArrayList<>();
        try {
            dest = new PDDocument(mem());
            PDFMergerUtility m = new PDFMergerUtility();
            for (int i = 0; i < uris.size(); i++) {
                PDDocument src;
                try {
                    src = load(c, uris.get(i), null);
                } catch (Throwable t) {
                    throw new PdfException(PdfUtils.name(c, uris.get(i)) + " — "
                            + (t instanceof InvalidPasswordException ? "password protected" : "invalid/damaged PDF"), t);
                }
                open.add(src);
                m.appendDocument(dest, src);
                if (p != null) p.onProgress(i + 1, uris.size());
            }
            dest.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Merge fail");
        } finally {
            for (PDDocument d : open) closeQuiet(d);
            closeQuiet(dest);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // SPLIT / EXTRACT / REORDER
    // ═════════════════════════════════════════════════════════════════════
    /** Har {@code perFile} pages ki alag PDF. */
    public static List<File> split(Context c, Uri uri, int perFile, Progress p) throws PdfException {
        init(c);
        if (perFile < 1) perFile = 1;
        String base = PdfUtils.stripExt(PdfUtils.name(c, uri));
        List<File> outs = new ArrayList<>();
        PDDocument src = null;
        try {
            src = load(c, uri, null);
            int n = src.getNumberOfPages();
            int parts = (n + perFile - 1) / perFile;
            for (int part = 0; part < parts; part++) {
                PDDocument d = new PDDocument(mem());
                try {
                    int from = part * perFile, to = Math.min(n, from + perFile);
                    for (int i = from; i < to; i++) d.importPage(src.getPage(i));
                    File f = PdfUtils.newOut(c, base + "_part" + (part + 1));
                    d.save(f);
                    outs.add(f);
                } finally {
                    closeQuiet(d);
                }
                if (p != null) p.onProgress(part + 1, parts);
            }
            return outs;
        } catch (Throwable t) {
            for (File f : outs) //noinspection ResultOfMethodCallIgnored
                f.delete();
            throw wrap(t, "Split fail");
        } finally {
            closeQuiet(src);
        }
    }

    /** Diye gaye (0-based) pages ko diye gaye order me nayi PDF me. Extract aur Reorder dono yahi. */
    public static File pick(Context c, Uri uri, List<Integer> pages, String suffix) throws PdfException {
        init(c);
        File out = PdfUtils.newOut(c, PdfUtils.stripExt(PdfUtils.name(c, uri)) + suffix);
        PDDocument src = null, d = null;
        try {
            src = load(c, uri, null);
            int n = src.getNumberOfPages();
            d = new PDDocument(mem());
            for (int i : pages) if (i >= 0 && i < n) d.importPage(src.getPage(i));
            if (d.getNumberOfPages() == 0) throw new PdfException("Koi page select nahi hua", null);
            d.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Fail");
        } finally {
            closeQuiet(d);
            closeQuiet(src);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ROTATE
    // ═════════════════════════════════════════════════════════════════════
    /** {@code pages} (0-based) ko {@code degrees} (90/180/270) clockwise. pages khali ho to saare pages. */
    public static File rotate(Context c, Uri uri, Set<Integer> pages, int degrees) throws PdfException {
        init(c);
        File out = PdfUtils.newOut(c, PdfUtils.stripExt(PdfUtils.name(c, uri)) + "_rotated");
        PDDocument d = null;
        try {
            d = load(c, uri, null);
            int n = d.getNumberOfPages();
            for (int i = 0; i < n; i++) {
                if (!pages.isEmpty() && !pages.contains(i)) continue;
                PDPage pg = d.getPage(i);
                pg.setRotation(((pg.getRotation() + degrees) % 360 + 360) % 360);
            }
            d.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Rotate fail");
        } finally {
            closeQuiet(d);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // WATERMARK
    // ═════════════════════════════════════════════════════════════════════
    public static File watermark(Context c, Uri uri, String text, Progress p) throws PdfException {
        init(c);
        StringBuilder safe = new StringBuilder();
        for (char ch : text.toCharArray()) if (ch >= 32 && ch <= 255) safe.append(ch);   // Helvetica = WinAnsi
        String wm = safe.toString().trim();
        if (wm.isEmpty()) throw new PdfException("Watermark text me sirf English letters/numbers use karo", null);
        File out = PdfUtils.newOut(c, PdfUtils.stripExt(PdfUtils.name(c, uri)) + "_watermark");
        PDDocument d = null;
        try {
            d = load(c, uri, null);
            PDExtendedGraphicsState gs = new PDExtendedGraphicsState();
            gs.setNonStrokingAlphaConstant(0.22f);
            PDType1Font font = PDType1Font.HELVETICA_BOLD;
            int n = d.getNumberOfPages();
            for (int i = 0; i < n; i++) {
                PDPage page = d.getPage(i);
                PDRectangle box = page.getMediaBox();
                float w = box.getWidth(), h = box.getHeight();
                float size = Math.max(24f, Math.min(w, h) / Math.max(6f, wm.length() * 0.62f));
                float textW = font.getStringWidth(wm) / 1000f * size;
                double ang = Math.atan2(h, w);
                float cx = box.getLowerLeftX() + w / 2f, cy = box.getLowerLeftY() + h / 2f;
                float x = cx - (float) (Math.cos(ang) * textW / 2f);
                float y = cy - (float) (Math.sin(ang) * textW / 2f);
                PDPageContentStream cs = new PDPageContentStream(d, page,
                        PDPageContentStream.AppendMode.APPEND, true, true);
                try {
                    cs.setGraphicsStateParameters(gs);
                    cs.setNonStrokingColor(110, 110, 110);
                    cs.beginText();
                    cs.setFont(font, size);
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix.getRotateInstance(ang, x, y));
                    cs.showText(wm);
                    cs.endText();
                } finally {
                    cs.close();
                }
                if (p != null) p.onProgress(i + 1, n);
            }
            d.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Watermark fail");
        } finally {
            closeQuiet(d);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // PASSWORD
    // ═════════════════════════════════════════════════════════════════════
    public static File protect(Context c, Uri uri, String password) throws PdfException {
        init(c);
        File out = PdfUtils.newOut(c, PdfUtils.stripExt(PdfUtils.name(c, uri)) + "_protected");
        PDDocument d = null;
        try {
            d = load(c, uri, null);
            AccessPermission ap = new AccessPermission();
            StandardProtectionPolicy spp = new StandardProtectionPolicy(password + "#owner", password, ap);
            spp.setEncryptionKeyLength(128);
            d.protect(spp);
            d.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Protect fail");
        } finally {
            closeQuiet(d);
        }
    }

    /** Password se khol kar bina-password copy (viewer ke liye). */
    public static File unlock(Context c, Uri uri, String password) throws PdfException {
        init(c);
        File out = PdfUtils.newOut(c, PdfUtils.stripExt(PdfUtils.name(c, uri)) + "_unlocked");
        PDDocument d = null;
        try {
            d = load(c, uri, password);
            d.setAllSecurityToBeRemoved(true);
            d.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Unlock fail");
        } finally {
            closeQuiet(d);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // COMPRESS (real: PDF ke andar ki images ko JPEG me dobara encode)
    // ═════════════════════════════════════════════════════════════════════
    /** level 0 = Low, 1 = Medium, 2 = High compression. */
    private static final int[]   MAX_EDGE = {2400, 1600, 1100};
    private static final float[] QUALITY  = {0.80f, 0.60f, 0.40f};
    /** Image bytes ka andaza: kitna bacha rahega (estimate ke liye). */
    private static final float[] KEEP     = {0.70f, 0.45f, 0.25f};
    private static final int MIN_IMAGE_BYTES = 30 * 1024;

    public static final class ImageScan {
        public long imageBytes;
        public int imageCount;
    }

    public static ImageScan scanImages(Context c, Uri uri) {
        init(c);
        ImageScan s = new ImageScan();
        PDDocument d = null;
        try {
            d = load(c, uri, null);
            Map<COSBase, Boolean> seen = new IdentityHashMap<>();
            for (PDPage page : d.getPages()) {
                PDResources res = page.getResources();
                if (res == null) continue;
                for (COSName n : res.getXObjectNames()) {
                    PDXObject x = res.getXObject(n);
                    if (!(x instanceof PDImageXObject)) continue;
                    if (seen.put(x.getCOSObject(), Boolean.TRUE) != null) continue;
                    s.imageCount++;
                    s.imageBytes += x.getCOSObject().getLength();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuiet(d);
        }
        return s;
    }

    /** Estimated output size (bytes) — scan result + level se. */
    public static long estimateCompressed(long original, ImageScan scan, int level) {
        if (scan == null || scan.imageBytes <= 0) return original;
        long est = original - scan.imageBytes + (long) (scan.imageBytes * KEEP[Math.max(0, Math.min(2, level))]);
        return Math.max(est, original / 20);
    }

    public static File compress(Context c, Uri uri, int level, Progress p) throws PdfException {
        init(c);
        level = Math.max(0, Math.min(2, level));
        File out = PdfUtils.newOut(c, PdfUtils.stripExt(PdfUtils.name(c, uri)) + "_compressed");
        PDDocument d = null;
        try {
            d = load(c, uri, null);
            Map<COSBase, PDImageXObject> done = new IdentityHashMap<>();
            int n = d.getNumberOfPages(), pi = 0;
            for (PDPage page : d.getPages()) {
                PDResources res = page.getResources();
                if (res != null) {
                    for (COSName name : res.getXObjectNames()) {
                        PDXObject x = res.getXObject(name);
                        if (!(x instanceof PDImageXObject)) continue;
                        PDImageXObject img = (PDImageXObject) x;
                        COSBase key = img.getCOSObject();
                        if (done.containsKey(key)) {
                            PDImageXObject again = done.get(key);
                            if (again != null) res.put(name, again);
                            continue;
                        }
                        PDImageXObject repl = recompress(d, img, level);
                        done.put(key, repl);
                        if (repl != null) res.put(name, repl);
                    }
                }
                if (p != null) p.onProgress(++pi, n);
            }
            d.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Compress fail");
        } finally {
            closeQuiet(d);
        }
    }

    private static PDImageXObject recompress(PDDocument d, PDImageXObject img, int level) {
        Bitmap bm = null, scaled = null;
        try {
            if (img.isStencil() || img.getMask() != null || img.getSoftMask() != null) return null;
            long oldLen = img.getCOSObject().getLength();
            if (oldLen > 0 && oldLen < MIN_IMAGE_BYTES) return null;
            bm = img.getImage();
            if (bm == null) return null;
            int w = bm.getWidth(), h = bm.getHeight();
            int edge = Math.max(w, h);
            scaled = bm;
            if (edge > MAX_EDGE[level]) {
                float f = MAX_EDGE[level] / (float) edge;
                scaled = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(w * f)), Math.max(1, Math.round(h * f)), true);
            }
            PDImageXObject n = JPEGFactory.createFromImage(d, scaled, QUALITY[level]);
            long newLen = n.getCOSObject().getLength();
            if (oldLen > 0 && newLen > 0 && newLen >= oldLen) return null;   // bada ho gaya → purani image rehne do
            return n;
        } catch (Throwable t) {
            return null;                                                       // OOM / unsupported colorspace → skip
        } finally {
            if (scaled != null && scaled != bm) scaled.recycle();
            if (bm != null) bm.recycle();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // IMAGES -> PDF
    // ═════════════════════════════════════════════════════════════════════
    private static final int IMG_MAX_EDGE = 2200;      // ~A4 @ 190 dpi
    private static final float PAGE_LONG_EDGE = 842f;  // pts

    public static File imagesToPdf(Context c, List<Uri> images, String outName, Progress p) throws PdfException {
        init(c);
        File out = PdfUtils.newOut(c, outName);
        PDDocument d = null;
        try {
            d = new PDDocument(mem());
            for (int i = 0; i < images.size(); i++) {
                Bitmap bm = decodeForPdf(c, images.get(i));
                if (bm == null) throw new PdfException(PdfUtils.name(c, images.get(i)) + " — image khul nahi payi", null);
                try {
                    float w = bm.getWidth(), h = bm.getHeight();
                    float k = PAGE_LONG_EDGE / Math.max(w, h);
                    PDPage page = new PDPage(new PDRectangle(w * k, h * k));
                    d.addPage(page);
                    PDImageXObject img = JPEGFactory.createFromImage(d, bm, 0.82f);
                    PDPageContentStream cs = new PDPageContentStream(d, page);
                    try { cs.drawImage(img, 0, 0, w * k, h * k); } finally { cs.close(); }
                } finally {
                    bm.recycle();
                }
                if (p != null) p.onProgress(i + 1, images.size());
            }
            d.save(out);
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Convert fail");
        } finally {
            closeQuiet(d);
        }
    }

    private static Bitmap decodeForPdf(Context c, Uri u) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = PdfUtils.open(c, u)) { BitmapFactory.decodeStream(in, null, o); }
            int s = 1;
            while (Math.max(o.outWidth, o.outHeight) / (s * 2) >= IMG_MAX_EDGE) s *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = s;
            Bitmap b;
            try (InputStream in = PdfUtils.open(c, u)) { b = BitmapFactory.decodeStream(in, null, o2); }
            if (b == null) return null;
            int rot = exifRotation(c, u);
            if (rot != 0) {
                Matrix m = new Matrix();
                m.postRotate(rot);
                Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                if (r != b) b.recycle();
                b = r;
            }
            if (b.hasAlpha()) {                                  // JPEG alpha nahi rakhta → white background
                Bitmap flat = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(flat);
                cv.drawColor(Color.WHITE);
                cv.drawBitmap(b, 0, 0, null);
                b.recycle();
                b = flat;
            }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int exifRotation(Context c, Uri u) {
        if (Build.VERSION.SDK_INT < 24) return 0;
        try (InputStream in = PdfUtils.open(c, u)) {
            android.media.ExifInterface ex = new android.media.ExifInterface(in);
            switch (ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                case android.media.ExifInterface.ORIENTATION_ROTATE_90:  return 90;
                case android.media.ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case android.media.ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Throwable t) {
            return 0;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // TEXT / HTML -> PDF  (android.graphics.pdf.PdfDocument, library nahi)
    // ═════════════════════════════════════════════════════════════════════
    private static final int PW = 595, PH = 842, PM = 48;
    private static final int MAX_CHARS = 2_000_000;

    public static File textToPdf(Context c, Uri textUri, String outName) throws PdfException {
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(PdfUtils.open(c, textUri), StandardCharsets.UTF_8))) {
                char[] buf = new char[16 * 1024];
                int n;
                while ((n = br.read(buf)) > 0 && sb.length() < MAX_CHARS) sb.append(buf, 0, n);
            }
            return charsToPdf(c, sb, outName, 12f);
        } catch (PdfException e) {
            throw e;
        } catch (Throwable t) {
            throw wrap(t, "Text to PDF fail");
        }
    }

    /** HTML ko styled text (bold/italic/heading/list/link) ki tarah render karta hai. Images/CSS nahi. */
    public static File htmlToPdf(Context c, Uri htmlUri, String outName) throws PdfException {
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(PdfUtils.open(c, htmlUri), StandardCharsets.UTF_8))) {
                char[] buf = new char[16 * 1024];
                int n;
                while ((n = br.read(buf)) > 0 && sb.length() < MAX_CHARS) sb.append(buf, 0, n);
            }
            Spanned sp = Build.VERSION.SDK_INT >= 24
                    ? Html.fromHtml(sb.toString(), Html.FROM_HTML_MODE_COMPACT)
                    : Html.fromHtml(sb.toString());
            return charsToPdf(c, sp, outName, 12f);
        } catch (Throwable t) {
            throw wrap(t, "HTML to PDF fail");
        }
    }

    private static File charsToPdf(Context c, CharSequence text, String outName, float sizeSp) throws PdfException {
        File out = PdfUtils.newOut(c, outName);
        PdfDocument doc = new PdfDocument();
        try {
            TextPaint tp = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
            tp.setColor(Color.BLACK);
            tp.setTextSize(sizeSp * 1.0f);
            int width = PW - 2 * PM, pageH = PH - 2 * PM;
            StaticLayout lay = StaticLayout.Builder.obtain(text, 0, text.length(), tp, width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(2f, 1f).build();
            int lines = lay.getLineCount(), line = 0, pageNo = 1;
            if (lines == 0) throw new PdfException("File khali hai", null);
            while (line < lines) {
                int top = lay.getLineTop(line);
                int end = line;
                while (end + 1 < lines && lay.getLineBottom(end + 1) - top <= pageH) end++;
                int bottom = lay.getLineBottom(end);
                PdfDocument.Page pg = doc.startPage(new PdfDocument.PageInfo.Builder(PW, PH, pageNo++).create());
                Canvas cv = pg.getCanvas();
                cv.save();
                cv.translate(PM, PM - top);
                cv.clipRect(0, top, width, bottom);
                lay.draw(cv);
                cv.restore();
                doc.finishPage(pg);
                line = end + 1;
            }
            try (OutputStream os = new FileOutputStream(out)) { doc.writeTo(os); }
            return out;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw wrap(t, "Convert fail");
        } finally {
            doc.close();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // PDF -> IMAGES (gallery me save)
    // ═════════════════════════════════════════════════════════════════════
    public static int exportImages(Context c, Uri uri, Progress p) throws PdfException {
        int saved = 0;
        ParcelFileDescriptor pfd = null;
        PdfRenderer r = null;
        try {
            File f = PdfUtils.toLocalFile(c, uri);
            pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            r = new PdfRenderer(pfd);
            String base = PdfUtils.safeName(PdfUtils.stripExt(PdfUtils.name(c, uri)));
            int n = r.getPageCount();
            for (int i = 0; i < n; i++) {
                PdfRenderer.Page pg = r.openPage(i);
                Bitmap bm;
                try {
                    int w = 1240, h = Math.max(1, Math.round(w * pg.getHeight() / (float) pg.getWidth()));
                    bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    bm.eraseColor(Color.WHITE);
                    pg.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                } finally {
                    pg.close();
                }
                try {
                    saveJpegToGallery(c, bm, base + "_page" + (i + 1) + ".jpg");
                    saved++;
                } finally {
                    bm.recycle();
                }
                if (p != null) p.onProgress(i + 1, n);
            }
            return saved;
        } catch (Throwable t) {
            throw wrap(t, "Image export fail");
        } finally {
            if (r != null) r.close();
            if (pfd != null) try { pfd.close(); } catch (IOException ignored) {}
        }
    }

    private static void saveJpegToGallery(Context c, Bitmap bm, String name) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CallX");
            Uri u = c.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("insert failed");
            try (OutputStream os = c.getContentResolver().openOutputStream(u)) {
                if (os == null || !bm.compress(Bitmap.CompressFormat.JPEG, 90, os)) throw new IOException("write failed");
            }
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "CallX");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdirs failed");
            File f = new File(dir, name);
            try (OutputStream os = new FileOutputStream(f)) {
                bm.compress(Bitmap.CompressFormat.JPEG, 90, os);
            }
            android.media.MediaScannerConnection.scanFile(c, new String[]{f.getAbsolutePath()}, null, null);
        }
    }

    private static void closeQuiet(PDDocument d) {
        if (d != null) try { d.close(); } catch (Throwable ignored) {}
    }
}
