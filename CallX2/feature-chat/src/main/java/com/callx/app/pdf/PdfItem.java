package com.callx.app.pdf;

import android.net.Uri;

/** Ek PDF file ki halki description (list rows ke liye). */
public final class PdfItem {
    public final Uri uri;
    public final String name;
    public final long size;
    public final long dateMs;
    public boolean selected;
    /** Row ka "size • date" text — ek baar banta hai (bind par Date/format dobara nahi). */
    public String meta;

    public PdfItem(Uri uri, String name, long size, long dateMs) {
        this.uri = uri;
        this.name = name == null ? "document.pdf" : name;
        this.size = size;
        this.dateMs = dateMs;
    }
}
