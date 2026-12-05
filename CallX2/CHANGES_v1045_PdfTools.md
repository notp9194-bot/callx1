# v1045 — PDF Tools
New package `feature-chat/.../com/callx/app/pdf` (viewer, tools home, send, merge, compress, convert, split/extract/rotate/reorder/watermark/password, scan).
Chat attach sheet: new PDF chip (1:1 + group). PDF bubble tap opens in-app viewer.
Dependency: com.tom-roush:pdfbox-android:2.0.27.0 (pure Java, ~4-6 MB, no .so).
Not included: search / annotate / sign (need Pdfium), Word to PDF (needs server), bubble first-page thumbnail.
Firebase rules v809: optional mimeType/pageCount validation (no rule change was required for sending PDFs).
v1045 perf: LIFO render queue, bitmap pool, lazy page sizes, pinch w/o relayout, visible-only hi-res rebind, long cache keys, cached content-URI copy, pdfbox prewarm.
