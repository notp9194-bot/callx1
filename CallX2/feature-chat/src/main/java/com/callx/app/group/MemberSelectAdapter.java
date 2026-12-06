package com.callx.app.group;
import android.view.*;
import android.widget.CheckBox;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.chat.R;
import com.callx.app.models.User;
import de.hdodenhof.circleimageview.CircleImageView;
import java.util.List;
import java.util.Set;
public class MemberSelectAdapter
        extends RecyclerView.Adapter<MemberSelectAdapter.VH> {
    private final List<User> users;
    private final Set<String> selected;
    private Runnable onSelectionChanged;
    /** Called after every check / uncheck so a host (e.g. the Add-participants confirm button) can react. */
    public void setOnSelectionChanged(Runnable r) { onSelectionChanged = r; }
    public MemberSelectAdapter(List<User> users, Set<String> selected) {
        this.users = users; this.selected = selected;
    }
    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
            .inflate(R.layout.item_member_select, parent, false);
        return new VH(v);
    }
    @Override public void onBindViewHolder(@NonNull VH h, int pos) {
        User u = users.get(pos);
        h.tvName.setText(u.name == null ? "User" : u.name);
        String avatarUrl = (u.thumbUrl != null && !u.thumbUrl.isEmpty()) ? u.thumbUrl : u.photoUrl;
        if (avatarUrl != null && !avatarUrl.isEmpty()) {
            // FIX (avatar optimization — reuse core pipeline): was a flat
            // hardcoded-96px Glide load; ChatAvatarBinder.bind() at the
            // default TIER shares L2/L3 with the chat list row for this
            // exact user (avatarVersion available here, unlike most other
            // spots, so it also gets proper cache-busting on photo change).
            com.callx.app.cache.ChatAvatarBinder.bind(h.itemView.getContext(), h.ivAvatar,
                    avatarUrl, u.avatarVersion, R.drawable.ic_person);
        } else h.ivAvatar.setImageResource(R.drawable.ic_person);
        h.cb.setOnCheckedChangeListener(null);
        h.cb.setChecked(selected.contains(u.uid));
        h.cb.setOnCheckedChangeListener((b, c) -> {
            if (c) selected.add(u.uid); else selected.remove(u.uid);
            if (onSelectionChanged != null) onSelectionChanged.run();
        });
        h.itemView.setOnClickListener(v -> h.cb.setChecked(!h.cb.isChecked()));
    }
    @Override public int getItemCount() { return users.size(); }
    @Override public void onViewRecycled(@NonNull VH h) {
        super.onViewRecycled(h);
        com.callx.app.cache.ChatAvatarBinder.cancel(h.ivAvatar.getContext(), h.ivAvatar);
    }
    static class VH extends RecyclerView.ViewHolder {
        TextView tvName;
        CircleImageView ivAvatar;
        CheckBox cb;
        VH(View v) {
            super(v);
            tvName = v.findViewById(R.id.tv_name);
            ivAvatar = v.findViewById(R.id.iv_avatar);
            cb = v.findViewById(R.id.cb_select);
        }
    }
}
