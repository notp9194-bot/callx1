package com.callx.app.pdf;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/** Send (select circle) aur Merge (remove X + drag) dono ki file list. */
final class PdfFilesAdapter extends RecyclerView.Adapter<PdfFilesAdapter.VH> {

    interface Listener {
        void onClick(PdfItem item, int position);
        void onLongClick(PdfItem item, int position);
        void onRemove(int position);
    }

    private final List<PdfItem> items = new ArrayList<>();
    private final boolean removable;
    private final Listener listener;
    private final DateFormat df = DateFormat.getDateInstance(DateFormat.SHORT);
    private final Date tmpDate = new Date();

    PdfFilesAdapter(boolean removable, Listener l) {
        this.removable = removable;
        this.listener = l;
    }

    List<PdfItem> items() { return items; }

    void setAll(List<PdfItem> l) {
        items.clear();
        items.addAll(l);
        notifyDataSetChanged();
    }

    void addTop(PdfItem it) { items.add(0, it); notifyItemInserted(0); }
    void add(PdfItem it) { items.add(it); notifyItemInserted(items.size() - 1); }

    void remove(int pos) {
        if (pos < 0 || pos >= items.size()) return;
        items.remove(pos);
        notifyItemRemoved(pos);
    }

    void move(int from, int to) {
        Collections.swap(items, from, to);
        notifyItemMoved(from, to);
    }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup p, int t) {
        View v = LayoutInflater.from(p.getContext()).inflate(R.layout.item_pdf_file, p, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int pos) {
        PdfItem it = items.get(pos);
        h.name.setText(it.name);
        String size = it.size > 0 ? PdfUtils.human(it.size) : "";
        String date = it.dateMs > 0 ? fmt(it.dateMs) : "";
        h.meta.setText(size.isEmpty() ? date : date.isEmpty() ? size : size + " • " + date);
        h.check.setVisibility(removable ? View.GONE : View.VISIBLE);
        h.remove.setVisibility(removable ? View.VISIBLE : View.GONE);
        h.check.setChecked(it.selected);
        h.itemView.setOnClickListener(v -> {
            int p = h.getBindingAdapterPosition();
            if (p >= 0) listener.onClick(items.get(p), p);
        });
        h.itemView.setOnLongClickListener(v -> {
            int p = h.getBindingAdapterPosition();
            if (p >= 0) listener.onLongClick(items.get(p), p);
            return true;
        });
        h.remove.setOnClickListener(v -> {
            int p = h.getBindingAdapterPosition();
            if (p >= 0) listener.onRemove(p);
        });
    }

    private String fmt(long ms) { tmpDate.setTime(ms); return df.format(tmpDate); }

    @Override public int getItemCount() { return items.size(); }

    static final class VH extends RecyclerView.ViewHolder {
        final TextView name, meta;
        final android.widget.CheckBox check;
        final ImageView remove;
        VH(View v) {
            super(v);
            name = v.findViewById(R.id.pdf_row_name);
            meta = v.findViewById(R.id.pdf_row_meta);
            check = (android.widget.CheckBox) v.findViewById(R.id.pdf_row_check);
            remove = v.findViewById(R.id.pdf_row_remove);
        }
    }
}
